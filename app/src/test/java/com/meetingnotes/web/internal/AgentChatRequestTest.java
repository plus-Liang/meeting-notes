package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * P5-C2：内部 LLM 代理请求体的边界矩阵（纯解析，不碰 DB/模型）。
 *
 * <p>覆盖卡面写死的每一项：user_id 一致性、task_id 形状、messages 1..20、role 白名单、
 * content 非空且 ≤8000、max_tokens 1..8192、temperature 0..0.7；非法一律 400 {@code INVALID_PARAM}。
 * max_tokens 上限 8192：用户 2026-12-11 批准从 4096 放宽（推理 token 占满 4096 会截断 JSON），
 * 边界用例固定为 8192 允许、8193 拒绝。
 */
class AgentChatRequestTest {

    private static final long USER = 2L;
    private static final long TASK = 9L;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /* ---------------- 合法 ---------------- */

    @Test
    void validRequestIsParsed() throws Exception {
        AgentChatRequest.Parsed parsed = parse("""
                {"user_id":2,"task_id":9,
                 "messages":[{"role":"system","content":"你是助手"},
                             {"role":"user","content":"总结这场会"},
                             {"role":"assistant","content":"好的"}],
                 "max_tokens":8192,"temperature":0.7}
                """, USER);

        assertEquals(USER, parsed.userId());
        assertEquals(TASK, parsed.taskId());
        assertEquals(3, parsed.messages().size());
        assertEquals("system", parsed.messages().get(0).role());
        assertEquals(8192, parsed.maxTokens());
        assertEquals(0.7, parsed.temperature(), 1e-9);
    }

    @Test
    void boundaryValuesPass() throws Exception {
        String maxMessages = messages(20, "x");
        AgentChatRequest.Parsed parsed = parse(body(USER, TASK, maxMessages, 1, 0), USER);
        assertEquals(20, parsed.messages().size());
        assertEquals(1, parsed.maxTokens());
        assertEquals(0, parsed.temperature(), 1e-9);

        AgentChatRequest.Parsed max = parse(body(USER, TASK, messages(1, "x".repeat(8000)), 8192, 0.7), USER);
        assertEquals(8192, max.maxTokens());
        assertEquals(8000, max.messages().get(0).content().length());
    }

    /* ---------------- user_id / task_id ---------------- */

    @Test
    void userIdMustEqualHeaderUserId() throws Exception {
        assertInvalid(body(3, TASK, messages(1, "x"), 10, 0.1), "user_id 必须等于 X-User-Id");
    }

    @Test
    void missingOrMalformedUserIdIs400() throws Exception {
        assertInvalid("{\"task_id\":9,\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],"
                + "\"max_tokens\":10,\"temperature\":0}", "user_id 必须是整数");
        assertInvalid(body(0, TASK, messages(1, "x"), 10, 0.1), null);
        assertInvalid(body(-1, TASK, messages(1, "x"), 10, 0.1), null);
        assertInvalid("{\"user_id\":\"2\",\"task_id\":9,"
                + "\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],\"max_tokens\":10,\"temperature\":0}", null);
    }

    @Test
    void missingOrMalformedTaskIdIs400() throws Exception {
        assertInvalid("{\"user_id\":2,\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],"
                + "\"max_tokens\":10,\"temperature\":0}", null);
        assertInvalid(body(USER, 0, messages(1, "x"), 10, 0.1), null);
        assertInvalid("{\"user_id\":2,\"task_id\":9.5,\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],"
                + "\"max_tokens\":10,\"temperature\":0}", null);
    }

    /* ---------------- messages / role / content ---------------- */

    @Test
    void messageCountMustBeOneToTwenty() throws Exception {
        assertInvalid(body(USER, TASK, "[]", 10, 0.1), "messages 必须为 1..20 条");
        assertInvalid(body(USER, TASK, messages(21, "x"), 10, 0.1), "messages 必须为 1..20 条");
        assertInvalid("{\"user_id\":2,\"task_id\":9,\"messages\":{},\"max_tokens\":10,\"temperature\":0}",
                "messages 必须是数组");
    }

    @Test
    void roleMustBeWhitelisted() throws Exception {
        for (String role : new String[]{"tool", "USER", "", null}) {
            String roleJson = role == null ? "null" : "\"" + role + "\"";
            assertInvalid("{\"user_id\":2,\"task_id\":9,\"messages\":[{\"role\":" + roleJson
                    + ",\"content\":\"x\"}],\"max_tokens\":10,\"temperature\":0}", null);
        }
        assertInvalid("{\"user_id\":2,\"task_id\":9,\"messages\":[{\"content\":\"x\"}],"
                + "\"max_tokens\":10,\"temperature\":0}", null);
    }

    @Test
    void contentMustBeNonEmptyStringWithinLimit() throws Exception {
        assertInvalid("{\"user_id\":2,\"task_id\":9,\"messages\":[{\"role\":\"user\"}],"
                + "\"max_tokens\":10,\"temperature\":0}", "content 必须是非空字符串");
        assertInvalid(body(USER, TASK, "[{\"role\":\"user\",\"content\":\"\"}]", 10, 0.1), null);
        assertInvalid(body(USER, TASK, "[{\"role\":\"user\",\"content\":\"   \"}]", 10, 0.1), null);
        assertInvalid(body(USER, TASK, "[{\"role\":\"user\",\"content\":123}]", 10, 0.1), null);
        assertInvalid(body(USER, TASK, messages(1, "x".repeat(8001)), 10, 0.1),
                "content 超过 8000 字符上限");
    }

    /* ---------------- max_tokens / temperature ---------------- */

    @Test
    void maxTokensMustBeIntegerInRange() throws Exception {
        for (String value : new String[]{"0", "-1", "8193", "1.5", "\"10\"", "null"}) {
            assertInvalid("{\"user_id\":2,\"task_id\":9,\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],"
                    + "\"max_tokens\":" + value + ",\"temperature\":0}", null);
        }
        assertInvalid("{\"user_id\":2,\"task_id\":9,\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],"
                + "\"temperature\":0}", null);
    }

    @Test
    void temperatureMustBeNumberInRange() throws Exception {
        for (String value : new String[]{"-0.01", "0.71", "1", "\"0.2\"", "true", "null"}) {
            assertInvalid("{\"user_id\":2,\"task_id\":9,\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],"
                    + "\"max_tokens\":10,\"temperature\":" + value + "}", null);
        }
        assertInvalid("{\"user_id\":2,\"task_id\":9,\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],"
                + "\"max_tokens\":10}", null);
    }

    /* ---------------- 请求体形态 ---------------- */

    @Test
    void nonObjectBodyIs400() throws Exception {
        assertThrows(ApiException.class, () -> AgentChatRequest.parse(null, USER));
        for (String body : new String[]{"[]", "\"x\"", "123", "true"}) {
            assertInvalid(body, "请求体必须是 JSON 对象");
        }
    }

    /* ---------------- 夹具 ---------------- */

    private static AgentChatRequest.Parsed parse(String json, long headerUserId) throws Exception {
        JsonNode node = MAPPER.readTree(json);
        return AgentChatRequest.parse(node, headerUserId);
    }

    private static void assertInvalid(String json, String messageContains) throws Exception {
        ApiException e = assertThrows(ApiException.class, () -> parse(json, USER));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        if (messageContains != null) {
            org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains(messageContains),
                    "实际文案：" + e.getMessage());
        }
    }

    private static String messages(int count, String content) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append("{\"role\":\"user\",\"content\":\"").append(content).append("\"}");
        }
        return json.append(']').toString();
    }

    private static String body(long userId, long taskId, String messagesJson, int maxTokens, double temperature) {
        return "{\"user_id\":" + userId + ",\"task_id\":" + taskId + ",\"messages\":" + messagesJson
                + ",\"max_tokens\":" + maxTokens + ",\"temperature\":" + temperature + "}";
    }
}