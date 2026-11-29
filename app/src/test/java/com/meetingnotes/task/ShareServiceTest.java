package com.meetingnotes.task;

import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** T4.28：分享创建/撤销——token 只存 SHA256（明文不可查）、TTL 可配、404/400 口径、撤销计数。 */
@ExtendWith(MockitoExtension.class)
class ShareServiceTest {

    @Mock
    private JdbcTemplate jdbc;

    private ShareService newService(int ttlDays) {
        return new ShareService(jdbc, ttlDays);
    }

    @Test
    void createStoresOnlyHashAndHonorsTtl() {
        when(jdbc.query(contains("SELECT status FROM task"),
                ArgumentMatchers.<org.springframework.jdbc.core.ResultSetExtractor<String>>any(),
                eq(7L), eq(1L))).thenReturn("DONE");

        ShareService.ShareCreated created = newService(7).create(1L, 7L);

        // token 明文形状：base64url 无填充 43 字符，无 +/
        assertTrue(created.token().matches("[A-Za-z0-9_-]{43}"), "32B base64url = 43 字符：" + created.token());
        assertTrue(created.url().startsWith("/share.html?token="));
        assertEquals(7L, created.taskId());

        // 落库参数：token_hash = SHA256 hex（64 位）且 ≠ 明文；expires_at ≈ now + 7 天
        ArgumentCaptor<String> hash = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<OffsetDateTime> expires = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(jdbc).update(contains("INSERT INTO share_link"), eq(7L), eq(1L),
                hash.capture(), expires.capture());
        assertTrue(hash.getValue().matches("[0-9a-f]{64}"), "DB 只存 SHA256 hex");
        assertEquals(com.meetingnotes.common.ShareTokens.sha256Hex(created.token()), hash.getValue(),
                "hash 必须等于 token 的 SHA256（DB 里查不到明文）");
        assertNotEquals(created.token(), hash.getValue());
        long days = java.time.temporal.ChronoUnit.DAYS.between(OffsetDateTime.now(), expires.getValue());
        assertTrue(days >= 6 && days <= 8, "TTL=7 天（±1 天时钟余量），实际 " + days);
    }

    @Test
    void ttlConfigurableToTwoDays() {
        when(jdbc.query(contains("SELECT status FROM task"),
                ArgumentMatchers.<org.springframework.jdbc.core.ResultSetExtractor<String>>any(),
                eq(7L), eq(1L))).thenReturn("DONE");

        ShareService.ShareCreated created = newService(2).create(1L, 7L);
        long days = java.time.temporal.ChronoUnit.DAYS.between(OffsetDateTime.now(), created.expiresAt());
        assertTrue(days >= 1 && days <= 3, "SHARE_TTL_DAYS=2 → 过期时间约 2 天后，实际 " + days);
    }

    @Test
    void createRejectsNonDoneWith400() {
        when(jdbc.query(contains("SELECT status FROM task"),
                ArgumentMatchers.<org.springframework.jdbc.core.ResultSetExtractor<String>>any(),
                eq(8L), eq(1L))).thenReturn("RUNNING");

        ApiException e = assertThrows(ApiException.class, () -> newService(7).create(1L, 8L));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
    }

    @Test
    void createMissingTaskReturns404() {
        when(jdbc.query(contains("SELECT status FROM task"),
                ArgumentMatchers.<org.springframework.jdbc.core.ResultSetExtractor<String>>any(),
                eq(99L), eq(1L))).thenReturn(null);

        ApiException e = assertThrows(ApiException.class, () -> newService(7).create(1L, 99L));
        assertEquals(404, e.getStatus());
        assertEquals("TASK_NOT_FOUND", e.getCode());
    }

    @Test
    void revokeAllReturnsAffectedRowsAnd404ForMissing() {
        when(jdbc.query(contains("SELECT 1 FROM task"),
                ArgumentMatchers.<org.springframework.jdbc.core.ResultSetExtractor<Integer>>any(),
                eq(7L), eq(1L))).thenReturn(1);
        when(jdbc.update(contains("revoked_at = now()"), eq(7L))).thenReturn(3);

        assertEquals(3, newService(7).revokeAll(1L, 7L), "撤销条数 = UPDATE 受影响行数");

        when(jdbc.query(contains("SELECT 1 FROM task"),
                ArgumentMatchers.<org.springframework.jdbc.core.ResultSetExtractor<Integer>>any(),
                eq(99L), eq(1L))).thenReturn(null);
        ApiException e = assertThrows(ApiException.class, () -> newService(7).revokeAll(1L, 99L));
        assertEquals(404, e.getStatus());
        assertEquals("TASK_NOT_FOUND", e.getCode());
    }

    @Test
    void existsActiveByHashFalseForRevokedOrExpired() {
        // 伪造/撤销/过期统一走"查不到有效行"→ false（web 层转 404 SHARE_NOT_FOUND，防探测）
        when(jdbc.query(contains("expires_at > now()"),
                ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<Long>>any(),
                any(Object[].class))).thenReturn(List.of());
        assertTrue(!newService(7).existsActiveByHash("deadbeef"), "无有效行 → false");
    }

    /* ===== T4.96/C7-2：回收站任务不可分享（SQL 形状钉住——mock 层只能证条件存在，真链路由真栈验收） ===== */

    /** create 的归属查询必须带 deleted_at IS NULL（回收站任务 → 404 TASK_NOT_FOUND）。 */
    @org.junit.jupiter.api.Test
    void createSqlExcludesTrashedTasks() {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        when(jdbc.query(sql.capture(), ArgumentMatchers.<org.springframework.jdbc.core.ResultSetExtractor<String>>any(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(null);

        ApiException e = org.junit.jupiter.api.Assertions.assertThrows(ApiException.class,
                () -> newService(7).create(1L, 42L));
        assertEquals(404, e.getStatus());
        assertTrue(sql.getValue().contains("deleted_at IS NULL"),
                "create 归属查询必须排除回收站任务（实测 SQL：" + sql.getValue() + "）");
    }

    /** existsActiveByHash 必须 JOIN task 且 deleted_at IS NULL（任务进回收站 → 匿名分享 404）。 */
    @org.junit.jupiter.api.Test
    void anonymousReadSqlExcludesTrashedTasks() {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        when(jdbc.query(sql.capture(), ArgumentMatchers.<org.springframework.jdbc.core.RowMapper<Long>>any(),
                ArgumentMatchers.any())).thenReturn(java.util.List.of());

        boolean ok = newService(7).existsActiveByHash("deadbeef");
        assertTrue(!ok);
        assertTrue(sql.getValue().contains("JOIN task") && sql.getValue().contains("t.deleted_at IS NULL"),
                "匿名读取判定必须 JOIN task 且排除回收站（实测 SQL：" + sql.getValue() + "）");
    }

    /* ===== T4.113：生命周期（真 H2 MODE=PostgreSQL + 真 SQL——三态推导/幂等/计数 mock 证不了方向，K-229） ===== */
    @Nested
    class LifecycleH2 {

        private static final String URL = "jdbc:h2:mem:sharesvc;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        private final JdbcTemplate h2 = new JdbcTemplate(new DriverManagerDataSource(URL));
        private final ShareService svc = new ShareService(h2, 7);
        private long taskId;

        @BeforeEach
        void schema() {
            h2.execute("DROP TABLE IF EXISTS share_link");
            h2.execute("DROP TABLE IF EXISTS task");
            h2.execute("CREATE TABLE task (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                    + "user_id BIGINT, status VARCHAR(16), deleted_at TIMESTAMP WITH TIME ZONE)");
            h2.execute("CREATE TABLE share_link (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                    + "task_id BIGINT NOT NULL, user_id BIGINT NOT NULL, token_hash VARCHAR(64) NOT NULL UNIQUE, "
                    + "expires_at TIMESTAMP WITH TIME ZONE NOT NULL, revoked_at TIMESTAMP WITH TIME ZONE, "
                    + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), "
                    + "view_count INTEGER NOT NULL DEFAULT 0, last_viewed_at TIMESTAMP WITH TIME ZONE)");
            h2.update("INSERT INTO task (user_id, status) VALUES (1, 'DONE')");
            taskId = h2.queryForObject("SELECT MAX(id) FROM task", Long.class);
        }

        private long insertShare(String tokenHash, String expiresAt, String revokedAt) {
            h2.update("INSERT INTO share_link (task_id, user_id, token_hash, expires_at, revoked_at) VALUES (?, 1, ?, "
                            + (expiresAt == null ? "NULL" : "TIMESTAMP WITH TIME ZONE '" + expiresAt + "'") + ", "
                            + (revokedAt == null ? "NULL" : "TIMESTAMP WITH TIME ZONE '" + revokedAt + "'") + ")",
                    taskId, tokenHash);
            return h2.queryForObject("SELECT MAX(id) FROM share_link", Long.class);
        }

        private ShareService.ShareItem itemOf(long shareId) {
            return svc.list(1L, taskId).stream()
                    .filter(it -> it.shareId() == shareId).findFirst().orElseThrow();
        }

        /** 状态三态 + 坑③：先撤销后过期判 revoked（撤销优先于过期，不判 expired）。 */
        @Test
        void listDerivesActiveRevokedExpiredWithRevokedPriority() {
            long active = insertShare("h-active", "2099-01-01 00:00:00+00:00", null);
            long revoked = insertShare("h-revoked", "2020-01-01 00:00:00+00:00", "2020-06-01 00:00:00+00:00");
            long expired = insertShare("h-expired", "2020-01-01 00:00:00+00:00", null);
            assertEquals("active", itemOf(active).status());
            assertEquals("revoked", itemOf(revoked).status(), "先撤销后过期 → revoked（撤销优先）");
            assertEquals("expired", itemOf(expired).status());
        }

        /** list 归属：非本人 / 回收站任务 → 404 TASK_NOT_FOUND（卡面 C2 口径同删除端点）。 */
        @Test
        void listRejectsOtherUserAndTrashedTask() {
            insertShare("h-own", "2099-01-01 00:00:00+00:00", null);
            ApiException other = assertThrows(ApiException.class, () -> svc.list(2L, taskId));
            assertEquals(404, other.getStatus());
            assertEquals("TASK_NOT_FOUND", other.getCode());
            h2.update("UPDATE task SET deleted_at = now() WHERE id = ?", taskId);
            ApiException trashed = assertThrows(ApiException.class, () -> svc.list(1L, taskId));
            assertEquals(404, trashed.getStatus());
            assertEquals("TASK_NOT_FOUND", trashed.getCode());
        }

        /** revokeOne 幂等：第二次返回 false 且 revoked_at 不被刷新（卡面 C6）。 */
        @Test
        void revokeOneIsIdempotentAndDoesNotTouchRow() {
            long id = insertShare("h-revoke", "2099-01-01 00:00:00+00:00", null);
            assertTrue(svc.revokeOne(1L, id), "首次撤销成功");
            String first = h2.queryForObject("SELECT CAST(revoked_at AS VARCHAR) FROM share_link WHERE id = ?",
                    String.class, id);
            assertFalse(svc.revokeOne(1L, id), "已撤销过 → false（幂等）");
            assertEquals(first, h2.queryForObject("SELECT CAST(revoked_at AS VARCHAR) FROM share_link WHERE id = ?",
                    String.class, id), "revoked_at 不被二次撤销刷新");
        }

        /** revokeOne 非本人/不存在 → 404 SHARE_NOT_FOUND（坑②：不用 403 暴露存在性）。 */
        @Test
        void revokeOneOtherUserOrMissingReturns404NotFound() {
            long id = insertShare("h-own2", "2099-01-01 00:00:00+00:00", null);
            ApiException missing = assertThrows(ApiException.class, () -> svc.revokeOne(1L, 999L));
            assertEquals(404, missing.getStatus());
            assertEquals("SHARE_NOT_FOUND", missing.getCode());
            ApiException foreign = assertThrows(ApiException.class, () -> svc.revokeOne(2L, id));
            assertEquals(404, foreign.getStatus());
            assertEquals("SHARE_NOT_FOUND", foreign.getCode());
        }

        /** recordView 只对 active 生效：active +1 且写最近访问；撤销/过期不自增（卡面 C6）。 */
        @Test
        void recordViewCountsOnlyActive() {
            long active = insertShare("h-c-active", "2099-01-01 00:00:00+00:00", null);
            long revoked = insertShare("h-c-revoked", "2099-01-01 00:00:00+00:00", "2026-06-01 00:00:00+00:00");
            long expired = insertShare("h-c-expired", "2020-01-01 00:00:00+00:00", null);
            svc.recordView("h-c-active");
            svc.recordView("h-c-active");
            svc.recordView("h-c-revoked");
            svc.recordView("h-c-expired");
            assertEquals(2, itemOf(active).viewCount());
            assertTrue(itemOf(active).lastViewedAt() != null, "最近访问时间被写入");
            assertEquals(0, itemOf(revoked).viewCount());
            assertEquals(0, itemOf(expired).viewCount());
        }

        /** create ttlDays 边界：0/366 → 400 且文案固定；null → 配置 7 天；1/365 合法（卡面 C6）。 */
        @Test
        void createTtlDaysBoundary() {
            ApiException zero = assertThrows(ApiException.class, () -> svc.create(1L, taskId, 0));
            assertEquals(400, zero.getStatus());
            assertTrue(zero.getMessage().contains("1–365"), "固定文案（实测：" + zero.getMessage() + "）");
            ApiException over = assertThrows(ApiException.class, () -> svc.create(1L, taskId, 366));
            assertEquals(400, over.getStatus());
            ShareService.ShareCreated byConfig = svc.create(1L, taskId, null);
            long days = java.time.temporal.ChronoUnit.DAYS.between(OffsetDateTime.now(), byConfig.expiresAt());
            assertTrue(days >= 6 && days <= 8, "null → 配置 7 天（±1 时钟余量），实际 " + days);
            assertTrue(svc.create(1L, taskId, 1) != null && svc.create(1L, taskId, 365) != null, "1/365 合法");
        }

        /** V17 迁移形状（独立 H2 库）：V5 形状 + 存量行 → 执行 V17 文件 → 老行原样可读、默认值正确、索引建成。
         *  TIMESTAMPTZ 在 H2 侧翻译成 TIMESTAMP WITH TIME ZONE（真 PG 类型由真栈 flyway 验证）。 */
        @Test
        void v17MigrationKeepsLegacyRowsReadableAndBuildsIndex() throws Exception {
            String migUrl = "jdbc:h2:mem:sharesvc-mig;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
            JdbcTemplate mig = new JdbcTemplate(new DriverManagerDataSource(migUrl));
            mig.execute("DROP TABLE IF EXISTS share_link");
            mig.execute("CREATE TABLE share_link (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                    + "task_id BIGINT NOT NULL, user_id BIGINT NOT NULL, token_hash VARCHAR(64) NOT NULL UNIQUE, "
                    + "expires_at TIMESTAMP WITH TIME ZONE NOT NULL, revoked_at TIMESTAMP WITH TIME ZONE, "
                    + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())");
            mig.update("INSERT INTO share_link (task_id, user_id, token_hash, expires_at) "
                    + "VALUES (1, 1, 'legacy-a', TIMESTAMP WITH TIME ZONE '2099-01-01 00:00:00+00:00')");
            mig.update("INSERT INTO share_link (task_id, user_id, token_hash, expires_at, revoked_at) "
                    + "VALUES (1, 1, 'legacy-b', TIMESTAMP WITH TIME ZONE '2099-01-01 00:00:00+00:00', "
                    + "TIMESTAMP WITH TIME ZONE '2026-06-01 00:00:00+00:00')");
            String raw = new String(getClass().getResourceAsStream("/db/migration/V17__share_link_lifecycle.sql")
                    .readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            for (String line : raw.split("\n")) {
                String t = line.trim();
                if (t.isEmpty() || t.startsWith("--")) continue;
                mig.execute(t.replace("TIMESTAMPTZ", "TIMESTAMP WITH TIME ZONE"));
            }
            List<String> rows = mig.query("SELECT token_hash, view_count, last_viewed_at, revoked_at "
                            + "FROM share_link ORDER BY id",
                    (rs, i) -> rs.getString(1) + "|" + rs.getInt(2) + "|" + (rs.getObject(3) == null)
                            + "|" + (rs.getObject(4) == null));
            assertEquals(List.of("legacy-a|0|true|true", "legacy-b|0|true|false"), rows,
                    "存量行原样可读：token 不变、view_count 默认 0、last_viewed_at NULL、revoked 保留");
            Integer idx = mig.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.INDEXES "
                    + "WHERE TABLE_NAME = 'SHARE_LINK' AND INDEX_NAME = 'IX_SHARE_LINK_USER_TASK'", Integer.class);
            assertEquals(1, idx, "user 维度索引已建（V17 第 3 句）");
        }
    }
}
