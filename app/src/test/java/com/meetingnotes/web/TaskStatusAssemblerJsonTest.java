package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3-C2：详情装配对 scene_output / quiz 两个 JSONB 列做容错解析——正常对象原样输出，
 * 旧任务（null）/坏数据（非 JSON）降级为 null，绝不 500 拖垮详情。
 */
class TaskStatusAssemblerJsonTest {

    private final TaskStatusAssembler assembler = new TaskStatusAssembler(null, new ObjectMapper());

    @Test
    void sceneOutputObjectIsReturnedAsIs() {
        JsonNode node = assembler.jsonOrNull("{\"outline\":[\"定义\"],\"glossary\":[\"判别式：b²-4ac\"]}");

        assertTrue(node.isObject());
        assertEquals("定义", node.get("outline").get(0).asText());
        assertEquals("判别式：b²-4ac", node.get("glossary").get(0).asText());
    }

    @Test
    void quizObjectIsReturnedAsIs() {
        JsonNode node = assembler.jsonOrNull(
                "{\"questions\":[{\"question\":\"题干\",\"answer\":\"答案\"}]}");

        assertTrue(node.isObject());
        assertEquals(1, node.get("questions").size());
        assertEquals("答案", node.get("questions").get(0).get("answer").asText());
    }

    @Test
    void nullOrBrokenJsonDegradesToNullWithoutThrowing() {
        assertNull(assembler.jsonOrNull(null), "旧任务未生成 → null");
        assertNull(assembler.jsonOrNull(""), "空白 → null");
        assertNull(assembler.jsonOrNull("{坏 JSON"), "坏数据 → null（不炸详情）");
    }
}