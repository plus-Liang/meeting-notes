package com.meetingnotes.model;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 金额口径（P2-C1 展示层）：一律 8 位小数，与 {@code usage.Pricing} 的金额精度一致
 * （那边是包级常量、不可跨包引用，故这里集中一份并注明同源）。
 *
 * <p>为什么不直接用 {@code BigDecimal.ZERO.setScale(8)}：零值/极小值的 toString 会走科学计数法
 * （{@code 0E-8}、{@code 1E-8}），对外 JSON 看起来像 bug；{@link MoneySerializer} 用
 * {@link #round(BigDecimal)} 后按纯定点输出。
 */
public final class Money {

    /** 金额小数位：与 usage_record.amount_cny 的精度口径一致。 */
    static final int SCALE = 8;

    private Money() {
    }

    /** 四舍五入到 8 位；null 视为 0。 */
    public static BigDecimal round(BigDecimal value) {
        BigDecimal safe = value == null ? BigDecimal.ZERO : value;
        return safe.setScale(SCALE, RoundingMode.HALF_UP);
    }
}
