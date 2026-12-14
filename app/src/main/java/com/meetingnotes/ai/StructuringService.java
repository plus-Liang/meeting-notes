package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.scene.SceneOutputSchema;
import com.meetingnotes.scene.SceneTemplateRouter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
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
 * <p><b>P2-C3 执行侧按任务模型</b>：任务行存在时以 {@code task.llm_model} 为准——纯离线（NULL）不发起任何
 * LLM 调用、直接 EXTRACTIVE；否则把模型名作为**本次请求**的 {@code ChatOptions.model(...)} 传给云档，
 * 失败只按写死的单向下调链 {@code deepseek-v4-pro → deepseek-flash → EXTRACTIVE} 降级（flash 起点则直接
 * EXTRACTIVE），**任何路径都不升档**。模型调用/链式降级收口在 {@link StructuredModelRunner}；
 * 查不到任务行（旧调用方/单测直调）仍保持 P2-C3 之前的三档全局行为。
 * <p><b>t8 拆分（只搬位置，行为/提示词/测试口径不变）</b>：解析与截断收口在 {@link StructuringResultParser}，
 * 落库/AI 标题/updated_at 收口在 {@link StructuringResultWriter}；本类保留编排与降级决策，并保留单测直接断言的
 * 静态入口（{@link #truncateSummary}、{@link #aiTitleOf}、{@link #usageOf}）与实例入口
 * （{@link #writeAiTitleOnce}、{@link #touchTask}）作为薄委托。
 */
@Service
public class StructuringService {
    private static final Logger log = LoggerFactory.getLogger(StructuringService.class);
    /** 诊断用原始输出截断长度（⑥）。 */
    private static final int RAW_TRACE_CHARS = 200;
    /** T4.37a：异步链路按 taskId 解析归属（worker 线程无 UserContext ThreadLocal，卡面第 7 条）。 */
    private static final String RESOLVE_USER_SQL = "SELECT user_id FROM task WHERE id = ?";

    private final AiStructuringRouter router;
    private final GlossaryTermSource termSource;
    private final JdbcTemplate jdbc;
    private final StructuredModelRunner runner;
    /** P3-C2：按 task.scene 路由 scene_template（非 Spring Bean，避免改动既有构造器签名）。 */
    private final SceneTemplateRouter sceneRouter;
    private final boolean extractiveEnabled;
    private final long longTranscriptChars; // T4.115/C8：分段摘要阈值（<=0 = 关闭，行为与本卡之前一致）
    private final ObjectMapper mapper = new ObjectMapper();
    /** t8：解析/截断（纯函数，被 {@link StructuredModelRunner} 的解析回调复用）。 */
    private final StructuringResultParser parser;
    /** t8：落库 / AI 标题 / updated_at。 */
    private final StructuringResultWriter writer;

    public StructuringService(@Qualifier("openAiChatModel") ObjectProvider<ChatModel> cloudModel,
                              @Qualifier("localOllamaChatModel") ObjectProvider<ChatModel> localModel,
                              AiStructuringRouter router, TodoService todoService, GlossaryTermSource termSource,
                              JdbcTemplate jdbc,
                              @Value("${app.llm.fallback-extractive:true}") boolean extractiveEnabled,
                              @Value("${app.ai.long-transcript-chars:8000}") long longTranscriptChars,
                              com.meetingnotes.key.UserKeyModelProvider byok) {
        this.router = router;
        this.termSource = termSource;
        this.jdbc = jdbc;
        this.extractiveEnabled = extractiveEnabled;
        this.longTranscriptChars = longTranscriptChars;
        this.parser = new StructuringResultParser(todoService, mapper);
        this.writer = new StructuringResultWriter(jdbc, mapper);
        this.runner = new StructuredModelRunner(cloudModel, localModel, router, this::parse,
                StructuringService::withGroundedTodos, byok);
        this.sceneRouter = new SceneTemplateRouter(jdbc, mapper);
    }

    /** @return true = 结果已写入 task_result；false = 空 transcript 跳过或降级链耗尽（字段一起留空，任务仍 DONE） */
    public boolean structure(long taskId, String transcript) {
        return structure(taskId, transcript, null);
    }

    /** 重跑入口（T4.26/F-17）：explicitTemplate 非空时直接用（调用方已 validateExplicit），否则读落库模板。
     *  P3-C2：再按 task.scene 路由 scene_template；P6 内容优先：content 首次（非显式）跳过路由——
     *  不换提示词、不产 scene_output，避免被自动识别的 course/shortvideo 覆盖；显式模板仍走 P3-C2。 */
    public boolean structure(long taskId, String transcript, String explicitTemplate) {
        if (transcript == null || transcript.isBlank()) {
            log.info("transcript 为空（D-048 无语音内容），跳过结构化，ai_tier 留 null");
            return false;
        }
        String template = explicitTemplate != null ? explicitTemplate : templateOf(taskId);
        boolean contentFirstRun = explicitTemplate == null && TemplatePrompts.CONTENT.equals(template);
        SceneTemplateRouter.Binding binding = contentFirstRun ? null : sceneRouter.resolve(taskId);
        if (binding != null && binding.promptTemplate() != null && explicitTemplate == null) {
            template = binding.promptTemplate();
        }
        SceneOutputSchema schema = binding == null ? null : binding.schema();
        log.info("结构化模板：{}（场景路由：{}）", template, binding == null ? "无" : binding.scene());
        // T4.37a：归属按 task 行解析（查不到 → EMPTY 不抛）；不读 ThreadLocal（worker/重跑线程）
        List<Long> owner = jdbc.query(RESOLVE_USER_SQL, (rs, i) -> rs.getLong(1), taskId);
        Long userId = (owner == null || owner.isEmpty()) ? null : owner.get(0);
        GlossaryTermSource.GlossaryInjection empty = GlossaryTermSource.GlossaryInjection.EMPTY;
        GlossaryTermSource.GlossaryInjection injection = userId == null ? empty : termSource.inject(userId);
        injection = injection == null || injection.termCount() <= 0 ? empty : injection;
        log.info("术语注入：{} 条（≤20）/ 长度 {} 字（userId={}）", injection.termCount(), injection.text().length(), userId);
        StructuredModelRunner.Plan plan = runner.plan(jdbc, taskId);
        log.info("结构化执行计划：{}", plan.describe());
        if (plan.offline()) {
            // P2-C3 纯离线：即便平台 Key 可用也不发起任何 LLM 调用，直接抽取式兜底
            log.info("任务 {} 选型为纯离线（task.llm_model=NULL），不发起 LLM 调用，直接走抽取式", taskId);
            return persistExtractive(taskId, transcript, userId, template, binding);
        }
        if (longTranscriptChars > 0 && transcript.length() > longTranscriptChars) {
            return structureLong(taskId, transcript, userId, plan, binding, template); // T4.115/C8：超长稿分段
        }
        if (plan.legacy()) {
            return structureByTiers(taskId, transcript, injection.text(), template, userId, schema, binding);
        }
        return structureByTaskModels(taskId, transcript, injection.text(), template, userId, plan, schema, binding);
    }

    /** P1-C2 旧路径（查不到任务行）：三档 CLOUD → LOCAL → EXTRACTIVE，行为逐字不变。 */
    private boolean structureByTiers(long taskId, String transcript, String glossaryText, String template,
                                     Long userId, SceneOutputSchema schema, SceneTemplateRouter.Binding binding) {
        AiTier tier = router.preferredTier();
        log.info("结构化首选档：{}", tier);
        while (tier != null) {
            StructuringResult result = attempt(tier, transcript, glossaryText, template, userId, schema);
            if (result != null) {
                writer.persist(taskId, result, template, binding);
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

    /** P2-C3 任务模型路径：沿写死的单向链逐档尝试（pro → flash），全失败才 EXTRACTIVE；不升档。 */
    private boolean structureByTaskModels(long taskId, String transcript, String glossaryText, String template,
                                          Long userId, StructuredModelRunner.Plan plan,
                                          SceneOutputSchema schema, SceneTemplateRouter.Binding binding) {
        StructuringResult result = runner.attemptModels(plan, transcript, glossaryText, template, schema);
        if (result != null) {
            writer.persist(taskId, result, template, binding);
            return true;
        }
        log.warn("任务模型降级链耗尽（{}），降级到 EXTRACTIVE", plan.models());
        return persistExtractive(taskId, transcript, userId, template, binding);
    }

    /** 抽取式兜底并落库；关闭/无产出时返回 false（任务仍 DONE）。 */
    private boolean persistExtractive(long taskId, String transcript, Long userId, String template,
                                      SceneTemplateRouter.Binding binding) {
        StructuringResult fallback = extractive(transcript, userId);
        if (fallback == null) {
            log.warn("抽取式兜底不可用（关闭/无产出），summary/keywords/todos 留空，任务仍 DONE");
            return false;
        }
        writer.persist(taskId, fallback, template, binding);
        return true;
    }

    /** T4.115/C8：分段摘要——逐段沿档位降级（段失败跳过 + WARN）只取 summary/keywords → 合并一次。
     *  全段失败 → 既有 extractive 兜底；合并失败 → 拼接截 200 字 + 关键词前 10 去重。任务永不因此失败。 */
    private boolean structureLong(long taskId, String transcript, Long userId, StructuredModelRunner.Plan plan,
                                  SceneTemplateRouter.Binding binding, String template) {
        LongTranscriptSplitter.Split split = LongTranscriptSplitter.splitWithFlag(transcript, (int) longTranscriptChars);
        if (split.truncated()) {
            log.warn("长稿分段超过 {} 段上限，余下内容已并入最后一段", LongTranscriptSplitter.MAX_PARTS);
        }
        log.info("长稿分段摘要：{} 字 → {} 段（每段调用 1 次 + 合并 1 次）", transcript.length(), split.parts().size());
        List<String> summaries = new ArrayList<>();
        List<String> keywords = new ArrayList<>();
        for (int i = 0; i < split.parts().size(); i++) {
            StructuringResult part = runner.attemptWithPlan(plan,
                    LongTranscriptSplitter.partInstruction(i + 1, split.parts().size()), split.parts().get(i), true);
            if (part == null) {
                log.warn("第 {}/{} 段摘要失败，跳过（任务仍 DONE）", i + 1, split.parts().size());
                continue;
            }
            summaries.add(part.summary());
            for (String k : part.keywords()) {
                if (!keywords.contains(k) && keywords.size() < StructuringResultParser.MAX_KEYWORDS) {
                    keywords.add(k);
                }
            }
        }
        if (summaries.isEmpty()) { // 全段失败：既有第三档兜底（兜底也关闭才留空）
            StructuringResult fallback = extractive(transcript, userId);
            if (fallback == null) {
                log.warn("长稿分段摘要全部失败且 extractive 兜底关闭，字段留空，任务仍 DONE");
                return false;
            }
            writer.persist(taskId, fallback, template, binding);
            return true;
        }
        StructuringResult merged = runner.attemptWithPlan(plan,
                LongTranscriptSplitter.mergeInstruction(summaries.size()), joinSummaries(summaries), false);
        if (merged == null) { // 合并失败：退化为拼接截断 + 关键词去重前 10（todos 无法可靠重建，置空）
            log.warn("合并调用未产出可用结果，退化为分段摘要拼接截断，任务仍 DONE");
            AiTier fallbackTier = plan.legacy() ? router.preferredTier() : AiTier.CLOUD;
            merged = new StructuringResult(truncateSummary(String.join("\n", summaries)), keywords, List.of(), null, null, fallbackTier);
        }
        writer.persist(taskId, withGroundedTodos(merged, transcript), template, binding); /* 返工 B2：合并与主路径同过 D-076 */
        return true;
    }

    /** 各段摘要序列化为 JSON 数组喂给合并调用（mapper 失败降级为换行拼接，仍可读）。 */
    private String joinSummaries(List<String> summaries) {
        try {
            return mapper.writeValueAsString(summaries);
        } catch (Exception e) {
            return String.join("\n", summaries);
        }
    }

    /** 单档尝试（旧三档路径）：EXTRACTIVE 走本地抽取式；CLOUD/LOCAL 交给执行器（异常只 WARN，返回 null）。 */
    private StructuringResult attempt(AiTier tier, String transcript, String glossaryText,
                                      String template, Long userId, SceneOutputSchema schema) {
        if (tier == AiTier.EXTRACTIVE) {
            try {
                return extractive(transcript, userId);
            } catch (RuntimeException e) {
                log.warn("{} 档结构化异常（任务仍 DONE）：{}", tier, e.toString());
                return null;
            }
        }
        return runner.attemptTier(tier, transcript, glossaryText, template, schema);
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

    /** t8：解析委托（{@link StructuredModelRunner} 的解析回调仍指向这里，行为与拆分前一致）。 */
    StructuringResult parse(String raw, AiTier tier, boolean requireTodos, SceneOutputSchema schema) {
        return parser.parse(raw, tier, requireTodos, schema);
    }

    /** ⑨ 三档统一：owner/deadline 无依据置 null，action 无依据整条丢弃（D-076）；P6-P0 落库前再按说话人行回补 null owner；
     *  P6-P0C 最后做确定性排序/合并（不改提示词、不新增调用），让 B 截前 5 条时优先拿到可交付行动；日志只记条数、不写正文。 */
    private static StructuringResult withGroundedTodos(StructuringResult result, String transcript) {
        List<TodoService.TodoItem> grounded =
                TodoOwnerResolver.resolve(transcript, TodoGrounding.validate(result.todos(), transcript));
        List<TodoService.TodoItem> ranked = TodoRanker.rank(grounded);
        log.info("待办排序/合并：{} → {} 条（P6-P0C）", grounded.size(), ranked.size());
        return new StructuringResult(result.summary(), result.keywords(),
                ranked, result.keypoints(), result.sceneOutput(), result.aiTier());
    }

    /** 读提交时落库的模板（T3.9）：COALESCE 兜 NULL（旧任务）→ meeting；查不到行同样按 meeting。
     *  P6 内容优先只改**新任务**默认（TemplateResolver → content），旧任务/缺行仍回落历史 meeting，不改老行为。 */
    private String templateOf(long taskId) {
        List<String> rows = jdbc.query("SELECT COALESCE(template, 'meeting') FROM task_result WHERE task_id = ?",
                (rs, i) -> rs.getString(1), taskId);
        return rows == null || rows.isEmpty() || rows.get(0) == null || rows.get(0).isBlank()
                ? TemplatePrompts.LEGACY_TEMPLATE : rows.get(0);
    }

    /** t8：薄委托（单测直接断言）——AI 标题只写一次，见 {@link StructuringResultWriter#writeAiTitleOnce}。 */
    int writeAiTitleOnce(long taskId, String aiTitle) {
        return writer.writeAiTitleOnce(taskId, aiTitle);
    }

    /** t8：薄委托（单测直接断言）——刷新任务行 updated_at。 */
    void touchTask(long taskId) {
        writer.touchTask(taskId);
    }

    /** t8：薄委托（单测直接断言）——AI 标题派生，见 {@link StructuringResultWriter#aiTitleOf}。 */
    static String aiTitleOf(StructuringResult result) {
        return StructuringResultWriter.aiTitleOf(result);
    }

    /** 诊断用 usage（⑥）：实现搬到 {@link StructuredModelRunner}（单测仍按旧入口断言）。 */
    static String usageOf(ChatResponse response) {
        return StructuredModelRunner.usageOf(response);
    }

    /** t8：薄委托（单测直接断言）——摘要句边界截断，见 {@link StructuringResultParser#truncateSummary}。 */
    static String truncateSummary(String text) {
        return StructuringResultParser.truncateSummary(text);
    }
}
