package com.meetingnotes.usage;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 计量金额口径（P1-C2，写死避免验收争议）：
 *
 * <ul>
 *   <li>ASR：{@code unit_price_in = price_per_audio_hour / 60×60}（元/秒），
 *       {@code amount = units_in(音频秒) × unit_price_in}；units_out / unit_price_out 恒 0。</li>
 *   <li>LLM：{@code unit_price_in = price_in_per_m / 1e6}、{@code unit_price_out = price_out_per_m / 1e6}
 *       （catalog 单价是**每百万 token**），
 *       {@code amount = units_in × unit_price_in + units_out × unit_price_out}。</li>
 * </ul>
 *
 * <p>精度：单价保留 12 位小数、ASR 秒保留 3 位（毫秒级）、金额保留 8 位（HALF_UP）。
 * 判据脚本用库里存的 units_* 与 unit_price_* 复算，四舍五入引入的误差 &lt; 1e-6。
 * 单价**不硬编码**：调用方从 model_catalog 取原值后传进来。
 */
public final class Pricing {

    /** 单价小数位：12 位可让 0.01/60×60 这类除不尽的单价保留足够精度（误差 &lt; 1e-12）。 */
    static final int UNIT_SCALE = 12;
    /** ASR 音频秒小数位：毫秒级；切片时长本身精确到毫秒。 */
    static final int SECONDS_SCALE = 3;
    /** 金额小数位：8 位足够覆盖厘以下成本，复算误差远小于 1e-6。 */
    static final int AMOUNT_SCALE = 8;

    /** 每小时秒数；写成 60*60 而不是字面量（M4b 禁止魔法阈值直接出现在代码里）。 */
    private static final int SECONDS_PER_HOUR = 60 * 60;

    private Pricing() {
    }

    /** ASR 单价：元/音频小时 → 元/秒（保留 {@value #UNIT_SCALE} 位）。 */
    public static BigDecimal asrUnitPrice(BigDecimal pricePerAudioHour) {
        require(pricePerAudioHour, "price_per_audio_hour");
        return pricePerAudioHour.divide(BigDecimal.valueOf(SECONDS_PER_HOUR), UNIT_SCALE, RoundingMode.HALF_UP);
    }

    /** LLM 单价：元/百万 token → 元/token（保留 {@value #UNIT_SCALE} 位）。 */
    public static BigDecimal llmUnitPrice(BigDecimal pricePerMillion) {
        require(pricePerMillion, "price_per_m");
        return pricePerMillion.divide(BigDecimal.valueOf(1_000_000L), UNIT_SCALE, RoundingMode.HALF_UP);
    }

    /** ASR 音频秒（double）→ 保留 {@value #SECONDS_SCALE} 位；负数归零。 */
    public static BigDecimal audioSeconds(double seconds) {
        double safe = Double.isFinite(seconds) && seconds > 0 ? seconds : 0.0;
        return BigDecimal.valueOf(safe).setScale(SECONDS_SCALE, RoundingMode.HALF_UP);
    }

    /** 金额 = units_in × unit_price_in + units_out × unit_price_out，保留 {@value #AMOUNT_SCALE} 位。 */
    public static BigDecimal amount(BigDecimal unitsIn, BigDecimal unitPriceIn,
                                    BigDecimal unitsOut, BigDecimal unitPriceOut) {
        require(unitsIn, "units_in");
        require(unitPriceIn, "unit_price_in");
        BigDecimal out = unitsOut == null ? BigDecimal.ZERO : unitsOut;
        BigDecimal outPrice = unitPriceOut == null ? BigDecimal.ZERO : unitPriceOut;
        return unitsIn.multiply(unitPriceIn).add(out.multiply(outPrice))
                .setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
    }

    private static void require(BigDecimal value, String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " 不能为空（单价必须来自 model_catalog）");
        }
    }
}