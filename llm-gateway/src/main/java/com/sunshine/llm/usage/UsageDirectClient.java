package com.sunshine.llm.usage;

import com.sunshine.common.core.result.R;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 用量 MQ 降级直写（MQ 不可用期间的替补助推路径）。
 * <p>rocketmq.enabled=false 时 {@link UsagePublisher} 切换到本客户端，POST orchestrator
 * 内部端点复用 {@code LlmUsagePersistService} 单写者语义（表结构/聚合/配额都归 orchestrator），
 * 避免 MQ 停用期间 llm_usage_record 断流导致 5.2.4 租户配额与用量看板静默失效。
 */
@Slf4j
@Component
public class UsageDirectClient {

    private final WebClient webClient;
    private final boolean enabled;

    public UsageDirectClient(
            @Value("${usage.direct.base-url:http://sunshine-orchestrator}") String baseUrl,
            @Value("${rocketmq.enabled:true}") boolean mqEnabled,
            WebClient.Builder builder) {
        this.enabled = !mqEnabled;
        // orchestrator 是 Nacos 服务名：须继承 @LoadBalanced filter（builder.build() 先固化再 mutate，
        // 避免在共享单例上直接设 baseUrl 污染其他客户端）
        this.webClient = builder.build().mutate()
                .baseUrl(baseUrl)
                .build();
    }

    /** MQ 停用时返回 true（走直写）；失败仅告警不重试——用量允许丢点，不阻塞 LLM 调用 */
    public boolean isEnabled() {
        return enabled;
    }

    public void publish(LlmUsageRecord record) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tenantId", record.tenantId() == null ? "default" : record.tenantId());
        body.put("userId", record.userId());
        body.put("model", record.model());
        body.put("callSite", record.callSite());
        body.put("runId", record.runId());
        body.put("roundId", record.roundId());
        body.put("stream", record.stream());
        body.put("promptTokens", record.promptTokens());
        body.put("completionTokens", record.completionTokens());
        body.put("totalTokens", record.totalTokens());
        body.put("estimated", record.estimated());
        body.put("requestAtEpochMillis", record.requestAtEpochMillis());
        webClient.post()
                .uri("/internal/usage/records")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .retrieve()
                .bodyToMono(String.class)
                .timeout(Duration.ofSeconds(3))
                .doOnSuccess(v -> log.debug("[LlmUsage] 直写成功 model={} total={}",
                        record.model(), record.totalTokens()))
                .doOnError(e -> log.warn("[LlmUsage] 直写失败（允许丢点）model={}: {}",
                        record.model(), e.getMessage()))
                .subscribe();
    }
}
