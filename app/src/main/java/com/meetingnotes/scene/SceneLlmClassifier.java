package com.meetingnotes.scene;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.usage.TokenEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 场景分类的**一次小 LLM 调用**（P3-C1）：输出 {@code {"scene","confidence","reason"}}，max_tokens ≤ 300。
 *
 * <p>只在规则分 &lt; 0.8、且任务可调用云模型时才由 {@link SceneRecognitionService} 触发；
 * 本类不判断离线/空 Key（那是调用方的门禁），也不写 task 表，只负责「调一次 → 解析 → 返回计量数字」。
 *
 * <p>失败语义：任何异常/空输出/非法 JSON 都返回 {@link Outcome#decision()} 为 null 的结果，
 * **绝不抛出**——场景识别是旁路，不能把任务拖成失败。拿不到响应时按字符估算 prompt token（estimated=true），
 * 拿到响应但解析失败时按真实 usage 记账（token 确实已消耗）。
 */
final class SceneLlmClassifier {

    private static final Logger log = LoggerFactory.getLogger(SceneLlmClassifier.class);

    /** 任务卡写死：分类输出 ≤ 300 token。 */
    static final int MAX_OUTPUT_TOKENS = 300;
    /** 喂给分类器的转写节选上限（只做场景判断，不需要全文；避免小任务变大账单）。 */
    static final int MAX_TRANSCRIPT_CHARS = 3000;
    private static final int RAW_TRACE_CHARS = 200;

    private static final String PROMPT_HEAD = """
            你是材料场景分类器。请只输出一个 JSON 对象，不要输出任何其它文字或代码块标记：
            {"scene": "meeting|course|shortvideo|generic", "confidence": 0.0-1.0, "reason": "不超过 50 字"}
            判定口径：
            - meeting：多人轮流发言、议程/决定/行动项/下次会议；
            - course：单人讲授、例题/公式/术语/这一节/我们来看；
            - shortvideo：时长 < 5 分钟、强观点、口语化，不分段；
            - 访谈、播客一律输出 generic；拿不准也输出 generic 并给低 confidence。
            """;

    private final ObjectProvider<ChatModel> cloudModel;
    private final ObjectMapper mapper = new ObjectMapper();

    SceneLlmClassifier(ObjectProvider<ChatModel> cloudModel) {
        this.cloudModel = cloudModel;
    }

    /** 分类结果 + 本次调用计量（decision=null 表示调用失败/输出不可用，计量仍要落账）。 */
    record Outcome(SceneDecision decision, String modelName, long promptTokens, long completionTokens,
                   boolean estimated) {
    }

    /**
     * @param modelSelector task.llm_model（可能带 {@code provider/} 前缀；非空，调用方已保证）
     * @return null = 云模型不可用（没有发起调用，也不该记账）
     */
    Outcome classify(String modelSelector, String transcript, Integer durationSec) {
        ChatModel model = cloudModel.getIfAvailable();
        if (model == null) {
            return null;
        }
        String modelName = bareModel(modelSelector);
        String promptText = buildPrompt(transcript, durationSec);
        ChatResponse response;
        try {
            response = model.call(new Prompt(promptText, OpenAiChatOptions.builder()
                    .model(modelName)
                    .maxTokens(MAX_OUTPUT_TOKENS)
                    .temperature(0.0)
                    .build()));
        } catch (RuntimeException e) {
            log.warn("场景分类 LLM 调用异常（任务不受影响）：model={}，{}", modelName, e.toString());
            return new Outcome(null, modelName, TokenEstimator.estimate(promptText), 0L, true);
        }
        long promptTokens;
        long completionTokens;
        boolean estimated;
        Usage usage = usageOf(response);
        boolean realUsage = usage != null && usage.getPromptTokens() != null && usage.getCompletionTokens() != null
                && usage.getPromptTokens() >= 0 && usage.getCompletionTokens() >= 0
                && (usage.getPromptTokens() > 0 || usage.getCompletionTokens() > 0);
        if (realUsage) {
            promptTokens = usage.getPromptTokens();
            completionTokens = usage.getCompletionTokens();
            estimated = false;
        } else {
            promptTokens = TokenEstimator.estimate(promptText);
            completionTokens = TokenEstimator.estimate(contentOf(response));
            estimated = true;
        }
        SceneDecision decision = parse(contentOf(response));
        if (decision == null) {
            log.warn("场景分类输出不可用（保持规则兜底）：model={}，原始输出截 {} 字：{}",
                    modelName, RAW_TRACE_CHARS, abbreviate(contentOf(response)));
        }
        return new Outcome(decision, modelName, promptTokens, completionTokens, estimated);
    }

    /** 分类提示词：口径 + 时长 + 转写节选；时长未知不伪造，直接写「未知」。 */
    static String buildPrompt(String transcript, Integer durationSec) {
        String excerpt = transcript == null ? "" : transcript;
        if (excerpt.length() > MAX_TRANSCRIPT_CHARS) {
            excerpt = excerpt.substring(0, MAX_TRANSCRIPT_CHARS) + "……（后文省略）";
        }
        String duration = durationSec == null || durationSec <= 0 ? "未知" : durationSec + " 秒";
        return PROMPT_HEAD + "时长：" + duration + "\n<转写节选>\n" + excerpt + "\n</转写节选>\n";
    }

    /** 解析模型输出；JSON 可能被散文/围栏包裹，取首尾花括号之间的对象。失败返回 null。 */
    private SceneDecision parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int start = raw.indexOf('{');
            int end = raw.lastIndexOf('}');
            if (start < 0 || end <= start) {
                return null;
            }
            JsonNode root = mapper.readTree(raw.substring(start, end + 1));
            Scene scene = Scene.fromLlm(root.path("scene").asText(null));
            double confidence = root.path("confidence").asDouble(Double.NaN);
            if (scene == null || !Double.isFinite(confidence) || confidence < 0.0 || confidence > 1.0) {
                return null;
            }
            String reason = root.path("reason").asText("");
            return new SceneDecision(scene, confidence, "LLM: " + abbreviate(reason));
        } catch (RuntimeException | com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    private static Usage usageOf(ChatResponse response) {
        try {
            return response == null || response.getMetadata() == null ? null : response.getMetadata().getUsage();
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String contentOf(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }

    /** {@code provider/model} → {@code model}；裸模型名原样返回。 */
    static String bareModel(String selector) {
        if (selector == null) {
            return "";
        }
        String trimmed = selector.trim();
        int slash = trimmed.lastIndexOf('/');
        return slash >= 0 && slash < trimmed.length() - 1 ? trimmed.substring(slash + 1) : trimmed;
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "null";
        }
        return text.length() <= RAW_TRACE_CHARS ? text : text.substring(0, RAW_TRACE_CHARS);
    }
}