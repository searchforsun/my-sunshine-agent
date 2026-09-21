package com.sunshine.llm.usage;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.core.RocketMQClientTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 用量记录发布（topic=llm-usage）。MQ 停用（rocketmq.enabled=false）或发送失败时，
 * 降级为 UsageDirectClient 直推 orchestrator 落库，保证 5.2 用量/配额链路不断流。
 * 模式对齐 orchestrator AuditPublisher：@Autowired(required=false) 注入避免无 rocketmq 配置时装配失败。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UsagePublisher {

    private final LlmUsageProperties properties;
    private final ObjectMapper objectMapper;
    private final UsageDirectClient directClient;

    /** MQ 降级开关（与消费端装配同源）：false 时走直写，不触发 producer 懒建连的 3s 超时 */
    @Value("${rocketmq.enabled:true}")
    private boolean mqEnabled;

    @Autowired(required = false)
    private RocketMQClientTemplate rocketMQClientTemplate;

    public void publish(LlmUsageRecord record) {
        if (!properties.isEnabled() || record == null) {
            return;
        }
        if (mqEnabled && rocketMQClientTemplate != null) {
            try {
                String json = objectMapper.writeValueAsString(record);
                rocketMQClientTemplate.syncSendNormalMessage(properties.getTopic(), json);
                log.info("[LlmUsage] sent model={} callSite={} stream={}",
                        record.model(), record.callSite(), record.stream());
                return;
            } catch (Throwable e) {
                log.warn("[LlmUsage] MQ 发送失败，降级直写: {}", e.toString());
            }
        }
        if (directClient.isEnabled()) {
            directClient.publish(record);
            return;
        }
        log.info("[LlmUsage] record model={} prompt={} completion={} total={} estimated={}",
                record.model(), record.promptTokens(), record.completionTokens(),
                record.totalTokens(), record.estimated());
    }
}
