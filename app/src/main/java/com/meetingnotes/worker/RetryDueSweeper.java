package com.meetingnotes.worker;

import com.meetingnotes.task.QueuePublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;

/**
 * T4.100/C5：到期重试调度器。每轮取到期的 RETRYING 行，条件抢占为 PENDING 后投递；
 * 抢占用「status=RETRYING AND next_retry_at<=now()」的原子 UPDATE（影响 1 行才投递），
 * 多实例/并发下不会重复入队。投递失败回退 RETRYING 并恢复原到期值（下一轮再试）。
 * 整轮只 ERROR 不外抛（Redis/PG 抖动不能停摆调度器）。
 * T4.109/C3：无到期任务的空轮只打 debug——不再每 5s 一条 INFO（生产 ≈1.7 万行/天）。
 * T4.109/C4-A：扫描间隔改为以 {@link RetryBackoff#scanIntervalMs()}（含 &lt;5000→5000 钳制）编程注册 fixed-delay
 * （{@link SchedulingConfigurer}，初始延迟 0 与原 @Scheduled 一致）——原注解直读属性绕过了钳制，
 * {@code scanIntervalMs()} 在生产无人调用成死代码，「扫得太密自动回退 5000」不生效。
 */
@Component
public class RetryDueSweeper implements SchedulingConfigurer {
    private static final Logger log = LoggerFactory.getLogger(RetryDueSweeper.class);
    static final int BATCH = 50;
    private static final String DUE_SQL = "SELECT id, next_retry_at FROM task "
            + "WHERE status='RETRYING' AND deleted_at IS NULL AND next_retry_at IS NOT NULL "
            + "AND next_retry_at <= now() ORDER BY next_retry_at ASC LIMIT 50";
    private static final String CLAIM_SQL = "UPDATE task SET status='PENDING', next_retry_at=NULL, "
            + "updated_at=now() WHERE id=? AND status='RETRYING' AND deleted_at IS NULL AND next_retry_at <= now()";

    private final JdbcTemplate jdbc;
    private final QueuePublisher queuePublisher;
    /** 调度注册用的扫描间隔（= RetryBackoff.scanIntervalMs() 钳制结果，构造期取一次）。 */
    private final long scanIntervalMs;

    public RetryDueSweeper(JdbcTemplate jdbc, QueuePublisher queuePublisher, RetryBackoff retryBackoff) {
        this.jdbc = jdbc;
        this.queuePublisher = queuePublisher;
        this.scanIntervalMs = retryBackoff.scanIntervalMs();
    }

    /** 调度注册用的间隔（包级可见供单测断言「注册间隔 = scanIntervalMs() 钳制结果」，T4.109/C6）。 */
    long scheduledIntervalMs() { return scanIntervalMs; }

    /** T4.109/C4-A：以钳制后的间隔注册 fixed-delay 扫描（替代原 @Scheduled 注解直读属性）。 */
    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(new FixedDelayTask(this::sweep, scanIntervalMs, 0));
    }

    public void sweep() {
        try {
            List<Map<String, Object>> due = jdbc.query(DUE_SQL,
                    (rs, i) -> Map.of("id", rs.getLong("id"), "next_retry_at", rs.getTimestamp("next_retry_at")));
            if (due.isEmpty()) {
                log.debug("重试调度空轮：无到期任务");
                return;
            }
            int enqueued = 0, failed = 0;
            for (Map<String, Object> row : due) {
                long id = (Long) row.get("id");
                Timestamp dueAt = (Timestamp) row.get("next_retry_at");
                if (jdbc.update(CLAIM_SQL, id) != 1) { continue; } // 并发/多实例已被别人抢占
                if (queuePublisher.tryPublishToTail(id)) {
                    enqueued++;
                } else {
                    // 投递失败：回退 RETRYING 并恢复原到期值（C7 不变量：RETRYING 必有 next_retry_at）
                    jdbc.update("UPDATE task SET status='RETRYING', next_retry_at=? WHERE id=? AND status='PENDING'",
                            dueAt, id);
                    failed++;
                }
            }
            log.info("重试调度完成：到期={} 入队={} 失败={}", due.size(), enqueued, failed);
        } catch (RuntimeException e) {
            log.error("重试调度异常（Redis/PG 抖动），本轮跳过下一轮再试", e);
        }
    }
}
