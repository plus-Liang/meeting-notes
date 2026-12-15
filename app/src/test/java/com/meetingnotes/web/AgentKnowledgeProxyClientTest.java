package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.config.AgentProxyProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3b：{@link AgentKnowledgeProxyClient} 的**转发契约与落码矩阵**。
 *
 * <p>桩传输层不启网络，钉住：①路径/请求体/身份只来自参数；②2xx 经白名单重建；
 * ③B 的 400/401/403/404/409/429/503/504 映射回 A 的固定码与中文（B 的英文 message 不外露）；
 * ④连接类异常 → 503/504 且不重试；⑤令牌缺失 → 503 且不发请求。
 */
class AgentKnowledgeProxyClientTest {

    private static final long USER = 7L;

    private final ObjectMapper mapper = new ObjectMapper();

    private AgentProxyProperties properties;
    private List<Call> calls;
    private AgentKnowledgeProxyClient client;

    /** 一次被捕获的转发（供断言路径/请求体/用户）。 */
    private record Call(String path, JsonNode body, long userId) {
    }

    @BeforeEach
    void setUp() {
        properties = new AgentProxyProperties();
        properties.setBaseUrl("http://agent:8090");
        properties.setToken("shared-secret");
        calls = new ArrayList<>();
    }

    private void respondWith(int status, String body) {
        client = new AgentKnowledgeProxyClient(properties, mapper, (path, json, userId) -> {
            calls.add(new Call(path, json, userId));
            return new AgentKnowledgeProxyClient.Raw(status, body);
        });
    }

    private void failWith(RuntimeException error) {
        client = new AgentKnowledgeProxyClient(properties, mapper, (path, json, userId) -> {
            calls.add(new Call(path, json, userId));
            throw error;
        });
    }

    @Test
    void forwardsQuestionAndWhitelistsResponse() {
        respondWith(200, """
                {"answer":"项目预算已确认",
                 "sources":[{"task_id":951,"quote":"项目预算","turn":2},
                            {"task_id":951,"quote":"重复"},
                            {"task_id":"952","quote":"排期"}],
                 "stats":{"materials":3,"matched":2,"cited":2,"llm_calls":1,
                          "total_tokens":321,"cached":false,"latency_ms":99},
                 "debug":"internal","reason":"english","transcript":"正文"}
                """);

        AgentKnowledgeView view = client.askKnowledge(USER, "项目预算？");

        assertEquals("项目预算已确认", view.answer());
        assertEquals(2, view.sources().size(), "同一 task_id 去重");
        assertEquals(951L, view.sources().get(0).taskId());
        assertEquals(321, view.stats().totalTokens());
        assertEquals(1, calls.size());
        Call call = calls.get(0);
        assertEquals("/api/v1/knowledge/ask", call.path());
        assertEquals(USER, call.userId());
        assertEquals(USER, call.body().get("user_id").asLong());
        assertEquals("项目预算？", call.body().get("question").asText());
        JsonNode serialized = mapper.valueToTree(view);
        assertNull(serialized.get("debug"));
        assertNull(serialized.get("reason"));
        assertNull(serialized.get("transcript"));
    }

    @Test
    void mapsBadRequestToInvalidParam() {
        respondWith(400, "{\"code\":\"INVALID_PARAM\",\"message\":\"B english\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertTrue(!e.getMessage().contains("B english"));
    }

    @Test
    void mapsAuthFailureToUnavailable() {
        respondWith(403, "{\"detail\":\"cidr rejected\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(503, e.getStatus());
        assertEquals("AGENT_UNAVAILABLE", e.getCode());
        assertEquals("知识库服务未启动或暂不可用", e.getMessage());
    }

    @Test
    void mapsQuota429() {
        respondWith(429, "{\"code\":\"AGENT_QUOTA_EXCEEDED\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(429, e.getStatus());
        assertEquals("AGENT_QUOTA_EXCEEDED", e.getCode());
        assertEquals("本月 Agent 额度已用完，下月 1 日重置", e.getMessage());
    }

    @Test
    void mapsModelUnavailable503() {
        respondWith(503, "{\"code\":\"MODEL_UNAVAILABLE\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(503, e.getStatus());
        assertEquals("MODEL_UNAVAILABLE", e.getCode());
        assertEquals("当前没有可用模型，请稍后重试", e.getMessage());
    }

    @Test
    void mapsByokUnavailable503() {
        respondWith(503, "{\"code\":\"BYOK_UNAVAILABLE\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(503, e.getStatus());
        assertEquals("BYOK_UNAVAILABLE", e.getCode());
        assertEquals("你的模型 Key 不可用，请检查后重试", e.getMessage());
    }

    @Test
    void mapsQuotaCodeInside503() {
        respondWith(503, "{\"code\":\"AGENT_QUOTA_EXCEEDED\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(429, e.getStatus());
        assertEquals("AGENT_QUOTA_EXCEEDED", e.getCode());
    }

    @Test
    void mapsUpstream500ToUnavailable() {
        respondWith(500, "{\"detail\":\"boom\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(503, e.getStatus());
        assertEquals("AGENT_UNAVAILABLE", e.getCode());
    }

    @Test
    void mapsTimeout504() {
        respondWith(504, "");
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(504, e.getStatus());
        assertEquals("AGENT_TIMEOUT", e.getCode());
    }

    @Test
    void mapsMalformedSuccessTo502() {
        respondWith(200, "{\"sources\":[]}");
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(502, e.getStatus());
        assertEquals("AGENT_BAD_RESPONSE", e.getCode());
    }

    @Test
    void mapsNotFoundAndConflictToBadResponse() {
        respondWith(404, "{}");
        assertEquals(502, assertThrows(ApiException.class,
                () -> client.askKnowledge(USER, "q")).getStatus());
        respondWith(409, "{}");
        assertEquals(502, assertThrows(ApiException.class,
                () -> client.askKnowledge(USER, "q")).getStatus());
    }

    @Test
    void readTimeoutMapsTo504WithoutRetrying() {
        failWith(new ResourceAccessException("I/O error", new SocketTimeoutException("Read timed out")));
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(504, e.getStatus());
        assertEquals("AGENT_TIMEOUT", e.getCode());
        assertEquals(1, calls.size(), "不自动重试");
    }

    @Test
    void connectionRefusedMapsTo503WithoutRetrying() {
        failWith(new ResourceAccessException("I/O error", new ConnectException("Connection refused")));
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(503, e.getStatus());
        assertEquals("AGENT_UNAVAILABLE", e.getCode());
        assertEquals(1, calls.size());
    }

    @Test
    void nonIoRestClientFailureMapsTo502() {
        failWith(new RestClientException("unexpected"));
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(502, e.getStatus());
        assertEquals("AGENT_BAD_RESPONSE", e.getCode());
    }

    @Test
    void disabledProxyFailsFast() {
        properties.setToken("");
        respondWith(200, "{\"answer\":\"ok\"}");
        ApiException e = assertThrows(ApiException.class, () -> client.askKnowledge(USER, "q"));
        assertEquals(503, e.getStatus());
        assertEquals("AGENT_UNAVAILABLE", e.getCode());
        assertTrue(calls.isEmpty(), "禁用时不得向 B 发任何请求");
    }
}