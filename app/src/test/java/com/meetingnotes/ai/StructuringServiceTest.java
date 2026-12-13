package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.model.TaskRuntimeModels;
import com.meetingnotes.usage.UsageMeter;
import com.meetingnotes.usage.UsageSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * T3.3 主任务：结构化编排——**一次** LLM 调用出 summary/keywords/todos（F-7）、
 * 三档级联降级（D-075）、ai_tier 诚实落库（D-020）、⑨ 依据校验、⑦ 体积预算截断。
 * T4.17（D-109）：同次调用出 keypoints——缺失/形状不合法 → null（**不整条降级**），条数截断 15。
 *
 * <p>关键可证伪断言：{@code verify(model, times(1)).call(...)}——把实现改回"两次调用"或"失败重试"都会红。
 */
@ExtendWith(MockitoExtension.class)
class StructuringServiceTest {

    private static final String TRANSCRIPT = "由张三负责整理材料，下周三截止。";
    private static final String KEYPOINTS_JSON =
            "[{\"title\":\"材料整理\",\"detail\":\"由张三负责整理材料，下周三截止，会后提交。\"}]";
    private static final String VALID_JSON = "{\"summary\":\"会议讨论了材料整理\",\"keywords\":[\"材料整理\"],"
            + "\"todos\":[{\"action\":\"整理材料\",\"owner\":\"张三\",\"deadline\":\"下周三\"}],"
            + "\"keypoints\":" + KEYPOINTS_JSON + "}";
    /** 无 keypoints 的合法输出（旧口径 / LLM 没产要点）：keypoints 落 null，其余字段照常。 */
    private static final String VALID_JSON_NO_KEYPOINTS = "{\"summary\":\"会议讨论了材料整理\",\"keywords\":[\"材料整理\"],"
            + "\"todos\":[{\"action\":\"整理材料\",\"owner\":\"张三\",\"deadline\":\"下周三\"}]}";

    @Mock
    private ChatModel cloudModel;
    @Mock
    private ChatModel localModel;
    @Mock
    private ObjectProvider<ChatModel> cloudProvider;
    @Mock
    private ObjectProvider<ChatModel> localProvider;
    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private OllamaProbe probe;
    @Mock
    private GlossaryTermSource termSource;

    private final TodoService todoService = new TodoService();
    private final ObjectMapper mapper = new ObjectMapper();

    /** 首选档 = CLOUD（有 key + 非离线）；本地档是否可用由 localProvider 决定。 */
    private StructuringService newService(boolean extractiveEnabled) {
        return newService(extractiveEnabled, 8000);
    }

    /** T4.115/C8：分段摘要阈值可注入（默认 8000 与 yml 一致；测试用小阈值驱动分段路径）。 */
    private StructuringService newService(boolean extractiveEnabled, long longTranscriptChars) {
        AiStructuringRouter router = new AiStructuringRouter(true, false, false, "", probe);
        return new StructuringService(cloudProvider, localProvider, router, todoService, termSource, jdbc,
                extractiveEnabled, longTranscriptChars, null);
    }

    private StructuringService extractiveOnlyService() {
        AiStructuringRouter router = new AiStructuringRouter(false, false, false, "", probe);
        return new StructuringService(cloudProvider, localProvider, router, todoService, termSource, jdbc,
                true, 8000, null);
    }

    /** T4.115 分段测试素材：每段 100 字（阈值 200 时 3 段 → 3+1 次调用）。 */
    private static String para(int i) {
        return "段落" + i + "：" + "\u7532".repeat(95) + "\u3002";
    }

    private static ChatResponse response(String text, String finishReason) {
        Generation generation = new Generation(new AssistantMessage(text == null ? "" : text),
                ChatGenerationMetadata.builder().finishReason(finishReason).build());
        return new ChatResponse(List.of(generation));
    }

    @Test
    void oneCallProducesAllFieldsAndPersistsTierCloud() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        assertTrue(newService(true).structure(7L, TRANSCRIPT));

        verify(cloudModel, times(1)).call(any(Prompt.class));
        verify(jdbc).update(contains("UPDATE task_result"),
                eq("会议讨论了材料整理"), eq("[\"材料整理\"]"),
                eq("[{\"action\":\"整理材料\",\"owner\":\"张三\",\"deadline\":\"下周三\"}]"),
                eq(KEYPOINTS_JSON),
                eq("CLOUD"), eq("meeting"), eq(7L));
    }

    /** P6-P0：任务 944 形状——LLM 洗掉"张三："前缀且 owner=null，落库前必须由说话人行回补 owner。 */
    @Test
    void speakerOwnerBackfilledBeforePersist() {
        String transcript = "张三：明天下午三点前把方案发到群里。\n李四：收到，我先把数据整理一下。";
        String json = "{\"summary\":\"会议安排\",\"keywords\":[\"方案\"],"
                + "\"todos\":[{\"action\":\"把方案发到群里\",\"owner\":null,\"deadline\":\"明天下午三点前\"}]}";
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(json, "stop"));

        assertTrue(newService(true).structure(944L, transcript));

        ArgumentCaptor<String> todos = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), eq("会议安排"), eq("[\"方案\"]"),
                todos.capture(), isNull(), eq("CLOUD"), eq("meeting"), eq(944L));
        assertEquals("[{\"action\":\"把方案发到群里\",\"owner\":\"张三\",\"deadline\":\"明天下午三点前\"}]",
                todos.getValue(), "落库的 todos 必须已带 owner（任务结果 / internal materials / B 同一份数据）");
    }

    @Test
    void singleMergedPromptCarriesSummaryKeywordsTodosAndKeypointsAtOnce() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        newService(true).structure(8L, TRANSCRIPT);

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(captor.capture());
        String prompt = captor.getValue().getContents();
        assertTrue(prompt.contains("\"summary\""), "一次调用里必须同时要 summary");
        assertTrue(prompt.contains("\"keywords\""), "一次调用里必须同时要 keywords");
        assertTrue(prompt.contains("\"todos\""), "一次调用里必须同时要 todos（F-7）");
        assertTrue(prompt.contains("\"keypoints\""), "一次调用里必须同时要 keypoints（T4.17）");
        assertTrue(prompt.contains("最多 20 条"), "F-5：条数口径进提示词");
        assertTrue(prompt.contains("最多 6 条") && prompt.contains("detail 60~120 字"),
                "P6 摘要卡：要点口径进提示词");
        assertTrue(prompt.contains(TRANSCRIPT), "transcript 只交一次");
    }

    @Test
    void cloudFailureCascadesToLocalAndTierIsHonest() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenThrow(new RuntimeException("LLM 超时"));
        when(localProvider.getIfAvailable()).thenReturn(localModel);
        when(localModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        assertTrue(newService(true).structure(9L, TRANSCRIPT));

        verify(cloudModel, times(1)).call(any(Prompt.class));
        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), anyString(), anyString(),
                eq("LOCAL"), eq("meeting"), eq(9L));
    }

    @Test
    void emptyContentCascadesToLocal() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response("", "stop"));
        when(localProvider.getIfAvailable()).thenReturn(localModel);
        when(localModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        newService(true).structure(10L, TRANSCRIPT);

        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), anyString(), anyString(),
                eq("LOCAL"), eq("meeting"), eq(10L));
    }

    @Test
    void finishReasonLengthSkipsThatTierWithoutRetryingIt() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "length"));
        when(localProvider.getIfAvailable()).thenReturn(localModel);
        when(localModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        newService(true).structure(11L, TRANSCRIPT);

        verify(cloudModel, times(1)).call(any(Prompt.class));
        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), anyString(), anyString(),
                eq("LOCAL"), eq("meeting"), eq(11L));
    }

    @Test
    void parseFailureLeavesAllFieldsEmptyAndFallsThroughToExtractive() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response("这不是 JSON", "stop"));

        assertTrue(newService(true).structure(12L, TRANSCRIPT));

        ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), summary.capture(),
                anyString(), anyString(), isNull(), eq("EXTRACTIVE"), eq("meeting"), eq(12L));
        assertFalse(summary.getValue().isBlank(), "抽取式兜底必须给出非空 summary");
        assertTrue(summary.getValue().length() <= 200, "⑦ 预算：抽取式 summary 也受 200 字上限");
    }

    @Test
    void extractiveAlwaysProducesWhenNoModelIsAvailable() {
        assertTrue(extractiveOnlyService().structure(13L, TRANSCRIPT));

        ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), summary.capture(),
                anyString(), anyString(), isNull(), eq("EXTRACTIVE"), eq("meeting"), eq(13L));
        assertFalse(summary.getValue().isBlank());
        verifyNoInteractions(cloudModel, localModel);
    }

    @Test
    void blankTranscriptSkipsStructuringAndLeavesTierNull() {
        assertFalse(newService(true).structure(14L, "   "), "空 transcript（D-048）跳过结构化");

        verifyNoInteractions(jdbc, cloudModel, localModel);
    }

    @Test
    void disabledExtractiveStopsCascadeWithoutWritingAnything() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response("坏 JSON", "stop"));

        assertFalse(newService(false).structure(15L, TRANSCRIPT), "第三档被开关关掉时降级链耗尽 → 字段留空");

        // T3.8（K-31）：varargs never() 按"逐位 matcher"才不会空过——这里改为可靠断言：
        // jdbc 只发生 2 次 query（读模板 + T4.37a 读归属，均只读），除此之外**零交互**（失败路径零写库是真绿，
        // persist 若发生，verifyNoMoreInteractions 必红）
        verify(jdbc, times(1)).query(contains("COALESCE(template"),
                ArgumentMatchers.<RowMapper<String>>any(), eq(15L));
        verify(jdbc, times(1)).query(contains("SELECT user_id FROM task WHERE id = ?"),
                ArgumentMatchers.<RowMapper<Long>>any(), eq(15L));
        // P3-C2：结构化前多一次只读场景路由（scene_template 映射），不写库
        verify(jdbc, times(1)).query(contains("SELECT scene FROM task WHERE id = ?"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), eq(15L));
        verify(jdbc, times(1)).queryForList(TaskRuntimeModels.SELECT_TASK_MODELS, 15L);
        verifyNoMoreInteractions(jdbc);
    }

    @Test
    void fabricatedDeadlineAndOwnerAreNulledBeforePersist() {
        String transcript = "我们下周三再讨论这个问题。";
        String fabricated = "{\"summary\":\"讨论了问题\",\"keywords\":[],\"todos\":["
                + "{\"action\":\"再讨论这个问题\",\"owner\":\"李四\",\"deadline\":\"2023-04-15\"}]}";
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(fabricated, "stop"));

        newService(true).structure(16L, transcript);

        ArgumentCaptor<String> todosJson = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), todosJson.capture(),
                isNull(), eq("CLOUD"), eq("meeting"), eq(16L));
        assertTrue(todosJson.getValue().contains("\"deadline\":null"), "⑨ 原文没有 2023-04-15 → 置 null，实际："
                + todosJson.getValue());
        assertTrue(todosJson.getValue().contains("\"owner\":null"), "⑨ 原文没有'李四' → 置 null");
    }

    @Test
    void summaryTruncatedTo200CharsAndKeywordsTo10() throws Exception {
        String longSummary = "会".repeat(300);
        StringBuilder keywords = new StringBuilder("[");
        for (int i = 1; i <= 15; i++) {
            keywords.append(i == 1 ? "" : ",").append("\"词").append(i).append("\"");
        }
        keywords.append("]");
        String json = "{\"summary\":\"" + longSummary + "\",\"keywords\":" + keywords + ",\"todos\":[]}";
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(json, "stop"));

        newService(true).structure(17L, TRANSCRIPT);

        ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> keywordsJson = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), summary.capture(), keywordsJson.capture(),
                eq("[]"), isNull(), eq("CLOUD"), eq("meeting"), eq(17L));
        assertEquals(200, summary.getValue().length(), "⑦ 预算：summary 代码层截断 200 字");
        JsonNode parsed = mapper.readTree(keywordsJson.getValue());
        assertEquals(10, parsed.size(), "⑦ 预算：keywords 代码层截断 10 个");
    }

    @Test
    void usageDiagnosticsIncludeReasoningSlot() {
        ChatResponse withUsage = new ChatResponse(
                List.of(new Generation(new AssistantMessage(VALID_JSON),
                        ChatGenerationMetadata.builder().finishReason("stop").build())),
                ChatResponseMetadata.builder().usage(new DefaultUsage(10, 20, 30)).build());

        String usage = StructuringService.usageOf(withUsage);

        assertTrue(usage.contains("prompt=10"), "⑥ 诊断要带 prompt tokens，实际：" + usage);
        assertTrue(usage.contains("reasoning=null"), "⑥ 诊断要带 reasoning tokens 槽位（原生 usage 缺失时为 null）");
    }

    @Test
    void todosTruncatedTo20WhenModelOverProduces() {
        // P6-P0C：排序层会合并同主题（2-gram Jaccard ≥0.65）条目，夹具必须用 25 条互不同主题的 action；
        // 同时每条 action 都要在 transcript 里有依据（D-076），否则会先被 grounding 过滤，测不到 F-5 截断。
        String[] actions = {"整理材料", "整理方案", "整理报告", "整理纪要", "整理预算",
                "整理排期", "整理名单", "整理合同", "整理发票", "整理报价",
                "整理渠道", "整理文案", "整理配图", "整理脚本", "整理工单",
                "整理需求", "整理数据", "整理表格", "整理日志", "整理视频",
                "整理封面", "整理标题", "整理评论", "整理问卷", "整理库存"};
        StringBuilder todos = new StringBuilder("[");
        for (int i = 0; i < actions.length; i++) {
            todos.append(i == 0 ? "" : ",").append("{\"action\":\"").append(actions[i]).append("\"}");
        }
        todos.append("]");
        String transcript = String.join("、", actions) + "，下周三截止。";
        String json = "{\"summary\":\"会议\",\"keywords\":[],\"todos\":" + todos + "}";
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(json, "stop"));

        newService(true).structure(18L, transcript);

        ArgumentCaptor<String> todosJson = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), todosJson.capture(),
                isNull(), eq("CLOUD"), eq("meeting"), eq(18L));
        assertEquals(20, todosJson.getValue().split("action", -1).length - 1,
                "F-5：代码层截断 20 条，实际：" + todosJson.getValue());
    }

    /** P6-P0C 集成：落库前按可交付性排序——模型先输出的纯沟通项必须排到可交付项之后。 */
    @Test
    void persistedTodosAreRankedByDeliverability() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(
                "{\"summary\":\"会议\",\"keywords\":[],\"todos\":["
                        + "{\"action\":\"群里同步进度\"},"
                        + "{\"action\":\"整理材料\",\"owner\":\"张三\",\"deadline\":\"下周三\"}]}", "stop"));

        newService(true).structure(20L, "群里同步进度。张三负责整理材料，下周三截止。");

        ArgumentCaptor<String> todosJson = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), todosJson.capture(),
                isNull(), eq("CLOUD"), eq("meeting"), eq(20L));
        assertTrue(todosJson.getValue().indexOf("整理材料") < todosJson.getValue().indexOf("群里同步进度"),
                "排序在落库收口生效，可交付项在前，实际：" + todosJson.getValue());
    }

    @Test
    void arrayArgumentsStayJsonArrays() {
        lenient().when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(
                "{\"summary\":\"会议\",\"todos\":[]}", "stop"));

        newService(true).structure(19L, TRANSCRIPT);

        verify(jdbc).update(contains("UPDATE task_result"), eq("会议"), eq("[]"), eq("[]"), isNull(), eq("CLOUD"), eq("meeting"), eq(19L));
    }

    // ---- T3.4 ④ JSON 抽取容错（云/本地共用） ----

    @Test
    void fencedJsonInsideProseIsExtractedBeforeParsing() {
        // ```json 围栏 + 前后散文：抽取成功 → 正常落库 CLOUD，而不是无谓降级（T3.3 证据行 98/101 的病）
        String raw = "好的，以下是结构化结果：\n```json\n" + VALID_JSON + "\n```\n希望有帮助。";
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(raw, "stop"));

        assertTrue(newService(true).structure(20L, TRANSCRIPT));

        verify(jdbc).update(contains("UPDATE task_result"), eq("会议讨论了材料整理"),
                anyString(), anyString(), anyString(), eq("CLOUD"), eq("meeting"), eq(20L));
    }

    @Test
    void proseWrappedJsonIsExtractedBeforeParsing() {
        // 无围栏、前后散文：从第一个 { 括号配对抽取
        String raw = "结构化结果如下：" + VALID_JSON + "，以上就是全部内容。";
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(raw, "stop"));

        assertTrue(newService(true).structure(21L, TRANSCRIPT));

        verify(jdbc).update(contains("UPDATE task_result"), eq("会议讨论了材料整理"),
                anyString(), anyString(), anyString(), eq("CLOUD"), eq("meeting"), eq(21L));
    }

    @Test
    void unextractableOutputStillDegrades() {
        // 反例（验收③）：{ 不闭合 → 抽取不到 → 按解析失败走降级，容错不许吞掉失败
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response("{\"summary\":\"没闭合", "stop"));

        assertTrue(newService(true).structure(22L, TRANSCRIPT));

        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), anyString(),
                isNull(), eq("EXTRACTIVE"), eq("meeting"), eq(22L));
    }

    // ---- T3.6 术语注入（glossary → 提示词，US-3 闭环） ----

    @Test
    void glossaryInjectionReachesThePrompt() {
        // 词表非空：注入段（含"术语表"与改写指令）必须真的进 Prompt 内容
        // T4.37a：归属按 task 行解析（stub SELECT user_id），inject 显式收 userId
        stubTaskOwner(30L, 1L);
        when(termSource.inject(1L)).thenReturn(new GlossaryTermSource.GlossaryInjection(
                "【术语表（原文说法 → 正确写法）】章总→张总", 1));
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        newService(true).structure(30L, TRANSCRIPT);

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(captor.capture());
        String prompt = captor.getValue().getContents();
        assertTrue(prompt.contains("术语表"), "注入段必须进提示词：" + prompt.substring(0, 120));
        assertTrue(prompt.contains("一律改用正确写法"), "改写指令必须进提示词");
        assertTrue(prompt.contains("章总→张总"), "词条必须进提示词");
        assertTrue(prompt.contains("\"summary\""), "JSON 结构约束原样保留（T3.6 不改字段定义）");
    }

    @Test
    void emptyGlossaryKeepsPromptByteIdentical() {
        // 空表回归判据：不注入任何内容——提示词里没有"术语表"字样（termSource 未打桩返回 null，同样按空处理）
        stubTaskOwner(31L, 1L);
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        newService(true).structure(31L, TRANSCRIPT);

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(captor.capture());
        assertFalse(captor.getValue().getContents().contains("术语表"), "空词表不得改变提示词");
        verify(termSource, times(1)).inject(1L);
    }

    /** T4.37a：stub 归属解析（SELECT user_id FROM task WHERE id = ?）+ 模板读取（避免 strict-stubbing 误报）。 */
    private void stubTaskOwner(long taskId, long userId) {
        when(jdbc.query(org.mockito.ArgumentMatchers.contains("SELECT user_id FROM task WHERE id = ?"),
                ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<Long>>any(), eq(taskId)))
                .thenReturn(List.of(userId));
        when(jdbc.query(org.mockito.ArgumentMatchers.contains("COALESCE(template"),
                ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<String>>any(), eq(taskId)))
                .thenReturn(List.of("meeting"));
    }

    // ---- T3.9 模板机制 ----

    @Test
    void structureReadsTemplateFromTaskResultAndUsesItsPrompt() {
        // task_result 里落了 course → 提示词必须切换到 course 模板（角色行/关注点都换）
        when(jdbc.query(contains("COALESCE(template"), ArgumentMatchers.<RowMapper<String>>any(), eq(40L)))
                .thenReturn(List.of("course"));
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        newService(true).structure(40L, TRANSCRIPT);

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(captor.capture());
        String prompt = captor.getValue().getContents();
        assertTrue(prompt.contains("课程场景重点写核心知识点"), "course 模板关注点必须进提示词：" + prompt.substring(0, 120));
        assertFalse(prompt.contains("会议纪要助手"), "course 不得复用 meeting 角色行");
    }

    @Test
    void missingTemplateRowFallsBackToMeeting() {
        // 旧任务 / task_result 无行（jdbc 未打桩返回空列表）→ 回落 meeting，结构化照常
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        newService(true).structure(41L, TRANSCRIPT);

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(captor.capture());
        assertTrue(captor.getValue().getContents().contains("会议纪要助手"), "查不到模板行必须回落 meeting");
    }

    @Test
    void persistSqlWritesTemplateWithTheValueUsedAndNeverNull() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        newService(true).structure(42L, TRANSCRIPT);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        // P6 卡片后 persist 追加了 ai_title / task.updated_at 两条独立 UPDATE → 捕获全部后挑主 UPDATE（含 ai_tier）
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), args.capture());
        String mainSql = null;
        Object[] mainArgs = null;
        for (int i = 0; i < sql.getAllValues().size(); i++) {
            if (sql.getAllValues().get(i).contains("ai_tier")) {
                mainSql = sql.getAllValues().get(i);
                mainArgs = args.getAllValues().get(i);
            }
        }
        assertTrue(mainSql != null, "persist 主 UPDATE 必须存在");
        assertTrue(mainSql.contains("summary") && mainSql.contains("ai_tier")
                        && mainSql.contains("keypoints") && mainSql.contains("template = ?"),
                "persist 更新 summary/keywords/todos/keypoints/ai_tier/template：" + mainSql);
        // T3.9 坑 3 的不变量在 T4.26 后仍成立：worker 路径写回读到的同一个值（templateOf 的 COALESCE 兜底，
        // 旧任务无行 → meeting），**永不写 NULL**；重跑路径写的是调用方已校验的显式值（见 explicitTemplate 用例）
        assertEquals("meeting", mainArgs[5], "worker 路径 template 原样写回，不得为 null 或漂移");
    }

    // ---- T3.8 测试补强：畸形 JSON 矩阵 + LOCAL 异常降级 ----

    @Test
    void localFailureCascadesToExtractiveWithoutRetryingSameTier() {
        // T3.8 三档矩阵补缺：CLOUD 不可用（provider 空）→ LOCAL 调用抛异常 → **不重试同一档**（times(1)）
        // → 降级 EXTRACTIVE，ai_tier 诚实落 EXTRACTIVE，任务不失败
        when(localProvider.getIfAvailable()).thenReturn(localModel);
        when(localModel.call(any(Prompt.class))).thenThrow(new RuntimeException("Ollama 进程崩溃"));

        assertTrue(newService(true).structure(50L, TRANSCRIPT));

        verify(localModel, times(1)).call(any(Prompt.class));
        ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), summary.capture(),
                anyString(), anyString(), isNull(), eq("EXTRACTIVE"), eq("meeting"), eq(50L));
        assertFalse(summary.getValue().isBlank(), "EXTRACTIVE 兜底必须产出非空 summary");
    }

    @Test
    void nonStringSummaryFailsParsingAndDegradesToExtractive() {
        // 畸形矩阵：summary 是 JSON 对象（非字符串）→ 解析失败 → 其余字段一起留空并降级，任务不失败
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(
                "{\"summary\":{\"text\":\"对象型 summary\"},\"keywords\":[],\"todos\":[]}", "stop"));

        assertTrue(newService(true).structure(51L, TRANSCRIPT));

        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), anyString(),
                isNull(), eq("EXTRACTIVE"), eq("meeting"), eq(51L));
    }

    @Test
    void keywordNonStringElementsAreCoercedOrDroppedNotFatal() {
        // 畸形矩阵：keywords 元素非字符串——数字被 asText 强转（"123"），对象/数组转空串被丢弃；其余照常
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(
                "{\"summary\":\"正常摘要\",\"keywords\":[123,{\"bad\":true},\"有效词\"],\"todos\":[]}", "stop"));

        assertTrue(newService(true).structure(52L, TRANSCRIPT));

        verify(jdbc).update(contains("UPDATE task_result"), eq("正常摘要"),
                eq("[\"123\",\"有效词\"]"), eq("[]"), isNull(), eq("CLOUD"), eq("meeting"), eq(52L));
    }

    @Test
    void todoMissingActionOrNonObjectElementIsDropped() {
        // 畸形矩阵：todos 元素缺 action / 元素是非对象（纯字符串）→ 该元素丢弃（宁缺毋滥），todos=[]，任务不失败
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(
                "{\"summary\":\"摘要\",\"keywords\":[],\"todos\":[{\"owner\":\"张三\",\"deadline\":\"下周三\"},\"纯文本\"]}",
                "stop"));

        assertTrue(newService(true).structure(53L, TRANSCRIPT));

        verify(jdbc).update(contains("UPDATE task_result"), eq("摘要"), anyString(),
                eq("[]"), isNull(), eq("CLOUD"), eq("meeting"), eq(53L));
    }

    @Test
    void truncatedJsonWithValidPrefixStillDegrades() {
        // 畸形矩阵：JSON 断在中间（合法前缀 + 截断）→ JsonExtractor 括号不闭合抽取不到 → 按解析失败降级
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(
                "{\"summary\":\"合法摘要\",\"keywords\":[\"关键词1\",", "stop"));

        assertTrue(newService(true).structure(54L, TRANSCRIPT));

        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), anyString(),
                isNull(), eq("EXTRACTIVE"), eq("meeting"), eq(54L));
    }

    // ---- T4.1 F-15：EXTRACTIVE 读词表（D-089） ----

    @Test
    void extractiveRouteReadsGlossaryAndCorrectsWrongTerms() {
        // 集成：EXTRACTIVE 路径必须调 terms(userId) 读词表；summary 来自原文句子（含错词"工作副盘"）
        // → 词表确定性替换为"工作复盘"后落库
        stubTaskOwner(60L, 1L);
        when(termSource.terms(1L)).thenReturn(List.of(new GlossaryTermSource.Term("工作副盘", "工作复盘")));
        // inject(1L) 未打桩 → null → 提示词不注入（CLOUD 才注入；EXTRACTIVE 走代码层替换）

        assertTrue(extractiveOnlyService().structure(60L, "我们本周要整理工作副盘并提交。"));

        verify(termSource, times(1)).terms(1L);
        ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), summary.capture(), anyString(),
                anyString(), isNull(), eq("EXTRACTIVE"), eq("meeting"), eq(60L));
        assertFalse(summary.getValue().contains("工作副盘"), "错词必须被词表纠正");
        assertTrue(summary.getValue().contains("工作复盘"), "实际落库：" + summary.getValue());
    }

    @Test
    void emptyGlossaryKeepsExtractiveOutputUnchanged() {
        // 词表空 → 替换零发生，EXTRACTIVE 输出保留原文写法（逐字节不变的 T3.6 同款回归判据）
        stubTaskOwner(61L, 1L);
        when(termSource.terms(1L)).thenReturn(List.of());

        assertTrue(extractiveOnlyService().structure(61L, "我们本周要整理工作副盘并提交。"));

        ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), summary.capture(), anyString(),
                anyString(), isNull(), eq("EXTRACTIVE"), eq("meeting"), eq(61L));
        assertTrue(summary.getValue().contains("工作副盘"), "无词表不得改变输出：" + summary.getValue());
    }

    // ---- T4.17（D-109）：keypoints 解析容错与预算 ----

    @Test
    void missingKeypointsPersistAsNullWithoutAffectingOtherFields() {
        // LLM 输出没有 keypoints（旧口径/没产要点）→ keypoints 落 null，summary/keywords/todos 照常落库，不降级
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON_NO_KEYPOINTS, "stop"));

        assertTrue(newService(true).structure(70L, TRANSCRIPT));

        verify(jdbc).update(contains("UPDATE task_result"),
                eq("会议讨论了材料整理"), eq("[\"材料整理\"]"),
                eq("[{\"action\":\"整理材料\",\"owner\":\"张三\",\"deadline\":\"下周三\"}]"),
                isNull(), eq("CLOUD"), eq("meeting"), eq(70L));
    }

    @Test
    void malformedKeypointsShapeBecomesNullWithoutDegrading() {
        // 畸形矩阵（D-109 核心）：keypoints 是字符串/对象（非数组）→ 置 null，**不整条降级**（仍 CLOUD 落库）
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(
                "{\"summary\":\"正常摘要\",\"keywords\":[],\"todos\":[],\"keypoints\":\"不是数组\"}", "stop"));

        assertTrue(newService(true).structure(71L, TRANSCRIPT));

        verify(jdbc).update(contains("UPDATE task_result"), eq("正常摘要"), eq("[]"), eq("[]"),
                isNull(), eq("CLOUD"), eq("meeting"), eq(71L));
    }

    @Test
    void objectKeypointsShapeAlsoBecomesNull() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(
                "{\"summary\":\"正常摘要\",\"keywords\":[],\"todos\":[],\"keypoints\":{\"title\":\"x\"}}", "stop"));

        assertTrue(newService(true).structure(72L, TRANSCRIPT));

        verify(jdbc).update(contains("UPDATE task_result"), eq("正常摘要"), eq("[]"), eq("[]"),
                isNull(), eq("CLOUD"), eq("meeting"), eq(72L));
    }

    @Test
    void keypointsTruncatedTo15WhenModelOverProduces() {
        StringBuilder kps = new StringBuilder("[");
        for (int i = 1; i <= 20; i++) {
            kps.append(i == 1 ? "" : ",").append("{\"title\":\"要点").append(i)
                    .append("\",\"detail\":\"第").append(i).append("条要点说明。\"}");
        }
        kps.append("]");
        String json = "{\"summary\":\"会议\",\"keywords\":[],\"todos\":[],\"keypoints\":" + kps + "}";
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(json, "stop"));

        newService(true).structure(73L, TRANSCRIPT);

        ArgumentCaptor<String> kpsJson = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), eq("会议"), eq("[]"), eq("[]"),
                kpsJson.capture(), eq("CLOUD"), eq("meeting"), eq(73L));
        assertEquals(15, kpsJson.getValue().split("\"title\"", -1).length - 1,
                "⑦ 预算：keypoints 代码层截断 15 条，实际：" + kpsJson.getValue());
    }

    @Test
    void blankTitleOrDetailKeypointElementsAreDropped() {
        // 畸形矩阵：元素缺 title / 缺 detail / 非对象 → 丢弃（宁缺毋滥）；有效条目保留
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(
                "{\"summary\":\"正常摘要\",\"keywords\":[],\"todos\":[],\"keypoints\":["
                        + "{\"title\":\"只有标题\"},{\"detail\":\"只有说明\"},\"纯文本\","
                        + "{\"title\":\"有效要点\",\"detail\":\"这条有标题也有说明。\"}]}", "stop"));

        newService(true).structure(74L, TRANSCRIPT);

        ArgumentCaptor<String> kpsJson = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), eq("正常摘要"), eq("[]"), eq("[]"),
                kpsJson.capture(), eq("CLOUD"), eq("meeting"), eq(74L));
        assertEquals("[{\"title\":\"有效要点\",\"detail\":\"这条有标题也有说明。\"}]", kpsJson.getValue(),
                "无效条目丢弃、有效条目保留，实际：" + kpsJson.getValue());
    }

    /** T4.16b/D-107：摘要句边界截断——不再切半句。 */
    @Test
    void truncateSummaryKeepsShortTextUntouched() {
        assertEquals("不到两百字。", StructuringService.truncateSummary("不到两百字。"));
    }

    @Test
    void truncateSummaryCutsAtLastSentenceEndWithinLimit() {
        // 201 字、index 179 处是句号 → 截到句号（含），输出 180 字且以句号结尾
        StringBuilder sb = new StringBuilder();
        sb.append("前".repeat(179)).append('。');
        sb.append("后".repeat(21)); // 总长 201
        assertEquals(201, sb.length());
        String out = StructuringService.truncateSummary(sb.toString());
        assertEquals(180, out.length());
        assertTrue(out.endsWith("。"), "必须以句末标点结尾，不得腰斩：" + out);
    }

    @Test
    void truncateSummaryFallsBackToHardCutWhenNoSentenceEnd() {
        String out = StructuringService.truncateSummary("字".repeat(201)); // 200 内无句末标点
        assertEquals(200, out.length());
    }

    @Test
    void truncateSummaryKeepsExactly200() {
        String s = "句".repeat(200);
        assertEquals(s, StructuringService.truncateSummary(s));
    }

    /* ===== T4.26（F-17）：显式模板重跑——提示词用显式值、persist 把 template 一并写 ===== */

    @Test
    void explicitTemplateGoesToPromptAndPersistsIt() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        assertTrue(newService(true).structure(16L, TRANSCRIPT, "course"));

        // 提示词携带显式模板（course 的角色行是课程特有文案，meeting 不是）；不再读落库 templateOf
        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(promptCaptor.capture());
        assertTrue(promptCaptor.getValue().getContents().contains("你是课程笔记助手"),
                "提示词必须由显式模板 course 驱动（课程角色行）");
        assertFalse(promptCaptor.getValue().getContents().contains("核心观点、论据/例子"),
                "不得仍是默认 meeting 模板的 summary 规则");
        verify(jdbc, never()).query(contains("COALESCE(template"),
                ArgumentMatchers.<RowMapper<String>>any(), eq(16L));
        // persist 落新结果 + template（第 6 个绑定参数）
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), args.capture());
        String mainSql = null;
        Object[] mainArgs = null;
        for (int i = 0; i < sql.getAllValues().size(); i++) {
            if (sql.getAllValues().get(i).contains("ai_tier")) {
                mainSql = sql.getAllValues().get(i);
                mainArgs = args.getAllValues().get(i);
            }
        }
        assertTrue(mainSql != null && mainSql.contains("template = ?"), "persist 必须写 template 列");
        assertEquals("course", mainArgs[5], "template 是第 6 个绑定参数");
    }

    /* ---- T4.115/C8：超长稿分段摘要 ---- */

    /** 超长稿：N 段 → **恰 N+1 次** LLM 调用（每段 1 次 + 合并 1 次）；阈值内路径调用次数与今天一致（1 次）。 */
    @Test
    void longTranscriptMakesExactlyNPlusOneCalls() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));
        // 3 个段落各 100 字（阈值 200 → 3 段 + 合并 = 4 次；总长必须 > 200 才触发分段）
        String text = para(1) + "\n\n" + para(2) + "\n\n" + para(3);

        assertTrue(newService(true, 200).structure(21L, text));
        verify(cloudModel, times(4)).call(any(Prompt.class));

        // 对照：同素材阈值 0（关闭）→ 走原路径恰 1 次
        org.mockito.Mockito.clearInvocations(cloudModel);
        assertTrue(newService(true, 0).structure(22L, text));
        verify(cloudModel, times(1)).call(any(Prompt.class));
        // 阈值内（文本比阈值短）也恰 1 次
        org.mockito.Mockito.clearInvocations(cloudModel);
        assertTrue(newService(true, 8000).structure(23L, text));
        verify(cloudModel, times(1)).call(any(Prompt.class));
    }

    /** 段失败跳过：第 2 段返回垃圾 → 该段重试降档后仍无产出即跳过；合并仍执行（N 段中成功的 2 段 + 合并）。 */
    @Test
    void failedPartIsSkippedMergeStillRuns() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class)))
                .thenReturn(response(VALID_JSON, "stop"))      // 段 1
                .thenReturn(response("不是 JSON 的散文输出", "stop")) // 段 2（解析失败）
                .thenReturn(response(VALID_JSON, "stop"))      // 段 3
                .thenReturn(response(VALID_JSON, "stop"));     // 合并

        String text = para(1) + "\n\n" + para(2) + "\n\n" + para(3);
        assertTrue(newService(true, 200).structure(24L, text), "段失败跳过，任务仍 DONE 且落库");
        verify(cloudModel, times(4)).call(any(Prompt.class));
    }

    /** 合并失败 → 退化为拼接截断：summary ≤200 字、keywords 去重前 10、仍落库且任务成功。 */
    @Test
    void mergeFailureFallsBackToJoinAndTruncate() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        // 2 段都成功；合并两次都返回垃圾（CLOUD 一档，无降档可用）
        when(cloudModel.call(any(Prompt.class)))
                .thenReturn(response(VALID_JSON, "stop"))
                .thenReturn(response(VALID_JSON, "stop"))
                .thenReturn(response("仍然不是 JSON", "stop"));

        String text = para(1) + "\n\n" + para(2);
        assertTrue(newService(true, 200).structure(25L, text));
        // 2 段 + 1 次合并 = 3 次调用（合并失败不再无限重试）
        verify(cloudModel, times(3)).call(any(Prompt.class));
        // 落库：summary = 两段「会议讨论了材料整理」拼接后截断（≤200），keywords 去重
        ArgumentCaptor<String> summaryCap = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), summaryCap.capture(),
                ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.any(),
                eq("CLOUD"), eq("meeting"), eq(25L));
        assertTrue(summaryCap.getValue().contains("会议讨论了材料整理"), "拼接结果含各段 summary");
        assertTrue(summaryCap.getValue().length() <= 200, "拼接后按 200 字截断");
        assertFalse(summaryCap.getValue().contains("{\"summary\""), "不把段 JSON 原样当摘要");
    }

    /** 真栈回归（T4.115 F 场景真栈暴露）：段按 partInstruction 返回 {summary,keywords} 无 todos →
     *  宽松解析（requireTodos=false）成功，N+1 次调用全部产出；合并走完整 parse，todos 正常落库。 */
    @Test
    void partWithoutTodosStillParses() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        String partJson = "{\"summary\":\"本段要点摘要\",\"keywords\":[\"关键词\"]}";
        when(cloudModel.call(any(Prompt.class)))
                .thenReturn(response(partJson, "stop"))     // 段 1（无 todos——真栈 LLM 的实际行为）
                .thenReturn(response(partJson, "stop"))     // 段 2
                .thenReturn(response(VALID_JSON, "stop"));  // 合并（完整 JSON 含 todos）

        String text = para(1) + "\n\n" + para(2);
        assertTrue(newService(true, 200).structure(26L, text), "段无 todos 不应导致全段失败");
        verify(cloudModel, times(3)).call(any(Prompt.class));
        ArgumentCaptor<String> summaryCap = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), summaryCap.capture(),
                ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.any(),
                eq("CLOUD"), eq("meeting"), eq(26L));
        assertTrue(summaryCap.getValue().contains("会议讨论了材料整理"), "落库 summary 来自合并结果");
    }

    /** T4.115 返工 B2：合并结果与主路径同规则过 D-076 依据校验——素材含依据原文 → todos 保留（非豁免路径）。 */
    @Test
    void mergedTodosGoThroughGrounding() {
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class)))
                .thenReturn(response(VALID_JSON, "stop"))   // 段 1
                .thenReturn(response(VALID_JSON, "stop"))   // 段 2
                .thenReturn(response(VALID_JSON, "stop"));  // 合并
        // 素材嵌入 todos 依据原文（张三/整理材料/下周三），总长 > 阈值 200 → 分段
        String text = para(1) + "\n\n" + TRANSCRIPT + "\n\n" + para(2);

        assertTrue(newService(true, 200).structure(27L, text));
        ArgumentCaptor<String> todosJson = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result"), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), todosJson.capture(), ArgumentMatchers.any(),
                eq("CLOUD"), eq("meeting"), eq(27L));
        assertTrue(todosJson.getValue().contains("整理材料"), "action 有原文依据 → 保留");
        assertTrue(todosJson.getValue().contains("\"deadline\":\"下周三\""), "deadline 有原文依据 → 保留");
    }

    /* ===== P2-C3：执行侧按任务模型 + 单向下调 + usage 实际模型 ===== */

    /** 任务行存在且选了 pro：每次请求的 ChatOptions.model 必须是任务模型（不是全局 LLM_MODEL）。 */
    @Test
    void taskSelectionInjectsModelIntoRequest() {
        stubTaskModels(80L, "deepseek/deepseek-v4-pro");
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        assertTrue(newService(true).structure(80L, TRANSCRIPT));

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(captor.capture());
        OpenAiChatOptions options = (OpenAiChatOptions) captor.getValue().getOptions();
        assertEquals("deepseek-v4-pro", options.getModel(), "任务选 pro → 本次请求 model=deepseek-v4-pro");
    }

    /** pro 失败 → 只允许 flash，绝不升档；usage 快照记录实际 flash（账单按实际模型）。 */
    @Test
    void proFailureFallsDownToFlashOnly() {
        stubTaskModels(81L, "deepseek/deepseek-v4-pro");
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            String model = ((OpenAiChatOptions) prompt.getOptions()).getModel();
            if ("deepseek-v4-pro".equals(model)) {
                throw new RuntimeException("500 pro down");
            }
            return response(VALID_JSON, "stop");
        });

        UsageMeter.begin(81L);
        UsageSnapshot usage;
        try {
            assertTrue(newService(true).structure(81L, TRANSCRIPT));
            usage = UsageMeter.finish();
        } finally {
            UsageMeter.clear();
        }

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel, times(2)).call(captor.capture());
        assertEquals("deepseek-v4-pro", ((OpenAiChatOptions) captor.getAllValues().get(0).getOptions()).getModel());
        assertEquals("deepseek-flash", ((OpenAiChatOptions) captor.getAllValues().get(1).getOptions()).getModel(),
                "pro 失败只下调到 flash，不升档");
        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), anyString(), any(),
                eq("CLOUD"), eq("meeting"), eq(81L));
        assertEquals("deepseek-flash", usage.llmModel(), "usage 记录实际产出的 flash");
        assertEquals(2, usage.llmCalls());
    }

    /** flash 失败 → 直接 EXTRACTIVE，不再调 pro（任何路径不得升档）。 */
    @Test
    void flashFailureFallsToExtractiveWithoutUpgrade() {
        stubTaskModels(82L, "deepseek/deepseek-flash");
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenThrow(new RuntimeException("flash down"));

        assertTrue(newService(true).structure(82L, TRANSCRIPT));

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel, times(1)).call(captor.capture());
        assertEquals("deepseek-flash", ((OpenAiChatOptions) captor.getValue().getOptions()).getModel());
        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), anyString(),
                isNull(), eq("EXTRACTIVE"), eq("meeting"), eq(82L));
    }

    /** 纯离线（task.llm_model=NULL）：即使云档可用也不发起任何 LLM 调用，直接抽取式。 */
    @Test
    void offlineTaskNeverCallsLlmEvenWhenCloudAvailable() {
        stubTaskModels(83L, null);

        assertTrue(newService(true).structure(83L, TRANSCRIPT));

        verifyNoInteractions(cloudModel, localModel);
        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), anyString(),
                isNull(), eq("EXTRACTIVE"), eq("meeting"), eq(83L));
    }

    /** 任务选 pro 且成功：usage 快照的 llmModel = pro（正常路径账单按 pro 价）。 */
    @Test
    void successfulProCallRecordsActualModelInUsage() {
        stubTaskModels(84L, "deepseek/deepseek-v4-pro");
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        UsageMeter.begin(84L);
        UsageSnapshot usage;
        try {
            assertTrue(newService(true).structure(84L, TRANSCRIPT));
            usage = UsageMeter.finish();
        } finally {
            UsageMeter.clear();
        }

        assertEquals("deepseek-v4-pro", usage.llmModel());
        assertEquals(1, usage.llmCalls());
    }

    /** stub 任务模型两列（P2-C3 执行计划来源）；llmModel=null 表示纯离线。 */
    private void stubTaskModels(long taskId, String llmModel) {
        java.util.Map<String, Object> row = new java.util.HashMap<>();
        row.put("asr_model", "local/faster-whisper-small");
        row.put("llm_model", llmModel);
        when(jdbc.queryForList(TaskRuntimeModels.SELECT_TASK_MODELS, taskId)).thenReturn(List.of(row));
    }

    /* ===== P6 卡片：AI 标题（keypoints[0].title 优先，否则 summary 第一分句；≤30 字） ===== */

    private static StructuringResult resultWith(String summary, List<StructuringResult.KeyPoint> keypoints) {
        return new StructuringResult(summary, List.of(), List.of(), keypoints, null, AiTier.CLOUD);
    }

    @Test
    void aiTitlePrefersFirstKeypointTitleAndCapsAtThirtyChars() {
        assertEquals("材料整理", StructuringService.aiTitleOf(
                resultWith("摘要第一句。第二句。", List.of(new StructuringResult.KeyPoint("材料整理", "细节")))));
        String longTitle = "标".repeat(40);
        assertEquals(longTitle.substring(0, 30), StructuringService.aiTitleOf(
                resultWith("摘要第一句。", List.of(new StructuringResult.KeyPoint(longTitle, "细节")))),
                "keypoint 标题超 30 字硬截，不补省略号");
    }

    @Test
    void aiTitleFallsBackToFirstSummarySentence() {
        assertEquals("会议讨论了材料整理", StructuringService.aiTitleOf(
                resultWith("会议讨论了材料整理。随后确认下周三截止。", null)), "无 keypoints → summary 第一分句");
        assertEquals("会议讨论了材料整理", StructuringService.aiTitleOf(
                resultWith("会议讨论了材料整理。", List.of())), "空 keypoints 列表同样回退 summary");
        assertEquals("没有句界的一段摘要", StructuringService.aiTitleOf(
                resultWith("没有句界的一段摘要", null)), "无句界取全文");
        assertEquals("换行也算分句", StructuringService.aiTitleOf(
                resultWith("换行也算分句\n第二行", null)), "换行 = 句界");
    }

    @Test
    void aiTitleIsNullWhenNothingUsable() {
        assertNull(StructuringService.aiTitleOf(null), "无结果 → null（不落库）");
        assertNull(StructuringService.aiTitleOf(resultWith("   ", null)), "空白 summary → null");
        assertNull(StructuringService.aiTitleOf(resultWith("。开头就是标点", null)), "首分句为空 → null（不写空串）");
    }
}
