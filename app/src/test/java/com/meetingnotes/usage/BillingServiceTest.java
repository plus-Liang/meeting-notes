package com.meetingnotes.usage;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.quota.QuotaGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P4-C4：{@link BillingService} 的装配/月份边界/金额收口（Mockito 隔离 DB，真实 SQL 见
 * {@link BillingRepositoryDbTest}）。
 *
 * <p>钉住：①默认月份 = 上海自然月（23:59:59 与次日 00:00:00 的归属）；②额度/预算直接复用
 * {@link QuotaGuard#status}（同一对象，不复制上限逻辑）；③total = platform + user（8 位小数）；
 * ④任务行秒→分钟 2 位、created_at 透传、byok 透传；⑤管理看板 month 解析与非法 400；
 * ⑥空数据 → users 空数组、totals 全 0。
 */
@ExtendWith(MockitoExtension.class)
class BillingServiceTest {

    private static final long USER_ID = 7L;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    @Mock
    private BillingRepository repository;
    @Mock
    private QuotaGuard quotaGuard;

    private BillingService service;

    private static Clock clockAt(String localIso) {
        return Clock.fixed(OffsetDateTime.parse(localIso).toInstant(), ZONE);
    }

    private static OffsetDateTime at(String localIso) {
        return OffsetDateTime.parse(localIso);
    }

    private static void assertMoney(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), "期望 " + expected + "，实际 " + actual);
    }

    private static QuotaGuard.Status status() {
        return new QuotaGuard.Status("free",
                new QuotaGuard.Meter(new BigDecimal("1.50"), 120L, new BigDecimal("118.50")),
                new QuotaGuard.Meter(new BigDecimal("1.50"), 240L, new BigDecimal("238.50")),
                new QuotaGuard.AgentMeter(3, 30L, 27L),
                new QuotaGuard.Budget(new BigDecimal("10.00"), new BigDecimal("0.80"),
                        new BigDecimal("9.20")));
    }

    /* ---------------- 月汇总 ---------------- */

    @Test
    void summaryUsesShanghaiNaturalMonthAndReusesQuotaStatus() {
        service = new BillingService(repository, quotaGuard, clockAt("2026-12-31T23:59:59+08:00"));
        QuotaGuard.Status quotaStatus = status();
        when(quotaGuard.status(USER_ID)).thenReturn(quotaStatus);
        when(repository.monthTotals(USER_ID, at("2026-12-01T00:00:00+08:00"),
                at("2027-01-01T00:00:00+08:00")))
                .thenReturn(new BillingRepository.MonthTotals(new BigDecimal("0.80"),
                        new BigDecimal("0.20"), new BigDecimal("600"), new BigDecimal(165)));

        BillingService.Summary summary = service.summary(USER_ID);

        assertEquals("2026-12", summary.month());
        assertEquals("free", summary.plan());
        assertSame(quotaStatus.asrMinutesMonth(), summary.asrMinutes(),
                "额度字段直接复用 QuotaGuard.Status（同一来源，不复制上限逻辑）");
        assertEquals(120L, summary.asrMinutes().limit());
        assertEquals(30L, summary.agentCalls().limit());
        assertEquals(165L, summary.llmTokens());
        assertMoney("0.80", summary.costCny().platform());
        assertMoney("0.20", summary.costCny().user());
        assertMoney("1.00", summary.costCny().total());
        assertMoney("10.00", summary.budget().limitCny());
        assertMoney("0.80", summary.budget().usedCny());
    }

    @Test
    void summaryCrossesMonthAtShanghaiMidnight() {
        service = new BillingService(repository, quotaGuard, clockAt("2027-01-01T00:00:00+08:00"));
        when(quotaGuard.status(USER_ID)).thenReturn(status());
        when(repository.monthTotals(USER_ID, at("2027-01-01T00:00:00+08:00"),
                at("2027-02-01T00:00:00+08:00")))
                .thenReturn(new BillingRepository.MonthTotals(BigDecimal.ZERO, BigDecimal.ZERO,
                        BigDecimal.ZERO, BigDecimal.ZERO));

        BillingService.Summary summary = service.summary(USER_ID);

        assertEquals("2027-01", summary.month(), "上海零点整属于新月份");
        assertEquals(0, summary.costCny().total().compareTo(BigDecimal.ZERO));
        assertEquals(0L, summary.llmTokens());
    }

    @Test
    void summaryTotalIsExactlyPlatformPlusUser() {
        service = new BillingService(repository, quotaGuard, clockAt("2026-12-15T12:00:00+08:00"));
        when(quotaGuard.status(USER_ID)).thenReturn(status());
        when(repository.monthTotals(eq(USER_ID), eq(at("2026-12-01T00:00:00+08:00")),
                eq(at("2027-01-01T00:00:00+08:00"))))
                .thenReturn(new BillingRepository.MonthTotals(new BigDecimal("0.123456789"),
                        new BigDecimal("0.000000001"), BigDecimal.ZERO, BigDecimal.ZERO));

        BillingService.Cost cost = service.summary(USER_ID).costCny();

        assertEquals(0, cost.platform().add(cost.user()).compareTo(cost.total()), "total 必须等于两列之和");
        assertEquals(8, cost.platform().scale());
        assertEquals(8, cost.user().scale());
        assertEquals(8, cost.total().scale());
    }

    /* ---------------- 任务账单 ---------------- */

    @Test
    void recentTasksMapsRowsToViewWithMinutesAndByok() {
        service = new BillingService(repository, quotaGuard, clockAt("2026-12-15T12:00:00+08:00"));
        when(repository.recentTasks(USER_ID, 20)).thenReturn(List.of(
                new BillingRepository.TaskBillingRow(3L, null, "DONE", "2026-12-10T02:00:00Z",
                        new BigDecimal("0.01"), new BigDecimal("0.05"), new BigDecimal("90"), 1L, true),
                new BillingRepository.TaskBillingRow(2L, "周会", "PENDING", "2026-12-10T01:00:00Z",
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0L, false)));

        BillingService.TaskPage page = service.recentTasks(USER_ID, 20);

        assertEquals(2, page.items().size());
        BillingService.TaskItem first = page.items().get(0);
        assertEquals(3L, first.taskId());
        assertNull(first.name());
        assertEquals("DONE", first.status());
        assertEquals("2026-12-10T02:00:00Z", first.createdAt());
        assertMoney("1.50", first.asrMinutes());
        assertEquals(1L, first.agentCalls());
        assertTrue(first.byok());
        assertMoney("0.06", first.costCny().total());
        BillingService.TaskItem second = page.items().get(1);
        assertEquals("周会", second.name());
        assertMoney("0", second.asrMinutes());
        assertFalse(second.byok());
    }

    @Test
    void emptyTasksReturnsEmptyItems() {
        service = new BillingService(repository, quotaGuard, clockAt("2026-12-15T12:00:00+08:00"));
        when(repository.recentTasks(USER_ID, 5)).thenReturn(List.of());

        assertTrue(service.recentTasks(USER_ID, 5).items().isEmpty());

        verify(repository, never()).monthTotals(eq(USER_ID), eq(at("2026-12-01T00:00:00+08:00")),
                eq(at("2027-01-01T00:00:00+08:00")));
    }

    /* ---------------- 管理员看板 ---------------- */

    @Test
    void adminReportSumsRawRowsAndConvertsMinutes() {
        service = new BillingService(repository, quotaGuard, clockAt("2026-12-15T12:00:00+08:00"));
        when(repository.monthlyByUser(at("2026-11-01T00:00:00+08:00"), at("2026-12-01T00:00:00+08:00")))
                .thenReturn(List.of(
                        new BillingRepository.UserCostRow(7L, "alice", "free", new BigDecimal("0.80"),
                                new BigDecimal("0.20"), new BigDecimal("600"), 1L),
                        new BillingRepository.UserCostRow(8L, "bob", "free", new BigDecimal("0.20"),
                                BigDecimal.ZERO, new BigDecimal("60"), 2L)));

        BillingService.AdminReport report = service.adminReport("2026-11");

        assertEquals("2026-11", report.month());
        assertMoney("1.00", report.totals().platformCostCny());
        assertMoney("0.20", report.totals().userCostCny());
        assertMoney("11.00", report.totals().asrMinutes());
        assertEquals(3L, report.totals().agentCalls());
        assertEquals(2, report.users().size());
        assertMoney("10.00", report.users().get(0).asrMinutes());
        assertMoney("1.00", report.users().get(1).asrMinutes());
        assertMoney("0.20", report.users().get(1).platformCostCny());
    }

    @Test
    void adminReportEmptyMonthReturnsZeroTotalsAndEmptyUsers() {
        service = new BillingService(repository, quotaGuard, clockAt("2026-12-15T12:00:00+08:00"));
        when(repository.monthlyByUser(at("2026-12-01T00:00:00+08:00"), at("2027-01-01T00:00:00+08:00")))
                .thenReturn(List.of());

        BillingService.AdminReport report = service.adminReport(null);

        assertEquals("2026-12", report.month(), "month 缺省 = 此刻所在上海自然月");
        assertEquals(0, report.totals().platformCostCny().compareTo(BigDecimal.ZERO));
        assertEquals(0, report.totals().asrMinutes().compareTo(BigDecimal.ZERO));
        assertEquals(0L, report.totals().agentCalls());
        assertTrue(report.users().isEmpty());
    }

    @Test
    void adminReportRejectsMalformedMonthWith400() {
        service = new BillingService(repository, quotaGuard, clockAt("2026-12-15T12:00:00+08:00"));

        for (String month : new String[]{"2026-13", "2026-7", "2026-07-01", "abc", "2026/12"}) {
            ApiException e = assertThrows(ApiException.class, () -> service.adminReport(month));
            assertEquals(400, e.getStatus(), "month=" + month);
            assertEquals("INVALID_PARAM", e.getCode());
        }
        verify(repository, never()).monthlyByUser(at("2026-12-01T00:00:00+08:00"),
                at("2027-01-01T00:00:00+08:00"));
    }
}