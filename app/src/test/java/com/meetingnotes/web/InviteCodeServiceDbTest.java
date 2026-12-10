package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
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
 * （重复撤销保留首次 revoked_at）；④不存在的 id → 404；⑤**真实事务回滚/提交**（手动 setAutoCommit(false)，
 * 不经 Spring @Transactional 代理、不用 mock——注册失败时邀请码次数必须回滚）。
 * 真 PG 类型/索引由隔离栈在库副本上验证。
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

    /* ---- P4-C1 复核 medium：真实事务语义（注册流程 = 消费码 + 建号同一事务） ---- */

    /**
     * 回滚：手动事务里 {@code consume} 成功（同事务内可见 +1），随后模拟「建号失败」抛异常并
     * {@code rollback()} —— 提交后的真实数据必须仍是 0（码的次数不被白吃）。
     *
     * <p>实现要点：{@link SingleConnectionDataSource} 把 JdbcTemplate 固定在同一条物理连接上，才能让
     * {@code consume} 的 UPDATE 落在我们手动开启的事务里；Mockito 的 @Transactional 不经过代理，
     * 用它冒充事务会假绿（K-129 同类坑）。
     */
    @Test
    void consumeRollsBackWhenUserCreationFails() throws Exception {
        insert("ROLLBACK-CODE", 5, 0, null, null);

        try (Connection conn = DriverManager.getConnection(URL)) {
            conn.setAutoCommit(false);
            SingleConnectionDataSource txDataSource = new SingleConnectionDataSource(conn, true);
            JdbcTemplate txJdbc = new JdbcTemplate(txDataSource);
            InviteCodeService txService = new InviteCodeService(
                    txJdbc, InviteCodeService.RegistrationMode.INVITE);

            txService.consume("ROLLBACK-CODE");
            // 同一事务内可见 +1：条件自增确实执行了（不是没跑却断言 0 的假绿）
            assertEquals(1, txJdbc.queryForObject(
                    "SELECT used_count FROM invite_code WHERE code = 'ROLLBACK-CODE'", Integer.class));

            try {
                throw new IllegalStateException("模拟建号失败（例如并发撞用户唯一索引）");
            } catch (IllegalStateException expected) {
                conn.rollback(); // 与 AuthService.register 的 @Transactional 回滚同语义
            }
        }

        // 另一条连接读已提交数据：回滚后 used_count 必须归零
        assertEquals(0, jdbc.queryForObject(
                "SELECT used_count FROM invite_code WHERE code = 'ROLLBACK-CODE'", Integer.class),
                "注册失败回滚后，邀请码 used_count 不得增加");
    }

    /** 对照：同一事务里 {@code consume} 后 {@code commit()} —— 真实数据 used_count = 1（增量正常持久化）。 */
    @Test
    void consumeCommitPersistsUsedCount() throws Exception {
        insert("COMMIT-CODE", 5, 0, null, null);

        try (Connection conn = DriverManager.getConnection(URL)) {
            conn.setAutoCommit(false);
            SingleConnectionDataSource txDataSource = new SingleConnectionDataSource(conn, true);
            JdbcTemplate txJdbc = new JdbcTemplate(txDataSource);
            InviteCodeService txService = new InviteCodeService(
                    txJdbc, InviteCodeService.RegistrationMode.INVITE);

            txService.consume("COMMIT-CODE");
            conn.commit();
        }

        assertEquals(1, jdbc.queryForObject(
                "SELECT used_count FROM invite_code WHERE code = 'COMMIT-CODE'", Integer.class),
                "提交后 used_count 必须 +1");
    }
}