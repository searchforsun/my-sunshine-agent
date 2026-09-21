package com.sunshine.orchestrator.model;

import java.util.Set;

/** 思考深度值域（OpenAI reasoning_effort）：写侧落库校验与读侧请求归一的单一事实来源 */
public final class ReasoningEffortValues {

    public static final Set<String> ALL = Set.of("minimal", "low", "medium", "high");

    private ReasoningEffortValues() {
    }
}
