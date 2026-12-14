package com.meetingnotes.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * P6-C2（t3）：A 侧 Agent 会话代理的下游配置（{@code app.agent.proxy.*}）。
 *
 * <p>口径（写死，验收逐条对照）：
 * <ul>
 *   <li>{@code base-url} = B（insight-agent）的内网地址，默认取 compose 服务名（见 application.yml），
 *       浏览器永远看不到它；</li>
 *   <li>{@code token} = 服务间令牌，与 {@code /api/v1/internal/**} 的 {@code AGENT_INTERNAL_TOKEN}
 *       **同一个值**（B 侧只认一个 {@code X-Agent-Token}）。留空 → 整个代理面 503
 *       {@code AGENT_UNAVAILABLE}，不 half-work；</li>
 *   <li>{@code connect-timeout-ms}/{@code read-timeout-ms} 只覆盖「受理/读取」这一跳（默认 2s/10s）。
 *       **会话执行时间不占 HTTP**：B 异步执行，A 只等 202，见契约 §2/§5.3；</li>
 *   <li>启动日志只记「启用/禁用 + 超时值」，**永不打印 token 与完整 base-url 里的凭据**
 *       （与 {@link AgentInternalProperties} 同纪律）。</li>
 * </ul>
 */
@Component
@ConfigurationProperties(prefix = "app.agent.proxy")
public class AgentProxyProperties {

    private static final Logger log = LoggerFactory.getLogger(AgentProxyProperties.class);

    /** B 的内网基址（{@code AGENT_PROXY_BASE_URL}）；空 = 代理面不可用。 */
    private String baseUrl = "";

    /** 服务间令牌（{@code AGENT_PROXY_TOKEN}，缺省回退 {@code AGENT_INTERNAL_TOKEN}）；空 = 禁用。 */
    private String token = "";

    /** 建连超时（毫秒）：B 在同机 compose 网络内，2s 足够；超时 → 503/504 快速失败。 */
    private int connectTimeoutMs = 2000;

    /** 读超时（毫秒）：契约冻结 10s，只覆盖受理/读取一跳，不含会话执行。 */
    private int readTimeoutMs = 10000;

    /** 代理面是否可用：base-url 与 token 都非空才成立（任一缺失 = 禁用，不半可用）。 */
    public boolean isEnabled() {
        return baseUrl != null && !baseUrl.isBlank() && token != null && !token.isBlank();
    }

    /** 去掉尾部斜杠后的基址（RestClient 拼接 path 时不产生双斜杠）。 */
    public String normalizedBaseUrl() {
        String value = baseUrl == null ? "" : baseUrl.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
    }

    public String getToken() {
        return token;
    }

    public void setToken(String token) {
        this.token = token == null ? "" : token.trim();
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public void setReadTimeoutMs(int readTimeoutMs) {
        this.readTimeoutMs = readTimeoutMs;
    }

    @PostConstruct
    void logStartupState() {
        if (!isEnabled()) {
            log.info("Agent 会话代理已禁用：AGENT_PROXY_BASE_URL 或 AGENT_PROXY_TOKEN 未配置，"
                    + "/api/v1/agent/sessions 返回 503 AGENT_UNAVAILABLE");
            return;
        }
        log.info("Agent 会话代理已启用：connect {}ms / read {}ms（会话执行不在 HTTP 内等待）",
                connectTimeoutMs, readTimeoutMs);
    }
}