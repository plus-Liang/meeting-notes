package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.ai.TranscriptSegmenter;
import com.meetingnotes.model.Money;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** T4.101：{@link TaskController#status} 的「查询 + 装配」段原样搬出（纯搬家，零行为变化：SQL / JSONB 降级 / 19 键响应语义逐字不变；D-040 查询带 user_id，不存在或回收站 → 404 TASK_NOT_FOUND）。P2-C2 只在末尾追加模型三列/费用三键；P3-C3 只追加 task.scene/scene_confidence 两列。P6-DETAIL 只改 segments 元素的装配：库列缺失/空且 transcript 非空时**只在响应里**派生 speaker/line（{@link TranscriptSegmenter}，start/end 为 null，不写库）。 */
@Component
public class TaskStatusAssembler {
    private final JdbcTemplate jdbc;
    /** F-10：详情解析用的单例 ObjectMapper（此前每行 new，属技术债）。 */
    private final ObjectMapper mapper;
    public TaskStatusAssembler(JdbcTemplate jdbc, ObjectMapper mapper) { this.jdbc = jdbc; this.mapper = mapper; }
    public TaskStatusResponse assemble(long id, long userId) {
        TaskStatusResponse resp = jdbc.query("""
                SELECT t.id, t.status, t.duration_sec, t.size_bytes, t.created_at, t.error_code,
                       CASE WHEN t.status = 'DONE' THEN r.transcript END AS transcript,
                       r.summary, r.keywords, r.ai_tier, r.todos, r.keypoints,
                       r.scene_output::text AS scene_output, r.quiz::text AS quiz,
                       r.agent_candidates AS agent_candidates,
                       r.ai_title, t.updated_at,
                       CASE WHEN t.status = 'DONE' THEN r.transcript_punctuated END AS transcript_punctuated,
                       r.template,
                       CASE WHEN t.status = 'DONE' THEN r.segments::text END AS segments,
                       r.speaker_map::text AS speaker_map,
                       t.display_name,
                       t.asr_model, t.llm_model, t.model_selection_snapshot::text AS model_selection_snapshot,
                       t.scene, t.scene_confidence,
                       COALESCE((SELECT d.reason FROM dead_letter d WHERE d.task_id = t.id ORDER BY d.id DESC LIMIT 1), NULL) AS error_message,
                       t.attempts, t.slice_done, t.slice_total,
                       (SELECT COUNT(*) FROM usage_record u WHERE u.task_id = t.id) AS usage_rows,
                       (SELECT COALESCE(SUM(u.amount_cny), 0) FROM usage_record u WHERE u.task_id = t.id) AS usage_cny,
                       (SELECT COALESCE(BOOL_OR(u.estimated), FALSE) FROM usage_record u WHERE u.task_id = t.id) AS usage_estimated,
                       (SELECT u.model FROM usage_record u WHERE u.task_id = t.id AND u.kind = 'llm'
                          ORDER BY u.id DESC LIMIT 1) AS llm_usage_model
                FROM task t
                LEFT JOIN task_result r ON r.task_id = t.id
                WHERE t.id = ? AND t.user_id = ? AND t.deleted_at IS NULL
                """,
                rs -> {
                    if (!rs.next()) {
                        return null;
                    }
                    // INT4 列 JDBC 返回 Integer，必须 getLong + wasNull，不能强转 getObject
                    long durationSec = rs.getLong("duration_sec");
                    Long duration = rs.wasNull() ? null : durationSec;
                    long sizeBytes = rs.getLong("size_bytes");
                    Long size = rs.wasNull() ? null : sizeBytes;
                    // keywords 列是 JSONB：取文本再解析成数组（T3.1），坏数据降级为 null 不炸接口（F-10：单例 mapper）
                    List<String> keywords = null;
                    String keywordsRaw = rs.getString("keywords");
                    if (keywordsRaw != null && !keywordsRaw.isBlank()) {
                        try {
                            keywords = mapper.readValue(keywordsRaw, new TypeReference<List<String>>() { });
                        } catch (Exception e) {
                            keywords = null;
                        }
                    }
                    // todos 列是 JSONB（T3.2/T3.5）：JsonNode → 视图（元素只增 done，老数据无 done 按 false 读）；
                    // 坏数据降级为 null 不炸接口
                    List<TodoItemView> todos = null;
                    String todosRaw = rs.getString("todos");
                    if (todosRaw != null && !todosRaw.isBlank()) {
                        try {
                            JsonNode array = mapper.readTree(todosRaw);
                            if (array.isArray()) {
                                todos = TodoItemView.listFrom(array);
                            }
                        } catch (Exception e) {
                            todos = null;
                        }
                    }
                    // keypoints 列是 JSONB（T4.17/D-109）：缺失/坏数据 → null（历史任务与"未生成"同语义），不炸接口
                    List<KeypointView> keypoints = null;
                    String keypointsRaw = rs.getString("keypoints");
                    if (keypointsRaw != null && !keypointsRaw.isBlank()) {
                        try {
                            JsonNode kpArray = mapper.readTree(keypointsRaw);
                            if (kpArray.isArray()) {
                                keypoints = KeypointView.listFrom(kpArray);
                            }
                        } catch (Exception e) {
                            keypoints = null;
                        }
                    }
                    // segments 列是 JSONB（T4.35a 第 15 键）：句子级时间戳数组；P6-DETAIL 起，库列缺失/空数组
                    // 且 transcript 非空时**只在响应里**派生 speaker/line 段（start/end null，不编时间、不写库）；
                    // 旧任务/坏数据 → null（不是 []），不炸接口
                    List<TaskStatusResponse.SegmentView> segments =
                            segments(rs.getString("segments"), rs.getString("transcript"));
                    // speaker_map 列是 JSONB（T4.36 第 16 键）：未标注/清除/旧任务/坏数据 → null（不是 {}），不炸接口
                    Map<String, String> speakerMap = null;
                    String speakerRaw = rs.getString("speaker_map");
                    if (speakerRaw != null && !speakerRaw.isBlank()) {
                        try {
                            JsonNode smObj = mapper.readTree(speakerRaw);
                            if (smObj.isObject()) {
                                Map<String, String> parsed = new java.util.LinkedHashMap<>();
                                smObj.fields().forEachRemaining(f -> parsed.put(f.getKey(), f.getValue().asText()));
                                speakerMap = parsed;
                            }
                        } catch (Exception e) { speakerMap = null; }
                    }
                    // T4.115：分段进度两键（第 20/21 键）——仅 RUNNING 且 slice_total >= 2 时输出，其余状态恒 null
                    String rowStatus = rs.getString("status");
                    int sliceTotalRaw = rs.getInt("slice_total");
                    boolean sliceVisible = "RUNNING".equals(rowStatus) && !rs.wasNull() && sliceTotalRaw >= 2;
                    // P2-C2：模型三列 + 快照摘要 + 用量汇总（金额只读 usage_record 写入时快照）
                    Cost cost = costOf(rs.getBigDecimal("usage_cny"), rs.getInt("usage_rows"),
                            rs.getBoolean("usage_estimated"), rowStatus);
                    String asrModel = rs.getString("asr_model");
                    String llmModel = rs.getString("llm_model");
                    // P2-C3：选 pro 实际用 flash（或零调用记 extractive）时给前端一个可解释键；只增不改旧键
                    String llmFallbackModel = fallbackLlmModel(llmModel, rs.getString("llm_usage_model"));
                    return new TaskStatusResponse(rs.getLong("id"), rowStatus,
                            duration, size,
                            rs.getObject("created_at", OffsetDateTime.class), rs.getString("transcript"),
                            rs.getString("error_code"), rs.getString("summary"), keywords,
                            rs.getString("ai_tier"), todos, keypoints,
                            rs.getString("transcript_punctuated"), rs.getString("template"), segments,
                            speakerMap, rs.getString("display_name"),
                            rs.getString("error_message"), (Integer) rs.getObject("attempts"),
                            sliceVisible ? rs.getInt("slice_done") : null,
                            sliceVisible ? sliceTotalRaw : null,
                            rs.getString("asr_model"), rs.getString("llm_model"),
                            parseModelSelection(rs.getString("model_selection_snapshot")),
                            cost.cny(), cost.state(), cost.estimated(), llmFallbackModel,
                            jsonOrNull(rs.getString("scene_output")), jsonOrNull(rs.getString("quiz")),
                            rs.getString("scene"), doubleOrNull(rs.getBigDecimal("scene_confidence")),
                            com.meetingnotes.web.internal.AgentCandidateSupport.candidatesForDetail(
                                    rs.getString("agent_candidates"), mapper),
                            rs.getString("ai_title"),
                            rs.getObject("updated_at", OffsetDateTime.class));
                },
                id, userId);
        if (resp == null) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务 " + id + " 不存在");
        }
        return resp;
    }

    /**
     * P6-DETAIL：详情 segments 元素装配（**只读**——派生只进本次响应，绝不写回 task_result）。
     * 库列非空数组（音频）→ 原映射 start/end/text，speaker/line=null；库列 null/空数组且 transcript
     * 非空白 → {@link TranscriptSegmenter} 按行派生 text/speaker/line（start/end=null，不编时间、
     * 无前缀行 speaker=null）；transcript 空 → 原样（null 保持 null、[] 保持 []、坏 JSON 降级 null）。
     */
    List<TaskStatusResponse.SegmentView> segments(String segmentsRaw, String transcript) {
        List<TaskStatusResponse.SegmentView> stored = storedSegments(segmentsRaw);
        if ((stored != null && !stored.isEmpty()) || transcript == null || transcript.isBlank()) {
            return stored;
        }
        List<TaskStatusResponse.SegmentView> derived = new ArrayList<>();
        for (TranscriptSegmenter.Segment segment : TranscriptSegmenter.segment(transcript)) {
            derived.add(new TaskStatusResponse.SegmentView(
                    null, null, segment.text(), segment.speaker(), segment.line()));
        }
        return derived.isEmpty() ? stored : derived;
    }

    /** 库列 {@code task_result.segments} 原映射：JSON 数组 → 列表；缺失/坏 JSON/非数组 → null；[] → []。 */
    private List<TaskStatusResponse.SegmentView> storedSegments(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode array = mapper.readTree(raw);
            if (!array.isArray()) {
                return null;
            }
            List<TaskStatusResponse.SegmentView> out = new ArrayList<>();
            for (JsonNode seg : array) {
                out.add(new TaskStatusResponse.SegmentView(
                        seg.path("start").asDouble(), seg.path("end").asDouble(),
                        seg.path("text").asText(""), null, null));
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * P2-C2 费用口径（写死，避免验收争议）：任务未 DONE 或没有任何 usage_record 行 → 金额 null +
     * state=pending（含"纯离线/纯文本任务零计量"，与"无 usage"同语义）；DONE 且有用量行 →
     * amount_cny 求和（8 位小数）+ state=settled + estimated=任一行 estimated。
     */
    static Cost costOf(BigDecimal total, int rows, boolean anyEstimated, String status) {
        if (!"DONE".equals(status) || rows <= 0) {
            return new Cost(null, "pending", null);
        }
        return new Cost(Money.round(total == null ? BigDecimal.ZERO : total), "settled", anyEstimated);
    }

    /** 金额 + 状态 + 是否估算（响应三键的装配中间值）。 */
    record Cost(BigDecimal cny, String state, Boolean estimated) {
    }

    /**
     * P2-C3 降级解释键：任务选了 LLM（{@code llm_model} 非空）且 usage 里实际模型与所选不一致时，
     * 返回实际使用的模型名（含 {@code extractive} = 零调用兜底）；未降级/纯离线/无 task 选型 → null。
     * 只做展示解释，不改费用口径（费用仍来自 usage_record 求和）。
     */
    static String fallbackLlmModel(String selected, String actual) {
        String selectedBare = bareModel(selected);
        if (selectedBare == null || actual == null || actual.isBlank()) {
            return null;
        }
        return selectedBare.equals(actual) ? null : actual;
    }

    private static String bareModel(String selector) {
        if (selector == null || selector.isBlank()) {
            return null;
        }
        int slash = selector.lastIndexOf('/');
        return slash >= 0 && slash < selector.length() - 1 ? selector.substring(slash + 1) : selector;
    }

    /** 库里快照 JSONB 原文 → 只读摘要；旧任务（null）/坏 JSON/非对象 一律 null，不炸详情。 */
    private TaskStatusResponse.ModelSelectionView parseModelSelection(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(raw);
            if (!node.isObject()) {
                return null;
            }
            return new TaskStatusResponse.ModelSelectionView(
                    text(node, "source"), text(node, "preset_id"), time(node, "selected_at"),
                    decimal(node, "price_per_audio_hour"), decimal(node, "price_in_per_m"),
                    decimal(node, "price_out_per_m"));
        } catch (Exception e) {
            return null;
        }
    }

    /** P3-C3：task.scene_confidence 是 NUMERIC(4,3)，null 保持 null（人工改判/旧任务无置信度）。 */
    static Double doubleOrNull(BigDecimal value) {
        return value == null ? null : value.doubleValue();
    }

    /** P3-C2：scene_output / quiz 两列是 JSONB 原文——坏数据/旧任务一律 null，不炸详情（与 keywords 同口径）。 */
    JsonNode jsonOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static BigDecimal decimal(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null) {
            return null;
        }
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static OffsetDateTime time(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value);
        } catch (RuntimeException e) {
            return null;
        }
    }
}