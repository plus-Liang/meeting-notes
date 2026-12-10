package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.scene.SceneOutputSchema;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3-C2：提示词里的 scene_output 一节**按 output_schema.properties 动态生成**——
 * 课程五段 + 禁止 exercises（D-269 默认不出题）、短视频四段 + D-268 禁词约束、
 * generic/meeting 不追加任何内容（提示词逐字节不变）。
 */
class SceneOutputPromptTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TRANSCRIPT = "这一节我们来看一元二次方程。";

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

    private static SceneOutputSchema schema(String scene, String json) throws Exception {
        return SceneOutputSchema.parse(scene, MAPPER.readTree(json));
    }

    @Test
    void courseSectionIsGeneratedFromSchemaPropertiesAndForbidsExercises() throws Exception {
        String prompt = StructuringPrompt.build(TRANSCRIPT, "", "course", schema("course", COURSE_SCHEMA));

        assertTrue(prompt.contains("scene_output"), "课程要额外输出 scene_output");
        for (String field : new String[]{"outline", "keypoints", "definitions", "examples", "glossary"}) {
            assertTrue(prompt.contains("- " + field + "："), "字段清单必须来自 schema：" + field);
        }
        assertTrue(prompt.contains("不要输出 exercises"), "D-269：默认不出题，提示词明确禁止");
        assertFalse(prompt.contains("\"exercises\""), "示例 JSON 不得包含 exercises 字段");
        assertTrue(prompt.contains("课程笔记助手"), "课程场景同时使用课程摘要模板");
    }

    @Test
    void shortvideoSectionCarriesD268ConstraintAndFourSegments() throws Exception {
        String prompt = StructuringPrompt.build(TRANSCRIPT, "", "shortvideo", schema("shortvideo", SHORTVIDEO_SCHEMA));

        for (String field : new String[]{"core_viewpoints", "arguments", "actions", "one_line_summary"}) {
            assertTrue(prompt.contains("- " + field + "："), "短视频四段必须进提示词：" + field);
        }
        assertTrue(prompt.contains("D-268"), "短视频提示词必须声明 D-268");
        assertTrue(prompt.contains("不得出现"), "禁词是禁止性约束");
        assertTrue(prompt.contains("短视频拆解助手"), "短视频场景同时使用短视频摘要模板");
    }

    @Test
    void genericAndMeetingDoNotAppendSceneSection() throws Exception {
        SceneOutputSchema generic = schema("generic",
                "{\"type\":\"object\",\"properties\":{\"summary\":{\"type\":\"string\"}}}");
        assertEquals("", SceneOutputPrompt.section(generic), "generic 由既有四字段派生，不额外要求模型输出");
        assertEquals(StructuringPrompt.build(TRANSCRIPT, "", "meeting"),
                StructuringPrompt.build(TRANSCRIPT, "", "meeting", generic),
                "generic schema 不改变 meeting 提示词（逐字节一致）");

        assertEquals("", SceneOutputPrompt.section(null), "无 schema 不追加");
        assertEquals(StructuringPrompt.build(TRANSCRIPT, "", "meeting"),
                StructuringPrompt.build(TRANSCRIPT, "", "meeting", null));
    }

    @Test
    void exampleJsonUsesSchemaFieldNamesAndTypes() throws Exception {
        String prompt = StructuringPrompt.build(TRANSCRIPT, "", "course", schema("course", COURSE_SCHEMA));
        assertTrue(prompt.contains("\"scene_output\": {"), "提示词带可照抄的示例");
        assertFalse(prompt.contains("\"one_line_summary\": \"一句话\""),
                "课程示例不包含短视频字段");
    }
}