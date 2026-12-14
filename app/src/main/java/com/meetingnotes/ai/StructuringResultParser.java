package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.scene.SceneOutputSchema;

import java.util.ArrayList;
import java.util.List;

/**
 * 结构化结果的**解析层**（t8 从 {@link StructuringService} 按职责拆出，行为逐字不变）。
 *
 * <p>口径（沿用 T3.3/T4.17/D-109/P3-C2，不改提示词、不改降级链）：
 * <ul>
 *   <li>同一 DTO、三档同构：{@code summary} 必填，{@code keywords/todos} 容错但形状必须合法；</li>
 *   <li>{@code keypoints} 容错且**不参与降级**（缺失或形状不合法 → null，其余照常落库）；</li>
 *   <li>先经 {@link JsonExtractor} 抽取（散文包裹 / ```json 围栏），抽不到才按解析失败处理；</li>
 *   <li>{@code schema} 非空时按 output_schema 白名单过滤 {@code scene_output}；短视频场景在返回前做
 *       D-268 确定性去禁词，不改变其它场景文本。</li>
 * </ul>
 *
 * <p>拆出理由：{@code StructuringService} 已顶到可维护性门禁的 300 行上限（M3）；
 * 解析/截断是纯函数且被 {@link StructuredModelRunner} 的解析回调复用，单独成类后编排类只剩流程。
 */
final class StructuringResultParser {

    /** 摘要上限（T4.16b/D-107）：超长在句边界截断。 */
    static final int MAX_SUMMARY_CHARS = 200;
    /** 关键词上限（与 {@link ExtractiveStructurer} 同口径）。 */
    static final int MAX_KEYWORDS = 10;

    private final TodoService todoService;
    private final ObjectMapper mapper;

    StructuringResultParser(TodoService todoService, ObjectMapper mapper) {
        this.todoService = todoService;
        this.mapper = mapper;
    }

    /**
     * 合并 JSON 解析（同一个 DTO，三档同构）。
     *
     * @param raw          模型原始输出（可能被散文/围栏包裹）
     * @param tier         产出这一档的 {@link AiTier}（落 {@code ai_tier}）
     * @param requireTodos true = 本档要求 todos/keypoints（主路径）；false = 只需要 summary/keywords（分段摘要）
     * @param schema       场景 output_schema 白名单（可 null）
     * @throws IllegalArgumentException JSON 抽不到 / 不是对象 / 缺 summary / keywords 形状不合法
     */
    StructuringResult parse(String raw, AiTier tier, boolean requireTodos, SceneOutputSchema schema) {
        JsonNode root;
        try {
            String candidate = JsonExtractor.extract(raw);
            root = candidate == null ? null : mapper.readTree(candidate);
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON 解析失败");
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("输出不是 JSON 对象");
        }
        String summary = root.path("summary").asText(null);
        if (summary == null || summary.isBlank()) {
            throw new IllegalArgumentException("缺少 summary 字段");
        }
        String finalSummary = truncateSummary(summary.trim());
        List<String> keywords = keywords(root.path("keywords"));
        List<TodoService.TodoItem> todos = requireTodos ? todoService.parse(root) : List.of();
        List<StructuringResult.KeyPoint> keypoints =
                requireTodos ? Keypoints.parse(root.path("keypoints")) : null;
        JsonNode sceneOutput = SceneOutputAssembler.assemble(schema, root, finalSummary, keypoints, todos);
        StructuringResult parsed = new StructuringResult(finalSummary, keywords, todos, keypoints, sceneOutput, tier);
        return schema != null && "shortvideo".equals(schema.scene()) ? ShortvideoGuard.clean(parsed) : parsed;
    }

    /** 关键词数组：缺失/null → 空；非数组 → 解析失败（形状必须合法）；超过上限截断。 */
    private static List<String> keywords(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("keywords 不是数组");
        }
        List<String> keywords = new ArrayList<>();
        for (JsonNode item : node) {
            String keyword = item.asText(null);
            if (keyword != null && !keyword.isBlank() && keywords.size() < MAX_KEYWORDS) {
                keywords.add(keyword.trim());
            }
        }
        return keywords;
    }

    /** 摘要句边界截断（T4.16b/D-107）：≤200 原样；超长在 [0,200) 内找最后一个句末标点截到它含标点（治末句腰斩）；找不到退回 200 硬截。 */
    static String truncateSummary(String text) {
        if (text == null || text.length() <= MAX_SUMMARY_CHARS) {
            return text;
        }
        int end = lastSentenceEnd(text, MAX_SUMMARY_CHARS);
        return end > 0 ? text.substring(0, end) : text.substring(0, MAX_SUMMARY_CHARS);
    }

    /** [0,limit) 内最后一个句末标点的下一个位置（含标点）；找不到 -1。 */
    private static int lastSentenceEnd(String text, int limit) {
        for (int i = limit - 1; i >= 0; i--) {
            if ("。！？!?".indexOf(text.charAt(i)) >= 0) {
                return i + 1;
            }
        }
        return -1;
    }
}
