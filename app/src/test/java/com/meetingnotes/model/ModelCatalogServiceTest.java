package com.meetingnotes.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * P2-C1 目录响应：4 行分组、展示名、价格形状、可用性与 4 个预设。
 * reader 用 mock（SQL 过滤已由 {@link ModelCatalogReaderTest} 用真 JDBC 锁住）。
 */
@ExtendWith(MockitoExtension.class)
class ModelCatalogServiceTest {

    @Mock
    private ModelCatalogReader reader;

    @Test
    void groupsEnabledCatalogByKindWithDisplayNameAndPriceShape() {
        when(reader.loadEnabled()).thenReturn(fourRows());

        ModelCatalogResponse response = service(true, false).catalog();

        assertEquals(2, response.asr().size(), "asr 2 行");
        assertEquals(2, response.llm().size(), "llm 2 行");

        ModelCatalogResponse.ModelView local = response.asr().get(0);
        assertEquals("local", local.provider());
        assertEquals("faster-whisper-small", local.model());
        assertEquals("本地 faster-whisper-small", local.displayName());
        assertEquals("asr", local.kind());
        assertEquals("CNY", local.currency());
        assertEquals(0, new BigDecimal("0.01").compareTo((BigDecimal) local.price().get("per_audio_hour")),
                "asr 价格形状 {per_audio_hour}，值来自 catalog");
        assertNull(local.price().get("in_per_m"), "asr 行不应带 LLM 价格");
        assertEquals(Boolean.TRUE, local.capabilities().get("offline"));
        assertTrue(local.available());
        assertNull(local.unavailableReason());

        ModelCatalogResponse.ModelView cloud = response.asr().get(1);
        assertEquals("DeepSeek ASR", cloud.displayName());
        assertFalse(cloud.available(), "云 ASR 未配置 → 不可用");
        assertEquals("未配置云端 ASR", cloud.unavailableReason());

        ModelCatalogResponse.ModelView flash = response.llm().get(0);
        assertEquals("deepseek-flash", flash.displayName());
        assertEquals("llm", flash.kind());
        assertEquals(0, new BigDecimal("0.3").compareTo((BigDecimal) flash.price().get("in_per_m")));
        assertEquals(0, new BigDecimal("1.2").compareTo((BigDecimal) flash.price().get("out_per_m")));
        assertNull(flash.price().get("per_audio_hour"), "llm 行不应带 ASR 价格");
        assertTrue(flash.available(), "平台 LLM Key 齐全 → 可用");
    }

    @Test
    void presetsAreTheFixedFourWithDerivedAvailability() {
        when(reader.loadEnabled()).thenReturn(fourRows());

        List<ModelCatalogResponse.PresetView> presets = service(false, false).catalog().presets();

        assertEquals(List.of("budget", "balanced", "quality", "offline"),
                presets.stream().map(ModelCatalogResponse.PresetView::id).toList());
        assertEquals(List.of("省钱", "均衡", "高质量", "纯离线"),
                presets.stream().map(ModelCatalogResponse.PresetView::name).toList());

        ModelCatalogResponse.PresetView budget = presets.get(0);
        assertEquals("local/faster-whisper-small", budget.asrModel());
        assertEquals("deepseek/deepseek-flash", budget.llmModel());
        assertFalse(budget.available(), "空 Key 环境：省钱预设引用 flash，也不可用");
        assertEquals("未配置平台 LLM Key", budget.unavailableReason());

        ModelCatalogResponse.PresetView quality = presets.get(2);
        assertEquals("deepseek/asr", quality.asrModel());
        assertEquals("deepseek/deepseek-v4-pro", quality.llmModel());
        assertFalse(quality.available());
        assertTrue(quality.unavailableReason().contains("未配置云端 ASR"), "云 ASR 原因必须出现");
        assertTrue(quality.unavailableReason().contains("未配置平台 LLM Key"), "LLM 原因必须出现");

        ModelCatalogResponse.PresetView offline = presets.get(3);
        assertEquals("local/faster-whisper-small", offline.asrModel());
        assertNull(offline.llmModel(), "纯离线预设 LLM 行可空（extractive）");
        assertTrue(offline.available(), "本地 ASR 恒可用 → 纯离线预设可用");
        assertNull(offline.unavailableReason());
    }

    @Test
    void presetBecomesAvailableWhenBothKeysAreConfigured() {
        when(reader.loadEnabled()).thenReturn(fourRows());

        List<ModelCatalogResponse.PresetView> presets = service(true, true).catalog().presets();

        assertTrue(presets.stream().allMatch(ModelCatalogResponse.PresetView::available),
                "三件套齐全时 4 个预设全部可用");
        assertTrue(presets.stream().allMatch(preset -> preset.unavailableReason() == null));
    }

    @Test
    void presetReportsModelMissingFromCatalog() {
        when(reader.loadEnabled()).thenReturn(List.of(asrLocal(), asrCloud(), llmFlash()));

        List<ModelCatalogResponse.PresetView> presets = service(true, true).catalog().presets();

        ModelCatalogResponse.PresetView quality = presets.get(2);
        assertFalse(quality.available(), "v4-pro 不在启用目录 → 高质量预设不可用");
        assertTrue(quality.unavailableReason().contains("模型未在目录中：deepseek/deepseek-v4-pro"));
    }

    private ModelCatalogService service(boolean llmEnabled, boolean cloudAsrEnabled) {
        return new ModelCatalogService(reader, new ModelAvailability(llmEnabled, cloudAsrEnabled));
    }

    private static List<ModelRow> fourRows() {
        return List.of(asrLocal(), asrCloud(), llmFlash(), llmPro());
    }

    private static ModelRow asrLocal() {
        return new ModelRow(1, "local", "faster-whisper-small", "asr", new BigDecimal("0.01"), null, null,
                "CNY", Map.of("language", "zh", "offline", true));
    }

    private static ModelRow asrCloud() {
        return new ModelRow(2, "deepseek", "asr", "asr", new BigDecimal("0.83"), null, null,
                "CNY", Map.of("offline", false));
    }

    private static ModelRow llmFlash() {
        return new ModelRow(3, "deepseek", "deepseek-flash", "llm", null,
                new BigDecimal("0.3"), new BigDecimal("1.2"), "CNY", Map.of());
    }

    private static ModelRow llmPro() {
        return new ModelRow(4, "deepseek", "deepseek-v4-pro", "llm", null,
                new BigDecimal("1.32"), new BigDecimal("3.96"), "CNY", Map.of());
    }
}
