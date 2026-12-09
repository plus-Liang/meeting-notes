package com.meetingnotes.usage;

import java.math.BigDecimal;

/**
 * model_catalog 的一行（只带计量需要的列）。单价字段按其 kind 可能为 null：
 * asr 行只有 price_per_audio_hour，llm 行只有 price_in_per_m / price_out_per_m。
 */
public record CatalogRow(long id, String provider, String model, String kind,
                         BigDecimal pricePerAudioHour, BigDecimal priceInPerM, BigDecimal priceOutPerM) {

    public boolean hasAsrPrice() {
        return pricePerAudioHour != null;
    }

    public boolean hasLlmPrice() {
        return priceInPerM != null && priceOutPerM != null;
    }
}