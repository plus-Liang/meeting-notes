package com.meetingnotes.task;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * P6-RELATED：任务详情「相关材料」只读查询。
 *
 * <p>口径（卡面，除此之外不做推断）：
 * <ul>
 *   <li>只返回**当前登录用户本人**、同 scene、status=DONE、id != 当前、未删除的任务；</li>
 *   <li>排序 = 当前任务 keywords 与候选 tasks keywords 的**去重重合数**降序，其次 updated_at DESC
 *       （再相同则 id DESC，保证结果稳定）；零重合不算相关（无相关 → 空数组）；</li>
 *   <li>最多 {@value #MAX_LIMIT} 条（默认 {@value #DEFAULT_LIMIT}），只回 task_id/display_title/
 *       summary_head/scene/updated_at；**不返回 transcript、不调用 LLM、不写库**；</li>
 *   <li>当前任务不存在/非本人/在回收站 → 404 TASK_NOT_FOUND（不泄露存在性）。</li>
 * </ul>
 *
 * <p>display_title 与任务列表前端同口径：display_name || ai_title || 清洗后的原文件名 || 「任务 N」。
 * summary_head 复用 {@link TaskListSupport#summaryHeadOf(String)}（前 40 字，null 安全）。
 */
@Service
public class TaskRelatedService {

    /** 默认返回条数（卡面）。 */
    public static final int DEFAULT_LIMIT = 3;
    /** 最大返回条数（卡面）。 */
    public static final int MAX_LIMIT = 10;

    /** 与 tasks-page.js 的 MEDIA_EXT_RE 同表同顺序（只用于展示标题，不改文件名本身）。 */
    private static final Pattern MEDIA_EXT = Pattern.compile(
            "\\.(mp3|wav|m4a|m4v|aac|ogg|oga|opus|flac|webm|mp4|mov|mkv|avi|wmv|amr|wma|3gp|srt|ass|ssa|txt|md)"
                    + "(\\.(tmp|part|temp))?$",
            Pattern.CASE_INSENSITIVE);

    /** 展示标题原文件名上限（与前端 60 字一致）。 */
    private static final int TITLE_MAX_CHARS = 60;

    private static final String CURRENT_TASK_SQL = """
            SELECT t.id, t.scene, r.keywords
            FROM task t
            LEFT JOIN task_result r ON r.task_id = t.id
            WHERE t.id = ? AND t.user_id = ? AND t.deleted_at IS NULL
            """;

    /**
     * 候选任务：同用户 / DONE / 非自身 / 未删除 / 同 scene。
     * scene 为 null 时单独分支（SQL 的 {@code = NULL} 永远不成立，不能靠参数 null 兜底）。
     */
    private static final String CANDIDATE_SQL_HEAD = """
            SELECT t.id, t.scene, t.display_name, t.source_uri, t.updated_at,
                   r.ai_title, r.summary, r.keywords
            FROM task t
            LEFT JOIN task_result r ON r.task_id = t.id
            WHERE t.user_id = ? AND t.status = 'DONE' AND t.id <> ? AND t.deleted_at IS NULL
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public TaskRelatedService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    /** 对外响应项：Jackson 全局 SNAKE_CASE → task_id/display_title/summary_head/scene/updated_at。 */
    public record RelatedItem(
            long taskId,
            String displayTitle,
            String summaryHead,
            String scene,
            OffsetDateTime updatedAt) {
    }

    /** 当前任务的查询结果（keywords 已解析；坏 JSON → 空列表）。 */
    private record CurrentTask(long id, String scene, List<String> keywords) {
    }

    /** 候选行（keywords 已解析）。 */
    private record Candidate(
            long id,
            String scene,
            String displayName,
            String sourceUri,
            OffsetDateTime updatedAt,
            String aiTitle,
            String summary,
            List<String> keywords) {
    }

    /**
     * 查相关材料。
     *
     * @param taskId 当前任务 id
     * @param userId 当前登录用户 id（隔离靠它，不能信入参以外的来源）
     * @param limit  返回上限（调用方已按 {@link #normalizeLimit(Integer)} 归一）
     */
    public List<RelatedItem> related(long taskId, long userId, int limit) {
        CurrentTask current = currentTask(taskId, userId);
        List<String> currentKeywords = current.keywords();
        if (currentKeywords.isEmpty()) {
            return List.of(); /* 当前任务没有关键词 → 无可比对象，如实空数组 */
        }

        String sql = current.scene() == null
                ? CANDIDATE_SQL_HEAD + " AND t.scene IS NULL"
                : CANDIDATE_SQL_HEAD + " AND t.scene = ?";
        Object[] args = current.scene() == null
                ? new Object[]{userId, taskId}
                : new Object[]{userId, taskId, current.scene()};

        List<Candidate> candidates = jdbc.query(sql, (rs, rowNum) -> new Candidate(
                rs.getLong("id"),
                rs.getString("scene"),
                rs.getString("display_name"),
                rs.getString("source_uri"),
                rs.getObject("updated_at", OffsetDateTime.class),
                rs.getString("ai_title"),
                rs.getString("summary"),
                parseKeywords(rs.getString("keywords"))), args);

        Set<String> currentSet = normalizeKeywords(currentKeywords);
        List<Candidate> hits = new ArrayList<>();
        for (Candidate candidate : candidates) {
            if (!normalizeKeywords(candidate.keywords()).isEmpty()
                    && overlap(currentSet, normalizeKeywords(candidate.keywords())) > 0) {
                hits.add(candidate);
            }
        }
        hits.sort(Comparator
                .comparingInt((Candidate c) -> overlap(currentSet, normalizeKeywords(c.keywords())))
                .reversed()
                .thenComparing(Candidate::updatedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Comparator.comparingLong(Candidate::id).reversed()));

        List<RelatedItem> out = new ArrayList<>();
        for (Candidate candidate : hits) {
            if (out.size() >= limit) {
                break;
            }
            out.add(new RelatedItem(
                    candidate.id(),
                    displayTitleOf(candidate.displayName(), candidate.aiTitle(), candidate.sourceUri(), candidate.id()),
                    TaskListSupport.summaryHeadOf(candidate.summary()),
                    candidate.scene(),
                    candidate.updatedAt()));
        }
        return out;
    }

    /** 当前任务或 404：不存在 / 非本人 / 回收站 → 统一 TASK_NOT_FOUND（不泄露存在性）。 */
    private CurrentTask currentTask(long taskId, long userId) {
        List<CurrentTask> rows = jdbc.query(CURRENT_TASK_SQL,
                (rs, rowNum) -> new CurrentTask(rs.getLong("id"), rs.getString("scene"),
                        parseKeywords(rs.getString("keywords"))),
                taskId, userId);
        if (rows.isEmpty()) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务 " + taskId + " 不存在");
        }
        return rows.get(0);
    }

    /** limit 归一：缺省 = 3；< 1 → 400；> 10 → 10（卡面「最大 10」按截断处理，不报错）。 */
    public static int normalizeLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        if (limit < 1) {
            throw new ApiException(400, "INVALID_PARAM", "limit 必须为正整数");
        }
        return Math.min(limit, MAX_LIMIT);
    }

    /** JSONB 文本 → 字符串列表；null/空/坏 JSON/非数组 → 空列表（不炸接口，与列表页同口径）。 */
    List<String> parseKeywords(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            List<String> parsed = mapper.readValue(raw, new TypeReference<List<String>>() { });
            return parsed == null ? List.of() : parsed;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 归一：去首尾空白、忽略空串、大小写不敏感去重（保持插入顺序，便于调试）。 */
    static Set<String> normalizeKeywords(List<String> keywords) {
        Set<String> out = new LinkedHashSet<>();
        for (String keyword : keywords) {
            if (keyword == null) {
                continue;
            }
            String trimmed = keyword.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed.toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    /** 两个归一化关键词集合的重合数。 */
    static int overlap(Set<String> left, Set<String> right) {
        if (left.isEmpty() || right.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (String keyword : left) {
            if (right.contains(keyword)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 展示标题：display_name（非空白）|| ai_title（非空白）|| 清洗后的原文件名 || 「任务 N」。
     * 原文件名从 source_uri 末段取（与列表 originalName 同口径）。
     */
    static String displayTitleOf(String displayName, String aiTitle, String sourceUri, long taskId) {
        if (displayName != null && !displayName.isBlank()) {
            return displayName.trim();
        }
        if (aiTitle != null && !aiTitle.isBlank()) {
            return aiTitle.trim();
        }
        String cleaned = cleanFileName(TaskListSupport.originalNameOf(sourceUri));
        return cleaned.isEmpty() ? "任务 " + taskId : cleaned;
    }

    /** 去常见音视频/字幕扩展名；超过 60 字截断加省略号（与前端 cleanFileName 一致）。 */
    static String cleanFileName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String name = MEDIA_EXT.matcher(raw.trim()).replaceFirst("");
        return name.length() <= TITLE_MAX_CHARS ? name : name.substring(0, TITLE_MAX_CHARS) + "…";
    }
}