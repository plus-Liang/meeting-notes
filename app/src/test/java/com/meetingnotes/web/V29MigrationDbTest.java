package com.meetingnotes.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6 卡片：V29 迁移的**真实执行**（H2 MODE=PostgreSQL，执行迁移文件本体，防测试副本漂移）。
 *
 * <p>钉住三件事：
 * ① {@code task_result.ai_title} 列建成且默认 NULL（旧任务 = 未生成，不回填、不伪造）；
 * ② updated_at **不新增列**——V1 已有 {@code task.updated_at}，V29 只做防御性回填：
 *    仅 updated_at IS NULL 的行补 created_at，已有值一行不改（不覆盖队列时延/状态时间）；
 * ③ 迁移是纯增量：不删除/不改 V1–V28 的列。
 */
class V29MigrationDbTest {

    private static final String URL = "jdbc:h2:mem:v29migration;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";

    private JdbcTemplate jdbc;

    @BeforeEach
    void applyV29OnPreV29Schema() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP TABLE IF EXISTS task_result");
        jdbc.execute("DROP TABLE IF EXISTS task");
        // pre-V29 最小形状：task_result 无 ai_title；task.updated_at 与 V1 同名同义（测试允许 NULL 以验证防御回填）
        jdbc.execute("CREATE TABLE task (id BIGINT PRIMARY KEY, created_at TIMESTAMP WITH TIME ZONE, "
                + "updated_at TIMESTAMP WITH TIME ZONE)");
        jdbc.execute("CREATE TABLE task_result (task_id BIGINT PRIMARY KEY, summary TEXT, template VARCHAR(32))");
        jdbc.update("INSERT INTO task (id, created_at, updated_at) VALUES (1, "
                + "TIMESTAMP WITH TIME ZONE '2026-01-02 03:04:05+08', NULL)");
        jdbc.update("INSERT INTO task (id, created_at, updated_at) VALUES (2, "
                + "TIMESTAMP WITH TIME ZONE '2026-01-02 03:04:05+08', "
                + "TIMESTAMP WITH TIME ZONE '2026-02-03 04:05:06+08')");
        for (String statement : readV29Statements()) {
            jdbc.execute(statement);
        }
    }

    private List<String> readV29Statements() throws Exception {
        InputStream stream = V29MigrationDbTest.class.getResourceAsStream(
                "/db/migration/V29__task_result_ai_title.sql");
        if (stream == null) {
            throw new IllegalStateException("classpath 找不到 V29__task_result_ai_title.sql");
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

    @Test
    void aiTitleColumnExistsAndDefaultsToNullForLegacyRows() {
        jdbc.update("INSERT INTO task_result (task_id, summary) VALUES (1, '旧摘要')");
        assertNull(jdbc.queryForObject("SELECT ai_title FROM task_result WHERE task_id = 1", String.class),
                "V29 之前的旧任务 ai_title = NULL（未生成，不回填）");
        jdbc.update("UPDATE task_result SET ai_title = ? WHERE task_id = 1", "AI 标题");
        assertEquals("AI 标题",
                jdbc.queryForObject("SELECT ai_title FROM task_result WHERE task_id = 1", String.class),
                "ai_title 可写（TEXT）");
    }

    @Test
    void nullUpdatedAtIsBackfilledFromCreatedAtAndExistingValueKept() {
        OffsetDateTime backfilled = jdbc.queryForObject("SELECT updated_at FROM task WHERE id = 1",
                OffsetDateTime.class);
        OffsetDateTime created = jdbc.queryForObject("SELECT created_at FROM task WHERE id = 1",
                OffsetDateTime.class);
        assertEquals(created, backfilled, "updated_at 为 NULL 的旧行回填 created_at");

        OffsetDateTime untouched = jdbc.queryForObject("SELECT updated_at FROM task WHERE id = 2",
                OffsetDateTime.class);
        assertEquals(OffsetDateTime.parse("2026-02-03T04:05:06+08:00").toInstant(), untouched.toInstant(),
                "已有 updated_at 的行一行不许改（队列时延/状态时间不被覆盖）");
    }

    @Test
    void migrationIsAdditiveOnly() {
        // 既有列仍在、语义不变：summary/template 可读写（V1/V24 列未被动过）
        jdbc.update("INSERT INTO task_result (task_id, summary, template) VALUES (2, '摘要', 'content')");
        assertEquals("content", jdbc.queryForObject(
                "SELECT template FROM task_result WHERE task_id = 2", String.class));
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_name = 'TASK_RESULT' AND column_name = 'AI_TITLE'", Integer.class) > 0,
                "ai_title 列存在");
    }
}