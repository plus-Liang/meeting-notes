package com.meetingnotes.model;

import java.math.BigDecimal;
import java.util.Map;

/**
 * model_catalog 的一行（P2-C1 展示口径：带 currency 与 capabilities）。
 *
 * <p>与 P1-C2 计量口径的 {@code usage.CatalogRow} 分开：那边只要「计费用得上的四列」，
 * 这边要「模型栏展示用得上的全部列」；两者读同一张表，但**单价都只来自表**，不在代码里写死。
 *
 * <p>单价列按 kind 语义可空（V20 的 CHECK 已约束：asr 必有 price_per_audio_hour，
 * llm 必有 price_in_per_m / price_out_per_m），本 record 按表原样承载，不在这里补默认值。
 *
 * @param pricePerAudioHour 元 / 音频小时（asr 行）
 * @param priceInPerM       元 / 百万 token（llm 行，输入）
 * @param priceOutPerM      元 / 百万 token（llm 行，输出）
 * @param capabilities      JSONB 原样转成的标签集合（只用于展示，不参与计费判断）
 */
public record ModelRow(long id, String provider, String model, String kind,
                       BigDecimal pricePerAudioHour, BigDecimal priceInPerM, BigDecimal priceOutPerM,
                       String currency, Map<String, Object> capabilities) {

    /** V20 CHECK 允许的两种本轮注册类型（embed 本轮不注册）。 */
    public static final String KIND_ASR = "asr";
    public static final String KIND_LLM = "llm";
    /** 本地模型 provider：恒可用（不依赖任何平台 Key）。 */
    public static final String PROVIDER_LOCAL = "local";

    /** 对外模型标识：{@code provider/model}（预设与预估响应都用这个口径）。 */
    public String selector() {
        return provider + "/" + model;
    }
}
