package com.meetingnotes.usage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P1-C2：一次任务写 ASR + LLM 两行；金额按 catalog 快照价重算；无 LLM 调用时 estimated=true。 */
@ExtendWith(MockitoExtension.class)
class UsageRecorderTest {

    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private ModelCatalogRepository catalog;

    private UsageRecorder recorder;

    @BeforeEach
    void setUp() {
        recorder = new UsageRecorder(jdbc, catalog, "deepseek-flash", "small");
    }

    private void stubCatalog() {
        when(jdbc.queryForObject("SELECT user_id FROM task WHERE id = ?", Long.class, 7L)).thenReturn(1L);
        when(catalog.findAsr("small")).thenReturn(new CatalogRow(1, "local", "faster-whisper-small", "asr",
                new BigDecimal("0.01"), null, null));
        when(catalog.findLlm("deepseek-flash")).thenReturn(new CatalogRow(3, "deepseek", "deepseek-flash", "llm",
                null, new BigDecimal("0.3"), new BigDecimal("1.2")));
    }

    private Object[] captureParams() {
        ArgumentCaptor<Object[]> params = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(org.mockito.ArgumentMatchers.anyString(), params.capture());
        return params.getValue();
    }

    @Test
    void writesOneAsrAndOneLlmRowWithSnapshotPrices() {
        stubCatalog();
        recorder.record(7L, "transcript", new UsageSnapshot(1800.0, 1000, 500, 1, false));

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

    @Test
    void noLlmCallStillWritesEstimatedLlmRow() {
        stubCatalog();
        recorder.record(7L, "你好世界", new UsageSnapshot(0.0, 0, 0, 0, false));

        Object[] p = captureParams();
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) p[5]), "PASTE 无音频 → ASR 0 秒");
        assertEquals(0, new BigDecimal("2").compareTo((BigDecimal) p[17]), "4 个汉字 → 2 token（字符估算）");
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) p[18]));
        assertEquals(0, new BigDecimal("0.00000060").compareTo((BigDecimal) p[21]));
        assertEquals(Boolean.TRUE, p[23], "无真实 usage 必须 estimated=true");
    }

    @Test
    void realLlmUsageIsNotMarkedEstimated() {
        stubCatalog();
        recorder.record(7L, "transcript", new UsageSnapshot(0.0, 10, 20, 2, false));
        Object[] p = captureParams();
        assertFalse((Boolean) p[23]);
        assertTrue(((BigDecimal) p[21]).signum() > 0);
    }
}