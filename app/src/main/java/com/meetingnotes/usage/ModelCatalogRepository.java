package com.meetingnotes.usage;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 只读取 model_catalog 中「kind 匹配且 enabled」的行，匹配规则收敛在 {@link CatalogMatcher}。
 * 单价不缓存：任务完成时现查，保证 usage_record 写的是**写入当时**的 catalog 快照价。
 */
@Repository
public class ModelCatalogRepository {

    private static final String SELECT_ROWS = """
            SELECT id, provider, model, kind, price_per_audio_hour, price_in_per_m, price_out_per_m
            FROM model_catalog WHERE kind = ? AND enabled = TRUE ORDER BY id
            """;

    private final JdbcTemplate jdbc;

    public ModelCatalogRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** ASR 行：按 {@link CatalogMatcher#pickAsr} 规则；catalog 空则 null。 */
    public CatalogRow findAsr(String configuredModel) {
        return CatalogMatcher.pickAsr(load("asr"), configuredModel);
    }

    /** LLM 行：按 {@link CatalogMatcher#pickLlm} 规则；catalog 空则 null。 */
    public CatalogRow findLlm(String configuredModel) {
        return CatalogMatcher.pickLlm(load("llm"), configuredModel);
    }

    public List<CatalogRow> load(String kind) {
        return jdbc.query(SELECT_ROWS, (rs, i) -> new CatalogRow(
                rs.getLong("id"),
                rs.getString("provider"),
                rs.getString("model"),
                rs.getString("kind"),
                rs.getBigDecimal("price_per_audio_hour"),
                rs.getBigDecimal("price_in_per_m"),
                rs.getBigDecimal("price_out_per_m")), kind);
    }
}