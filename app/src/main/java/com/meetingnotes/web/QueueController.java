package com.meetingnotes.web;

import com.meetingnotes.common.UserContext;
import com.meetingnotes.task.QueuePositionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/**
 * T4.112：排队可见端点——GET /api/v1/tasks/queue。
 *
 * <p>走既有 {@code ApiTokenFilter}（无新增豁免）；只返回调用者自己的任务（{@link UserContext#current()}）。
 * 返回逐字五键（全局 SNAKE_CASE 策略，D-041：组件名即对外键名）：
 * {@code queue_depth / avg_seconds / items[task_id,status,ahead,est_wait_seconds]}。
 * {@code queue_depth}=-1 表示 Redis 不可用（服务照常 200，K-250：调用方按 body 判断，不许 500）；
 * {@code ahead}/{@code est_wait_seconds} 可为 null 且必须保留 null（不配 NON_NULL——前端据此只显示
 * 「排队中」不编数字）。endpoint 只读不写，不新增配置键（卡面 C8）。
 */
@RestController
public class QueueController {

    private final QueuePositionService queuePositionService;

    public QueueController(QueuePositionService queuePositionService) {
        this.queuePositionService = queuePositionService;
    }

    /** 外层响应三键（SNAKE_CASE 全局策略下 queueDepth→queue_depth、avgSeconds→avg_seconds）。 */
    public record QueueSnapshotResponse(long queueDepth, long avgSeconds, List<QueueItemResponse> items) {
    }

    /** items 元素四键；ahead/estWaitSeconds 保留 null（Long 包装，不配 NON_NULL）。 */
    public record QueueItemResponse(long taskId, String status, Long ahead, Long estWaitSeconds) {
    }

    @GetMapping("/api/v1/tasks/queue")
    public QueueSnapshotResponse queue() {
        QueuePositionService.Snapshot snapshot = queuePositionService.snapshot(UserContext.current());
        List<QueueItemResponse> items = new ArrayList<>(snapshot.items().size());
        for (QueuePositionService.Item item : snapshot.items()) {
            items.add(new QueueItemResponse(item.taskId(), item.status(), item.ahead(), item.estWaitSeconds()));
        }
        return new QueueSnapshotResponse(snapshot.queueDepth(), snapshot.avgSeconds(), items);
    }
}
