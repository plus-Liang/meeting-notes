package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;

import java.util.ArrayList;
import java.util.List;

/**
 * P3b：知识库回答的**白名单视图**（A 不原样透传 B 的响应）。
 *
 * <p>B 的输出顶层固定为 {@code answer/sources/stats}；A 按字段白名单重建：
 * 多余键丢弃；{@code sources} 只保留 {@code task_id>0} 与可选 {@code quote<=200}，
 * 并按 {@code task_id} 去重（同一材料只留第一条）；{@code stats} 只认六个已知数字/布尔键。
 * 这样 B 未来多回 debug/reason/正文也到不了浏览器。
 */
public record AgentKnowledgeView(String answer, List<Source> sources, Stats stats) {

    /** 一条来源：材料 id + 可选原文引用（不含全文/段号）。 */
    public record Source(Long taskId, String quote) {
    }

    /** 检索/作答统计（全部为可空数字，缺字段不猜 0）。 */
    public record Stats(Integer materials, Integer matched, Integer cited,
                        Integer llmCalls, Integer totalTokens, Boolean cached,
                        Integer rerankCalls, Boolean rerankApplied,
                        Boolean embeddingUsed, Integer embeddingCached) {
    }

    public static AgentKnowledgeView from(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw badResponse();
        }
        String answer = text(node, "answer");
        if (answer == null || answer.isBlank()) {
            throw badResponse();
        }
        return new AgentKnowledgeView(
                clipped(answer, AgentKnowledgeContract.MAX_ANSWER_CHARS),
                sources(node),
                stats(node));
    }

    /** 来源：只收 {@code {task_id>0, quote<=200}}，按 task_id 去重保序。 */
    private static List<Source> sources(JsonNode node) {
        List<Source> sources = new ArrayList<>();
        JsonNode array = node.get("sources");
        if (array == null || !array.isArray()) {
            return List.of();
        }
        for (JsonNode raw : array) {
            if (sources.size() >= AgentKnowledgeContract.MAX_SOURCES) {
                break;
            }
            if (raw == null || !raw.isObject()) {
                continue;
            }
            Long taskId = longOrNumericString(raw, "task_id");
            if (taskId == null || taskId <= 0) {
                continue;
            }
            String quote = text(raw, "quote");
            if (quote != null) {
                quote = clipped(quote, AgentKnowledgeContract.MAX_QUOTE_CHARS);
            }
            final Long id = taskId;
            boolean duplicated = sources.stream().anyMatch(existing -> existing.taskId().equals(id));
            if (!duplicated) {
                sources.add(new Source(taskId, quote));
            }
        }
        return List.copyOf(sources);
    }

    private static Stats stats(JsonNode node) {
        JsonNode raw = node.get("stats");
        if (raw == null || !raw.isObject()) {
            return null;
        }
        return new Stats(
                intOrNull(raw, "materials"),
                intOrNull(raw, "matched"),
                intOrNull(raw, "cited"),
                intOrNull(raw, "llm_calls"),
                intOrNull(raw, "total_tokens"),
                boolOrNull(raw, "cached"),
                intOrNull(raw, "rerank_calls"),
                boolOrNull(raw, "rerank_applied"),
                boolOrNull(raw, "embedding_used"),
                intOrNull(raw, "embedding_cached"));
    }

    private static ApiException badResponse() {
        return new ApiException(502, AgentKnowledgeContract.CODE_AGENT_BAD_RESPONSE,
                AgentKnowledgeContract.MSG_AGENT_BAD_RESPONSE);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static String clipped(String value, int limit) {
        return value.length() > limit ? value.substring(0, limit) : value;
    }

    private static Integer intOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isIntegralNumber() && value.canConvertToInt() ? value.asInt() : null;
    }

    private static Long longOrNumericString(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value != null && value.isIntegralNumber() && value.canConvertToLong()) {
            return value.asLong();
        }
        if (value != null && value.isTextual() && value.asText().trim().matches("\\d{1,18}")) {
            return Long.parseLong(value.asText().trim());
        }
        return null;
    }

    private static Boolean boolOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isBoolean() ? value.asBoolean() : null;
    }
}