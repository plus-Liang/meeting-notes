package com.meetingnotes.web;

import com.meetingnotes.ai.AiStructuringRouter;
import com.meetingnotes.task.QuotaService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * T4.1 设置页响应：配额剩余取 max(0, limit-used) 不出负数；AI 档位从
 * AiStructuringRouter.tierView() 透传（单一判定来源，不复制逻辑）。
 */
@ExtendWith(MockitoExtension.class)
class SettingsControllerTest {

    @Mock
    private QuotaService quotaService;
    @Mock
    private AiStructuringRouter router;


    @org.junit.jupiter.api.BeforeEach
    void setUpUserContextT437a() {
        com.meetingnotes.common.UserContext.set(1L);
    }

    @org.junit.jupiter.api.AfterEach
    void clearUserContextT437a() {
        com.meetingnotes.common.UserContext.clear();
    }

    @Test
    void settingsReturnsRemainingQuotaAndPassesTierThrough() {
        when(quotaService.currentUsage(1L)).thenReturn(new QuotaService.Usage(65, 10));
        when(quotaService.minutesPerDay()).thenReturn(120L);
        when(quotaService.tasksPerDay()).thenReturn(50L);
        when(router.tierView()).thenReturn(new AiStructuringRouter.TierView("CLOUD", true, false, false));

        SettingsController.SettingsResponse resp = new SettingsController(quotaService, router).settings();

        assertEquals(65, resp.quota().usedMinutes());
        assertEquals(120, resp.quota().minutesLimit());
        assertEquals(55L, resp.quota().remainingMinutes());
        assertEquals(10, resp.quota().usedTasks());
        assertEquals(50, resp.quota().tasksLimit());
        assertEquals(40L, resp.quota().remainingTasks());
        assertEquals("CLOUD", resp.aiTier().preferred());
        assertTrue(resp.aiTier().cloudConfigured());
    }

    @Test
    void remainingNeverGoesNegativeWhenOverUsed() {
        when(quotaService.currentUsage(1L)).thenReturn(new QuotaService.Usage(130, 60));
        when(quotaService.minutesPerDay()).thenReturn(120L);
        when(quotaService.tasksPerDay()).thenReturn(50L);
        when(router.tierView()).thenReturn(new AiStructuringRouter.TierView("EXTRACTIVE", false, true, false));

        SettingsController.SettingsResponse resp = new SettingsController(quotaService, router).settings();

        assertEquals(0L, resp.quota().remainingMinutes(), "超用不出负数（防御口径）");
        assertEquals(0L, resp.quota().remainingTasks());
    }

    /** T4.115 返工 B3：不限模式（QUOTA_*=0）→ limit 与 remaining 同为 null，unlimited=true；
     *  否则设置页 `limit===null` 判不到不限，会拼出「剩 null」。 */
    @Test
    void unlimitedModeNullsOutLimitsAndRemaining() {
        when(quotaService.currentUsage(1L)).thenReturn(new QuotaService.Usage(65, 10));
        when(quotaService.unlimitedMinutes()).thenReturn(true);
        when(quotaService.unlimitedTasks()).thenReturn(true);
        when(router.tierView()).thenReturn(new AiStructuringRouter.TierView("CLOUD", true, false, false));

        SettingsController.SettingsResponse resp = new SettingsController(quotaService, router).settings();

        assertNull(resp.quota().minutesLimit());
        assertNull(resp.quota().tasksLimit());
        assertNull(resp.quota().remainingMinutes());
        assertNull(resp.quota().remainingTasks());
        assertTrue(resp.quota().unlimitedMinutes());
        assertTrue(resp.quota().unlimitedTasks());
    }
}
