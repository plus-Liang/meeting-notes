package com.meetingnotes.web;

import com.meetingnotes.ai.AiStructuringRouter;
import com.meetingnotes.task.QuotaService;
import com.meetingnotes.common.UserContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 设置页数据（T4.1，**只读**）：配额（{@link QuotaService} 同口径）+ AI 档位
 * （{@link AiStructuringRouter#preferredTier()} 同一判定来源，禁止复制判定逻辑）。
 * 术语表走 {@code GET /api/v1/glossary}（TaskController）。不新增可写配置。
 */
@RestController
@RequestMapping("/api/v1")
public class SettingsController {


    private final QuotaService quotaService;
    private final AiStructuringRouter router;

    public SettingsController(QuotaService quotaService, AiStructuringRouter router) {
        this.quotaService = quotaService;
        this.router = router;
    }

    /** 今日配额（口径与 QuotaService.consume 的 CURRENT_DATE upsert 一致）。
     *  T4.115/C7：不限时 remainingMinutes/remainingTasks 为 null（Long，唯一的数字→null 语义扩展），
     *  unlimitedMinutes/unlimitedTasks 为布尔；限量时仍是数字，前端兼容。
     *  T4.115 返工 B3：不限时 minutesLimit/tasksLimit 同样置 null——否则设置页 `limit===null`
     *  判不到不限，会拼出「已用 X / 120（剩 null）」。 */
    public record QuotaView(long usedMinutes, Long minutesLimit, long usedTasks, Long tasksLimit,
                            Long remainingMinutes, Long remainingTasks,
                            boolean unlimitedMinutes, boolean unlimitedTasks) {
    }

    /** AI 档位：首选档 + 三条件（与启动日志"首选档判定"同口径）。 */
    public record AiTierView(String preferred, boolean cloudConfigured, boolean offlineMode, boolean localReady) {
    }

    public record SettingsResponse(QuotaView quota, AiTierView aiTier) {
    }

    @GetMapping("/settings")
    public SettingsResponse settings() {
        QuotaService.Usage usage = quotaService.currentUsage(UserContext.current());
        boolean unMin = quotaService.unlimitedMinutes(), unTask = quotaService.unlimitedTasks();
        QuotaView quota = new QuotaView(
                usage.usedMinutes(), unMin ? null : quotaService.minutesPerDay(),
                usage.usedTasks(), unTask ? null : quotaService.tasksPerDay(),
                unMin ? null : Math.max(0, quotaService.minutesPerDay() - usage.usedMinutes()),
                unTask ? null : Math.max(0, quotaService.tasksPerDay() - usage.usedTasks()),
                unMin, unTask);
        AiStructuringRouter.TierView tier = router.tierView();
        return new SettingsResponse(quota, new AiTierView(tier.preferred(), tier.cloudConfigured(),
                tier.offlineMode(), tier.localReady()));
    }
}
