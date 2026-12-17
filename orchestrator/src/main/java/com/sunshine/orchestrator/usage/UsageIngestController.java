package com.sunshine.orchestrator.usage;

import com.sunshine.common.core.result.R;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用量记录内部落库端点：MQ 停用期间 llm-gateway 直推复用（见 UsageDirectClient）。
 * 与 MQ 消费 {@link LlmUsageConsumer} 汇合到同一写者 {@link LlmUsagePersistService}。
 */
@Slf4j
@RestController
@RequestMapping("/internal/usage")
@RequiredArgsConstructor
public class UsageIngestController {

    private final LlmUsagePersistService persistService;

    @PostMapping("/records")
    public R<Void> ingest(@RequestBody LlmUsageMessage message) {
        persistService.persist(message);
        return R.ok();
    }
}
