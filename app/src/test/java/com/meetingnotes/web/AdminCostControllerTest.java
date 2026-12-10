package com.meetingnotes.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P4-C4：{@code GET /api/v1/admin/costs} 的权限与响应契约。
 *
 * <p>钉住：①非 ADMIN → 403 FORBIDDEN，且**不查询/不解析 month**（权限先于参数）；
 * ②ADMIN → 200 + month/totals/users snake_case；③month 缺省按空传（service 决定当前月）；
 * ④空月份 users 空数组（空态）。真实聚合见 BillingService/Repository 测试。
 */
@ExtendWith(MockitoExtension.class)
class AdminCostControllerTest {

    @Mock
    private AuthService authService;
    @Mock
    private BillingService billingService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        UserContext.set(9L);
        ObjectMapper mapper = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mockMvc = MockMvcBuilders
                .standaloneSetup(new AdminCostController(authService, billingService))
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private static BillingService.AdminReport report() {
        return new BillingService.AdminReport("2026-11",
                new BillingService.AdminTotals(new BigDecimal("1.00000000"), new BigDecimal("0.20000000"),
                        new BigDecimal("11.00"), 3L),
                List.of(new BillingService.AdminUser(7L, "alice", "free",
                        new BigDecimal("0.80000000"), new BigDecimal("0.20000000"),
                        new BigDecimal("10.00"), 1L)));
    }

    @Test
    void adminGetsMonthlyReport() throws Exception {
        doNothing().when(authService).requireAdmin(9L);
        when(billingService.adminReport("2026-11")).thenReturn(report());

        mockMvc.perform(get("/api/v1/admin/costs").param("month", "2026-11"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.month").value("2026-11"))
                .andExpect(jsonPath("$.totals.platform_cost_cny").value(1.0))
                .andExpect(jsonPath("$.totals.user_cost_cny").value(0.2))
                .andExpect(jsonPath("$.totals.asr_minutes").value(11.0))
                .andExpect(jsonPath("$.totals.agent_calls").value(3))
                .andExpect(jsonPath("$.users", hasSize(1)))
                .andExpect(jsonPath("$.users[0].user_id").value(7))
                .andExpect(jsonPath("$.users[0].username").value("alice"))
                .andExpect(jsonPath("$.users[0].plan").value("free"))
                .andExpect(jsonPath("$.users[0].platform_cost_cny").value(0.8))
                .andExpect(jsonPath("$.users[0].user_cost_cny").value(0.2))
                .andExpect(jsonPath("$.users[0].asr_minutes").value(10.0))
                .andExpect(jsonPath("$.users[0].agent_calls").value(1));
    }

    @Test
    void nonAdminIs403BeforeMonthParsing() throws Exception {
        doThrow(new ApiException(403, "FORBIDDEN", "需要管理员权限"))
                .when(authService).requireAdmin(9L);

        mockMvc.perform(get("/api/v1/admin/costs").param("month", "not-a-month"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        verify(billingService, never()).adminReport(any());
    }

    @Test
    void missingMonthIsPassedThroughAsNull() throws Exception {
        doNothing().when(authService).requireAdmin(9L);
        when(billingService.adminReport(null)).thenReturn(report());

        mockMvc.perform(get("/api/v1/admin/costs")).andExpect(status().isOk());

        verify(billingService).adminReport(null);
    }

    @Test
    void emptyMonthReturnsEmptyUsers() throws Exception {
        doNothing().when(authService).requireAdmin(9L);
        when(billingService.adminReport("2026-10")).thenReturn(new BillingService.AdminReport("2026-10",
                new BillingService.AdminTotals(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0L),
                List.of()));

        mockMvc.perform(get("/api/v1/admin/costs").param("month", "2026-10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.users", hasSize(0)))
                .andExpect(jsonPath("$.totals.platform_cost_cny").value(0));
    }

    @Test
    void serviceReportIsReturnedUnchangedAndNonAdminDirectCallThrows() {
        doNothing().when(authService).requireAdmin(9L);
        BillingService.AdminReport expected = report();
        when(billingService.adminReport("2026-11")).thenReturn(expected);
        AdminCostController controller = new AdminCostController(authService, billingService);

        org.junit.jupiter.api.Assertions.assertSame(expected, controller.costs("2026-11"));

        UserContext.set(10L);
        doThrow(new ApiException(403, "FORBIDDEN", "需要管理员权限")).when(authService).requireAdmin(10L);
        ApiException e = org.junit.jupiter.api.Assertions.assertThrows(ApiException.class,
                () -> controller.costs("2026-11"));
        org.junit.jupiter.api.Assertions.assertEquals(403, e.getStatus());
        verify(billingService).adminReport("2026-11");
    }
}