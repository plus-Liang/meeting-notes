package com.meetingnotes.usage;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** P1-C2 模型匹配规则：LLM 精确 → 最低输入价回退；ASR 精确 → 包含 → 最低音频价。 */
class CatalogMatcherTest {

    private static CatalogRow asr(long id, String provider, String model, String price) {
        return new CatalogRow(id, provider, model, "asr", new BigDecimal(price), null, null);
    }

    private static CatalogRow llm(long id, String model, String in, String out) {
        return new CatalogRow(id, "deepseek", model, "llm", null, new BigDecimal(in), new BigDecimal(out));
    }

    private static final List<CatalogRow> ASR_ROWS = List.of(
            asr(1, "local", "faster-whisper-small", "0.01"),
            asr(2, "deepseek", "asr", "0.83"));

    private static final List<CatalogRow> LLM_ROWS = List.of(
            llm(3, "deepseek-flash", "0.3", "1.2"),
            llm(4, "deepseek-v4-pro", "1.32", "3.96"));

    @Test
    void llmExactMatchWins() {
        assertEquals("deepseek-v4-pro", CatalogMatcher.pickLlm(LLM_ROWS, "deepseek-v4-pro").model());
        assertEquals("deepseek-flash", CatalogMatcher.pickLlm(LLM_ROWS, "DeepSeek-Flash").model(), "忽略大小写");
    }

    @Test
    void llmFallsBackToCheapestInputPrice() {
        assertEquals("deepseek-flash", CatalogMatcher.pickLlm(LLM_ROWS, "not-in-catalog").model());
        assertEquals("deepseek-flash", CatalogMatcher.pickLlm(LLM_ROWS, "").model(), "空 LLM_MODEL（空 Key/EXTRACTIVE）回退");
        assertEquals("deepseek-flash", CatalogMatcher.pickLlm(LLM_ROWS, null).model());
    }

    @Test
    void asrSmallMatchesWhisperModelByContains() {
        assertEquals(1L, CatalogMatcher.pickAsr(ASR_ROWS, "small").id(), "ASR_MODEL=small 命中 faster-whisper-small");
        assertEquals("local", CatalogMatcher.pickAsr(ASR_ROWS, "small").provider());
    }

    @Test
    void asrExactAndPriceFallback() {
        assertEquals(2L, CatalogMatcher.pickAsr(ASR_ROWS, "ASR").id(), "精确匹配忽略大小写");
        assertEquals(1L, CatalogMatcher.pickAsr(ASR_ROWS, "").id(), "空配置 → 最低音频单价");
        assertEquals(1L, CatalogMatcher.pickAsr(ASR_ROWS, "unknown").id(), "未命中 → 最低音频单价");
    }

    @Test
    void emptyCatalogYieldsNull() {
        assertNull(CatalogMatcher.pickAsr(List.of(), "small"));
        assertNull(CatalogMatcher.pickLlm(List.of(), "deepseek-flash"));
    }
}