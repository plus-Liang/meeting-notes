package com.meetingnotes.task;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.ShareTokens;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 只读分享链接（T4.28 / D-136）：为 DONE 任务生成 32 字节 SecureRandom token（base64url），
 * **DB 只存 SHA256 hex**（K-46：明文不落库，防拖库即泄露）；默认有效期 {@code SHARE_TTL_DAYS:7} 天。
 * 生成不扣配额（只读能力，不是新任务）；撤销 = 该任务全部未撤销链接置 revoked_at（软删，可审计）。
 *
 * <p>错误口径：任务不存在/非本人 → 404 {@code TASK_NOT_FOUND}（同删除端点）；
 * 非 DONE → 400 {@code INVALID_PARAM}（只有完成的任务可分享）。
 * 匿名读取（GET /api/v1/share/{token}）在 web/ShareController，无效/过期/撤销统一 404 {@code SHARE_NOT_FOUND} 防探测。
 *
 * <p>T4.113 生命周期：{@link #list}（全量链接 + 状态/访问计数）、{@link #revokeOne}（单条撤销，
 * 非本人/不存在 → 404 不用 403，防暴露 share_id 存在性）、{@link #recordView}（匿名打开原子计数，
 * 异常吞掉 + WARN，绝不让读取失败）、{@link #create(long, long, Integer)}（可选有效期 1–365 天）。
 */
@Service
public class ShareService {

    private static final Logger log = LoggerFactory.getLogger(ShareService.class);

    private final JdbcTemplate jdbc;
    private final int ttlDays;

    /** 创建结果（token 明文只在本次响应出现一次）。 */
    public record ShareCreated(long taskId, String token, String url, OffsetDateTime expiresAt) {
    }

    /** 列表项（T4.113 七键）：status ∈ active/revoked/expired——revoked 优先于过期（先撤销后过期 ≠ expired）。 */
    public record ShareItem(long shareId, OffsetDateTime createdAt, OffsetDateTime expiresAt,
                            OffsetDateTime revokedAt, String status, int viewCount, OffsetDateTime lastViewedAt) {
    }

    public ShareService(JdbcTemplate jdbc,
                        @Value("${app.share.ttl-days:7}") int ttlDays) {
        this.jdbc = jdbc;
        this.ttlDays = ttlDays;
    }

    public ShareCreated create(long userId, long taskId) {
        return create(userId, taskId, null);
    }

    /** T4.113 重载：ttlDays 为 null 用配置 app.share.ttl-days；<=0 或 >365 → 400 INVALID_PARAM（卡面 C2）。 */
    public ShareCreated create(long userId, long taskId, Integer ttlDaysOverride) {
        int days = ttlDaysOverride == null ? ttlDays : ttlDaysOverride;
        if (days <= 0 || days > 365) {
            throw new ApiException(400, "INVALID_PARAM", "有效期必须在 1–365 天之间");
        }
        // T4.96/C7-2：回收站任务不可分享（deleted_at IS NULL）——口径与详情一致（回收站任务 → 404）
        String status = jdbc.query("SELECT status FROM task WHERE id = ? AND user_id = ? AND deleted_at IS NULL",
                rs -> rs.next() ? rs.getString(1) : null, taskId, userId);
        if (status == null) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务 " + taskId + " 不存在");
        }
        if (!"DONE".equals(status)) {
            throw new ApiException(400, "INVALID_PARAM", "任务未完成（" + status + "），只有 DONE 任务可以创建分享链接");
        }
        String token = ShareTokens.generate();
        String hash = ShareTokens.sha256Hex(token);
        OffsetDateTime expiresAt = OffsetDateTime.now().plusDays(days);
        jdbc.update("INSERT INTO share_link (task_id, user_id, token_hash, expires_at) VALUES (?, ?, ?, ?)",
                taskId, userId, hash, expiresAt);
        return new ShareCreated(taskId, token, "/share.html?token=" + token, expiresAt);
    }

    /** 撤销该任务全部未撤销链接；@return 撤销条数。任务不存在/非本人 → 404（口径同删除端点）。 */
    public int revokeAll(long userId, long taskId) {
        Integer present = jdbc.query("SELECT 1 FROM task WHERE id = ? AND user_id = ?",
                rs -> rs.next() ? 1 : null, taskId, userId);
        if (present == null) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务 " + taskId + " 不存在");
        }
        return jdbc.update("UPDATE share_link SET revoked_at = now() WHERE task_id = ? AND revoked_at IS NULL", taskId);
    }

    /** 本用户某任务的全部链接（含已撤销/已过期），created_at DESC（走 V17 索引 ix_share_link_user_task）。
     *  任务不存在/非本人/在回收站 → 404 TASK_NOT_FOUND（卡面 C2，口径同删除端点）。 */
    public List<ShareItem> list(long userId, long taskId) {
        Integer present = jdbc.query("SELECT 1 FROM task WHERE id = ? AND user_id = ? AND deleted_at IS NULL",
                rs -> rs.next() ? 1 : null, taskId, userId);
        if (present == null) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务 " + taskId + " 不存在");
        }
        return jdbc.query("SELECT id, created_at, expires_at, revoked_at, view_count, last_viewed_at "
                        + "FROM share_link WHERE user_id = ? AND task_id = ? ORDER BY created_at DESC, id DESC",
                (rs, i) -> {
                    OffsetDateTime revokedAt = rs.getObject("revoked_at", OffsetDateTime.class);
                    OffsetDateTime expiresAt = rs.getObject("expires_at", OffsetDateTime.class);
                    String status = revokedAt != null ? "revoked"
                            : (expiresAt != null && expiresAt.isAfter(OffsetDateTime.now()) ? "active" : "expired");
                    return new ShareItem(rs.getLong("id"), rs.getObject("created_at", OffsetDateTime.class),
                            expiresAt, revokedAt, status, rs.getInt("view_count"),
                            rs.getObject("last_viewed_at", OffsetDateTime.class));
                }, userId, taskId);
    }

    /** 单条撤销：只撤销这一条（revoked_at 为空才写 now()）；@return 是否本次真正撤销（已撤销过 → 幂等 false，行不再改）。
     *  不存在/非本人 → 404 SHARE_NOT_FOUND（不用 403——避免暴露他人 share_id 存在性，卡面 C2/坑②）。 */
    public boolean revokeOne(long userId, long shareId) {
        int updated = jdbc.update("UPDATE share_link SET revoked_at = now() "
                + "WHERE id = ? AND user_id = ? AND revoked_at IS NULL", shareId, userId);
        if (updated == 1) {
            return true;
        }
        Integer owned = jdbc.query("SELECT 1 FROM share_link WHERE id = ? AND user_id = ?",
                rs -> rs.next() ? 1 : null, shareId, userId);
        if (owned == null) {
            throw new ApiException(404, "SHARE_NOT_FOUND", "分享链接不存在或已失效");
        }
        return false;
    }

    /** 匿名打开计数：单条原子自增，只对 active（未撤销、未过期）生效。任何异常吞掉 + WARN——
     *  读取成功绝不能因计数失败而 500（卡面 C2/坑①，K-250 同源）。 */
    public void recordView(String tokenHash) {
        try {
            jdbc.update("UPDATE share_link SET view_count = view_count + 1, last_viewed_at = now() "
                    + "WHERE token_hash = ? AND revoked_at IS NULL AND expires_at > now()", tokenHash);
        } catch (RuntimeException e) {
            log.warn("分享访问计数失败（不影响匿名读取）：{}", e.getMessage());
        }
    }

    /** token hash 是否有效（存在、未撤销、未过期、**所属任务不在回收站**）——供 web 层匿名读取前判定。
     *  T4.96/C7-2：JOIN task 且 deleted_at IS NULL——任务进回收站 → 匿名分享 404 SHARE_NOT_FOUND（防探测口径不变）。 */
    public boolean existsActiveByHash(String hash) {
        List<Long> rows = jdbc.query("""
                SELECT s.id FROM share_link s
                JOIN task t ON t.id = s.task_id AND t.deleted_at IS NULL
                WHERE s.token_hash = ? AND s.revoked_at IS NULL AND s.expires_at > now()
                """, (rs, i) -> rs.getLong(1), hash);
        return !rows.isEmpty();
    }
}
