package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * P0 多选笔记：Agent 页「选择笔记」弹窗的**只读**材料列表
 * （{@code GET /api/v1/agent/materials}）。
 *
 * <p>为什么新增一个端点而不是改 {@code GET /api/v1/tasks}：弹窗要的是「标题 + 摘要 + 材料类型 +
 * 时间」，而任务列表的响应里没有材料类型（{@code source_type}）也没有完整摘要；改既有列表响应
 * 会牵动台账页与既有断言。这里**只读、只增**，不碰任何现有入口：
 * <ul>
 *   <li>范围固定：当前用户 + {@code status='DONE'} + 未软删（与 Agent 会话的可选材料同口径）；</li>
 *   <li>类型由既有字段派生，**不新增数据库列**：{@code source_type} 优先（RECORD→录音、FETCH/LINK→
 *       链接、PASTE/INBOX→文字、UPLOAD 按文件名扩展名分录音/图片/文档，其余→文档）；</li>
 *   <li>{@code q} 在标题/文件名/摘要上做参数化模糊匹配，{@code type} 走白名单，{@code limit} 1..100；</li>
 *   <li>响应白名单：{@code {items:[{id,title,summary,type,created_at}]}}，不带 transcript/正文。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/agent/materials")
public class AgentMaterialsController {

    /** 弹窗一次最多拿 100 条（页面默认取 50；超过用搜索/筛选缩小）。 */
    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 100;
    static final int SUMMARY_CHARS = 120;

    /** 类型白名单（页面筛选按钮的值；"all" = 不筛）。 */
    static final Set<String> TYPES = Set.of("all", "audio", "image", "document", "link", "text");

    /**
     * 类型派生（既有字段：{@code source_type} + {@code source_uri} 的文件名扩展名）。
     * 用 CASE 在 SQL 里算，保证 {@code type} 筛选与返回的 {@code type} 是同一个定义。
     */
    static final String TYPE_CASE = """
            CASE
              WHEN t.source_type IN ('FETCH','LINK') THEN 'link'
              WHEN t.source_type = 'RECORD' THEN 'audio'
              WHEN t.source_type IN ('PASTE','INBOX') THEN 'text'
              WHEN LOWER(t.source_uri) LIKE '%.mp3' OR LOWER(t.source_uri) LIKE '%.wav'
                OR LOWER(t.source_uri) LIKE '%.m4a' OR LOWER(t.source_uri) LIKE '%.aac'
                OR LOWER(t.source_uri) LIKE '%.flac' OR LOWER(t.source_uri) LIKE '%.ogg'
                OR LOWER(t.source_uri) LIKE '%.amr' OR LOWER(t.source_uri) LIKE '%.wma'
                THEN 'audio'
              WHEN LOWER(t.source_uri) LIKE '%.jpg' OR LOWER(t.source_uri) LIKE '%.jpeg'
                OR LOWER(t.source_uri) LIKE '%.png' OR LOWER(t.source_uri) LIKE '%.webp'
                OR LOWER(t.source_uri) LIKE '%.gif' OR LOWER(t.source_uri) LIKE '%.heic'
                OR LOWER(t.source_uri) LIKE '%.bmp'
                THEN 'image'
              ELSE 'document'
            END
            """;

    private final JdbcTemplate jdbc;

    public AgentMaterialsController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 弹窗列表项：只含选择所需的最小字段（标题/摘要/类型/时间）。 */
    public record MaterialItem(long id, String title, String summary, String type,
                               OffsetDateTime createdAt) {
    }

    /** 响应外壳：无结果时 {@code items} 为空数组（不是 404）。 */
    public record MaterialsListResponse(List<MaterialItem> items) {
    }

    @GetMapping
    public ResponseEntity<MaterialsListResponse> list(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String limit) {
        long userId = UserContext.current();
        String keyword = normalizeQ(q);
        String typeFilter = normalizeType(type);
        int lim = normalizeLimit(limit);

        StringBuilder sql = new StringBuilder(
                "SELECT t.id, t.display_name, r.ai_title, t.source_uri, r.summary,"
                        + " t.created_at, " + TYPE_CASE + " AS material_type"
                        + " FROM task t"
                        + " LEFT JOIN task_result r ON r.task_id = t.id"
                        + " WHERE t.user_id = ? AND t.status = 'DONE' AND t.deleted_at IS NULL");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (keyword != null) {
            String like = "%" + keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            sql.append(" AND (LOWER(COALESCE(t.display_name,'')) LIKE ? ESCAPE '\\'"
                    + " OR LOWER(COALESCE(r.ai_title,'')) LIKE ? ESCAPE '\\'"
                    + " OR LOWER(COALESCE(t.source_uri,'')) LIKE ? ESCAPE '\\'"
                    + " OR LOWER(COALESCE(r.summary,'')) LIKE ? ESCAPE '\\')");
            String lowered = like.toLowerCase(Locale.ROOT);
            args.add(lowered);
            args.add(lowered);
            args.add(lowered);
            args.add(lowered);
        }
        if (!"all".equals(typeFilter)) {
            sql.append(" AND (").append(TYPE_CASE).append(") = ?");
            args.add(typeFilter);
        }
        sql.append(" ORDER BY t.created_at DESC, t.id DESC LIMIT ?");
        args.add(lim);

        List<MaterialItem> items = jdbc.query(sql.toString(),
                (rs, index) -> {
                    long id = rs.getLong("id");
                    return new MaterialItem(
                            id,
                            title(rs.getString("display_name"), rs.getString("ai_title"),
                                    rs.getString("source_uri"), id),
                            clip(rs.getString("summary"), SUMMARY_CHARS),
                            rs.getString("material_type"),
                            rs.getObject("created_at", OffsetDateTime.class));
                },
                args.toArray());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new MaterialsListResponse(items));
    }

    /* ---------------- 入参归一化（非法 → 400 INVALID_PARAM） ---------------- */

    /** 搜索词：去空格、最长 100 字符（与任务列表 q 同口径）；空白 → null。 */
    private static String normalizeQ(String q) {
        if (q == null || q.isBlank()) {
            return null;
        }
        String trimmed = q.trim();
        if (trimmed.length() > 100) {
            throw new ApiException(400, "INVALID_PARAM", "q 最长 100 字符");
        }
        return trimmed;
    }

    private static String normalizeType(String type) {
        if (type == null || type.isBlank()) {
            return "all";
        }
        String value = type.trim().toLowerCase(Locale.ROOT);
        if (!TYPES.contains(value)) {
            throw new ApiException(400, "INVALID_PARAM", "type 只允许 all/audio/image/document/link/text");
        }
        return value;
    }

    private static int normalizeLimit(String limit) {
        if (limit == null || limit.isBlank()) {
            return DEFAULT_LIMIT;
        }
        int value;
        try {
            value = Integer.parseInt(limit.trim());
        } catch (NumberFormatException e) {
            throw new ApiException(400, "INVALID_PARAM", "limit 必须是数字");
        }
        if (value < 1 || value > MAX_LIMIT) {
            throw new ApiException(400, "INVALID_PARAM", "limit 取值范围 1.." + MAX_LIMIT);
        }
        return value;
    }

    /* ---------------- 展示字段 ---------------- */

    /** 标题优先取用户改过的 display_name，其次 AI 标题、文件名，最后「材料 #id」（不编内容）。 */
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

    private static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}