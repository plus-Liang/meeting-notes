package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3-C2：结构化按 task.scene 路由 scene_template，落 {@code task_result.scene_output}。
 * 覆盖：课程五段（无 exercises）、短视频四段 + D-268 全文去禁词、generic 派生、meeting 回归（提示词不变、清旧场景结果）、
 * 旧任务（scene=NULL）不碰 scene_output、坏输出不 500（走既有降级链）。
 */
@ExtendWith(MockitoExtension.class)
class StructuringServiceSceneTest {

    private static final long TASK_ID = 7L;
    private static final String TRANSCRIPT = "这一节我们来看一元二次方程，例题和公式都要掌握。";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String COURSE_SCHEMA = """
            {"type":"object","properties":{
              "outline":{"type":"array","items":{"type":"string"}},
              "keypoints":{"type":"array","items":{"type":"string"}},
              "definitions":{"type":"array","items":{"type":"string"}},
              "examples":{"type":"array","items":{"type":"string"}},
              "glossary":{"type":"array","items":{"type":"string"}}}}
            """;

    private static final String SHORTVIDEO_SCHEMA = """
            {"type":"object","properties":{
              "core_viewpoints":{"type":"array","items":{"type":"string"}},
              "arguments":{"type":"array","items":{"type":"string"}},
              "actions":{"type":"array","items":{"type":"string"}},
              "one_line_summary":{"type":"string"}}}
            """;

    private static final String GENERIC_SCHEMA = """
            {"type":"object","properties":{
              "summary":{"type":"string"},
              "keypoints":{"type":"array","items":{"type":"string"}},
              "todos":{"type":"array","items":{"type":"string"}}}}
            """;

    @Mock
    private ChatModel cloudModel;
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

    private StructuringService newService() {
        AiStructuringRouter router = new AiStructuringRouter(true, false, false, "", probe);
        return new StructuringService(cloudProvider, localProvider, router, new TodoService(), termSource, jdbc,
                true, 8000, null);
    }

    private void stubContext(String scene, String template) {
        when(jdbc.query(contains("COALESCE(template"), ArgumentMatchers.<RowMapper<String>>any(), eq(TASK_ID)))
                .thenReturn(List.of(template));
        when(jdbc.query(contains("SELECT scene FROM task WHERE id = ?"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), eq(TASK_ID))).thenReturn(scene);
        when(jdbc.query(contains("SELECT user_id FROM task WHERE id = ?"),
                ArgumentMatchers.<RowMapper<Long>>any(), eq(TASK_ID))).thenReturn(List.of(1L));
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
    }

    private void stubSchema(String scene, String schema) {
        when(jdbc.query(contains("SELECT output_schema::text FROM scene_template"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), eq(scene))).thenReturn(schema);
    }

    private static ChatResponse response(String text) {
        Generation generation = new Generation(new AssistantMessage(text),
                ChatGenerationMetadata.builder().finishReason("stop").build());
        return new ChatResponse(List.of(generation));
    }

    /** 抓 update：主结构化 + scene_output（P6 卡片后还多了 ai_title / task.updated_at 两条，按 SQL 过滤）。 */
    private String sceneOutputJson() {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), args.capture());
        List<String> statements = sql.getAllValues();
        for (int i = 0; i < statements.size(); i++) {
            if (statements.get(i).contains("SET scene_output")) {
                Object value = args.getAllValues().get(i)[0];
                return value == null ? null : value.toString();
            }
        }
        return null;
    }

    private String mainArg(int argIndex) {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), args.capture());
        List<String> statements = sql.getAllValues();
        for (int i = 0; i < statements.size(); i++) {
            if (statements.get(i).contains("ai_tier")) {
                return String.valueOf(args.getAllValues().get(i)[argIndex]);
            }
        }
        throw new AssertionError("persist 主 UPDATE 不存在");
    }

    @Test
    void courseScenePersistsSchemaFieldsAndDropsExercises() throws Exception {
        stubContext("course", "meeting");
        stubSchema("course", COURSE_SCHEMA);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response("""
                {"summary":"这一节讲一元二次方程。","keywords":["判别式"],"todos":[],
                 "keypoints":[{"title":"判别式","detail":"用于判断根的情况。"}],
                 "scene_output":{"outline":["定义","判别式"],"keypoints":["判别式"],
                   "definitions":["ax²+bx+c=0"],"examples":["x²-2x-3=0"],"glossary":["判别式：b²-4ac"],
                   "exercises":["默认不该出现的题目"]}}
                """));

        assertTrue(newService().structure(TASK_ID, TRANSCRIPT));

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(promptCaptor.capture());
        String prompt = promptCaptor.getValue().getContents();
        assertTrue(prompt.contains("课程笔记助手"), "课程场景覆盖摘要模板");
        assertTrue(prompt.contains("- outline：") && prompt.contains("- glossary："), "提示词按 schema 生成字段清单");
        assertTrue(prompt.contains("不要输出 exercises"), "默认不出题（D-269）");

        String sceneJson = sceneOutputJson();
        assertNotNull(sceneJson, "课程必须写 scene_output");
        JsonNode scene = MAPPER.readTree(sceneJson);
        assertEquals(List.of("outline", "keypoints", "definitions", "examples", "glossary"),
                fieldNames(scene), "scene_output 只保留 schema 内字段");
        assertFalse(scene.has("exercises"), "模型多给的 exercises 必须丢弃");
    }

    @Test
    void shortvideoSceneHasFourSegmentsAndNoD268ForbiddenWordsAnywhere() throws Exception {
        stubContext("shortvideo", "meeting");
        stubSchema("shortvideo", SHORTVIDEO_SCHEMA);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response("""
                {"summary":"这个视频值得收藏，观点清晰。","keywords":["值得收藏"],"todos":[],
                 "keypoints":[{"title":"值得一看","detail":"这个内容不值得收藏。"}],
                 "scene_output":{"core_viewpoints":["我觉得值得收藏"],"arguments":["举例说明"],
                   "actions":["可以马上试试"],"one_line_summary":"值得收藏的视频"}}
                """));

        assertTrue(newService().structure(TASK_ID, TRANSCRIPT));

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(promptCaptor.capture());
        assertTrue(promptCaptor.getValue().getContents().contains("短视频拆解助手"), "短视频场景覆盖摘要模板");
        assertTrue(promptCaptor.getValue().getContents().contains("D-268"), "提示词声明 D-268");

        String sceneJson = sceneOutputJson();
        assertNotNull(sceneJson);
        JsonNode scene = MAPPER.readTree(sceneJson);
        assertEquals(List.of("core_viewpoints", "arguments", "actions", "one_line_summary"),
                fieldNames(scene), "短视频固定四段");
        assertFalse(sceneJson.contains("值得"), "D-268：scene_output 全文不得出现「值得」：" + sceneJson);

        String summary = mainArg(0);
        assertFalse(summary.contains("值得"), "D-268：summary 也不得出现「值得」：" + summary);
        String keywords = mainArg(1);
        assertFalse(keywords.contains("值得"), "D-268：keywords 也不得出现「值得」：" + keywords);
        String keypoints = mainArg(3);
        assertFalse(keypoints.contains("值得"), "D-268：keypoints 也不得出现「值得」：" + keypoints);
    }

    @Test
    void genericSceneDerivesSceneOutputFromExistingFieldsWithoutExtraPrompt() throws Exception {
        stubContext("generic", "meeting");
        stubSchema("generic", GENERIC_SCHEMA);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response("""
                {"summary":"材料整理讨论。","keywords":["材料"],"todos":[{"action":"整理材料"}],
                 "keypoints":[{"title":"材料整理","detail":"由张三负责整理材料。"}]}
                """));

        assertTrue(newService().structure(TASK_ID, TRANSCRIPT));

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(promptCaptor.capture());
        assertFalse(promptCaptor.getValue().getContents().contains("scene_output"),
                "generic 不额外要求模型输出（由既有四字段派生）");

        JsonNode scene = MAPPER.readTree(sceneOutputJson());
        assertEquals(List.of("summary", "keypoints", "todos"), fieldNames(scene));
        assertEquals("材料整理讨论。", scene.get("summary").asText());
        assertEquals("材料整理", scene.get("keypoints").get(0).asText());
        assertEquals("整理材料", scene.get("todos").get(0).asText());
    }

    @Test
    void meetingSceneKeepsPromptByteIdenticalAndClearsStaleSceneOutput() throws Exception {
        stubContext("meeting", "meeting");
        when(cloudModel.call(any(Prompt.class))).thenReturn(response("""
                {"summary":"会议讨论了材料整理。","keywords":["材料整理"],
                 "todos":[{"action":"整理材料","owner":"张三","deadline":"下周三"}],
                 "keypoints":[{"title":"材料整理","detail":"由张三负责整理材料，下周三截止。"}]}
                """));

        assertTrue(newService().structure(TASK_ID, TRANSCRIPT));

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(promptCaptor.capture());
        String prompt = promptCaptor.getValue().getContents();
        assertEquals(StructuringPrompt.build(TRANSCRIPT, "", "meeting"), prompt,
                "meeting 提示词与 C2 之前逐字节一致（回归不变量）");
        assertNull(sceneOutputJson(), "meeting 不写 scene_output；重跑时清掉旧值");
        verify(jdbc, never()).query(contains("SELECT output_schema::text FROM scene_template"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), any());
    }

    @Test
    void contentFirstRunSkipsSceneRoutingSoAutoCourseNeverOverridesContentSummary() throws Exception {
        // P6 内容优先：落库模板 content 且非显式重跑 → 即便任务被识别成 course，也不 route scene_template
        when(jdbc.query(contains("COALESCE(template"), ArgumentMatchers.<RowMapper<String>>any(), eq(TASK_ID)))
                .thenReturn(List.of("content"));
        when(jdbc.query(contains("SELECT user_id FROM task WHERE id = ?"),
                ArgumentMatchers.<RowMapper<Long>>any(), eq(TASK_ID))).thenReturn(List.of(1L));
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response("""
                {"summary":"按内容整理的核心结论。","keywords":["结论"],"todos":[],
                 "keypoints":[{"title":"核心结论","detail":"只提炼内容本身。"}]}
                """));

        assertTrue(newService().structure(TASK_ID, TRANSCRIPT));

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(promptCaptor.capture());
        String prompt = promptCaptor.getValue().getContents();
        assertTrue(prompt.contains("你是内容整理助手"), "首次生成必须用 content 提示词");
        assertFalse(prompt.contains("课程笔记助手"), "不得被自动识别的 course 覆盖");
        assertFalse(prompt.contains("scene_output"), "content 首次不要求场景字段");
        verify(jdbc, never()).query(contains("SELECT scene FROM task WHERE id = ?"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), any());
        verify(jdbc, never()).query(contains("SELECT output_schema::text FROM scene_template"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), any());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc, org.mockito.Mockito.atLeastOnce()).update(sql.capture(), args.capture());
        int mainIdx = -1;
        for (int i = 0; i < sql.getAllValues().size(); i++) {
            if (sql.getAllValues().get(i).contains("ai_tier")) { mainIdx = i; }
        }
        assertTrue(mainIdx >= 0, "persist 主 UPDATE 必须存在");
        assertFalse(sql.getAllValues().get(mainIdx).contains("SET scene_output"), "content 首次不得写 scene_output");
        assertEquals("content", args.getAllValues().get(mainIdx)[5], "落库模板仍是 content");
    }

    @Test
    void explicitRestructureStillRoutesSceneAndPersistsRequestedTemplate() throws Exception {
        // 用户重新生成 course：显式模板优先（template=course），scene 路由仍生效（产出 course scene_output）
        when(jdbc.query(contains("SELECT scene FROM task WHERE id = ?"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), eq(TASK_ID))).thenReturn("course");
        when(jdbc.query(contains("SELECT user_id FROM task WHERE id = ?"),
                ArgumentMatchers.<RowMapper<Long>>any(), eq(TASK_ID))).thenReturn(List.of(1L));
        stubSchema("course", COURSE_SCHEMA);
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response("""
                {"summary":"课程化的核心结论。","keywords":["判别式"],"todos":[],
                 "keypoints":[{"title":"判别式","detail":"用于判断根的情况。"}],
                 "scene_output":{"outline":["定义"],"keypoints":["判别式"],"definitions":[],
                   "examples":[],"glossary":[]}}
                """));

        assertTrue(newService().structure(TASK_ID, TRANSCRIPT, "course"));

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(cloudModel).call(promptCaptor.capture());
        assertTrue(promptCaptor.getValue().getContents().contains("课程笔记助手"), "显式 course 必须用课程提示词");
        assertNotNull(sceneOutputJson(), "显式重跑仍按 scene 产 scene_output");
        assertEquals("course", mainArg(5), "persist 落的是用户选择的 course");
        assertEquals("课程化的核心结论。", mainArg(0), "重跑后 summary 以新输出覆盖旧值（不是原样不动）");
    }

    @Test
    void oldTaskWithoutSceneNeverTouchesSceneOutputAndBadJsonStillDegrades() throws Exception {
        stubContext(null, "meeting");
        when(cloudModel.call(any(Prompt.class))).thenReturn(response("坏 JSON"));

        assertTrue(newService().structure(TASK_ID, TRANSCRIPT), "坏 JSON 走既有降级/extractive，任务不失败");

        verify(jdbc, never()).update(contains("SET scene_output"), any(), any());
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
