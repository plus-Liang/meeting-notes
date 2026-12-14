package com.meetingnotes.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6-C2（t3）：代理配置的**启停判定与默认值**（契约 §2/§5.1：token 为空 = 503，不 half-work）。
 * 默认值写死在这里，与 application.yml / .env.example 的默认值保持同一组数（2s / 10s）。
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
        assertFalse(properties.isEnabled(), "无令牌 = 代理面禁用（503），不 half-work");

        properties.setToken("   ");
        assertFalse(properties.isEnabled(), "空白令牌同样视为未配置");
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
}