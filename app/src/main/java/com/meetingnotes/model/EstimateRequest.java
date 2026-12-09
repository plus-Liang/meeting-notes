package com.meetingnotes.model;

/**
 * POST /api/v1/models/estimate 请求体（P2-C1 契约）。
 *
 * <p>键名遵循 D-041：对外 JSON 一律 snake_case（{@code asr_model} / {@code llm_model} /
 * {@code audio_seconds} / {@code chars}），由全局 Jackson 命名策略统一转换，这里不写逐字段注解。
 *
 * <p>缺省语义（写死，避免和 P2-C2 的「默认模型」混淆）：
 * <ul>
 *   <li>{@code asr_model} 空 → 用目录缺省 ASR（本地行）；</li>
 *   <li>{@code llm_model} 空 → **纯离线**（抽取式，LLM 费用为 0，响应 llm_model=null）。
 *       这与 offline 预设的 {@code llmModel=null} 一致；不会偷偷回退到某个需要 Key 的默认 LLM，
 *       否则空 Key 环境或纯离线任务的预估会凭空产生 LLM 费用；</li>
 *   <li>{@code audio_seconds} / {@code chars} 空 → 按 0 计。</li>
 * </ul>
 */
public record EstimateRequest(
        String asrModel,
        String llmModel,
        Double audioSeconds,
        Long chars) {
}
