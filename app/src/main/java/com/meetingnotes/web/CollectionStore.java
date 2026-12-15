package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * P3a：笔记集的**唯一读写入口**（表 {@code note_collection} / {@code note_collection_item}，V31）。
 *
 * <p>隔离与软删写死在每条 SQL 里：读/改/删都带 {@code user_id}、带 {@code deleted_at IS NULL}；
 * 删集合只写 {@code deleted_at}；成员关系是物理增删（集合详情按 task 当前状态再过滤）。
 *
 * <p>「可用成员」全链路同一口径：**本人 + {@code status='DONE'} + {@code task.deleted_at IS NULL}**。
 * 计数、详情、Agent 集合解析都走这个 JOIN 条件，所以材料被软删/重跑后，集合里自然不再出现它，
 * 也不会把失效 id 转发给 B。
 *
 * <p>添加材料「全部合法才加」：先校验集合归属，再一次性校验所有 task（缺失/他人 → 404，
 * 未完成 → 409），最后才插入；已存在的成员跳过（重复跳过），整个方法一个事务。
 */
@Component
public class CollectionStore {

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

    static final String SELECT_ONE = "SELECT id, name, description, created_at, updated_at "
            + "FROM note_collection WHERE id = ? AND user_id = ? AND deleted_at IS NULL";

    static final String EXISTS_OWNED = "SELECT COUNT(*) FROM note_collection "
            + "WHERE id = ? AND user_id = ? AND deleted_at IS NULL";

    static final String SOFT_DELETE = "UPDATE note_collection SET deleted_at = now(), updated_at = now() "
            + "WHERE id = ? AND user_id = ? AND deleted_at IS NULL";

    static final String TOUCH = "UPDATE note_collection SET updated_at = now() "
            + "WHERE id = ? AND user_id = ? AND deleted_at IS NULL";

    private final JdbcTemplate jdbc;

    public CollectionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /* ---------------- 集合 CRUD ---------------- */

    /** 新建集合并返回列表项（item_count 恒为 0）。 */
    public CollectionView.Item create(long userId, String name, String description) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            /* 显式只取 id：H2/PgJDBC 在 RETURN_GENERATED_KEYS 下可能回传多列，
             * GeneratedKeyHolder.getKey() 在多列时直接抛异常（V30 同坑，见 AgentSummaryCardStore）。 */
            PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO note_collection (user_id, name, description) VALUES (?, ?, ?)",
                    new String[]{"id"});
            statement.setLong(1, userId);
            statement.setString(2, name);
            statement.setString(3, description);
            return statement;
        }, keys);
        Number key = keys.getKey();
        if (key == null) {
            throw new IllegalStateException("note_collection INSERT 未返回主键");
        }
        return findItem(userId, key.longValue()).orElseThrow(
                () -> new IllegalStateException("note_collection 刚写入却读不到 id=" + key));
    }

    /** 列表：本人、未软删、按最近更新倒序；{@code q} 在名称/描述上做参数化模糊匹配。 */
    public CollectionView.Page list(long userId, int limit, String q) {
        StringBuilder sql = new StringBuilder(
                "SELECT c.id, c.name, c.description, c.created_at, c.updated_at, "
                        + "(SELECT " + memberCountExpression() + ") AS item_count "
                        + "FROM note_collection c "
                        + "WHERE c.user_id = ? AND c.deleted_at IS NULL");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (q != null && !q.isBlank()) {
            String like = "%" + q.trim().replace("\\", "\\\\")
                    .replace("%", "\\%").replace("_", "\\_").toLowerCase(Locale.ROOT) + "%";
            sql.append(" AND (LOWER(c.name) LIKE ? ESCAPE '\\'"
                    + " OR LOWER(COALESCE(c.description,'')) LIKE ? ESCAPE '\\')");
            args.add(like);
            args.add(like);
        }
        sql.append(" ORDER BY c.updated_at DESC, c.id DESC LIMIT ?");
        args.add(limit);

        List<CollectionView.Item> items = jdbc.query(sql.toString(),
                (rs, rowNum) -> new CollectionView.Item(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("description"),
                        rs.getLong("item_count"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class)),
                args.toArray());
        return new CollectionView.Page(List.copyOf(items));
    }

    /** 详情：不存在 / 非本人 / 已软删 → 空（controller 统一转 404，不泄露存在性）。 */
    public Optional<CollectionView.Detail> find(long userId, long id) {
        Optional<CollectionView.Item> meta = findItem(userId, id);
        if (meta.isEmpty()) {
            return Optional.empty();
        }
        List<CollectionView.MaterialItem> members = jdbc.query(SELECT_MEMBERS,
                (rs, rowNum) -> {
                    long taskId = rs.getLong("id");
                    return new CollectionView.MaterialItem(
                            taskId,
                            title(rs.getString("display_name"), rs.getString("ai_title"),
                                    rs.getString("source_uri"), taskId),
                            clip(rs.getString("summary")),
                            rs.getString("material_type"),
                            rs.getObject("updated_at", OffsetDateTime.class));
                },
                userId, id);
        CollectionView.Item item = meta.get();
        return Optional.of(new CollectionView.Detail(item.id(), item.name(), item.description(),
                item.itemCount(), List.copyOf(members), item.createdAt(), item.updatedAt()));
    }

    /**
     * 改名 / 改描述（PATCH 语义）：只在传入的字段上更新，未传的保持原值；
     * description 传空串 = 清空（落 NULL）。集合不存在/非本人/已删 → 空。
     */
    public Optional<CollectionView.Item> update(long userId, long id,
                                                 String name, boolean namePresent,
                                                 String description, boolean descriptionPresent) {
        Optional<CollectionView.Item> current = findItem(userId, id);
        if (current.isEmpty()) {
            return Optional.empty();
        }
        String finalName = namePresent ? name : current.get().name();
        String finalDescription = descriptionPresent
                ? (description == null || description.isEmpty() ? null : description)
                : current.get().description();
        jdbc.update("UPDATE note_collection SET name = ?, description = ?, updated_at = now() "
                        + "WHERE id = ? AND user_id = ? AND deleted_at IS NULL",
                finalName, finalDescription, id, userId);
        return findItem(userId, id);
    }

    /** 软删集合：true = 本次真的删了；false = 不存在 / 非本人 / 已删。 */
    public boolean softDelete(long userId, long id) {
        return jdbc.update(SOFT_DELETE, id, userId) > 0;
    }

    /* ---------------- 成员 ---------------- */

    /**
     * 添加成员：全部 task 合法才加；已存在成员跳过。
     *
     * @throws ApiException 404 COLLECTION_NOT_FOUND / 404 TASK_NOT_FOUND / 409 TASK_NOT_DONE
     */
    @Transactional
    public CollectionView.AddResult addItems(long userId, long collectionId, List<Long> taskIds) {
        if (!owned(userId, collectionId)) {
            throw new ApiException(404, CollectionContract.CODE_COLLECTION_NOT_FOUND,
                    CollectionContract.MSG_COLLECTION_NOT_FOUND);
        }
        Map<Long, TaskStatus> tasks = loadTasks(taskIds);
        for (Long taskId : taskIds) {
            TaskStatus task = tasks.get(taskId);
            if (task == null || task.userId() != userId) {
                throw new ApiException(404, AgentSessionContract.CODE_TASK_NOT_FOUND,
                        AgentSessionContract.MSG_TASK_NOT_FOUND);
            }
            if (!AgentSessionContract.TASK_STATUS_DONE.equals(task.status())) {
                throw new ApiException(409, AgentSessionContract.CODE_TASK_NOT_DONE,
                        AgentSessionContract.MSG_TASK_NOT_DONE);
            }
        }

        Map<Long, Boolean> existing = existingMembers(collectionId, taskIds);
        List<Object[]> inserts = new ArrayList<>();
        int skipped = 0;
        for (Long taskId : taskIds) {
            if (existing.containsKey(taskId)) {
                skipped++;
            } else {
                inserts.add(new Object[]{collectionId, taskId});
            }
        }
        if (!inserts.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO note_collection_item (collection_id, task_id) VALUES (?, ?)", inserts);
            jdbc.update(TOUCH, collectionId, userId);
        }
        return new CollectionView.AddResult(collectionId, inserts.size(), skipped, countMembers(userId, collectionId));
    }

    /**
     * 移除一个成员：集合不存在/非本人 → 404 COLLECTION_NOT_FOUND；成员不在集合里 → 404 TASK_NOT_FOUND。
     *
     * @throws ApiException 404
     */
    @Transactional
    public void removeItem(long userId, long collectionId, long taskId) {
        if (!owned(userId, collectionId)) {
            throw new ApiException(404, CollectionContract.CODE_COLLECTION_NOT_FOUND,
                    CollectionContract.MSG_COLLECTION_NOT_FOUND);
        }
        int deleted = jdbc.update(
                "DELETE FROM note_collection_item WHERE collection_id = ? AND task_id = ?",
                collectionId, taskId);
        if (deleted == 0) {
            throw new ApiException(404, AgentSessionContract.CODE_TASK_NOT_FOUND,
                    AgentSessionContract.MSG_TASK_NOT_FOUND);
        }
        jdbc.update(TOUCH, collectionId, userId);
    }

    /* ---------------- Agent 集合解析（与多选同一跳，静态入口避免改 controller 构造器） ---------------- */

    /** 集合是否属于当前用户且未软删（Agent 预检的第一步）。 */
    public static boolean owned(JdbcTemplate jdbc, long userId, long collectionId) {
        Integer count = jdbc.queryForObject(EXISTS_OWNED, Integer.class, collectionId, userId);
        return count != null && count > 0;
    }

    /** 集合内最近 N 条仍可用的 DONE 材料 id（按加入集合时间倒序；空集合返回空列表）。 */
    public static List<Long> recentDoneTaskIds(JdbcTemplate jdbc, long userId,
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

    /* ---------------- 内部 ---------------- */

    private record TaskStatus(long userId, String status) {
    }

    private Optional<CollectionView.Item> findItem(long userId, long id) {
        List<Object[]> rows = jdbc.query(SELECT_ONE,
                (rs, rowNum) -> new Object[]{
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("description"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getObject("updated_at", OffsetDateTime.class)},
                id, userId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Object[] row = rows.get(0);
        return Optional.of(new CollectionView.Item(
                (Long) row[0], (String) row[1], (String) row[2], countMembers(userId, (Long) row[0]),
                (OffsetDateTime) row[3], (OffsetDateTime) row[4]));
    }

    private boolean owned(long userId, long collectionId) {
        return owned(jdbc, userId, collectionId);
    }

    private long countMembers(long userId, long collectionId) {
        Long count = jdbc.queryForObject(COUNT_MEMBERS, Long.class, userId, collectionId);
        return count == null ? 0L : count;
    }

    /** 列表用的相关子查询（引用外层别名 c）；与 {@link #COUNT_MEMBERS} 同一 JOIN 条件。 */
    private static String memberCountExpression() {
        return "COUNT(*) FROM note_collection_item i "
                + "JOIN task t ON t.id = i.task_id AND t.user_id = c.user_id "
                + "AND t.status = 'DONE' AND t.deleted_at IS NULL "
                + "WHERE i.collection_id = c.id";
    }

    private Map<Long, TaskStatus> loadTasks(List<Long> taskIds) {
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

    private Map<Long, Boolean> existingMembers(long collectionId, List<Long> taskIds) {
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

    /* ---------------- 展示字段（与 AgentMaterialsController 同口径，只读） ---------------- */

    static String title(String displayName, String aiTitle, String sourceUri, long id) {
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

    private static String clip(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= AgentMaterialsController.SUMMARY_CHARS
                ? trimmed : trimmed.substring(0, AgentMaterialsController.SUMMARY_CHARS);
    }
}