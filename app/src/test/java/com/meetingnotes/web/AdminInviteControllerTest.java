package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P4-C1：管理员邀请码端点——权限闸（requireAdmin 先于业务）、响应形状（D-041 snake_case）、
 * 响应不泄露多余字段。真实 SQL 在 InviteCodeServiceDbTest，端到端在隔离栈。
 */
@ExtendWith(MockitoExtension.class)
class AdminInviteControllerTest {

    @Mock
    private AuthService authService;
    @Mock
    private InviteCodeService inviteCodes;

    private AdminInviteController controller;

    @BeforeEach
    void setUp() {
        controller = new AdminInviteController(authService, inviteCodes);
    }

    @AfterEach
    void clearUser() {
        UserContext.clear();
    }

    @Test
    void createReturnsCardShapeAndChecksAdminFirst() {
        UserContext.set(1L);
        when(inviteCodes.create(1L, 3, 7))
                .thenReturn(new InviteCodeService.CreatedInvite(12L, "abcDEF123_-xyz", 3,
                        "2026-12-17T00:00:00Z"));

        AdminInviteController.CreatedInviteResponse body = controller.create(
                new AdminInviteController.CreateInviteRequest(3, 7));

        assertEquals(12L, body.id());
        assertEquals("abcDEF123_-xyz", body.code());
        assertEquals(3, body.maxUses());
        assertEquals("2026-12-17T00:00:00Z", body.expiresAt());
        InOrder inOrder = Mockito.inOrder(authService, inviteCodes);
        inOrder.verify(authService).requireAdmin(1L);
        inOrder.verify(inviteCodes).create(1L, 3, 7);
    }

    @Test
    void createWithBodyNullUsesServiceDefaults() {
        UserContext.set(1L);
        when(inviteCodes.create(1L, null, null))
                .thenReturn(new InviteCodeService.CreatedInvite(13L, "code1234", 1, null));

        AdminInviteController.CreatedInviteResponse body = controller.create(null);

        assertEquals(1, body.maxUses());
        assertEquals(null, body.expiresAt());
    }

    @Test
    void listReturnsRowsWithUsedCountAndStatus() {
        UserContext.set(1L);
        when(inviteCodes.list()).thenReturn(List.of(
                new InviteCodeService.InviteRow(1L, "CODE-A", 2, 1, "active", null, null,
                        "2026-12-10T00:00:00Z"),
                new InviteCodeService.InviteRow(2L, "CODE-B", 1, 1, "exhausted", null, null,
                        "2026-12-09T00:00:00Z")));

        List<AdminInviteController.InviteRowResponse> rows = controller.list();

        assertEquals(2, rows.size());
        assertEquals(1, rows.get(0).usedCount());
        assertEquals("active", rows.get(0).status());
        assertEquals("exhausted", rows.get(1).status());
        verify(authService).requireAdmin(1L);
        // 行组件即响应键：id/code/max_uses/used_count/status/expires_at/revoked_at/created_at
        assertEquals(8, AdminInviteController.InviteRowResponse.class.getRecordComponents().length);
    }

    @Test
    void revokeIsIdempotentResponseAndChecksAdmin() {
        UserContext.set(1L);

        Map<String, Object> body = controller.revoke(5L);

        assertEquals(5L, body.get("id"));
        assertEquals(true, body.get("revoked"));
        verify(authService).requireAdmin(1L);
        verify(inviteCodes).revoke(5L);
    }

    /** 非 ADMIN：403 且业务方法零调用（闸在业务前）。 */
    @Test
    void nonAdminIs403BeforeAnyBusinessCall() {
        UserContext.set(2L);
        Mockito.doThrow(new ApiException(403, "FORBIDDEN", "需要管理员权限"))
                .when(authService).requireAdmin(2L);

        ApiException e = assertThrows(ApiException.class, () -> controller.create(null));
        assertEquals(403, e.getStatus());
        assertEquals("FORBIDDEN", e.getCode());
        verify(inviteCodes, never()).create(Mockito.anyLong(), Mockito.any(), Mockito.any());
        verify(inviteCodes, never()).list();
        assertTrue(true);
    }
}