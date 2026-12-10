package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P4-C1：注册模式解析 + 邀请码生成/管理/消费闸的单元口径（纯逻辑 + mock jdbc）。
 * 真实 SQL 语义（条件自增、状态计算、撤销幂等）由 InviteCodeServiceDbTest（真 H2）钉住。
 */
@ExtendWith(MockitoExtension.class)
class InviteCodeServiceTest {

    @Mock
    private JdbcTemplate jdbc;

    private InviteCodeService service(InviteCodeService.RegistrationMode mode) {
        return new InviteCodeService(jdbc, mode);
    }

    /* ---- 模式解析三态 + 旧开关兼容 ---- */

    @Test
    void defaultModeIsInviteWhenNothingConfigured() {
        assertEquals(InviteCodeService.RegistrationMode.INVITE,
                InviteCodeService.resolveMode("", "", false, ""));
        assertEquals(InviteCodeService.RegistrationMode.INVITE,
                InviteCodeService.resolveMode(null, null, false, null));
    }

    @Test
    void explicitConfiguredModeWins() {
        assertEquals(InviteCodeService.RegistrationMode.OPEN,
                InviteCodeService.resolveMode("open", "", false, "false"));
        assertEquals(InviteCodeService.RegistrationMode.CLOSED,
                InviteCodeService.resolveMode("", "closed", false, "true"));
        assertEquals(InviteCodeService.RegistrationMode.INVITE,
                InviteCodeService.resolveMode(" INVITE ", "", false, ""));
    }

    @Test
    void unknownConfiguredModeFallsBackToInviteNeverOpen() {
        assertEquals(InviteCodeService.RegistrationMode.INVITE,
                InviteCodeService.resolveMode("bogus", "", false, ""));
    }

    /** 旧 AUTH_REGISTRATION_ENABLED=false → closed（兼容）；true → open；属性 true 同 open。 */
    @Test
    void legacyRegistrationEnabledMapsToClosedOrOpen() {
        assertEquals(InviteCodeService.RegistrationMode.CLOSED,
                InviteCodeService.resolveMode("", "", false, "false"));
        assertEquals(InviteCodeService.RegistrationMode.OPEN,
                InviteCodeService.resolveMode("", "", false, "true"));
        assertEquals(InviteCodeService.RegistrationMode.OPEN,
                InviteCodeService.resolveMode("", "", true, ""));
    }

    /* ---- 注册闸 ---- */

    @Test
    void closedModeRejectsWith403RegistrationDisabled() {
        ApiException e = assertThrows(ApiException.class,
                () -> service(InviteCodeService.RegistrationMode.CLOSED).authorizeRegistration(null));
        assertEquals(403, e.getStatus());
        assertEquals("REGISTRATION_DISABLED", e.getCode());
    }

    @Test
    void inviteModeRequiresCode400() {
        ApiException e = assertThrows(ApiException.class,
                () -> service(InviteCodeService.RegistrationMode.INVITE).authorizeRegistration("  "));
        assertEquals(400, e.getStatus());
        assertEquals("INVITE_REQUIRED", e.getCode());
    }

    @Test
    void inviteModeConsumesAndReturnsTrimmedCode() {
        when(jdbc.update(contains("UPDATE invite_code SET used_count = used_count + 1"), eq("CODE-123")))
                .thenReturn(1);
        String used = service(InviteCodeService.RegistrationMode.INVITE).authorizeRegistration(" CODE-123 ");
        assertEquals("CODE-123", used);
        verify(jdbc).update(contains("UPDATE invite_code SET used_count = used_count + 1"), eq("CODE-123"));
    }

    @Test
    void openModeNeedsNoCodeAndDoesNotConsume() {
        assertNull(service(InviteCodeService.RegistrationMode.OPEN).authorizeRegistration(null));
        verify(jdbc, never()).update(contains("UPDATE invite_code SET used_count"), anyString());
    }

    /* ---- 生成 ---- */

    @Test
    void generatedCodeIsUrlSafeAndLongEnough() {
        for (int i = 0; i < 50; i++) {
            String code = InviteCodeService.generateCode();
            assertTrue(code.length() >= InviteCodeService.MIN_CODE_LENGTH, "码长度 ≥8：" + code.length());
            assertTrue(code.matches("[A-Za-z0-9_-]+"), "必须 URL 安全：" + code);
        }
    }

    @Test
    void createRejectsInvalidMaxUsesAndExpiry() {
        InviteCodeService svc = service(InviteCodeService.RegistrationMode.INVITE);
        assertEquals("INVALID_PARAM", assertThrows(ApiException.class, () -> svc.create(1L, 0, null)).getCode());
        assertEquals("INVALID_PARAM", assertThrows(ApiException.class, () -> svc.create(1L, -1, null)).getCode());
        assertEquals("INVALID_PARAM", assertThrows(ApiException.class, () -> svc.create(1L, 1001, null)).getCode());
        assertEquals("INVALID_PARAM", assertThrows(ApiException.class, () -> svc.create(1L, 1, 0)).getCode());
        assertEquals("INVALID_PARAM", assertThrows(ApiException.class, () -> svc.create(1L, 1, 3651)).getCode());
    }

    @Test
    void createReturnsCodeMaxUsesAndExpiry() {
        when(jdbc.queryForObject(contains("INSERT INTO invite_code"), eq(Long.class),
                anyString(), eq(1L), eq(3), org.mockito.ArgumentMatchers.any(java.sql.Timestamp.class)))
                .thenReturn(7L);

        InviteCodeService.CreatedInvite created = service(InviteCodeService.RegistrationMode.INVITE)
                .create(1L, 3, 7);

        assertEquals(7L, created.id());
        assertEquals(3, created.maxUses());
        assertTrue(created.code().length() >= 8);
        assertNotNull(created.expiresAt());
    }

    @Test
    void createWithoutExpiryStoresNull() {
        when(jdbc.queryForObject(contains("INSERT INTO invite_code"), eq(Long.class),
                anyString(), eq(1L), eq(1), isNull()))
                .thenReturn(8L);

        InviteCodeService.CreatedInvite created = service(InviteCodeService.RegistrationMode.INVITE)
                .create(1L, null, null);

        assertEquals(8L, created.id());
        assertEquals(1, created.maxUses(), "max_uses 缺省 1（与 DB DEFAULT 一致）");
        assertNull(created.expiresAt(), "不填有效期 = 永不过期");
    }

    /* ---- 撤销 ---- */

    @Test
    void revokeUnknownIdIs404() {
        when(jdbc.update(contains("UPDATE invite_code SET revoked_at"), eq(99L))).thenReturn(0);
        ApiException e = assertThrows(ApiException.class,
                () -> service(InviteCodeService.RegistrationMode.INVITE).revoke(99L));
        assertEquals(404, e.getStatus());
        assertEquals("NOT_FOUND", e.getCode());
    }

    @Test
    void revokeIsIdempotentSqlKeepsFirstTimestamp() {
        when(jdbc.update(contains("UPDATE invite_code SET revoked_at"), eq(3L))).thenReturn(1);
        service(InviteCodeService.RegistrationMode.INVITE).revoke(3L);
        verify(jdbc).update(contains("SET revoked_at = COALESCE(revoked_at, now())"), eq(3L));
    }

    /** 安全侧：异常文案不得回显码本体（码只进管理员端点）。 */
    @Test
    void failureMessagesDoNotEchoCode() {
        when(jdbc.update(contains("UPDATE invite_code SET used_count"), anyString())).thenReturn(0);
        when(jdbc.query(contains("FROM invite_code WHERE code = ?"),
                org.mockito.ArgumentMatchers.any(org.springframework.jdbc.core.RowMapper.class),
                anyString())).thenReturn(java.util.Collections.emptyList());

        ApiException e = assertThrows(ApiException.class,
                () -> service(InviteCodeService.RegistrationMode.INVITE).consume("SECRET-CODE-XYZ"));
        assertEquals("INVITE_INVALID", e.getCode());
        assertTrue(!e.getMessage().contains("SECRET-CODE-XYZ"), "错误文案不得回显邀请码：" + e.getMessage());
    }
}