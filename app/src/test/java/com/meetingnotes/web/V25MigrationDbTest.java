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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4-C1：V25 迁移的**真实执行**（H2 MODE=PostgreSQL，执行迁移文件本体）——钉住
 * ①表/列/唯一索引建成；②max_uses DEFAULT 1；③CHECK（max_uses≥1 / used_count≥0）拒绝非法值；
 * ④code UNIQUE。真 PG 的 TIMESTAMPTZ/COMMENT 由隔离栈在库副本上验证。
 */
class V25MigrationDbTest {

    private static final String URL = "jdbc:h2:mem:v25migration;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";

    private JdbcTemplate jdbc;

    @BeforeEach
    void applyV25() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP TABLE IF EXISTS invite_code");
        for (String statement : readV25Statements()) {
            jdbc.execute(statement);
        }
    }

    private List<String> readV25Statements() throws Exception {
        InputStream stream = V25MigrationDbTest.class.getResourceAsStream(
                "/db/migration/V25__invite_code.sql");
        if (stream == null) {
            throw new IllegalStateException("classpath 找不到 V25__invite_code.sql");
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
    void tableAndColumnsExist() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
                + "WHERE table_name = 'INVITE_CODE' AND column_name IN "
                + "('ID','CODE','CREATED_BY','MAX_USES','USED_COUNT','EXPIRES_AT','REVOKED_AT','CREATED_AT')",
                Integer.class);
        assertEquals(8, count, "V25 的 8 个列必须全部存在");
    }

    @Test
    void maxUsesDefaultsToOneAndCreatedAtDefaultsNow() {
        jdbc.update("INSERT INTO invite_code (code, created_by) VALUES ('DEFAULTS', 1)");
        assertEquals(1, jdbc.queryForObject(
                "SELECT max_uses FROM invite_code WHERE code = 'DEFAULTS'", Integer.class));
        assertEquals(0, jdbc.queryForObject(
                "SELECT used_count FROM invite_code WHERE code = 'DEFAULTS'", Integer.class));
        assertTrue(jdbc.queryForObject(
                "SELECT created_at IS NOT NULL FROM invite_code WHERE code = 'DEFAULTS'", Boolean.class));
    }

    @Test
    void negativeMaxUsesAndUsedCountAreRejectedByCheck() {
        assertThrows(Exception.class, () -> jdbc.update(
                "INSERT INTO invite_code (code, created_by, max_uses) VALUES ('BAD-MAX', 1, 0)"),
                "max_uses >= 1 的 CHECK 必须拒绝 0");
        assertThrows(Exception.class, () -> jdbc.update(
                "INSERT INTO invite_code (code, created_by, max_uses, used_count) VALUES ('BAD-USED', 1, 1, -1)"),
                "used_count >= 0 的 CHECK 必须拒绝负数");
    }

    @Test
    void codeIsUnique() {
        jdbc.update("INSERT INTO invite_code (code, created_by) VALUES ('DUP', 1)");
        assertThrows(Exception.class, () -> jdbc.update(
                "INSERT INTO invite_code (code, created_by) VALUES ('DUP', 2)"));
    }
}