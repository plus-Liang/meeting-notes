package com.meetingnotes.key;

import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4-C2：主密钥加载——缺失 / 非法 Base64 / 长度不对都整体禁用（写接口 503 BYOK_DISABLED），
 * 合法 32 字节才启用。异常与日志都不回显环境变量值。
 */
class ByokMasterKeyTest {

    private static final String VALID = Base64.getEncoder().encodeToString(KeyCipherTest.masterKey());

    @Test
    void validBase64Of32BytesEnablesFeature() {
        ByokMasterKey masterKey = new ByokMasterKey(VALID);

        assertTrue(masterKey.enabled());
        String cipherText = masterKey.cipher().encrypt("sk-enabled-1234");
        assertEquals("sk-enabled-1234", masterKey.cipher().decrypt(cipherText));
    }

    @Test
    void missingOrBlankDisablesFeature() {
        for (String value : new String[]{null, "", "   "}) {
            ByokMasterKey masterKey = new ByokMasterKey(value);
            assertFalse(masterKey.enabled(), "缺失主密钥必须禁用功能");
            ApiException e = assertThrows(ApiException.class, masterKey::cipher);
            assertEquals(503, e.getStatus());
            assertEquals("BYOK_DISABLED", e.getCode());
        }
    }

    @Test
    void malformedBase64OrWrongLengthDisablesFeature() {
        String wrongLength = Base64.getEncoder().encodeToString(new byte[16]);
        String invalidBase64 = "not base64 at all!!";

        for (String value : new String[]{invalidBase64, wrongLength}) {
            ByokMasterKey masterKey = new ByokMasterKey(value);
            assertFalse(masterKey.enabled(), "非法主密钥必须禁用功能：" + value);
            ApiException e = assertThrows(ApiException.class, masterKey::cipher);
            assertEquals(503, e.getStatus());
            assertEquals("BYOK_DISABLED", e.getCode());
            assertFalse(e.getMessage().contains(value), "异常 message 不得回显环境变量值");
        }
    }
}