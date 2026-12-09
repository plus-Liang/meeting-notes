package com.meetingnotes.model;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.math.BigDecimal;

/**
 * POST /api/v1/models/estimate 响应（P2-C1 契约）。
 *
 * <p>键名遵循 D-041：对外 JSON 一律 snake_case（{@code asr_cny / llm_cny / total_cny /
 * estimated / assumption / asr_model / llm_model}），由全局 Jackson 策略统一转换，这里不写逐字段注解。
 *
 * <p>金额一律 8 位小数（与 {@code usage.Pricing} 的金额精度一致），单位元；
 * {@code estimated} 恒为 true——预估永远只是估算，不冒充账单。
 * {@code assumption} 是写死的口径说明，供前端/排障复算。
 * 金额用 {@link MoneySerializer} 保证 0 与极小值也按 {@code 0.00000000} 这种定点输出。
 *
 * @param asrModel 实际参与计算的 ASR 标识（{@code provider/model}，缺省已解析成具体行）
 * @param llmModel 实际参与计算的 LLM 标识；{@code null} = 纯离线（抽取式）
 */
public record EstimateResponse(
        @JsonSerialize(using = MoneySerializer.class) BigDecimal asrCny,
        @JsonSerialize(using = MoneySerializer.class) BigDecimal llmCny,
        @JsonSerialize(using = MoneySerializer.class) BigDecimal totalCny,
        boolean estimated,
        String assumption,
        String asrModel,
        String llmModel) {
}
