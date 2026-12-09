package com.meetingnotes.ai;
import com.fasterxml.jackson.databind.JsonNode; import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.Usage; import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse; import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.ObjectProvider; import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.List;
/**
 * 结构化编排（T3.3）：摘要 + 关键词 + 待办 + 要点（T4.17）**一次 LLM 调用**（F-7），三档**级联降级**（D-075）：
 * 首选档由 {@link AiStructuringRouter} 判定 → 异常/空 content/length/解析失败降一档再试（CLOUD → LOCAL → EXTRACTIVE）；
 * {@code ai_tier} 落实际产出那一档（D-020）；EXTRACTIVE 零依赖兜底：transcript 非空必有产出；空 transcript 跳过（D-048）；
 * 不重试同一档（D-068/D-071），失败诊断写 WARN，阈值由代码层再截断（⑦ 预算兜底）。
 * T4.26（F-17）：{@code structure(taskId, transcript, explicitTemplate)} 重跑入口——显式模板由调用方校验后传入，
 * persist 把 template 一并写（worker 路径两参重载不变，template 仍读落库值并原样写回）。
 * T4.115/C8：超长稿（> {@code app.ai.long-transcript-chars}，≤0 关闭）走分段摘要：逐段（沿同一套档位降级）
 * 只取 summary/keywords → 合并一次产最终三件；段失败跳过、全段失败走既有 extractive 兜底、合并失败退化为
 * 拼接截断——任何分支不让任务失败。术语注入/模板提示词只服务单次全篇路径（分段提示词自带口径）。
 */
@Service
public class StructuringService {
    private static final Logger log = LoggerFactory.getLogger(StructuringService.class);
    static final int MAX_SUMMARY_CHARS = 200;
    static final int MAX_KEYWORDS = 10;
    private static final int RAW_TRACE_CHARS = 200;
    /** T4.37a：异步链路按 taskId 解析归属（worker 线程无 UserContext ThreadLocal，卡面第 7 条）。 */
    private static final String RESOLVE_USER_SQL = "SELECT user_id FROM task WHERE id = ?";
    private final ObjectProvider<ChatModel> cloudModel; private final ObjectProvider<ChatModel> localModel;
    private final AiStructuringRouter router; private final TodoService todoService;
    private final GlossaryTermSource termSource; private final JdbcTemplate jdbc;
    private final boolean extractiveEnabled;
    private final long longTranscriptChars; // T4.115/C8：分段摘要阈值（<=0 = 关闭，行为与本卡之前一致）
    private final ObjectMapper mapper = new ObjectMapper();
    public StructuringService(@Qualifier("openAiChatModel") ObjectProvider<ChatModel> cloudModel,
                              @Qualifier("localOllamaChatModel") ObjectProvider<ChatModel> localModel,
                              AiStructuringRouter router, TodoService todoService, GlossaryTermSource termSource,
                              JdbcTemplate jdbc,
                              @Value("${app.llm.fallback-extractive:true}") boolean extractiveEnabled,
                              @Value("${app.ai.long-transcript-chars:8000}") long longTranscriptChars) {
        this.cloudModel = cloudModel; this.localModel = localModel; this.router = router;
        this.todoService = todoService; this.termSource = termSource; this.jdbc = jdbc;
        this.extractiveEnabled = extractiveEnabled; this.longTranscriptChars = longTranscriptChars;
    }
    /** @return true = 结果已写入 task_result；false = 空 transcript 跳过或降级链耗尽（字段一起留空，任务仍 DONE） */
    public boolean structure(long taskId, String transcript) { return structure(taskId, transcript, null); }
    /** 重跑入口（T4.26/F-17）：explicitTemplate 非空时直接用（调用方已 validateExplicit），否则读落库模板。 */
    public boolean structure(long taskId, String transcript, String explicitTemplate) {
        if (transcript == null || transcript.isBlank()) {
            log.info("transcript 为空（D-048 无语音内容），跳过结构化，ai_tier 留 null");
            return false;
        }
        String template = explicitTemplate != null ? explicitTemplate : templateOf(taskId);
        log.info("结构化模板：{}", template);
        // T4.37a：归属按 task 行解析（查不到 → EMPTY 不抛）；不读 ThreadLocal（worker/重跑线程）
        List<Long> owner = jdbc.query(RESOLVE_USER_SQL, (rs, i) -> rs.getLong(1), taskId);
        Long userId = (owner == null || owner.isEmpty()) ? null : owner.get(0);
        GlossaryTermSource.GlossaryInjection empty = GlossaryTermSource.GlossaryInjection.EMPTY;
        GlossaryTermSource.GlossaryInjection injection = userId == null ? empty : termSource.inject(userId);
        injection = injection == null || injection.termCount() <= 0 ? empty : injection;
        log.info("术语注入：{} 条（≤20）/ 长度 {} 字（userId={}）", injection.termCount(), injection.text().length(), userId);
        AiTier tier = router.preferredTier();
        log.info("结构化首选档：{}", tier);
        if (longTranscriptChars > 0 && transcript.length() > longTranscriptChars) {
            return structureLong(taskId, transcript, userId, tier); // T4.115/C8：超长稿分段
        }
        while (tier != null) {
            StructuringResult result = attempt(tier, transcript, injection.text(), template, userId);
            if (result != null) {
                persist(taskId, result, template);
                return true;
            }
            AiTier next = router.nextTier(tier);
            if (next != null) {
                log.warn("{} 档未产出可用结果，降级到 {} 档重试（换方法，不重复同一调用）", tier, next);
            }
            tier = next;
        }
        log.warn("降级链耗尽（transcript 非空），summary/keywords/todos/ai_tier 一起留空，任务仍 DONE");
        return false;
    }
    /** T4.115/C8：分段摘要——逐段沿档位降级（段失败跳过 + WARN）只取 summary/keywords → 合并一次。
     *  全段失败 → 既有 extractive 兜底；合并失败 → 拼接截 200 字 + 关键词前 10 去重。任务永不因此失败。 */
    private boolean structureLong(long taskId, String transcript, Long userId, AiTier firstTier) {
        LongTranscriptSplitter.Split split = LongTranscriptSplitter.splitWithFlag(transcript, (int) longTranscriptChars);
        if (split.truncated()) { log.warn("长稿分段超过 {} 段上限，余下内容已并入最后一段", LongTranscriptSplitter.MAX_PARTS); }
        log.info("长稿分段摘要：{} 字 → {} 段（每段调用 1 次 + 合并 1 次）", transcript.length(), split.parts().size());
        List<String> summaries = new ArrayList<>();
        List<String> keywords = new ArrayList<>();
        for (int i = 0; i < split.parts().size(); i++) {
            StructuringResult part = attemptWithTiers(firstTier,
                    LongTranscriptSplitter.partInstruction(i + 1, split.parts().size()), split.parts().get(i), true);
            if (part == null) { log.warn("第 {}/{} 段摘要失败，跳过（任务仍 DONE）", i + 1, split.parts().size()); continue; }
            summaries.add(part.summary());
            for (String k : part.keywords()) {
                if (!keywords.contains(k) && keywords.size() < MAX_KEYWORDS) { keywords.add(k); }
            }
        }
        if (summaries.isEmpty()) { // 全段失败：既有第三档兜底（兜底也关闭才留空）
            StructuringResult fallback = extractive(transcript, userId);
            if (fallback == null) {
                log.warn("长稿分段摘要全部失败且 extractive 兜底关闭，字段留空，任务仍 DONE");
                return false;
            }
            persist(taskId, fallback, templateOf(taskId));
            return true;
        }
        StructuringResult merged = attemptWithTiers(firstTier,
                LongTranscriptSplitter.mergeInstruction(summaries.size()), joinSummaries(summaries), false);
        if (merged == null) { // 合并失败：退化为拼接截断 + 关键词去重前 10（todos 无法可靠重建，置空）
            log.warn("合并调用未产出可用结果，退化为分段摘要拼接截断，任务仍 DONE");
            merged = new StructuringResult(truncateSummary(String.join("\n", summaries)), keywords, List.of(), null, firstTier);
        }
        persist(taskId, withGroundedTodos(merged, transcript), templateOf(taskId)); /* 返工 B2：合并与主路径同过 D-076 */
        return true;
    }
    /** 沿档位链降级（段/合并共用，与主路径同一套 router 语义）；part=true 走宽松解析（段无 todos）。 */
    private StructuringResult attemptWithTiers(AiTier firstTier, String instruction, String content, boolean part) {
        for (AiTier tier = firstTier; tier != null; tier = router.nextTier(tier)) {
            StructuringResult r = tryOnce(tier, instruction, content, part);
            if (r != null) {
                return r;
            }
        }
        return null;
    }
    /** 单次「模型调用 + 既有 parse」；finish=length/空 content/解析失败都返回 null 由上层降档。
     *  EXTRACTIVE 无模型：分段不走兜底档，交给 structureLong 的全段失败分支统一处理。 */
    private StructuringResult tryOnce(AiTier tier, String instruction, String content, boolean part) {
        String promptText = instruction + "\n\n<内容>\n" + content + "\n</内容>"; boolean callReturned = false;
        try {
            ChatModel model = tier == AiTier.CLOUD ? cloudModel.getIfAvailable()
                    : tier == AiTier.LOCAL ? localModel.getIfAvailable() : null;
            if (model == null) { return null; }
            ChatResponse response = model.call(new Prompt(promptText));
            callReturned = true;
            com.meetingnotes.usage.UsageMeter.recordLlm(promptText, response); // P1-C2：真实 usage 落计量（无 usage 时自动估算）
            log.info("长稿分段/合并 LLM 调用：tier={}（验收 F 场景按此行计数 = 段数+1）", tier);
            String text = contentOf(response);
            if ("length".equalsIgnoreCase(finishReasonOf(response)) || text == null || text.isBlank()) {
                log.warn("{} 档分段/合并调用未产出可用输出（finish_reason={}），降档", tier, finishReasonOf(response));
                return null;
            }
            return parse(text, tier, !part);
        } catch (RuntimeException e) { if (!callReturned) { com.meetingnotes.usage.UsageMeter.recordLlmEstimated(promptText, null); } log.warn("{} 档分段/合并异常（任务仍 DONE）：{}", tier, e.toString()); return null; }
    }
    /** 各段摘要序列化为 JSON 数组喂给合并调用（mapper 失败降级为换行拼接，仍可读）。 */
    private String joinSummaries(List<String> summaries) {
        try { return mapper.writeValueAsString(summaries); } catch (Exception e) { return String.join("\n", summaries); }
    }
    /** 单档尝试：任何失败都返回 null（由上层降级），异常不外抛。EXTRACTIVE 不做模板分化（F-18，只落 template）。 */
    private StructuringResult attempt(AiTier tier, String transcript, String glossaryText,
                                      String template, Long userId) {
        try {
            return switch (tier) {
                case CLOUD -> fromModel(cloudModel, AiTier.CLOUD, transcript, glossaryText, template);
                case LOCAL -> fromModel(localModel, AiTier.LOCAL, transcript, glossaryText, template);
                case EXTRACTIVE -> extractive(transcript, userId);
            };
        } catch (RuntimeException e) { log.warn("{} 档结构化异常（任务仍 DONE）：{}", tier, e.toString()); return null; }
    }
    private StructuringResult extractive(String transcript, Long userId) {
        if (!extractiveEnabled) {
            log.warn("第三档抽取式兜底被关闭（app.llm.fallback-extractive=false），跳过");
            return null;
        }
        // F-15（D-089）：依据校验在前（对原文），词表确定性替换在后（先替换会被误杀）；任务行缺失 → 空词表
        StructuringResult result = withGroundedTodos(ExtractiveStructurer.extract(transcript), transcript);
        return ExtractiveGlossaryApplier.apply(result, userId == null ? List.of() : termSource.terms(userId));
    }
    /** 云档/本地档：一次调用 → 诊断 → 解析 → 依据校验。 */
    private StructuringResult fromModel(ObjectProvider<ChatModel> provider, AiTier tier,
                                        String transcript, String glossaryText, String template) {
        ChatModel model = provider.getIfAvailable();
        if (model == null) {
            log.warn("{} 档没有可用的 ChatModel（未配置该档），跳过", tier);
            return null;
        }
        String promptText = StructuringPrompt.build(transcript, glossaryText, template);
        ChatResponse response;
        try { response = model.call(new Prompt(promptText)); }
        catch (RuntimeException e) { com.meetingnotes.usage.UsageMeter.recordLlmEstimated(promptText, null); throw e; } // P1-C2：401/超时也计一次估算
        com.meetingnotes.usage.UsageMeter.recordLlm(promptText, response); // P1-C2：真实 usage 落计量（无 usage 时自动估算）
        String finishReason = finishReasonOf(response);
        String content = contentOf(response);
        if ("length".equalsIgnoreCase(finishReason)) { // ⑦ 体积预算被 reasoning 吃光：必然残缺 → 直接降档
            log.warn("{} 档输出被 max_tokens 截断（finish_reason=length, usage={}），该档不可用，降级", tier, usageOf(response));
            return null;
        }
        if (content == null || content.isBlank()) {
            log.warn("{} 档返回空 content（finish_reason={}, usage={}），降级", tier, finishReason, usageOf(response));
            return null;
        }
        try {
            return withGroundedTodos(parse(content, tier), transcript);
        } catch (RuntimeException e) {
            log.warn("{} 档输出不是合法结构化 JSON（{}），三字段一起留空并降级；原始输出截 200 字：{}", tier, e.getMessage(), abbreviate(content));
            return null;
        }
    }
    /** 合并 JSON 解析（同一个 DTO，三档同构）：summary 必填，keywords/todos 容错但形状必须合法；
     *  keypoints 容错且**不参与降级**（T4.17/D-109：缺失或形状不合法 → null，其余照常落库）；
     *  T3.4 ④：先经 {@link JsonExtractor} 抽取（散文包裹 / ```json 围栏），抽不到才按解析失败处理。 */
    StructuringResult parse(String raw, AiTier tier) { return parse(raw, tier, true); }
    /** requireTodos=false 供段摘要（卡面 C8：段不产 todos，宽松只取 summary/keywords，keypoints 置 null）。 */
    StructuringResult parse(String raw, AiTier tier, boolean requireTodos) {
        JsonNode root;
        try {
            String candidate = JsonExtractor.extract(raw);
            root = candidate == null ? null : mapper.readTree(candidate);
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON 解析失败");
        }
        if (root == null || !root.isObject()) { throw new IllegalArgumentException("输出不是 JSON 对象"); }
        String summary = root.path("summary").asText(null);
        if (summary == null || summary.isBlank()) { throw new IllegalArgumentException("缺少 summary 字段"); }
        return new StructuringResult(truncateSummary(summary.trim()), keywords(root.path("keywords")),
                requireTodos ? todoService.parse(root) : List.of(),
                requireTodos ? Keypoints.parse(root.path("keypoints")) : null, tier);
    }
    private static List<String> keywords(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) { return List.of(); }
        if (!node.isArray()) { throw new IllegalArgumentException("keywords 不是数组"); }
        List<String> keywords = new ArrayList<>();
        for (JsonNode item : node) {
            String keyword = item.asText(null);
            if (keyword != null && !keyword.isBlank() && keywords.size() < MAX_KEYWORDS) { keywords.add(keyword.trim()); }
        }
        return keywords;
    }
    /** ⑨ 三档统一：owner/deadline 无依据置 null，action 无依据整条丢弃（D-076）；keypoints 原样透传。 */
    private static StructuringResult withGroundedTodos(StructuringResult result, String transcript) {
        return new StructuringResult(result.summary(), result.keywords(),
                TodoGrounding.validate(result.todos(), transcript), result.keypoints(), result.aiTier());
    }
    /** 读提交时落库的模板（T3.9）：COALESCE 兜 NULL（旧任务）→ meeting；查不到行同样按 meeting。 */
    private String templateOf(long taskId) {
        List<String> rows = jdbc.query("SELECT COALESCE(template, 'meeting') FROM task_result WHERE task_id = ?",
                (rs, i) -> rs.getString(1), taskId);
        return rows == null || rows.isEmpty() || rows.get(0) == null || rows.get(0).isBlank()
                ? TemplatePrompts.DEFAULT_TEMPLATE : rows.get(0);
    }
    private void persist(long taskId, StructuringResult result, String template) {
        jdbc.update("""
                UPDATE task_result SET summary = ?, keywords = ?::jsonb, todos = ?::jsonb, keypoints = ?::jsonb,
                       ai_tier = ?, template = ?
                WHERE task_id = ?
                """, result.summary(), toJson(result.keywords()), toJson(result.todos()),
                result.keypoints() == null ? null : toJson(result.keypoints()),
                result.aiTier().name(), template, taskId);
        log.info("结构化已落库（ai_tier={}，template={}，summary {} 字，keywords {} 个，todos {} 条，keypoints {}）",
                result.aiTier().name(), template, result.summary().length(), result.keywords().size(),
                result.todos().size(), result.keypoints() == null ? "未生成" : result.keypoints().size() + " 条");
    }
    private String toJson(Object value) {
        try { return mapper.writeValueAsString(value); } catch (Exception e) { return "[]"; }
    }
    private static String contentOf(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) { return null; }
        return response.getResult().getOutput().getText();
    }
    private static String finishReasonOf(ChatResponse response) {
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
    /** 摘要句边界截断（T4.16b/D-107）：≤200 原样；超长在 [0,200) 内找最后一个句末标点截到它含标点（治末句腰斩）；找不到退回 200 硬截。 */
    static String truncateSummary(String text) {
        if (text == null || text.length() <= MAX_SUMMARY_CHARS) { return text; }
        int end = lastSentenceEnd(text, MAX_SUMMARY_CHARS);
        return end > 0 ? text.substring(0, end) : text.substring(0, MAX_SUMMARY_CHARS);
    }
    /** [0,limit) 内最后一个句末标点的下一个位置（含标点）；找不到 -1。 */
    private static int lastSentenceEnd(String text, int limit) {
        for (int i = limit - 1; i >= 0; i--) {
            if ("。！？!?".indexOf(text.charAt(i)) >= 0) { return i + 1; }
        }
        return -1;
    }
}
