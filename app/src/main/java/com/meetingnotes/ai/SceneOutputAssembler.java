package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.meetingnotes.scene.SceneOutputSchema;

import java.util.List;

/**
 * P3-C2：把一次模型输出装配成 {@code scene_output}（schema 白名单过滤后的 JSON）。
 *
 * <p>口径写死：
 * <ul>
 *   <li>course / shortvideo：优先取模型输出的 {@code scene_output} 对象；模型把字段平铺在顶层时退回整棵根对象，
 *       由 {@link SceneOutputSchema#filter} 统一按 schema 白名单取字段（多余字段丢弃并 WARN）；</li>
 *   <li>generic：不额外增加一次模型要求，直接由既有 summary/keypoints/todos 派生（schema 定义的 summary/keypoints/todos
 *       与既有四字段重叠，重复让模型输出只会白花 token）；</li>
 *   <li>任何字段缺失/类型不符都只影响该字段，不抛异常、不降级主流程。</li>
 * </ul>
 */
final class SceneOutputAssembler {

    private SceneOutputAssembler() {
    }

    /**
     * @param root     模型输出 JSON 根对象（已通过 summary 必填校验）
     * @param summary  已解析的摘要（generic 派生用）
     * @param keypoints 已解析的要点（generic 派生用；可为 null）
     * @param todos    已解析的待办（generic 派生用）
     * @return 过滤后的 scene_output；schema 为 null / 无可用字段 → null
     */
    static JsonNode assemble(SceneOutputSchema schema, JsonNode root, String summary,
                             List<StructuringResult.KeyPoint> keypoints,
                             List<TodoService.TodoItem> todos) {
        if (schema == null || root == null) {
            return null;
        }
        if ("generic".equals(schema.scene())) {
            return schema.filter(genericSource(summary, keypoints, todos));
        }
        JsonNode nested = root.path("scene_output");
        JsonNode source = nested.isObject() ? nested : root;
        return schema.filter(source);
    }

    /** generic 的 scene_output = 既有四字段投影（keypoints 取 title、todos 取 action，均落 schema 的字符串数组）。 */
    private static JsonNode genericSource(String summary, List<StructuringResult.KeyPoint> keypoints,
                                          List<TodoService.TodoItem> todos) {
        ObjectNode source = JsonNodeFactory.instance.objectNode();
        if (summary != null) {
            source.put("summary", summary);
        }
        ArrayNode keypointArray = source.putArray("keypoints");
        if (keypoints != null) {
            for (StructuringResult.KeyPoint keypoint : keypoints) {
                keypointArray.add(keypoint.title());
            }
        }
        ArrayNode todoArray = source.putArray("todos");
        if (todos != null) {
            for (TodoService.TodoItem todo : todos) {
                if (todo.action() != null && !todo.action().isBlank()) {
                    todoArray.add(todo.action());
                }
            }
        }
        return source;
    }
}