package com.meetingnotes.usage;

/**
 * 单个任务在 worker 管线内累计的用量（一次任务收口时由 {@link UsageMeter#finish()} 产出）。
 *
 * @param asrSeconds      ASR 音频秒数（PASTE/纯文本任务为 0）
 * @param promptTokens    所有 LLM 调用的 prompt tokens 之和
 * @param completionTokens 所有 LLM 调用的 completion tokens 之和
 * @param llmCalls        实际发生的 LLM 调用次数（0 = 一次都没调，如 EXTRACTIVE 兜底/空 Key）
 * @param estimated       true = 至少一段用量是估算的（不精确）
 */
public record UsageSnapshot(double asrSeconds, long promptTokens, long completionTokens,
                            int llmCalls, boolean estimated) {
}