package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.scene.SceneTemplateRouter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 结构化结果的**落库层**（t8 从 {@link StructuringService} 按职责拆出，SQL/日志/写入口径逐字不变）。
 *
 * <p>口径（沿用 T3.3/P3-C2/P6 卡片，不改列、不改条件）：
 * <ul>
 *   <li>{@code task_result} 写入 summary/keywords/todos/keypoints/ai_tier/template；</li>
 *   <li>只有 {@code task.scene} 已知（{@code binding != null}）时才写 {@code scene_output}——旧任务行为完全不变；</li>
 *   <li>AI 标题**只写一次**：判空条件在 UPDATE 的 WHERE 里，重跑/重生成不覆盖首值；</li>
 *   <li>结构化成功/重跑属于「任务内容变化」→ 刷新 {@code task.updated_at}（V1 已有列，不新增）。</li>
 * </ul>
 *
 * <p>拆出理由：{@code StructuringService} 已顶到可维护性门禁的 300 行上限（M3）；
 * 落库与标题派生是独立职责，且 {@link #aiTitleOf} 被单测直接断言，正好单独成类。
 */
final class StructuringResultWriter {

    private static final Logger log = LoggerFactory.getLogger(StructuringResultWriter.class);

    /** P6 卡片 AI 标题上限（≤30 字；超长硬截，卡片样式自己再省略）。 */
    static final int MAX_AI_TITLE_CHARS = 30;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    StructuringResultWriter(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 落库（模板/场景输出/AI 标题/updated_at 全在这一步收口）。 */
    void persist(long taskId, StructuringResult result, String template, SceneTemplateRouter.Binding binding) {
        jdbc.update("""
                UPDATE task_result SET summary = ?, keywords = ?::jsonb, todos = ?::jsonb, keypoints = ?::jsonb,
                       ai_tier = ?, template = ?
                WHERE task_id = ?
                """, result.summary(), toJson(result.keywords()), toJson(result.todos()),
                result.keypoints() == null ? null : toJson(result.keypoints()),
                result.aiTier().name(), template, taskId);
        // P3-C2：只有 task.scene 已知时才写这一列——旧任务（scene=NULL）行为完全不变；
        // meeting/抽取式兜底写 NULL（清掉改判前的其它场景结果，避免详情页残留旧区块）。
        if (binding != null) {
            jdbc.update("UPDATE task_result SET scene_output = ?::jsonb WHERE task_id = ?",
                    result.sceneOutput() == null ? null : toJson(result.sceneOutput()), taskId);
        }
        // P6 卡片：AI 标题只写一次（判空条件在 UPDATE 的 WHERE 里——重跑/重生成不覆盖首值）。
        String aiTitle = aiTitleOf(result);
        if (aiTitle != null) {
            writeAiTitleOnce(taskId, aiTitle);
        }
        // P6 卡片：结构化成功/重跑属于「任务内容变化」→ 刷新 task.updated_at（V1 已有列，不新增）。
        touchTask(taskId);
        log.info("结构化已落库（ai_tier={}，template={}，summary {} 字，keywords {} 个，todos {} 条，keypoints {}，scene_output {}）",
                result.aiTier().name(), template, result.summary().length(), result.keywords().size(),
                result.todos().size(), result.keypoints() == null ? "未生成" : result.keypoints().size() + " 条",
                result.sceneOutput() == null ? "未生成" : "已生成");
    }

    /**
     * P6 卡片：AI 标题只写一次——{@code ai_title} 为空（NULL/空串）才写；已有值一律保留（重跑/重生成不覆盖首值）。
     * 判空条件放进 UPDATE 的 WHERE（并发首写时后到者受影响行数为 0，不会覆盖先写值）；
     * 返回影响行数（0 = 已有值/行不存在）。
     */
    int writeAiTitleOnce(long taskId, String aiTitle) {
        if (aiTitle == null) {
            return 0;
        }
        return jdbc.update(
                "UPDATE task_result SET ai_title = ? WHERE task_id = ? AND (ai_title IS NULL OR ai_title = '')",
                aiTitle, taskId);
    }

    /** P6 卡片：内容变化时刷新任务行 updated_at（与状态变化/重命名同一列，供卡片「更新于」）。 */
    void touchTask(long taskId) {
        jdbc.update("UPDATE task SET updated_at = now() WHERE id = ?", taskId);
    }

    /** P6 卡片 AI 标题：keypoints 首条有效 title 优先；否则 summary 第一分句。统一 ≤30 字，空 → null（不落库）。 */
    static String aiTitleOf(StructuringResult result) {
        if (result == null) {
            return null;
        }
        if (result.keypoints() != null) {
            for (StructuringResult.KeyPoint keypoint : result.keypoints()) {
                if (keypoint != null && keypoint.title() != null && !keypoint.title().isBlank()) {
                    return clipAiTitle(keypoint.title());
                }
            }
        }
        return clipAiTitle(firstSentence(result.summary()));
    }

    /** summary 第一分句：句末标点或换行处截断（不含标点）；无句界取全文。 */
    private static String firstSentence(String summary) {
        if (summary == null) {
            return null;
        }
        String text = summary.strip();
        for (int i = 0; i < text.length(); i++) {
            if ("。！？!?；;\n".indexOf(text.charAt(i)) >= 0) {
                return text.substring(0, i);
            }
        }
        return text;
    }

    /** AI 标题统一裁剪：strip 后空 → null；超 {@link #MAX_AI_TITLE_CHARS} 字硬截（不补省略号）。 */
    private static String clipAiTitle(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.strip();
        if (text.isEmpty()) {
            return null;
        }
        return text.length() <= MAX_AI_TITLE_CHARS ? text : text.substring(0, MAX_AI_TITLE_CHARS);
    }

    /** JSONB 列序列化；序列化失败退化为空数组（不阻断落库）。 */
    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            return "[]";
        }
    }
}
