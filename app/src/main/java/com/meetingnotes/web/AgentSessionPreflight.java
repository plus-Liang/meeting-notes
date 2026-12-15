package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.quota.QuotaGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 会话代理面的**就近失败预检**（从 {@link AgentSessionController} 拆出，SQL/口径不变）：
 * 材料归属/未软删 → 材料 {@code DONE} → 免费额度 {@code remaining >= 1}；集合形态先解析成员。
 *
 * <p>额度口径与页面展示**同源**：都取 {@link QuotaGuard#status} 的 {@code agent_calls_month}
 * （即 {@code GET /api/v1/quota} 的同一个数字），避免「页面显示还剩额度而调用被拒」。
 */
final class AgentSessionPreflight {

    private static final Logger log = LoggerFactory.getLogger(AgentSessionPreflight.class);

    /** 材料预检：一次查询拿归属 + 状态（软删的当作不存在，不泄露存在性）。 */
    static final String SELECT_TASK = "SELECT user_id, status FROM task WHERE id = ? AND deleted_at IS NULL";

    private final JdbcTemplate jdbc;
    private final QuotaGuard quotaGuard;

    AgentSessionPreflight(JdbcTemplate jdbc, QuotaGuard quotaGuard) {
        this.jdbc = jdbc;
        this.quotaGuard = quotaGuard;
    }

    record OwnedTask(long userId, String status) {
    }

    /** 材料必须存在、未软删、属于当前用户；否则 404（不泄露他人材料是否存在）。 */
    OwnedTask ownedTask(long taskId, long userId) {
        List<OwnedTask> rows = jdbc.query(SELECT_TASK,
                (rs, index) -> new OwnedTask(rs.getLong("user_id"), rs.getString("status")), taskId);
        if (rows.isEmpty() || rows.get(0).userId() != userId) {
            log.info("agent session 被拒：user={} task={} 不存在或不属于该用户", userId, taskId);
            throw new ApiException(404, AgentSessionContract.CODE_TASK_NOT_FOUND,
                    AgentSessionContract.MSG_TASK_NOT_FOUND);
        }
        return rows.get(0);
    }

    /**
     * P0 多选预检：1..5 条**全部**存在、未软删、属于当前用户（任一不满足 → 404，不泄露存在性），
     * 且全部 {@code DONE}（任一未完成 → 409，口径与单材料一致）。
     *
     * <p>一次 {@code IN (...)} 查询拿齐，避免 N 次往返；参数全部走占位符（id 是 Long，但纪律不变）。
     */
    void requireOwnedDone(List<Long> materialIds, long userId) {
        String placeholders = String.join(",", Collections.nCopies(materialIds.size(), "?"));
        Map<Long, OwnedTask> found = new HashMap<>();
        List<Object[]> rows = jdbc.query(
                "SELECT id, user_id, status FROM task WHERE id IN (" + placeholders + ")"
                        + " AND deleted_at IS NULL",
                (rs, index) -> new Object[]{
                        rs.getLong("id"), rs.getLong("user_id"), rs.getString("status")},
                materialIds.toArray());
        for (Object[] row : rows) {
            found.put((Long) row[0], new OwnedTask((Long) row[1], (String) row[2]));
        }
        for (Long id : materialIds) {
            OwnedTask task = found.get(id);
            if (task == null || task.userId() != userId) {
                log.info("agent session 被拒：user={} 多选材料 {} 不存在或不属于该用户", userId, id);
                throw new ApiException(404, AgentSessionContract.CODE_TASK_NOT_FOUND,
                        AgentSessionContract.MSG_TASK_NOT_FOUND);
            }
            if (!AgentSessionContract.TASK_STATUS_DONE.equals(task.status())) {
                log.info("agent session 被拒：user={} 多选材料 {} 未完成（status={}）",
                        userId, id, task.status());
                throw new ApiException(409, AgentSessionContract.CODE_TASK_NOT_DONE,
                        AgentSessionContract.MSG_TASK_NOT_DONE);
            }
        }
    }

    /**
     * 集合 → material_ids：先判归属（不存在/非本人/已软删 → 404，不泄露存在性），
     * 再取集合内**最近加入的 5 条仍 DONE 且未软删**的材料（与多选上限同口径）。
     * 集合存在但当前没有可用成员 → 409 {@code COLLECTION_EMPTY}（不是 404：用户确实有这个集合）。
     */
    List<Long> resolveCollection(long collectionId, long userId) {
        if (!CollectionStore.owned(jdbc, userId, collectionId)) {
            log.info("agent session 被拒：user={} collection={} 不存在或不属于该用户", userId, collectionId);
            throw new ApiException(404, CollectionContract.CODE_COLLECTION_NOT_FOUND,
                    CollectionContract.MSG_COLLECTION_NOT_FOUND);
        }
        List<Long> ids = CollectionStore.recentDoneTaskIds(
                jdbc, userId, collectionId, CollectionContract.AGENT_MATERIALS);
        if (ids.isEmpty()) {
            log.info("agent session 被拒：user={} collection={} 没有可用 DONE 材料", userId, collectionId);
            throw new ApiException(409, CollectionContract.CODE_COLLECTION_EMPTY,
                    CollectionContract.MSG_COLLECTION_EMPTY);
        }
        return List.copyOf(ids);
    }

    AgentSessionView.Quota quotaOf(long userId) {
        QuotaGuard.AgentMeter meter = quotaGuard.status(userId).agentCallsMonth();
        return new AgentSessionView.Quota(meter.used(), meter.limit(), meter.remaining());
    }

    /** 上限为 null（ADMIN/byok/subscription/配置≤0）= 不限；否则 {@code remaining >= 1} 才放行。 */
    void ensureQuota(AgentSessionView.Quota quota) {
        if (quota.remaining() != null && quota.remaining() < 1L) {
            log.info("agent session 被拒：额度已用尽（used={} limit={}）", quota.used(), quota.limit());
            throw new ApiException(429, AgentSessionContract.CODE_AGENT_QUOTA_EXCEEDED,
                    AgentSessionContract.quotaMessage(quota.limit()));
        }
    }
}
