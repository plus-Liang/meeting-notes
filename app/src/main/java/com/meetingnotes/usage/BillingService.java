package com.meetingnotes.usage;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.meetingnotes.model.Money;
import com.meetingnotes.model.MoneySerializer;
import com.meetingnotes.quota.QuotaGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.util.List;

/**
 * P4-C4：账单/成本看板的只读装配（不写库、不改金额公式、不改 C3 额度逻辑）。
 *
 * <p>职责边界：
 * <ul>
 *   <li>额度（plan/月 ASR 分钟/月 Agent 次数/预算）**直接复用** {@link QuotaGuard#status} ——
 *       与 {@code GET /api/v1/quota} 同一数据源与同一窗口口径，避免两套上限配置漂移；</li>
 *   <li>金额/token/任务明细由 {@link BillingRepository} 聚合；</li>
 *   <li>月份窗口由 {@link BillingWindow} 计算（Asia/Shanghai 自然月），Clock 可注入以便把
 *       「此刻」钉在月末/月初验证默认月份。</li>
 * </ul>
 *
 * <p>金额一律经 {@link Money#round} 收口到 8 位小数（与 {@code task.cost_cny} 展示口径一致），
 * 保证 {@code total = platform + user} 逐位相等（±1e-8），对账时不会出现分位漂移。
 */
@Service
public class BillingService {

    private static final BigDecimal SECONDS_PER_MINUTE = BigDecimal.valueOf(60);

    private final BillingRepository repository;
    private final QuotaGuard quotaGuard;
    private final Clock clock;

    /** Spring 构造：系统时钟（Asia/Shanghai 自然月）。 */
    @Autowired
    public BillingService(BillingRepository repository, QuotaGuard quotaGuard) {
        this(repository, quotaGuard, Clock.system(BillingWindow.ZONE));
    }

    /** 测试构造：可注入固定时钟（钉月末/月初）。 */
    BillingService(BillingRepository repository, QuotaGuard quotaGuard, Clock clock) {
        this.repository = repository;
        this.quotaGuard = quotaGuard;
        this.clock = clock;
    }

    /** {@code GET /api/v1/billing/summary}：本人本月账单汇总（月份 = 此刻所在的上海自然月）。 */
    public Summary summary(long userId) {
        BillingWindow window = BillingWindow.current(clock);
        QuotaGuard.Status status = quotaGuard.status(userId);
        BillingRepository.MonthTotals totals =
                repository.monthTotals(userId, window.start(), window.end());
        return new Summary(window.label(), status.plan(), status.asrMinutesMonth(),
                status.agentCallsMonth(), totals.llmTokens().longValue(),
                cost(totals.platformCny(), totals.userCny()), status.budget());
    }

    /** {@code GET /api/v1/billing/tasks?limit=N}：本人最近任务账单（调用方已校验 1..200）。 */
    public TaskPage recentTasks(long userId, int limit) {
        List<TaskItem> items = repository.recentTasks(userId, limit).stream()
                .map(row -> new TaskItem(row.taskId(), row.name(), row.status(), row.createdAt(),
                        cost(row.platformCny(), row.userCny()), minutes(row.asrSeconds()),
                        row.agentCalls(), row.byok()))
                .toList();
        return new TaskPage(items);
    }

    /**
     * {@code GET /api/v1/admin/costs?month=YYYY-MM}：管理员月看板。
     * 权限校验在 Controller（{@code AuthService.requireAdmin}，非 ADMIN 403），这里只做聚合。
     */
    public AdminReport adminReport(String rawMonth) {
        BillingWindow window = BillingWindow.parse(rawMonth, clock);
        List<BillingRepository.UserCostRow> rows = repository.monthlyByUser(window.start(), window.end());
        List<AdminUser> users = rows.stream()
                .map(row -> new AdminUser(row.userId(), row.username(), row.plan(),
                        money(row.platformCny()), money(row.userCny()), minutes(row.asrSeconds()),
                        row.agentCalls()))
                .toList();
        // 总量用原始秒数/金额再收口一次，避免「先按人四舍五入再相加」在分位/秒位上漂移
        BigDecimal platform = money(rows.stream().map(BillingRepository.UserCostRow::platformCny)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        BigDecimal user = money(rows.stream().map(BillingRepository.UserCostRow::userCny)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        BigDecimal asrMinutes = minutes(rows.stream().map(BillingRepository.UserCostRow::asrSeconds)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        long agentCalls = rows.stream().mapToLong(BillingRepository.UserCostRow::agentCalls).sum();
        return new AdminReport(window.label(), new AdminTotals(platform, user, asrMinutes, agentCalls), users);
    }

    /* ---------------- 数值收口 ---------------- */

    private static Cost cost(BigDecimal platform, BigDecimal user) {
        BigDecimal platformRounded = money(platform);
        BigDecimal userRounded = money(user);
        return new Cost(platformRounded, userRounded, money(platformRounded.add(userRounded)));
    }

    private static BigDecimal money(BigDecimal value) {
        return Money.round(value);
    }

    /** 秒 → 分钟，2 位小数（与 {@code QuotaGuard} 的 minutesText 同口径）。 */
    private static BigDecimal minutes(BigDecimal seconds) {
        return seconds.divide(SECONDS_PER_MINUTE, 2, RoundingMode.HALF_UP);
    }

    /* ---------------- 响应视图（snake_case 由全局 Jackson 策略转换，D-041） ---------------- */

    /** 成本三元组：platform=平台承担、user=用户自带 Key（BYOK）、total=两者之和。 */
    public record Cost(@JsonSerialize(using = MoneySerializer.class) BigDecimal platform,
                       @JsonSerialize(using = MoneySerializer.class) BigDecimal user,
                       @JsonSerialize(using = MoneySerializer.class) BigDecimal total) {
    }

    /** 月汇总：month=YYYY-MM；额度字段与 /api/v1/quota 的 P4-C3 视图同源。 */
    public record Summary(String month, String plan, QuotaGuard.Meter asrMinutes,
                          QuotaGuard.AgentMeter agentCalls, long llmTokens, Cost costCny,
                          QuotaGuard.Budget budget) {
    }

    /** 任务账单行：name=display_name（可 null，前端回退「任务 #id」）；byok=实际记过 user 费用。 */
    public record TaskItem(long taskId, String name, String status, String createdAt, Cost costCny,
                           BigDecimal asrMinutes, long agentCalls, boolean byok) {
    }

    /** 任务账单列表：items 最多 limit 条（新→旧）。 */
    public record TaskPage(List<TaskItem> items) {
    }

    /** 管理员看板用户行：username/plan 可为 null（用户已删除，历史账仍保留）。 */
    public record AdminUser(long userId, String username, String plan,
                            @JsonSerialize(using = MoneySerializer.class) BigDecimal platformCostCny,
                            @JsonSerialize(using = MoneySerializer.class) BigDecimal userCostCny,
                            BigDecimal asrMinutes, long agentCalls) {
    }

    /** 管理员看板总量。 */
    public record AdminTotals(@JsonSerialize(using = MoneySerializer.class) BigDecimal platformCostCny,
                              @JsonSerialize(using = MoneySerializer.class) BigDecimal userCostCny,
                              BigDecimal asrMinutes, long agentCalls) {
    }

    /** 管理员月看板：users 只含本月有用量的用户（空数组 = 空态）。 */
    public record AdminReport(String month, AdminTotals totals, List<AdminUser> users) {
    }
}