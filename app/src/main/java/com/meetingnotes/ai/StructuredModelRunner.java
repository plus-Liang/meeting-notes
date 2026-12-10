package com.meetingnotes.ai;

import com.meetingnotes.model.TaskRuntimeModels;
import com.meetingnotes.scene.SceneOutputSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * P2-C3：结构化/分段的**模型调用与降级执行器**（从 {@link StructuringService} 抽出，纯搬移、语义不变）。
 *
 * <ul>
 *   <li>任务行存在时按 {@code task.llm_model} 组装单向链：pro → [pro, flash]、flash → [flash]；
 *       每次请求用 per-request {@code ChatOptions.model(...)} 覆盖模型；</li>
 *   <li>任务行查不到（旧调用方/单测直调）保持 P2-C3 之前的 router 三档行为；</li>
 *   <li>纯离线（{@code llm_model=NULL}）由调用方直接走 EXTRACTIVE，本类不发起任何调用；</li>
 *   <li>所有失败/截断只返回 null 交给上层降档，**任何路径都不升档**。</li>
 * </ul>
 *
 * <p>只负责「调模型 + 解析 + 记录 usage」；抽取式兜底、落库、模板/术语注入仍由 {@link StructuringService} 编排。
 * 解析与依据校验通过函数引用复用编排层的同一套实现，避免两份口径。
 */
final class StructuredModelRunner {

    private static final Logger log = LoggerFactory.getLogger(StructuredModelRunner.class);
    private static final int RAW_TRACE_CHARS = 200;

    /** 解析入口（复用 {@link StructuringService#parse(String, AiTier, boolean, SceneOutputSchema)}）。 */
    interface Parser {
        StructuringResult parse(String raw, AiTier tier, boolean requireTodos, SceneOutputSchema schema);
    }

    /** 依据校验入口（复用 {@link StructuringService} 的 withGroundedTodos）。 */
    interface Grounder {
        StructuringResult ground(StructuringResult result, String transcript);
    }

    private final ObjectProvider<ChatModel> cloudModel;
    private final ObjectProvider<ChatModel> localModel;
    private final AiStructuringRouter router;
    private final Parser parser;
    private final Grounder grounder;

    StructuredModelRunner(ObjectProvider<ChatModel> cloudModel, ObjectProvider<ChatModel> localModel,
                          AiStructuringRouter router, Parser parser, Grounder grounder) {
        this.cloudModel = cloudModel;
        this.localModel = localModel;
        this.router = router;
        this.parser = parser;
        this.grounder = grounder;
    }

    /** 解析任务级执行计划：查不到任务行 → 旧三档；查到且 llm_model=NULL → 纯离线；否则单向模型链。 */
    Plan plan(JdbcTemplate jdbc, long taskId) {
        TaskRuntimeModels models;
        try {
            models = TaskRuntimeModels.load(jdbc, taskId);
        } catch (RuntimeException e) {
            log.warn("读取任务 {} 模型选型失败，按旧三档行为继续：{}", taskId, e.toString());
            return Plan.legacyPlan();
        }
        if (models == null) {
            return Plan.legacyPlan();
        }
        if (models.llmOffline()) {
            return Plan.offlinePlan();
        }
        return Plan.taskModels(models.llmDowngradeChain());
    }

    /** 旧三档路径的单档尝试（CLOUD/LOCAL）；EXTRACTIVE 由编排层处理。异常只 WARN 并返回 null。 */
    StructuringResult attemptTier(AiTier tier, String transcript, String glossaryText, String template,
                                  SceneOutputSchema schema) {
        try {
            ObjectProvider<ChatModel> provider = tier == AiTier.CLOUD ? cloudModel : localModel;
            return fromModel(provider, tier, transcript, glossaryText, template, null, schema);
        } catch (RuntimeException e) {
            log.warn("{} 档结构化异常（任务仍 DONE）：{}", tier, e.toString());
            return null;
        }
    }

    /** P2-C3 任务模型单向链：逐档尝试（pro → flash），全失败返回 null 由编排层降级 EXTRACTIVE。 */
    StructuringResult attemptModels(Plan plan, String transcript, String glossaryText, String template,
                                    SceneOutputSchema schema) {
        for (String modelName : plan.models()) {
            StructuringResult result;
            try {
                result = fromModel(cloudModel, AiTier.CLOUD, transcript, glossaryText, template, modelName, schema);
            } catch (RuntimeException e) {
                log.warn("任务模型 {} 结构化异常（任务仍 DONE）：{}", modelName, e.toString());
                result = null;
            }
            if (result != null) {
                return result;
            }
            log.warn("任务模型 {} 未产出可用结果，按写死的单向下调链继续（不升档）", modelName);
        }
        return null;
    }

    /** 沿执行计划降级（段/合并共用）：旧路径走 router 三档；任务模型路径走单向模型链。part=true 走宽松解析。 */
    StructuringResult attemptWithPlan(Plan plan, String instruction, String content, boolean part) {
        if (plan.legacy()) {
            for (AiTier tier = router.preferredTier(); tier != null; tier = router.nextTier(tier)) {
                StructuringResult r = tryOnce(tier, instruction, content, part, null);
                if (r != null) {
                    return r;
                }
            }
            return null;
        }
        for (String modelName : plan.models()) {
            StructuringResult r = tryOnce(AiTier.CLOUD, instruction, content, part, modelName);
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    /** 单次「模型调用 + 既有 parse」；finish=length/空 content/解析失败都返回 null 由上层降档。
     *  EXTRACTIVE 无模型：分段不走兜底档，交给调用方的全段失败分支统一处理。 */
    private StructuringResult tryOnce(AiTier tier, String instruction, String content, boolean part, String modelName) {
        String promptText = instruction + "\n\n<内容>\n" + content + "\n</内容>"; boolean callReturned = false;
        try {
            ChatModel model = tier == AiTier.CLOUD ? cloudModel.getIfAvailable()
                    : tier == AiTier.LOCAL ? localModel.getIfAvailable() : null;
            if (model == null) { return null; }
            ChatResponse response = model.call(prompt(promptText, modelName));
            callReturned = true;
            com.meetingnotes.usage.UsageMeter.recordLlm(promptText, response, modelName); // P1-C2：真实 usage 落计量；P2-C3：记实际模型
            log.info("长稿分段/合并 LLM 调用：tier={}, model={}（验收 F 场景按此行计数 = 段数+1）",
                    tier, modelName == null ? "配置默认" : modelName);
            String text = contentOf(response);
            if ("length".equalsIgnoreCase(finishReasonOf(response)) || text == null || text.isBlank()) {
                log.warn("{} 档分段/合并调用未产出可用输出（finish_reason={}），降档", tier, finishReasonOf(response));
                return null;
            }
            return parser.parse(text, tier, !part, null);
        } catch (RuntimeException e) {
            if (!callReturned) { com.meetingnotes.usage.UsageMeter.recordLlmEstimated(promptText, null, modelName); }
            log.warn("{} 档分段/合并异常（任务仍 DONE）：{}", tier, e.toString());
            return null;
        }
    }

    /** 云档/本地档：一次调用 → 诊断 → 解析 → 依据校验。modelName 非空时按本次请求覆盖模型（P2-C3）。
     *  schema 非空时提示词追加 scene_output 字段清单，解析时按同一 schema 过滤（P3-C2）。 */
    private StructuringResult fromModel(ObjectProvider<ChatModel> provider, AiTier tier,
                                        String transcript, String glossaryText, String template,
                                        String modelName, SceneOutputSchema schema) {
        ChatModel model = provider.getIfAvailable();
        if (model == null) {
            log.warn("{} 档没有可用的 ChatModel（未配置该档），跳过", tier);
            return null;
        }
        String promptText = StructuringPrompt.build(transcript, glossaryText, template, schema);
        ChatResponse response;
        try { response = model.call(prompt(promptText, modelName)); }
        catch (RuntimeException e) { com.meetingnotes.usage.UsageMeter.recordLlmEstimated(promptText, null, modelName); throw e; } // P1-C2：401/超时也计一次估算
        com.meetingnotes.usage.UsageMeter.recordLlm(promptText, response, modelName); // P1-C2：真实 usage 落计量（无 usage 时自动估算）
        String finishReason = finishReasonOf(response);
        String content = contentOf(response);
        if ("length".equalsIgnoreCase(finishReason)) { // ⑦ 体积预算被 reasoning 吃光：必然残缺 → 直接降档
            log.warn("{} 档输出被 max_tokens 截断（finish_reason=length, usage={}, model={}），该档不可用，降级",
                    tier, usageOf(response), modelName == null ? "配置默认" : modelName);
            return null;
        }
        if (content == null || content.isBlank()) {
            log.warn("{} 档返回空 content（finish_reason={}, usage={}, model={}），降级",
                    tier, finishReason, usageOf(response), modelName == null ? "配置默认" : modelName);
            return null;
        }
        try {
            return grounder.ground(parser.parse(content, tier, true, schema), transcript);
        } catch (RuntimeException e) {
            log.warn("{} 档输出不是合法结构化 JSON（{}），三字段一起留空并降级；原始输出截 200 字：{}",
                    tier, e.getMessage(), abbreviate(content));
            return null;
        }
    }

    /** 构造单次请求：任务选型时用 per-request ChatOptions 覆盖 model（Spring AI 会把默认 max-tokens/温度合并进来）。 */
    private static Prompt prompt(String promptText, String modelName) {
        return modelName == null || modelName.isBlank()
                ? new Prompt(promptText)
                : new Prompt(promptText, OpenAiChatOptions.builder().model(modelName).build());
    }

    static String contentOf(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) { return null; }
        return response.getResult().getOutput().getText();
    }

    static String finishReasonOf(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getMetadata() == null) { return "unknown"; }
        return response.getResult().getMetadata().getFinishReason();
    }

    /** 诊断用 usage（⑥）：prompt/completion/reasoning tokens——reasoning 吃光 max_tokens 时一眼能看出来（K-29）。 */
    static String usageOf(ChatResponse response) {
        try {
            Usage usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
            if (usage == null) { return "usage=null"; }
            return "prompt=" + usage.getPromptTokens() + ", completion=" + usage.getCompletionTokens()
                    + ", reasoning=" + reasoningTokens(usage);
        } catch (RuntimeException e) { return "usage=unavailable"; }
    }

    private static Integer reasoningTokens(Usage usage) {
        return usage.getNativeUsage() instanceof OpenAiApi.Usage nativeUsage && nativeUsage.completionTokenDetails() != null
                ? nativeUsage.completionTokenDetails().reasoningTokens() : null;
    }

    private static String abbreviate(String text) {
        if (text == null) { return "null"; }
        return text.length() <= RAW_TRACE_CHARS ? text : text.substring(0, RAW_TRACE_CHARS);
    }

    /** 一次结构化的 LLM 执行计划（P2-C3）：legacy=查不到任务行（旧全局行为）；offline=纯离线；models=单向模型链。 */
    record Plan(boolean legacy, boolean offline, List<String> models) {
        static Plan legacyPlan() { return new Plan(true, false, List.of()); }
        static Plan offlinePlan() { return new Plan(false, true, List.of()); }
        static Plan taskModels(List<String> models) { return new Plan(false, false, List.copyOf(models)); }
        String describe() {
            if (legacy) { return "旧三档（未读到任务行）"; }
            if (offline) { return "纯离线（llm_model=NULL，不调用 LLM）"; }
            return "任务模型单向链 " + models + " → EXTRACTIVE（不升档）";
        }
    }
}