package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3-C2 / D-268：短视频守卫必须是**删除结论句**，不是换词保结论。
 * 覆盖 Lead 指定样例：「这个视频值得收藏」「不建议收藏这个视频」删，「值得注意的点」保留；
 * 删除后 summary 回退顺序；最终全文对收藏结论模式 0 命中。
 */
class ShortvideoGuardTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static StructuringResult result(String summary, List<String> keywords,
                                            List<TodoService.TodoItem> todos,
                                            List<StructuringResult.KeyPoint> keypoints,
                                            String sceneJson) throws Exception {
        JsonNode scene = sceneJson == null ? null : MAPPER.readTree(sceneJson);
        return new StructuringResult(summary, keywords, todos, keypoints, scene, AiTier.CLOUD);
    }

    @Test
    void deletesCollectionConclusionSentencesAndKeepsNormalRemark() throws Exception {
        StructuringResult input = result(
                "这个视频值得收藏。不建议收藏这个视频。值得注意的点有很多。",
                List.of("值得收藏", "值得注意"),
                List.of(new TodoService.TodoItem("值得入手", "张三", null),
                        new TodoService.TodoItem("整理笔记", "李四", "明天")),
                List.of(new StructuringResult.KeyPoint("值得一看", "这个内容不值得收藏。"),
                        new StructuringResult.KeyPoint("复述", "能复述出来才算学会。")),
                """
                        {"core_viewpoints":["我觉得值得收藏","先想清楚问题"],
                         "arguments":["值得保存"],"actions":["听完当天整理"],
                         "one_line_summary":"建议收藏一下"}
                        """);

        StructuringResult out = ShortvideoGuard.clean(input);

        assertEquals("值得注意的点有很多。", out.summary(), "结论句整句删除，正常「值得注意」保留");
        assertEquals(List.of("值得注意"), out.keywords(), "收藏结论关键词删除");
        assertEquals(1, out.todos().size(), "收藏结论待办删除");
        assertEquals("整理笔记", out.todos().get(0).action());
        assertEquals(1, out.keypoints().size(), "含结论的要点整条删除");
        assertEquals("复述", out.keypoints().get(0).title());

        JsonNode scene = out.sceneOutput();
        assertEquals(List.of("core_viewpoints", "arguments", "actions", "one_line_summary"),
                fieldNames(scene), "四段键保留（内容删空也保留结构）");
        assertEquals(List.of("先想清楚问题"), texts(scene.get("core_viewpoints")));
        assertEquals(0, scene.get("arguments").size(), "结论句删空 → 空数组，不补结论文本");
        assertEquals(List.of("听完当天整理"), texts(scene.get("actions")));
        assertEquals("", scene.get("one_line_summary").asText(), "结论句删除后字段为空串");
        assertNoForbidden(out);
    }

    @Test
    void summaryFallsBackToOneLineSummaryThenViewpointThenNeutral() throws Exception {
        StructuringResult oneLine = result("这个视频值得收藏。", List.of(),
                List.of(), List.of(),
                "{\"one_line_summary\":\"先想清楚问题再记笔记。\",\"core_viewpoints\":[\"值得收藏\"]}");
        assertEquals("先想清楚问题再记笔记。", ShortvideoGuard.clean(oneLine).summary(),
                "第一回退：scene_output.one_line_summary");

        StructuringResult viewpoint = result("不建议收藏这个视频。", List.of(),
                List.of(), List.of(),
                "{\"one_line_summary\":\"值得保存\",\"core_viewpoints\":[\"值得收藏\",\"复述检验学习\"]}");
        assertEquals("复述检验学习", ShortvideoGuard.clean(viewpoint).summary(),
                "第二回退：core_viewpoints[0]（跳过被删的结论句）");

        StructuringResult neutral = result("值得一看。", List.of(),
                List.of(), List.of(),
                "{\"one_line_summary\":\"收藏价值很高\",\"core_viewpoints\":[\"值得收藏\"]}");
        assertEquals(ShortvideoGuard.NEUTRAL_SUMMARY, ShortvideoGuard.clean(neutral).summary(),
                "全部删空 → 固定中性文本，不得用收藏结论补位");
        assertNoForbidden(ShortvideoGuard.clean(neutral));
    }

    @Test
    void normalZhiDeExpressionsAreNotTouched() throws Exception {
        StructuringResult input = result("值得注意的点：复述比抄写更重要。这个问题值得参考。",
                List.of("值得参考"), List.of(),
                List.of(new StructuringResult.KeyPoint("值得注意", "这个细节值得注意。")),
                "{\"one_line_summary\":\"值得注意的问题优先处理。\"}");

        StructuringResult out = ShortvideoGuard.clean(input);

        assertEquals(input.summary(), out.summary(), "裸「值得」不处理，正常表述原样保留");
        assertEquals(List.of("值得参考"), out.keywords());
        assertEquals("值得注意", out.keypoints().get(0).title());
        assertNoForbidden(out, "值得注意", "值得参考");
    }

    @Test
    void emptiedArraysStayEmptyInsteadOfBeingFilled() throws Exception {
        StructuringResult input = result("", List.of("值得收藏", "收藏一下"),
                List.of(new TodoService.TodoItem("值得入手", null, null)),
                List.of(new StructuringResult.KeyPoint("值得一看", "收藏价值高。")),
                "{\"core_viewpoints\":[\"值得保存\"],\"arguments\":[],\"actions\":[],\"one_line_summary\":\"建议保存\"}");

        StructuringResult out = ShortvideoGuard.clean(input);

        assertTrue(out.keywords().isEmpty(), "keywords 删空留空数组");
        assertTrue(out.todos().isEmpty(), "todos 删空留空数组");
        assertTrue(out.keypoints().isEmpty(), "keypoints 删空留空数组");
        assertEquals(ShortvideoGuard.NEUTRAL_SUMMARY, out.summary());
        assertNoForbidden(out);
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static List<String> texts(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(item -> values.add(item.asText()));
        return values;
    }

    /** 全文（summary/keywords/todos/keypoints/scene_output 所有字符串）不得再出现收藏结论模式。 */
    private static void assertNoForbidden(StructuringResult result, String... allowedNormalWords) {
        List<String> texts = new ArrayList<>();
        texts.add(result.summary());
        texts.addAll(result.keywords());
        result.todos().forEach(todo -> {
            texts.add(todo.action());
            texts.add(todo.owner());
            texts.add(todo.deadline());
        });
        if (result.keypoints() != null) {
            result.keypoints().forEach(keypoint -> {
                texts.add(keypoint.title());
                texts.add(keypoint.detail());
            });
        }
        collectTexts(result.sceneOutput(), texts);
        for (String text : texts) {
            if (text == null) {
                continue;
            }
            assertFalse(ShortvideoGuard.containsForbidden(text), "仍含收藏结论：" + text);
        }
        for (String allowed : allowedNormalWords) {
            assertFalse(ShortvideoGuard.containsForbidden(allowed), "正常表述不应判为禁词：" + allowed);
        }
    }

    private static void collectTexts(JsonNode node, List<String> texts) {
        if (node == null) {
            return;
        }
        if (node.isTextual()) {
            texts.add(node.asText());
        } else if (node.isObject()) {
            node.fields().forEachRemaining(entry -> collectTexts(entry.getValue(), texts));
        } else if (node.isArray()) {
            node.forEach(item -> collectTexts(item, texts));
        }
    }
}