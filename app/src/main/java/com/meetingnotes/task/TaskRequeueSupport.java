package com.meetingnotes.task;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.quota.QuotaGuard;
import com.meetingnotes.worker.StalePendingQueries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * T4.60 B2：DEAD 复活 + PENDING 自愈 SQL 的单一实现（此前 TaskService/LinkTaskService/TextTaskService
 * 三处逐字重复、TaskRetryService 一处带回滚变体——R4 审查项）。
 *
 * <p>复活口径（D-049，SQL 与原四处逐字一致）：attempts=0 / status='PENDING' / error_code=NULL →
 * 清死信 → 重入队（队头，既有语义）。入队失败抛 503 QUEUE_UNAVAILABLE：
 * <ul>
 *   <li>{@link #reviveDeadThenPublish(long)}：无回滚——任务停在 PENDING，靠幂等重提/启动恢复自愈
 *       （TaskService/LinkTaskService/TextTaskService 的 DEAD 分支口径）；</li>
 *   <li>{@link #reviveDeadThenPublishOrRollback(long)}：批量重试专用——回滚成 DEAD 并补回死信后再抛
 *       （不许半复活卡死，TaskRetryService 口径）。</li>
 * </ul>
 * {@link #publishPending(long, String)}：幂等命中 PENDING 的重投；logTag 传各调用方原日志文案
 * （措辞各处不同——"重传/重提"，不统一成一句空话）。
 *
 * <p><b>P4-C3/D-294：复活也要过免费额度/预算护栏。</b>DEAD 任务没有 usage_record 行，只走旧
 * {@link QuotaService}（日配额，默认 0=不限）时，免费档用户可以把失败任务无限重试来绕过
 * 月 120 分钟 / 月 30 次 / 预算。因此 {@link #reviveDead(long)} 在 {@code RETURNING user_id,
 * duration_sec, source_type} 之后、旧 {@code quotaService.consume} 之前调用
 * {@link QuotaGuard#checkBeforeSubmit}（ASR 任务来自 source_type=UPLOAD/LINK；文本 chars 传 0）。
 * 两者关系：QuotaGuard 是 P4 的套餐额度/预算（按 usage_record 聚合，预检不预占）；旧 QuotaService
 * 是 T4.115 的日配额（QUOTA_MINUTES_PER_DAY/TASKS_PER_DAY，默认 0=不限），保留不动以免回归。
 * 预检与复活在同一事务内：拒绝 → 429/402 上抛 → 整段回滚，任务保持 DEAD、死信不变。
 */
@Component
public class TaskRequeueSupport {

    private static final Logger log = LoggerFactory.getLogger(TaskRequeueSupport.class);

    private final JdbcTemplate jdbc;
    private final QueuePublisher queuePublisher;
    private final StalePendingQueries stalePendingQueries;
    private final QuotaService quotaService;
    private final QuotaGuard quotaGuard;
    private final DeadTaskRecorder deadTaskRecorder;
    private final TransactionTemplate transactionTemplate;

    public TaskRequeueSupport(JdbcTemplate jdbc, QueuePublisher queuePublisher,
                              StalePendingQueries stalePendingQueries, QuotaService quotaService,
                              QuotaGuard quotaGuard, DeadTaskRecorder deadTaskRecorder,
                              TransactionTemplate transactionTemplate) {
        this.jdbc = jdbc;
        this.queuePublisher = queuePublisher;
        this.stalePendingQueries = stalePendingQueries;
        this.quotaService = quotaService;
        this.quotaGuard = quotaGuard;
        this.deadTaskRecorder = deadTaskRecorder;
        this.transactionTemplate = transactionTemplate;
    }

    /** T4.87 C4：DEAD 复活 = 单事务「重置 + quota_refunded=FALSE + P4-C3 预检 + 重新消费 + 清死信」。
     *  预检/重新消费与创建同口径（预检先看月度/预算，旧日配额再 ceil 分钟 + 1 次）；超限 429/402 上抛
     *  ⇒ 事务回滚 ⇒ 任务保持 DEAD/refunded=TRUE（堵「失败退款 → 免费重试」和「重试绕过月额度」两个洞）。
     *  RETURNING 拿 user_id/duration_sec/source_type 供预检与消费。 */
    private void reviveDead(long id) {
        transactionTemplate.executeWithoutResult(status -> {
            ReviveRow row = jdbc.query("""
                    UPDATE task SET attempts = 0, status = 'PENDING', error_code = NULL,
                           quota_refunded = FALSE, updated_at = now()
                    WHERE id = ?
                    RETURNING user_id, duration_sec, source_type
                    """,
                    rs -> rs.next()
                            ? new ReviveRow(rs.getLong(1), rs.getInt(2), rs.getString(3))
                            : null, id);
            if (row == null) {
                throw new ApiException(404, "TASK_NOT_FOUND", "任务不存在");
            }
            // P4-C3/D-294：先过免费额度/预算（预检不是预占；并发窗口见 QuotaGuard 类注释），再走旧日配额
            quotaGuard.checkBeforeSubmit(row.userId(), isAsrTask(row.sourceType()),
                    Math.max(0, row.durationSec()), 0, null);
            quotaService.consume(row.userId(), QuotaService.ceilMinutes(row.durationSec()));
            jdbc.update("DELETE FROM dead_letter WHERE task_id = ?", id);
        });
    }

    /** 任务来源是否为 ASR 任务（UPLOAD/LINK；PASTE、批量字幕源类型也是 PASTE）。 */
    private static boolean isAsrTask(String sourceType) {
        return "UPLOAD".equals(sourceType) || "LINK".equals(sourceType);
    }

    /** 复活事务内需要的最小行（预检 + 旧日配额）。 */
    private record ReviveRow(long userId, int durationSec, String sourceType) {
    }

    /** DEAD 重传/重提复活 + 重投（队头，既有语义）；入队失败 503 上抛——任务停在 PENDING，自愈前提成立。 */
    public void reviveDeadThenPublish(long id) {
        reviveDead(id);
        queuePublisher.publish(id);
    }

    /** 批量重试口径：复活后入队失败 → 回滚成 DEAD 并补回死信（不许半复活卡死）→ 503 原样上抛。 */
    public void reviveDeadThenPublishOrRollback(long id) {
        reviveDead(id);
        try {
            queuePublisher.publish(id);
        } catch (ApiException e) {
            // T4.87 C3：回滚置 DEAD 走单一入口（同事务退款；复活刚消费过 refunded=FALSE，此处退回去）
            deadTaskRecorder.markDead(id, "QUEUE_UNAVAILABLE",
                    "批量重试入队失败（Redis 不可用），已回滚为 DEAD；队列恢复后重新发起批量重试即可");
            throw e;
        }
    }

    /** 幂等命中 PENDING 的重投（T4.50/T4.52 自愈）；logTag = 调用方原日志文案（措辞各处不同，保留）。
     * T4.67 S9：成功入队后 touch（与 Sweeper「先投后 touch」口径一致）——否则用户重提一个停很久的
     * PENDING 后，60s 内清扫器仍会当「陈旧」再投一遍，把「用户重提」记成「清扫自愈」。失败不 touch。 */
    public void publishPending(long id, String logTag) {
        queuePublisher.publish(id);
        stalePendingQueries.touch(id);
        log.info("{}", logTag);
    }
}
