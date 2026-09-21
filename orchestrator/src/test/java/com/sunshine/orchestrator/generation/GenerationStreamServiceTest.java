package com.sunshine.orchestrator.generation;

import com.sunshine.testsupport.EmbeddedRedisTestConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = EmbeddedRedisTestConfig.class)
@EnableConfigurationProperties(GenerationProperties.class)
class GenerationStreamServiceTest {

    private static final String CONVERSATION_ID = "conv-1";
    private static final String MESSAGE_ID = "msg-1";
    private static final String USER_ID = "alice";
    private static final String TENANT_ID = "default";
    private static final String INTENT = "chat";

    @Autowired
    private GenerationStreamService streamService;

    @Autowired
    private StringRedisTemplate redis;

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", EmbeddedRedisTestConfig::redisHost);
        registry.add("spring.data.redis.port", EmbeddedRedisTestConfig::redisPort);
        registry.add("spring.data.redis.password", () -> "");
        registry.add("agent.generation.ttl-sec", () -> 3600);
        registry.add("agent.generation.terminal-ttl-sec", () -> 60);
        registry.add("agent.generation.orphan-timeout-sec", () -> 120);
        registry.add("agent.generation.max-buffer-chunks", () -> 10000);
        registry.add("agent.generation.reconnect-block-ms", () -> 100);
        registry.add("agent.generation.flush-interval-ms", () -> 50);
        registry.add("agent.generation.max-chunk-chars", () -> 32);
        registry.add("agent.generation.max-stream-bytes", () -> 268435456L);
    }

    @BeforeEach
    void cleanRedis() {
        Set<String> keys = redis.keys("sunshine:gen:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    @Test
    @DisplayName("create → append 3 chunks → readFrom(afterSeq=1) 返回 seq 2 和 3")
    void readFromAfterSeq_returnsOnlyLaterChunks() {
        String generationId = streamService.createGeneration(
                CONVERSATION_ID, MESSAGE_ID, USER_ID, TENANT_ID, INTENT);

        streamService.appendChunk(generationId, 1, "chunk-1");
        streamService.appendChunk(generationId, 2, "chunk-2");
        streamService.appendChunk(generationId, 3, "chunk-3");

        List<StreamEvent> events = streamService.readFrom(generationId, 1, 10);

        assertThat(events).hasSize(2);
        assertThat(events.get(0).seq()).isEqualTo(2);
        assertThat(events.get(0).text()).isEqualTo("chunk-2");
        assertThat(events.get(1).seq()).isEqualTo(3);
        assertThat(events.get(1).text()).isEqualTo("chunk-3");

        GenerationMeta meta = streamService.getMeta(generationId).orElseThrow();
        assertThat(meta.status()).isEqualTo(GenerationStatus.CREATED);
        assertThat(meta.lastSeq()).isEqualTo(3);
        assertThat(meta.conversationId()).isEqualTo(CONVERSATION_ID);
        assertThat(meta.messageId()).isEqualTo(MESSAGE_ID);
        assertThat(meta.userId()).isEqualTo(USER_ID);
        assertThat(meta.tenantId()).isEqualTo(TENANT_ID);
        assertThat(meta.intent()).isEqualTo(INTENT);
    }

    @Test
    @DisplayName("显式 ID 逆序 append 直接失败（GenerationJob 须串行 seq+XADD）")
    void appendChunk_outOfOrderId_throws() {
        String generationId = streamService.createGeneration(
                CONVERSATION_ID, MESSAGE_ID, USER_ID, TENANT_ID, INTENT);
        streamService.appendChunk(generationId, 2, "second-first");
        assertThatThrownBy(() -> streamService.appendChunk(generationId, 1, "first-late"))
                .hasStackTraceContaining("equal or smaller");
    }

    @Test
    @DisplayName("终态后 meta/events 切换为短 TTL，不常驻 Redis；非终态维持运行期 TTL")
    void updateStatus_terminal_switchesToShortTtl() {
        String generationId = streamService.createGeneration(
                CONVERSATION_ID, MESSAGE_ID, USER_ID, TENANT_ID, INTENT);
        streamService.appendChunk(generationId, 1, "chunk-1");

        // CREATED 非终态：滑动续期为运行期 TTL（3600s）
        long runningTtl = redis.getExpire(metaKeyOf(generationId));
        assertThat(runningTtl).isGreaterThan(3000);

        // RUNNING 非终态：恢复运行期 TTL（防中断重连后走 updateStatus(RUNNING) 误降）
        streamService.updateStatus(generationId, GenerationStatus.RUNNING);
        assertThat(redis.getExpire(metaKeyOf(generationId))).isGreaterThan(3000);

        // 终态：meta + events 均切到 terminal-ttl-sec（60s）
        streamService.updateStatus(generationId, GenerationStatus.COMPLETED);
        assertThat(redis.getExpire(metaKeyOf(generationId)))
                .isBetween(1L, 60L);
        assertThat(redis.getExpire(eventsKeyOf(generationId)))
                .isBetween(1L, 60L);
    }

    @Test
    @DisplayName("事件流超字节预算时近似裁剪旧段，账本重锚为半预算，续读不受影响")
    void appendChunk_exceedsByteBudget_trimsOldEntries() {
        // record 字段 final，局部构造指定 8MB 预算的 service，不动共享 bean
        GenerationProperties budgetProps = new GenerationProperties(
                3600, 60, 120, 10000, 100, 50, 32, 8L * 1024 * 1024, 15000L);
        GenerationStreamService budgetService = new GenerationStreamService(redis, budgetProps);

        String generationId = budgetService.createGeneration(
                CONVERSATION_ID, MESSAGE_ID, USER_ID, TENANT_ID, INTENT);
        String eventsKey = eventsKeyOf(generationId);
        // 每条 64KB，192 条 ≈ 12.6MB > 8MB 预算；seq % 128 触发周期门，预算在追加期内被裁剪
        String bigChunk = "x".repeat(64 * 1024);

        for (long seq = 1; seq <= 192; seq++) {
            budgetService.appendChunk(generationId, seq, bigChunk);
        }

        Long streamLen = redis.opsForStream().size(eventsKey);
        assertThat(streamLen).isNotNull();
        assertThat(streamLen).isLessThan(192);
        // 裁剪保最近写入段：最高 seq 的尾部仍在
        List<StreamEvent> tail = budgetService.readFrom(generationId, 128, 1000);
        assertThat(tail).extracting(StreamEvent::seq).contains(192L);

        redis.delete(List.of(eventsKey, metaKeyOf(generationId),
                "sunshine:gen:" + generationId + ":bytes",
                "sunshine:gen:" + generationId + ":entries"));
    }

    private static String metaKeyOf(String generationId) {
        return "sunshine:gen:" + generationId;
    }

    private static String eventsKeyOf(String generationId) {
        return "sunshine:gen:" + generationId + ":events";
    }
}
