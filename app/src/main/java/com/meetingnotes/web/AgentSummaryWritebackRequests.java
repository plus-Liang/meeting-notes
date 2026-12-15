package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 汇总卡写回的**请求体白名单校验**（从 {@link AgentSummaryWritebackService} 拆出，顺序/文案/错误码不变）。
 *
 * <p>校验顺序（写死）：① 非对象 / 未知键 → 400；② task_id 必须是正整数；
 * ③ action_ids 必须是非空数组（未勾选 → 400 固定文案），元素文本/整数、去空白、去重、上限 50；
 * ④ expected_updated_at 可缺省；给了就必须是带时区的 ISO-8601（解析失败 → 400）。
 */
final class AgentSummaryWritebackRequests {

    private static final Logger log = LoggerFactory.getLogger(AgentSummaryWritebackRequests.class);

    private AgentSummaryWritebackRequests() {
    }

    /** 解析后的写回请求（controller 已做请求体大小闸；这里只做字段校验）。 */
    record Request(long taskId, List<String> actionIds, String expectedUpdatedAt) {
    }

    static Request parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!AgentSummaryWritebackContract.INPUT_KEYS.contains(key)) {
                throw invalid("不支持的输入字段：" + abbreviate(key));
            }
        }

        JsonNode taskNode = body.get("task_id");
        if (taskNode == null || !taskNode.isIntegralNumber() || !taskNode.canConvertToLong()
                || taskNode.asLong() <= 0) {
            throw invalid("task_id 必须是正整数");
        }
        long taskId = taskNode.asLong();

        List<String> actionIds = parseActionIds(body.get("action_ids"));

        JsonNode expectedNode = body.get("expected_updated_at");
        String expected = null;
        if (expectedNode != null && !expectedNode.isNull()) {
            if (!expectedNode.isTextual() || expectedNode.asText().trim().isEmpty()) {
                throw invalid("expected_updated_at 必须是字符串");
            }
            expected = expectedNode.asText().trim();
            if (expected.length() > AgentSummaryWritebackContract.MAX_TIMESTAMP_CHARS) {
                throw invalid("expected_updated_at 过长");
            }
            AgentSummaryWritebackService.parseTimestamp(expected); // 形状不对尽早 400（不把野串留到比较阶段）
        }
        return new Request(taskId, actionIds, expected);
    }

    private static List<String> parseActionIds(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            throw new ApiException(400, AgentSummaryWritebackContract.CODE_NO_SELECTION,
                    AgentSummaryWritebackContract.MSG_NO_SELECTION);
        }
        if (node.size() > AgentSummaryWritebackContract.MAX_ACTION_IDS) {
            throw invalid("单次最多写回 " + AgentSummaryWritebackContract.MAX_ACTION_IDS + " 条行动项");
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (JsonNode value : node) {
            String id;
            if (value != null && value.isTextual()) {
                id = value.asText().trim();
            } else if (value != null && value.isIntegralNumber() && value.canConvertToLong()) {
                id = value.asText();
            } else {
                throw invalid("action_ids 只能包含字符串或整数 id");
            }
            if (id.isEmpty()) {
                throw invalid("action_ids 不能包含空值");
            }
            if (id.length() > AgentSummaryWritebackContract.MAX_ACTION_ID_CHARS) {
                throw invalid("action_ids 单项过长");
            }
            unique.add(id);
        }
        return List.copyOf(unique);
    }

    private static ApiException invalid(String reason) {
        log.info("汇总卡写回请求不合法：{}", reason);
        return new ApiException(400, AgentSummaryCardContract.CODE_INVALID_PARAM,
                AgentSummaryCardContract.MSG_INVALID_PARAM);
    }

    private static String abbreviate(String value) {
        String text = value == null ? "" : value;
        return text.length() <= 40 ? text : text.substring(0, 40);
    }
}
