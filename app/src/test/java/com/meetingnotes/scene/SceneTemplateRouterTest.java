package com.meetingnotes.scene;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P3-C2：task.scene → scene_template(scene, version=1, enabled) 路由（课程/短视频/generic/meeting/旧任务/坏模板）。 */
@ExtendWith(MockitoExtension.class)
class SceneTemplateRouterTest {

    private static final long TASK_ID = 7L;
    private static final String COURSE_SCHEMA = """
            {"type":"object","properties":{
              "outline":{"type":"array","items":{"type":"string"}},
              "glossary":{"type":"array","items":{"type":"string"}}}}
            """;

    @Mock
    private JdbcTemplate jdbc;

    private SceneTemplateRouter router() {
        return new SceneTemplateRouter(jdbc, new ObjectMapper());
    }

    private void stubScene(String scene) {
        when(jdbc.query(contains("SELECT scene FROM task WHERE id = ?"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), eq(TASK_ID))).thenReturn(scene);
    }

    private void stubSchema(String scene, String schema) {
        when(jdbc.query(contains("SELECT output_schema::text FROM scene_template"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), eq(scene))).thenReturn(schema);
    }

    @Test
    void courseSceneLoadsVersionOneEnabledSchemaAndOverridesPromptTemplate() {
        stubScene("course");
        stubSchema("course", COURSE_SCHEMA);

        SceneTemplateRouter.Binding binding = router().resolve(TASK_ID);

        assertNotNull(binding);
        assertEquals("course", binding.scene());
        assertEquals("course", binding.promptTemplate(), "课程场景覆盖摘要模板（场景信号强于文件名）");
        assertNotNull(binding.schema());
        assertEquals(2, binding.schema().fields().size());
    }

    @Test
    void genericUsesSchemaButKeepsStoredTemplate() {
        stubScene("generic");
        stubSchema("generic", "{\"type\":\"object\",\"properties\":{\"summary\":{\"type\":\"string\"}}}");

        SceneTemplateRouter.Binding binding = router().resolve(TASK_ID);

        assertNotNull(binding);
        assertNull(binding.promptTemplate(), "generic 不覆盖摘要模板（C1 权宜 meeting 保持）");
        assertNotNull(binding.schema());
    }

    @Test
    void meetingKeepsLegacyBehaviorAndDoesNotLoadSchema() {
        stubScene("meeting");

        SceneTemplateRouter.Binding binding = router().resolve(TASK_ID);

        assertNotNull(binding);
        assertNull(binding.schema(), "meeting 可选写 scene_output，本卡不写");
        assertNull(binding.promptTemplate());
        verify(jdbc, never()).query(contains("SELECT output_schema::text FROM scene_template"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), ArgumentMatchers.<Object>any());
    }

    @Test
    void nullSceneOrResetTaskIsNotRouted() {
        stubScene(null);

        assertNull(router().resolve(TASK_ID), "旧任务 scene=NULL → 完全保持 C2 之前行为");
        verify(jdbc, never()).query(contains("SELECT output_schema::text FROM scene_template"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), ArgumentMatchers.<Object>any());
    }

    @Test
    void missingDisabledOrBrokenSchemaFallsBackToLegacyStructuring() {
        lenient().when(jdbc.query(contains("SELECT output_schema::text FROM scene_template"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), ArgumentMatchers.<Object>any()))
                .thenReturn(null);
        stubScene("course");
        assertNull(router().resolve(TASK_ID), "scene_template 缺行/停用 → 回退既有路径");

        lenient().when(jdbc.query(contains("SELECT output_schema::text FROM scene_template"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), eq("shortvideo")))
                .thenReturn("{坏 JSON");
        stubScene("shortvideo");
        assertNull(router().resolve(TASK_ID), "坏 output_schema → 回退既有路径，不炸结构化");
    }

    @Test
    void databaseFailureIsCaughtAndTreatedAsNoScene() {
        when(jdbc.query(contains("SELECT scene FROM task WHERE id = ?"),
                ArgumentMatchers.<ResultSetExtractor<String>>any(), eq(TASK_ID)))
                .thenThrow(new RuntimeException("DB 瞬时故障"));

        assertNull(router().resolve(TASK_ID));
    }
}