package com.meetingnotes.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.key.UserKeyService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P4-C2：BYOK 端点契约——按当前 user_id 取数、响应形状（D-041 snake_case）、结构上无 cipher、
 * 主密钥禁用时读接口 enabled:false + 空列表、写接口 503 透传。
 * 真实 SQL 在 UserKeyServiceDbTest，端到端/DB 密文在隔离栈。
 */
@ExtendWith(MockitoExtension.class)
class UserKeyControllerTest {

    private static final String FULL_KEY = "sk-controller-test-9999";

    @Mock
    private UserKeyService userKeys;

    private UserKeyController controller;

    @BeforeEach
    void setUp() {
        controller = new UserKeyController(userKeys);
    }

    @AfterEach
    void clearUser() {
        UserContext.clear();
    }

    @Test
    void disabledMasterKeyReturnsEnabledFalseAndEmptyListWithoutQuerying() {
        when(userKeys.enabled()).thenReturn(false);

        UserKeyController.KeysResponse response = controller.list();

        assertFalse(response.enabled());
        assertTrue(response.keys().isEmpty());
        verify(userKeys, never()).list(org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void listSerializesSnakeCaseAndNeverExposesCipher() throws Exception {
        UserContext.set(42L);
        when(userKeys.enabled()).thenReturn(true);
        when(userKeys.list(42L)).thenReturn(List.of(
                new UserKeyService.KeyRow("deepseek", "sk-****9999", "active",
                        "2026-12-10T07:00:00Z", "2026-12-10T06:59:00Z")));

        String json = snakeCaseMapper().writeValueAsString(controller.list());

        assertTrue(json.contains("\"enabled\":true"), json);
        assertTrue(json.contains("\"key_mask\":\"sk-****9999\""), json);
        assertTrue(json.contains("\"verified_at\":\"2026-12-10T07:00:00Z\""), json);
        assertTrue(json.contains("\"created_at\":\"2026-12-10T06:59:00Z\""), json);
        assertFalse(json.contains("cipher"), json);
        assertFalse(json.contains(FULL_KEY), json);
    }

    @Test
    void saveUsesCurrentUserAndReturnsMaskedRow() {
        UserContext.set(42L);
        when(userKeys.upsert(42L, "deepseek", FULL_KEY)).thenReturn(
                new UserKeyService.KeyRow("deepseek", "sk-****9999", "unverified", null,
                        "2026-12-10T06:59:00Z"));

        UserKeyService.KeyRow row = controller.save(
                new UserKeyController.SaveKeyRequest("deepseek", FULL_KEY));

        assertEquals("deepseek", row.provider());
        assertEquals("sk-****9999", row.keyMask());
        assertEquals("unverified", row.status());
        verify(userKeys).upsert(42L, "deepseek", FULL_KEY);
    }

    @Test
    void saveWithNullBodyDelegatesNullsForServiceValidation() {
        UserContext.set(42L);
        when(userKeys.upsert(42L, null, null))
                .thenThrow(new ApiException(400, "INVALID_PARAM", "provider 只支持 deepseek / asr"));

        ApiException e = assertThrows(ApiException.class, () -> controller.save(null));

        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
    }

    @Test
    void deleteIsIdempotentAndScopedToCurrentUser() {
        UserContext.set(42L);

        Map<String, Object> body = controller.delete("asr");

        assertEquals(true, body.get("deleted"));
        verify(userKeys).delete(42L, "asr");
    }

    @Test
    void verifyIsScopedToCurrentUser() {
        UserContext.set(42L);
        when(userKeys.verify(42L, "deepseek")).thenReturn(
                new UserKeyService.KeyRow("deepseek", "sk-****9999", "active",
                        "2026-12-10T07:00:00Z", "2026-12-10T06:59:00Z"));

        UserKeyService.KeyRow row = controller.verify("deepseek");

        assertEquals("active", row.status());
        verify(userKeys).verify(42L, "deepseek");
    }

    @Test
    void disabledWriteEndpointPropagates503() {
        UserContext.set(42L);
        when(userKeys.upsert(42L, "deepseek", FULL_KEY))
                .thenThrow(new ApiException(503, "BYOK_DISABLED", "BYOK 密钥功能未启用"));

        ApiException e = assertThrows(ApiException.class,
                () -> controller.save(new UserKeyController.SaveKeyRequest("deepseek", FULL_KEY)));

        assertEquals(503, e.getStatus());
        assertEquals("BYOK_DISABLED", e.getCode());
    }

    private static ObjectMapper snakeCaseMapper() {
        return new ObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
    }
}