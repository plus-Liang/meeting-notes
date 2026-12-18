package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.web.KeypointView;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * P3b：知识库的**最近 DONE 材料**只读查询（{@code GET /api/v1/internal/agent/materials/recent}）。
 *
 * <p>为什么单独一个类而不是塞进 {@link AgentInternalController}：① 可维护性闸（Java 文件 ≤300 行）；
 * ② 知识库只要「最近 50 条 + 可读标题 + 白名单 6 字段」，与 P5/P6 的单任务元数据/结果/近邻是不同
 * 口径，独立后既有 internal 端点零改动。
 *
 * <p>口径（写死）：
 * <ul>
 *   <li>当前用户 + {@code status='DONE'} + 未软删，按 {@code updated_at DESC, id DESC}；limit 1..50；</li>
 *   <li>白名单：{@code task_id/title/summary/keypoints/snippets}，**不返回 scene/updated_at/transcript**；</li>
 *   <li>snippets **只取**既有 {@code task_result.segments}（缺失即空数组），不读 transcript、不做全文派生；</li>
 *   <li>{@code q} 只过滤标题/摘要（参数化 ILIKE），与公开材料弹窗同口径。</li>
 * </ul>
 */
@Component
public class AgentRecentMaterialsController {

    /** recent 默认/上限都是 50（卡面「最近 50 条 DONE 材料」）。 */
    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 50;
    /** q 与公开材料弹窗同口径（≤100 字符）。 */
    static final int Q_MAX_CHARS = 100;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public AgentRecentMaterialsController(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 一条 recent 材料：只含 B 侧检索/作答所需的白名单字段。 */
    public record RecentMaterialView(
            long taskId,
            String title,
            String summary,
            List<KeypointView> keypoints,
            List<AgentInternalController.SnippetView> snippets,
            /** D-404：材料时间（B 侧"上个月那个会"按时间过滤用；只读，不涉及内容）。 */
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    /** 响应外壳；无结果时 {@code items} 为空数组（不是 404）。 */
    public record RecentMaterialsView(List<RecentMaterialView> items) {
    }

    /**
     * 查询当前用户最近 {@code limit} 条 DONE 材料。
     *
     * @param q 已由过滤器去空白并限长；null = 不过滤
     */
    public RecentMaterialsView recent(long userId, String q, int limit) {
        return recent(userId, q, limit, 0);
    }

    /** D-382：带 offset 的分页版本（检索全库时逐页拉取）。 */
    public RecentMaterialsView recent(long userId, String q, int limit, int offset) {
        StringBuilder sql = new StringBuilder("""
                SELECT t.id AS task_id, t.display_name, r.ai_title, t.source_uri,
                       r.summary, r.keypoints, r.segments, t.created_at, t.updated_at
                FROM task t
                LEFT JOIN task_result r ON r.task_id = t.id
                WHERE t.user_id = ? AND t.status = 'DONE' AND t.deleted_at IS NULL
                """);
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (q != null && !q.isBlank()) {
            String like = "%" + q.trim().toLowerCase(Locale.ROOT)
                    .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            sql.append(" AND (LOWER(COALESCE(t.display_name,'')) LIKE ? ESCAPE '\\'"
                    + " OR LOWER(COALESCE(r.ai_title,'')) LIKE ? ESCAPE '\\'"
                    + " OR LOWER(COALESCE(r.summary,'')) LIKE ? ESCAPE '\\')");
            args.add(like);
            args.add(like);
            args.add(like);
        }
        sql.append(" ORDER BY t.updated_at DESC, t.id DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(Math.max(0, offset));
        List<RecentMaterialView> items = jdbc.query(sql.toString(),
                (rs, i) -> {
                    long taskId = rs.getLong("task_id");
                    return new RecentMaterialView(
                            taskId,
                            title(rs.getString("display_name"), rs.getString("ai_title"),
                                    rs.getString("source_uri"), taskId),
                            rs.getString("summary"),
                            keypoints(rs.getString("keypoints")),
                            snippets(rs.getString("segments")),
                            rs.getObject("created_at", OffsetDateTime.class),
                            rs.getObject("updated_at", OffsetDateTime.class));
                },
                args.toArray());
        return new RecentMaterialsView(items);
    }

    /** 标题：用户改过的 display_name → AI 标题 → 文件名 → 「材料 #id」（不编内容）。 */
    private static String title(String displayName, String aiTitle, String sourceUri, long id) {
        String value = firstText(displayName, aiTitle, fileName(sourceUri));
        return value != null ? value : "材料 #" + id;
    }

    private static String fileName(String sourceUri) {
        if (sourceUri == null || sourceUri.isBlank()) {
            return null;
        }
        int slash = sourceUri.lastIndexOf('/');
        String name = slash >= 0 ? sourceUri.substring(slash + 1) : sourceUri;
        return name.isBlank() ? null : name;
    }

    private static String firstText(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    /** segments → 片段（text/start/end；speaker/line 为 null）；非数组/坏 JSON → 空数组。 */
    private List<AgentInternalController.SnippetView> snippets(String raw) {
        JsonNode node = jsonOrNull(raw);
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<AgentInternalController.SnippetView> out = new ArrayList<>();
        for (JsonNode item : node) {
            out.add(new AgentInternalController.SnippetView(item.path("text").asText(null), null, null,
                    numberOrNull(item, "start"), numberOrNull(item, "end"), null));
        }
        return out;
    }

    private List<KeypointView> keypoints(String raw) {
        JsonNode node = jsonOrNull(raw);
        return node != null && node.isArray() ? KeypointView.listFrom(node) : List.of();
    }

    private JsonNode jsonOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(raw);
        } catch (Exception e) {
            return null; // 坏 JSONB 降级为空数组（与公开详情同口径），不炸接口
        }
    }

    private static Double numberOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isNumber() ? value.doubleValue() : null;
    }
}
