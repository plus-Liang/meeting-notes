package com.meetingnotes.model;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-C1 可用性三态（写死口径）：
 * 本地 ASR 恒可用；云 ASR 看 {@code app.asr.cloud.enabled}；LLM 看 {@code app.llm.enabled}。
 */
class ModelAvailabilityTest {

    static final ModelRow ASR_LOCAL = new ModelRow(1, "local", "faster-whisper-small", "asr",
            new BigDecimal("0.01"), null, null, "CNY", Map.of());
    static final ModelRow ASR_CLOUD = new ModelRow(2, "deepseek", "asr", "asr",
            new BigDecimal("0.83"), null, null, "CNY", Map.of());
    static final ModelRow LLM_FLASH = new ModelRow(3, "deepseek", "deepseek-flash", "llm",
            null, new BigDecimal("0.3"), new BigDecimal("1.2"), "CNY", Map.of());
    static final ModelRow EMBED = new ModelRow(5, "local", "bge-small", "embed", null, null, null, "CNY", Map.of());

    @Test
    void emptyKeyEnvironmentMarksCloudRowsUnavailableWithReasons() {
        ModelAvailability availability = new ModelAvailability(false, false);

        assertTrue(availability.isAvailable(ASR_LOCAL), "本地 ASR 恒可用（不依赖任何 Key）");
        assertNull(availability.reasonOf(ASR_LOCAL), "可用行 unavailableReason 必须是 null");

        assertFalse(availability.isAvailable(ASR_CLOUD), "未配置云端 ASR 时云 ASR 行不可用");
        assertEquals("未配置云端 ASR", availability.reasonOf(ASR_CLOUD));

        assertFalse(availability.isAvailable(LLM_FLASH), "无平台 LLM Key 时 llm 行不可用");
        assertEquals("未配置平台 LLM Key", availability.reasonOf(LLM_FLASH));

        assertEquals("不支持的模型类型：embed", availability.reasonOf(EMBED), "本轮不注册 embed，显式说明而不是当可用");
    }

    @Test
    void configuredKeysMakeCloudRowsAvailable() {
        ModelAvailability availability = new ModelAvailability(true, true);

        assertTrue(availability.isAvailable(ASR_CLOUD));
        assertTrue(availability.isAvailable(LLM_FLASH));
        assertNull(availability.reasonOf(ASR_CLOUD));
        assertNull(availability.reasonOf(LLM_FLASH));
        assertTrue(availability.llmEnabled());
        assertTrue(availability.cloudAsrEnabled());
    }

    @Test
    void llmKeyAndCloudAsrAreIndependent() {
        ModelAvailability llmOnly = new ModelAvailability(true, false);

        assertTrue(llmOnly.isAvailable(LLM_FLASH));
        assertFalse(llmOnly.isAvailable(ASR_CLOUD), "LLM Key 齐全不代表云 ASR 已配置");
        assertEquals("未配置云端 ASR", llmOnly.reasonOf(ASR_CLOUD));
        assertTrue(llmOnly.isAvailable(ASR_LOCAL));
    }
}
