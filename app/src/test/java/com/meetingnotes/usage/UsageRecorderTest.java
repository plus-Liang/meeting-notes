package com.meetingnotes.usage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P1-C2：一次任务写 ASR + LLM 两行；金额按 catalog 快照价重算。
 * P2-C3：LLM 行按**实际调用模型**取单价（降级 flash 就按 flash 计）；零 LLM 调用写 0 费用占位行（不伪造费用）。
 */
@ExtendWith(MockitoExtension.class)
class UsageRecorderTest {

    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private ModelCatalogRepository catalog;

    private UsageRecorder recorder;

    private static final CatalogRow ASR = new CatalogRow(1, "local", "faster-whisper-small", "asr",
            new BigDecimal("0.01"), null, null);
    private static final CatalogRow FLASH = new CatalogRow(3, "deepseek", "deepseek-flash", "llm",
            null, new BigDecimal("0.3"), new BigDecimal("1.2"));
    private static final CatalogRow PRO = new CatalogRow(4, "deepseek", "deepseek-v4-pro", "llm",
            null, new BigDecimal("1.32"), new BigDecimal("3.96"));

    @BeforeEach
    void setUp() {
        recorder = new UsageRecorder(jdbc, catalog, "deepseek-flash", "small");
    }

    private void stubTask(long taskId, String asrModel, String llmModel) {
        Map<String, Object> row = new java.util.HashMap<>();
        row.put("user_id", 1L);
        row.put("asr_model", asrModel);
        row.put("llm_model", llmModel);
        when(jdbc.queryForList(UsageRecorder.SELECT_TASK, taskId)).thenReturn(List.of(row));
        lenient().when(catalog.load("asr")).thenReturn(List.of(ASR));
        lenient().when(catalog.load("llm")).thenReturn(List.of(FLASH, PRO));
    }

    private Object[] captureParams() {
        ArgumentCaptor<Object[]> params = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(org.mockito.ArgumentMatchers.anyString(), params.capture());
        return params.getValue();
    }

    @Test
    void writesOneAsrAndOneLlmRowWithSnapshotPrices() {
        stubTask(7L, "local/faster-whisper-small", "deepseek/deepseek-flash");
        recorder.record(7L, "transcript", new UsageSnapshot(1800.0, 1000, 500, 1, false, "deepseek-flash"));

        Object[] p = captureParams();
        assertEquals(24, p.length, "两行 × 12 列 = 一条 INSERT 24 个参数");

        assertEquals(7L, p[0]);
        assertEquals(1L, p[1]);
        assertEquals("local", p[2]);
        assertEquals("faster-whisper-small", p[3]);
        assertEquals("asr", p[4]);
        assertEquals(0, new BigDecimal("1800.000").compareTo((BigDecimal) p[5]));
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) p[6]));
        assertEquals(0, new BigDecimal("0.000002777778").compareTo((BigDecimal) p[7]), "price_per_audio_hour/3600");
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) p[8]));
        assertEquals(0, new BigDecimal("0.00500000").compareTo((BigDecimal) p[9]));
        assertEquals("platform", p[10]);
        assertEquals(Boolean.FALSE, p[11]);

        assertEquals(7L, p[12]);
        assertEquals("deepseek", p[14]);
        assertEquals("deepseek-flash", p[15]);
        assertEquals("llm", p[16]);
        assertEquals(0, new BigDecimal("1000").compareTo((BigDecimal) p[17]));
        assertEquals(0, new BigDecimal("500").compareTo((BigDecimal) p[18]));
        assertEquals(0, new BigDecimal("0.0000003").compareTo((BigDecimal) p[19]), "price_in_per_m/1e6");
        assertEquals(0, new BigDecimal("0.0000012").compareTo((BigDecimal) p[20]), "price_out_per_m/1e6");
        assertEquals(0, new BigDecimal("0.00090000").compareTo((BigDecimal) p[21]));
        assertEquals("platform", p[22]);
        assertEquals(Boolean.FALSE, p[23]);
    }

    /** P2-C3：实际用 pro → usage 行 model=pro、单价按 pro（1.32/3.96），不按任务快照的 flash 价。 */
    @Test
    void proSelectionIsBilledAtProPrices() {
        stubTask(8L, "local/faster-whisper-small", "deepseek/deepseek-v4-pro");
        recorder.record(8L, "transcript", new UsageSnapshot(0.0, 1000, 500, 1, false, "deepseek-v4-pro"));

        Object[] p = captureParams();
        assertEquals("deepseek-v4-pro", p[15], "usage 行写实际模型");
        assertEquals(0, new BigDecimal("0.00000132").compareTo((BigDecimal) p[19]), "pro 输入单价 1.32/1e6，实际 " + p[19]);
        assertEquals(0, new BigDecimal("0.00000396").compareTo((BigDecimal) p[20]), "pro 输出单价 3.96/1e6");
        assertEquals(0, new BigDecimal("0.00330000").compareTo((BigDecimal) p[21]), "1000×1.32e-6 + 500×3.96e-6");
    }

    /** P2-C3：任务选 pro 但实际降级 flash → 行 model=flash、单价按 flash（账单按实际，不按快照）。 */
    @Test
    void fallbackToFlashIsBilledAtFlashPricesNotSelection() {
        stubTask(9L, "local/faster-whisper-small", "deepseek/deepseek-v4-pro");
        recorder.record(9L, "transcript", new UsageSnapshot(0.0, 1000, 500, 2, true, "deepseek-flash"));

        Object[] p = captureParams();
        assertEquals("deepseek-flash", p[15], "降级后按实际 flash 写行");
        assertEquals(0, new BigDecimal("0.0000003").compareTo((BigDecimal) p[19]));
        assertEquals(0, new BigDecimal("0.00090000").compareTo((BigDecimal) p[21]), "不按 pro 价计费");
        assertEquals(Boolean.TRUE, p[23]);
    }

    /** P2-C3：零 LLM 调用（纯离线）→ 仍写 llm 行，但 units/单价/金额全 0、estimated=false、local/extractive。 */
    @Test
    void noLlmCallWritesZeroCostExtractiveRow() {
        stubTask(10L, "local/faster-whisper-small", null);
        recorder.record(10L, "你好世界", new UsageSnapshot(0.0, 0, 0, 0, false, null));

        Object[] p = captureParams();
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) p[5]), "PASTE 无音频 → ASR 0 秒");
        assertEquals("local", p[14], "零调用占位行 provider=local");
        assertEquals("extractive", p[15], "零调用占位行 model=extractive");
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) p[17]));
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) p[18]));
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) p[19]));
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) p[20]));
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) p[21]), "不伪造费用");
        assertEquals(Boolean.FALSE, p[23], "零调用不是估算值");
    }

    @Test
    void realLlmUsageIsNotMarkedEstimated() {
        stubTask(11L, "local/faster-whisper-small", "deepseek/deepseek-flash");
        recorder.record(11L, "transcript", new UsageSnapshot(0.0, 10, 20, 2, false, "deepseek-flash"));
        Object[] p = captureParams();
        assertFalse((Boolean) p[23]);
        assertEquals("deepseek-flash", p[15]);
    }

    /* ---- P4-C3b：funded_by 路由（LLM 行跟用户 Key，ASR 行恒平台） ---- */

    @Test
    void userFundedLlmRowIsMarkedUserWhileAsrStaysPlatform() {
        stubTask(12L, "local/faster-whisper-small", "deepseek/deepseek-flash");
        recorder.record(12L, "transcript", new UsageSnapshot(1800.0, 1000, 500, 1, false, "deepseek-flash", true));

        Object[] p = captureParams();
        assertEquals("platform", p[10], "ASR 行恒 platform（本地 ASR 平台承担）");
        assertEquals("user", p[22], "用用户 Key 的 LLM 行记 funded_by=user");
        assertEquals(0, new BigDecimal("0.00090000").compareTo((BigDecimal) p[21]), "金额照记（用户成本）");
    }

    @Test
    void zeroLlmCallPlaceholderStaysPlatformEvenIfFlagSet() {
        stubTask(13L, "local/faster-whisper-small", null);
        recorder.record(13L, "你好世界", new UsageSnapshot(0.0, 0, 0, 0, false, null, true));

        Object[] p = captureParams();
        assertEquals("platform", p[22], "零 LLM 调用占位行不伪造 user 出资");
    }
}
