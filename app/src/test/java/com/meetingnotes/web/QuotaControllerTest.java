package com.meetingnotes.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.quota.QuotaGuard;
import com.meetingnotes.task.QuotaService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P4-C3：{@code GET /api/v1/quota} = 旧日配额键（逐字保留）+ 新的 plan/月日转写/Agent/预算视图。
 * 只钉响应契约（snake_case、数字、不受限时 null）；真实计数由 {@code QuotaGuardDbTest} 与隔离栈验。
 */
@ExtendWith(MockitoExtension.class)
class QuotaControllerTest {

    @Mock
    private QuotaService quotaService;
    @Mock
    private QuotaGuard quotaGuard;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        UserContext.set(7L);
        ObjectMapper mapper = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mockMvc = MockMvcBuilders
                .standaloneSetup(new QuotaController(quotaService, quotaGuard))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private void legacyUsage() {
        when(quotaService.currentUsage(7L)).thenReturn(new QuotaService.Usage(5, 2));
        when(quotaService.minutesPerDay()).thenReturn(120L);
        when(quotaService.tasksPerDay()).thenReturn(50L);
        when(quotaService.unlimitedMinutes()).thenReturn(false);
        when(quotaService.unlimitedTasks()).thenReturn(false);
    }

    @Test
    void returnsFreePlanMetersAndLegacyKeys() throws Exception {
        legacyUsage();
        QuotaGuard.Status status = new QuotaGuard.Status("free",
                new QuotaGuard.Meter(new BigDecimal("1.50"), 120L, new BigDecimal("118.50")),
                new QuotaGuard.Meter(new BigDecimal("0.00"), 240L, new BigDecimal("240.00")),
                new QuotaGuard.AgentMeter(3, 30L, 27L),
                new QuotaGuard.Budget(new BigDecimal("0.01"), new BigDecimal("0.002"),
                        new BigDecimal("0.008")));
        assertEquals(120L, status.asrMinutesMonth().limit(), "测试夹具：免费档月上限 120 分钟");
        when(quotaGuard.status(7L)).thenReturn(status);

        mockMvc.perform(get("/api/v1/quota"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plan").value("free"))
                .andExpect(jsonPath("$.asr_minutes_month.used").value(1.50))
                .andExpect(jsonPath("$.asr_minutes_month.limit").value(120))
                .andExpect(jsonPath("$.asr_minutes_month.remaining").value(118.50))
                .andExpect(jsonPath("$.asr_minutes_day.limit").value(240))
                .andExpect(jsonPath("$.agent_calls_month.used").value(3))
                .andExpect(jsonPath("$.agent_calls_month.limit").value(30))
                .andExpect(jsonPath("$.agent_calls_month.remaining").value(27))
                .andExpect(jsonPath("$.budget.limit_cny").value(0.01))
                .andExpect(jsonPath("$.budget.used_cny").value(0.002))
                .andExpect(jsonPath("$.budget.remaining_cny").value(0.008))
                // 旧键逐字保留（只增不改）
                .andExpect(jsonPath("$.minutes_per_day").value(120))
                .andExpect(jsonPath("$.tasks_per_day").value(50))
                .andExpect(jsonPath("$.used_minutes").value(5))
                .andExpect(jsonPath("$.used_tasks").value(2))
                .andExpect(jsonPath("$.remaining_minutes").value(115))
                .andExpect(jsonPath("$.policy.retry_consumes").value(true));
    }

    @Test
    void unlimitedPlanReturnsNullLimitsButRealUsage() throws Exception {
        legacyUsage();
        when(quotaGuard.status(7L)).thenReturn(new QuotaGuard.Status("byok",
                new QuotaGuard.Meter(new BigDecimal("0.00"), null, null),
                new QuotaGuard.Meter(new BigDecimal("0.00"), null, null),
                new QuotaGuard.AgentMeter(12, null, null),
                new QuotaGuard.Budget(null, BigDecimal.ZERO, null)));

        mockMvc.perform(get("/api/v1/quota"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plan").value("byok"))
                .andExpect(jsonPath("$.asr_minutes_month.limit").value(nullValue()))
                .andExpect(jsonPath("$.asr_minutes_month.remaining").value(nullValue()))
                .andExpect(jsonPath("$.agent_calls_month.used").value(12))
                .andExpect(jsonPath("$.agent_calls_month.limit").value(nullValue()))
                .andExpect(jsonPath("$.budget.limit_cny").value(nullValue()))
                .andExpect(jsonPath("$.budget.used_cny").value(0));
    }
}
