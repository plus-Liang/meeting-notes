package com.meetingnotes.usage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4-C4：{@link BillingRepository} 的**真实 SQL 聚合**语义（H2 MODE=PostgreSQL；mock jdbc 会假绿）。
 *
 * <p>钉住：①月窗口左闭右开（上月末秒不计、下月首秒不计）；②只聚合本人/管理员看板只按 user 聚合；
 * ③funded_by 分列 + total 恒等于两列之和；④ASR 秒 / LLM token / Agent 次数口径；
 * ⑤任务账单的新→旧、limit、回收站排除、零用量任务保留、BYOK 标识；
 * ⑥空数据全 0/空数组。真实 PG 的 TIMESTAMPTZ 与迁移由隔离栈 + 生产库副本验证。
 */
class BillingRepositoryDbTest {

    private static final String URL = "jdbc:h2:mem:billing_repo;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-15T12:00:00+08:00");

    private JdbcTemplate jdbc;
    private BillingRepository repository;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP TABLE IF EXISTS usage_record");
        jdbc.execute("DROP TABLE IF EXISTS task");
        jdbc.execute("DROP TABLE IF EXISTS app_user");
        jdbc.execute("""
                CREATE TABLE task (
                    id BIGINT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    display_name VARCHAR(120),
                    status VARCHAR(16) NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    deleted_at TIMESTAMP WITH TIME ZONE
                )
                """);
        jdbc.execute("""
                CREATE TABLE app_user (
                    id BIGINT PRIMARY KEY,
                    username VARCHAR(32) NOT NULL,
                    plan VARCHAR(16) NOT NULL,
                    role VARCHAR(16) NOT NULL
                )
                """);
        createUsageRecordFromV21();
        repository = new BillingRepository(jdbc);
    }

    /** low-3（D-294）：usage_record 用**迁移本体** V21 建表，列/约束/默认值与真库一致。 */
    private void createUsageRecordFromV21() throws Exception {
        InputStream stream = BillingRepositoryDbTest.class.getResourceAsStream("/db/migration/V21__usage_record.sql");
        if (stream == null) {
            throw new IllegalStateException("classpath 找不到 V21__usage_record.sql");
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            StringBuilder statement = new StringBuilder();
            for (String line; (line = reader.readLine()) != null; ) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                    continue;
                }
                statement.append(line.replace("TIMESTAMPTZ", "TIMESTAMP WITH TIME ZONE")).append('\n');
                if (trimmed.endsWith(";")) {
                    jdbc.execute(statement.toString().trim());
                    statement.setLength(0);
                }
            }
        }
    }

    /* ---------------- 构造工具 ---------------- */

    private void user(long id, String username) {
        jdbc.update("INSERT INTO app_user (id, username, plan, role) VALUES (?, ?, 'free', 'USER')", id, username);
    }

    private void task(long id, long userId, String name, String status, String createdAt, String deletedAt) {
        jdbc.update("INSERT INTO task (id, user_id, display_name, status, created_at, deleted_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                id, userId, name, status, OffsetDateTime.parse(createdAt),
                deletedAt == null ? null : OffsetDateTime.parse(deletedAt));
    }

    private void usage(long userId, long taskId, String kind, String unitsIn, String unitsOut,
                       String amountCny, String fundedBy, OffsetDateTime createdAt) {
        jdbc.update("INSERT INTO usage_record (task_id, user_id, provider, model, kind, units_in, units_out, "
                        + "unit_price_in, unit_price_out, amount_cny, funded_by, estimated, created_at) "
                        + "VALUES (?, ?, 'test', 'test', ?, ?, ?, 0, 0, ?, ?, FALSE, ?)",
                taskId, userId, kind, new BigDecimal(unitsIn), new BigDecimal(unitsOut),
                new BigDecimal(amountCny), fundedBy, createdAt);
    }

    private static BigDecimal money(String value) {
        return new BigDecimal(value);
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, money(expected).compareTo(actual), "期望 " + expected + "，实际 " + actual);
    }

    private BillingWindow december() {
        return BillingWindow.of(YearMonth.of(2026, 12));
    }

    /* ---------------- 月汇总 ---------------- */

    @Test
    void monthTotalsSplitsFundedByAndCountsAsrSecondsAndLlmTokens() {
        user(7, "alice");
        usage(7, 1, "asr", "600", "0", "0.50", "platform", NOW);
        usage(7, 1, "llm", "100", "50", "0.30", "platform", NOW);
        usage(7, 2, "llm", "10", "5", "0.20", "user", NOW);
        // 干扰项：他人 / 上月最后一秒 / 下月第一秒
        usage(8, 9, "asr", "999", "0", "9.99", "platform", NOW);
        usage(7, 3, "asr", "3600", "0", "0.99", "platform",
                OffsetDateTime.parse("2026-11-30T23:59:59+08:00"));
        usage(7, 4, "asr", "60", "0", "0.88", "platform",
                OffsetDateTime.parse("2027-01-01T00:00:00+08:00"));

        BillingRepository.MonthTotals totals = repository.monthTotals(7, december().start(), december().end());

        assertMoney("0.80", totals.platformCny());
        assertMoney("0.20", totals.userCny());
        assertMoney("600", totals.asrSeconds());
        assertEquals(165L, totals.llmTokens().longValue(), "100+50+10+5");
    }

    @Test
    void monthTotalsIsZeroOnEmptyTable() {
        BillingRepository.MonthTotals totals = repository.monthTotals(7, december().start(), december().end());

        assertMoney("0", totals.platformCny());
        assertMoney("0", totals.userCny());
        assertMoney("0", totals.asrSeconds());
        assertEquals(0L, totals.llmTokens().longValue());
    }

    /* ---------------- 任务账单 ---------------- */

    @Test
    void recentTasksOnlyOwnNonDeletedNewestFirstWithCostsAndByok() {
        user(7, "alice");
        user(8, "bob");
        task(1, 7, "周会", "DONE", "2026-12-10T10:00:00+08:00", null);
        task(2, 7, null, "PENDING", "2026-12-10T11:00:00+08:00", null);
        task(3, 7, "BYOK 任务", "DONE", "2026-12-10T09:00:00+08:00", null);
        task(4, 8, "他人任务", "DONE", "2026-12-10T12:00:00+08:00", null);
        task(5, 7, "回收站任务", "DONE", "2026-12-10T13:00:00+08:00", "2026-12-11T09:00:00+08:00");
        usage(7, 1, "asr", "120", "0", "0.10", "platform", NOW);
        usage(7, 1, "llm", "10", "5", "0.02", "platform", NOW);
        usage(7, 3, "asr", "60", "0", "0.01", "platform", NOW);
        usage(7, 3, "llm", "40", "10", "0.05", "user", NOW);
        usage(8, 4, "asr", "60", "0", "0.01", "platform", NOW);
        usage(7, 5, "asr", "60", "0", "0.01", "platform", NOW);

        List<BillingRepository.TaskBillingRow> top2 = repository.recentTasks(7, 2);

        assertEquals(2, top2.size());
        assertEquals(2L, top2.get(0).taskId(), "最新的（11:00）排第一");
        assertNull(top2.get(0).name(), "display_name 为 NULL 时如实返回 null，由前端回退");
        assertEquals(0L, top2.get(0).agentCalls());
        assertMoney("0", top2.get(0).platformCny());
        assertFalse(top2.get(0).byok());
        assertEquals(1L, top2.get(1).taskId());
        assertEquals("周会", top2.get(1).name());
        assertMoney("0.12", top2.get(1).platformCny());
        assertMoney("120", top2.get(1).asrSeconds());
        assertEquals(1L, top2.get(1).agentCalls(), "同任务多条 llm 行也算 1 次");
        assertFalse(top2.get(1).byok());

        List<BillingRepository.TaskBillingRow> all = repository.recentTasks(7, 10);
        assertEquals(3, all.size(), "排除他人任务与回收站任务");
        assertEquals(List.of(2L, 1L, 3L), all.stream().map(BillingRepository.TaskBillingRow::taskId).toList());
        BillingRepository.TaskBillingRow byokRow = all.get(2);
        assertTrue(byokRow.byok());
        assertMoney("0.05", byokRow.userCny());
        assertMoney("0.01", byokRow.platformCny());
        assertFalse(repository.recentTasks(8, 10).stream()
                .anyMatch(row -> row.taskId() == 1L), "B 看不到 A 的任务");
    }

    /* ---------------- 管理员看板 ---------------- */

    @Test
    void monthlyByUserGroupsOrdersAndDedupesAgentCalls() {
        user(7, "alice");
        user(8, "bob");
        user(9, "carol");
        usage(7, 1, "asr", "600", "0", "0.80", "platform", NOW);
        usage(7, 2, "llm", "10", "5", "0.20", "user", NOW);
        usage(7, 3, "asr", "60", "0", "0.10", "platform", NOW);
        usage(8, 4, "llm", "10", "5", "0.20", "platform", NOW);
        usage(8, 4, "llm", "10", "5", "0.10", "platform", NOW);
        usage(7, 5, "asr", "3600", "0", "9.99", "platform",
                OffsetDateTime.parse("2026-11-30T23:59:59+08:00"));

        List<BillingRepository.UserCostRow> rows = repository.monthlyByUser(december().start(), december().end());

        assertEquals(2, rows.size(), "本月无用量用户不出现");
        assertEquals(List.of(7L, 8L), rows.stream().map(BillingRepository.UserCostRow::userId).toList());
        BillingRepository.UserCostRow alice = rows.get(0);
        assertEquals("alice", alice.username());
        assertMoney("0.90", alice.platformCny());
        assertMoney("0.20", alice.userCny());
        assertMoney("660", alice.asrSeconds());
        assertEquals(1L, alice.agentCalls());
        BillingRepository.UserCostRow bob = rows.get(1);
        assertEquals(1L, bob.agentCalls(), "同任务两条 llm 行只算 1 次");
        assertMoney("0.30", bob.platformCny());
        assertNull(rows.stream().filter(row -> row.userId() == 9L).findFirst().orElse(null));
    }
}