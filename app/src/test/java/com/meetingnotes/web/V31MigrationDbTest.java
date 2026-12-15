package com.meetingnotes.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3a：V31 迁移的**真实执行**（H2 MODE=PostgreSQL，执行迁移文件本体，防测试副本漂移）。
 *
 * <p>与 V23/V30 同口径：H2 没有 PostgreSQL 的 {@code TIMESTAMPTZ}，测试把
 * {@code TIMESTAMPTZ} 归一化为 {@code TIMESTAMP WITH TIME ZONE} 执行；真正的 PG 类型/COMMENT
 * 由 8080 实机（Flyway 在真库上跑 V31）验证。
 *
 * <p>钉住：① 两张表列齐、软删列可空；② name 1..40、description ≤200 的 CHECK；
 * ③ (collection_id, task_id) 唯一；④ 删除只写 deleted_at（集合行仍在）；
 * ⑤ 纯增量：迁移不碰既有 task/task_result。
 */
class V31MigrationDbTest {

    private static final String URL = "jdbc:h2:mem:v31migration;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";

    private JdbcTemplate jdbc;

    @BeforeEach
    void applyV31OnPreV31Schema() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        // pre-V31 既有表最小形状：V31 只建新表，不允许改到它们
        jdbc.execute("CREATE TABLE task (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, status VARCHAR(16))");
        jdbc.execute("CREATE TABLE task_result (task_id BIGINT PRIMARY KEY, summary TEXT)");
        jdbc.update("INSERT INTO task (id, user_id, status) VALUES (951, 1, 'DONE')");
        jdbc.update("INSERT INTO task_result (task_id, summary) VALUES (951, '既有摘要')");
        for (String statement : readV31Statements()) {
            jdbc.execute(statement);
        }
    }

    private List<String> readV31Statements() throws Exception {
        InputStream stream = V31MigrationDbTest.class.getResourceAsStream(
                "/db/migration/V31__note_collection.sql");
        if (stream == null) {
            throw new IllegalStateException("classpath 找不到 V31__note_collection.sql");
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            List<String> out = new ArrayList<>();
            StringBuilder sb = new StringBuilder();
            for (String line; (line = reader.readLine()) != null; ) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                    continue;
                }
                sb.append(line.replace("TIMESTAMPTZ", "TIMESTAMP WITH TIME ZONE")).append('\n');
                if (trimmed.endsWith(";")) {
                    out.add(sb.toString().trim());
                    sb.setLength(0);
                }
            }
            return out;
        }
    }

    private long insertCollection(long userId, String name, String description) {
        jdbc.update("INSERT INTO note_collection (user_id, name, description) VALUES (?, ?, ?)",
                userId, name, description);
        return jdbc.queryForObject("SELECT MAX(id) FROM note_collection WHERE user_id = ?",
                Long.class, userId);
    }

    @Test
    void collectionTablesHaveAllColumnsAndNullableSoftDelete() {
        List<String> collectionColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_name = 'NOTE_COLLECTION' ORDER BY ordinal_position",
                String.class);
        assertEquals(List.of("ID", "USER_ID", "NAME", "DESCRIPTION", "CREATED_AT", "UPDATED_AT", "DELETED_AT"),
                collectionColumns, "V31 note_collection 列必须齐全且顺序稳定");

        List<String> itemColumns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_name = 'NOTE_COLLECTION_ITEM' ORDER BY ordinal_position",
                String.class);
        assertEquals(List.of("ID", "COLLECTION_ID", "TASK_ID", "CREATED_AT"),
                itemColumns, "V31 note_collection_item 列必须齐全且顺序稳定");

        jdbc.update("INSERT INTO note_collection (user_id, name) VALUES (1, '常看材料')");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM note_collection WHERE deleted_at IS NULL", Integer.class),
                "新建集合 deleted_at 默认 NULL（未软删）");
        assertEquals(null, jdbc.queryForObject(
                "SELECT description FROM note_collection WHERE name = '常看材料'", String.class),
                "description 可省略（NULL）");
    }

    @Test
    void nameCheckEnforcesOneToFortyAndDescriptionCheckEnforcesTwoHundred() {
        assertThrows(RuntimeException.class, () -> insertCollection(1, "", null),
                "空名称必须被 CHECK 拒绝");
        assertThrows(RuntimeException.class, () -> insertCollection(1, "题".repeat(41), null),
                "41 字必须被 CHECK 拒绝（上限 40）");
        insertCollection(1, "题".repeat(40), "描".repeat(200));
        assertEquals("题".repeat(40), jdbc.queryForObject(
                "SELECT name FROM note_collection WHERE user_id = 1", String.class),
                "40 字边界必须通过");
        assertThrows(RuntimeException.class, () -> insertCollection(1, "合法", "描".repeat(201)),
                "描述 201 字必须被 CHECK 拒绝");
    }

    @Test
    void itemUniquePairAndNoPhysicalDeleteOnCollectionSoftDelete() {
        long collectionId = insertCollection(1, "集合", null);
        jdbc.update("INSERT INTO note_collection_item (collection_id, task_id) VALUES (?, 951)", collectionId);
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "INSERT INTO note_collection_item (collection_id, task_id) VALUES (?, 951)", collectionId),
                "(collection_id, task_id) 必须唯一，重复插入失败");

        jdbc.update("UPDATE note_collection SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", collectionId);
        assertNotNull(jdbc.queryForObject(
                "SELECT deleted_at FROM note_collection WHERE id = ?", Object.class, collectionId),
                "软删只写 deleted_at，行仍在（不物理删）");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM note_collection_item WHERE collection_id = ?", Integer.class, collectionId),
                "软删集合不物理删成员关系（读取侧按 deleted_at 过滤）");
    }

    @Test
    void migrationIsAdditiveAndLeavesExistingTablesUntouched() {
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM task", Integer.class));
        assertEquals("既有摘要", jdbc.queryForObject(
                "SELECT summary FROM task_result WHERE task_id = 951", String.class));
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_name = 'TASK' AND column_name = 'STATUS'", Integer.class) > 0,
                "V31 不得删除既有列");
    }
}