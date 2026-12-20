package com.meetingnotes.key;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** D-419：BYOK 真实可用性探测（只打 /models，按状态码归类）。 */
class DeepSeekKeyProbeTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private String start(int status, long delayMs) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.setExecutor(Executors.newSingleThreadExecutor());
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private DeepSeekKeyProbe probe(String baseUrl, Duration timeout) {
        return new DeepSeekKeyProbe(baseUrl, "/v1/chat/completions", timeout,
                HttpClient.newBuilder().connectTimeout(timeout).build());
    }

    @Test
    void okWhenModelsReturns200() throws IOException {
        assertEquals(DeepSeekKeyProbe.Status.OK,
                probe(start(200, 0), Duration.ofSeconds(2)).probe("sk-ok").status());
    }

    @Test
    void invalidWhenUnauthorizedOrForbidden() throws IOException {
        assertEquals(DeepSeekKeyProbe.Status.INVALID,
                probe(start(401, 0), Duration.ofSeconds(2)).probe("sk-bad").status());
        server.stop(0);
        assertEquals(DeepSeekKeyProbe.Status.INVALID,
                probe(start(403, 0), Duration.ofSeconds(2)).probe("sk-bad").status());
    }

    @Test
    void rateLimitedWhen429() throws IOException {
        assertEquals(DeepSeekKeyProbe.Status.RATE_LIMITED,
                probe(start(429, 0), Duration.ofSeconds(2)).probe("sk-busy").status());
    }

    @Test
    void unreachableOnServerErrorAndTimeout() throws IOException {
        assertEquals(DeepSeekKeyProbe.Status.UNREACHABLE,
                probe(start(500, 0), Duration.ofSeconds(2)).probe("sk-x").status());
        server.stop(0);
        assertEquals(DeepSeekKeyProbe.Status.UNREACHABLE,
                probe(start(200, 900), Duration.ofMillis(200)).probe("sk-x").status());
    }

    @Test
    void notConfiguredWhenBaseUrlBlank() {
        assertEquals(DeepSeekKeyProbe.Status.NOT_CONFIGURED,
                probe("", Duration.ofMillis(200)).probe("sk-x").status());
    }
}