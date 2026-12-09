package com.meetingnotes.usage;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** P1-C2 金额口径：ASR /3600、LLM /1e6、金额 = units × 单价（复算误差 &lt; 1e-6 的前提）。 */
class PricingTest {

    @Test
    void asrPerHourIsConvertedToPerSecond() {
        assertEquals(0, new BigDecimal("0.000002777778")
                .compareTo(Pricing.asrUnitPrice(new BigDecimal("0.01"))), "0.01 元/小时 = 0.000002777778 元/秒");
        assertEquals(0, new BigDecimal("0.000230555556")
                .compareTo(Pricing.asrUnitPrice(new BigDecimal("0.83"))), "0.83 元/小时 = 0.000230555556 元/秒");
    }

    @Test
    void llmPerMillionIsConvertedToPerToken() {
        assertEquals(0, new BigDecimal("0.0000003").compareTo(Pricing.llmUnitPrice(new BigDecimal("0.3"))));
        assertEquals(0, new BigDecimal("0.0000012").compareTo(Pricing.llmUnitPrice(new BigDecimal("1.2"))));
    }

    @Test
    void asrAmountIsSecondsTimesPerSecondPrice() {
        BigDecimal amount = Pricing.amount(Pricing.audioSeconds(1800.0),
                Pricing.asrUnitPrice(new BigDecimal("0.01")), BigDecimal.ZERO, BigDecimal.ZERO);
        assertEquals(0, new BigDecimal("0.00500000").compareTo(amount), "1800s × 0.01/h = 0.005 元");
        assertEquals(8, amount.scale(), "金额统一 8 位小数");
    }

    @Test
    void llmAmountSumsPromptAndCompletion() {
        BigDecimal amount = Pricing.amount(BigDecimal.valueOf(1000),
                Pricing.llmUnitPrice(new BigDecimal("0.3")),
                BigDecimal.valueOf(500), Pricing.llmUnitPrice(new BigDecimal("1.2")));
        assertEquals(0, new BigDecimal("0.00090000").compareTo(amount), "1000×0.3/M + 500×1.2/M = 0.0009 元");
    }

    @Test
    void amountRecomputesWithinOneMicroUnit() {
        BigDecimal units = Pricing.audioSeconds(1234.567);
        BigDecimal price = Pricing.asrUnitPrice(new BigDecimal("0.83"));
        BigDecimal amount = Pricing.amount(units, price, BigDecimal.ZERO, BigDecimal.ZERO);
        BigDecimal recomputed = units.multiply(price).setScale(8, java.math.RoundingMode.HALF_UP);
        assertEquals(0, recomputed.compareTo(amount), "判据脚本用库里 units/price 复算必须一致");
    }

    @Test
    void secondsAreRoundedToMillisAndNegativeBecomesZero() {
        assertEquals(0, new BigDecimal("12.346").compareTo(Pricing.audioSeconds(12.3456)));
        assertEquals(0, BigDecimal.ZERO.compareTo(Pricing.audioSeconds(-5)));
        assertEquals(0, BigDecimal.ZERO.compareTo(Pricing.audioSeconds(Double.NaN)));
    }

    @Test
    void missingPriceFailsLoudly() {
        assertThrows(IllegalArgumentException.class, () -> Pricing.asrUnitPrice(null));
        assertThrows(IllegalArgumentException.class, () -> Pricing.llmUnitPrice(null));
    }
}