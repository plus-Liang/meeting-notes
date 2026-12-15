package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.config.AgentProxyProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6-C2（t3）：{@link AgentProxyClient} 的**转发契约与落码矩阵**（契约 §2/§3.4/§5.1/§6.5）。
 *
 * <p>桩传输层（{@code Exchange}）不启网络，钉住：
 * ①三个端点的方法/路径/请求体（身份只来自参数，body 带 user_id）；②B 的 2xx 只经白名单重建；
 * ③B 的错误码按 HTTP 状态映射回 A 的冻结码与固定中文（B 的英文 message 不外露）；
 * ④429 带 B 透传的等待秒数（缺省 5）；⑤连接类异常 → 503/504，且**不自动重试**；⑥令牌缺失 → 503 且不发请求。
 */
class AgentProxyClientTest {

    private static final long USER = 7L;
    private static final String SESSION = "6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c";

    private final ObjectMapper mapper = new ObjectMapper();

    private AgentProxyProperties properties;
    private List<Call> calls;
    private AgentProxyClient client;

    /** 一次被捕获的转发（供断言方法/路径/请求体/用户）。 */
    private record Call(HttpMethod method, String path, JsonNode body, long userId) {
    }

    @BeforeEach
    void setUp() {
        properties = new AgentProxyProperties();
        properties.setBaseUrl("http://agent:8090");
        properties.setToken("shared-secret");
        calls = new ArrayList<>();
    }

    /** 用固定响应装配被测客户端（无 Retry-After 头）。 */
    private void respondWith(int status, String body) {
        respondWith(status, body, null);
    }

    /** 用固定响应 + B 的 {@code Retry-After} 头装配被测客户端。 */
    private void respondWith(int status, String body, String retryAfterHeader) {
        client = new AgentProxyClient(properties, mapper, (method, path, json, userId) -> {
            calls.add(new Call(method, path, json, userId));
            return new AgentProxyClient.Raw(status, body, retryAfterHeader);
        });
    }

    private void failWith(RuntimeException error) {
        client = new AgentProxyClient(properties, mapper, (method, path, json, userId) -> {
            calls.add(new Call(method, path, json, userId));
            throw error;
        });
    }

    private static String succeededJson() {
        return """
                {"session_id":"%s","status":"succeeded","goal":"action_items","task_id":951,"attempt":1,
                 "reused":false,"artifact":{"summary":"一句话","action_items":[],"notes":[]},
                 "source_task_ids":[951],"stats":{"llm_calls":1,"total_tokens":1822,"steps":4,"latency_ms":42100},
                 "error_code":null,"created_at":"2026-12-14T02:11:03Z","started_at":"2026-12-14T02:11:03Z",
                 "finished_at":"2026-12-14T02:11:45Z","reason":"english reason","debug":"x","transcript":"正文"}
                """.formatted(SESSION);
    }

    /* ---------------- 三个端点：方法/路径/请求体 ---------------- */

    /** P0 多选：请求体只有 material_ids/question/goal=ask，身份仍来自调用参数。 */
    @Test
    void createMultiForwardsMaterialIdsQuestionAndAskGoal() {
        respondWith(202, """
                {"session_id":"%s","status":"queued","goal":"ask","task_id":null,"attempt":1,
                 "reused":false,"source_task_ids":[951,952]}
                """.formatted(SESSION));

        AgentSessionView view = client.createMulti(USER, List.of(951L, 952L), "共同点和差异？");

        assertEquals("ask", view.goal());
        assertEquals(1, calls.size());
        Call call = calls.get(0);
        assertEquals(HttpMethod.POST, call.method());
        assertEquals("/api/v1/sessions", call.path());
        assertEquals(USER, call.userId());
        JsonNode body = call.body();
        assertEquals(USER, body.get("user_id").asLong());
        assertEquals("ask", body.get("goal").asText());
        assertEquals("共同点和差异？", body.get("question").asText());
        assertEquals(2, body.get("material_ids").size());
        assertEquals(951L, body.get("material_ids").get(0).asLong());
        assertEquals(952L, body.get("material_ids").get(1).asLong());
        assertTrue(body.get("task_id") == null, "多选不带 task_id");
    }

    @Test
    void createForwardsIdentityFromCallerNotFromBody() {
        respondWith(202, """
                {"session_id":"%s","status":"queued","goal":"action_items","task_id":951,"attempt":1,"reused":false}
                """.formatted(SESSION));

        AgentSessionView view = client.create(USER, 951L, "action_items");

        assertEquals("queued", view.status());
        Call call = calls.get(0);
        assertEquals(HttpMethod.POST, call.method());
        assertEquals("/api/v1/sessions", call.path());
        assertEquals(USER, call.userId());
        assertEquals(USER, call.body().get("user_id").asLong());
        assertEquals(951L, call.body().get("task_id").asLong());
        assertEquals("action_items", call.body().get("goal").asText());
    }

    @Test
    void getUsesSessionPathAndNoBody() {
        respondWith(200, "{\"session_id\":\"" + SESSION + "\",\"status\":\"running\"}");

        client.get(USER, SESSION);

        Call call = calls.get(0);
        assertEquals(HttpMethod.GET, call.method());
        assertEquals("/api/v1/sessions/" + SESSION, call.path());
        assertEquals(null, call.body());
        assertEquals(USER, call.userId());
    }

    @Test
    void retryPostsToRetryPath() {
        respondWith(202, "{\"session_id\":\"" + SESSION + "\",\"status\":\"queued\",\"attempt\":2}");

        AgentSessionView view = client.retry(USER, SESSION);

        assertEquals(2, view.attempt());
        assertEquals(HttpMethod.POST, calls.get(0).method());
        assertEquals("/api/v1/sessions/" + SESSION + "/retry", calls.get(0).path());
    }

    /* ---------------- P1a：回答历史 + 合并 ---------------- */

    @Test
    void listForwardsLimitAndKeepsOnlyWhitelistedFields() {
        respondWith(200, """
                {"items":[{"session_id":"%s","goal":"action_items","status":"succeeded",
                  "source_task_ids":[951],"created_at":"2026-12-14T02:11:03Z",
                  "summary":"一句话","has_action_items":true,"reason":"internal"}]}
                """.formatted(SESSION));

        AgentSessionList list = client.list(USER, 20);

        assertEquals(1, list.items().size());
        assertEquals("一句话", list.items().get(0).summary());
        assertEquals(1, calls.size());
        Call call = calls.get(0);
        assertEquals(HttpMethod.GET, call.method());
        assertEquals("/api/v1/sessions?limit=20", call.path());
        assertNull(call.body());
        assertEquals(USER, call.userId());
    }

    @Test
    void mergeForwardsTwoIdsAndOptionalQuestion() {
        respondWith(200, """
                {"summary":"合并","action_items":[],"sources":[],
                 "notes":[],"stats":{"sessions":2,"action_items":0,"conflicts":0,"sources":0}}
                """);

        AgentMergeView view = client.merge(USER, List.of(SESSION, "7a1c7a1c7a1c7a1c7a1c7a1c7a1c7a1c"),
                "共同点？");

        assertEquals("合并", view.summary());
        Call call = calls.get(0);
        assertEquals(HttpMethod.POST, call.method());
        assertEquals("/api/v1/sessions/merge", call.path());
        assertEquals(USER, call.userId());
        assertEquals(USER, call.body().get("user_id").asLong());
        assertEquals(2, call.body().get("session_ids").size());
        assertEquals("共同点？", call.body().get("question").asText());
    }

    @Test
    void mergeOmitsBlankQuestion() {
        respondWith(200, "{\"summary\":\"s\"}");

        client.merge(USER, List.of(SESSION, "7a1c7a1c7a1c7a1c7a1c7a1c7a1c7a1c"), "   ");

        assertNull(calls.get(0).body().get("question"));
    }

    @Test
    void mergeMapsConflictToSessionNotSucceeded() {
        respondWith(409, "{\"code\":\"SESSION_NOT_SUCCEEDED\"}");

        ApiException e = assertThrows(ApiException.class,
                () -> client.merge(USER, List.of(SESSION, "7a1c7a1c7a1c7a1c7a1c7a1c7a1c7a1c"), null));

        assertEquals(409, e.getStatus());
        assertEquals("SESSION_NOT_SUCCEEDED", e.getCode());
        assertEquals("只能合并两条已完成的回答", e.getMessage());
    }

    @Test
    void listRejectsMalformedBodyWith502() {
        respondWith(200, "{\"items\":\"not-an-array\"}");

        ApiException e = assertThrows(ApiException.class, () -> client.list(USER, 20));

        assertEquals(502, e.getStatus());
        assertEquals("AGENT_BAD_RESPONSE", e.getCode());
    }

    /* ---------------- 2xx：白名单重建 ---------------- */

    @Test
    void successPathDropsBExtraKeysAndKeepsWhitelist() {
        respondWith(200, succeededJson());

        AgentSessionView view = client.get(USER, SESSION);

        assertEquals(SESSION, view.sessionId());
        assertEquals("succeeded", view.status());
        assertEquals(1, view.stats().llmCalls());
        assertEquals(1822, view.stats().totalTokens());
        assertEquals(42100L, view.stats().latencyMs());
        assertNotNull(mapper.valueToTree(view).get("artifact"));
        // reason/debug/transcript 只能在 B 侧，A 的视图里没有对应字段
        assertTrue(mapper.valueToTree(view).get("debug") == null);
        assertTrue(mapper.valueToTree(view).get("reason") == null);
        assertTrue(mapper.valueToTree(view).get("transcript") == null);
    }

    /* ---------------- 非 2xx：按状态映射冻结码 ---------------- */

    @Test
    void mapsBadRequestToInvalidParam() {
        respondWith(400, "{\"code\":\"UNSUPPORTED_GOAL\",\"message\":\"B english\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.create(USER, 951L, "action_items"));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertEquals("请求参数不合法", e.getMessage());
        assertTrue(!e.getMessage().contains("B english"), "B 的英文 message 不得外露");
    }

    @Test
    void mapsForbiddenToUnavailableWithoutLeakingAuth() {
        respondWith(403, "{\"detail\":\"cidr rejected for 10.0.0.9\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.create(USER, 951L, "action_items"));
        assertEquals(503, e.getStatus());
        assertEquals("AGENT_UNAVAILABLE", e.getCode());
        assertTrue(!e.getMessage().contains("cidr"));
    }

    @Test
    void mapsNotFoundToSessionNotFound() {
        respondWith(404, "{\"detail\":\"session not found\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.get(USER, SESSION));
        assertEquals(404, e.getStatus());
        assertEquals("SESSION_NOT_FOUND", e.getCode());
        assertEquals("会话不存在或无权访问", e.getMessage());
    }

    @Test
    void mapsConflictToTaskNotDoneForCreate() {
        respondWith(409, "{\"code\":\"TASK_NOT_DONE\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.create(USER, 951L, "action_items"));
        assertEquals(409, e.getStatus());
        assertEquals("TASK_NOT_DONE", e.getCode());
        assertEquals("这条材料还没处理完，完成后再让 Agent 分析", e.getMessage());
    }

    @Test
    void mapsConflictToNotRetryableForRetry() {
        respondWith(409, "{\"code\":\"SESSION_NOT_RETRYABLE\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.retry(USER, SESSION));
        assertEquals(409, e.getStatus());
        assertEquals("SESSION_NOT_RETRYABLE", e.getCode());
        assertEquals("这次会话不需要重试", e.getMessage());
    }

    @Test
    void mapsConflictOnReadToBadResponse() {
        respondWith(409, "{}");
        ApiException e = assertThrows(ApiException.class, () -> client.get(USER, SESSION));
        assertEquals(502, e.getStatus());
        assertEquals("AGENT_BAD_RESPONSE", e.getCode());
    }

    /* ---------------- 429：等待秒数只认 B 的 Retry-After 头（t5 复核 R2） ---------------- */

    /** B 的真实 429 形状：body 只有 {code,message}（app/api/sessions.py:55-64），秒数在响应头。 */
    private static final String B_BUSY_BODY = "{\"code\":\"AGENT_BUSY\",\"message\":\"Agent 正在处理另一条请求，请约 5 秒后重试\"}";

    @Test
    void busyReadsRetryAfterHeaderFromB() {
        respondWith(429, B_BUSY_BODY, "9");

        AgentProxyClient.BusyException e = assertThrows(AgentProxyClient.BusyException.class,
                () -> client.create(USER, 951L, "action_items"));

        assertEquals(429, e.getStatus());
        assertEquals("AGENT_BUSY", e.getCode());
        assertEquals(9, e.retryAfterSeconds(), "必须原样读 B 的 Retry-After 头（不是常量 5）");
        assertEquals("Agent 正在处理另一条请求，请约 9 秒后重试", e.getMessage());
    }

    @Test
    void busyWithoutRetryAfterHeaderFallsBackToFive() {
        respondWith(429, B_BUSY_BODY);

        AgentProxyClient.BusyException e = assertThrows(AgentProxyClient.BusyException.class,
                () -> client.create(USER, 951L, "action_items"));

        assertEquals(5, e.retryAfterSeconds());
        assertEquals("Agent 正在处理另一条请求，请约 5 秒后重试", e.getMessage());
    }

    @Test
    void busyIgnoresBodySecondsBecauseBOnlySendsHeader() {
        // 旧实现从这里读 body；B 实际不发该字段——body 里的数字不得生效（防「常量巧合」回归）
        respondWith(429, "{\"code\":\"AGENT_BUSY\",\"retry_after_seconds\":3}");

        AgentProxyClient.BusyException e = assertThrows(AgentProxyClient.BusyException.class,
                () -> client.create(USER, 951L, "action_items"));

        assertEquals(5, e.retryAfterSeconds());
    }

    @Test
    void busyUnparseableRetryAfterHeaderFallsBackToFive() {
        respondWith(429, B_BUSY_BODY, "Wed, 21 Oct 2015 07:28:00 GMT");

        AgentProxyClient.BusyException e = assertThrows(AgentProxyClient.BusyException.class,
                () -> client.create(USER, 951L, "action_items"));

        assertEquals(5, e.retryAfterSeconds(), "HTTP-date 不支持（B 只发整数秒）→ 默认 5，不猜");
    }

    @Test
    void mapsUpstreamFailureToUnavailable() {
        respondWith(500, "{\"detail\":\"boom\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.get(USER, SESSION));
        assertEquals(503, e.getStatus());
        assertEquals("AGENT_UNAVAILABLE", e.getCode());
    }

    @Test
    void mapsUpstreamTimeoutToTimeout() {
        respondWith(504, "");
        ApiException e = assertThrows(ApiException.class, () -> client.get(USER, SESSION));
        assertEquals(504, e.getStatus());
        assertEquals("AGENT_TIMEOUT", e.getCode());
    }

    /* ---------------- 结构不符 → 502，不喂半截数据 ---------------- */

    @Test
    void rejectsNonJsonBody() {
        respondWith(200, "<html>oops</html>");
        ApiException e = assertThrows(ApiException.class, () -> client.get(USER, SESSION));
        assertEquals(502, e.getStatus());
        assertEquals("AGENT_BAD_RESPONSE", e.getCode());
    }

    @Test
    void rejectsJsonWithUnknownStatus() {
        respondWith(200, "{\"session_id\":\"" + SESSION + "\",\"status\":\"weird\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.get(USER, SESSION));
        assertEquals(502, e.getStatus());
    }

    /* ---------------- 连接类异常：503/504，且只发一次 ---------------- */

    @Test
    void readTimeoutMapsTo504WithoutRetrying() {
        failWith(new ResourceAccessException("I/O error", new SocketTimeoutException("Read timed out")));

        ApiException e = assertThrows(ApiException.class, () -> client.create(USER, 951L, "action_items"));

        assertEquals(504, e.getStatus());
        assertEquals("AGENT_TIMEOUT", e.getCode());
        assertEquals(1, calls.size(), "A 不自动重试（幂等交给页面显式重试）");
    }

    @Test
    void connectionRefusedMapsTo503WithoutRetrying() {
        failWith(new ResourceAccessException("I/O error", new ConnectException("Connection refused")));

        ApiException e = assertThrows(ApiException.class, () -> client.get(USER, SESSION));

        assertEquals(503, e.getStatus());
        assertEquals("AGENT_UNAVAILABLE", e.getCode());
        assertEquals(1, calls.size());
    }

    @Test
    void nonIoRestClientFailureMapsTo502() {
        failWith(new RestClientException("unexpected"));
        ApiException e = assertThrows(ApiException.class, () -> client.get(USER, SESSION));
        assertEquals(502, e.getStatus());
        assertEquals("AGENT_BAD_RESPONSE", e.getCode());
    }

    /* ---------------- 令牌缺失：503 且不发请求 ---------------- */

    @Test
    void disabledProxyFailsFastWithoutCallingB() {
        properties.setToken("");
        respondWith(200, succeededJson());

        ApiException e = assertThrows(ApiException.class, () -> client.create(USER, 951L, "action_items"));

        assertEquals(503, e.getStatus());
        assertEquals("AGENT_UNAVAILABLE", e.getCode());
        assertEquals("Agent 服务未启动或暂不可用", e.getMessage());
        assertTrue(calls.isEmpty(), "禁用时不得向 B 发任何请求");
    }
}