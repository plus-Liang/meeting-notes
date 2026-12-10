package com.meetingnotes.key;

/**
 * P4-C2：BYOK 密文加解密失败（格式错 / 密钥不匹配 / 密文被篡改）。
 *
 * <p>**异常 message 只含固定文案，绝不拼接明文、密文或主密钥**——上层可以安全地记录/透传；
 * 这类异常在 verify 路径上被折算成 400 INVALID_PARAM，不向客户端回显任何 Key 片段。
 */
public class ByokCryptoException extends RuntimeException {

    public ByokCryptoException(String message, Throwable cause) {
        super(message, cause);
    }
}