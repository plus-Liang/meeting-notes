package com.meetingnotes.model;

import java.util.List;
import java.util.Map;

/**
 * GET /api/v1/models 响应（P2-C1 契约）。
 *
 * <p>键名遵循 D-041：对外 JSON 一律 snake_case，由全局 Jackson 策略
 * （{@code spring.jackson.property-naming-strategy: SNAKE_CASE}）统一转换，
 * 这里**不写任何逐字段注解**——{@code displayName → display_name}、
 * {@code unavailableReason → unavailable_reason}、{@code asrModel → asr_model}、
 * {@code llmModel → llm_model}。
 *
 * <p>{@code price} 的形状随 kind 变化（asr：{@code per_audio_hour}；llm：{@code in_per_m}/{@code out_per_m}），
 * 用 Map 承载，键名是字面量（Map 键不受全局命名策略影响，所以必须自己写 snake_case）；
 * 金额值一律来自 model_catalog。
 *
 * @param asr     启用中的 ASR 行（按 catalog id 升序）
 * @param llm     启用中的 LLM 行（按 catalog id 升序）
 * @param presets 固定 4 个预设（省钱/均衡/高质量/纯离线）
 */
public record ModelCatalogResponse(List<ModelView> asr, List<ModelView> llm, List<PresetView> presets) {

    /** 目录单项；价格与能力标签原样展示，不在这里做可用性/计费的二次加工。 */
    public record ModelView(
            String provider,
            String model,
            String displayName,
            String kind,
            String currency,
            Map<String, Object> price,
            Map<String, Object> capabilities,
            boolean available,
            String unavailableReason) {
    }

    /**
     * 预设项：{@code asrModel}/{@code llmModel} 是 {@code provider/model} 标识（对外键名为
     * {@code asr_model}/{@code llm_model}），{@code llmModel=null} 表示纯离线（抽取式，不产生 LLM 费用）。
     */
    public record PresetView(
            String id,
            String name,
            String asrModel,
            String llmModel,
            boolean available,
            String unavailableReason) {
    }
}
