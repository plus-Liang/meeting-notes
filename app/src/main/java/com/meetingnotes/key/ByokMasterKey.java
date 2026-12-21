package com.meetingnotes.key;

import com.meetingnotes.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Base64;

/**
 * P4-C2：主密钥加载（唯一来源是环境变量 {@code BYOK_MASTER_KEY}，Base64 32 字节）。
 *
 * <p>缺失 / 不是合法 Base64 / 解码后不是 32 字节 → **整个密钥功能禁用**（不 half-work）：
 * 写接口统一 503 {@code BYOK_DISABLED}，读接口返回 {@code enabled:false} + 空列表。
 * 启动日志只说明启用/禁用与原因，**绝不打印环境变量值**。
 *
 * <p>主密钥不落库、不写配置文件（口径：密钥在环境变量/KMS）；本类也不提供任何 getter 暴露原始字节。
 */
@Component
public class ByokMasterKey {

    private static final Logger log = LoggerFactory.getLogger(ByokMasterKey.class);

    /** 对外的禁用说明（读接口/503 共用；不含任何密钥信息）。 */
    public static final String DISABLED_MESSAGE =
            "BYOK 密钥功能未启用：服务端未配置有效的 BYOK_MASTER_KEY（Base64 32 字节）";

    private final KeyCipher cipher;

    public ByokMasterKey(@Value("${app.byok.master-key:}") String encodedMasterKey) {
        this.cipher = load(encodedMasterKey);
    }

    /** 环境变量 → 加解密器；任一步不合法都返回 null（= 功能整体禁用），只记原因不记值。 */
    private static KeyCipher load(String encodedMasterKey) {
        String value = encodedMasterKey == null ? "" : encodedMasterKey.trim();
        if (value.isEmpty()) {
            log.warn("BYOK 密钥功能已禁用：环境变量 BYOK_MASTER_KEY 缺失");
            return null;
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            log.warn("BYOK 密钥功能已禁用：BYOK_MASTER_KEY 不是合法 Base64（值不打印）");
            return null;
        }
        if (raw.length != KeyCipher.KEY_BYTES) {
            log.warn("BYOK 密钥功能已禁用：BYOK_MASTER_KEY 解码后为 {} 字节，需 {} 字节（值不打印）",
                    raw.length, KeyCipher.KEY_BYTES);
            return null;
        }
        log.info("BYOK 密钥功能已启用（AES-256-GCM，主密钥来自环境变量）");
        return new KeyCipher(raw);
    }

    public boolean enabled() {
        return cipher != null;
    }

    /** 仅在 enabled() 时可用；未启用时抛 503 BYOK_DISABLED（防止漏判调用方 half-work）。 */
    public KeyCipher cipher() {
        if (cipher == null) {
            throw new ApiException(503, "BYOK_DISABLED", DISABLED_MESSAGE);
        }
        return cipher;
    }
}
