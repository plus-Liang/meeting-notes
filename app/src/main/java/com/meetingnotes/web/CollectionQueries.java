package com.meetingnotes.web;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 笔记集成员查询（从 {@link CollectionStore} 拆出）：SQL 条件、计数、批量状态加载与展示映射。
 *
 * <p>「可用成员」全链路同一口径：**本人 + {@code status='DONE'} + {@code task.deleted_at IS NULL}**；
 * 移出的只是 Java 位置，口径/参数顺序不变。
 */
final class CollectionQueries {

    /** 详情 / Agent 解析的成员查询：只读当前仍可用的材料，按加入集合时间倒序。 */
    static final String SELECT_MEMBERS = """
            SELECT t.id, t.display_name, r.ai_title, t.source_uri, r.summary, t.updated_at,
                   %s AS material_type
            FROM note_collection_item i
            JOIN task t ON t.id = i.task_id
                       AND t.user_id = ? AND t.status = 'DONE' AND t.deleted_at IS NULL
            LEFT JOIN task_result r ON r.task_id = t.id
            WHERE i.collection_id = ?
            ORDER BY i.created_at DESC, i.id DESC
            """.formatted(AgentMaterialsController.TYPE_CASE);

    /** 列表成员计数：与详情同一个 JOIN 条件，避免「列表说 3 条、点进去只有 2 条」。 */
    static final String COUNT_MEMBERS = """
            SELECT COUNT(*) FROM note_collection_item i
            JOIN task t ON t.id = i.task_id
                       AND t.user_id = ? AND t.status = 'DONE' AND t.deleted_at IS NULL
            WHERE i.collection_id = ?
            """;

    static final String EXISTS_OWNED = "SELECT COUNT(*) FROM note_collection "
            + "WHERE id = ? AND user_id = ? AND deleted_at IS NULL";

    private CollectionQueries() {
    }

    /** 成员行 → 详情视图（title/summary 口径同材料列表）。 */
    static CollectionView.MaterialItem material(ResultSet rs) throws SQLException {
        long taskId = rs.getLong("id");
        return new CollectionView.MaterialItem(
                taskId,
                MaterialDisplay.title(rs.getString("display_name"), rs.getString("ai_title"),
                        rs.getString("source_uri"), taskId),
                MaterialDisplay.clip(rs.getString("summary")),
                rs.getString("material_type"),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    static long countMembers(JdbcTemplate jdbc, long userId, long collectionId) {
        Long count = jdbc.queryForObject(COUNT_MEMBERS, Long.class, userId, collectionId);
        return count == null ? 0L : count;
    }

    /** 列表用的相关子查询（引用外层别名 c）；与 {@link #COUNT_MEMBERS} 同一 JOIN 条件。 */
    static String memberCountExpression() {
        return "COUNT(*) FROM note_collection_item i "
                + "JOIN task t ON t.id = i.task_id AND t.user_id = c.user_id "
                + "AND t.status = 'DONE' AND t.deleted_at IS NULL "
                + "WHERE i.collection_id = c.id";
    }

    static Map<Long, TaskStatus> loadTasks(JdbcTemplate jdbc, List<Long> taskIds) {
        String placeholders = String.join(",", Collections.nCopies(taskIds.size(), "?"));
        Map<Long, TaskStatus> tasks = new LinkedHashMap<>();
        jdbc.query("SELECT id, user_id, status FROM task WHERE id IN (" + placeholders + ")"
                        + " AND deleted_at IS NULL",
                rs -> {
                    tasks.put(rs.getLong("id"),
                            new TaskStatus(rs.getLong("user_id"), rs.getString("status")));
                },
                taskIds.toArray());
        return tasks;
    }

    static Map<Long, Boolean> existingMembers(JdbcTemplate jdbc, long collectionId, List<Long> taskIds) {
        String placeholders = String.join(",", Collections.nCopies(taskIds.size(), "?"));
        List<Object> args = new ArrayList<>(taskIds.size() + 1);
        args.add(collectionId);
        args.addAll(taskIds);
        Map<Long, Boolean> existing = new LinkedHashMap<>();
        jdbc.query("SELECT task_id FROM note_collection_item WHERE collection_id = ?"
                        + " AND task_id IN (" + placeholders + ")",
                rs -> {
                    existing.put(rs.getLong("task_id"), Boolean.TRUE);
                },
                args.toArray());
        return existing;
    }

    /** 集合是否属于当前用户且未软删（Agent 预检的第一步）。 */
    static boolean owned(JdbcTemplate jdbc, long userId, long collectionId) {
        Integer count = jdbc.queryForObject(EXISTS_OWNED, Integer.class, collectionId, userId);
        return count != null && count > 0;
    }

    /** 集合内最近 N 条仍可用的 DONE 材料 id（按加入集合时间倒序；空集合返回空列表）。 */
    static List<Long> recentDoneTaskIds(JdbcTemplate jdbc, long userId,
                                        long collectionId, int limit) {
        return jdbc.query("""
                        SELECT i.task_id FROM note_collection_item i
                        JOIN task t ON t.id = i.task_id
                                   AND t.user_id = ? AND t.status = 'DONE' AND t.deleted_at IS NULL
                        WHERE i.collection_id = ?
                        ORDER BY i.created_at DESC, i.id DESC
                        LIMIT ?
                        """,
                (rs, rowNum) -> rs.getLong("task_id"), userId, collectionId, limit);
    }

    record TaskStatus(long userId, String status) {
    }
}
