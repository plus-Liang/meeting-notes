package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * POST /api/v1/tasks（application/json）请求体（T3.7）：PASTE 文本 + 可选模板（T3.9）
 * + 可选任务级模型选型（P2-C2）。
 *
 * <p>校验（trim 后 1..100_000 字符、template 合法值）在 TextTaskService/TemplateResolver 做，controller 保持薄。
 *
 * <p>P2-C2 选型三选一：{@code preset}，或显式 {@code asr_model}/{@code llm_model}，或都不传（默认配置）。
 * {@code llm_model} 用 {@link JsonNode} 承载，是为了**区分「字段缺省」与「显式 null」**：
 * 缺省（null 节点）= 用当前配置；{@code "llm_model": null} / {@code ""} = 纯离线（抽取式）。
 * {@code asr_model} 为空串按「没传」处理（回退默认 ASR）。
 */
public record PasteRequest(String text, String template, String language,
                           String asrModel, JsonNode llmModel, String preset) { /* T4.99：末尾只增 */
}