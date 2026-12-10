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
 *
 * <p><b>P2-C3 实际模型</b>：每次调用带上本次请求的 model（任务选型 / 降级后的 flash）。
 * 快照里的 {@code llmModel} 取「最后一次拿到响应的模型」（发生过 HTTP 200 的那个），
 * 全部失败时才退化为「最后一次尝试的模型」——保证 pro 500 → flash 成功（随后标点再试 pro 仍 500）
 * 的场景账单落在 flash，而不是被最后一次失败尝试覆盖成 pro。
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

    /**
     * P4-C3b：标记本任务的 LLM 调用用了**用户自带 Key**（幂等）。
     * 只要有一次调用走用户 Key，合并后的 llm 行就记 {@code funded_by='user'}；
     * 没有 begin（重跑接口/单测直调）时为 no-op。
     */
    public static void useUserKey() {
        Session session = CURRENT.get();
        if (session != null) {
            session.userFunded = true;
        }
    }

    /** 记录一次 LLM 调用（未带模型名：P1-C2 旧路径/未按任务选型的调用方）。 */
    public static void recordLlm(String promptText, ChatResponse response) {
        recordLlm(promptText, response, null);
    }

    /** 记录一次 LLM 调用：优先用响应里的真实 usage；缺失时按字符估算并标 estimated。 */
    public static void recordLlm(String promptText, ChatResponse response, String model) {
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
        record(promptText, completionText, promptTokens, completionTokens, model, true);
    }

    /** 记录一次没拿到响应的 LLM 调用（401/超时/连接失败）：按字符估算 prompt，completion 记 0。 */
    public static void recordLlmEstimated(String promptText, String completionText) {
        recordLlmEstimated(promptText, completionText, null);
    }

    /** P2-C3：失败调用也带本次请求的 model（账单回退到实际尝试的模型）。 */
    public static void recordLlmEstimated(String promptText, String completionText, String model) {
        if (CURRENT.get() == null) {
            return;
        }
        record(promptText, completionText, null, null, model, false);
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
        record(promptText, completionText, promptTokens, completionTokens, null, true);
    }

    /**
     * @param responded true = 这次调用拿到了 HTTP 响应（哪怕 finish_reason=length/空 content）；
     *                  false = 连接失败/超时/5xx 抛出，没有响应
     */
    static void record(String promptText, String completionText, Integer promptTokens, Integer completionTokens,
                       String model, boolean responded) {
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
        if (model != null && !model.isBlank()) {
            session.lastAttemptedModel = model;
            if (responded) {
                session.lastRespondedModel = model;
            }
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
        private String lastRespondedModel;
        private String lastAttemptedModel;
        private boolean userFunded;

        private Session(long taskId) {
            this.taskId = taskId;
        }

        private UsageSnapshot snapshot() {
            String actualModel = lastRespondedModel != null ? lastRespondedModel : lastAttemptedModel;
            return new UsageSnapshot(asrSeconds, promptTokens, completionTokens, llmCalls, estimated,
                    actualModel, userFunded);
        }
    }
}
