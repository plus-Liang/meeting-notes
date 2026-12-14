package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;

import java.util.ArrayList;
import java.util.List;

/**
 * P1a：A 侧「回答历史」列表的白名单视图。
 *
 * <p>B 的 {@code GET /api/v1/sessions} 只允许这 7 个字段到浏览器：{@code session_id / goal /
 * status / source_task_ids / created_at / summary / has_action_items}。reason/transcript/
 * model 之类的内部字段在 B 侧已经丢弃，这里再做一次结构白名单（A 不原样透传 B 的 JSON）。
 *
 * <p>摘要口径：B 截到 120 字以内；A 再截一次（防止 B 未来放宽），不补造内容。
 * 单条 item 结构不合法 → 跳过该条（列表整体仍可用）；列表体本身不是 {@code {items:[]}}
 * → 502 {@code AGENT_BAD_RESPONSE}，不把半截数据喂给页面。
 */
public record AgentSessionList(List<Item> items) {

    /** 历史列表一项（字段与契约逐条对齐，`summary` 可为空字符串，失败会话没有回答）。 */
    public record Item(String sessionId, String goal, String status, List<Long> sourceTaskIds,
                       String createdAt, String summary, Boolean hasActionItems) {
    }

    /** B 的响应体必须是 {@code {"items":[...]}}。 */
    public static AgentSessionList from(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw badResponse();
        }
        JsonNode array = node.get("items");
        if (array == null || !array.isArray()) {
            throw badResponse();
        }
        List<Item> items = new ArrayList<>();
        for (JsonNode raw : array) {
            Item item = item(raw);
            if (item != null) {
                items.add(item);
            }
        }
        return new AgentSessionList(List.copyOf(items));
    }

    private static Item item(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String sessionId = text(node, "session_id");
        String status = text(node, "status");
        String goal = text(node, "goal");
        if (sessionId == null || sessionId.isBlank() || status == null || goal == null
                || !AgentSessionContract.STATUSES.contains(status)) {
            return null;
        }
        String summary = text(node, "summary");
        if (summary != null && summary.length() > AgentSessionContract.HISTORY_SUMMARY_CHARS) {
            summary = summary.substring(0, AgentSessionContract.HISTORY_SUMMARY_CHARS - 1) + "…";
        }
        JsonNode hasActionItems = node.get("has_action_items");
        return new Item(
                sessionId,
                goal,
                status,
                sourceTaskIds(node),
                text(node, "created_at"),
                summary == null ? "" : summary,
                hasActionItems != null && hasActionItems.isBoolean() ? hasActionItems.asBoolean() : false);
    }

    /** 来源材料 id：只收整型/纯数字字符串，去重保序，缺省空数组。 */
    private static List<Long> sourceTaskIds(JsonNode node) {
        JsonNode array = node.get("source_task_ids");
        if (array == null || !array.isArray()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (JsonNode id : array) {
            Long value = null;
            if (id != null && id.isIntegralNumber() && id.canConvertToLong()) {
                value = id.asLong();
            } else if (id != null && id.isTextual() && id.asText().trim().matches("\\d{1,18}")) {
                value = Long.parseLong(id.asText().trim());
            }
            if (value != null && value > 0 && !ids.contains(value)) {
                ids.add(value);
            }
        }
        return List.copyOf(ids);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static ApiException badResponse() {
        return new ApiException(502, AgentSessionContract.CODE_AGENT_BAD_RESPONSE,
                AgentSessionContract.MSG_AGENT_BAD_RESPONSE);
    }
}