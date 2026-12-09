package com.meetingnotes.web;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * 链接导入请求体：{"url":"https://...", "use_byof":true}（T4.32a/T4.32b）。
 *
 * <p>T4.32a：url 必填（音/视频直链）；T4.32b 增可选 {@code use_byof}（默认 false，
 * 既有请求体不含该键 → 语义不变）。网页链接（text/html）无 BYOF → 400 NOT_DIRECT_MEDIA。
 *
 * <p>P2-C2：可选任务级模型选型 {@code asr_model}/{@code llm_model}/{@code preset}（三选一），
 * 语义与 PASTE 完全一致：{@code llm_model} 缺省 = 默认配置，显式 null/空串 = 纯离线。
 */
public record LinkRequest(String url, @JsonProperty("use_byof") Boolean useByof, String language,
                          String asrModel, JsonNode llmModel, String preset) { /* T4.99：末尾只增 */

    /** use_byof 归一化：null/缺省 = false（T4.32a 既有语义不变）。 */
    public boolean useByofRequested() {
        return Boolean.TRUE.equals(useByof);
    }
}