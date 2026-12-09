package com.meetingnotes.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.usage.CatalogRow;
import com.meetingnotes.usage.ModelCatalogRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * P2-C2 选型解析（纯 Mockito）：预设 / 显式校验 / 互斥 / 默认来源 / 纯离线 / 目录匹配不到。
 * 只测解析与快照 JSON，不碰数据库（三列写入由隔离栈实跑验证）。
 */
class TaskModelSelectionServiceTest {

    private static final ModelRow LOCAL_ASR = new ModelRow(1, "local", "faster-whisper-small", "asr",
            new BigDecimal("0.01"), null, null, "CNY", Map.of("offline", true));
    private static final ModelRow CLOUD_ASR = new ModelRow(2, "deepseek", "asr", "asr",
            new BigDecimal("0.83"), null, null, "CNY", Map.of());
    private static final ModelRow FLASH = new ModelRow(3, "deepseek", "deepseek-flash", "llm",
            null, new BigDecimal("0.3"), new BigDecimal("1.2"), "CNY", Map.of("json", true));
    private static final ModelRow PRO = new ModelRow(4, "deepseek", "deepseek-v4-pro", "llm",
            null, new BigDecimal("1.32"), new BigDecimal("3.96"), "CNY", Map.of("json", true));

    private final ObjectMapper mapper = new ObjectMapper();
    private ModelCatalogReader reader;
    private ModelCatalogRepository defaultCatalog;

    @BeforeEach
    void setUp() {
        reader = Mockito.mock(ModelCatalogReader.class);
        defaultCatalog = Mockito.mock(ModelCatalogRepository.class);
        when(reader.loadEnabled()).thenReturn(List.of(LOCAL_ASR, CLOUD_ASR, FLASH, PRO));
        when(defaultCatalog.findAsr("small")).thenReturn(new CatalogRow(
                1, "local", "faster-whisper-small", "asr", new BigDecimal("0.01"), null, null));
        when(defaultCatalog.findLlm("deepseek-flash")).thenReturn(new CatalogRow(
                3, "deepseek", "deepseek-flash", "llm", null, new BigDecimal("0.3"),
                new BigDecimal("1.2")));
    }

    private TaskModelSelectionService service(boolean llmEnabled, boolean cloudAsrEnabled) {
        return new TaskModelSelectionService(reader, new ModelAvailability(llmEnabled, cloudAsrEnabled),
                defaultCatalog, mapper, "small", "deepseek-flash", "Asia/Shanghai");
    }

    private TaskModelSelectionService service() {
        return service(true, true);
    }

    private static JsonNode snapshot(TaskModelSelection selection) throws Exception {
        return new ObjectMapper().readTree(selection.snapshotJson());
    }

    @Test
    void presetResolvesBothModelsAndPinsSnapshot() throws Exception {
        TaskModelSelection selection = service().select(null, false, null, false, "quality");

        assertEquals("deepseek/asr", selection.asrModel());
        assertEquals("deepseek/deepseek-v4-pro", selection.llmModel(), "高质量预设 = 云 ASR + v4-pro");
        JsonNode snap = snapshot(selection);
        assertEquals("preset", snap.get("source").asText());
        assertEquals("quality", snap.get("preset_id").asText());
        assertEquals("deepseek", snap.get("provider").get("asr").asText());
        assertEquals("deepseek", snap.get("provider").get("llm").asText());
        assertEquals(0, new BigDecimal("0.83").compareTo(snap.get("price_per_audio_hour").decimalValue()));
        assertEquals(0, new BigDecimal("1.32").compareTo(snap.get("price_in_per_m").decimalValue()),
                "快照必须含 price_in_per_m=1.32（判据）");
        assertEquals(0, new BigDecimal("3.96").compareTo(snap.get("price_out_per_m").decimalValue()));
        assertTrue(snap.get("capabilities").get("llm").get("json").asBoolean());
        assertTrue(snap.get("selected_at").asText().contains("+08:00"), "selected_at 带 +08:00 偏移");
    }

    @Test
    void presetUnavailableWhenReferencedRowMissing() {
        when(reader.loadEnabled()).thenReturn(List.of(LOCAL_ASR, FLASH, PRO)); /* 缺 deepseek/asr */

        ApiException e = assertThrows(ApiException.class,
                () -> service().select(null, false, null, false, "quality"));

        assertEquals(400, e.getStatus());
        assertEquals("MODEL_UNAVAILABLE", e.getCode(), "预设引用行不在目录 → MODEL_UNAVAILABLE（不是 INVALID_MODEL）");
        assertTrue(e.getMessage().contains("deepseek/asr"), "原因要带具体模型：" + e.getMessage());
    }

    @Test
    void presetUnavailableWhenLlmKeyMissing() {
        ApiException e = assertThrows(ApiException.class,
                () -> service(false, true).select(null, false, null, false, "budget"));

        assertEquals("MODEL_UNAVAILABLE", e.getCode());
        assertTrue(e.getMessage().contains("未配置平台 LLM Key"), "可用性原因原样透传：" + e.getMessage());
    }

    @Test
    void unknownPresetRejectedAsInvalidParam() {
        ApiException e = assertThrows(ApiException.class,
                () -> service().select(null, false, null, false, "cheapest"));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
    }

    @Test
    void presetAndExplicitModelAreMutuallyExclusive() {
        ApiException asrConflict = assertThrows(ApiException.class,
                () -> service().select("local/faster-whisper-small", true, null, false, "offline"));
        assertEquals("INVALID_PARAM", asrConflict.getCode());

        ApiException llmConflict = assertThrows(ApiException.class,
                () -> service().select(null, false, "deepseek/deepseek-flash", true, "offline"));
        assertEquals("INVALID_PARAM", llmConflict.getCode());
    }

    @Test
    void explicitSelectionValidatesAndWritesUserSource() throws Exception {
        TaskModelSelection selection = service().select(
                "deepseek/asr", true, "deepseek/deepseek-v4-pro", true, null);

        assertEquals("deepseek/asr", selection.asrModel(), "显式选择允许裸 model 或 provider/model");
        assertEquals("deepseek/deepseek-v4-pro", selection.llmModel());
        JsonNode snap = snapshot(selection);
        assertEquals("user", snap.get("source").asText());
        assertTrue(snap.get("preset_id").isNull());
    }

    @Test
    void explicitMissingModelRejected() {
        ApiException e = assertThrows(ApiException.class,
                () -> service().select("no/such-model", true, null, false, null));
        assertEquals("INVALID_MODEL", e.getCode());
        assertEquals(400, e.getStatus());
    }

    @Test
    void explicitKindMismatchRejected() {
        ApiException e = assertThrows(ApiException.class,
                () -> service().select("deepseek/deepseek-flash", true, null, false, null));
        assertEquals("INVALID_MODEL", e.getCode(), "asr 字段传 llm 模型必须 400 INVALID_MODEL");
        assertTrue(e.getMessage().contains("kind"), "原因要说明类型不匹配：" + e.getMessage());
    }

    @Test
    void explicitUnavailableModelRejected() {
        ApiException e = assertThrows(ApiException.class,
                () -> service(false, true).select(null, false, "deepseek/deepseek-flash", true, null));
        assertEquals("MODEL_UNAVAILABLE", e.getCode());
        assertTrue(e.getMessage().contains("deepseek/deepseek-flash"));
    }

    @Test
    void explicitEmptyLlmMeansOffline() throws Exception {
        TaskModelSelection selection = service().select(null, false, "", true, null);

        assertNull(selection.llmModel(), "显式空 llm_model = 纯离线 → task.llm_model = NULL");
        JsonNode snap = snapshot(selection);
        assertEquals("user", snap.get("source").asText());
        assertTrue(snap.get("llm_model").isNull(), "快照 llm_model:null");
        assertTrue(snap.get("provider").get("llm").isNull());
        assertTrue(snap.get("price_in_per_m").isNull());
        assertEquals("local/faster-whisper-small", selection.asrModel(), "未选 ASR → 默认配置匹配（small→本地行）");
    }

    @Test
    void blankAsrFallsBackToDefaultAsr() {
        TaskModelSelection selection = service().select("", true, "deepseek/deepseek-flash", true, null);

        assertEquals("local/faster-whisper-small", selection.asrModel(), "asr 空串按没传处理");
        assertEquals("deepseek/deepseek-flash", selection.llmModel());
    }

    @Test
    void defaultSelectionUsesConfiguredModelsAndWritesSnapshot() throws Exception {
        TaskModelSelection selection = service().select(null, false, null, false, null);

        assertEquals("local/faster-whisper-small", selection.asrModel(), "ASR_MODEL=small 按包含规则匹配本地行");
        assertEquals("deepseek/deepseek-flash", selection.llmModel(), "LLM_MODEL=deepseek-flash 精确匹配");
        JsonNode snap = snapshot(selection);
        assertEquals("default", snap.get("source").asText());
        assertTrue(snap.get("preset_id").isNull());
        assertEquals(0, new BigDecimal("0.3").compareTo(snap.get("price_in_per_m").decimalValue()));
        assertEquals(0, new BigDecimal("0.01").compareTo(snap.get("price_per_audio_hour").decimalValue()));
    }

    @Test
    void defaultLlmOfflineWhenPlatformLlmDisabled() throws Exception {
        TaskModelSelection selection = service(false, true).select(null, false, null, false, null);

        assertNull(selection.llmModel(), "空 Key 环境默认按纯离线，不写不可调用的模型");
        JsonNode snap = snapshot(selection);
        assertEquals("default", snap.get("source").asText());
        assertTrue(snap.get("llm_model").isNull());
        assertFalse(selection.snapshotJson().contains("deepseek-flash"));
    }

    @Test
    void defaultWritesNoSnapshotWhenCatalogMissing() {
        when(reader.loadEnabled()).thenReturn(List.of());
        when(defaultCatalog.findAsr("small")).thenReturn(null);

        TaskModelSelection selection = service().select(null, false, null, false, null);

        assertNull(selection.snapshotJson(), "目录匹配不到 → 不写快照（任务照常创建，由调用方保证）");
        assertNull(selection.asrModel());
        assertNull(selection.llmModel());
        assertFalse(selection.hasSnapshot());
    }
}