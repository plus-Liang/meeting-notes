package com.meetingnotes.usage;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * P4-C4：账单/成本看板的**只读聚合**（全部走 DB，不缓存、不落新表、不改任何写入路径）。
 *
 * <p>口径写死（与卡片/US-U8 一致，避免验收争议）：
 * <ul>
 *   <li>金额：{@code usage_record.amount_cny} 求和；{@code funded_by='platform'} 与 {@code 'user'}（BYOK）
 *       **分列**，与 {@code QuotaRepository} 的预算口径同源（预算只看 platform）；</li>
 *   <li>ASR 分钟：{@code SUM(units_in) WHERE kind='asr'}（units_in 就是音频秒数）÷ 60，展示层再四舍五入；</li>
 *   <li>LLM tokens：{@code SUM(units_in + units_out) WHERE kind='llm'}（含 scene/quiz 的旁路调用行）；</li>
 *   <li>Agent 次数：{@code COUNT(DISTINCT task_id) WHERE kind='llm'}——同任务多条 llm 行只算 1 次，
 *       与 P4-C3 的月 Agent 计数逐字一致；</li>
 *   <li>BYOK 标识：该任务存在任一 {@code funded_by='user'} 行即为 true（不按「用户当前有没有 Key」猜，
 *       只反映实际记账结果）；</li>
 *   <li>不泄露他人：个人账单查询一律带 {@code user_id = ?}；管理员看板只按 {@code usage_record}
 *       聚合出 user_id/username/plan/金额/分钟/次数，不返回任务内容、不返回 Key 任何形态。</li>
 * </ul>
 *
 * <p>窗口由 {@link BillingWindow} 传入 {@code [start, end)}，用 {@link OffsetDateTime} 绑定参数，
 * PG 与 H2（MODE=PostgreSQL）都按 TIMESTAMPTZ 比较，不依赖 JVM 默认时区。
 */
@Repository
public class BillingRepository {

    /** 个人月汇总：平台/自带 Key 金额、ASR 秒、LLM token（one row，无数据全 0）。 */
    static final String MONTH_TOTALS = """
            SELECT
              COALESCE(SUM(CASE WHEN funded_by = 'platform' THEN amount_cny ELSE 0 END), 0) AS platform_cny,
              COALESCE(SUM(CASE WHEN funded_by = 'user' THEN amount_cny ELSE 0 END), 0) AS user_cny,
              COALESCE(SUM(CASE WHEN kind = 'asr' THEN units_in ELSE 0 END), 0) AS asr_seconds,
              COALESCE(SUM(CASE WHEN kind = 'llm' THEN units_in + units_out ELSE 0 END), 0) AS llm_tokens
            FROM usage_record
            WHERE user_id = ? AND created_at >= ? AND created_at < ?
            """;

    /**
     * 本人最近任务账单：左连 usage_record（PENDING/无用量任务也要出现在列表里，金额为 0），
     * 排除回收站（{@code deleted_at IS NOT NULL}，与任务台账口径一致），按创建时间倒序。
     * agent_calls 与月汇总同口径 = 该任务是否存在 llm 行（占位行也算「本任务用过 Agent」）。
     */
    static final String RECENT_TASKS = """
            SELECT
              t.id, t.display_name, t.status, t.created_at,
              COALESCE(SUM(CASE WHEN u.funded_by = 'platform' THEN u.amount_cny ELSE 0 END), 0) AS platform_cny,
              COALESCE(SUM(CASE WHEN u.funded_by = 'user' THEN u.amount_cny ELSE 0 END), 0) AS user_cny,
              COALESCE(SUM(CASE WHEN u.kind = 'asr' THEN u.units_in ELSE 0 END), 0) AS asr_seconds,
              CASE WHEN COUNT(CASE WHEN u.kind = 'llm' THEN 1 END) > 0 THEN 1 ELSE 0 END AS agent_calls,
              CASE WHEN COUNT(CASE WHEN u.funded_by = 'user' THEN 1 END) > 0 THEN TRUE ELSE FALSE END AS byok
            FROM task t
            LEFT JOIN usage_record u ON u.task_id = t.id
            WHERE t.user_id = ? AND t.deleted_at IS NULL
            GROUP BY t.id, t.display_name, t.status, t.created_at
            ORDER BY t.created_at DESC, t.id DESC
            LIMIT ?
            """;

    /**
     * 管理员月看板：按用户聚合。只返回本月**有用量**的用户（无用量 → 空数组，前端显示空态），
     * 不返回任务内容；用户已被删除时 username/plan 为 null（历史账保留，不因删号消失）。
     */
    static final String ADMIN_BY_USER = """
            SELECT
              u.user_id, a.username, a.plan,
              COALESCE(SUM(CASE WHEN u.funded_by = 'platform' THEN u.amount_cny ELSE 0 END), 0) AS platform_cny,
              COALESCE(SUM(CASE WHEN u.funded_by = 'user' THEN u.amount_cny ELSE 0 END), 0) AS user_cny,
              COALESCE(SUM(CASE WHEN u.kind = 'asr' THEN u.units_in ELSE 0 END), 0) AS asr_seconds,
              COUNT(DISTINCT CASE WHEN u.kind = 'llm' THEN u.task_id END) AS agent_calls
            FROM usage_record u
            LEFT JOIN app_user a ON a.id = u.user_id
            WHERE u.created_at >= ? AND u.created_at < ?
            GROUP BY u.user_id, a.username, a.plan
            ORDER BY u.user_id
            """;

    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private final JdbcTemplate jdbc;

    public BillingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 个人月汇总；空表/无行一律 0（不返回 null，避免前端出现 null 字面量）。 */
    public MonthTotals monthTotals(long userId, OffsetDateTime start, OffsetDateTime end) {
        return jdbc.query(MONTH_TOTALS, rs -> {
            if (!rs.next()) {
                return new MonthTotals(ZERO, ZERO, ZERO, ZERO);
            }
            return new MonthTotals(nonNull(rs.getBigDecimal(1)), nonNull(rs.getBigDecimal(2)),
                    nonNull(rs.getBigDecimal(3)), nonNull(rs.getBigDecimal(4)));
        }, userId, start, end);
    }

    /** 本人最近任务账单（新→旧，最多 limit 条）。 */
    public List<TaskBillingRow> recentTasks(long userId, int limit) {
        return jdbc.query(RECENT_TASKS, (rs, i) -> {
            OffsetDateTime createdAt = rs.getObject("created_at", OffsetDateTime.class);
            return new TaskBillingRow(rs.getLong("id"), rs.getString("display_name"), rs.getString("status"),
                    createdAt == null ? null : createdAt.toInstant().toString(),
                    nonNull(rs.getBigDecimal("platform_cny")), nonNull(rs.getBigDecimal("user_cny")),
                    nonNull(rs.getBigDecimal("asr_seconds")), rs.getLong("agent_calls"), rs.getBoolean("byok"));
        }, userId, limit);
    }

    /** 管理员月看板：按 user_id 升序，每个本月有用量的用户一行。 */
    public List<UserCostRow> monthlyByUser(OffsetDateTime start, OffsetDateTime end) {
        return jdbc.query(ADMIN_BY_USER, (rs, i) -> new UserCostRow(
                rs.getLong("user_id"), rs.getString("username"), rs.getString("plan"),
                nonNull(rs.getBigDecimal("platform_cny")), nonNull(rs.getBigDecimal("user_cny")),
                nonNull(rs.getBigDecimal("asr_seconds")), rs.getLong("agent_calls")), start, end);
    }

    private static BigDecimal nonNull(BigDecimal value) {
        return value == null ? ZERO : value;
    }

    /** 个人月汇总（金额为原始求和，分列口径见类注释；分钟换算在展示层）。 */
    public record MonthTotals(BigDecimal platformCny, BigDecimal userCny,
                              BigDecimal asrSeconds, BigDecimal llmTokens) {
    }

    /** 任务账单行（asrSeconds 为原始秒数；createdAt 为 ISO-8601 字符串，null 仅理论可能）。 */
    public record TaskBillingRow(long taskId, String name, String status, String createdAt,
                                 BigDecimal platformCny, BigDecimal userCny, BigDecimal asrSeconds,
                                 long agentCalls, boolean byok) {
    }

    /** 管理员看板行（asrSeconds 为原始秒数；username/plan 可 null=用户已删除）。 */
    public record UserCostRow(long userId, String username, String plan,
                              BigDecimal platformCny, BigDecimal userCny, BigDecimal asrSeconds,
                              long agentCalls) {
    }
}