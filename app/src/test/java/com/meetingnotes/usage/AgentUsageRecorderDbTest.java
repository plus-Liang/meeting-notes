package com.meetingnotes.usage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P5-C2：内部 LLM 代理记账的**真 SQL** 测试（H2 MODE=PostgreSQL）。
 *
 * <p>核心断言：每次成功调用**恰好 1 行** {@code source='agent', kind='llm'}；金额 = units×catalog 快照单价
 * （P1 的 {@link Pricing} 公式不动）；{@code funded_by} 跟随出资方；模型名精确匹配 catalog（不把 pro 记成 flash 价）；
 * catalog 缺行时仍写 1 行占位（0 价 + provider=unknown），绝不静默丢账。
 */
class AgentUsageRecorderDbTest {

    private static final String URL = "jdbc:h2:mem:agentusage;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";

    private JdbcTemplate jdbc;
    private AgentUsageRecorder recorder;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        for (String ddl : schema()) {
            jdbc.execute(ddl);
        }
        jdbc.update("INSERT INTO model_catalog (id, provider, model, kind, price_in_per_m, price_out_per_m, enabled)"
                + " VALUES (1, 'deepseek', 'deepseek-flash', 'llm', 0.3, 1.2, TRUE)");
        jdbc.update("INSERT INTO model_catalog (id, provider, model, kind, price_in_per_m, price_out_per_m, enabled)"
                + " VALUES (2, 'deepseek', 'deepseek-v4-pro', 'llm', 1.32, 3.96, TRUE)");
        recorder = new AgentUsageRecorder(jdbc, new ModelCatalogRepository(jdbc));
    }

    @Test
    void writesExactlyOneAgentRowWithSnapshotPriceAndPlatformFunding() {
        recorder.record(new AgentUsageRecorder.AgentCallUsage(9L, 2L, "deepseek-flash",
                1_000_000L, 500_000L, false, false));

        List<Map<String, Object>> rows = rows();
        assertEquals(1, rows.size(), "一次成功调用只写 1 行");
        Map<String, Object> row = rows.get(0);
        assertEquals("agent", row.get("SOURCE"));
        assertEquals("llm", row.get("KIND"));
        assertEquals("deepseek", row.get("PROVIDER"));
        assertEquals("deepseek-flash", row.get("MODEL"));
        assertEquals("platform", row.get("FUNDED_BY"));
        assertEquals(false, row.get("ESTIMATED"));
        assertEquals(0, decimal(row, "UNITS_IN").compareTo(new BigDecimal("1000000")));
        assertEquals(0, decimal(row, "UNITS_OUT").compareTo(new BigDecimal("500000")));
        // 0.3 + 1.2×0.5 = 0.9 元（单价来自 catalog：元/百万 token → 元/token）
        assertEquals(0, decimal(row, "AMOUNT_CNY").compareTo(new BigDecimal("0.9")),
                "金额必须 = units×快照单价，P1 公式不动");
        assertEquals(0, decimal(row, "UNIT_PRICE_IN").compareTo(Pricing.llmUnitPrice(new BigDecimal("0.3"))));
        assertEquals(0, decimal(row, "UNIT_PRICE_OUT").compareTo(Pricing.llmUnitPrice(new BigDecimal("1.2"))));
    }

    @Test
    void userFundedAndEstimatedFlagsArePersisted() {
        recorder.record(new AgentUsageRecorder.AgentCallUsage(10L, 5L, "deepseek-flash",
                100L, 20L, true, true));

        Map<String, Object> row = rows().get(0);
        assertEquals("user", row.get("FUNDED_BY"), "用户自带 Key → funded_by=user（金额照记，不占平台预算）");
        assertEquals(true, row.get("ESTIMATED"));
    }

    @Test
    void proModelIsPricedByItsOwnCatalogRowNotTheCheapest() {
        recorder.record(new AgentUsageRecorder.AgentCallUsage(11L, 2L, "deepseek-v4-pro",
                1_000_000L, 0L, false, false));

        Map<String, Object> row = rows().get(0);
        assertEquals("deepseek-v4-pro", row.get("MODEL"));
        assertEquals(0, decimal(row, "AMOUNT_CNY").compareTo(new BigDecimal("1.32")),
                "精确匹配 pro 行，不能按 flash 最低价记账");
    }

    @Test
    void unknownModelFallsBackDeterministicallyAndStillWritesOneRow() {
        recorder.record(new AgentUsageRecorder.AgentCallUsage(12L, 2L, "some-other-model",
                1_000_000L, 0L, false, false));

        List<Map<String, Object>> rows = rows();
        assertEquals(1, rows.size());
        assertEquals("deepseek-flash", rows.get(0).get("MODEL"), "catalog 匹配兜底 = 输入单价最低行");
        assertEquals(0, decimal(rows.get(0), "AMOUNT_CNY").compareTo(new BigDecimal("0.3")));
    }

    @Test
    void emptyCatalogStillWritesOnePlaceholderRow() {
        jdbc.execute("DELETE FROM model_catalog");
        recorder.record(new AgentUsageRecorder.AgentCallUsage(13L, 2L, "deepseek-flash",
                100L, 20L, false, false));

        List<Map<String, Object>> rows = rows();
        assertEquals(1, rows.size(), "没有快照也要留下 1 行，绝不静默丢账");
        assertEquals("unknown", rows.get(0).get("PROVIDER"));
        assertEquals(true, rows.get(0).get("ESTIMATED"));
        assertEquals(0, decimal(rows.get(0), "AMOUNT_CNY").compareTo(BigDecimal.ZERO));
    }

    private List<Map<String, Object>> rows() {
        return jdbc.queryForList("SELECT * FROM usage_record ORDER BY id");
    }

    private static BigDecimal decimal(Map<String, Object> row, String column) {
        Object value = row.get(column);
        assertTrue(value instanceof BigDecimal, column + " 应为 NUMERIC：" + value);
        return (BigDecimal) value;
    }

    private static String[] schema() {
        return new String[]{
                "CREATE TABLE model_catalog (id BIGINT PRIMARY KEY, provider VARCHAR(64) NOT NULL, "
                        + "model VARCHAR(64) NOT NULL, kind VARCHAR(16) NOT NULL, price_per_audio_hour NUMERIC, "
                        + "price_in_per_m NUMERIC, price_out_per_m NUMERIC, enabled BOOLEAN NOT NULL DEFAULT TRUE)",
                "CREATE TABLE usage_record (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "task_id BIGINT NOT NULL, user_id BIGINT NOT NULL, provider VARCHAR(64) NOT NULL, "
                        + "model VARCHAR(64) NOT NULL, kind VARCHAR(16) NOT NULL, units_in NUMERIC NOT NULL, "
                        + "units_out NUMERIC NOT NULL DEFAULT 0, unit_price_in NUMERIC NOT NULL, "
                        + "unit_price_out NUMERIC NOT NULL DEFAULT 0, amount_cny NUMERIC NOT NULL, "
                        + "funded_by VARCHAR(16) NOT NULL, estimated BOOLEAN NOT NULL DEFAULT FALSE, "
                        + "source VARCHAR(16) NOT NULL DEFAULT 'task', "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())"
        };
    }
}