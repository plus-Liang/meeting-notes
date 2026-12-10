package com.meetingnotes.web;

import com.meetingnotes.common.UserContext;
import com.meetingnotes.usage.BillingService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * P4-C4：管理员成本看板端点（只读聚合；非 ADMIN → 403 FORBIDDEN）。
 *
 * <p>{@code GET /api/v1/admin/costs?month=YYYY-MM}（month 缺省=本月，Asia/Shanghai 自然月）→
 * <pre>
 * {"month":"2026-12",
 *  "totals":{"platform_cost_cny":..,"user_cost_cny":..,"asr_minutes":..,"agent_calls":..},
 *  "users":[{"user_id":..,"username":..,"plan":..,"platform_cost_cny":..,"user_cost_cny":..,
 *            "asr_minutes":..,"agent_calls":..}]}
 * </pre>
 *
 * <p>安全面（写死）：
 * <ul>
 *   <li>权限：{@link AuthService#requireAdmin} 先于任何参数解析/查询——非 ADMIN 即使 month 非法也返回 403；</li>
 *   <li>数据：只返回 user_id/username/plan 与聚合数字，**不返回**任务标题/内容/Key/密文任何形态；
 *       BYOK 金额与平台金额分列（与 {@code funded_by} 一致）；</li>
 *   <li>只读：本端点不写库、不改 P1 金额公式、不触发 C3 额度/预算判定。</li>
 * </ul>
 * 响应键按 D-041 snake_case（全局 Jackson 策略）。
 */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminCostController {

    private final AuthService authService;
    private final BillingService billingService;

    public AdminCostController(AuthService authService, BillingService billingService) {
        this.authService = authService;
        this.billingService = billingService;
    }

    @GetMapping("/costs")
    public BillingService.AdminReport costs(
            @RequestParam(value = "month", required = false) String month) {
        authService.requireAdmin(UserContext.current());
        return billingService.adminReport(month);
    }
}