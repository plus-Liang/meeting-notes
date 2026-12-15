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
 * P2b：V30 迁移的**真实执行**（H2 MODE=PostgreSQL，执行迁移文件本体，防测试副本漂移）。
 *
 * <p>H2 没有 PostgreSQL 的 JSONB 类型（与 V23 测试同口径）：测试把 {@code JSONB} 归一化为
 * {@code JSON}、{@code TIMESTAMPTZ} 归一化为 {@code TIMESTAMP WITH TIME ZONE} 执行；
 * 真正的 PG 类型/COMMENT 由 8080 实机（Flyway 在真库上跑 V30）验证。
 *
 * <p>钉住四件事：
 * ① 新表列齐（id/user_id/title/summary/action_items/sources/notes/content_md/created_at/
 *    updated_at/deleted_at），软删列可空；
 * ② title CHECK 1..80：空串、81 字被拒，80 字通过；
 * ③ 白名单列 NOT NULL：缺 summary/action_items 等直接失败（应用层不会漏写）；
 * ④ 纯增量：迁移不碰既有表（夹具里的 task/task_result 行数/内容原样）。
 */
class V30MigrationDbTest {

    private static final String URL = "jdbc:h2:mem:v30migration;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";

    private JdbcTemplate jdbc;

    @BeforeEach
    void applyV30OnPreV30Schema() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        // pre-V30 既有表最小形状：V30 只建新表，不允许改到它们
        jdbc.execute("CREATE TABLE task (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, status VARCHAR(16))");
        jdbc.execute("CREATE TABLE task_result (task_id BIGINT PRIMARY KEY, summary TEXT)");
        jdbc.update("INSERT INTO task (id, user_id, status) VALUES (951, 1, 'DONE')");
        jdbc.update("INSERT INTO task_result (task_id, summary) VALUES (951, '既有摘要')");
        for (String statement : readV30Statements()) {
            jdbc.execute(statement);
        }
    }

    private List<String> readV30Statements() throws Exception {
        InputStream stream = V30MigrationDbTest.class.getResourceAsStream(
                "/db/migration/V30__agent_summary_card.sql");
        if (stream == null) {
            throw new IllegalStateException("classpath 找不到 V30__agent_summary_card.sql");
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            List<String> out = new ArrayList<>();
            StringBuilder sb = new StringBuilder();
            for (String line; (line = reader.readLine()) != null; ) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                    continue;
                }
                sb.append(line.replace("JSONB", "JSON")
                        .replace("TIMESTAMPTZ", "TIMESTAMP WITH TIME ZONE")).append('\n');
                if (trimmed.endsWith(";")) {
                    out.add(sb.toString().trim());
                    sb.setLength(0);
                }
            }
            return out;
        }
    }

    @Test
    void cardTableHasAllWhitelistColumnsAndNullableSoftDelete() {
        List<String> columns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_name = 'AGENT_SUMMARY_CARD' ORDER BY ordinal_position",
                String.class);
        assertEquals(List.of("ID", "USER_ID", "TITLE", "SUMMARY", "ACTION_ITEMS", "SOURCES",
                        "NOTES", "CONTENT_MD", "CREATED_AT", "UPDATED_AT", "DELETED_AT"),
                columns, "V30 白名单列必须齐全且顺序稳定");

        jdbc.update("INSERT INTO agent_summary_card (user_id, title, summary, action_items, sources, notes, "
                + "content_md) VALUES (1, '标题', '摘要', '[]', '[]', '[]', 'md')");
        Integer deleted = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_summary_card WHERE deleted_at IS NULL", Integer.class);
        assertEquals(1, deleted, "新建卡的 deleted_at 默认 NULL（未软删）");
    }

    @Test
    void titleCheckEnforcesOneToEightyCharacters() {
        assertThrows(RuntimeException.class, () -> insertCard(""),
                "空标题必须被 CHECK 拒绝（应用层会先补生成，绕过即脏数据）");
        assertThrows(RuntimeException.class, () -> insertCard("题".repeat(81)),
                "81 字必须被 CHECK 拒绝（上限 80）");
        insertCard("题".repeat(80));
        assertEquals("题".repeat(80), jdbc.queryForObject(
                "SELECT title FROM agent_summary_card WHERE user_id = 1", String.class),
                "80 字边界必须通过");
    }

    @Test
    void whitelistColumnsAreNotNullAndSoftDeleteIsUpdateOnly() {
        jdbc.update("INSERT INTO agent_summary_card (user_id, title, summary, action_items, sources, notes, "
                + "content_md) VALUES (2, '卡', '摘要', '[]', '[]', '[]', 'md')");
        assertThrows(RuntimeException.class, () -> jdbc.update(
                "INSERT INTO agent_summary_card (user_id, title, content_md) VALUES (2, '缺列', 'md')"),
                "summary/action_items/sources/notes 缺失必须失败（应用层不允许漏写）");

        jdbc.update("UPDATE agent_summary_card SET deleted_at = CURRENT_TIMESTAMP WHERE user_id = 2");
        assertNotNull(jdbc.queryForObject(
                "SELECT deleted_at FROM agent_summary_card WHERE user_id = 2", Object.class),
                "软删只写 deleted_at，行仍在（不物理删）");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_summary_card WHERE user_id = 2", Integer.class),
                "软删后行数不变");
    }

    @Test
    void migrationIsAdditiveAndLeavesExistingTablesUntouched() {
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM task", Integer.class));
        assertEquals("既有摘要", jdbc.queryForObject(
                "SELECT summary FROM task_result WHERE task_id = 951", String.class));
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_name = 'TASK_RESULT' AND column_name = 'SUMMARY'", Integer.class) > 0,
                "V30 不得删除既有列");
    }

    private void insertCard(String title) {
        jdbc.update("INSERT INTO agent_summary_card (user_id, title, summary, action_items, sources, notes, "
                + "content_md) VALUES (1, ?, '摘要', '[]', '[]', '[]', 'md')", title);
    }
}