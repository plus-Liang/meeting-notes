package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** D-426：从 AgentSessionRequestValidator 拆出的合并入参校验（行为与文案不变）。 */
final class AgentSessionMergeValidator {

    private AgentSessionMergeValidator() {
    }

    /** P1a 合并入参：恰好两条会话 id（已小写）+ 可选问题（空白按未传）。 */
    record MergeInput(List<String> sessionIds, String question) {
    }

    /**
     * P1a 合并请求体白名单：只认 {@code session_ids} + 可选的 {@code question}。
     * 出现其它键（含 {@code user_id}）、不是恰好两条、同一条、形状不符 → 400。
     */
    static MergeInput validateMerge(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw AgentSessionRequestValidator.invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!AgentSessionContract.MERGE_INPUT_KEYS.contains(key)) {
                throw AgentSessionRequestValidator.invalid("不支持的输入字段：" + AgentSessionRequestValidator.abbreviate(key));
            }
        }
        List<String> sessionIds = parseMergeSessionIds(body.get("session_ids"));
        String question = null;
        JsonNode questionNode = body.get("question");
        if (questionNode != null && !questionNode.isNull()) {
            if (!questionNode.isTextual()) {
                throw AgentSessionRequestValidator.invalid("question 必须是字符串");
            }
            String text = questionNode.asText().trim();
            if (!text.isEmpty()) {
                if (text.length() > AgentSessionContract.MAX_QUESTION_CHARS) {
                    throw AgentSessionRequestValidator.invalid("question 超过 " + AgentSessionContract.MAX_QUESTION_CHARS + " 字符");
                }
                question = text;
            }
        }
        return new MergeInput(sessionIds, question);
    }

    private static List<String> parseMergeSessionIds(JsonNode node) {
        if (node == null || !node.isArray()
                || node.size() != AgentSessionContract.MERGE_SESSIONS) {
            throw AgentSessionRequestValidator.invalid("session_ids 必须恰好 " + AgentSessionContract.MERGE_SESSIONS + " 条");
        }
        List<String> ids = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            if (item == null || !item.isTextual()) {
                throw AgentSessionRequestValidator.invalid("session_ids 的每一项必须是会话 id");
            }
            String id = item.asText().trim().toLowerCase(Locale.ROOT);
            if (!id.matches(AgentSessionController.SESSION_ID_PATTERN)) {
                throw AgentSessionRequestValidator.invalid("session_ids 的每一项必须是 32 位会话 id");
            }
            if (ids.contains(id)) {
                throw AgentSessionRequestValidator.invalid("session_ids 不能是同一条会话");
            }
            ids.add(id);
        }
        return List.copyOf(ids);
    }
}
