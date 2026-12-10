package com.meetingnotes.scene;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

/**
 * P3-C2：按 {@code task.scene} 路由到 {@code scene_template(scene, version=1, enabled)} 的只读解析器。
 *
 * <p>口径写死（任务卡）：
 * <ul>
 *   <li>模板来源严格 {@code scene = task.scene AND version = 1 AND enabled = TRUE}，不猜版本、不回落其它场景；</li>
 *   <li>meeting 保持既有 summary/keypoints/todos/keywords 行为（scene_output「可选写」→ 本卡不写），
 *       但仍返回 binding 以便重跑时清掉旧的 scene_output，避免改判后页面残留其它场景区块；</li>
 *   <li>course / shortvideo / generic 返回带 schema 的 binding；scene_template 缺行/停用/坏 JSON → WARN 并返回 null，
 *       结构化按 C2 之前的路径继续，**任何情况都不让任务失败**；</li>
 *   <li>task.scene 为 NULL（旧任务）→ null（完全保持旧行为，不写 scene_output）。</li>
 * </ul>
 *
 * <p>本类由 {@code StructuringService} 直接构造（与 {@code StructuredModelRunner} 同先例），不做 Spring Bean，
 * 避免改动既有构造器签名影响单测直调。
 */
public final class SceneTemplateRouter {

    private static final Logger log = LoggerFactory.getLogger(SceneTemplateRouter.class);

    static final String SELECT_SCENE = "SELECT scene FROM task WHERE id = ?";
    static final String SELECT_SCHEMA =
            "SELECT output_schema::text FROM scene_template WHERE scene = ? AND version = 1 AND enabled = TRUE";

    /** scene 路由结果：scene 恒非空；schema 为 null = 不要求模型产出（meeting）。 */
    public record Binding(String scene, SceneOutputSchema schema) {
        /** course / shortvideo 同时把摘要模板对齐到场景（场景是比文件名更强的信号）；generic 不动。 */
        public String promptTemplate() {
            return "course".equals(scene) || "shortvideo".equals(scene) ? scene : null;
        }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public SceneTemplateRouter(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 查任务场景并加载 scene_template；场景未知/模板不可用 → null（调用方保持旧行为）。 */
    public Binding resolve(long taskId) {
        String sceneCode;
        try {
            sceneCode = jdbc.query(SELECT_SCENE,
                    (ResultSetExtractor<String>) rs -> rs.next() ? rs.getString(1) : null, taskId);
        } catch (RuntimeException e) {
            log.warn("读取任务 {} 场景失败，按无场景继续（任务不受影响）：{}", taskId, e.toString());
            return null;
        }
        Scene scene = Scene.fromApi(sceneCode);
        if (scene == null) {
            return null;
        }
        if (scene == Scene.MEETING) {
            return new Binding(scene.code(), null);
        }
        JsonNode schema = loadSchema(scene.code());
        SceneOutputSchema parsed = SceneOutputSchema.parse(scene.code(), schema);
        if (parsed == null) {
            log.warn("场景模板不可用（scene={}, version=1, enabled），按 C2 之前路径继续：task={}", scene.code(), taskId);
            return null;
        }
        return new Binding(scene.code(), parsed);
    }

    /** 读 output_schema 原文并解析为 JSON；缺行/坏 JSON → null（WARN 由调用方统一打）。 */
    private JsonNode loadSchema(String scene) {
        String raw;
        try {
            raw = jdbc.query(SELECT_SCHEMA,
                    (ResultSetExtractor<String>) rs -> rs.next() ? rs.getString(1) : null, scene);
        } catch (RuntimeException e) {
            log.warn("读取 scene_template 失败（scene={}，任务不受影响）：{}", scene, e.toString());
            return null;
        }
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(raw);
        } catch (Exception e) {
            log.warn("scene_template.output_schema 不是合法 JSON（scene={}）：{}", scene, e.toString());
            return null;
        }
    }
}