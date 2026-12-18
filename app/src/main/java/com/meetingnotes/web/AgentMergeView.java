package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * P1a：A 侧「两条回答合并」结果的**白名单视图**。
 *
 * <p>B 的输出顶层固定为 {@code summary/sources/notes/stats}；A 不原样透传：
 * 多余键丢弃，来源 {@code task_id} 非正整数丢弃。这样即使 B 未来多回内部字段，浏览器也看不到。
 *
 * <p>与 {@link AgentSessionView} 分开的原因：合并结果是只读快照，不能改既有单条会话的响应形状。
 */
public record AgentMergeView(
        String summary,
        List<Source> sources,
        List<String> notes,
        Stats stats) {

    /** 来源：材料 id + 可选段号 + 可选引用（与单条会话同口径）。 */
    public record Source(Long taskId, Integer turn, String quote) {
    }

    /** 合并统计：两条会话、来源数。 */
    public record Stats(Integer sessions, Integer sources) {
    }

    public static AgentMergeView from(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw badResponse();
        }
        return new AgentMergeView(
                text(node, "summary") == null ? "" : text(node, "summary"),
                sources(node),
                notes(node),
                stats(node));
    }

    /** 来源：只收 {@code {task_id>0, turn>0|null, quote<=200}}，按 (task_id,turn) 去重保序。 */
    private static List<Source> sources(JsonNode node) {
        List<Source> sources = new ArrayList<>();
        JsonNode array = node.get("sources");
        if (array == null || !array.isArray()) {
            return List.of();
        }
        for (JsonNode raw : array) {
            if (sources.size() >= AgentSessionContract.MERGE_SOURCE_LIMIT) {
                break;
            }
            if (raw == null || !raw.isObject()) {
                continue;
            }
            Long taskId = longOrNumericString(raw, "task_id");
            if (taskId == null || taskId <= 0) {
                continue;
            }
            Integer rawTurn = intOrNull(raw, "turn");
            final Integer turn = rawTurn == null || rawTurn <= 0 ? null : rawTurn;
            String quote = text(raw, "quote");
            if (quote != null && quote.length() > 200) {
                quote = quote.substring(0, 200);
            }
            boolean duplicated = sources.stream().anyMatch(
                    existing -> existing.taskId().equals(taskId)
                            && java.util.Objects.equals(existing.turn(), turn));
            if (!duplicated) {
                sources.add(new Source(taskId, turn, quote));
            }
        }
        return List.copyOf(sources);
    }

    private static List<String> notes(JsonNode node) {
        JsonNode array = node.get("notes");
        if (array == null || !array.isArray()) {
            return List.of();
        }
        List<String> notes = new ArrayList<>();
        for (JsonNode note : array) {
            if (note != null && note.isTextual() && !note.asText().isBlank()) {
                notes.add(note.asText());
            }
        }
        return List.copyOf(notes);
    }

    private static Stats stats(JsonNode node) {
        JsonNode raw = node.get("stats");
        if (raw == null || !raw.isObject()) {
            return null;
        }
        return new Stats(
                intOrNull(raw, "sessions"),
                intOrNull(raw, "sources"));
    }

    private static ApiException badResponse() {
        return new ApiException(502, AgentSessionContract.CODE_AGENT_BAD_RESPONSE,
                AgentSessionContract.MSG_AGENT_BAD_RESPONSE);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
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

}
