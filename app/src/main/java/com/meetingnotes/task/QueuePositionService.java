package com.meetingnotes.task;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * T4.112 批量排队可见：队列位置（ahead）+ 预计等待（est_wait_seconds）。
 *
 * <p>算法（卡面口径，刻意朴素）：worker 是单线程，所以「队列位置 × 历史平均处理时长」就是可用的估计。
 * 平均时长取最近 {@value #AVG_SAMPLE_SIZE} 条 DONE 的 updated_at − created_at 在 <b>Java 里</b>用
 * {@link Duration} 求平均（禁 SQL 的 extract(epoch)/interval——H2 与 PG 都要能跑），
 * 夹在 [{@value #MIN_AVG_SECONDS}, {@value #MAX_AVG_SECONDS}] 秒之间，没有样本时取 {@value #DEFAULT_AVG_SECONDS}。
 *
 * <p>纪律：LRANGE 只读前 {@value #QUEUE_READ_CAP} 个成员（超长队列不拖慢全量读；超过 200 视为
 * 「超过 200」，ahead 给 200）；Redis 异常必须吞掉——queueDepth=-1、所有 ahead=null、avgSeconds
 * 照常返回，本服务不许 500（T4.108 K-250 同源：状态类数据只降级不报错，调用方按 body 判断）。
 */
@Component
public class QueuePositionService {

    private static final Logger log = LoggerFactory.getLogger(QueuePositionService.class);

    /** LRANGE 上限（卡面：不许读全量队列）。 */
    static final int QUEUE_READ_CAP = 200;
    /** 平均处理时长样本条数（最近的 DONE）。 */
    static final int AVG_SAMPLE_SIZE = 20;
    /** avgSeconds 夹取下限/上限与无样本默认值（卡面：30 秒–1 小时之间；没样本取 90 秒）。 */
    static final long MIN_AVG_SECONDS = 30;
    static final long MAX_AVG_SECONDS = 60 * 60; /* 1 小时 */
    static final long DEFAULT_AVG_SECONDS = 90;

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final String queueKey;

    /** 单个活跃任务的排队快照。ahead/estWaitSeconds 为 null = 不在队列里（刚提交还没投递）或 Redis 不可用
     *  ——前端只显示「排队中」，不编数字。RUNNING 恒 ahead=0（正在转写，不算等待）。 */
    public record Item(long taskId, String status, Long ahead, Long estWaitSeconds) {
    }

    /** 一次快照。queueDepth=-1 表示 Redis 不可用；items 按 task id 升序（与本用户活跃任务集对应）。 */
    public record Snapshot(long queueDepth, long avgSeconds, List<Item> items) {
    }

    /** 活跃行（SQL 只取两列，避免把行对象拖进内存）。 */
    private record ActiveRow(long id, String status) {
    }

    public QueuePositionService(JdbcTemplate jdbc, StringRedisTemplate redis,
                                @Value("${app.worker.queue-key}") String queueKey) {
        if (queueKey == null || queueKey.isBlank()) {
            throw new IllegalArgumentException("queueKey 不能为空（检查 app.worker.queue-key 配置）");
        }
        this.jdbc = jdbc;
        this.redis = redis;
        this.queueKey = queueKey;
    }

    /** 本用户活跃任务的排队快照。SQL 只查自己的行（user_id 过滤 + 回收站排除）；Redis 只 LRANGE 前 200。 */
    public Snapshot snapshot(long userId) {
        List<ActiveRow> rows = jdbc.query(
                "SELECT id, status FROM task WHERE user_id = ? AND deleted_at IS NULL "
                        + "AND status IN ('PENDING','RETRYING','RUNNING') ORDER BY id",
                (rs, i) -> new ActiveRow(rs.getLong(1), rs.getString(2)), userId);
        long avgSeconds = averageSecondsOf(userId);
        long queueDepth = -1;
        List<String> queue = null;
        try {
            Long size = redis.opsForList().size(queueKey);
            queueDepth = size == null ? 0L : size;
            queue = redis.opsForList().range(queueKey, 0, QUEUE_READ_CAP - 1);
            if (queue == null) {
                queue = List.of();
            }
        } catch (RuntimeException e) {
            log.warn("任务队列快照读取失败（Redis 不可用），按 queueDepth=-1 / ahead=null 降级：{}", e.getMessage());
        }
        List<Item> items = new ArrayList<>(rows.size());
        for (ActiveRow row : rows) {
            Long ahead = null;
            if (queue != null) {
                if ("RUNNING".equals(row.status())) {
                    ahead = 0L; /* 正在转写：不算等待 */
                } else {
                    int idx = queue.indexOf(Long.toString(row.id()));
                    if (idx >= 0) {
                        ahead = (long) idx; /* 队头下标 0 = 下一个就轮到 → 前面还有 0 个 */
                    } else if (queueDepth > QUEUE_READ_CAP) {
                        ahead = (long) QUEUE_READ_CAP; /* 超长队列读不到的成员：按上限 200 算 */
                    } /* else：不在列表里（刚提交还没投递）→ null，前端只显示「排队中」 */
                }
            }
            items.add(new Item(row.id(), row.status(), ahead,
                    ahead == null ? null : ahead * avgSeconds));
        }
        return new Snapshot(queueDepth, avgSeconds, items);
    }

    /** 最近 AVG_SAMPLE_SIZE 条 DONE 的 updated_at − created_at 在 Java 里求平均（不用 SQL 时间函数）；
     *  夹到 [{@value #MIN_AVG_SECONDS}, {@value #MAX_AVG_SECONDS}] 秒；无样本（或样本缺时刻/负时长
     *  被跳过后为空）取 {@value #DEFAULT_AVG_SECONDS}。 */
    private long averageSecondsOf(long userId) {
        List<Timestamp[]> pairs = jdbc.query(
                "SELECT created_at, updated_at FROM task WHERE user_id = ? AND status = 'DONE' "
                        + "AND deleted_at IS NULL ORDER BY id DESC LIMIT " + AVG_SAMPLE_SIZE,
                (rs, i) -> new Timestamp[] { rs.getTimestamp(1), rs.getTimestamp(2) }, userId);
        long total = 0;
        int counted = 0;
        for (Timestamp[] pair : pairs) {
            if (pair[0] == null || pair[1] == null) {
                continue;
            }
            long seconds = Duration.between(pair[0].toInstant(), pair[1].toInstant()).getSeconds();
            if (seconds < 0) {
                continue; /* 时钟回拨等异常样本不进均值 */
            }
            total += seconds;
            counted++;
        }
        if (counted == 0) {
            return DEFAULT_AVG_SECONDS;
        }
        long avg = total / counted;
        return Math.max(MIN_AVG_SECONDS, Math.min(MAX_AVG_SECONDS, avg));
    }
}
