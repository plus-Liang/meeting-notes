package com.meetingnotes.usage;

/**
 * 单个任务在 worker 管线内累计的用量（一次任务收口时由 {@link UsageMeter#finish()} 产出）。
 *
 * @param asrSeconds      ASR 音频秒数（PASTE/纯文本任务为 0）
 * @param promptTokens    所有 LLM 调用的 prompt tokens 之和
 * @param completionTokens 所有 LLM 调用的 completion tokens 之和
 * @param llmCalls        实际发生的 LLM 调用次数（0 = 一次都没调，如纯离线/无 Key）
 * @param estimated       true = 至少一段用量是估算的（不精确）
 * @param llmModel        P2-C3：实际产出响应的模型名（如 deepseek-v4-pro / deepseek-flash）；
 *                        调用全部失败时退化为最后一次尝试的模型名；一次没调为 null。
 *                        账单按这个值取 catalog 单价（降级后按 flash 计价，不按任务快照）。
 * @param userFunded      P4-C3b：本任务的 LLM 调用是否用了**用户自带 Key**（true → usage_record
 *                        的 llm 行 {@code funded_by='user'}，金额照记但不计入平台成本/预算）。
 */
public record UsageSnapshot(double asrSeconds, long promptTokens, long completionTokens,
                            int llmCalls, boolean estimated, String llmModel, boolean userFunded) {

    /** P2-C3 旧口径兼容构造（未记录实际模型 → UsageRecorder 回退配置值；平台出资）。 */
    public UsageSnapshot(double asrSeconds, long promptTokens, long completionTokens,
                         int llmCalls, boolean estimated) {
        this(asrSeconds, promptTokens, completionTokens, llmCalls, estimated, null, false);
    }

    /** P2-C3 六参兼容构造（带实际模型但未声明 BYOK → 平台出资）。 */
    public UsageSnapshot(double asrSeconds, long promptTokens, long completionTokens,
                         int llmCalls, boolean estimated, String llmModel) {
        this(asrSeconds, promptTokens, completionTokens, llmCalls, estimated, llmModel, false);
    }
}
