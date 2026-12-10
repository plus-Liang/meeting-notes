package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * P4-C1：注册模式 + 邀请码业务（生成 / 列表 / 撤销 / 原子消费）。
 *
 * <p>注册模式三态（{@link RegistrationMode}）：{@code invite}（默认，Q1 邀请制）/ {@code open}（任何人自助）/
 * {@code closed}（关闭）。解析优先级：{@code app.auth.registration-mode}（未来可进 yml）＞
 * {@code AUTH_REGISTRATION_MODE} 环境变量 ＞ 旧开关 {@code AUTH_REGISTRATION_ENABLED}
 * （显式 false → closed、true → open）；都没有 → {@code invite}。未知值回退 {@code invite}（安全侧，绝不静默开放）。
 *
 * <p>邀请码消费是**事务内条件自增**：{@code UPDATE ... WHERE code=? AND used_count<max_uses
 * AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at>now())}，0 行时另查一次分行原因
 * （INVALID/EXHAUSTED/EXPIRED）。注册调用方（{@link AuthService#register}）在 @Transactional 内
 * 先消费再建号，建号失败整事务回滚，码的次数不会被白吃。
 *
 * <p>纪律：码本体**不进日志**（异常文案也不回显码）；码只在管理员端点/管理员列表出现。
 * 码 = SecureRandom 16 字节 → Base64URL 无填充 22 字符（≥8 位、URL 安全）。
 */
@Service
public class InviteCodeService {

    private static final Logger log = LoggerFactory.getLogger(InviteCodeService.class);

    /** 注册模式（对外 wire 值固定小写）。 */
    public enum RegistrationMode {
        INVITE("invite"), OPEN("open"), CLOSED("closed");

        private final String wireName;

        RegistrationMode(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    /** 二维码长度下限（卡面 ≥8 位）；实际生成长度 22。 */
    static final int MIN_CODE_LENGTH = 8;
    /** 单码最大可用次数上限（防误填超大值）。 */
    static final int MAX_USES_CAP = 1000;
    /** 有效期上限（天）。 */
    static final int MAX_EXPIRES_DAYS = 3650;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private final JdbcTemplate jdbc;
    private final RegistrationMode mode;

    /** Spring 构造：模式来源见类注释；全部走 @Value 默认值（不改 application.yml）。
     *  显式 @Autowired：本类另有一个测试用构造，Spring 必须知道选哪个。 */
    @Autowired
    public InviteCodeService(JdbcTemplate jdbc,
                             @Value("${app.auth.registration-mode:}") String configuredMode,
                             @Value("${AUTH_REGISTRATION_MODE:}") String envMode,
                             @Value("${app.auth.registration-enabled:false}") boolean legacyEnabled,
                             @Value("${AUTH_REGISTRATION_ENABLED:}") String legacyEnv) {
        this.jdbc = jdbc;
        this.mode = resolveMode(configuredMode, envMode, legacyEnabled, legacyEnv);
        log.info("注册模式 = {}（invite=邀请制 / open=开放 / closed=关闭）", mode.wireName());
    }

    /** 测试构造：直接给定模式（不依赖 Spring 环境）。 */
    InviteCodeService(JdbcTemplate jdbc, RegistrationMode mode) {
        this.jdbc = jdbc;
        this.mode = mode;
    }

    public RegistrationMode mode() {
        return mode;
    }

    /** 自注册是否可用（closed 之外都可尝试；invite 仍需码）。供旧 /auth/status 兼容键使用。 */
    public boolean registrationEnabled() {
        return mode != RegistrationMode.CLOSED;
    }

    /** 模式解析（纯函数，单测钉住）：显式配置 > 旧开关环境变量 > 旧开关属性 > 默认 invite。 */
    static RegistrationMode resolveMode(String configuredMode, String envMode,
                                        boolean legacyEnabled, String legacyEnv) {
        String explicit = firstNonBlank(configuredMode, envMode);
        if (explicit != null) {
            return parseMode(explicit);
        }
        String legacy = legacyEnv == null ? "" : legacyEnv.trim();
        if ("false".equalsIgnoreCase(legacy)) {
            return RegistrationMode.CLOSED;
        }
        if ("true".equalsIgnoreCase(legacy)) {
            return RegistrationMode.OPEN;
        }
        return legacyEnabled ? RegistrationMode.OPEN : RegistrationMode.INVITE;
    }

    private static RegistrationMode parseMode(String raw) {
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "invite" -> RegistrationMode.INVITE;
            case "open" -> RegistrationMode.OPEN;
            case "closed" -> RegistrationMode.CLOSED;
            default -> {
                log.warn("未知注册模式「{}」：回退 invite（安全侧，不会静默开放）", raw);
                yield RegistrationMode.INVITE;
            }
        };
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second != null && !second.isBlank() ? second : null;
    }

    /* ======================== 注册侧：模式闸 + 原子消费 ======================== */

    /**
     * 注册前的模式闸：closed → 403；invite → 必须有码并在**当前事务内**消费成功，返回码；
     * open → 不消费、返回 null。调用方必须是事务方法（注册失败整体回滚，消费不白吃）。
     */
    public String authorizeRegistration(String rawInviteCode) {
        if (mode == RegistrationMode.CLOSED) {
            throw new ApiException(403, "REGISTRATION_DISABLED", "注册已关闭，请联系管理员");
        }
        if (mode == RegistrationMode.OPEN) {
            return null;
        }
        String code = rawInviteCode == null ? "" : rawInviteCode.trim();
        if (code.isEmpty()) {
            throw new ApiException(400, "INVITE_REQUIRED", "邀请制注册：请填写管理员提供的邀请码");
        }
        consume(code);
        return code;
    }

    /** 原子消费一次：条件 UPDATE 命中 1 行即成功；0 行按原因抛出固定错误码。 */
    public void consume(String code) {
        int updated = jdbc.update("UPDATE invite_code SET used_count = used_count + 1 "
                + "WHERE code = ? AND used_count < max_uses AND revoked_at IS NULL "
                + "AND (expires_at IS NULL OR expires_at > now())", code);
        if (updated == 1) {
            return;
        }
        throw failureReason(code);
    }

    /** 0 行诊断（只用于给出错误码，不参与并发裁决）：撤销/用尽/过期/不存在。 */
    private ApiException failureReason(String code) {
        List<InviteState> rows = jdbc.query(
                "SELECT max_uses, used_count, revoked_at, expires_at FROM invite_code WHERE code = ?",
                (rs, i) -> new InviteState(rs.getInt("max_uses"), rs.getInt("used_count"),
                        rs.getTimestamp("revoked_at"), rs.getTimestamp("expires_at")), code);
        if (rows.isEmpty()) {
            return new ApiException(400, "INVITE_INVALID", "邀请码无效");
        }
        InviteState state = rows.get(0);
        if (state.revokedAt() != null) {
            return new ApiException(400, "INVITE_INVALID", "邀请码无效（已被撤销）");
        }
        if (state.usedCount() >= state.maxUses()) {
            return new ApiException(400, "INVITE_EXHAUSTED", "邀请码已被用完，请联系管理员");
        }
        return new ApiException(400, "INVITE_EXPIRED", "邀请码已过期，请联系管理员");
    }

    /** 消费诊断行（内部用）。 */
    private record InviteState(int maxUses, int usedCount, Timestamp revokedAt, Timestamp expiresAt) {
    }

    /* ======================== 管理员侧：生成 / 列表 / 撤销 ======================== */

    /** 生成结果（卡面响应形状：{id,code,max_uses,expires_at}）。 */
    public record CreatedInvite(long id, String code, int maxUses, String expiresAt) {
    }

    /** 列表行（含 used_count 与计算状态；码对管理员可见，便于复制分发）。 */
    public record InviteRow(long id, String code, int maxUses, int usedCount, String status,
                            String expiresAt, String revokedAt, String createdAt) {
    }

    /**
     * 生成邀请码：{@code max_uses} 缺省 1（DB 默认同值），{@code expires_in_days} 缺省 = 永不过期。
     * 码由 SecureRandom 生成；撞 UNIQUE 时换码重试（概率可忽略，仍做 3 次防御）。
     */
    public CreatedInvite create(long adminUserId, Integer maxUses, Integer expiresInDays) {
        int uses = maxUses == null ? 1 : maxUses;
        if (uses < 1 || uses > MAX_USES_CAP) {
            throw new ApiException(400, "INVALID_PARAM", "max_uses 必须在 1–" + MAX_USES_CAP + " 之间");
        }
        Timestamp expiresAt = null;
        if (expiresInDays != null) {
            if (expiresInDays < 1 || expiresInDays > MAX_EXPIRES_DAYS) {
                throw new ApiException(400, "INVALID_PARAM", "expires_in_days 必须在 1–" + MAX_EXPIRES_DAYS + " 之间");
            }
            expiresAt = Timestamp.from(Instant.now().plus(expiresInDays, ChronoUnit.DAYS));
        }
        String code = generateCode();
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                Long id = jdbc.queryForObject("INSERT INTO invite_code (code, created_by, max_uses, expires_at) "
                        + "VALUES (?, ?, ?, ?) RETURNING id", Long.class, code, adminUserId, uses, expiresAt);
                return new CreatedInvite(id == null ? -1L : id, code, uses, iso(expiresAt));
            } catch (DuplicateKeyException e) {
                code = generateCode(); // 撞 UNIQUE：换码重试（不记录码本体）
            }
        }
        throw new ApiException(500, "INTERNAL_ERROR", "邀请码生成失败，请重试");
    }

    /** 管理员列表（新码在前）：状态 = revoked / exhausted / expired / active（服务端计算，前端不猜）。 */
    public List<InviteRow> list() {
        Instant now = Instant.now();
        return jdbc.query("SELECT id, code, max_uses, used_count, expires_at, revoked_at, created_at "
                        + "FROM invite_code ORDER BY id DESC",
                (rs, i) -> {
                    Timestamp expiresAt = rs.getTimestamp("expires_at");
                    Timestamp revokedAt = rs.getTimestamp("revoked_at");
                    int usedCount = rs.getInt("used_count");
                    int maxUses = rs.getInt("max_uses");
                    String status;
                    if (revokedAt != null) {
                        status = "revoked";
                    } else if (usedCount >= maxUses) {
                        status = "exhausted";
                    } else if (expiresAt != null && !expiresAt.toInstant().isAfter(now)) {
                        status = "expired";
                    } else {
                        status = "active";
                    }
                    return new InviteRow(rs.getLong("id"), rs.getString("code"), maxUses, usedCount, status,
                            iso(expiresAt), iso(revokedAt), iso(rs.getTimestamp("created_at")));
                });
    }

    /** 撤销（幂等）：已撤销的码重复撤销仍返回成功且保留首次撤销时间；不存在 → 404。 */
    public void revoke(long id) {
        int updated = jdbc.update("UPDATE invite_code SET revoked_at = COALESCE(revoked_at, now()) WHERE id = ?", id);
        if (updated == 0) {
            throw new ApiException(404, "NOT_FOUND", "邀请码不存在");
        }
    }

    /* ======================== 工具 ======================== */

    /** SecureRandom 16B → Base64URL(无填充) = 22 字符；URL 安全、≥8 位。 */
    static String generateCode() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        String code = URL_ENCODER.encodeToString(bytes);
        if (code.length() < MIN_CODE_LENGTH) {
            throw new IllegalStateException("邀请码生成长度异常");
        }
        return code;
    }

    private static String iso(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().toString();
    }
}
