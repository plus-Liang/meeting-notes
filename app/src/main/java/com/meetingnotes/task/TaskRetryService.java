package com.meetingnotes.task;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 批量重试（T4.1）：只处理 **DEAD** 任务，复活口径与"重传触发复活"（D-049）**逐条一致**——
 * attempts=0 / status='PENDING' / error_code=NULL → 清死信 → 重入队 Redis；**不消费配额**（与重传一致）。
 * 不许新造状态语义（卡 2）：复活 SQL 与 {@code TaskService} 的 DEAD 复活路径逐字相同。
 *
 * <p>非 DEAD / 不存在 / 非本人 → 逐条记原因（NOT_DEAD / NOT_FOUND），**不整体失败**；
 * 非法 body（空 / >{@value #MAX_IDS} 个）→ 400 INVALID_PARAM（非数字由 Jackson 映射同码）。
 * 入参去重（LinkedHashSet 保序）。
 *
 * <p><b>P4-C3/D-294：额度/预算拒绝逐项跳过。</b>复活路径（{@link TaskRequeueSupport}）现在也会过
 * {@code QuotaGuard} 预检；免费档超额或预算超限抛 429/402 时，本服务把该 id 记进
 * {@code skipped(reason=错误码)} 并继续下一项（整批仍 200），**不复活、不入队、死信不变**。
 * 其它 ApiException（如 503 QUEUE_UNAVAILABLE）照旧上抛，不吞。
 */
@Service
public class TaskRetryService {

    private static final Logger log = LoggerFactory.getLogger(TaskRetryService.class);


    /** 批量上限（卡 2：1..20 个，去重）。 */
    static final int MAX_IDS = 20;

    private final JdbcTemplate jdbc;
    private final TaskRequeueSupport taskRequeueSupport;

    public TaskRetryService(JdbcTemplate jdbc, TaskRequeueSupport taskRequeueSupport) {
        this.jdbc = jdbc;
        this.taskRequeueSupport = taskRequeueSupport;
    }

    /** 逐条跳过原因（snake_case 响应：reason 只取固定值，不外泄内部细节）。 */
    public record Skipped(Long id, String reason) {
    }

    /** 重试结果：retried = 已复活重入队的 DEAD id；skipped = 未处理明细。 */
    public record RetryOutcome(List<Long> retried, List<Skipped> skipped) {
    }

    public RetryOutcome retry(List<Long> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > MAX_IDS) {
            throw new ApiException(400, "INVALID_PARAM", "ids 必须是 1.." + MAX_IDS + " 个任务 id");
        }
        List<Long> distinct = new ArrayList<>(new LinkedHashSet<>(ids));
        List<Long> retried = new ArrayList<>();
        List<Skipped> skipped = new ArrayList<>();
        for (Long id : distinct) {
            if (id == null || id <= 0) {
                skipped.add(new Skipped(id, "NOT_FOUND"));
                continue;
            }
            // T4.96/C7-3：回收站任务不可重试（deleted_at IS NULL）——命中即 NOT_FOUND（404 口径，与详情一致，
            // 已写进接入指南）；恢复走回收站端点
            String status = jdbc.query(
                    "SELECT status FROM task WHERE id = ? AND user_id = ? AND deleted_at IS NULL",
                    rs -> rs.next() ? rs.getString(1) : null, id, UserContext.current());
            if (status == null) {
                skipped.add(new Skipped(id, "NOT_FOUND"));
                continue;
            }
            if (!"DEAD".equals(status)) {
                skipped.add(new Skipped(id, "NOT_DEAD"));
                continue;
            }
            // 复活三连 + 入队失败回滚，收敛到 TaskRequeueSupport（T4.60 B2，口径不变：D-049 重置 + 清死信 +
            // 重入队；入队失败 → 回滚成 DEAD + 补死信 + 503 上抛，绝不许 retried 为空却 200）
            try {
                taskRequeueSupport.reviveDeadThenPublishOrRollback(id);
            } catch (ApiException e) {
                if (e.getStatus() == 429 || e.getStatus() == 402) {
                    // P4-C3/D-294：额度/预算拒绝逐项跳过（整批 200）；复活事务已回滚 ⇒ 任务仍 DEAD、死信不变
                    log.warn("任务 {} 批量重试被额度/预算拒绝：{} {}", id, e.getCode(), e.getMessage());
                    skipped.add(new Skipped(id, e.getCode()));
                    continue;
                }
                throw e; // 503 等其它异常照旧上抛（不假成功、不半复活）
            }
            retried.add(id);
            log.info("任务 {} 已批量重试复活（DEAD→PENDING）并重入队", id);
        }
        return new RetryOutcome(retried, skipped);
    }
}
