package com.meetingnotes.key;

import com.meetingnotes.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.util.List;
import java.util.Set;

/**
 * P4-C2：用户自带 Key（BYOK）的落库 / 列表 / 删除 / 格式校验。
 *
 * <p>表结构由 V22 建好（{@code user_model_key}，UNIQUE(user_id,provider)）；本类只写
 * {@code key_cipher}（AES-GCM 密文）与 {@code key_mask}（尾 4 位），**明文只在方法栈内短暂存在**：
 * 不写日志、不进异常 message、不出现在任何返回结构（{@link KeyRow} 根本没有 cipher 字段）。
 *
 * <p>写入策略：同一用户同一 provider 只保留一行——先 UPDATE，0 行再 INSERT；并发下 INSERT 撞唯一约束
 * （{@link DuplicateKeyException}）则回退 UPDATE 覆盖，不产生第二条记录。覆盖会重置
 * {@code status='unverified'}、{@code verified_at=NULL}（旧 Key 的「可用」结论不能继承给新 Key）。
 *
 * <p>校验策略（P4-C3 才做真实联网探测）：verify **只做格式/长度校验**——trim 后 8–200 个可打印 ASCII，
 * DeepSeek Key 还须以 {@code sk-} 开头；通过 → {@code active} + verified_at=now()，
 * 不通过 → {@code invalid} + 400 INVALID_PARAM。全程不发起任何外部网络调用。
 */
@Service
public class UserKeyService {

    private static final Logger log = LoggerFactory.getLogger(UserKeyService.class);

    /** D-418：只支持 deepseek（LLM）——云 ASR Key 不参与执行，UI 与后端一并下线，避免“存了没用”的误解。 */
    static final Set<String> SUPPORTED_PROVIDERS = Set.of("deepseek");

    static final int MIN_KEY_LENGTH = 8;
    static final int MAX_KEY_LENGTH = 200;

    private static final String SELECT_COLUMNS =
            "SELECT provider, key_mask, status, verified_at, created_at FROM user_model_key";
    private static final String UPDATE_KEY_SQL =
            "UPDATE user_model_key SET key_cipher = ?, key_mask = ?, status = 'unverified', verified_at = NULL"
                    + " WHERE user_id = ? AND provider = ?";

    private final JdbcTemplate jdbc;
    private final ByokMasterKey masterKey;
    /** D-419：真实可用性探测；测试直调时可为 null（退化为只做格式校验）。 */
    private final DeepSeekKeyProbe probe;

    public UserKeyService(JdbcTemplate jdbc, ByokMasterKey masterKey) {
        this(jdbc, masterKey, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public UserKeyService(JdbcTemplate jdbc, ByokMasterKey masterKey, DeepSeekKeyProbe probe) {
        this.jdbc = jdbc;
        this.masterKey = masterKey;
        this.probe = probe;
    }

    /** 对外行结构：**没有** key_cipher / 明文字段；这是「永不返回 cipher」的结构性保证。 */
    public record KeyRow(String provider, String keyMask, String status, String verifiedAt, String createdAt) {
    }

    public boolean enabled() {
        return masterKey.enabled();
    }

    /** 列表（只读）：无 Key 返回空列表。禁用时由 controller 短路返回空 + enabled:false。 */
    public List<KeyRow> list(long userId) {
        return jdbc.query(SELECT_COLUMNS + " WHERE user_id = ? ORDER BY provider", this::mapRow, userId);
    }

    /** 保存 / 覆盖（UPSERT）：校验 provider 与长度 → 加密 → 写密文与掩码，返回刚写入的行。 */
    public KeyRow upsert(long userId, String rawProvider, String rawApiKey) {
        requireEnabled();
        String provider = normalizeProvider(rawProvider);
        String apiKey = requireValidApiKey(rawApiKey);
        String cipherText = masterKey.cipher().encrypt(apiKey);
        String mask = KeyCipher.mask(apiKey);
        if (updateKey(userId, provider, cipherText, mask) == 0) {
            try {
                jdbc.update("INSERT INTO user_model_key (user_id, provider, key_cipher, key_mask, status)"
                        + " VALUES (?, ?, ?, ?, 'unverified')", userId, provider, cipherText, mask);
            } catch (DuplicateKeyException e) {
                // 并发插入被唯一约束拒绝：另一请求已经插入，改为覆盖（最终一行 = 最后一次写入）
                updateKey(userId, provider, cipherText, mask);
            }
        }
        log.info("BYOK Key 已保存：user_id={} provider={} status=unverified", userId, provider);
        return get(userId, provider);
    }

    /** 删除：幂等——有行删行、没行也返回 true（不泄露「该 provider 是否存在」）。 */
    public boolean delete(long userId, String rawProvider) {
        requireEnabled();
        String provider = normalizeProvider(rawProvider);
        jdbc.update("DELETE FROM user_model_key WHERE user_id = ? AND provider = ?", userId, provider);
        log.info("BYOK Key 已删除（幂等）：user_id={} provider={}", userId, provider);
        return true;
    }

    /**
     * 校验并置 active：先做格式/长度，D-419 起再用用户 Key 发一次最小真实请求；
     * 真实请求不通过一律不置 active（消息固定，不回显 Key）。
     */
    public KeyRow verify(long userId, String rawProvider) {
        requireEnabled();
        String provider = normalizeProvider(rawProvider);
        String cipherText = findCipher(userId, provider);
        if (cipherText == null) {
            throw new ApiException(404, "NOT_FOUND", "该 provider 尚未保存 Key");
        }
        String apiKey = null;
        boolean valid;
        try {
            apiKey = masterKey.cipher().decrypt(cipherText);
            valid = validKeyFormat(provider, apiKey);
        } catch (ByokCryptoException e) {
            // 密文损坏或主密钥已更换：按「无效」处理，绝不让密文/异常细节外泄
            valid = false;
        }
        if (!valid) {
            jdbc.update("UPDATE user_model_key SET status = 'invalid', verified_at = NULL"
                    + " WHERE user_id = ? AND provider = ?", userId, provider);
            log.info("BYOK Key 格式校验未通过：user_id={} provider={} status=invalid", userId, provider);
            throw new ApiException(400, "INVALID_PARAM", "Key 格式不合法（需以 sk- 开头、8–200 个字符）");
        }
        if (probe != null) {
            DeepSeekKeyProbe.Result result = probe.probe(apiKey);
            switch (result.status()) {
                case OK -> { /* 继续置 active */ }
                case INVALID -> markInvalid(userId, provider, result.httpStatus());
                case RATE_LIMITED -> {
                    log.info("BYOK Key 真实校验被限流：user_id={} provider={} http=429", userId, provider);
                    throw new ApiException(429, "BYOK_RATE_LIMITED", "Key 可用但被限流，请稍后重试");
                }
                case UNREACHABLE -> {
                    log.info("BYOK Key 真实校验无法连通：user_id={} provider={} http={}",
                            userId, provider, result.httpStatus());
                    throw new ApiException(503, "BYOK_PROBE_UNAVAILABLE", "无法连接模型服务，请稍后重试");
                }
                case NOT_CONFIGURED -> throw new ApiException(400, "INVALID_PARAM",
                        "服务端未启用云 LLM（LLM_BASE_URL 为空），暂不能使用自带 Key");
                default -> throw new ApiException(400, "INVALID_PARAM", "Key 校验未通过");
            }
        }
        jdbc.update("UPDATE user_model_key SET status = 'active', verified_at = now()"
                + " WHERE user_id = ? AND provider = ?", userId, provider);
        log.info("BYOK Key 校验通过：user_id={} provider={} status=active", userId, provider);
        return get(userId, provider);
    }

    /** 真实探测判定 Key 无效：置 invalid 并 400（不回显 Key）。 */
    private void markInvalid(long userId, String provider, int httpStatus) {
        jdbc.update("UPDATE user_model_key SET status = 'invalid', verified_at = NULL"
                + " WHERE user_id = ? AND provider = ?", userId, provider);
        log.info("BYOK Key 真实校验未通过：user_id={} provider={} http={} status=invalid",
                userId, provider, httpStatus);
        throw new ApiException(400, "INVALID_PARAM",
                "Key 无效或已过期（模型服务返回 " + httpStatus + "）");
    }

    /** 写路径统一闸：主密钥不可用 → 503 BYOK_DISABLED（读路径由 controller 返回 enabled:false）。 */
    private void requireEnabled() {
        if (!masterKey.enabled()) {
            throw new ApiException(503, "BYOK_DISABLED", ByokMasterKey.DISABLED_MESSAGE);
        }
    }

    private int updateKey(long userId, String provider, String cipherText, String mask) {
        return jdbc.update(UPDATE_KEY_SQL, cipherText, mask, userId, provider);
    }

    private String findCipher(long userId, String provider) {
        List<String> rows = jdbc.query(
                "SELECT key_cipher FROM user_model_key WHERE user_id = ? AND provider = ?",
                (rs, index) -> rs.getString(1), userId, provider);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private KeyRow get(long userId, String provider) {
        List<KeyRow> rows = jdbc.query(SELECT_COLUMNS + " WHERE user_id = ? AND provider = ?",
                this::mapRow, userId, provider);
        if (rows.isEmpty()) {
            throw new ApiException(404, "NOT_FOUND", "该 provider 尚未保存 Key");
        }
        return rows.get(0);
    }

    private KeyRow mapRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new KeyRow(
                rs.getString("provider"),
                rs.getString("key_mask"),
                rs.getString("status"),
                iso(rs.getTimestamp("verified_at")),
                iso(rs.getTimestamp("created_at")));
    }

    private static String iso(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().toString();
    }

    /** provider 白名单：非法值 400，不落库（D-418：只支持 deepseek）。 */
    static String normalizeProvider(String rawProvider) {
        String provider = rawProvider == null ? "" : rawProvider.trim();
        if (!SUPPORTED_PROVIDERS.contains(provider)) {
            throw new ApiException(400, "INVALID_PARAM", "provider 只支持 deepseek");
        }
        return provider;
    }

    /** 保存时的最小校验：trim 后 8–200 个可打印 ASCII（Key 不含空白/控制字符；不联网）。 */
    static String requireValidApiKey(String rawApiKey) {
        String apiKey = rawApiKey == null ? "" : rawApiKey.trim();
        if (apiKey.length() < MIN_KEY_LENGTH || apiKey.length() > MAX_KEY_LENGTH) {
            throw new ApiException(400, "INVALID_PARAM",
                    "api_key 长度需为 " + MIN_KEY_LENGTH + "–" + MAX_KEY_LENGTH + " 字符");
        }
        if (!isPrintableAscii(apiKey)) {
            throw new ApiException(400, "INVALID_PARAM", "api_key 含非法字符");
        }
        return apiKey;
    }

    /** verify 的格式口径（与保存一致 + DeepSeek 前缀）。P4-C3 替换为真实探测时保留本方法做预检。 */
    static boolean validKeyFormat(String provider, String apiKey) {
        if (apiKey == null) {
            return false;
        }
        String key = apiKey.trim();
        if (key.length() < MIN_KEY_LENGTH || key.length() > MAX_KEY_LENGTH || !isPrintableAscii(key)) {
            return false;
        }
        return !"deepseek".equals(provider) || key.startsWith("sk-");
    }

    private static boolean isPrintableAscii(String value) {
        return value.chars().allMatch(c -> c >= 0x21 && c <= 0x7e);
    }
}
