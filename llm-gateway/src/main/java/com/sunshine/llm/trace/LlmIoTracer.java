package com.sunshine.llm.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sunshine.llm.model.ChatCompletionRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 记录 LLM 网关入站请求与出站流式分片，便于确认上游是否返回 reasoning_content / tool_calls。
 */
@Slf4j
@Component
public class LlmIoTracer {

    private static final int PREVIEW_CHARS = 120;

    private final ObjectMapper objectMapper;
    private final boolean enabled;

    public LlmIoTracer(
            ObjectMapper objectMapper,
            @Value("${llm.io-trace.enabled:true}") boolean enabled) {
        this.objectMapper = objectMapper;
        this.enabled = enabled;
    }

    public void logRequest(ChatCompletionRequest request) {
        if (!enabled || request == null) {
            return;
        }
        int messageCount = request.getMessages() != null ? request.getMessages().size() : 0;
        int toolCount = request.getTools() != null ? request.getTools().size() : 0;
        String lastUser = lastUserPreview(request);
        log.info("[LLM-IO] request model={} stream={} messages={} tools={} sessionModel={} reasoningEffort={} lastUser={}",
                request.getModel(), request.getStream(), messageCount, toolCount,
                request.getSessionModel(), request.getReasoningEffort(), lastUser);
    }

    public Flux<ServerSentEvent<String>> traceStream(String model, Flux<ServerSentEvent<String>> upstream) {
        if (!enabled) {
            return upstream;
        }
        StreamAccumulator acc = new StreamAccumulator(model);
        return upstream
                .doOnNext(event -> acc.record(event.data()))
                .doOnComplete(acc::logSummary)
                .doOnError(e -> {
                    acc.logSummary();
                    log.warn("[LLM-IO] stream error model={}: {}", model, e.getMessage());
                });
    }

    static String lastUserPreview(ChatCompletionRequest request) {
        if (request.getMessages() == null || request.getMessages().isEmpty()) {
            return "-";
        }
        for (int i = request.getMessages().size() - 1; i >= 0; i--) {
            ChatCompletionRequest.Message msg = request.getMessages().get(i);
            if (msg != null && "user".equals(msg.getRole())) {
                return preview(contentAsString(msg.getContent()));
            }
        }
        ChatCompletionRequest.Message last = request.getMessages().get(request.getMessages().size() - 1);
        return preview(last != null ? contentAsString(last.getContent()) : null);
    }

    private static String contentAsString(Object content) {
        if (content == null) {
            return null;
        }
        return content instanceof String s ? s : String.valueOf(content);
    }

    static String preview(String text) {
        if (text == null || text.isBlank()) {
            return "-";
        }
        String normalized = text.strip().replace('\n', ' ');
        if (normalized.length() <= PREVIEW_CHARS) {
            return normalized;
        }
        return normalized.substring(0, PREVIEW_CHARS) + "...";
    }

    DeltaFields parseDelta(String raw) {
        if (raw == null || raw.isBlank() || "[DONE]".equals(raw.strip())) {
            return DeltaFields.EMPTY;
        }
        String json = raw.strip();
        if (json.startsWith("data:")) {
            json = json.substring(5).strip();
        }
        if (json.isEmpty() || "[DONE]".equals(json)) {
            return DeltaFields.EMPTY;
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode choices = root.get("choices");
            if (choices == null || !choices.isArray() || choices.isEmpty()) {
                return DeltaFields.EMPTY;
            }
            JsonNode choice = choices.get(0);
            JsonNode delta = choice.get("delta");
            if (delta != null && delta.isObject()) {
                return DeltaFields.from(delta);
            }
            JsonNode message = choice.get("message");
            if (message != null && message.isObject()) {
                return DeltaFields.from(message);
            }
        } catch (Exception ignored) {
            if (log.isDebugEnabled()) {
                log.debug("[LLM-IO] skip unparsable chunk: {}", preview(raw));
            }
        }
        return DeltaFields.EMPTY;
    }

    final class StreamAccumulator {
        private final String model;
        private int reasoningChunks;
        private int contentChunks;
        private int reasoningChars;
        private int contentChars;
        private String reasoningPreview = "";
        private String contentPreview = "";
        private final Map<Integer, StringBuilder> toolNames = new LinkedHashMap<>();

        StreamAccumulator(String model) {
            this.model = model;
        }

        void record(String raw) {
            DeltaFields fields = parseDelta(raw);
            if (fields.hasReasoning()) {
                reasoningChunks++;
                reasoningChars += fields.reasoning.length();
                if (reasoningPreview.isEmpty()) {
                    reasoningPreview = preview(fields.reasoning);
                }
                if (log.isDebugEnabled()) {
                    log.debug("[LLM-IO] chunk model={} channel=reasoning text={}",
                            model, preview(fields.reasoning));
                }
            }
            if (fields.hasContent()) {
                contentChunks++;
                contentChars += fields.content.length();
                if (contentPreview.isEmpty()) {
                    contentPreview = preview(fields.content);
                }
                if (log.isDebugEnabled()) {
                    log.debug("[LLM-IO] chunk model={} channel=content text={}",
                            model, preview(fields.content));
                }
            }
            for (ToolCallFragment fragment : fields.toolCallFragments()) {
                if (fragment.nameDelta() != null && !fragment.nameDelta().isEmpty()) {
                    toolNames.computeIfAbsent(fragment.index(), idx -> new StringBuilder())
                            .append(fragment.nameDelta());
                }
                if (log.isDebugEnabled() && fragment.nameDelta() != null && !fragment.nameDelta().isEmpty()) {
                    log.debug("[LLM-IO] chunk model={} channel=tool_call index={} nameFragment={}",
                            model, fragment.index(), preview(fragment.nameDelta()));
                }
            }
        }

        void logSummary() {
            boolean hasReasoning = reasoningChars > 0;
            String toolCallsSummary = formatToolCallsSummary();
            log.info(
                    "[LLM-IO] stream done model={} reasoningChunks={} contentChunks={} "
                            + "reasoningChars={} contentChars={} hasReasoning={} "
                            + "toolCalls={} reasoningPreview={} contentPreview={}",
                    model,
                    reasoningChunks,
                    contentChunks,
                    reasoningChars,
                    contentChars,
                    hasReasoning,
                    toolCallsSummary,
                    hasReasoning ? reasoningPreview : "-",
                    contentChars > 0 ? contentPreview : "-");
        }

        private String formatToolCallsSummary() {
            if (toolNames.isEmpty()) {
                return "-";
            }
            return toolNames.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .map(entry -> entry.getValue().toString())
                    .collect(Collectors.joining(", "));
        }
    }

    record ToolCallFragment(int index, String id, String nameDelta, String argumentsDelta) {
    }

    record DeltaFields(String reasoning, String content, List<ToolCallFragment> toolCallFragments) {
        static final DeltaFields EMPTY = new DeltaFields("", "", List.of());

        static DeltaFields from(JsonNode node) {
            String reasoning = firstNonBlank(
                    text(node, "reasoning_content"),
                    text(node, "reasoning"),
                    text(node, "thinking"),
                    joinReasoningDetails(node.get("reasoning_details")));
            String content = text(node, "content");
            return new DeltaFields(reasoning, content, parseToolCallFragments(node.get("tool_calls")));
        }

        /** MiniMax reasoning_split 流式偶发只给 reasoning_details[].text */
        private static String joinReasoningDetails(JsonNode details) {
            if (details == null || details.isNull()) {
                return "";
            }
            if (details.isTextual()) {
                return details.asText("");
            }
            if (!details.isArray()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : details) {
                if (item == null || item.isNull()) {
                    continue;
                }
                if (item.isTextual()) {
                    sb.append(item.asText(""));
                    continue;
                }
                if (item.isObject()) {
                    JsonNode textNode = item.get("text");
                    if (textNode != null && textNode.isTextual()) {
                        sb.append(textNode.asText(""));
                    }
                }
            }
            return sb.toString();
        }

        private static List<ToolCallFragment> parseToolCallFragments(JsonNode toolCalls) {
            if (toolCalls == null || !toolCalls.isArray() || toolCalls.isEmpty()) {
                return List.of();
            }
            List<ToolCallFragment> fragments = new ArrayList<>();
            for (JsonNode toolCall : toolCalls) {
                if (toolCall == null || !toolCall.isObject()) {
                    continue;
                }
                int index = toolCall.has("index") ? toolCall.get("index").asInt(0) : 0;
                String id = text(toolCall, "id");
                JsonNode function = toolCall.get("function");
                String nameDelta = function != null ? text(function, "name") : "";
                String argumentsDelta = function != null ? text(function, "arguments") : "";
                if (id.isEmpty() && nameDelta.isEmpty() && argumentsDelta.isEmpty()) {
                    continue;
                }
                fragments.add(new ToolCallFragment(index, id, nameDelta, argumentsDelta));
            }
            return fragments;
        }

        boolean hasReasoning() {
            return reasoning != null && !reasoning.isEmpty();
        }

        boolean hasContent() {
            return content != null && !content.isEmpty();
        }

        private static String text(JsonNode node, String field) {
            JsonNode value = node.get(field);
            if (value == null || value.isNull()) {
                return "";
            }
            return value.asText("");
        }

        private static String firstNonBlank(String... values) {
            for (String value : values) {
                if (value != null && !value.isBlank()) {
                    return value;
                }
            }
            return "";
        }
    }
}
