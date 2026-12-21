package com.meetingnotes.web;

import com.meetingnotes.common.UserContext;
import com.meetingnotes.quota.QuotaGuard;
import com.meetingnotes.quota.BudgetGate;
import com.meetingnotes.task.QuotaService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * T4.87 C5：配额只读端点（登录用户即可，ApiTokenFilter 已覆盖 /api/v1/**）。
 *
 * <p>与 {@code GET /api/v1/settings} 的**日**配额口径同源（{@link QuotaService}），
 * 额外显式给出策略 policy，供前端/接入方机器可读；**不改 /settings 响应结构**。
 *
 * <p>P4-C3 扩展（只增键，旧键逐字保留）：同一端点再返回免费档的**月/日转写、月 Agent、
 * 预算**四项（{@link QuotaGuard#status}，窗口 = Asia/Shanghai 自然月/日，DB 实时聚合）。
 * snake_case 由全局 Jackson 策略转换：
 * <pre>
 * {"plan":"free",
 *  "asr_minutes_month":{"used":0.00,"limit":120,"remaining":120.00},
 *  "asr_minutes_day":{"used":0.00,"limit":240,"remaining":240.00},
 *  "agent_calls_month":{"used":0,"limit":30,"remaining":30},
 *  "budget":{"limit_cny":null,"used_cny":0,"remaining_cny":null},
 *  ...旧键：minutes_per_day/tasks_per_day/used_minutes/used_tasks/remaining/unlimited/policy}
 * </pre>
 * 不受限（ADMIN / byok / subscription / 配置 &lt;=0）时 limit 与 remaining 为 null；used 仍给实际值。
 */
@RestController
@RequestMapping("/api/v1")
public class QuotaController {

    private final QuotaService quotaService;
    private final QuotaGuard quotaGuard;
    private BudgetGate budgetGate;

    public QuotaController(QuotaService quotaService, QuotaGuard quotaGuard) {
        this.quotaService = quotaService;
        this.quotaGuard = quotaGuard;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setBudgetGate(BudgetGate budgetGate) {
        this.budgetGate = budgetGate;
    }

    @GetMapping("/quota")
    public Map<String, Object> quota() {
        long userId = UserContext.current();
        QuotaService.Usage usage = quotaService.currentUsage(userId);
        boolean unlimitedMinutes = quotaService.unlimitedMinutes();
        boolean unlimitedTasks = quotaService.unlimitedTasks();
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("delete_refunds", false);
        policy.put("failure_refunds", "minutes_only");
        policy.put("retry_consumes", true);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("minutes_per_day", quotaService.minutesPerDay());
        body.put("tasks_per_day", quotaService.tasksPerDay());
        body.put("used_minutes", usage.usedMinutes());
        body.put("used_tasks", usage.usedTasks());
        // T4.115/C7：不限时 remaining_* 为 null（不是 -1）；限量时行为逐字不变
        body.put("remaining_minutes", unlimitedMinutes ? null : Math.max(0, quotaService.minutesPerDay() - usage.usedMinutes()));
        body.put("remaining_tasks", unlimitedTasks ? null : Math.max(0, quotaService.tasksPerDay() - usage.usedTasks()));
        body.put("unlimited_minutes", unlimitedMinutes);
        body.put("unlimited_tasks", unlimitedTasks);
        body.put("policy", policy);
        // P4-C3：免费额度/预算视图（只增键；旧客户端忽略即可）
        QuotaGuard.Status status = quotaGuard.status(userId);
        body.put("plan", status.plan());
        body.put("asr_minutes_month", status.asrMinutesMonth());
        body.put("asr_minutes_day", status.asrMinutesDay());
        body.put("agent_calls_month", status.agentCallsMonth());
        body.put("budget", status.budget());
        // D-423：免费额度改按平台成本计；旧字段保留给老客户端
        body.put("free_budget", budgetGate == null ? null : budgetGate.view(userId));
        return body;
    }
}
