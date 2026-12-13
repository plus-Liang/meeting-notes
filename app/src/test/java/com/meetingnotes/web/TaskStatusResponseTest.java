package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 详情契约键序：21 键（T4.115 止）+ P2-C2 末尾只增 6 键 + P2-C3 末尾只增 1 键
 * + P3-C2 末尾只增 2 键 + P3-C3 末尾只增 2 键 = 32 键（只增不改；历史/未生成 null）。
 * P3-C3 新增 scene / scene_confidence（旧任务/识别失败 null；改判后 confidence=null）。
 * 列表/POST/导出不在本记录，键集不受影响。
 */
class TaskStatusResponseTest {

    /** 生产同款：SNAKE_CASE + JavaTimeModule（OffsetDateTime 序列化），键序即 record 组件序。 */
    private static ObjectMapper productionMapper() {
        return new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .registerModule(new JavaTimeModule());
    }

    private static TaskStatusResponse sample(String template) {
        return sample(template, null, 0);
    }

    /** T4.95：可指定末尾两新键（error_message / attempts）的构造。 */
    private static TaskStatusResponse sample(String template, String errorMessage, Integer attempts) {
        return new TaskStatusResponse(124L, "DONE", 12L, 148L,
                OffsetDateTime.parse("2026-11-14T20:00:00+08:00"), "文本内容", null,
                "摘要", List.of("关键词"), "CLOUD",
                List.of(new TodoItemView("准备扩容方案", "运维组", null, false)),
                List.of(new KeypointView("扩容计划", "与会人员讨论了数据库扩容的时间表。")),
                "与会人员讨论了，数据库扩容的时间表。", template,
                java.util.List.of(new TaskStatusResponse.SegmentView(0.12, 3.45, "大家好，我们开始。", null, null)),
                java.util.Map.of("0", "说话人 1"),
                "第三章 讲座", errorMessage, attempts, null, null,
                "local/faster-whisper-small", "deepseek/deepseek-flash",
                new TaskStatusResponse.ModelSelectionView("default", null,
                        OffsetDateTime.parse("2026-12-09T22:50:00+08:00"),
                        new BigDecimal("0.01"), new BigDecimal("0.3"), new BigDecimal("1.2")),
                new BigDecimal("0.00123456"), "settled", false, "deepseek-flash", null, null,
                "course", 0.95, null, "扩容计划", OffsetDateTime.parse("2026-12-14T01:00:00+08:00"));
    }

    @Test
    void detailJsonHasExactlyTwentySevenKeysEndingWithCost() throws Exception {
        ObjectMapper mapper = productionMapper();
        JsonNode node = mapper.readTree(mapper.writeValueAsString(sample("course", "文件读取失败", 3)));

        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        List<String> keys = new java.util.ArrayList<>();
        while (fields.hasNext()) {
            keys.add(fields.next().getKey());
        }
        assertEquals(List.of("task_id", "status", "duration_sec", "size_bytes", "created_at",
                        "transcript", "error_code", "summary", "keywords", "ai_tier", "todos",
                        "keypoints", "transcript_punctuated", "template", "segments", "speaker_map",
                        "display_name", "error_message", "attempts", "slice_done", "slice_total",
                        "asr_model", "llm_model", "model_selection", "cost_cny", "cost_state", "cost_estimated",
                        "llm_fallback_model", "scene_output", "quiz", "scene", "scene_confidence",
                        "agent_candidates", "ai_title", "updated_at"),
                keys, "键集 = 21 键（T4.115 止）+ P2-C2 末尾 6 键 + P2-C3 末尾 1 键 + P3-C2 末尾 2 键，不许插在中间或改名");
        assertEquals("course", node.get("template").asText(), "新任务 template 恒非空");
        assertEquals("文件读取失败", node.get("error_message").asText(), "T4.95：error_message 第 18 键（人话原因）");
        assertEquals(3, node.get("attempts").asInt(), "T4.95：attempts 第 19 键（已尝试次数）");
        assertEquals("local/faster-whisper-small", node.get("asr_model").asText(), "P2-C2：asr_model 第 22 键");
        assertEquals("deepseek/deepseek-flash", node.get("llm_model").asText(), "P2-C2：llm_model 第 23 键");
        assertEquals("default", node.get("model_selection").get("source").asText(),
                "P2-C2：model_selection.source 第 24 键（用户选择/预设/默认）");
        assertEquals("0.00123456", node.get("cost_cny").asText(), "P2-C2：cost_cny 按 8 位定点输出");
        assertEquals("settled", node.get("cost_state").asText(), "P2-C2：cost_state 第 26 键");
        assertTrue(node.get("cost_estimated") != null && !node.get("cost_estimated").asBoolean(),
                "P2-C2：cost_estimated 第 27 键（任一行 estimated）");
        assertEquals("deepseek-flash", node.get("llm_fallback_model").asText(),
                "P2-C3：llm_fallback_model 第 28 键（降级时给实际模型）");
        assertTrue(node.get("scene_output").isNull(), "P3-C2：scene_output 第 29 键（旧任务/meeting 为 null）");
        assertTrue(node.get("quiz").isNull(), "P3-C2：quiz 第 30 键（未按需生成为 null，D-269）");
        assertEquals("course", node.get("scene").asText(), "P3-C3：scene 第 31 键（任务场景）");
        assertEquals(0.95, node.get("scene_confidence").asDouble(), 1e-9,
                "P3-C3：scene_confidence 第 32 键（0–1 置信度）");
        assertEquals("扩容计划", node.get("ai_title").asText(), "P6 卡片：ai_title 第 34 键（AI 标题只写一次）");
        assertTrue(node.get("updated_at") != null && !node.get("updated_at").isNull(),
                "P6 卡片：updated_at 第 35 键（卡片「更新于」数据源）");
        JsonNode segments = node.get("segments");
        assertTrue(segments.isArray() && segments.size() == 1, "segments 数组元素序列化为 start/end/text + P6 只增 speaker/line");
        assertEquals(List.of("start", "end", "text", "speaker", "line"), toKeys(segments.get(0)),
                "segments 元素键 = start/end/text/speaker/line（P6-DETAIL 只增后两枚）");
        assertEquals(0.12, segments.get(0).get("start").asDouble(), 1e-9, "音频任务 start 数值不回归");
        assertEquals("大家好，我们开始。", segments.get(0).get("text").asText());
        assertTrue(segments.get(0).get("speaker").isNull(), "音频任务库里无 speaker → null（不伪造）");
        assertTrue(segments.get(0).get("line").isNull(), "音频任务库里无 line → null（不伪造）");
        assertEquals("说话人 1", node.get("speaker_map").get("0").asText(),
                "speaker_map 对象键=句子下标字符串、值=标签");
    }

    private static List<String> toKeys(JsonNode node) {
        java.util.Iterator<java.util.Map.Entry<String, JsonNode>> it = node.fields();
        java.util.List<String> keys = new java.util.ArrayList<>();
        while (it.hasNext()) {
            keys.add(it.next().getKey());
        }
        return keys;
    }

    /** P6 内容优先：新任务默认模板 content 在详情响应里原样输出（文案在前端映射为「内容总结」）。 */
    @Test
    void contentTemplateSerializesAsContent() throws Exception {
        ObjectMapper mapper = productionMapper();
        JsonNode node = mapper.readTree(mapper.writeValueAsString(sample("content")));
        assertEquals("content", node.get("template").asText(), "详情 template 键原样透传 content");
    }

    /** T4.17：keypoints 元素 snake_case（title/detail 原样即小写）。 */
    @Test
    void keypointsSerializeAsTitleDetailElements() throws Exception {
        ObjectMapper mapper = productionMapper();
        JsonNode node = mapper.readTree(mapper.writeValueAsString(sample("course")));
        assertTrue(node.get("keypoints").isArray(), "keypoints 必须是数组");
        JsonNode first = node.get("keypoints").get(0);
        Iterator<Map.Entry<String, JsonNode>> kpFields = first.fields();
        List<String> kpKeys = new java.util.ArrayList<>();
        while (kpFields.hasNext()) {
            kpKeys.add(kpFields.next().getKey());
        }
        assertEquals(List.of("title", "detail"), kpKeys, "要点元素键 = title/detail");
    }

    @Test
    void templateIsNullForLegacyTasks() throws Exception {
        ObjectMapper mapper = productionMapper();
        JsonNode node = mapper.readTree(mapper.writeValueAsString(sample(null)));
        assertTrue(node.get("template").isNull(), "T3.9 之前的旧任务 template 必须是 null");
        assertEquals(35, node.size(), "P6 卡片起 = 35 键（33 + 末尾 ai_title/updated_at）");
    }

    /** T4.43：display_name 第 17 键——未命名/清除为 null（不是空串）；命名后为展示名。 */
    @Test
    void displayNameSeventeenthKeyNullOrValue() throws Exception {
        ObjectMapper mapper = productionMapper();
        JsonNode named = mapper.readTree(mapper.writeValueAsString(sample("course")));
        assertEquals("第三章 讲座", named.get("display_name").asText(), "命名任务返回展示名");
        // 末尾键序（键名断言已覆盖），这里补 null 场景：用 null displayName/errorMessage 构造（旧任务 + 无模型快照）
        TaskStatusResponse unnamed = new TaskStatusResponse(124L, "DONE", 12L, 148L,
                OffsetDateTime.parse("2026-11-14T20:00:00+08:00"), "文本内容", null,
                "摘要", List.of("关键词"), "CLOUD", List.of(), List.of(),
                null, "meeting", List.of(), java.util.Map.of(), null, null, 0, null, null,
                null, null, null, null, "pending", null, null, null, null, null, null, null, null, null);
        JsonNode node = mapper.readTree(mapper.writeValueAsString(unnamed));
        assertTrue(node.get("display_name").isNull(), "未命名/旧任务 display_name = null（不是空串）");
        assertTrue(node.get("error_message").isNull(), "无失败历史的任务 error_message = null");
        assertTrue(node.get("asr_model").isNull(), "P2-C2 之前的旧任务 asr_model = null");
        assertTrue(node.get("model_selection").isNull(), "旧任务无选型快照 → model_selection = null");
        assertTrue(node.get("cost_cny").isNull(), "未结算/无用量的任务 cost_cny = null");
        assertEquals("pending", node.get("cost_state").asText(), "无用量 → cost_state=pending");
        assertTrue(node.get("cost_estimated").isNull(), "pending 时 cost_estimated = null");
        assertEquals(0, node.get("attempts").asInt(), "正常任务 attempts = 0");
        assertTrue(node.get("scene").isNull(), "P3-C3：旧任务 scene = null（前端兜底「通用」）");
        assertTrue(node.get("scene_confidence").isNull(), "P3-C3：旧任务 scene_confidence = null");
        assertTrue(node.get("ai_title").isNull(), "P6 卡片：旧任务 ai_title = null（前端回退 original_name）");
        assertTrue(node.get("updated_at").isNull(), "P6 卡片：旧任务 updated_at = null（卡片显示 —）");
        assertEquals(35, node.size(), "null 也保留键（契约键不省略）");
    }

    /** T4.95：error_message / attempts 第 18/19 键——只增在末尾，语义见 C3。 */
    @Test
    void failureFieldsAreEighteenthAndNineteenthKeys() throws Exception {
        ObjectMapper mapper = productionMapper();
        JsonNode node = mapper.readTree(mapper.writeValueAsString(sample("course", "ASR 连接超时", 2)));
        assertEquals("ASR 连接超时", node.get("error_message").asText());
        assertEquals(2, node.get("attempts").asInt());
        assertEquals(35, node.size(), "键总数 33+2=35（P6 卡片末尾 ai_title/updated_at）");
    }

    /** T4.115：slice_done/slice_total 第 20/21 键——后端仅 RUNNING 且 slice_total >= 2 时非 null（装配层口径），序列化层原样输出。 */
    @Test
    void sliceProgressKeysSerializeWhenPresent() throws Exception {
        ObjectMapper mapper = productionMapper();
        TaskStatusResponse running = new TaskStatusResponse(124L, "RUNNING", 12L, 148L,
                OffsetDateTime.parse("2026-11-14T20:00:00+08:00"), null, null,
                null, null, null, null, null, null, "meeting", null, null, null, null, null, 1, 3,
                null, null, null, null, "pending", null, null, null, null, null, null, null, null, null);
        JsonNode node = mapper.readTree(mapper.writeValueAsString(running));
        assertEquals(1, node.get("slice_done").asInt());
        assertEquals(3, node.get("slice_total").asInt());
    }

    /** P2-C2：纯离线任务 llm_model=null、快照 source=preset/offline；费用 settled 可为 0 元（8 位定点）。 */
    @Test
    void offlinePresetAndZeroCostSerialize() throws Exception {
        ObjectMapper mapper = productionMapper();
        TaskStatusResponse offline = new TaskStatusResponse(125L, "DONE", null, 32L,
                OffsetDateTime.parse("2026-12-09T22:50:00+08:00"), "文本", null,
                null, null, "EXTRACTIVE", null, null, null, "meeting", null, null, "粘贴",
                null, 1, null, null,
                "local/faster-whisper-small", null,
                new TaskStatusResponse.ModelSelectionView("preset", "offline",
                        OffsetDateTime.parse("2026-12-09T22:50:00+08:00"),
                        new BigDecimal("0.01"), null, null),
                BigDecimal.ZERO, "settled", false, null, null, null, null, null, null, null, null);
        JsonNode node = mapper.readTree(mapper.writeValueAsString(offline));
        assertTrue(node.get("llm_model").isNull(), "纯离线：llm_model = null");
        assertEquals("preset", node.get("model_selection").get("source").asText());
        assertEquals("offline", node.get("model_selection").get("preset_id").asText());
        assertTrue(node.get("model_selection").get("price_in_per_m").isNull(), "纯离线快照无 LLM 单价");
        assertTrue(mapper.writeValueAsString(offline).contains("\"cost_cny\":0.00000000"),
                "0 元也按 8 位定点输出（readTree 默认 DoubleNode 会丢精度，改用原始 JSON 断言）");
    }
}