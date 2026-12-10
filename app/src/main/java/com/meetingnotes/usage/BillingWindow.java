package com.meetingnotes.usage;

import com.meetingnotes.common.ApiException;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.regex.Pattern;

/**
 * P4-C4：账单/成本看板的**自然月窗口**（Asia/Shanghai，写死，与 P4-C3 的 {@code QuotaWindow} 同时区口径）。
 *
 * <p>窗口是**左闭右开**区间 {@code [start, end)}：
 * <ul>
 *   <li>{@code start} = 当月 1 日 00:00:00（上海本地零点）；</li>
 *   <li>{@code end} = 次月 1 日 00:00:00——月末最后一秒计入本月，次月第一秒不计入。</li>
 * </ul>
 * 用区间比较而不用 {@code >= start} 单边条件，是为了让「当月」与「下月」在 SQL 里互斥，
 * 避免依赖调用方约定（跨月边界的单测直接钉 23:59:59 与 00:00:00）。
 *
 * <p>为什么不用 DB {@code now()}：应用与 DB 时钟可能不同源；且测试需要把「此刻」钉在
 * 月末/月初来验证默认月份。生产由 {@link #current(Clock)} 取系统时钟（Asia/Shanghai）。
 */
public record BillingWindow(YearMonth month, OffsetDateTime start, OffsetDateTime end) {

    /** 账单口径时区（与 QuotaWindow.ZONE 同源；Q4 冻结 Asia/Shanghai）。 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 显式月份参数格式：YYYY-MM（00 月与 13 月一律拒绝，不做「宽松解析」）。 */
    private static final Pattern MONTH_PATTERN = Pattern.compile("^\\d{4}-(0[1-9]|1[0-2])$");

    /** 以给定时钟的「此刻」所在自然月。 */
    public static BillingWindow current(Clock clock) {
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(ZONE);
        return of(YearMonth.from(now));
    }

    /** 指定自然月（YearMonth 已保证 1–12 月）。 */
    public static BillingWindow of(YearMonth month) {
        return new BillingWindow(month,
                month.atDay(1).atStartOfDay(ZONE).toOffsetDateTime(),
                month.plusMonths(1).atDay(1).atStartOfDay(ZONE).toOffsetDateTime());
    }

    /**
     * 解析可选的 {@code month=YYYY-MM}：空白 → 当前月；格式/月份非法 → 400 {@code INVALID_PARAM}。
     * 只接受严格 {@code YYYY-MM}（不接受 2026-7、2026-07-01、+08:00 等变体），保证响应里的
     * {@code month} 与查询窗口一一对应，前端月份选择器回读不会漂移。
     */
    public static BillingWindow parse(String rawMonth, Clock clock) {
        if (rawMonth == null || rawMonth.isBlank()) {
            return current(clock);
        }
        String trimmed = rawMonth.trim();
        if (!MONTH_PATTERN.matcher(trimmed).matches()) {
            throw new ApiException(400, "INVALID_PARAM", "month 必须为 YYYY-MM（例如 2026-12）");
        }
        return of(YearMonth.parse(trimmed));
    }

    /** 对外月份标签：{@code YYYY-MM}（YearMonth#toString 即该格式）。 */
    public String label() {
        return month.toString();
    }
}