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
 * P6-C2（t3）：生产传输层（RestClient）的**真实 HTTP 往返**（本地回环桩服务，不需要 Docker）。
 *
 * <p>钉住 Stub 测不到的东西：{@code X-Agent-Token} / {@code X-User-Id} 真的发出去了、
 * POST 真的带 JSON 体、非 2xx 的响应体真的被读回来（429 的 {@code retry_after_seconds}）、
 * 连接被拒 → 503。
 */
class AgentProxyTransportTest {

    private static final long USER = 7L;
    private static final String SESSION = "6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c";

    private HttpServer server;
    private final AtomicReference<String> tokenHeader = new AtomicReference<>();
    private final AtomicReference<String> userHeader = new AtomicReference<>();
    private final AtomicReference<String> contentType = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private volatile int responseStatus = 202;
    private volatile String responseBody = "";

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

    @Test
    void readsRetryAfterSecondsFromRealNon2xxBody() {
        responseStatus = 429;
        responseBody = "{\"code\":\"AGENT_BUSY\",\"retry_after_seconds\":3}";

        AgentProxyClient.BusyException e = assertThrows(AgentProxyClient.BusyException.class,
                () -> client.create(USER, 951L, "action_items"));

        assertEquals(3, e.retryAfterSeconds());
        assertEquals("Agent 正在处理另一条请求，请约 3 秒后重试", e.getMessage());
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