package com.meetingnotes.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.quota.QuotaGuard;
import com.meetingnotes.usage.BillingService;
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
import java.util.List;

import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P4-C4：{@code GET /api/v1/billing/summary|tasks} 的**响应契约**（snake_case、嵌套形状、
 * limit 1..50 与非法 400）；真实聚合由 {@link com.meetingnotes.usage.BillingRepositoryDbTest}
 * 与 {@link com.meetingnotes.usage.BillingServiceTest} 覆盖。
 */
@ExtendWith(MockitoExtension.class)
class BillingControllerTest {

    @Mock
    private BillingService billingService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        UserContext.set(7L);
        ObjectMapper mapper = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mockMvc = MockMvcBuilders
                .standaloneSetup(new BillingController(billingService))
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private static BillingService.Summary summary() {
        return new BillingService.Summary("2026-12", "free",
                new QuotaGuard.Meter(new BigDecimal("1.50"), 120L, new BigDecimal("118.50")),
                new QuotaGuard.AgentMeter(3, 30L, 27L), 165L,
                new BillingService.Cost(new BigDecimal("0.80000000"), new BigDecimal("0.20000000"),
                        new BigDecimal("1.00000000")),
                new QuotaGuard.Budget(new BigDecimal("10.00"), new BigDecimal("0.80"),
                        new BigDecimal("9.20")));
    }

    private static BillingService.TaskPage page() {
        return new BillingService.TaskPage(List.of(
                new BillingService.TaskItem(3L, "周会", "DONE", "2026-12-10T02:00:00Z",
                        new BillingService.Cost(new BigDecimal("0.01000000"), new BigDecimal("0.05000000"),
                                new BigDecimal("0.06000000")),
                        new BigDecimal("1.50"), 1L, true)));
    }

    @Test
    void summaryReturnsNestedSnakeCaseContract() throws Exception {
        when(billingService.summary(7L)).thenReturn(summary());

        mockMvc.perform(get("/api/v1/billing/summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.month").value("2026-12"))
                .andExpect(jsonPath("$.plan").value("free"))
                .andExpect(jsonPath("$.asr_minutes.used").value(1.50))
                .andExpect(jsonPath("$.asr_minutes.limit").value(120))
                .andExpect(jsonPath("$.asr_minutes.remaining").value(118.50))
                .andExpect(jsonPath("$.agent_calls.used").value(3))
                .andExpect(jsonPath("$.agent_calls.limit").value(30))
                .andExpect(jsonPath("$.agent_calls.remaining").value(27))
                .andExpect(jsonPath("$.llm_tokens").value(165))
                .andExpect(jsonPath("$.cost_cny.platform").value(0.8))
                .andExpect(jsonPath("$.cost_cny.user").value(0.2))
                .andExpect(jsonPath("$.cost_cny.total").value(1.0))
                .andExpect(jsonPath("$.budget.limit_cny").value(10.00))
                .andExpect(jsonPath("$.budget.used_cny").value(0.80))
                .andExpect(jsonPath("$.budget.remaining_cny").value(9.20));
    }

    @Test
    void tasksReturnsItemsAndDefaultsLimitTo20() throws Exception {
        when(billingService.recentTasks(7L, 20)).thenReturn(page());

        mockMvc.perform(get("/api/v1/billing/tasks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].task_id").value(3))
                .andExpect(jsonPath("$.items[0].name").value("周会"))
                .andExpect(jsonPath("$.items[0].status").value("DONE"))
                .andExpect(jsonPath("$.items[0].created_at").value("2026-12-10T02:00:00Z"))
                .andExpect(jsonPath("$.items[0].cost_cny.platform").value(0.01))
                .andExpect(jsonPath("$.items[0].cost_cny.user").value(0.05))
                .andExpect(jsonPath("$.items[0].cost_cny.total").value(0.06))
                .andExpect(jsonPath("$.items[0].asr_minutes").value(1.50))
                .andExpect(jsonPath("$.items[0].agent_calls").value(1))
                .andExpect(jsonPath("$.items[0].byok").value(true));
    }

    @Test
    void limitBoundariesOneAndTwoHundredAreAccepted() throws Exception {
        when(billingService.recentTasks(7L, 1)).thenReturn(page());
        when(billingService.recentTasks(7L, 200)).thenReturn(page());

        mockMvc.perform(get("/api/v1/billing/tasks").param("limit", "1")).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/billing/tasks").param("limit", "200")).andExpect(status().isOk());

        verify(billingService).recentTasks(7L, 1);
        verify(billingService).recentTasks(7L, 200);
    }

    @Test
    void invalidLimitIs400WithoutQuerying() throws Exception {
        for (String limit : new String[]{"0", "201", "-1", "abc", "1.5"}) {
            mockMvc.perform(get("/api/v1/billing/tasks").param("limit", limit))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        }
        verify(billingService, never()).recentTasks(org.mockito.ArgumentMatchers.anyLong(), anyInt());
    }

    @Test
    void blankLimitFallsBackToDefaultLikeMissingParam() throws Exception {
        when(billingService.recentTasks(7L, 20)).thenReturn(page());

        mockMvc.perform(get("/api/v1/billing/tasks").param("limit", "")).andExpect(status().isOk());

        verify(billingService).recentTasks(7L, 20);
    }

    @Test
    void parseLimitAcceptsBoundsAndRejectsEverythingElseDirectly() {
        org.junit.jupiter.api.Assertions.assertEquals(1, BillingController.parseLimit("1"));
        org.junit.jupiter.api.Assertions.assertEquals(200, BillingController.parseLimit(" 200 "));
        for (String bad : new String[]{"0", "201", "abc", "1.5", ""}) {
            com.meetingnotes.common.ApiException e = org.junit.jupiter.api.Assertions.assertThrows(
                    com.meetingnotes.common.ApiException.class, () -> BillingController.parseLimit(bad));
            org.junit.jupiter.api.Assertions.assertEquals(400, e.getStatus(), "limit=" + bad);
            org.junit.jupiter.api.Assertions.assertEquals("INVALID_PARAM", e.getCode());
        }
    }
}