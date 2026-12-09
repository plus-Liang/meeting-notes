package com.meetingnotes.model;

import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * P2-C1 预估公式与校验（卡面写死口径）：
 * 1800 秒 + 1200 字 → asr 0.00500000 / llm 0.00064800 / total 0.00564800（flash）。
 * 另覆盖 chars=0、空 LLM（纯离线）、默认 ASR、非法 kind / 不存在 / 不可用 / 负数 / 溢出。
 */
@ExtendWith(MockitoExtension.class)
class ModelEstimateServiceTest {

    @Mock
    private ModelCatalogReader reader;

    @Test
    void estimatesAsrAndLlmFromCatalogPrices() {
        ModelEstimateService service = service(true, false, fourRows());

        EstimateResponse response = service.estimate(new EstimateRequest(
                "local/faster-whisper-small", "deepseek/deepseek-flash", 1800.0, 1200L));

        assertEquals(0, new BigDecimal("0.00500000").compareTo(response.asrCny()), "asr = 1800/3600 × 0.01");
        assertEquals(0, new BigDecimal("0.00064800").compareTo(response.llmCny()),
                "llm = 720×0.3/1e6 + 360×1.2/1e6（公式写死）");
        assertEquals(0, new BigDecimal("0.00564800").compareTo(response.totalCny()));
        assertEquals(8, response.asrCny().scale(), "金额 8 位小数");
        assertEquals(8, response.llmCny().scale());
        assertEquals(8, response.totalCny().scale());
        assertTrue(response.estimated(), "预估恒 estimated=true");
        assertEquals("promptTokens=ceil(chars*0.6), completionTokens=ceil(promptTokens*0.5), "
                + "ASR=audioSeconds/3600*price", response.assumption(), "assumption 逐字");
        assertEquals("local/faster-whisper-small", response.asrModel());
        assertEquals("deepseek/deepseek-flash", response.llmModel());
    }

    @Test
    void estimatesQualityPresetFromItsOwnPrices() {
        ModelEstimateService service = service(true, true, fourRows());

        EstimateResponse response = service.estimate(new EstimateRequest(
                "deepseek/asr", "deepseek/deepseek-v4-pro", 1800.0, 1200L));

        assertEquals(0, new BigDecimal("0.41500000").compareTo(response.asrCny()), "1800/3600 × 0.83");
        assertEquals(0, new BigDecimal("0.00237600").compareTo(response.llmCny()),
                "720×1.32/1e6 + 360×3.96/1e6");
        assertEquals(0, new BigDecimal("0.41737600").compareTo(response.totalCny()));
    }

    @Test
    void blankLlmModelMeansOfflineExtractiveWithZeroLlmCost() {
        ModelEstimateService service = service(true, false, fourRows());

        EstimateResponse response = service.estimate(new EstimateRequest(
                "local/faster-whisper-small", null, 1800.0, 1200L));

        assertNull(response.llmModel(), "空 llmModel = 纯离线，不回退到需要 Key 的默认 LLM");
        assertEquals(0, BigDecimal.ZERO.compareTo(response.llmCny()));
        assertEquals(0, new BigDecimal("0.00500000").compareTo(response.totalCny()));
        assertEquals(8, response.llmCny().scale());
    }

    @Test
    void zeroCharsProducesZeroLlmCostWithoutError() {
        ModelEstimateService service = service(true, false, fourRows());

        EstimateResponse response = service.estimate(new EstimateRequest(
                null, "deepseek/deepseek-flash", 0.0, 0L));

        assertEquals("local/faster-whisper-small", response.asrModel(), "空 asrModel = 目录缺省 ASR（本地行）");
        assertEquals(0, BigDecimal.ZERO.compareTo(response.asrCny()));
        assertEquals(0, BigDecimal.ZERO.compareTo(response.llmCny()));
        assertEquals(0, BigDecimal.ZERO.compareTo(response.totalCny()));
    }

    @Test
    void bareModelNameIsAcceptedWhenUnambiguous() {
        ModelEstimateService service = service(true, false, fourRows());

        EstimateResponse response = service.estimate(new EstimateRequest(
                null, "deepseek-flash", 1800.0, 1200L));

        assertEquals("deepseek/deepseek-flash", response.llmModel(), "裸 model 解析后回显 canonical provider/model");
        assertEquals(0, new BigDecimal("0.00064800").compareTo(response.llmCny()));
    }

    @Test
    void asrSlotRejectsLlmModelWithInvalidModel() {
        ModelEstimateService service = service(true, false, fourRows());

        ApiException error = assertThrows(ApiException.class, () -> service.estimate(
                new EstimateRequest("deepseek/deepseek-flash", null, 1800.0, 1200L)));

        assertEquals(400, error.getStatus());
        assertEquals("INVALID_MODEL", error.getCode());
        assertTrue(error.getMessage().contains("类型不匹配"), error.getMessage());
    }

    @Test
    void unknownModelIsRejectedWithInvalidModel() {
        ModelEstimateService service = service(true, false, fourRows());

        ApiException error = assertThrows(ApiException.class, () -> service.estimate(
                new EstimateRequest(null, "local/ghost-model", 1800.0, 1200L)));

        assertEquals(400, error.getStatus());
        assertEquals("INVALID_MODEL", error.getCode());
        assertTrue(error.getMessage().contains("不存在或未启用"), error.getMessage());
    }

    @Test
    void disabledRowIsNotResolvableBecauseItNeverEntersTheEnabledCatalog() {
        // reader.loadEnabled() 不含 disabled 行（SQL 已过滤，见 ModelCatalogReaderTest）；
        // 这里模拟用户拿一个只在库里下架行存在的标识来预估 → 必须 400 而不是 200。
        ModelEstimateService service = service(true, false, fourRows());

        ApiException error = assertThrows(ApiException.class, () -> service.estimate(
                new EstimateRequest("deepseek/deepseek-legacy", null, 1800.0, 1200L)));

        assertEquals("INVALID_MODEL", error.getCode());
    }

    @Test
    void ambiguousBareModelIsRejectedInsteadOfGuessed() {
        List<ModelRow> rows = List.of(
                new ModelRow(1, "local", "asr", "asr", new BigDecimal("0.01"), null, null, "CNY", Map.of()),
                new ModelRow(2, "deepseek", "asr", "asr", new BigDecimal("0.83"), null, null, "CNY", Map.of()));
        ModelEstimateService service = service(true, false, rows);

        ApiException error = assertThrows(ApiException.class, () -> service.estimate(
                new EstimateRequest("asr", null, 1800.0, 1200L)));

        assertEquals("INVALID_MODEL", error.getCode());
        assertTrue(error.getMessage().contains("歧义"), error.getMessage());
    }

    @Test
    void llmWithoutPlatformKeyIsRejectedWithModelUnavailable() {
        ModelEstimateService service = service(false, false, fourRows());

        ApiException error = assertThrows(ApiException.class, () -> service.estimate(
                new EstimateRequest(null, "deepseek/deepseek-flash", 1800.0, 1200L)));

        assertEquals(400, error.getStatus());
        assertEquals("MODEL_UNAVAILABLE", error.getCode());
        assertTrue(error.getMessage().contains("未配置平台 LLM Key"), error.getMessage());
    }

    @Test
    void cloudAsrWithoutConfigurationIsRejectedWithModelUnavailable() {
        ModelEstimateService service = service(true, false, fourRows());

        ApiException error = assertThrows(ApiException.class, () -> service.estimate(
                new EstimateRequest("deepseek/asr", null, 1800.0, 1200L)));

        assertEquals("MODEL_UNAVAILABLE", error.getCode());
        assertTrue(error.getMessage().contains("未配置云端 ASR"), error.getMessage());
    }

    @Test
    void negativeInputsAreRejectedWithInvalidParam() {
        // 参数校验发生在读目录之前，所以这里不需要 stub（Mockito 严格模式也不允许无用 stub）。
        ModelEstimateService service = new ModelEstimateService(reader, new ModelAvailability(true, false));

        ApiException negativeChars = assertThrows(ApiException.class, () -> service.estimate(
                new EstimateRequest(null, "deepseek/deepseek-flash", 1800.0, -1L)));
        assertEquals(400, negativeChars.getStatus());
        assertEquals("INVALID_PARAM", negativeChars.getCode());

        ApiException negativeSeconds = assertThrows(ApiException.class, () -> service.estimate(
                new EstimateRequest(null, null, -1.0, 0L)));
        assertEquals("INVALID_PARAM", negativeSeconds.getCode());
    }

    @Test
    void absurdCharCountIsRejectedInsteadOfOverflowing() {
        ModelEstimateService service = service(true, false, fourRows());

        ApiException error = assertThrows(ApiException.class, () -> service.estimate(
                new EstimateRequest(null, "deepseek/deepseek-flash", 0.0, Long.MAX_VALUE)));

        assertEquals("INVALID_PARAM", error.getCode());
        assertTrue(error.getMessage().contains("超出可预估范围"), error.getMessage());
    }

    private ModelEstimateService service(boolean llmEnabled, boolean cloudAsrEnabled, List<ModelRow> rows) {
        when(reader.loadEnabled()).thenReturn(rows);
        return new ModelEstimateService(reader, new ModelAvailability(llmEnabled, cloudAsrEnabled));
    }

    static List<ModelRow> fourRows() {
        return List.of(
                new ModelRow(1, "local", "faster-whisper-small", "asr", new BigDecimal("0.01"), null, null,
                        "CNY", Map.of("language", "zh", "offline", true)),
                new ModelRow(2, "deepseek", "asr", "asr", new BigDecimal("0.83"), null, null,
                        "CNY", Map.of("offline", false)),
                new ModelRow(3, "deepseek", "deepseek-flash", "llm", null,
                        new BigDecimal("0.3"), new BigDecimal("1.2"), "CNY", Map.of()),
                new ModelRow(4, "deepseek", "deepseek-v4-pro", "llm", null,
                        new BigDecimal("1.32"), new BigDecimal("3.96"), "CNY", Map.of()));
    }
}
