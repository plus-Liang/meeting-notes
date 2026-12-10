package com.meetingnotes.quota;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * P4-C3：免费额度的「自然月 / 自然日」窗口（**亚洲/上海**，写死；UTC 或服务器时区都不算）。
 *
 * <p>口径（卡片要求）：月转写 120 分钟、日转写 240 分钟、月 Agent 30 次都按 Asia/Shanghai
 * 的自然月/自然日滚动；跨月/跨日必须归零。窗口边界在这里用 Java 计算（卡片允许「或 Java 计算」），
 * 计数仍由 DB 聚合（{@link QuotaRepository#usage}），不做缓存。
 *
 * <p>为什么不用 DB {@code now()}：应用与 DB 时钟可能不同源，且测试需要「时间旅行」钉边界
 * （23:59 vs 00:01、月末）；{@link Clock} 可注入后，窗口边界可被单测逐秒钉死，生产仍用系统时钟。
 * 时区偏移固定 {@code +08:00}（上海自 1991 年起无夏令时；{@link ZonedDateTime#atStartOfDay} 仍能处理极端历史）。
 */
public record QuotaWindow(OffsetDateTime monthStart, OffsetDateTime dayStart) {

    /** 额度窗口时区（写死；可用环境变量覆盖别的口径？本卡不允许——Q4 冻结 Asia/Shanghai）。 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 以给定时钟的「此刻」计算本月 1 日 00:00 与今天 00:00（均为上海本地零点对应的时刻）。 */
    public static QuotaWindow at(Clock clock) {
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(ZONE);
        return new QuotaWindow(startOfDay(now.toLocalDate().withDayOfMonth(1)),
                startOfDay(now.toLocalDate()));
    }

    private static OffsetDateTime startOfDay(LocalDate date) {
        return date.atStartOfDay(ZONE).toOffsetDateTime();
    }
}
