package com.meetingnotes.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6-C2（t3/t10）：代理配置的**启停判定、令牌回退与默认值**（契约 §2/§5.1/§6.5）。
 * 默认值写死在这里，与 application.yml / .env.example 的默认值保持同一组数（2s / 10s）。
 * t5 复核 R3：{@code AGENT_PROXY_TOKEN=}（存在但空串）必须与「未设置」一样回退 {@code AGENT_INTERNAL_TOKEN}。
 */
class AgentProxyPropertiesTest {

    @Test
    void defaultsMatchFrozenTimeouts() {
        AgentProxyProperties properties = new AgentProxyProperties();
        assertEquals(2000, properties.getConnectTimeoutMs());
        assertEquals(10000, properties.getReadTimeoutMs());
    }

    @Test
    void disabledWhenTokenMissing() {
        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setBaseUrl("http://agent:8090");
        properties.setToken("");
        assertFalse(properties.isEnabled(), "两个令牌都空 = 代理面禁用（503），不 half-work");

        properties.setToken("   ");
        assertFalse(properties.isEnabled(), "空白令牌同样视为未配置");
    }

    /* ---------------- t5 复核 R3：AGENT_PROXY_TOKEN 空串/缺省都回退 AGENT_INTERNAL_TOKEN ---------------- */

    @Test
    void emptyProxyTokenFallsBackToInternalToken() {
        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setBaseUrl("http://agent:8090");
        properties.setToken("");                                    // .env 里写了 AGENT_PROXY_TOKEN=
        properties.setInternalToken("internal-64-chars-value");     // AGENT_INTERNAL_TOKEN 非空

        assertTrue(properties.isEnabled(), "空串必须回退 internal 令牌，不能把整个代理面关掉");
        assertEquals("internal-64-chars-value", properties.effectiveToken());
        assertEquals("AGENT_INTERNAL_TOKEN", properties.tokenSource());
    }

    @Test
    void missingProxyTokenAlsoFallsBackToInternalToken() {
        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setBaseUrl("http://agent:8090");
        properties.setToken(null); // AGENT_PROXY_TOKEN 未设置
        properties.setInternalToken("internal-64-chars-value");

        assertTrue(properties.isEnabled());
        assertEquals("internal-64-chars-value", properties.effectiveToken());
    }

    @Test
    void explicitProxyTokenWinsOverInternalToken() {
        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setBaseUrl("http://agent:8090");
        properties.setToken("proxy-only-secret");
        properties.setInternalToken("internal-64-chars-value");

        assertEquals("proxy-only-secret", properties.effectiveToken());
        assertEquals("AGENT_PROXY_TOKEN", properties.tokenSource());
    }

    @Test
    void bothTokensBlankIsDisabled() {
        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setBaseUrl("http://agent:8090");
        properties.setToken("");
        properties.setInternalToken("   ");

        assertFalse(properties.isEnabled());
        assertEquals("", properties.effectiveToken());
        assertEquals("none", properties.tokenSource());
    }

    /** t5 R3 的配置层证据：Spring binder 把 `AGENT_PROXY_TOKEN=`（存在但空串）绑成 "" 后仍必须回退。 */
    @Test
    void springBindingOfEmptyProxyTokenStillFallsBackToInternalToken() {
        new ApplicationContextRunner()
                .withUserConfiguration(BindingConfig.class)
                .withPropertyValues(
                        "app.agent.proxy.base-url=http://agent:8090",
                        "app.agent.proxy.token=",
                        "app.agent.proxy.internal-token=internal-64-chars-value")
                .run(context -> {
                    AgentProxyProperties properties = context.getBean(AgentProxyProperties.class);
                    assertTrue(properties.isEnabled(), "空串属性不得关掉代理面");
                    assertEquals("internal-64-chars-value", properties.effectiveToken());
                });
    }

    @Test
    void disabledWhenBaseUrlMissing() {
        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setToken("shared-secret");
        assertFalse(properties.isEnabled());
        properties.setBaseUrl("  ");
        assertFalse(properties.isEnabled());
    }

    @Test
    void enabledWhenBothConfigured() {
        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setBaseUrl("http://agent:8090");
        properties.setToken("shared-secret");
        assertTrue(properties.isEnabled());
    }

    @Test
    void normalizesTrailingSlashesAndTrimsValues() {
        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setBaseUrl("  http://agent:8090///  ");
        properties.setToken("  shared-secret  ");

        // 只读属性保留配置原文（去首尾空格），拼 URL 前由 normalizedBaseUrl 去尾斜杠
        assertEquals("http://agent:8090", properties.normalizedBaseUrl());
        assertEquals("shared-secret", properties.getToken());
        assertEquals("http://agent:8090///", properties.getBaseUrl());
    }

    @Test
    void nullSettersAreTreatedAsEmpty() {
        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setBaseUrl(null);
        properties.setToken(null);

        assertEquals("", properties.getBaseUrl());
        assertEquals("", properties.getToken());
        assertFalse(properties.isEnabled());
    }

    /** 只做 binder 验证的测试配置：把空串属性绑到 {@link AgentProxyProperties}（t5 R3 的配置层证据）。 */
    @EnableConfigurationProperties(AgentProxyProperties.class)
    static class BindingConfig {
    }
}