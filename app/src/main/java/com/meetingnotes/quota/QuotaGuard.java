package com.meetingnotes.quota;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.model.TaskModelSelection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;

/**
 * P4-C3：免费额度 + 预算护栏（**提交前预检**，不做「跑完再拦」）。
 *
 * <p>生效范围（写死，避免验收争议）：
 * <ul>
 *   <li>{@code plan='free'}：受月转写 120 分钟 / 日转写 240 分钟 / 月 Agent 30 次限制；</li>
 *   <li>{@code plan='byok'|'subscription'}：本卡不限额（BYOK 执行与 funded_by=user 拆到 C3b，
 *       本卡先按套餐放行）；</li>
 *   <li>{@code role='ADMIN'}：全部放行（含预算）。这是卡面「可选」项的取法，写进报告。</li>
 * </ul>
 *
 * <p>预算（{@code app_user.budget_cny} 非空时）对**所有非 ADMIN**账号生效，不区分 plan：
 * 本卡 byok/subscription 仍走平台 Key（funded_by=platform），钱的风险相同，所以照拦。
 * 判定式逐字：{@code 本月平台金额 + 本任务预估 >= budget_cny} → 402 {@code BUDGET_EXCEEDED}。
 * 预估走 {@link CostEstimator}（生产= P2 {@code ModelEstimateService}；估不出来按 0 元，不阻塞）。
 *
 * <p>检查顺序：ASR → Agent → 预算。超限判定：
 * <ul>
 *   <li>已用 {@code >=} 上限 → 拒绝（因此「已用 120/120 分钟」的第 121 个任务会被拦）；</li>
 *   <li>已知时长且 {@code 已用 + 本任务 >} 上限 → 拒绝（恰好等于上限放行，下一次再拦）；</li>
 *   <li>**时长未知**（上传/链接探测不到时长，传 0）→ 只在「已用超额」时拒绝，不做预测——
 *       宁可不误杀，超额由下一次的 {@code >=} 判定兜底。</li>
 * </ul>
 * 注：默认 120 分钟/月 &lt; 240 分钟/日，所以免费档下日额度通常先被月额度覆盖；日额度仍独立实现
 * 并可经 {@code FREE_ASR_MINUTES_PER_DAY} 调低来单独验证（隔离栈实测见验收证据）。
 *
 * <p>并发语义（诚实声明）：这是**预检不是预占**。两个并发提交在各自任务完成写 usage_record 前
 * 都能通过检查，因此极端并发下可能多放 1 个任务；本卡按卡片要求「提交前预检」实现，不做
 * 额度预占/计数表（那会改 P1 计量口径）。相同内容重复提交（幂等命中）不消耗额度，
 * 预检由调用方放在「确实新建了任务」之后（见 {@code task.QuotaService} 五参 consume）。
 *
 * <p>配置：@Value 默认值 120/240/30，可用环境变量 {@code FREE_ASR_MINUTES_PER_MONTH} /
 * {@code FREE_ASR_MINUTES_PER_DAY} / {@code FREE_AGENT_CALLS_PER_MONTH} 覆盖（测试用；不改
 * application.yml）。任一项 {@code <=0} = 该项不限（沿用项目既有 ≤0 语义，便于测试关掉某一维）。
 */
@Service
public class QuotaGuard {

    private static final Logger log = LoggerFactory.getLogger(QuotaGuard.class);

    static final String CODE_ASR = "ASR_QUOTA_EXCEEDED";
    static final String CODE_AGENT = "AGENT_QUOTA_EXCEEDED";
    static final String CODE_BUDGET = "BUDGET_EXCEEDED";
    static final String PLAN_FREE = "free";
    static final String ROLE_ADMIN = "ADMIN";

    private static final BigDecimal SECONDS_PER_MINUTE = BigDecimal.valueOf(60);

    private final QuotaRepository repository;
    private final CostEstimator estimator;
    private final long asrMinutesPerMonth;
    private final long asrMinutesPerDay;
    private final long agentCallsPerMonth;
    private final Clock clock;

    /** Spring 构造：显式 @Autowired，因为本类另有一个测试用构造（可注入固定时钟）。 */
    @Autowired
    public QuotaGuard(QuotaRepository repository,
                      CostEstimator estimator,
                      @Value("${FREE_ASR_MINUTES_PER_MONTH:120}") long asrMinutesPerMonth,
                      @Value("${FREE_ASR_MINUTES_PER_DAY:240}") long asrMinutesPerDay,
                      @Value("${FREE_AGENT_CALLS_PER_MONTH:30}") long agentCallsPerMonth) {
        this(repository, estimator, asrMinutesPerMonth, asrMinutesPerDay, agentCallsPerMonth,
                Clock.system(QuotaWindow.ZONE));
        log.info("免费额度：转写 {} 分钟/月、{} 分钟/日，Agent {} 次/月（Asia/Shanghai 自然窗口；<=0 = 不限）",
                asrMinutesPerMonth, asrMinutesPerDay, agentCallsPerMonth);
    }

    /** 测试构造：可注入固定时钟（钉 23:59 / 00:01 / 月末边界）。 */
    QuotaGuard(QuotaRepository repository, CostEstimator estimator,
               long asrMinutesPerMonth, long asrMinutesPerDay, long agentCallsPerMonth, Clock clock) {
        this.repository = repository;
        this.estimator = estimator;
        this.asrMinutesPerMonth = asrMinutesPerMonth;
        this.asrMinutesPerDay = asrMinutesPerDay;
        this.agentCallsPerMonth = agentCallsPerMonth;
        this.clock = clock;
    }

    /**
     * 提交前预检（在任务行入库的同一事务内、写对象存储与入队之前调用）。
     *
     * @param asrTask   是否 ASR 任务（上传/链接/批量音频=true；PASTE/字幕=false）
     * @param asrSeconds 已知音频时长（秒）；0 = 时长未知（只在已用超额时拒绝）
     * @param textChars  文本字符数（PASTE/字幕用；上传/链接传 0，转写尚未产生）
     * @param selection  本次模型选型（预算预估用，可 null）
     * @throws ApiException 429 {@code ASR_QUOTA_EXCEEDED} / 429 {@code AGENT_QUOTA_EXCEEDED} /
     *                      402 {@code BUDGET_EXCEEDED}
     */
    public void checkBeforeSubmit(long userId, boolean asrTask, long asrSeconds, long textChars,
                                  TaskModelSelection selection) {
        QuotaRepository.Account account = accountOf(userId);
        if (isAdmin(account)) {
            return;
        }
        QuotaRepository.Usage usage = repository.usage(userId, QuotaWindow.at(clock));
        boolean freePlan = PLAN_FREE.equals(account.plan());
        if (freePlan && asrTask) {
            checkAsr(userId, usage, asrSeconds);
        }
        if (freePlan) {
            checkAgent(userId, usage);
        }
        checkBudget(userId, account, usage, asrSeconds, textChars, selection);
    }

    /** 只读快照：{@code GET /api/v1/quota} 用；ADMIN/非 free 套餐的 limit/remaining 为 null。 */
    public Status status(long userId) {
        QuotaRepository.Account account = accountOf(userId);
        QuotaRepository.Usage usage = repository.usage(userId, QuotaWindow.at(clock));
        boolean freePlan = !isAdmin(account) && PLAN_FREE.equals(account.plan());
        Meter month = meter(usage.asrMonthSeconds(), limitOrNull(freePlan, asrMinutesPerMonth));
        Meter day = meter(usage.asrDaySeconds(), limitOrNull(freePlan, asrMinutesPerDay));
        AgentMeter agent = agentMeter(usage.agentMonthCalls(), limitOrNull(freePlan, agentCallsPerMonth));
        Budget budget = budget(account, usage);
        return new Status(account.plan(), month, day, agent, budget);
    }

    /* ---------------- 规则实现 ---------------- */

    private void checkAsr(long userId, QuotaRepository.Usage usage, long taskSeconds) {
        if (asrMinutesPerMonth > 0 && atOrOver(usage.asrMonthSeconds(), asrMinutesPerMonth)) {
            throw reject(userId, 429, CODE_ASR, asrMessage("本月", usage.asrMonthSeconds(), asrMinutesPerMonth, 0));
        }
        if (asrMinutesPerDay > 0 && atOrOver(usage.asrDaySeconds(), asrMinutesPerDay)) {
            throw reject(userId, 429, CODE_ASR, asrMessage("今日", usage.asrDaySeconds(), asrMinutesPerDay, 0));
        }
        if (taskSeconds <= 0) {
            return; // 时长未知：不做预测（上面两条已用判定已覆盖）
        }
        if (asrMinutesPerMonth > 0 && projectedOver(usage.asrMonthSeconds(), taskSeconds, asrMinutesPerMonth)) {
            throw reject(userId, 429, CODE_ASR,
                    asrMessage("本月", usage.asrMonthSeconds(), asrMinutesPerMonth, taskSeconds));
        }
        if (asrMinutesPerDay > 0 && projectedOver(usage.asrDaySeconds(), taskSeconds, asrMinutesPerDay)) {
            throw reject(userId, 429, CODE_ASR,
                    asrMessage("今日", usage.asrDaySeconds(), asrMinutesPerDay, taskSeconds));
        }
    }

    private void checkAgent(long userId, QuotaRepository.Usage usage) {
        if (agentCallsPerMonth > 0 && usage.agentMonthCalls() >= agentCallsPerMonth) {
            throw reject(userId, 429, CODE_AGENT, "本月 Agent 已用 " + usage.agentMonthCalls() + "/"
                    + agentCallsPerMonth + " 次（免费额度），本次提交被拒绝；下月 1 日（Asia/Shanghai）重置");
        }
    }

    private void checkBudget(long userId, QuotaRepository.Account account, QuotaRepository.Usage usage,
                             long asrSeconds, long textChars, TaskModelSelection selection) {
        BigDecimal limit = account.budgetCny();
        if (limit == null) {
            return;
        }
        BigDecimal estimate = estimator.estimateCny(Math.max(0L, asrSeconds), Math.max(0L, textChars),
                selection == null ? null : selection.asrModel(),
                selection == null ? null : selection.llmModel());
        BigDecimal projected = usage.budgetMonthCny().add(estimate);
        if (projected.compareTo(limit) >= 0) {
            throw reject(userId, 402, CODE_BUDGET, "本月平台成本已用 ¥" + moneyText(usage.budgetMonthCny())
                    + "，预算上限 ¥" + moneyText(limit) + "，本任务预估 ¥" + moneyText(estimate)
                    + "，达到或超过预算；请联系管理员调整预算");
        }
    }

    /* ---------------- 判定/格式化 ---------------- */

    private static boolean atOrOver(BigDecimal usedSeconds, long limitMinutes) {
        return usedSeconds.compareTo(minutesToSeconds(limitMinutes)) >= 0;
    }

    private static boolean projectedOver(BigDecimal usedSeconds, long taskSeconds, long limitMinutes) {
        return usedSeconds.add(BigDecimal.valueOf(taskSeconds)).compareTo(minutesToSeconds(limitMinutes)) > 0;
    }

    private static BigDecimal minutesToSeconds(long minutes) {
        return BigDecimal.valueOf(minutes).multiply(SECONDS_PER_MINUTE);
    }

    private static String asrMessage(String scope, BigDecimal usedSeconds, long limitMinutes, long taskSeconds) {
        StringBuilder message = new StringBuilder(scope).append("转写已用 ")
                .append(minutesText(usedSeconds)).append('/').append(limitMinutes).append(" 分钟（免费额度）");
        if (taskSeconds > 0) {
            message.append("；本任务约 ").append(minutesText(BigDecimal.valueOf(taskSeconds))).append(" 分钟，将超过上限");
        }
        // D-421：BYOK 只影响 LLM（摘要/Agent），不影响本地 ASR 分钟额度，不能误导用户
        return message.append("；请升级套餐或联系管理员调整额度").toString();
    }

    static String minutesText(BigDecimal seconds) {
        return seconds.divide(SECONDS_PER_MINUTE, 2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static String moneyText(BigDecimal cny) {
        return cny.stripTrailingZeros().toPlainString();
    }

    private static ApiException reject(long userId, int status, String code, String message) {
        log.info("提交前预检拒绝：user={} code={} {}", userId, code, message);
        return new ApiException(status, code, message);
    }

    private QuotaRepository.Account accountOf(long userId) {
        QuotaRepository.Account account = repository.account(userId);
        if (account == null) {
            throw new ApiException(401, "UNAUTHORIZED", "账号不存在或已被删除");
        }
        return account;
    }

    private static boolean isAdmin(QuotaRepository.Account account) {
        return ROLE_ADMIN.equalsIgnoreCase(account.role());
    }

    private static Long limitOrNull(boolean enforced, long configured) {
        return enforced && configured > 0 ? configured : null;
    }

    /* ---------------- 只读视图（snake_case 由全局 Jackson 策略转换） ---------------- */

    /** 分钟口径：used=实际用量（2 位小数），limit/remaining 在不受限时为 null。 */
    public record Meter(BigDecimal used, Long limit, BigDecimal remaining) {
    }

    /** Agent 次数：整数计数；不受限时 limit/remaining 为 null。 */
    public record AgentMeter(long used, Long limit, Long remaining) {
    }

    /** 预算：limit_cny=null 表示未设预算；remaining_cny 不为负。 */
    public record Budget(BigDecimal limitCny, BigDecimal usedCny, BigDecimal remainingCny) {
    }

    /** GET /api/v1/quota 的 P4-C3 扩展视图（plan + 三个额度 + 预算）。 */
    public record Status(String plan, Meter asrMinutesMonth, Meter asrMinutesDay,
                         AgentMeter agentCallsMonth, Budget budget) {
    }

    private Meter meter(BigDecimal usedSeconds, Long limitMinutes) {
        BigDecimal used = minutes(usedSeconds);
        if (limitMinutes == null) {
            return new Meter(used, null, null);
        }
        return new Meter(used, limitMinutes, remaining(BigDecimal.valueOf(limitMinutes), used));
    }

    private AgentMeter agentMeter(long usedCalls, Long limitCalls) {
        if (limitCalls == null) {
            return new AgentMeter(usedCalls, null, null);
        }
        return new AgentMeter(usedCalls, limitCalls, Math.max(0L, limitCalls - usedCalls));
    }

    private Budget budget(QuotaRepository.Account account, QuotaRepository.Usage usage) {
        BigDecimal limit = account.budgetCny();
        if (limit == null || isAdmin(account)) {
            return new Budget(null, usage.budgetMonthCny(), null);
        }
        return new Budget(limit, usage.budgetMonthCny(), remaining(limit, usage.budgetMonthCny()));
    }

    private static BigDecimal remaining(BigDecimal limit, BigDecimal used) {
        return limit.subtract(used).max(BigDecimal.ZERO);
    }

    private static BigDecimal minutes(BigDecimal seconds) {
        return seconds.divide(SECONDS_PER_MINUTE, 2, RoundingMode.HALF_UP);
    }
}
