package com.meetingnotes.key;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4-C2：AES-GCM 往返 / 随机 IV / 密文格式 / GCM 认证 / 掩码——纯单元测试，不碰数据库。
 */
class KeyCipherTest {

    private static final String API_KEY = "sk-p4c2-roundtrip-9876";

    /** 确定性 32 字节主密钥（测试专用，不是任何真实密钥）。 */
    static byte[] masterKey() {
        byte[] key = new byte[KeyCipher.KEY_BYTES];
        for (int i = 0; i < key.length; i++) {
            key[i] = (byte) (i * 7 + 1);
        }
        return key;
    }

    private final KeyCipher cipher = new KeyCipher(masterKey());

    @Test
    void encryptDecryptRoundTrip() {
        assertEquals(API_KEY, cipher.decrypt(cipher.encrypt(API_KEY)));
    }

    @Test
    void samePlaintextUsesFreshIvAndProducesDifferentCiphertext() {
        String first = cipher.encrypt(API_KEY);
        String second = cipher.encrypt(API_KEY);

        assertNotEquals(first, second, "同一明文两次加密必须因随机 IV 得到不同密文");
        assertEquals(API_KEY, cipher.decrypt(first));
        assertEquals(API_KEY, cipher.decrypt(second));
        assertNotEquals(ivOf(first), ivOf(second), "两次加密的 IV 必须不同");
    }

    @Test
    void storedFormatIsV1Base64OfIvAndCiphertextPlusTag() {
        String stored = cipher.encrypt(API_KEY);

        assertTrue(stored.startsWith(KeyCipher.VERSION_PREFIX), stored);
        byte[] payload = Base64.getDecoder().decode(stored.substring(KeyCipher.VERSION_PREFIX.length()));
        int expected = KeyCipher.IV_BYTES + API_KEY.getBytes(StandardCharsets.UTF_8).length + KeyCipher.TAG_BYTES;
        assertEquals(expected, payload.length, "payload = 12B IV + 明文 + 16B GCM tag");
    }

    @Test
    void ciphertextDoesNotContainPlaintext() {
        String stored = cipher.encrypt(API_KEY);

        assertFalse(stored.contains(API_KEY), "密文不得包含明文");
        String payloadAsText = new String(
                Base64.getDecoder().decode(stored.substring(KeyCipher.VERSION_PREFIX.length())),
                StandardCharsets.ISO_8859_1);
        assertFalse(payloadAsText.contains(API_KEY), "解码后的字节不得包含明文");
    }

    @Test
    void maskOnlyRevealsTailFour() {
        assertEquals("sk-****9876", KeyCipher.mask(API_KEY));
        assertEquals("****abcd", KeyCipher.mask("asrkey-abcd"));
        assertEquals("****", KeyCipher.mask("abcd"), "长度 ≤4 的串不整串回显");
        assertEquals("****", KeyCipher.mask(null));
        assertFalse(KeyCipher.mask(API_KEY).contains("roundtrip"));
    }

    @Test
    void tamperedCiphertextFailsAuthentication() {
        String stored = cipher.encrypt(API_KEY);
        byte[] payload = Base64.getDecoder().decode(stored.substring(KeyCipher.VERSION_PREFIX.length()));
        payload[payload.length - 1] ^= 0x01; // 翻转 tag 最后一个 bit
        String tampered = KeyCipher.VERSION_PREFIX + Base64.getEncoder().encodeToString(payload);

        ByokCryptoException e = assertThrows(ByokCryptoException.class, () -> cipher.decrypt(tampered));
        assertFalse(e.getMessage().contains(API_KEY), "异常 message 不得回显明文");
    }

    @Test
    void wrongMasterKeyFailsAndBadFormatIsRejected() {
        String stored = cipher.encrypt(API_KEY);
        byte[] other = masterKey();
        other[0] ^= 0x01;
        KeyCipher otherCipher = new KeyCipher(other);

        assertThrows(ByokCryptoException.class, () -> otherCipher.decrypt(stored));
        assertThrows(ByokCryptoException.class, () -> cipher.decrypt("v2:whatever"));
        assertThrows(ByokCryptoException.class, () -> cipher.decrypt("not-base64"));
        assertThrows(ByokCryptoException.class, () -> cipher.decrypt(null));
    }

    @Test
    void constructorRejectsWrongLengthMasterKey() {
        assertThrows(IllegalArgumentException.class, () -> new KeyCipher(new byte[16]));
        assertThrows(IllegalArgumentException.class, () -> new KeyCipher(null));
    }

    private static String ivOf(String stored) {
        byte[] payload = Base64.getDecoder().decode(stored.substring(KeyCipher.VERSION_PREFIX.length()));
        byte[] iv = new byte[KeyCipher.IV_BYTES];
        System.arraycopy(payload, 0, iv, 0, iv.length);
        return Base64.getEncoder().encodeToString(iv);
    }
}