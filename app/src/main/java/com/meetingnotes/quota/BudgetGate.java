package com.meetingnotes.quota;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;

/**
 * B 方案（D-423）：免费额度改为「平台承担的 AI 成本预算」。
 *
 * <p>口径：
 * <ul>
 *   <li>ADMIN 不限；</li>
 *   <li>非 free 套餐（byok/subscription）不享用免费预算（但仍受管理员 budget_cny 约束）；</li>
 *   <li>free 套餐：额度 = {@code app_user.budget_cny}（管理员可覆盖）否则 {@code FREE_LLM_BUDGET_CNY}
 *       （默认 1.0 元/自然月）；</li>
 *   <li>已用 = 本月 {@code usage_record.funded_by='platform'} 的金额合计（含本地 ASR 的极小成本）；</li>
 *   <li>用户有 active 的 DeepSeek Key → 走用户自己的 Key，不判免费额度；</li>
 *   <li>用尽后：任务继续转写，摘要/要点降级抽取式；Agent 返回 429（提示配 Key）。</li>
 * </ul>
 *
 * <p>预算只用于免费额度判定，不是硬扣费；超出的最后一次调用可能略超预算（提交时看不到未来成本）。
 */
@Component
public class BudgetGate {

    private final JdbcTemplate jdbc;
    private final BigDecimal freeBudgetCny;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public BudgetGate(JdbcTemplate jdbc,
                      @Value("${FREE_LLM_BUDGET_CNY:1.0}") BigDecimal freeBudgetCny) {
        this(jdbc, freeBudgetCny, Clock.system(QuotaWindow.ZONE));
    }

    /** 测试用：固定时钟。 */
    BudgetGate(JdbcTemplate jdbc, BigDecimal freeBudgetCny, Clock clock) {
        this.jdbc = jdbc;
        this.freeBudgetCny = freeBudgetCny == null ? BigDecimal.ONE : freeBudgetCny;
        this.clock = clock;
    }

    public record Account(String plan, String role, BigDecimal budgetCny) {
    }

    public record BudgetView(BigDecimal usedCny, BigDecimal limitCny, boolean unlimited) {
    }

    /** 免费额度是否已用尽（管理员/无上限/非 free 套餐 → false）。 */
    public boolean exhausted(long userId) {
        BudgetView view = view(userId);
        return !view.unlimited() && view.usedCny().compareTo(view.limitCny()) >= 0;
    }

    /** 用户是否已有 active 的 DeepSeek Key（有则走用户自己的 Key，不受免费预算限制）。 */
    public boolean hasActiveUserKey(long userId) {
        Boolean exists = jdbc.query(
                "SELECT EXISTS(SELECT 1 FROM user_model_key WHERE user_id = ? AND provider = 'deepseek' "
                        + "AND status = 'active')",
                rs -> rs.next() ? rs.getBoolean(1) : false, userId);
        return Boolean.TRUE.equals(exists);
    }

    /** 只读视图：本月平台成本 / 免费额度；不限时 limit=null。 */
    public BudgetView view(long userId) {
        Account account = jdbc.query(
                "SELECT plan, role, budget_cny FROM app_user WHERE id = ?",
                rs -> rs.next() ? new Account(rs.getString(1), rs.getString(2), rs.getBigDecimal(3)) : null,
                userId);
        if (account == null || "ADMIN".equalsIgnoreCase(account.role())) {
            return new BudgetView(BigDecimal.ZERO, null, true);
        }
        BigDecimal limit;
        if (account.budgetCny() != null) {
            limit = account.budgetCny();
        } else if ("free".equals(account.plan())) {
            limit = freeBudgetCny;
        } else {
            return new BudgetView(BigDecimal.ZERO, null, true);
        }
        if (limit == null || limit.signum() <= 0) {
            return new BudgetView(BigDecimal.ZERO, null, true);
        }
        OffsetDateTime monthStart = QuotaWindow.at(clock).monthStart();
        BigDecimal used = jdbc.query(
                "SELECT COALESCE(SUM(amount_cny), 0) FROM usage_record "
                        + "WHERE user_id = ? AND funded_by = 'platform' AND created_at >= ?",
                rs -> rs.next() ? rs.getBigDecimal(1) : BigDecimal.ZERO,
                userId, monthStart);
        return new BudgetView(used == null ? BigDecimal.ZERO : used, limit, false);
    }
}
