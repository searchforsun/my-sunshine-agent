package com.sunshine.orchestrator.generation;

import com.sunshine.common.core.exception.BizException;
import com.sunshine.orchestrator.config.VirtualThreadExecutors;
import com.sunshine.orchestrator.exception.OrchestratorErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@RequiredArgsConstructor
public class GenerationStreamService {

    private static final String META_KEY_PREFIX = "sunshine:gen:";
    private static final String EVENTS_KEY_SUFFIX = ":events";
    private static final String BYTES_KEY_SUFFIX = ":bytes";
    private static final String ENTRIES_KEY_SUFFIX = ":entries";
    /** 字节核算的周期门：每 128 条 seq 触发一次超限检查，避免每条 INCRBY 后都读账本 */
    private static final long TRIM_INTERVAL_SEQ = 128;
    /** 单条事件近似结构开销：entry + framing + meta hash 字段 + 账本键折算 */
    private static final long APPROX_EVENT_OVERHEAD_BYTES = 192;

    private final StringRedisTemplate redis;
    private final GenerationProperties properties;

    public String createGeneration(String conversationId, String messageId,
            String userId, String tenantId, String intent) {
        String generationId = UUID.randomUUID().toString();
        String metaKey = metaKey(generationId);
        Map<String, String> fields = Map.of(
                "conversationId", conversationId,
                "messageId", messageId,
                "userId", userId,
                "tenantId", normalizeTenant(tenantId),
                "status", GenerationStatus.CREATED.name(),
                "lastSeq", "0",
                "intent", intent != null ? intent : ""
        );
        redis.opsForHash().putAll(metaKey, fields);
        resetByteLedger(generationId);
        refreshTtl(generationId);
        return generationId;
    }

    /**
     * 写入事件流。RecordId 为显式 {@code {seq}-0}，调用方须保证同一 generationId 上
     * 「分配 seq → 本方法」严格按 seq 升序串行（见 {@code GenerationJob#streamAppendLock}）；
     * 工具并行不得改为关闭，只串行化写流。
     */
    public void appendChunk(String generationId, long seq, String text) {
        String eventsKey = eventsKey(generationId);
        MapRecord<String, String, String> record = StreamRecords.string(
                Map.of("seq", String.valueOf(seq), "text", text))
                .withStreamKey(eventsKey)
                .withId(RecordId.of(streamId(seq)));

        redis.opsForStream().add(record);
        redis.opsForHash().put(metaKey(generationId), "lastSeq", String.valueOf(seq));
        trimStreamIfNeeded(generationId, eventsKey, seq, text);
        refreshTtl(generationId);
    }

    /** 单条事件近似字节数：text UTF-8 长度 + 每条固定结构开销（entry/framing/meta hash/账本键折算） */
    private static long approxEventBytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length + APPROX_EVENT_OVERHEAD_BYTES;
    }

    /**
     * 事件流字节预算裁剪：spawnPrompt 类巨型事件（单条可达数百 KB）使按条数裁剪失效
     * （6 万条 × 平均 48KB 仍达 GB 级，曾撑爆 Redis maxmemory 触发 LRU 逐出 meta）。
     * Redis Streams 无原生按字节裁剪，故维护「字节数 + 条目数」双计数账本近似核算：
     * 追加期 INCRBY 累计，周期门（每 128 条）超预算时按字节占比换算保留条数，
     * XTRIM ~ MAXLEN 近似裁掉旧段，账本重锚为半预算，漂移随追加自校正。订阅方始终
     * 从 lastSeq 之后增量读、DB 有 steps 兜底，裁剪旧条目不影响续连。
     */
    private void trimStreamIfNeeded(String generationId, String eventsKey, long seq, String text) {
        long maxStreamBytes = properties.maxStreamBytes();
        if (maxStreamBytes <= 0) {
            return;
        }
        String bytesKey = bytesKey(generationId);
        String entriesKey = entriesKey(generationId);
        redis.opsForValue().increment(bytesKey, approxEventBytes(text));
        Long entries = redis.opsForValue().increment(entriesKey, 1);
        redis.expire(bytesKey, Duration.ofSeconds(properties.ttlSec()));
        redis.expire(entriesKey, Duration.ofSeconds(properties.ttlSec()));
        if (seq % TRIM_INTERVAL_SEQ != 0 || entries == null) {
            return;
        }
        String bytesValue = redis.opsForValue().get(bytesKey);
        if (bytesValue == null) {
            return;
        }
        long approxBytes = Long.parseLong(bytesValue);
        if (approxBytes <= maxStreamBytes) {
            return;
        }
        // 保留最近一半预算对应条数（MAXLEN 近似裁剪，实际保留数按基数树节点取整）
        long keepEntries = Math.max(1, Math.round(entries * ((double) maxStreamBytes / 2 / approxBytes)));
        redis.opsForStream().trim(eventsKey, keepEntries, true);
        redis.opsForValue().set(bytesKey, String.valueOf(maxStreamBytes / 2));
        redis.opsForValue().set(entriesKey, String.valueOf(keepEntries));
    }

    /**
     * 创建 generation 时重置字节账本（generationId 全局唯一，不重置会跨代漂移）。
     */
    private void resetByteLedger(String generationId) {
        redis.delete(bytesKey(generationId));
        redis.delete(entriesKey(generationId));
    }

    public void updateStatus(String generationId, GenerationStatus status) {
        redis.opsForHash().put(metaKey(generationId), "status", status.name());
        if (isTerminal(status)) {
            // 终态后仅保留短 TTL（默认 10min）：覆盖页面刷新续连窗口后即回收，
            // 防止大事件流（单流可达 GB 级）滞留 Redis 直至运行期 TTL（4h）
            Duration terminalTtl = Duration.ofSeconds(properties.terminalTtl());
            redis.expire(metaKey(generationId), terminalTtl);
            redis.expire(eventsKey(generationId), terminalTtl);
            return;
        }
        refreshTtl(generationId);
    }

    public Optional<GenerationMeta> getMeta(String generationId) {
        Map<Object, Object> raw = redis.opsForHash().entries(metaKey(generationId));
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        GenerationMeta meta = toMeta(generationId, raw);
        // status 解析失败（meta 被逐出/残缺）视为不存在：续连 SSE 走 empty 分支正常收尾
        if (meta.status() == null) {
            return Optional.empty();
        }
        return Optional.of(meta);
    }

    public List<StreamEvent> readFrom(String generationId, long afterSeq, int count) {
        String eventsKey = eventsKey(generationId);
        List<MapRecord<String, Object, Object>> records = redis.opsForStream().range(
                eventsKey,
                rangeAfter(afterSeq),
                org.springframework.data.redis.connection.Limit.limit().count(count));

        List<StreamEvent> events = new ArrayList<>(records.size());
        for (MapRecord<String, Object, Object> record : records) {
            events.add(toStreamEvent(record));
        }
        return events;
    }

    /**
     * 订阅 generation 事件流直到终态。
     * 事件驱动轮询：每轮用 {@link Mono#fromCallable} 做一次阻塞读（虚拟线程），
     * 发出事件后经 repeatWhen 延迟 pollInterval 再读下一轮；终态经 Sinks 哨兵终止。
     * 切忌退回 `Flux.interval` + 同步阻塞轮询——固定节拍不等下游消费，
     * 慢消费者上会抛 `Could not emit tick due to lack of requests` 背压异常，
     * 导致续连 SSE 连接被强制关闭（「多刷新两次断流」根因）。
     * 也勿用 {@link Flux#generate} 做「空批次等待」：generator 每次调用必须调用 sink 方法。
     * meta 已删除（TTL/清理）同样视为终态，保证续连流能正常收尾。
     */
    public Flux<StreamEvent> subscribeToEnd(String generationId, long afterSeq) {
        Duration pollInterval = Duration.ofMillis(
                Math.min(properties.reconnectBlockMs(), 100));
        AtomicLong cursor = new AtomicLong(afterSeq);
        AtomicBoolean terminalSignalled = new AtomicBoolean(false);
        Sinks.Empty<Void> terminalSignal = Sinks.empty();

        Flux<StreamEvent> pollOnce = Mono.<List<StreamEvent>>fromCallable(() -> {
                    long after = cursor.get();
                    List<StreamEvent> batch = readFrom(
                            generationId, after, properties.maxBufferChunks());
                    if (!batch.isEmpty()) {
                        long maxSeq = batch.stream()
                                .mapToLong(StreamEvent::seq).max().orElse(after);
                        cursor.set(maxSeq);
                        return batch;
                    }
                    Optional<GenerationMeta> meta = getMeta(generationId);
                    boolean caughtUpTerminal = meta.isEmpty()
                            || (isTerminal(meta.get().status())
                                    && cursor.get() >= meta.get().lastSeq());
                    if (caughtUpTerminal && terminalSignalled.compareAndSet(false, true)) {
                        terminalSignal.tryEmitEmpty();
                    }
                    return List.<StreamEvent>of();
                })
                .subscribeOn(VirtualThreadExecutors.scheduler())
                .flatMapMany(Flux::fromIterable);

        return pollOnce
                .repeatWhen(completed -> completed.delayElements(pollInterval))
                .takeUntilOther(terminalSignal.asMono());
    }

    /**
     * SSE 心跳：SSE 规范注释行（": " 前缀），非 data 行，浏览器 EventSource 与项目
     * 自研解析（sseParse.ts 只认 data:/id:）天然忽略。长异步等待（spawn/worker/exec
     * 的 await 观察窗口）期间无任何业务事件，读空闲超时（Gateway response-timeout 为
     * 「信号间空闲」语义）会强制断开连接 → 前端消息误标失败/中断、触发孤儿取消链路。
     * 周期注释行重置上游计时器，与业务事件 merge 后下发。
     *
     * <p>主业务流经 {@code takeUntilOther(heartbeatTerminated())} 联动：merge 等待所有
     * 源完成，无限心跳流若直接并入会导致终态 done 快照下发后连接不关闭（前端 loading
     * 卡死、会话队列不能出队）。用法：
     * <pre>{@code
     * Flux.merge(business.takeUntilOther(streamService.heartbeatTerminated()),
     *            streamService.heartbeat())
     * }</pre>
     * 业务流终止即取消心跳订阅；若仅心跳侧出现订阅泄漏，interval 流随连接断开由
     * doOnCancel/doOnError 链路回收。
     */
    public Flux<ServerSentEvent<String>> heartbeat() {
        return Flux.interval(Duration.ofMillis(properties.heartbeatInterval()))
                .map(tick -> ServerSentEvent.<String>builder().comment("keep-alive").build());
    }

    /** 心跳维持期发出的空信号：主业务流 takeUntilOther 的终止源（见 {@link #heartbeat()}） */
    public Mono<Void> heartbeatTerminated() {
        return heartbeat().then();
    }

    private static boolean isTerminal(GenerationStatus status) {
        return status == GenerationStatus.COMPLETED
                || status == GenerationStatus.FAILED
                || status == GenerationStatus.INTERRUPTED;
    }

    public void assertOwned(String generationId, String userId, String tenantId) {
        GenerationMeta meta = getMeta(generationId)
                .orElseThrow(() -> new BizException(OrchestratorErrorCode.GENERATION_NOT_FOUND));
        if (!meta.userId().equals(userId) || !meta.tenantId().equals(normalizeTenant(tenantId))) {
            throw new BizException(OrchestratorErrorCode.GENERATION_NOT_FOUND);
        }
    }

    private void refreshTtl(String generationId) {
        Duration ttl = Duration.ofSeconds(properties.ttlSec());
        redis.expire(metaKey(generationId), ttl);
        redis.expire(eventsKey(generationId), ttl);
    }

    private static String metaKey(String generationId) {
        return META_KEY_PREFIX + generationId;
    }

    private static String eventsKey(String generationId) {
        return META_KEY_PREFIX + generationId + EVENTS_KEY_SUFFIX;
    }

    private static String bytesKey(String generationId) {
        return META_KEY_PREFIX + generationId + BYTES_KEY_SUFFIX;
    }

    private static String entriesKey(String generationId) {
        return META_KEY_PREFIX + generationId + ENTRIES_KEY_SUFFIX;
    }

    private static String streamId(long seq) {
        return seq + "-0";
    }

    private static Range<String> rangeAfter(long afterSeq) {
        return Range.rightOpen("(" + streamId(afterSeq), "+");
    }

    private static String normalizeTenant(String tenantId) {
        return tenantId != null ? tenantId : "default";
    }

    private GenerationMeta toMeta(String generationId, Map<Object, Object> raw) {
        return new GenerationMeta(
                generationId,
                stringField(raw, "conversationId"),
                stringField(raw, "messageId"),
                stringField(raw, "userId"),
                stringField(raw, "tenantId"),
                parseStatus(raw),
                longField(raw, "lastSeq"),
                stringField(raw, "intent")
        );
    }

    /**
     * Redis 内存逐出等异常下 meta hash 可能残缺（仅剩 lastSeq），status 缺失或非法时
     * 整体视为不存在——由 {@link #getMeta} 返回 empty，续连 SSE 正常收尾而非 500 崩溃。
     */
    private GenerationStatus parseStatus(Map<Object, Object> raw) {
        String status = stringField(raw, "status");
        try {
            return GenerationStatus.valueOf(status);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static StreamEvent toStreamEvent(MapRecord<String, Object, Object> record) {
        Map<Object, Object> value = record.getValue();
        return new StreamEvent(longField(value, "seq"), stringField(value, "text"));
    }

    private static String stringField(Map<Object, Object> map, String key) {
        Object value = map.get(key);
        return value != null ? value.toString() : "";
    }

    private static long longField(Map<Object, Object> map, String key) {
        String value = stringField(map, key);
        return value.isEmpty() ? 0L : Long.parseLong(value);
    }
}
