package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.config.AgentProxyProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6-C2（t3/t10）：生产传输层（RestClient）的**真实 HTTP 往返**（本地回环桩服务，不需要 Docker）。
 *
 * <p>钉住 Stub 测不到的东西：{@code X-Agent-Token} / {@code X-User-Id} 真的发出去了、POST 真的带 JSON 体、
 * **429 的 {@code Retry-After} 响应头真的被读回来**（t5 复核 R2 的跨端契约：B 只把头写出去，
 * 见 {@code insight-agent/app/api/sessions.py:55-64} + {@code app/orchestrator/session_contract.py:52}）、
 * 无头时兜底 5、连接被拒 → 503。
 */
class AgentProxyTransportTest {

    private static final long USER = 7L;
    private static final String SESSION = "6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c";
    /** B 的真实 429 body（{@code {code,message}}，无 retry_after_seconds）；秒数只在响应头。 */
    private static final String B_BUSY_BODY = "{\"code\":\"AGENT_BUSY\",\"message\":\"Agent 正在处理另一条请求，请约 5 秒后重试\"}";

    private HttpServer server;
    private final AtomicReference<String> tokenHeader = new AtomicReference<>();
    private final AtomicReference<String> userHeader = new AtomicReference<>();
    private final AtomicReference<String> contentType = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private volatile int responseStatus = 202;
    private volatile String responseBody = "";
    /** 非 null 才发 {@code Retry-After} 头（模拟 B 只在「有秒数」时写头）。 */
    private volatile String responseRetryAfter;

    private AgentProxyClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            tokenHeader.set(exchange.getRequestHeaders().getFirst("X-Agent-Token"));
            userHeader.set(exchange.getRequestHeaders().getFirst("X-User-Id"));
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] payload = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            // B 的 _problem() 同款：429 带 Retry-After + Cache-Control: no-store
            exchange.getResponseHeaders().add("Cache-Control", "no-store");
            String retryAfter = responseRetryAfter;
            if (retryAfter != null) {
                exchange.getResponseHeaders().add("Retry-After", retryAfter);
            }
            exchange.sendResponseHeaders(responseStatus, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();

        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setToken("shared-secret");
        client = new AgentProxyClient(properties, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void sendsServiceTokenUserHeaderAndJsonBody() {
        responseBody = "{\"session_id\":\"" + SESSION + "\",\"status\":\"queued\",\"attempt\":1}";

        AgentSessionView view = client.create(USER, 951L, "weekly");

        assertEquals("queued", view.status());
        assertEquals("shared-secret", tokenHeader.get());
        assertEquals("7", userHeader.get());
        assertTrue(contentType.get() != null && contentType.get().startsWith("application/json"), contentType.get());
        assertTrue(body.get().contains("\"user_id\":7"), body.get());
        assertTrue(body.get().contains("\"task_id\":951"), body.get());
        assertTrue(body.get().contains("\"goal\":\"weekly\""), body.get());
    }

    /* ---------------- 跨端契约：B 真实 429 形状（头带秒数、body 无秒数） ---------------- */

    @Test
    void readsRetryAfterHeaderFromBReal429Shape() {
        responseStatus = 429;
        responseBody = B_BUSY_BODY;
        responseRetryAfter = "5"; // = B 的 BUSY_RETRY_AFTER_SECONDS

        AgentProxyClient.BusyException e = assertThrows(AgentProxyClient.BusyException.class,
                () -> client.create(USER, 951L, "action_items"));

        assertEquals(5, e.retryAfterSeconds());
        assertEquals("Agent 正在处理另一条请求，请约 5 秒后重试", e.getMessage());
    }

    @Test
    void passesThroughNonDefaultRetryAfterHeader() {
        // B 将来把等待时间调成别的值（或按负载计算）时，A 必须跟着变——否则就是「常量巧合」
        responseStatus = 429;
        responseBody = B_BUSY_BODY;
        responseRetryAfter = "9";

        AgentProxyClient.BusyException e = assertThrows(AgentProxyClient.BusyException.class,
                () -> client.create(USER, 951L, "action_items"));

        assertEquals(9, e.retryAfterSeconds());
        assertEquals("Agent 正在处理另一条请求，请约 9 秒后重试", e.getMessage());
    }

    @Test
    void missingRetryAfterHeaderFallsBackToFive() {
        responseStatus = 429;
        responseBody = B_BUSY_BODY;
        responseRetryAfter = null;

        AgentProxyClient.BusyException e = assertThrows(AgentProxyClient.BusyException.class,
                () -> client.create(USER, 951L, "action_items"));

        assertEquals(5, e.retryAfterSeconds());
    }

    @Test
    void connectionRefusedBecomesUnavailable() throws IOException {
        int port;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            port = probe.getLocalPort();
        }

        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setBaseUrl("http://127.0.0.1:" + port);
        properties.setToken("shared-secret");
        AgentProxyClient offline = new AgentProxyClient(properties, new ObjectMapper());

        ApiException e = assertThrows(ApiException.class, () -> offline.get(USER, SESSION));
        assertEquals(503, e.getStatus());
        assertEquals("AGENT_UNAVAILABLE", e.getCode());
    }
}