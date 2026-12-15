package com.meetingnotes.web;

import com.meetingnotes.config.AgentProxyProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * A → B 的**生产传输层**（从 {@link AgentProxyClient} 拆出）：RestClient，connect 2s / read 10s。
 *
 * <p>超时语义（契约 §5.3）：只覆盖「受理/读取」一跳（B 异步回 202/200）→ 读超时 504、连接被拒 503。
 * 不自动重试；头只带服务间令牌与调用方 user_id，不记正文/token/Key。
 */
final class AgentProxyTransport {

    private static final Logger log = LoggerFactory.getLogger(AgentProxyTransport.class);

    static final String TOKEN_HEADER = "X-Agent-Token";
    static final String USER_HEADER = "X-User-Id";

    private AgentProxyTransport() {
    }

    static AgentProxyClient.Exchange restExchange(AgentProxyProperties properties) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getConnectTimeoutMs());
        factory.setReadTimeout(properties.getReadTimeoutMs());
        RestClient.Builder builder = RestClient.builder().requestFactory(factory);
        String baseUrl = properties.normalizedBaseUrl();
        if (!baseUrl.isEmpty()) {
            // 未配置时（代理面禁用）不设 base-url：send() 在 isEnabled() 处就会 503，永远走不到这里
            builder.baseUrl(baseUrl);
        }
        RestClient client = builder.build();
        String token = properties.effectiveToken();
        return (method, path, body, userId) -> {
            RestClient.RequestBodySpec spec = client.method(method)
                    .uri(path)
                    .header(TOKEN_HEADER, token)
                    .header(USER_HEADER, String.valueOf(userId))
                    .accept(MediaType.APPLICATION_JSON);
            if (body != null) {
                spec.contentType(MediaType.APPLICATION_JSON).body(body.toString());
            }
            return spec.exchange((request, response) -> new AgentProxyClient.Raw(
                    response.getStatusCode().value(), readBody(response),
                    response.getHeaders().getFirst(AgentProxyErrors.RETRY_AFTER_HEADER)));
        };
    }

    private static String readBody(org.springframework.http.client.ClientHttpResponse response) {
        try {
            return StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("读取 agent 响应体失败：{}", e.getClass().getSimpleName());
            return "";
        }
    }
}
