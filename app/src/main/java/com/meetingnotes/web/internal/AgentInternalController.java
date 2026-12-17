package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.ai.TranscriptSegmenter;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.web.KeypointView;
import com.meetingnotes.web.TodoItemView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * P5-C1：A 侧内网只读接口的**查询与装配**层（三个端点：任务元数据 / 结构化结果 / 同场景近邻）。
 *
 * <p>为什么不是一个 {@code @RestController}：internal 面必须由**独立鉴权过滤器**把关，且不得改动公开面
 * （{@code ApiTokenFilter} 与公开端点零改动）。{@link AgentAuthFilter} 在公开 MVC 链之前完成鉴权后
 * 直接调用本类并渲染 JSON，请求**不会**继续流进公开过滤器与公开 Controller——这样"internal 只认
 * X-Agent-Token"不依赖任何公开面的放行名单。
 *
 * <p>口径（写死）：
 * <ul>
 *   <li>所有查询都带 {@code user_id}（D-040），任务不存在/不属于该用户/在回收站 → 404 TASK_NOT_FOUND，
 *       不泄露存在性；</li>
 *   <li>元数据字段与公开详情**同名同义**（{@code status/duration_sec/display_name/created_at/
 *       scene/scene_confidence} 直接取同一列）；结果字段与公开详情的 {@code summary/keypoints/todos/
 *       scene_output/created_at} 同源同义；</li>
 *   <li>**绝不返回 transcript 全文**：上面两段 SQL 都不 select transcript/transcript_punctuated；
 *       siblings 只回 task_id/scene/summary/todos/created_at。</li>
 *   <li>P6-C1 {@link #materials}：只回本用户 DONE 材料的摘要/要点/片段/待办；片段优先取
 *       {@code task_result.segments}（结构化 text/start/end），同样**绝不回** transcript 全文。</li>
 *   <li>P6-S2A：PASTE 任务 segments 为 null/空数组时，用 {@link TranscriptSegmenter} 从 transcript
 *       **派生**带 speaker/line 的行级 snippets（时间 null，不编）；只进响应，**不写 task_result/不改库**。</li>
 * </ul>
 */
@Component
public class AgentInternalController {

    /** siblings 默认条数（卡面：默认 5，合法区间 1..5）。 */
    static final int DEFAULT_SIBLINGS_LIMIT = 5;
    /** P6-C1 materials 默认条数（卡面：默认 20，合法区间 1..100）。 */
    static final int DEFAULT_MATERIALS_LIMIT = 20;
    /** P6-C1 materials 条数上限。 */
    static final int MAX_MATERIALS_LIMIT = 100;

    /** D-370 受控读原文：单次窗口默认/上限段数（B 读片段，不读全文）。 */
    static final int DEFAULT_SLICE_COUNT = 20;
    static final int MAX_SLICE_COUNT = 20;
    /** D-370 受控读原文：单次窗口字符上限（超了截断并标记 truncated）。 */
    static final int MAX_SLICE_CHARS = 4096;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AgentInternalController(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /**
     * 任务元数据（不含 transcript/Key）。
     * {@code id} 是卡面字面键（与 {@code task_id} 同值）；{@code task_id} 与公开详情同名，B 侧按公开口径读。
     */
    public record TaskMetaView(
            long taskId,
            long id,
            long userId,
            String status,
            String scene,
            Double sceneConfidence,
            String displayName,
            Long durationSec,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    /** 结构化结果（只回摘要/要点/待办/场景输出，不回 transcript 全文）。 */
    public record TaskResultView(
            long taskId,
            String scene,
            String summary,
            List<KeypointView> keypoints,
            List<TodoItemView> todos,
            JsonNode sceneOutput,
            OffsetDateTime createdAt) {
    }

    /** 同场景近邻（最多摘要 + todos；绝不回 transcript）。 */
    public record SiblingView(
            long taskId,
            String scene,
            String summary,
            List<TodoItemView> todos,
            OffsetDateTime createdAt) {
    }

    /**
     * P6-C1/P6-S2A：结构化片段视图。音频任务 = 既有 segments 的 text/start/end（speaker/line 为 null）；
     * PASTE 任务 = 由 transcript 派生的 text/speaker/line（start/end 为 null，不编时间）。
     * 只回片段，不回整段 transcript；缺失字段为 null 不炸序列化。
     */
    public record SnippetView(String text, String speaker, Integer line,
                              Double start, Double end, Boolean truncated) {
    }

    /** P6-C1：材料列表条目——只含 B 侧检索所需的摘要/要点/片段/待办与最小元数据。 */
    public record MaterialView(
            long taskId,
            String scene,
            String summary,
            List<KeypointView> keypoints,
            List<SnippetView> snippets,
            List<TodoItemView> todos,
            OffsetDateTime updatedAt) {
    }

    /** P6-C1：材料列表响应外壳；无结果时 {@code items} 为空数组（不是 404）。 */
    public record MaterialsView(List<MaterialView> items) {
    }

    /**
     * D-370 受控读原文：一次只回 {@code [from, from+count)} 的片段窗口。
     *
     * <p>口径：{@code from} 从 1 开始；{@code count} ≤ {@value #MAX_SLICE_COUNT}；
     * 字符总量 ≤ {@value #MAX_SLICE_CHARS}（超出标记 {@code truncated}）；
     * {@code hasMore} 表示窗口之后还有段落，B 可以决定是否继续读（有次数上限）。
     */
    public record SegmentsView(
            long taskId,
            int from,
            int count,
            int total,
            List<SnippetView> segments,
            boolean truncated,
            boolean hasMore) {
    }

    /**
     * 读一段原文片段（D-370）：只读本用户、未删除任务；不存在/不属于该用户 → 404。
     *
     * <p>返回片段（text/speaker/start/end），不是 transcript 全文；只读不写库。
     */
    public SegmentsView segments(long taskId, long userId, int from, int count) {
        List<java.util.Map<String, Object>> rows = jdbc.queryForList("""
                SELECT r.segments, r.transcript
                FROM task t
                LEFT JOIN task_result r ON r.task_id = t.id
                WHERE t.id = ? AND t.user_id = ? AND t.deleted_at IS NULL
                """, taskId, userId);
        if (rows.isEmpty()) {
            throw taskNotFound(taskId);
        }
        java.util.Map<String, Object> row = rows.get(0);
        List<SnippetView> all = snippets(stringOrNull(row.get("segments")),
                stringOrNull(row.get("transcript")));
        int total = all.size();
        int start = Math.max(0, from - 1);
        List<SnippetView> window = new ArrayList<>();
        boolean truncated = false;
        if (start < total) {
            int chars = 0;
            for (int i = start; i < total && window.size() < count; i++) {
                SnippetView item = all.get(i);
                int length = item.text() == null ? 0 : item.text().length();
                if (chars + length > MAX_SLICE_CHARS && !window.isEmpty()) {
                    truncated = true;
                    break;
                }
                window.add(item);
                chars += length;
            }
        }
        boolean hasMore = start + window.size() < total;
        return new SegmentsView(taskId, from, count, total, window, truncated, hasMore);
    }

    /** X-User-Id 对应用户必须存在；不存在 → 404（与任务不存在同码，不泄露存在性）。 */
    public void requireUser(long userId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE id = ?", Integer.class, userId);
        if (count == null || count == 0) {
            // 与 TASK_NOT_FOUND 同码同文案：调用方无法区分「用户不存在」与「任务不属于该用户」
            throw new ApiException(404, "TASK_NOT_FOUND", "任务不存在");
        }
    }

    public TaskMetaView task(long taskId, long userId) {
        List<TaskMetaView> rows = jdbc.query("""
                SELECT t.id, t.user_id, t.status, t.scene, t.scene_confidence, t.display_name,
                       t.duration_sec, t.created_at, t.updated_at
                FROM task t
                WHERE t.id = ? AND t.user_id = ? AND t.deleted_at IS NULL
                """,
                (rs, i) -> {
                    long durationRaw = rs.getLong("duration_sec");
                    Long durationSec = rs.wasNull() ? null : durationRaw;
                    BigDecimal confidence = rs.getBigDecimal("scene_confidence");
                    long id = rs.getLong("id");
                    return new TaskMetaView(id, id, rs.getLong("user_id"), rs.getString("status"),
                            rs.getString("scene"), confidence == null ? null : confidence.doubleValue(),
                            rs.getString("display_name"), durationSec,
                            rs.getObject("created_at", OffsetDateTime.class),
                            rs.getObject("updated_at", OffsetDateTime.class));
                },
                taskId, userId);
        if (rows.isEmpty()) {
            throw taskNotFound(taskId);
        }
        return rows.get(0);
    }

    public TaskResultView result(long taskId, long userId) {
        List<TaskResultView> rows = jdbc.query("""
                SELECT t.id AS task_id, t.scene, r.summary, r.keypoints, r.todos, r.scene_output,
                       t.created_at
                FROM task t
                LEFT JOIN task_result r ON r.task_id = t.id
                WHERE t.id = ? AND t.user_id = ? AND t.deleted_at IS NULL
                """,
                (rs, i) -> new TaskResultView(rs.getLong("task_id"), rs.getString("scene"),
                        rs.getString("summary"), keypoints(rs.getString("keypoints")),
                        todos(rs.getString("todos")), jsonOrNull(rs.getString("scene_output")),
                        rs.getObject("created_at", OffsetDateTime.class)),
                taskId, userId);
        if (rows.isEmpty()) {
            throw taskNotFound(taskId);
        }
        return rows.get(0);
    }

    /**
     * 同 {@code scene} 的该用户最近 N 条（排除自身，按 created_at desc, id desc）。
     * 参考任务不存在/不属于该用户 → 404；{@code scene} 为空（旧任务/未识别）→ 空数组（没有"同标签"）。
     */
    public List<SiblingView> siblings(long taskId, long userId, int limit) {
        List<String> scenes = jdbc.query(
                "SELECT t.scene FROM task t WHERE t.id = ? AND t.user_id = ? AND t.deleted_at IS NULL",
                (rs, i) -> rs.getString("scene"), taskId, userId);
        if (scenes.isEmpty()) {
            throw taskNotFound(taskId);
        }
        String scene = scenes.get(0);
        if (scene == null || scene.isBlank()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT t.id AS task_id, t.scene, r.summary, r.todos, t.created_at
                FROM task t
                LEFT JOIN task_result r ON r.task_id = t.id
                WHERE t.user_id = ? AND t.deleted_at IS NULL AND t.scene = ? AND t.id <> ?
                ORDER BY t.created_at DESC, t.id DESC
                LIMIT ?
                """,
                (rs, i) -> new SiblingView(rs.getLong("task_id"), rs.getString("scene"),
                        rs.getString("summary"), todos(rs.getString("todos")),
                        rs.getObject("created_at", OffsetDateTime.class)),
                userId, scene, taskId, limit);
    }

    /**
     * P6-C1：该用户的 **DONE** 材料列表（跨场景，可选 scene 过滤），按 {@code updated_at DESC, id DESC}。
     *
     * <p>隐私边界：不原样返回 transcript/transcript_punctuated/raw_text；{@code snippets} 优先取既有
     * {@code task_result.segments}（句子级结构化片段 text/start/end）。PASTE 任务 segments 为 null/空数组时，
     * 读 transcript 仅用于**派生**行级片段（text/speaker/line，时间 null），派生结果只进响应、不写库。
     * 结果行缺失（LEFT JOIN 无 task_result）→ summary null、keypoints/snippets/todos 空数组，不 500。
     *
     * @param scene 已由过滤器校验并归一化；null = 全部场景
     */
    public MaterialsView materials(long userId, String scene, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT t.id AS task_id, t.scene, r.summary, r.keypoints, r.segments, r.transcript, r.todos,
                       t.updated_at
                FROM task t
                LEFT JOIN task_result r ON r.task_id = t.id
                WHERE t.user_id = ? AND t.status = 'DONE' AND t.deleted_at IS NULL
                """);
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (scene != null) {
            sql.append(" AND t.scene = ?");
            args.add(scene);
        }
        sql.append(" ORDER BY t.updated_at DESC, t.id DESC LIMIT ?");
        args.add(limit);
        List<MaterialView> items = jdbc.query(sql.toString(),
                (rs, i) -> new MaterialView(
                        rs.getLong("task_id"),
                        rs.getString("scene"),
                        rs.getString("summary"),
                        emptyIfNull(keypoints(rs.getString("keypoints"))),
                        snippets(rs.getString("segments"), rs.getString("transcript")),
                        emptyIfNull(todos(rs.getString("todos"))),
                        rs.getObject("updated_at", OffsetDateTime.class)),
                args.toArray());
        return new MaterialsView(items);
    }

    private static ApiException taskNotFound(long taskId) {
        return new ApiException(404, "TASK_NOT_FOUND", "任务 " + taskId + " 不存在");
    }

    private JsonNode jsonOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(raw);
        } catch (Exception e) {
            return null; // 坏 JSONB 降级为 null（与公开详情 keywords 同口径），不炸接口
        }
    }

    private static String stringOrNull(Object value) {
        return value == null ? null : value.toString();
    }

    private List<TodoItemView> todos(String raw) {
        JsonNode node = jsonOrNull(raw);
        return node != null && node.isArray() ? TodoItemView.listFrom(node) : null;
    }

    private List<KeypointView> keypoints(String raw) {
        JsonNode node = jsonOrNull(raw);
        return node != null && node.isArray() ? KeypointView.listFrom(node) : null;
    }

    /**
     * snippets 装配：segments 非空 → 原映射（text/start/end，speaker/line 为 null）；
     * segments 为 null/空数组且 transcript 非空 → {@link TranscriptSegmenter} 派生（text/speaker/line，时间 null）。
     * 只读、只进响应，不写 task_result。坏 JSON/缺列 → 空数组（不是 null，B 可直接遍历）。
     */
    private List<SnippetView> snippets(String segmentsRaw, String transcript) {
        JsonNode node = jsonOrNull(segmentsRaw);
        if (node != null && node.isArray() && !node.isEmpty()) {
            List<SnippetView> out = new ArrayList<>();
            for (JsonNode item : node) {
                // D-370：音频任务的 segments 可能自带 speaker，别丢（原来一律置 null）
                String speaker = item.path("speaker").asText(null);
                if (speaker == null || speaker.isBlank()) {
                    speaker = item.path("spk").asText(null);
                }
                Integer line = item.hasNonNull("line") ? item.path("line").asInt() : null;
                out.add(new SnippetView(item.path("text").asText(null), speaker, line,
                        numberOrNull(item, "start"), numberOrNull(item, "end"), null));
            }
            return out;
        }
        if (transcript == null || transcript.isBlank()) {
            return List.of();
        }
        List<SnippetView> derived = new ArrayList<>();
        for (TranscriptSegmenter.Segment segment : TranscriptSegmenter.segment(transcript)) {
            derived.add(new SnippetView(segment.text(), segment.speaker(), segment.line(),
                    null, null, segment.truncated()));
        }
        return derived;
    }

    private static Double numberOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isNumber() ? value.doubleValue() : null;
    }

    private static <T> List<T> emptyIfNull(List<T> list) {
        return list == null ? List.of() : list;
    }
}
