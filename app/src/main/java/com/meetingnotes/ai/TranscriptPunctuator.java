package com.meetingnotes.ai;

import com.meetingnotes.model.TaskRuntimeModels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 转写 AI 加标点（T4.18 / D-109）：结构化成功后 worker 追加的**独立** LLM 调用（不并入结构化主调用——
 * 长转写会撞 max_tokens 导致整档降级）。仅 CLOUD 档可用时做；输出只加标点、不加不删不改字。
 *
 * <p>失败语义（D-068/D-075 同款）：关闭 / 空转写 / 超长 / CLOUD 不可用 / 超时异常 / 空 content /
 * {@code finish_reason=length} / **长度异常**（去标点后长度差异 > {@value #LENGTH_TOLERANCE_PERCENT}%）
 * → 返回 false，{@code task_result.transcript_punctuated} 留 null，**任务仍 DONE、ai_tier 不动**。
 * 日志只记耗时/字数/成功与否，不打印全文（隐私口径同 T3.6）。
 *
 * <p><b>P2-C3 任务模型</b>：任务行存在时用 {@code task.llm_model} 作为本次请求的 model；纯离线
 * （{@code llm_model=NULL}）直接跳过，不发起任何 LLM 调用。标点不做多档降级（失败只是留空），
 * 因此不存在升档路径。
 *
 * <p><b>P4-C3b BYOK</b>：任务归属用户有 active 的 deepseek Key 时，本次标点用用户 Key 模型
 * （{@link com.meetingnotes.key.UserKeyModelProvider} 的一次性作用域），并记 {@code funded_by=user}；
 * 用户 Key 调用失败直接抛 {@link com.meetingnotes.key.ByokUnavailableException}（任务按
 * {@code BYOK_UNAVAILABLE} 失败），**不回退平台 Key**——标点失败原本只留空，这是唯一的例外。
 */
@Service
public class TranscriptPunctuator {

    private static final Logger log = LoggerFactory.getLogger(TranscriptPunctuator.class);

    /** 长度异常判定：输出去标点后与原文去标点后长度差异容忍度（%，卡片口径 >5% 视为异常）。 */
    static final double LENGTH_TOLERANCE_PERCENT = 5.0;

    private final ObjectProvider<ChatModel> cloudModel;
    private final JdbcTemplate jdbc;
    private final int maxChars;
    private final com.meetingnotes.key.UserKeyModelProvider byok; // null = 单测直调，恒平台路径

    public TranscriptPunctuator(@Qualifier("openAiChatModel") ObjectProvider<ChatModel> cloudModel,
                                JdbcTemplate jdbc,
                                @Value("${app.llm.punctuate-max-chars:6000}") int maxChars,
                                com.meetingnotes.key.UserKeyModelProvider byok) {
        this.cloudModel = cloudModel;
        this.jdbc = jdbc;
        this.maxChars = maxChars;
        this.byok = byok;
    }

    /**
     * 加标点并落库。
     *
     * @return true = 已写入 task_result.transcript_punctuated；false = 跳过或失败（留 null，不影响任务完成）
     */
    public boolean punctuateAndPersist(long taskId, String transcript) {
        if (maxChars <= 0) {
            log.info("标点关闭（LLM_PUNCTUATE_MAX_CHARS=0），跳过");
            return false;
        }
        if (transcript == null || transcript.isBlank()) {
            return false;
        }
        if (transcript.length() > maxChars) {
            log.info("transcript {} 字超过标点上限 {} 字，跳过", transcript.length(), maxChars);
            return false;
        }
        TaskRuntimeModels models = taskModels(taskId);
        if (models != null && models.llmOffline()) {
            log.info("任务 {} 选型为纯离线（task.llm_model=NULL），跳过标点，不发起 LLM 调用", taskId);
            return false;
        }
        String modelName = models == null ? null : models.llmModelName();
        // P4-C3b：有 active 用户 Key → 本次标点必须用用户 Key（try-with-resources 用完即弃，明文不缓存）
        try (com.meetingnotes.key.UserKeyModelProvider.Scope user =
                     byok == null ? null : byok.openForTask(taskId)) {
            ChatModel model = user == null ? cloudModel.getIfAvailable() : user.model();
            if (model == null) {
                log.info("CLOUD 档不可用，跳过标点");
                return false;
            }
            long start = System.currentTimeMillis();
            String promptText = buildPrompt(transcript);
            String punctuated;
            try {
                if (user != null) { com.meetingnotes.usage.UsageMeter.useUserKey(); }
                ChatResponse response = model.call(prompt(promptText, modelName));
                com.meetingnotes.usage.UsageMeter.recordLlm(promptText, response, modelName); // P1-C2：真实 usage 落计量；P2-C3：记实际模型
                if ("length".equalsIgnoreCase(finishReasonOf(response))) {
                    log.warn("标点输出被 max_tokens 截断（usage={}, model={}），放弃标点",
                            usageOf(response), modelName == null ? "配置默认" : modelName);
                    return false;
                }
                punctuated = contentOf(response);
            } catch (RuntimeException e) {
                com.meetingnotes.usage.UsageMeter.recordLlmEstimated(promptText, null, modelName); // P1-C2：401/超时取不到 usage → 按字符估算
                if (user != null) { // 用户 Key 失败：不回退平台 Key，任务按固定错误失败（P4-C3b）
                    log.warn("用户 Key 标点调用失败（不回退平台 Key，任务按 BYOK_UNAVAILABLE 失败）：{}",
                            e.getClass().getSimpleName());
                    throw new com.meetingnotes.key.ByokUnavailableException();
                }
                log.warn("标点调用失败（不影响任务完成）：{}", e.toString());
                return false;
            }
            if (punctuated == null || punctuated.isBlank()) {
                log.warn("标点返回空 content，放弃标点");
                return false;
            }
            String trimmed = punctuated.trim();
            if (!lengthPlausible(transcript, trimmed)) {
                log.warn("标点输出长度异常（原文 {} 字/输出去标点 {} 字差异超 {}%），放弃标点，不落库",
                        transcript.length(), strippedLength(trimmed), LENGTH_TOLERANCE_PERCENT);
                return false;
            }
            jdbc.update("UPDATE task_result SET transcript_punctuated = ? WHERE task_id = ?", trimmed, taskId);
            log.info("标点完成并落库：{} 字 → {} 字，model={}，耗时 {}ms",
                    transcript.length(), trimmed.length(), modelName == null ? "配置默认" : modelName,
                    System.currentTimeMillis() - start);
            return true;
        }
    }

    /** 读任务级 LLM 选型：查不到任务行 → null（旧行为，用配置默认模型）。 */
    private TaskRuntimeModels taskModels(long taskId) {
        try {
            return TaskRuntimeModels.load(jdbc, taskId);
        } catch (RuntimeException e) {
            log.warn("读取任务 {} 模型选型失败，按配置默认模型继续标点：{}", taskId, e.toString());
            return null;
        }
    }

    /** 任务选型时用 per-request ChatOptions 覆盖 model；未选型保持原请求形状。 */
    private static Prompt prompt(String promptText, String modelName) {
        return modelName == null || modelName.isBlank()
                ? new Prompt(promptText)
                : new Prompt(promptText, OpenAiChatOptions.builder().model(modelName).build());
    }

    static String buildPrompt(String transcript) {
        return """
                你是转写文本标点助手。请给下面的转写全文添加标点符号（句号/问号/感叹号/逗号/顿号等）。
                只加标点：不得改写用词、不得删句、不得增加内容、不得翻译、不得整理格式。
                只输出加标点后的全文，不要输出任何解释或代码块标记。

                转写全文：
                """ + transcript;
    }

    /** 长度合理性：比较去标点（只留字母/数字/汉字）后的长度，差异 ≤ {@value #LENGTH_TOLERANCE_PERCENT}% 视为合理。 */
    static boolean lengthPlausible(String original, String punctuated) {
        int a = strippedLength(original);
        int b = strippedLength(punctuated);
        if (a == 0) {
            return b == 0;
        }
        return Math.abs(b - a) <= a * LENGTH_TOLERANCE_PERCENT / 100.0;
    }

    /** 去标点长度：只统计字母/数字/汉字（标点、空白、符号一律不算）。 */
    static int strippedLength(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetterOrDigit(s.charAt(i))) {
                n++;
            }
        }
        return n;
    }

    private static String contentOf(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }

    private static String finishReasonOf(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getMetadata() == null) {
            return "unknown";
        }
        return response.getResult().getMetadata().getFinishReason();
    }

    /** 诊断用 usage（口径同 StructuringService⑥，标点失败时帮助定位是不是 reasoning 吃光预算）。 */
    private static String usageOf(ChatResponse response) {
        try {
            Usage usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
            return usage == null ? "usage=null"
                    : "prompt=" + usage.getPromptTokens() + ", completion=" + usage.getCompletionTokens();
        } catch (RuntimeException e) {
            return "usage=unavailable";
        }
    }
}
