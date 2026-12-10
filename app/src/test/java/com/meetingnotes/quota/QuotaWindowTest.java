package com.meetingnotes.quota;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4-C3：窗口边界（Asia/Shanghai 自然月/自然日）。用固定时钟钉住 23:59 / 00:01 / 月末，
 * 不依赖真实时间、不 sleep。
 */
class QuotaWindowTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static Clock clockAt(String localIso) {
        return Clock.fixed(OffsetDateTime.parse(localIso).toInstant(), ZONE);
    }

    @Test
    void dayStartsAtLocalMidnightNotUtcMidnight() {
        // 上海 2026-04-01 00:01 = UTC 2026-03-31 16:01；日窗口必须从上海 00:00（UTC 前一日 16:00）起
        QuotaWindow window = QuotaWindow.at(clockAt("2026-04-01T00:01:00+08:00"));

        assertEquals(OffsetDateTime.parse("2026-04-01T00:00:00+08:00"), window.dayStart());
        assertEquals(Instant.parse("2026-03-31T16:00:00Z"), window.dayStart().toInstant());
        assertEquals(OffsetDateTime.parse("2026-04-01T00:00:00+08:00"), window.monthStart());
    }

    @Test
    void lastMinuteOfDayStillInSameDayWindow() {
        QuotaWindow window = QuotaWindow.at(clockAt("2026-03-31T23:59:59+08:00"));

        assertEquals(OffsetDateTime.parse("2026-03-31T00:00:00+08:00"), window.dayStart());
        assertEquals(OffsetDateTime.parse("2026-03-01T00:00:00+08:00"), window.monthStart());
    }

    @Test
    void firstMinuteOfNextMonthRollsBothWindows() {
        QuotaWindow march = QuotaWindow.at(clockAt("2026-03-31T23:59:59+08:00"));
        QuotaWindow april = QuotaWindow.at(clockAt("2026-04-01T00:01:00+08:00"));

        assertEquals(OffsetDateTime.parse("2026-04-01T00:00:00+08:00"), april.monthStart());
        assertNotEquals(march.monthStart(), april.monthStart(), "跨月后月初必须滚动");
        assertTrue(april.monthStart().isAfter(march.monthStart()));
    }

    @Test
    void yearBoundaryRollsMonthAndDay() {
        QuotaWindow window = QuotaWindow.at(clockAt("2027-01-01T00:00:30+08:00"));

        assertEquals(OffsetDateTime.parse("2027-01-01T00:00:00+08:00"), window.monthStart());
        assertEquals(OffsetDateTime.parse("2027-01-01T00:00:00+08:00"), window.dayStart());
    }

    @Test
    void clockInUtcIsConvertedToShanghai() {
        // 时钟给 UTC：2026-03-31T16:01Z 已是上海 04-01 00:01 → 窗口必须按上海翻月
        Clock utc = Clock.fixed(Instant.parse("2026-03-31T16:01:00Z"), ZoneId.of("UTC"));

        QuotaWindow window = QuotaWindow.at(utc);

        assertEquals(OffsetDateTime.parse("2026-04-01T00:00:00+08:00"), window.monthStart());
        assertEquals(ZonedDateTime.now(utc).withZoneSameInstant(ZONE).getDayOfMonth(), 1);
    }
}
