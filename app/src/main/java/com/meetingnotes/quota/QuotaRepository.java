package com.meetingnotes.quota;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;

/**
 * P4-C3：免费额度/预算的**只读聚合**（全部走 DB，不缓存）。
 *
 * <p>计数口径写死（与卡片逐字一致）：
 * <ul>
 *   <li>月/日转写秒数 = {@code SUM(usage_record.units_in) WHERE kind='asr'}（units_in 就是音频秒数）；</li>
 *   <li>月 Agent 次数 = {@code COUNT(DISTINCT task_id) WHERE kind='llm'}——一次任务的结构化算 1 次，
 *       scene/quiz 的额外 LLM 行不重复计；纯离线任务的 0 费用占位 llm 行也算 1 次
 *       （每个任务都写一条 llm 行，语义即「任务级 Agent 使用」）；</li>
 *   <li>月预算已用 = {@code SUM(amount_cny) WHERE funded_by='platform'}（BYOK 行在 C3b 才出现，
 *       本卡写 user 的行不占平台预算）。</li>
 * </ul>
 *
 * <p>窗口边界由 {@link QuotaWindow} 传入（Asia/Shanghai 自然月/自然日）；用 {@code OffsetDateTime}
 * 绑定参数，PG 与 H2（MODE=PostgreSQL）都按 TIMESTAMPTZ 比较，不依赖 JVM 默认时区。
 */
@Repository
public class QuotaRepository {

    static final String SELECT_ACCOUNT = "SELECT plan, role, budget_cny FROM app_user WHERE id = ?";

    static final String SELECT_USAGE = """
            SELECT
              (SELECT COALESCE(SUM(units_in), 0) FROM usage_record
                 WHERE user_id = ? AND kind = 'asr' AND created_at >= ?) AS asr_month_seconds,
              (SELECT COALESCE(SUM(units_in), 0) FROM usage_record
                 WHERE user_id = ? AND kind = 'asr' AND created_at >= ?) AS asr_day_seconds,
              (SELECT COUNT(DISTINCT task_id) FROM usage_record
                 WHERE user_id = ? AND kind = 'llm' AND created_at >= ?) AS agent_month_calls,
              (SELECT COALESCE(SUM(amount_cny), 0) FROM usage_record
                 WHERE user_id = ? AND funded_by = 'platform' AND created_at >= ?) AS budget_month_cny
            """;

    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private final JdbcTemplate jdbc;

    public QuotaRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 账号的套餐/角色/预算；行不存在返回 null（调用方映射 401，不静默按 free 放行）。 */
    public Account account(long userId) {
        return jdbc.query(SELECT_ACCOUNT, rs -> rs.next()
                ? new Account(rs.getString(1), rs.getString(2), rs.getBigDecimal(3))
                : null, userId);
    }

    /** 一次查询拿四个聚合值，避免提交链路多次往返；空表/无行一律 0。 */
    public Usage usage(long userId, QuotaWindow window) {
        return jdbc.query(SELECT_USAGE, rs -> {
            if (!rs.next()) {
                return new Usage(ZERO, ZERO, 0L, ZERO);
            }
            BigDecimal month = rs.getBigDecimal(1);
            BigDecimal day = rs.getBigDecimal(2);
            BigDecimal budget = rs.getBigDecimal(4);
            return new Usage(month == null ? ZERO : month, day == null ? ZERO : day,
                    rs.getLong(3), budget == null ? ZERO : budget);
        },
                userId, window.monthStart(), userId, window.dayStart(),
                userId, window.monthStart(), userId, window.monthStart());
    }

    /** 账号行（plan=free/byok/subscription；role=ADMIN 时不受额度/预算限制）。 */
    public record Account(String plan, String role, BigDecimal budgetCny) {
    }

    /** 四个只读聚合：月/日 ASR 秒、月 Agent 次数、月平台金额（CNY）。 */
    public record Usage(BigDecimal asrMonthSeconds, BigDecimal asrDaySeconds,
                        long agentMonthCalls, BigDecimal budgetMonthCny) {
    }
}
