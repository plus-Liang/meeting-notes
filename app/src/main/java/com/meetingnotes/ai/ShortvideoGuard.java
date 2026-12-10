package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * P3-C2 / D-268：短视频场景的**收藏结论句删除**守卫（不是换词）。
 *
 * <p>D-268 要求短视频不产出「值不值得收藏」的结论。提示词已经禁止，但模型仍可能偶发输出；
 * 本类做确定性兜底：把 summary/keywords/keypoints/todos/scene_output 里的字符串按
 * {@code 。！？；\n} 切分成句/分句，命中收藏结论模式的**整句/整分句直接删除**，
 * 绝不改写成「建议收藏/不建议收藏」——换词只是绕过 grep，结论仍然存在。
 *
 * <p>模式（写死，只认收藏结论，不处理裸「值得」）：
 * {@code 值得收藏|不值得收藏|建议收藏|不建议收藏|值得一看|收藏价值|值得保存|建议保存|值得入手|收藏一下}。
 * 因此「值得注意/值得参考」这类正常表述保留。
 *
 * <p>删除后 summary 为空时按顺序回退：{@code scene_output.one_line_summary} →
 * {@code core_viewpoints[0]} → 中性文本「已按短视频场景生成要点」；
 * keywords/keypoints/todos 删空就留空列表，不得用结论类文本补位。
 */
final class ShortvideoGuard {

    /** 收藏结论模式：只删除这些结论句，不碰裸「值得」。 */
    private static final Pattern FORBIDDEN = Pattern.compile(
            "值得收藏|不值得收藏|建议收藏|不建议收藏|值得一看|收藏价值|值得保存|建议保存|值得入手|收藏一下");

    /** 句/分句分隔符（任务要求）：命中结论的整段连同分隔符一起删除。 */
    private static final String DELIMITERS = "。！？；\n";

    /** summary 删空后的最终中性回退（不含任何收藏结论）。 */
    static final String NEUTRAL_SUMMARY = "已按短视频场景生成要点";

    private ShortvideoGuard() {
    }

    /** 单条文本删除收藏结论句；null 原样返回。 */
    static String filterClauses(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        StringBuilder kept = new StringBuilder();
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            if (DELIMITERS.indexOf(text.charAt(i)) >= 0) {
                appendIfSafe(text.substring(start, i + 1), kept);
                start = i + 1;
            }
        }
        if (start < text.length()) {
            appendIfSafe(text.substring(start), kept);
        }
        return kept.toString().trim();
    }

    private static void appendIfSafe(String segment, StringBuilder kept) {
        if (!FORBIDDEN.matcher(segment).find()) {
            kept.append(segment);
        }
    }

    /** 对整条结构化结果做删除式清洗（短视频场景落库前调用）。 */
    static StructuringResult clean(StructuringResult result) {
        JsonNode sceneOutput = cleanNode(result.sceneOutput());
        String summary = filterClauses(result.summary());
        if (summary == null || summary.isBlank()) {
            summary = fallbackSummary(sceneOutput);
        }
        List<String> keywords = new ArrayList<>();
        for (String keyword : result.keywords()) {
            String cleaned = filterClauses(keyword);
            if (cleaned != null && !cleaned.isBlank()) {
                keywords.add(cleaned);
            }
        }
        List<TodoService.TodoItem> todos = new ArrayList<>();
        for (TodoService.TodoItem todo : result.todos()) {
            String action = filterClauses(todo.action());
            if (action == null || action.isBlank()) {
                continue;
            }
            todos.add(new TodoService.TodoItem(action, filterNullable(todo.owner()), filterNullable(todo.deadline())));
        }
        List<StructuringResult.KeyPoint> keypoints = new ArrayList<>();
        if (result.keypoints() != null) {
            for (StructuringResult.KeyPoint keypoint : result.keypoints()) {
                String title = filterClauses(keypoint.title());
                String detail = filterClauses(keypoint.detail());
                if (title != null && !title.isBlank() && detail != null && !detail.isBlank()) {
                    keypoints.add(new StructuringResult.KeyPoint(title, detail));
                }
            }
        }
        return new StructuringResult(summary, keywords, todos, keypoints, sceneOutput, result.aiTier());
    }

    /**
     * 深拷贝后逐字符串删除收藏结论句；数组元素删空即移除，字段键保留（短视频四段结构不因一句话被删而消失）。
     */
    static JsonNode cleanNode(JsonNode node) {
        if (node == null) {
            return null;
        }
        JsonNode copy = node.deepCopy();
        cleanInPlace(copy);
        return copy;
    }

    private static void cleanInPlace(JsonNode node) {
        if (node instanceof ObjectNode object) {
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                JsonNode value = object.get(name);
                if (value.isTextual()) {
                    object.set(name, TextNode.valueOf(filterClauses(value.asText())));
                } else {
                    cleanInPlace(value);
                }
            }
        } else if (node instanceof ArrayNode array) {
            List<JsonNode> kept = new ArrayList<>();
            for (JsonNode item : array) {
                if (item.isTextual()) {
                    String cleaned = filterClauses(item.asText());
                    if (cleaned != null && !cleaned.isBlank()) {
                        kept.add(TextNode.valueOf(cleaned));
                    }
                } else {
                    cleanInPlace(item);
                    kept.add(item);
                }
            }
            array.removeAll();
            kept.forEach(array::add);
        }
    }

    /** summary 删空后的回退顺序：one_line_summary → core_viewpoints[0] → 中性文本。 */
    private static String fallbackSummary(JsonNode sceneOutput) {
        if (sceneOutput != null && sceneOutput.isObject()) {
            JsonNode oneLine = sceneOutput.path("one_line_summary");
            if (oneLine.isTextual() && !oneLine.asText().isBlank()) {
                return oneLine.asText();
            }
            JsonNode viewpoints = sceneOutput.path("core_viewpoints");
            if (viewpoints.isArray()) {
                for (JsonNode item : viewpoints) {
                    if (item.isTextual() && !item.asText().isBlank()) {
                        return item.asText();
                    }
                }
            }
        }
        return NEUTRAL_SUMMARY;
    }

    private static String filterNullable(String text) {
        return text == null ? null : filterClauses(text);
    }

    /** 测试/诊断用：文本里是否仍含收藏结论模式。 */
    static boolean containsForbidden(String text) {
        return text != null && FORBIDDEN.matcher(text).find();
    }
}