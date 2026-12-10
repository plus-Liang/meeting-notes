package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4-C1：邀请码**真实 SQL** 语义（mock jdbc 会假绿，K-129）——H2（MODE=PostgreSQL）执行 V25 迁移文件本体，
 * 再钉住：①条件自增成功/失败四分支（用尽/过期/撤销/不存在）；②列表状态计算；③撤销幂等
 * （重复撤销保留首次 revoked_at）；④不存在的 id → 404。真 PG 类型/索引由隔离栈在库副本上验证。
 */
class InviteCodeServiceDbTest {

    private static final String URL = "jdbc:h2:mem:invitecode;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";

    private JdbcTemplate jdbc;
    private InviteCodeService service;

    @BeforeEach
    void applyV25() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP TABLE IF EXISTS invite_code");
        for (String statement : readV25Statements()) {
            jdbc.execute(statement);
        }
        service = new InviteCodeService(jdbc, InviteCodeService.RegistrationMode.INVITE);
    }

    /** 从 classpath 读 V25 迁移本体（SQL 是唯一事实源，测试不复制 DDL）。 */
    private List<String> readV25Statements() throws Exception {
        InputStream stream = InviteCodeServiceDbTest.class.getResourceAsStream(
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

    private long insert(String code, int maxUses, int usedCount, Timestamp expiresAt, Timestamp revokedAt) {
        jdbc.update("INSERT INTO invite_code (code, created_by, max_uses, used_count, expires_at, revoked_at) "
                + "VALUES (?, 1, ?, ?, ?, ?)", code, maxUses, usedCount, expiresAt, revokedAt);
        return jdbc.queryForObject("SELECT id FROM invite_code WHERE code = ?", Long.class, code);
    }

    private static Timestamp daysFromNow(long days) {
        return Timestamp.from(Instant.now().plus(days, ChronoUnit.DAYS));
    }

    @Test
    void consumeSucceedsAndIncrementsOnce() {
        insert("OK-CODE", 2, 0, null, null);
        service.consume("OK-CODE");
        assertEquals(1, jdbc.queryForObject(
                "SELECT used_count FROM invite_code WHERE code = 'OK-CODE'", Integer.class));
        service.consume("OK-CODE"); // 第 2 次仍可用（max_uses=2）
        assertEquals(2, jdbc.queryForObject(
                "SELECT used_count FROM invite_code WHERE code = 'OK-CODE'", Integer.class));
    }

    @Test
    void consumeOutOfUsesIsInviteExhausted() {
        insert("USED-UP", 1, 1, null, null);
        ApiException e = assertThrows(ApiException.class, () -> service.consume("USED-UP"));
        assertEquals("INVITE_EXHAUSTED", e.getCode());
        assertEquals(400, e.getStatus());
        assertEquals(1, jdbc.queryForObject(
                "SELECT used_count FROM invite_code WHERE code = 'USED-UP'", Integer.class), "失败不得自增");
    }

    @Test
    void consumeExpiredIsInviteExpired() {
        insert("OLD-CODE", 5, 0, daysFromNow(-1), null);
        ApiException e = assertThrows(ApiException.class, () -> service.consume("OLD-CODE"));
        assertEquals("INVITE_EXPIRED", e.getCode());
        assertEquals(0, jdbc.queryForObject(
                "SELECT used_count FROM invite_code WHERE code = 'OLD-CODE'", Integer.class));
    }

    @Test
    void consumeRevokedIsInviteInvalid() {
        insert("REVOKED", 5, 0, null, Timestamp.from(Instant.now()));
        ApiException e = assertThrows(ApiException.class, () -> service.consume("REVOKED"));
        assertEquals("INVITE_INVALID", e.getCode());
    }

    @Test
    void consumeUnknownIsInviteInvalid() {
        ApiException e = assertThrows(ApiException.class, () -> service.consume("NO-SUCH"));
        assertEquals("INVITE_INVALID", e.getCode());
        assertEquals(400, e.getStatus());
    }

    @Test
    void listComputesFourStatuses() {
        insert("ACTIVE", 2, 0, daysFromNow(1), null);
        insert("EXHAUSTED", 1, 1, null, null);
        insert("EXPIRED", 2, 0, daysFromNow(-1), null);
        insert("REVOKED", 2, 0, null, Timestamp.from(Instant.now()));

        Map<String, String> statusByCode = service.list().stream()
                .collect(Collectors.toMap(InviteCodeService.InviteRow::code, InviteCodeService.InviteRow::status));

        assertEquals("active", statusByCode.get("ACTIVE"));
        assertEquals("exhausted", statusByCode.get("EXHAUSTED"));
        assertEquals("expired", statusByCode.get("EXPIRED"));
        assertEquals("revoked", statusByCode.get("REVOKED"));
        assertEquals(4, service.list().size());
    }

    @Test
    void revokeIsIdempotentAndKeepsFirstTimestamp() {
        insert("TO-REVOKE", 1, 0, null, null);
        long id = jdbc.queryForObject("SELECT id FROM invite_code WHERE code = 'TO-REVOKE'", Long.class);

        service.revoke(id);
        Timestamp first = jdbc.queryForObject(
                "SELECT revoked_at FROM invite_code WHERE id = ?", Timestamp.class, id);
        assertTrue(first != null, "首次撤销必须写入 revoked_at");

        service.revoke(id); // 幂等：不抛、不刷新首次时间
        Timestamp second = jdbc.queryForObject(
                "SELECT revoked_at FROM invite_code WHERE id = ?", Timestamp.class, id);
        assertEquals(first.toInstant(), second.toInstant(), "重复撤销保留首次 revoked_at（COALESCE）");
    }

    @Test
    void revokeUnknownIdIs404() {
        ApiException e = assertThrows(ApiException.class, () -> service.revoke(9999L));
        assertEquals(404, e.getStatus());
    }
}