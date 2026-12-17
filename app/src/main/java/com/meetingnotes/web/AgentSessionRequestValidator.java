package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * Agent 会话代理面的**请求体白名单校验**（从 {@link AgentSessionController} 拆出，顺序/文案/错误码不变）。
 *
 * <p>三种形态三选一：单材料（task_id + goal）、多选（material_ids + question）、
 * 集合（collection_id + question）；混用或出现其它键（含 user_id）一律 400。
 */
final class AgentSessionRequestValidator {

    private static final Logger log = LoggerFactory.getLogger(AgentSessionRequestValidator.class);

    private AgentSessionRequestValidator() {
    }

    /** 校验后的入参：单材料（taskId+goal）、多选（materialIds+question）或集合（collectionId+question），三选一。 */
    record ValidatedInput(Long taskId, List<Long> materialIds, Long collectionId,
    String question, String goal, String conversationId) {

        boolean multi() {
            return materialIds != null;
        }

        boolean collection() {
            return collectionId != null;
        }

        /** D-381：不选材料的自由提问（自动检索材料）。 */
        boolean auto() {
            return taskId == null && materialIds == null && collectionId == null && question != null;
        }
    }

    /** P1a 合并入参：恰好两条会话 id（已小写）+ 可选问题（空白按未传）。 */
    record MergeInput(List<String> sessionIds, String question) {
    }

    static int parseLimit(String limit) {
        String text = limit == null ? "" : limit.trim();
        if (text.isEmpty()) {
            return AgentSessionContract.MAX_HISTORY_LIMIT;
        }
        if (!text.matches("\\d{1,3}")) {
            throw invalid("limit 必须是正整数");
        }
        int value;
        try {
            value = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw invalid("limit 必须是正整数");
        }
        if (value < 1 || value > AgentSessionContract.MAX_HISTORY_LIMIT) {
            throw invalid("limit 必须在 1.." + AgentSessionContract.MAX_HISTORY_LIMIT + " 之间");
        }
        return value;
    }

    /**
     * P1a 合并请求体白名单：只认 {@code session_ids} + 可选的 {@code question}。
     * 出现其它键（含 {@code user_id}）、不是恰好两条、同一条、形状不符 → 400。
     */
    static MergeInput validateMerge(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!AgentSessionContract.MERGE_INPUT_KEYS.contains(key)) {
                throw invalid("不支持的输入字段：" + abbreviate(key));
            }
        }
        List<String> sessionIds = parseMergeSessionIds(body.get("session_ids"));
        String question = null;
        JsonNode questionNode = body.get("question");
        if (questionNode != null && !questionNode.isNull()) {
            if (!questionNode.isTextual()) {
                throw invalid("question 必须是字符串");
            }
            String text = questionNode.asText().trim();
            if (!text.isEmpty()) {
                if (text.length() > AgentSessionContract.MAX_QUESTION_CHARS) {
                    throw invalid("question 超过 " + AgentSessionContract.MAX_QUESTION_CHARS + " 字符");
                }
                question = text;
            }
        }
        return new MergeInput(sessionIds, question);
    }

    private static List<String> parseMergeSessionIds(JsonNode node) {
        if (node == null || !node.isArray()
                || node.size() != AgentSessionContract.MERGE_SESSIONS) {
            throw invalid("session_ids 必须恰好 " + AgentSessionContract.MERGE_SESSIONS + " 条");
        }
        List<String> ids = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            if (item == null || !item.isTextual()) {
                throw invalid("session_ids 的每一项必须是会话 id");
            }
            String id = item.asText().trim().toLowerCase(Locale.ROOT);
            if (!id.matches(AgentSessionController.SESSION_ID_PATTERN)) {
                throw invalid("session_ids 的每一项必须是 32 位会话 id");
            }
            if (ids.contains(id)) {
                throw invalid("session_ids 不能是同一条会话");
            }
            ids.add(id);
        }
        return List.copyOf(ids);
    }

    /**
     * 请求体白名单校验：单材料只认 {@code task_id} + {@code goal}；多选只认
     * {@code material_ids} + {@code question}（+ 可省略的 {@code goal=ask}）；集合只认
     * {@code collection_id} + {@code question}（+ 可省略的 {@code goal=ask}）。三种形态混用 → 400。
     * 出现任何其它键（含 {@code user_id}）→ 400。
     */
    static ValidatedInput validate(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!AgentSessionContract.ALLOWED_INPUT_KEYS.contains(key)) {
                throw invalid("不支持的输入字段：" + abbreviate(key));
            }
        }
        boolean hasTask = body.has("task_id");
        boolean hasMaterials = body.has("material_ids");
        boolean hasCollection = body.has("collection_id");
        String conversationId = parseConversationId(body.get("conversation_id"));
        int modes = (hasTask ? 1 : 0) + (hasMaterials ? 1 : 0) + (hasCollection ? 1 : 0);
        if (modes > 1) {
            throw invalid("task_id、material_ids、collection_id 只能三选一");
        }
        if (hasCollection) {
            return validateCollection(body, conversationId);
        }
        if (hasMaterials) {
            return validateMulti(body, conversationId);
        }
        if (body.has("question")) {
            if (hasTask) {
                throw invalid("单材料模式不接受 question");
            }
            // D-381：不选材料的自由提问 → 自动检索材料
            return validateAuto(body, conversationId);
        }
        long taskId = parseTaskId(body.get("task_id"));
        String goal = parseGoal(body.get("goal"));
        return new ValidatedInput(taskId, null, null, null, goal, conversationId);
    }

    /** 多选形态：material_ids（1..5、去重、正整数）+ question（非空、≤500）+ goal 固定 ask。 */
    private static ValidatedInput validateMulti(JsonNode body, String conversationId) {
        List<Long> materialIds = parseMaterialIds(body.get("material_ids"));
        String question = parseQuestion(body.get("question"));
        JsonNode goalNode = body.get("goal");
        if (goalNode != null && !goalNode.isNull()) {
            String goal = goalNode.isTextual() ? goalNode.asText().trim() : "";
            if (!AgentSessionContract.GOAL_ASK.equals(goal)) {
                throw invalid("多选模式的 goal 只支持 ask");
            }
        }
        return new ValidatedInput(null, materialIds, null, question, AgentSessionContract.GOAL_ASK,
                conversationId);
    }

    /**
     * P3a 集合形态：{@code collection_id}（正整数）+ {@code question}（非空、≤500）+ goal 固定 ask。
     * 成员解析放在 controller 的预检（先归属 404、再空集合 409）。
     */
    private static ValidatedInput validateCollection(JsonNode body, String conversationId) {
        long collectionId = parseCollectionId(body.get("collection_id"));
        String question = parseQuestion(body.get("question"));
        JsonNode goalNode = body.get("goal");
        if (goalNode != null && !goalNode.isNull()) {
            String goal = goalNode.isTextual() ? goalNode.asText().trim() : "";
            if (!AgentSessionContract.GOAL_ASK.equals(goal)) {
                throw invalid("集合模式的 goal 只支持 ask");
            }
        }
        return new ValidatedInput(null, null, collectionId, question, AgentSessionContract.GOAL_ASK,
                conversationId);
    }

    /** D-381 自动检索形态：只认 {@code question}（+ 可选 goal=ask / conversation_id）。 */
    private static ValidatedInput validateAuto(JsonNode body, String conversationId) {
        String question = parseQuestion(body.get("question"));
        JsonNode goalNode = body.get("goal");
        if (goalNode != null && !goalNode.isNull()) {
            String goal = goalNode.isTextual() ? goalNode.asText().trim() : "";
            if (!AgentSessionContract.GOAL_ASK.equals(goal)) {
                throw invalid("自动检索模式的 goal 只支持 ask");
            }
        }
        return new ValidatedInput(null, null, null, question, AgentSessionContract.GOAL_ASK,
                conversationId);
    }

    private static long parseCollectionId(JsonNode node) {
        return parseCollectionIdValue(node);
    }

    /** D-376：可选会话 id；1..64 个 [A-Za-z0-9_-]，其它一律 400。 */
    private static String parseConversationId(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw invalid("conversation_id 必须是字符串");
        }
        String text = node.asText().trim();
        if (text.isEmpty()
                || text.length() > AgentSessionContract.MAX_CONVERSATION_ID_CHARS
                || !text.matches("[A-Za-z0-9_-]+")) {
            throw invalid("conversation_id 必须是 1.."
                    + AgentSessionContract.MAX_CONVERSATION_ID_CHARS + " 个字母/数字/下划线/短横线");
        }
        return text;
    }

    private static long parseCollectionIdValue(JsonNode node) {
        if (node == null || node.isNull()) {
            throw invalid("collection_id 缺失");
        }
        long value;
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            value = node.asLong();
        } else if (node.isTextual() && node.asText().trim().matches("\\d{1,18}")) {
            value = Long.parseLong(node.asText().trim());
        } else {
            throw invalid("collection_id 必须是正整数");
        }
        if (value <= 0) {
            throw invalid("collection_id 必须是正整数");
        }
        return value;
    }

    private static List<Long> parseMaterialIds(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw invalid("material_ids 必须是数组");
        }
        if (node.size() < 1 || node.size() > AgentSessionContract.MAX_MATERIALS) {
            throw invalid("material_ids 必须为 1.." + AgentSessionContract.MAX_MATERIALS + " 条");
        }
        List<Long> ids = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            long value;
            if (item != null && item.isIntegralNumber() && item.canConvertToLong()) {
                value = item.asLong();
            } else if (item != null && item.isTextual()
                    && item.asText().trim().matches("\\d{1,18}")) {
                value = Long.parseLong(item.asText().trim());
            } else {
                throw invalid("material_ids 的每一项必须是正整数");
            }
            if (value <= 0) {
                throw invalid("material_ids 的每一项必须是正整数");
            }
            if (ids.contains(value)) {
                throw invalid("material_ids 不能重复");
            }
            ids.add(value);
        }
        return List.copyOf(ids);
    }

    private static String parseQuestion(JsonNode node) {
        if (node == null || !node.isTextual()) {
            throw invalid("question 缺失");
        }
        String question = node.asText().trim();
        if (question.isEmpty()) {
            throw invalid("question 不能为空");
        }
        if (question.length() > AgentSessionContract.MAX_QUESTION_CHARS) {
            throw invalid("question 超过 " + AgentSessionContract.MAX_QUESTION_CHARS + " 字符");
        }
        return question;
    }

    private static long parseTaskId(JsonNode node) {
        if (node == null || node.isNull()) {
            throw invalid("task_id 缺失");
        }
        long value;
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            value = node.asLong();
        } else if (node.isTextual() && node.asText().trim().matches("\\d{1,18}")) {
            value = Long.parseLong(node.asText().trim());
        } else {
            throw invalid("task_id 必须是正整数");
        }
        if (value <= 0) {
            throw invalid("task_id 必须是正整数");
        }
        return value;
    }

    private static String parseGoal(JsonNode node) {
        String goal = node != null && node.isTextual() ? node.asText().trim() : "";
        if (goal.isEmpty()) {
            throw invalid("goal 缺失");
        }
        if (!AgentSessionContract.GOALS.contains(goal)) {
            log.info("agent session 被拒：goal 不在白名单（{}）", abbreviate(goal));
            throw new ApiException(400, AgentSessionContract.CODE_UNSUPPORTED_GOAL,
                    AgentSessionContract.MSG_UNSUPPORTED_GOAL);
        }
        return goal;
    }

    /** 400 INVALID_PARAM：对外固定文案，具体原因只进日志（截断，不反射用户输入全文）。 */
    private static ApiException invalid(String reason) {
        log.info("agent session 请求不合法：{}", reason);
        return new ApiException(400, AgentSessionContract.CODE_INVALID_PARAM,
                AgentSessionContract.MSG_INVALID_PARAM);
    }

    private static String abbreviate(String value) {
        String text = value == null ? "" : value;
        return text.length() <= 40 ? text : text.substring(0, 40);
    }
}
