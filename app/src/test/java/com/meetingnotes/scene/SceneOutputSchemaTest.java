package com.meetingnotes.scene;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3-C2：scene_template.output_schema → 字段白名单过滤（多余字段丢弃 / 类型不符丢弃 / 空结果 null）。
 * 锁定课程默认五段、短视频四段与 D-269「课程不产 exercises」。
 */
class SceneOutputSchemaTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String COURSE_SCHEMA = """
            {"type":"object","properties":{
              "outline":{"type":"array","items":{"type":"string"}},
              "keypoints":{"type":"array","items":{"type":"string"}},
              "definitions":{"type":"array","items":{"type":"string"}},
              "examples":{"type":"array","items":{"type":"string"}},
              "glossary":{"type":"array","items":{"type":"string"}}},
             "required":["outline","keypoints","definitions","examples","glossary"]}
            """;

    private static final String SHORTVIDEO_SCHEMA = """
            {"type":"object","properties":{
              "core_viewpoints":{"type":"array","items":{"type":"string"}},
              "arguments":{"type":"array","items":{"type":"string"}},
              "actions":{"type":"array","items":{"type":"string"}},
              "one_line_summary":{"type":"string"}},
             "required":["core_viewpoints","arguments","actions","one_line_summary"]}
            """;

    private static final String GENERIC_SCHEMA = """
            {"type":"object","properties":{
              "summary":{"type":"string"},
              "keypoints":{"type":"array","items":{"type":"string"}},
              "todos":{"type":"array","items":{"type":"string"}}},
             "required":["summary","keypoints","todos"]}
            """;

    private static SceneOutputSchema schema(String scene, String json) throws Exception {
        SceneOutputSchema parsed = SceneOutputSchema.parse(scene, MAPPER.readTree(json));
        assertNotNull(parsed, scene + " schema 应可解析");
        return parsed;
    }

    @Test
    void courseSchemaKeepsFiveFieldsInSchemaOrderAndNeverExercises() throws Exception {
        SceneOutputSchema schema = schema("course", COURSE_SCHEMA);

        assertEquals(List.of("outline", "keypoints", "definitions", "examples", "glossary"),
                schema.fields().stream().map(SceneOutputSchema.Field::name).toList(),
                "字段顺序 = schema properties 顺序（提示词/落库稳定）");
        assertTrue(schema.asksModelForOutput(), "课程需要模型额外产出 scene_output");

        JsonNode source = MAPPER.readTree("""
                {"summary":"课程摘要","outline":["大纲1","大纲2"],"keypoints":["知识点"],
                 "definitions":["定义"],"examples":["例子"],"glossary":["判别式：b²-4ac"],
                 "exercises":["默认不该有的题目"]}
                """);
        JsonNode filtered = schema.filter(source);

        assertNotNull(filtered);
        assertEquals(List.of("outline", "keypoints", "definitions", "examples", "glossary"),
                fieldNames(filtered), "只保留 schema 内字段，顺序按 schema");
        assertFalse(filtered.has("exercises"), "D-269：课程默认不产题目，schema 外字段必须丢弃");
        assertFalse(filtered.has("summary"), "schema 外的 summary 不写进 scene_output（顶层 summary 另有其字段）");
    }

    @Test
    void wrongTypesAreDroppedPerFieldWithoutFailingWholeOutput() throws Exception {
        SceneOutputSchema schema = schema("course", COURSE_SCHEMA);

        JsonNode source = MAPPER.readTree("""
                {"outline":"不是数组","keypoints":["有效","",123],"definitions":[],
                 "examples":["例子"],"glossary":["术语：解释"]}
                """);
        JsonNode filtered = schema.filter(source);

        assertNotNull(filtered);
        assertFalse(filtered.has("outline"), "类型不符的字段丢弃");
        assertEquals(List.of("有效"), texts(filtered.get("keypoints")), "数组里的非字符串/空串元素丢弃");
        assertEquals(0, filtered.get("definitions").size(), "空数组保留（=确实没有）");
        assertTrue(filtered.has("glossary"));
    }

    @Test
    void shortvideoSchemaKeepsExactlyFourSegments() throws Exception {
        SceneOutputSchema schema = schema("shortvideo", SHORTVIDEO_SCHEMA);
        assertEquals(List.of("core_viewpoints", "arguments", "actions", "one_line_summary"),
                schema.fields().stream().map(SceneOutputSchema.Field::name).toList());

        JsonNode source = MAPPER.readTree("""
                {"core_viewpoints":["核心观点"],"arguments":["论据"],"actions":["动作"],
                 "one_line_summary":"一句话摘要","should_collect":"值得收藏"}
                """);
        JsonNode filtered = schema.filter(source);

        assertNotNull(filtered);
        assertEquals(List.of("core_viewpoints", "arguments", "actions", "one_line_summary"),
                fieldNames(filtered), "短视频固定四段，schema 外收藏判断字段必须丢弃");
        assertEquals("一句话摘要", filtered.get("one_line_summary").asText());
    }

    @Test
    void genericSchemaUsesSummaryKeypointsTodos() throws Exception {
        SceneOutputSchema schema = schema("generic", GENERIC_SCHEMA);
        assertFalse(schema.asksModelForOutput(), "generic 由既有四字段派生，不额外要求模型输出");

        JsonNode source = MAPPER.readTree("""
                {"summary":"摘要","keypoints":["要点"],"todos":["待办"],"extra":"丢弃"}
                """);
        JsonNode filtered = schema.filter(source);
        assertEquals(List.of("summary", "keypoints", "todos"), fieldNames(filtered));
        assertFalse(filtered.has("extra"));
    }

    @Test
    void malformedOrEmptySchemaReturnsNullAndNonObjectOutputIsNull() throws Exception {
        assertNull(SceneOutputSchema.parse("course", MAPPER.readTree("{}")), "没有 properties → null");
        assertNull(SceneOutputSchema.parse("course", MAPPER.readTree("[]")), "非对象 → null");
        assertNull(SceneOutputSchema.parse("", MAPPER.readTree(COURSE_SCHEMA)), "scene 空 → null");

        SceneOutputSchema schema = schema("course", COURSE_SCHEMA);
        assertNull(schema.filter(MAPPER.readTree("[]")), "scene_output 非对象 → 未生成（不炸主流程）");
        assertNull(schema.filter(MAPPER.readTree("{\"unknown\":[\"x\"]}")), "全部字段被丢弃 → null 而不是空对象");
    }

    private static List<String> fieldNames(JsonNode node) {
        java.util.List<String> names = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static List<String> texts(JsonNode array) {
        java.util.List<String> values = new java.util.ArrayList<>();
        array.forEach(item -> values.add(item.asText()));
        return values;
    }
}