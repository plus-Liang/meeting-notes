package com.meetingnotes.model;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * 只读 {@code model_catalog} 的**启用行**（P2-C1）。
 *
 * <p>两个硬口径：
 * <ul>
 *   <li>SQL 里带 {@code enabled = TRUE} —— 下架行绝不能出现在目录/预设/预估里（反例卡面判据）；</li>
 *   <li>单价不从代码来：本类只搬运表值，金额计算在 {@link ModelEstimateService} 用表值现算。</li>
 * </ul>
 *
 * <p>SQL 故意保持朴素（单表 SELECT + WHERE），既能在真 PG 上跑，也能在 H2 PostgreSQL 模式的
 * 单测里复现「disabled 行被过滤」这件事（见 {@code ModelCatalogReaderTest}）。
 */
@Repository
public class ModelCatalogReader {

    private static final String SELECT_ENABLED = """
            SELECT id, provider, model, kind, price_per_audio_hour, price_in_per_m, price_out_per_m,
                   currency, capabilities
            FROM model_catalog
            WHERE enabled = TRUE
            ORDER BY kind, id
            """;

    private static final TypeReference<Map<String, Object>> CAPABILITIES_TYPE = new TypeReference<>() {
    };

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public ModelCatalogReader(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 全部启用行（kind 升序、同 kind 内按 id 升序，保证响应顺序稳定）。 */
    public List<ModelRow> loadEnabled() {
        return jdbc.query(SELECT_ENABLED, (rs, i) -> new ModelRow(
                rs.getLong("id"),
                rs.getString("provider"),
                rs.getString("model"),
                rs.getString("kind"),
                rs.getBigDecimal("price_per_audio_hour"),
                rs.getBigDecimal("price_in_per_m"),
                rs.getBigDecimal("price_out_per_m"),
                rs.getString("currency"),
                parseCapabilities(rs.getString("capabilities"))));
    }

    /** JSONB → Map；空/NULL 视作空标签集。内容非法属于数据事故，显式抛出而不是吞掉（M-6）。 */
    private Map<String, Object> parseCapabilities(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return mapper.readValue(json, CAPABILITIES_TYPE);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("model_catalog.capabilities 不是合法 JSON：" + json, e);
        }
    }
}
