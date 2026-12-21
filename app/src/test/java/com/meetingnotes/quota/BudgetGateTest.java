package com.meetingnotes.quota;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** D-423：免费额度改按平台 AI 成本；管理员/不限/非 free 套餐不拦；用用户 Key 不拦。 */
class BudgetGateTest {

    private static final String URL = "jdbc:h2:mem:budgetgate;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final Clock FIXED = Clock.fixed(Instant.parse("2026-12-21T02:00:00Z"), ZoneOffset.UTC);

    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE app_user (id BIGINT PRIMARY KEY, plan VARCHAR(24), role VARCHAR(24), "
                + "budget_cny NUMERIC(12,4))");
        jdbc.execute("CREATE TABLE user_model_key (user_id BIGINT, provider VARCHAR(24), status VARCHAR(24))");
        jdbc.execute("CREATE TABLE usage_record (user_id BIGINT, funded_by VARCHAR(24), "
                + "amount_cny NUMERIC(12,4), created_at TIMESTAMP WITH TIME ZONE)");
        jdbc.update("INSERT INTO app_user (id, plan, role, budget_cny) VALUES (1, 'free', 'USER', NULL)");
        jdbc.update("INSERT INTO app_user (id, plan, role, budget_cny) VALUES (2, 'free', 'ADMIN', NULL)");
        jdbc.update("INSERT INTO app_user (id, plan, role, budget_cny) VALUES (3, 'free', 'USER', 2.0)");
        jdbc.update("INSERT INTO app_user (id, plan, role, budget_cny) VALUES (4, 'byok', 'USER', NULL)");
    }

    private BudgetGate gate(BigDecimal free) {
        return new BudgetGate(jdbc, free, FIXED);
    }

    private void spend(long userId, String fundedBy, double cny) {
        jdbc.update("INSERT INTO usage_record (user_id, funded_by, amount_cny, created_at) "
                + "VALUES (?, ?, ?, ?)", userId, fundedBy, BigDecimal.valueOf(cny),
                java.time.OffsetDateTime.now(FIXED));
    }

    @Test
    void freeUserExhaustsAtDefaultBudget() {
        assertFalse(gate(BigDecimal.ONE).exhausted(1L));
        spend(1L, "platform", 0.6);
        assertFalse(gate(BigDecimal.ONE).exhausted(1L));
        spend(1L, "platform", 0.4);
        assertTrue(gate(BigDecimal.ONE).exhausted(1L));
    }

    @Test
    void userFundedUsageDoesNotConsumeFreeBudget() {
        spend(1L, "user", 99.0);
        assertFalse(gate(BigDecimal.ONE).exhausted(1L));
    }

    @Test
    void adminIsNeverLimited() {
        spend(2L, "platform", 99.0);
        assertFalse(gate(BigDecimal.ONE).exhausted(2L));
    }

    @Test
    void adminBudgetOverrideWins() {
        spend(3L, "platform", 1.5);
        assertFalse(gate(BigDecimal.ONE).exhausted(3L));
        spend(3L, "platform", 0.5);
        assertTrue(gate(BigDecimal.ONE).exhausted(3L));
    }

    @Test
    void nonFreePlanHasNoFreeBudget() {
        assertFalse(gate(BigDecimal.ONE).exhausted(4L));
    }

    @Test
    void unlimitedWhenFreeBudgetIsZero() {
        spend(1L, "platform", 99.0);
        assertFalse(gate(BigDecimal.ZERO).exhausted(1L));
    }

    @Test
    void activeUserKeyIsDetected() {
        assertFalse(gate(BigDecimal.ONE).hasActiveUserKey(1L));
        jdbc.update("INSERT INTO user_model_key (user_id, provider, status) VALUES (1, 'deepseek', 'active')");
        assertTrue(gate(BigDecimal.ONE).hasActiveUserKey(1L));
        jdbc.update("INSERT INTO user_model_key (user_id, provider, status) VALUES (1, 'deepseek', 'invalid')");
        assertTrue(gate(BigDecimal.ONE).hasActiveUserKey(1L));
    }
}