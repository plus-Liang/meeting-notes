package com.meetingnotes.task;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import com.meetingnotes.quota.QuotaGuard;

import java.sql.Date;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * T4.1 设置页数据源：QuotaService.currentUsage 与 consume 的 CURRENT_DATE 口径一致
 * （无行 = 今日未消费 → 0/0）。
 */
@ExtendWith(MockitoExtension.class)
class QuotaServiceTest {

    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private TransactionTemplate tx;
    /** P4-C3：免费额度/预算预检（五参 consume 才用；四参旧路径不碰它）。 */
    @Mock
    private QuotaGuard quotaGuard;

    @org.junit.jupiter.api.BeforeEach
    void stubTx() {
        // 单事务包装在单测里直接执行回调（真回滚语义由隔离栈 A4/A7 验）
        org.mockito.Mockito.lenient().when(tx.execute(any()))
                .thenAnswer(inv -> ((TransactionCallback<?>) inv.getArgument(0)).doInTransaction(null));
    }

    private static java.sql.ResultSet row(long userId, int durationSec, Date day) throws Exception {
        java.sql.ResultSet rs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        when(rs.next()).thenReturn(true);
        when(rs.getLong(1)).thenReturn(userId);
        when(rs.getInt(2)).thenReturn(durationSec);
        org.mockito.Mockito.lenient().when(rs.getDate(3)).thenReturn(day); // consumeForTask 不读 day
        return rs;
    }

    @Test
    void currentUsageReturnsTodayRowValues() {
        when(jdbc.query(contains("FROM quota WHERE user_id"),
                ArgumentMatchers.<ResultSetExtractor<QuotaService.Usage>>any(), eq(1L)))
                .thenReturn(new QuotaService.Usage(65, 10));
        QuotaService service = new QuotaService(jdbc, 120, 50, tx);

        QuotaService.Usage usage = service.currentUsage(1L);

        assertEquals(65, usage.usedMinutes());
        assertEquals(10, usage.usedTasks());
        assertEquals(120, service.minutesPerDay());
        assertEquals(50, service.tasksPerDay());
    }

    @Test
    void noRowTodayMeansZeroUsage() throws Exception {
        // 真正走 extractor 的空结果集分支（mock jdbc 直返 null 会绕过 "无行 → 0/0" 的兜底代码）
        java.sql.ResultSet emptyRs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        when(emptyRs.next()).thenReturn(false);
        when(jdbc.query(contains("FROM quota WHERE user_id"),
                ArgumentMatchers.<ResultSetExtractor<QuotaService.Usage>>any(), eq(1L)))
                .thenAnswer(inv -> ((ResultSetExtractor<QuotaService.Usage>) inv.getArgument(1)).extractData(emptyRs));
        QuotaService service = new QuotaService(jdbc, 120, 50, tx);

        QuotaService.Usage usage = service.currentUsage(1L);

        assertEquals(0, usage.usedMinutes(), "今日未消费 → 0（不许把昨天的算进来）");
        assertEquals(0, usage.usedTasks());
    }

    /* ---- T4.87 C2/C8：失败退还（幂等 / clamp / PASTE / 跨天） ---- */

    @Test
    void refundSecondCallReturnsFalseAndDoesNotDeductTwice() throws Exception {
        when(jdbc.query(contains("UPDATE task SET quota_refunded = TRUE"),
                ArgumentMatchers.<ResultSetExtractor<Object>>any(), eq(7L)))
                .thenAnswer(inv -> ((ResultSetExtractor<Object>) inv.getArgument(1))
                        .extractData(row(1L, 120, Date.valueOf(LocalDate.now()))))
                .thenReturn(null); // 第二次翻转 0 行 → 已退过
        QuotaService service = new QuotaService(jdbc, 120, 50, tx);

        assertEquals(true, service.refundForTask(7L));
        assertEquals(false, service.refundForTask(7L), "已退过 → false（幂等，不抛）");
        verify(jdbc, times(1)).update(contains("GREATEST(0, used_minutes - ?)"),
                eq(2), eq(1L), any(Date.class));
    }

    @Test
    void refundUsesGreatestClampAndCeilMinutes() throws Exception {
        when(jdbc.query(contains("UPDATE task SET quota_refunded = TRUE"),
                ArgumentMatchers.<ResultSetExtractor<Object>>any(), eq(7L)))
                .thenAnswer(inv -> ((ResultSetExtractor<Object>) inv.getArgument(1))
                        .extractData(row(1L, 120, Date.valueOf(LocalDate.now()))));
        QuotaService service = new QuotaService(jdbc, 120, 50, tx);

        assertEquals(true, service.refundForTask(7L));
        // 120s → ceil=2 分钟；SQL 用 GREATEST(0,…) 保证不为负（真 clamp 由隔离栈 A2/A7 验）
        verify(jdbc).update(contains("GREATEST(0, used_minutes - ?)"), eq(2), eq(1L), any(Date.class));
    }

    @Test
    void refundPasteZeroMinutesFlipsFlagButNeverTouchesQuota() throws Exception {
        when(jdbc.query(contains("UPDATE task SET quota_refunded = TRUE"),
                ArgumentMatchers.<ResultSetExtractor<Object>>any(), eq(7L)))
                .thenAnswer(inv -> ((ResultSetExtractor<Object>) inv.getArgument(1))
                        .extractData(row(1L, 0, Date.valueOf(LocalDate.now()))));
        QuotaService service = new QuotaService(jdbc, 120, 50, tx);

        assertEquals(true, service.refundForTask(7L), "PASTE 0 分钟仍翻转 quota_refunded");
        verify(jdbc, never()).update(contains("UPDATE quota"), any(), any(), any());
    }

    @Test
    void refundLandsOnCreationDayNotToday() throws Exception {
        Date yesterday = Date.valueOf(LocalDate.now().minusDays(1));
        when(jdbc.query(contains("UPDATE task SET quota_refunded = TRUE"),
                ArgumentMatchers.<ResultSetExtractor<Object>>any(), eq(7L)))
                .thenAnswer(inv -> ((ResultSetExtractor<Object>) inv.getArgument(1))
                        .extractData(row(1L, 120, yesterday)));
        QuotaService service = new QuotaService(jdbc, 120, 50, tx);

        service.refundForTask(7L);
        verify(jdbc).update(contains("WHERE user_id = ? AND day = ?"), eq(2), eq(1L), eq(yesterday));
    }

    @Test
    void consumeForTaskReadsTaskAndConsumesCeilMinutes() throws Exception {
        when(jdbc.query(contains("SELECT user_id, duration_sec FROM task"),
                ArgumentMatchers.<ResultSetExtractor<Object>>any(), eq(7L)))
                .thenAnswer(inv -> ((ResultSetExtractor<Object>) inv.getArgument(1))
                        .extractData(row(1L, 120, null)));
        java.sql.ResultSet qrs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        when(qrs.next()).thenReturn(true);
        when(qrs.getLong(1)).thenReturn(2L);
        when(qrs.getLong(2)).thenReturn(1L);
        when(jdbc.query(contains("INSERT INTO quota"),
                ArgumentMatchers.<ResultSetExtractor<Object>>any(), eq(1L), eq(2), eq(2), eq(120L), eq(50L)))
                .thenAnswer(inv -> ((ResultSetExtractor<Object>) inv.getArgument(1)).extractData(qrs));
        QuotaService service = new QuotaService(jdbc, 120, 50, tx);

        service.consumeForTask(7L);
        verify(jdbc).query(contains("INSERT INTO quota"),
                ArgumentMatchers.<ResultSetExtractor<Object>>any(), eq(1L), eq(2), eq(2), eq(120L), eq(50L));
    }

    /* ---- T4.115/C7：配额「不限」（配置 <=0；分钟/任务独立） ---- */

    /** minutesPerDay=0 = 不限分钟：任意时长放行；SQL 守卫传 Long.MAX_VALUE（整数比较，不用 null）。 */
    @Test
    void unlimitedMinutesAllowsAnyDuration() throws Exception {
        java.sql.ResultSet qrs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        when(qrs.next()).thenReturn(true);
        when(qrs.getLong(1)).thenReturn(999999L);
        when(qrs.getLong(2)).thenReturn(1L);
        when(jdbc.query(contains("INSERT INTO quota"),
                ArgumentMatchers.<ResultSetExtractor<Object>>any(),
                eq(1L), eq(600), eq(600), eq(Long.MAX_VALUE), eq(50L)))
                .thenAnswer(inv -> ((ResultSetExtractor<Object>) inv.getArgument(1)).extractData(qrs));
        QuotaService service = new QuotaService(jdbc, 0, 50, tx);

        long[] used = service.consume(1L, 600); // 600 分钟远超任何限量；不限时放行

        assertEquals(999999L, used[0]);
        assertTrue(service.unlimitedMinutes());
        assertFalse(service.unlimitedTasks());
    }

    /** tasksPerDay=0 = 不限任务数：分钟守卫仍按限量（120）生效，任务守卫传 Long.MAX_VALUE。 */
    @Test
    void unlimitedTasksAllowsAnyCount() throws Exception {
        java.sql.ResultSet qrs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        when(qrs.next()).thenReturn(true);
        when(qrs.getLong(1)).thenReturn(5L);
        when(qrs.getLong(2)).thenReturn(9999L);
        when(jdbc.query(contains("INSERT INTO quota"),
                ArgumentMatchers.<ResultSetExtractor<Object>>any(),
                eq(1L), eq(2), eq(2), eq(120L), eq(Long.MAX_VALUE)))
                .thenAnswer(inv -> ((ResultSetExtractor<Object>) inv.getArgument(1)).extractData(qrs));
        QuotaService service = new QuotaService(jdbc, 120, 0, tx);

        long[] used = service.consume(1L, 2);

        assertEquals(9999L, used[1]);
        assertFalse(service.unlimitedMinutes());
        assertTrue(service.unlimitedTasks());
    }

    /** 两者都为 0：全放行，两个守卫位都是 MAX_VALUE。 */
    @Test
    void bothUnlimitedPassEverything() throws Exception {
        java.sql.ResultSet qrs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        when(qrs.next()).thenReturn(true);
        when(qrs.getLong(1)).thenReturn(100000L);
        when(qrs.getLong(2)).thenReturn(9999L);
        when(jdbc.query(contains("INSERT INTO quota"),
                ArgumentMatchers.<ResultSetExtractor<Object>>any(),
                eq(1L), eq(240), eq(240), eq(Long.MAX_VALUE), eq(Long.MAX_VALUE)))
                .thenAnswer(inv -> ((ResultSetExtractor<Object>) inv.getArgument(1)).extractData(qrs));
        QuotaService service = new QuotaService(jdbc, 0, 0, tx);

        long[] used = service.consume(1L, 240); // 4 小时长会议 + 任意次数

        assertEquals(100000L, used[0]);
        assertEquals(9999L, used[1]);
        assertTrue(service.unlimitedMinutes() && service.unlimitedTasks());
    }

    /** T4.117/C1：yml 默认值必须是 0（= 不限，自托管口径）——直接读 classpath 文件断言，防默认值回退。 */
    @Test
    void ymlDefaultsQuotaToUnlimited() throws Exception {
        String yml = new String(new org.springframework.core.io.ClassPathResource("application.yml")
                .getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(yml.contains("${QUOTA_MINUTES_PER_DAY:0}"), "minutes 默认必须 0=不限");
        assertTrue(yml.contains("${QUOTA_TASKS_PER_DAY:0}"), "tasks 默认必须 0=不限");
        assertFalse(yml.contains("${QUOTA_MINUTES_PER_DAY:" + "120}"), "旧默认 120 必须消失");
        assertFalse(yml.contains("${QUOTA_TASKS_PER_DAY:" + "50}"), "旧默认 50 必须消失");
    }

    /** 限量时行为不变：超分钟前置判断仍 429 QUOTA_EXCEEDED，且不碰 SQL（不假成功）。 */
    @Test
    void limitedQuotaStillBlocksAndNeverTouchesSql() {
        QuotaService service = new QuotaService(jdbc, 10, 50, tx);

        com.meetingnotes.common.ApiException e = org.junit.jupiter.api.Assertions.assertThrows(
                com.meetingnotes.common.ApiException.class, () -> service.consume(1L, 11));

        org.junit.jupiter.api.Assertions.assertEquals(429, e.getStatus());
        org.junit.jupiter.api.Assertions.assertEquals("QUOTA_EXCEEDED", e.getCode());
        org.mockito.Mockito.verifyNoInteractions(jdbc); // 前置判断拦截，不落库
    }

    /* ---- P4-C3：免费额度/预算预检接在既有日配额消费之前 ---- */

    /** 预检拒绝（429 ASR_QUOTA_EXCEEDED）时不得再碰旧配额 SQL：先拦后扣，不留半套账。 */
    @Test
    void p4c3PrecheckRejectsBeforeLegacyQuotaSql() {
        com.meetingnotes.common.ApiException rejected =
                new com.meetingnotes.common.ApiException(429, "ASR_QUOTA_EXCEEDED", "本月转写已用 120/120 分钟");
        org.mockito.Mockito.doThrow(rejected).when(quotaGuard)
                .checkBeforeSubmit(eq(1L), eq(true), eq(120L), eq(0L), any());
        QuotaService service = new QuotaService(jdbc, 120, 50, tx, quotaGuard);

        com.meetingnotes.common.ApiException e = org.junit.jupiter.api.Assertions.assertThrows(
                com.meetingnotes.common.ApiException.class, () -> service.consume(1L, 2, 120, 0, null));

        org.junit.jupiter.api.Assertions.assertEquals("ASR_QUOTA_EXCEEDED", e.getCode());
        org.mockito.Mockito.verifyNoInteractions(jdbc);
    }

    /** PASTE（minutes=0）传给预检的是 textChars 且 asrTask=false；预检放行后仍走旧配额消费（+1 任务）。 */
    @Test
    void p4c3PrecheckSeesPasteAsTextTaskAndLegacyInsertRuns() throws Exception {
        java.sql.ResultSet qrs = org.mockito.Mockito.mock(java.sql.ResultSet.class);
        when(qrs.next()).thenReturn(true);
        when(qrs.getLong(1)).thenReturn(0L);
        when(qrs.getLong(2)).thenReturn(1L);
        when(jdbc.query(contains("INSERT INTO quota"),
                ArgumentMatchers.<ResultSetExtractor<Object>>any(), eq(1L), eq(0), eq(0), eq(120L), eq(50L)))
                .thenAnswer(inv -> ((ResultSetExtractor<Object>) inv.getArgument(1)).extractData(qrs));
        QuotaService service = new QuotaService(jdbc, 120, 50, tx, quotaGuard);

        service.consume(1L, 0, 0, 123, null);

        verify(quotaGuard).checkBeforeSubmit(1L, false, 0, 123, null);
    }
}
