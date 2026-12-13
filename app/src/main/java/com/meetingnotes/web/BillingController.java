package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.usage.BillingService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * P4-C4：用户账单页端点（登录用户；认证由 ApiTokenFilter 横切覆盖 /api/v1/**，K-46）。
 *
 * <ul>
 *   <li>{@code GET /api/v1/billing/summary} → 本人本月汇总
 *       {month, plan, asr_minutes:{used,limit,remaining}, agent_calls:{used,limit,remaining},
 *        llm_tokens, cost_cny:{platform,user,total}, budget:{limit_cny,used_cny,remaining_cny}}；
 *       月份 = Asia/Shanghai 自然月，额度字段与 {@code GET /api/v1/quota}（P4-C3）同源；</li>
 *   <li>{@code GET /api/v1/billing/tasks?limit=20} → {items:[{task_id,name,status,created_at,
 *       cost_cny:{platform,user,total}, asr_minutes, agent_calls, byok}]}，本人最近任务，limit 1..200。</li>
 * </ul>
 *
 * <p>两条路径都只按 {@link UserContext#current()} 取本人数据，**没有 user_id 入参**，
 * 因此不存在拼他人 id 的越权面（卡面「只能看本人」）。响应键按 D-041 snake_case。
 */
@RestController
@RequestMapping("/api/v1/billing")
public class BillingController {

    private static final int DEFAULT_LIMIT = 20;
    private static final int MIN_LIMIT = 1;
    /** P6 UI S6：50→200 —— 设置页「用量与账单」默认渲染 10 条、「加载全部 N 条」需要一次取全量。 */
    private static final int MAX_LIMIT = 200;

    private final BillingService billingService;

    public BillingController(BillingService billingService) {
        this.billingService = billingService;
    }

    @GetMapping("/summary")
    public BillingService.Summary summary() {
        return billingService.summary(UserContext.current());
    }

    @GetMapping("/tasks")
    public BillingService.TaskPage tasks(
            @RequestParam(value = "limit", required = false, defaultValue = "20") String rawLimit) {
        return billingService.recentTasks(UserContext.current(), parseLimit(rawLimit));
    }

    /** limit 只收 1..200 的十进制整数；其余（0/201/abc/1.5/空）→ 400 INVALID_PARAM，不静默截断。 */
    static int parseLimit(String rawLimit) {
        String raw = rawLimit == null ? "" : rawLimit.trim();
        int limit;
        try {
            limit = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw invalidLimit();
        }
        if (limit < MIN_LIMIT || limit > MAX_LIMIT) {
            throw invalidLimit();
        }
        return limit;
    }

    private static ApiException invalidLimit() {
        return new ApiException(400, "INVALID_PARAM",
                "limit 必须是 " + MIN_LIMIT + ".." + MAX_LIMIT + " 的整数（默认 " + DEFAULT_LIMIT + "）");
    }
}