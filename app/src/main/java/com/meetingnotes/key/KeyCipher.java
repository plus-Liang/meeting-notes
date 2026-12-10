package com.meetingnotes.key;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * P4-C2：BYOK Key 的 AES-GCM 加解密与掩码（明文永不落库、永不进日志）。
 *
 * <p>密文格式（写死，P4-C3 消费同一格式）：{@code v1:} + Base64(IV(12B) || ciphertext || tag(16B))。
 * 每次加密都用 {@link SecureRandom} 生成新的 12 字节 IV，因此同一明文两次加密的密文不同；
 * GCM 的 128 bit 认证标签由 JCE 附在密文尾部，篡改或换错主密钥会在解密时失败。
 *
 * <p>掩码 {@link #mask(String)} 只回显尾 4 位：DeepSeek 类 {@code sk-} 前缀保留成
 * {@code sk-****abcd}（前缀是公开约定，不构成泄露），其它 provider 一律 {@code ****abcd}；
 * 长度 ≤ 4 的串只输出 {@code ****}，绝不整串回显。
 *
 * <p>本类不打印任何内容；异常 message 是固定文案（K-63：Key 泄露面 = 日志 / 异常 / 响应）。
 */
public final class KeyCipher {

    /** 密文版本前缀；将来换算法时用它做平滑迁移。 */
    static final String VERSION_PREFIX = "v1:";
    /** GCM 推荐 IV 长度（96 bit）。 */
    static final int IV_BYTES = 12;
    /** GCM 认证标签长度（128 bit）。 */
    static final int TAG_BITS = 128;
    /** 主密钥长度（AES-256）。 */
    public static final int KEY_BYTES = 32;
    static final int TAG_BYTES = TAG_BITS / 8;

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKeySpec key;

    public KeyCipher(byte[] masterKey) {
        if (masterKey == null || masterKey.length != KEY_BYTES) {
            throw new IllegalArgumentException("主密钥必须是 " + KEY_BYTES + " 字节");
        }
        this.key = new SecretKeySpec(masterKey.clone(), "AES");
    }

    /** 明文 → {@code v1:} + Base64(iv||ciphertext||tag)；null/空串直接拒绝。 */
    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) {
            throw new IllegalArgumentException("待加密内容不能为空");
        }
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] payload = new byte[iv.length + sealed.length];
            System.arraycopy(iv, 0, payload, 0, iv.length);
            System.arraycopy(sealed, 0, payload, iv.length, sealed.length);
            return VERSION_PREFIX + Base64.getEncoder().encodeToString(payload);
        } catch (GeneralSecurityException e) {
            throw new ByokCryptoException("密钥加密失败", e);
        }
    }

    /** {@code v1:...} → 明文；格式错 / 被篡改 / 换错主密钥一律抛固定文案异常（不回显任何片段）。 */
    public String decrypt(String stored) {
        if (stored == null || !stored.startsWith(VERSION_PREFIX)) {
            throw new ByokCryptoException("密文格式不合法", null);
        }
        byte[] payload;
        try {
            payload = Base64.getDecoder().decode(stored.substring(VERSION_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            throw new ByokCryptoException("密文格式不合法", null);
        }
        // 至少要有 IV + 一个 tag；空明文也不该出现（加密侧拒绝空串）
        if (payload.length <= IV_BYTES + TAG_BYTES) {
            throw new ByokCryptoException("密文长度不合法", null);
        }
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, payload, 0, IV_BYTES));
            byte[] plain = cipher.doFinal(payload, IV_BYTES, payload.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new ByokCryptoException("密钥解密失败", e);
        }
    }

    /** 回显掩码：只露尾 4 位，绝不含完整 Key。 */
    public static String mask(String apiKey) {
        if (apiKey == null || apiKey.length() <= 4) {
            return "****";
        }
        String tail = apiKey.substring(apiKey.length() - 4);
        return apiKey.startsWith("sk-") ? "sk-****" + tail : "****" + tail;
    }
}