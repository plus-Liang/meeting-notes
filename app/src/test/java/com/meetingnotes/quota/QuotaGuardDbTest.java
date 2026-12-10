package com.meetingnotes.quota;

import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4-C3：{@link QuotaGuard} 的**真实 SQL 聚合**语义（H2 MODE=PostgreSQL；mock jdbc 会假绿）。
 *
 * <p>钉住：①月/日窗口与跨月/跨日；②月/日/Agent 的「已用 >= 上限」与「已用+时长 > 上限」；
 * ③时长未知只在已用超额时拒绝；④plan 放行（byok/subscription）与 ADMIN 不受限；
 * ⑤预算 402（含 funded_by=user 排除、跨月排除、>= 判定）；⑥/quota 视图的数字与 null 语义。
 * 真 PG 的 TIMESTAMPTZ 类型/迁移由隔离栈 + 生产库副本验证（本测试只建所需最小表）。
 */
class QuotaGuardDbTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String URL = "jdbc:h2:mem:quota_guard_db;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-04-01T00:01:00+08:00");
    private static final OffsetDateTime LAST_MONTH_END = OffsetDateTime.parse("2026-03-31T23:59:59+08:00");

    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP TABLE IF EXISTS usage_record");
        jdbc.execute("DROP TABLE IF EXISTS app_user");
        jdbc.execute("""
                CREATE TABLE app_user (
                    id BIGINT PRIMARY KEY,
                    plan VARCHAR(16) NOT NULL,
                    role VARCHAR(16) NOT NULL,
                    budget_cny NUMERIC(12,2)
                )
                """);
        createUsageRecordFromV21();
    }

    /** low-3（D-294）：usage_record 用**迁移本体** V21 建表（不手抄列子集，列/约束/默认值与真库一致）。 */
    private void createUsageRecordFromV21() throws Exception {
        InputStream stream = QuotaGuardDbTest.class.getResourceAsStream("/db/migration/V21__usage_record.sql");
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

    private void user(long id, String plan, String role, String budgetCny) {
        jdbc.update("INSERT INTO app_user (id, plan, role, budget_cny) VALUES (?, ?, ?, ?)",
                id, plan, role, budgetCny == null ? null : new BigDecimal(budgetCny));
    }

    private void usage(long userId, long taskId, String kind, String unitsIn, String amountCny,
                       String fundedBy, OffsetDateTime createdAt) {
        jdbc.update("INSERT INTO usage_record (task_id, user_id, provider, model, kind, units_in, units_out, "
                        + "unit_price_in, unit_price_out, amount_cny, funded_by, estimated, created_at) "
                        + "VALUES (?, ?, 'test', 'test', ?, ?, 0, 0, 0, ?, ?, FALSE, ?)",
                taskId, userId, kind, new BigDecimal(unitsIn), new BigDecimal(amountCny), fundedBy, createdAt);
    }

    private static Clock clockAt(String localIso) {
        return Clock.fixed(OffsetDateTime.parse(localIso).toInstant(), ZONE);
    }

    private static Clock clockAt(OffsetDateTime local) {
        return Clock.fixed(local.toInstant(), ZONE);
    }

    private QuotaGuard guard(long monthMinutes, long dayMinutes, long agentCalls, Clock clock) {
        return guard(monthMinutes, dayMinutes, agentCalls, clock, (asr, chars, asrModel, llmModel) -> BigDecimal.ZERO);
    }

    private QuotaGuard guard(long monthMinutes, long dayMinutes, long agentCalls, Clock clock,
                             CostEstimator estimator) {
        return new QuotaGuard(new QuotaRepository(jdbc), estimator, monthMinutes, dayMinutes, agentCalls, clock);
    }

    private static ApiException reject(QuotaGuard guard, long userId, boolean asrTask, long asrSeconds,
                                       long textChars) {
        return assertThrows(ApiException.class,
                () -> guard.checkBeforeSubmit(userId, asrTask, asrSeconds, textChars, null));
    }

    /* ---------------- 免费档：0 / 边界 / 超额 ---------------- */

    @Test
    void freshFreeUserIsAllowedAndStatusShowsDayAndMonthLimits() {
        user(1, "free", "USER", null);
        QuotaGuard guard = guard(120, 240, 30, clockAt(NOW));

        guard.checkBeforeSubmit(1, true, 60, 0, null);

        QuotaGuard.Status status = guard.status(1);
        assertEquals("free", status.plan());
        assertEquals(0.00, status.asrMinutesMonth().used().doubleValue(), 1e-9);
        assertEquals(120L, status.asrMinutesMonth().limit());
        assertEquals(120.00, status.asrMinutesMonth().remaining().doubleValue(), 1e-9);
        assertEquals(240L, status.asrMinutesDay().limit());
        assertEquals(30L, status.agentCallsMonth().limit());
        assertEquals(0L, status.agentCallsMonth().used());
        assertNull(status.budget().limitCny(), "未设 budget_cny → 不限预算");
    }

    @Test
    void monthProjectionOverLimitIsRejectedWithHumanMessage() {
        user(1, "free", "USER", null);
        usage(1, 101, "asr", "7140", "0", "platform", NOW); // 119 分钟
        QuotaGuard guard = guard(120, 240, 30, clockAt(NOW));

        ApiException e = reject(guard, 1, true, 120, 0); // 119 + 2 分钟 > 120

        assertEquals(429, e.getStatus());
        assertEquals("ASR_QUOTA_EXCEEDED", e.getCode());
        assertTrue(e.getMessage().contains("本月转写已用 119/120 分钟"), e.getMessage());
        assertTrue(e.getMessage().contains("本任务约 2 分钟"), e.getMessage());
    }

    @Test
    void monthAtLimitRejectedEvenWhenDurationUnknown() {
        user(1, "free", "USER", null);
        usage(1, 101, "asr", "7200", "0", "platform", NOW); // 120 分钟整
        QuotaGuard guard = guard(120, 240, 30, clockAt(NOW));

        ApiException e = reject(guard, 1, true, 0, 0); // 时长未知：仅按"已用 >= 上限"拒绝

        assertEquals("ASR_QUOTA_EXCEEDED", e.getCode());
        assertTrue(e.getMessage().contains("本月转写已用 120/120 分钟"), e.getMessage());
    }

    @Test
    void unknownDurationUnderLimitIsAllowed() {
        user(1, "free", "USER", null);
        usage(1, 101, "asr", "7140", "0", "platform", NOW); // 119 分钟，未到上限
        QuotaGuard guard = guard(120, 240, 30, clockAt(NOW));

        guard.checkBeforeSubmit(1, true, 0, 0, null); // 时长未知 → 不做预测，放行
    }

    @Test
    void dayLimitRejectsProjectedOverrun() {
        user(1, "free", "USER", null);
        usage(1, 101, "asr", "30", "0", "platform", NOW); // 今日 0.5 分钟
        QuotaGuard guard = guard(10000, 1, 30, clockAt(NOW)); // 月不限、日 1 分钟

        ApiException e = reject(guard, 1, true, 45, 0); // 0.5 + 0.75 = 1.25 分钟 > 1

        assertEquals("ASR_QUOTA_EXCEEDED", e.getCode());
        assertTrue(e.getMessage().contains("今日转写已用 0.5/1 分钟"), e.getMessage());
    }

    @Test
    void previousMonthUsageIsNotCounted() {
        user(1, "free", "USER", null);
        usage(1, 101, "asr", "7200", "0", "platform", LAST_MONTH_END); // 上月 120 分钟
        QuotaGuard guard = guard(120, 10000, 30, clockAt(NOW)); // 此刻 = 04-01 00:01

        guard.checkBeforeSubmit(1, true, 60, 0, null); // 上月不算 → 0 + 1 分钟，放行
        assertEquals(0.00, guard.status(1).asrMinutesMonth().used().doubleValue(), 1e-9);
    }

    @Test
    void previousDayUsageIsNotCounted() {
        user(1, "free", "USER", null);
        usage(1, 101, "asr", "7200", "0", "platform", LAST_MONTH_END); // 昨天 23:59:59
        QuotaGuard guard = guard(10000, 1, 30, clockAt(NOW));

        guard.checkBeforeSubmit(1, true, 30, 0, null); // 若把昨天算进来必超；窗口正确 → 0.5 分钟，放行
        assertEquals(0.00, guard.status(1).asrMinutesDay().used().doubleValue(), 1e-9);
    }

    @Test
    void lastSecondOfMonthStillCountsInThatMonth() {
        OffsetDateTime lastSecond = OffsetDateTime.parse("2026-03-31T23:59:59+08:00");
        user(1, "free", "USER", null);
        usage(1, 101, "asr", "7200", "0", "platform", lastSecond);
        QuotaGuard guard = guard(120, 10000, 30, clockAt(lastSecond));

        assertEquals(120.00, guard.status(1).asrMinutesMonth().used().doubleValue(), 1e-9);
        ApiException e = reject(guard, 1, true, 1, 0);
        assertEquals("ASR_QUOTA_EXCEEDED", e.getCode());
    }

    /* ---------------- Agent 次数 ---------------- */

    @Test
    void thirtiethAgentCallBlocksThirtyFirstTask() {
        user(1, "free", "USER", null);
        for (int i = 0; i < 30; i++) {
            usage(1, 1000 + i, "llm", "10", "0", "platform", NOW);
        }
        QuotaGuard guard = guard(10000, 10000, 30, clockAt(NOW));

        ApiException e = reject(guard, 1, false, 0, 10);

        assertEquals(429, e.getStatus());
        assertEquals("AGENT_QUOTA_EXCEEDED", e.getCode());
        assertTrue(e.getMessage().contains("本月 Agent 已用 30/30 次"), e.getMessage());
    }

    @Test
    void twentyNineAgentCallsAllowTheThirtieth() {
        user(1, "free", "USER", null);
        for (int i = 0; i < 29; i++) {
            usage(1, 1000 + i, "llm", "10", "0", "platform", NOW);
        }
        QuotaGuard guard = guard(10000, 10000, 30, clockAt(NOW));

        guard.checkBeforeSubmit(1, false, 0, 10, null); // 29 < 30 → 放行
        assertEquals(29L, guard.status(1).agentCallsMonth().used());
        assertEquals(1L, guard.status(1).agentCallsMonth().remaining());
    }

    @Test
    void agentCallsDedupeByTaskIdAcrossSceneAndQuiz() {
        user(1, "free", "USER", null);
        usage(1, 7, "llm", "10", "0", "platform", NOW);
        usage(1, 7, "llm", "20", "0", "platform", NOW);
        usage(1, 7, "llm", "30", "0", "platform", NOW);
        QuotaGuard guard = guard(10000, 10000, 2, clockAt(NOW));

        assertEquals(1L, guard.status(1).agentCallsMonth().used(), "同任务多条 llm 行只算 1 次");
        guard.checkBeforeSubmit(1, false, 0, 10, null); // 1 < 2 → 放行
    }

    @Test
    void previousMonthAgentCallsAreNotCounted() {
        user(1, "free", "USER", null);
        for (int i = 0; i < 30; i++) {
            usage(1, 1000 + i, "llm", "10", "0", "platform", LAST_MONTH_END);
        }
        QuotaGuard guard = guard(10000, 10000, 30, clockAt(NOW));

        guard.checkBeforeSubmit(1, false, 0, 10, null);
        assertEquals(0L, guard.status(1).agentCallsMonth().used());
    }

    /* ---------------- 套餐放行 / ADMIN ---------------- */

    @Test
    void byokAndSubscriptionPlansAreNotQuotaLimited() {
        user(1, "byok", "USER", null);
        user(2, "subscription", "USER", null);
        for (long id = 1; id <= 2; id++) {
            usage(id, 100, "asr", "999999", "0", "platform", NOW); // 远超 120 分钟
            for (int i = 0; i < 40; i++) {
                usage(id, 1000 + i, "llm", "10", "0", "platform", NOW); // 远超 30 次
            }
        }
        QuotaGuard guard = guard(120, 240, 30, clockAt(NOW));

        guard.checkBeforeSubmit(1, true, 3600, 0, null);
        guard.checkBeforeSubmit(2, true, 3600, 0, null);
        assertNull(guard.status(1).asrMinutesMonth().limit(), "byok 不限额 → limit=null");
        assertNull(guard.status(2).agentCallsMonth().limit(), "subscription 不限额 → limit=null");
    }

    @Test
    void adminBypassesQuotaAndBudget() {
        user(1, "free", "ADMIN", "0.01");
        usage(1, 100, "asr", "999999", "100", "platform", NOW);
        for (int i = 0; i < 40; i++) {
            usage(1, 1000 + i, "llm", "10", "0", "platform", NOW);
        }
        QuotaGuard guard = guard(120, 240, 30, clockAt(NOW));

        guard.checkBeforeSubmit(1, true, 3600, 0, null); // 不抛
        assertNull(guard.status(1).budget().limitCny(), "ADMIN 不受预算限制");
    }

    /* ---------------- 预算 402 ---------------- */

    @Test
    void budgetOverrunReturns402() {
        user(1, "free", "USER", "0.01");
        usage(1, 101, "asr", "0", "0.02", "platform", NOW); // 本月已用 0.02 > 预算 0.01
        QuotaGuard guard = guard(10000, 10000, 30, clockAt(NOW));

        ApiException e = assertThrows(ApiException.class,
                () -> guard.checkBeforeSubmit(1, false, 0, 10, null));

        assertEquals(402, e.getStatus());
        assertEquals("BUDGET_EXCEEDED", e.getCode());
        assertTrue(e.getMessage().contains("¥0.02"), e.getMessage());
        assertTrue(e.getMessage().contains("¥0.01"), e.getMessage());
    }

    @Test
    void budgetIgnoresUserFundedRows() {
        user(1, "free", "USER", "0.01");
        usage(1, 101, "llm", "10", "1.00", "user", NOW); // BYOK 行不占平台预算
        QuotaGuard guard = guard(10000, 10000, 30, clockAt(NOW));

        guard.checkBeforeSubmit(1, false, 0, 10, null);
        assertEquals(0, guard.status(1).budget().usedCny().compareTo(BigDecimal.ZERO));
    }

    @Test
    void budgetIgnoresPreviousMonthRows() {
        user(1, "free", "USER", "0.01");
        usage(1, 101, "asr", "0", "0.02", "platform", LAST_MONTH_END);
        QuotaGuard guard = guard(10000, 10000, 30, clockAt(NOW));

        guard.checkBeforeSubmit(1, false, 0, 10, null);
    }

    @Test
    void budgetUsesEstimatorAndRejectsWhenProjectedTouchesLimit() {
        user(1, "free", "USER", "0.01");
        usage(1, 101, "asr", "0", "0.008", "platform", NOW);
        CostEstimator estimator = (asr, chars, asrModel, llmModel) -> new BigDecimal("0.002");
        QuotaGuard guard = guard(10000, 10000, 30, clockAt(NOW), estimator);

        ApiException e = assertThrows(ApiException.class,
                () -> guard.checkBeforeSubmit(1, false, 0, 10, null));

        assertEquals(402, e.getStatus(), "0.008 + 0.002 >= 0.01 → 拒绝（>= 口径）");
        assertTrue(e.getMessage().contains("本任务预估 ¥0.002"), e.getMessage());
    }

    @Test
    void noBudgetMeansNoBudgetGuard() {
        user(1, "free", "USER", null);
        usage(1, 101, "asr", "0", "100", "platform", NOW);
        QuotaGuard guard = guard(10000, 10000, 30, clockAt(NOW));

        guard.checkBeforeSubmit(1, false, 0, 10, null);
        assertNull(guard.status(1).budget().limitCny());
        assertNull(guard.status(1).budget().remainingCny());
    }

    @Test
    void missingUserIs401NotSilentlyFree() {
        QuotaGuard guard = guard(120, 240, 30, clockAt(NOW));

        ApiException e = assertThrows(ApiException.class,
                () -> guard.checkBeforeSubmit(999, false, 0, 1, null));

        assertEquals(401, e.getStatus());
    }

    /* ---------------- 视图数值 ---------------- */

    @Test
    void statusRoundsMinutesAndComputesRemaining() {
        user(1, "free", "USER", null);
        usage(1, 101, "asr", "90", "0", "platform", NOW); // 1.5 分钟
        QuotaGuard guard = guard(120, 240, 30, clockAt(NOW));

        QuotaGuard.Meter month = guard.status(1).asrMinutesMonth();

        assertEquals(new BigDecimal("1.50"), month.used());
        assertEquals(120L, month.limit());
        assertEquals(new BigDecimal("118.50"), month.remaining());
    }
}
