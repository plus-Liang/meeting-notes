package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 「只追加 + 去重」的待办合并（从 {@link AgentSummaryWritebackService} 拆出，语义不变）：
 * 已有 todos 原样保留；选中项按 what+who+when 去重（已存在 → skipped）；
 * 新项写 {@code action/owner/deadline/done/source/confirmation/source_task_id/evidence}。
 */
final class AgentSummaryTodoAppender {

    /** what+who+when 去重键的分隔符（不可见控制符，正常文本不会出现）。 */
    private static final String KEY_SEPARATOR = "\u0001";

    private AgentSummaryTodoAppender() {
    }

    /** 追加统计（测试直接断言；{@code json} 是要写回的完整数组文本）。 */
    record AppendResult(String json, int added, int skipped, int total) {
    }

    /**
     * 只追加：已有 todos 原样保留；选中项按 what+who+when 去重（已存在 → skipped）；
     * 新项写 {@code action/owner/deadline/done/source/confirmation/source_task_id/evidence}。
     *
     * @param todos    目标任务的待办数组（会被修改）
     * @param selected 用户勾选的卡内行动项（顺序 = 请求顺序）
     * @param cardId   汇总卡 id（写入 source）
     * @param mapper   ObjectMapper（建 ObjectNode）
     */
    static AppendResult append(ArrayNode todos, List<AgentSessionView.ActionItem> selected,
                               long cardId, ObjectMapper mapper) {
        Set<String> existingKeys = new LinkedHashSet<>();
        for (JsonNode todo : todos) {
            if (todo != null && todo.isObject()) {
                existingKeys.add(dedupKey(
                        textOrEmpty(todo, "action"), textOrEmpty(todo, "owner"),
                        textOrEmpty(todo, "deadline")));
            }
        }
        int added = 0;
        int skipped = 0;
        for (AgentSessionView.ActionItem item : selected) {
            String what = trimToNull(item.what());
            if (what == null) {
                skipped++; // 卡内空 what（模型产物异常）不写空待办
                continue;
            }
            String who = trimToNull(item.who());
            String when = trimToNull(item.when());
            String key = dedupKey(what, who, when);
            if (!existingKeys.add(key)) {
                skipped++;
                continue;
            }
            ObjectNode todo = mapper.createObjectNode();
            todo.put("action", what);
            putNullable(todo, "owner", who);
            putNullable(todo, "deadline", when);
            todo.put("done", false);
            todo.put("source", AgentSummaryWritebackContract.SOURCE_PREFIX + cardId);
            todo.put("confirmation", AgentSummaryWritebackContract.CONFIRMATION_PENDING);
            String sourceTaskId = trimToNull(item.sourceTaskId());
            if (sourceTaskId != null) {
                todo.put("source_task_id", clip(sourceTaskId, 128));
            } else {
                todo.putNull("source_task_id");
            }
            String evidence = trimToNull(item.evidence());
            if (evidence != null) {
                todo.put("evidence", clip(evidence, 1000));
            }
            todos.add(todo);
            added++;
        }
        return new AppendResult(todos.toString(), added, skipped, todos.size());
    }

    /** 去重键：trim 后比较；null 与空串等价（老数据的 null 字段不会把重复项放进来）。 */
    static String dedupKey(String what, String who, String when) {
        return normalize(what) + KEY_SEPARATOR + normalize(who) + KEY_SEPARATOR + normalize(when);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    private static String textOrEmpty(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : "";
    }

    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        return text.isEmpty() ? null : text;
    }

    private static String clip(String value, int limit) {
        return value.length() <= limit ? value : value.substring(0, limit);
    }
}
