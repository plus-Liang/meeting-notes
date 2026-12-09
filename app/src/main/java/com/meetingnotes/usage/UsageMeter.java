package com.meetingnotes.usage;

import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;

/**
 * 任务级计量的**线程内累加器**（P1-C2）。worker 在任务开始时 {@link #begin(long)}，
 * StructuringService / TranscriptPunctuator 在每次 LLM 调用后 {@link #recordLlm}；
 * 收口时 {@link #finish()} 取快照并清空。没有 begin 的线程（如重跑接口、单测直接调 service）
 * 一律无操作——计量只发生在 worker 任务链路，不污染其它调用方。
 *
 * <p>失败/降级路径也记：调用抛异常时 {@link #recordLlmEstimated} 按字符估算 prompt；
 * 返回 length/空 content 的调用虽然是失败分支，但 token 已被真实消耗，按真实 usage 记。
 * 一次任务多次 LLM 调用合并为一条行（P1 允许），estimated = 任一段是估算即为 true。
 */
public final class UsageMeter {

    private static final ThreadLocal<Session> CURRENT = new ThreadLocal<>();

    private UsageMeter() {
    }

    /** 开启任务计量；重复 begin 会丢弃上一段（worker 单线程串行，属于防御性覆盖）。 */
    public static void begin(long taskId) {
        CURRENT.set(new Session(taskId));
    }

    /** 当前线程是否有任务计量上下文。 */
    public static boolean active() {
        return CURRENT.get() != null;
    }

    /** 记录 ASR 实际音频秒数（PASTE 任务不调用，快照里保持 0）。 */
    public static void asrAudioSeconds(double seconds) {
        Session session = CURRENT.get();
        if (session != null && Double.isFinite(seconds) && seconds > 0) {
            session.asrSeconds = seconds;
        }
    }

    /** 记录一次 LLM 调用：优先用响应里的真实 usage；缺失时按字符估算并标 estimated。 */
    public static void recordLlm(String promptText, ChatResponse response) {
        if (CURRENT.get() == null) {
            return;
        }
        String completionText = contentOf(response);
        Integer promptTokens = null;
        Integer completionTokens = null;
        try {
            Usage usage = response == null || response.getMetadata() == null
                    ? null : response.getMetadata().getUsage();
            if (usage != null) {
                promptTokens = usage.getPromptTokens();
                completionTokens = usage.getCompletionTokens();
            }
        } catch (RuntimeException ignored) {
            // 某些实现会在无 usage 时抛异常；按“取不到真实 usage”处理，走估算分支
        }
        record(promptText, completionText, promptTokens, completionTokens);
    }

    /** 记录一次没拿到响应的 LLM 调用（401/超时/连接失败）：按字符估算 prompt，completion 记 0。 */
    public static void recordLlmEstimated(String promptText, String completionText) {
        if (CURRENT.get() == null) {
            return;
        }
        record(promptText, completionText, null, null);
    }

    /** 取快照并清空；没有 begin 时返回 null（worker 据此跳过写库）。 */
    public static UsageSnapshot finish() {
        Session session = CURRENT.get();
        CURRENT.remove();
        return session == null ? null : session.snapshot();
    }

    /** 清理上下文（异常路径；幂等）。 */
    public static void clear() {
        CURRENT.remove();
    }

    static void record(String promptText, String completionText, Integer promptTokens, Integer completionTokens) {
        Session session = CURRENT.get();
        if (session == null) {
            return;
        }
        boolean real = promptTokens != null && completionTokens != null
                && promptTokens >= 0 && completionTokens >= 0;
        long prompt = real ? promptTokens : TokenEstimator.estimate(promptText);
        long completion = real ? completionTokens : TokenEstimator.estimate(completionText);
        session.promptTokens += prompt;
        session.completionTokens += completion;
        session.llmCalls++;
        if (!real) {
            session.estimated = true;
        }
    }

    private static String contentOf(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }

    private static final class Session {
        private final long taskId;
        private double asrSeconds;
        private long promptTokens;
        private long completionTokens;
        private int llmCalls;
        private boolean estimated;

        private Session(long taskId) {
            this.taskId = taskId;
        }

        private UsageSnapshot snapshot() {
            return new UsageSnapshot(asrSeconds, promptTokens, completionTokens, llmCalls, estimated);
        }
    }
}