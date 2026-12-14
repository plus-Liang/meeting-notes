package com.meetingnotes.web;

import com.meetingnotes.common.UserContext;
import com.meetingnotes.task.TaskRelatedService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * P6-RELATED：任务详情「相关材料」只读端点（{@code GET /api/v1/tasks/{id}/related?limit=3}）。
 *
 * <p>薄 controller：limit 归一在 {@link TaskRelatedService#normalizeLimit(Integer)}（缺省 3 / 最大 10 /
 * < 1 → 400），登录用户隔离与 404 口径在 service（查询带 user_id）。响应是数组，无相关 → {@code []}；
 * 不返回 transcript、不调用 LLM、不写库。跨用户/不存在 → 404 TASK_NOT_FOUND（不泄露存在性）。
 */
@RestController
@RequestMapping("/api/v1")
public class TaskRelatedController {

    private final TaskRelatedService relatedService;

    public TaskRelatedController(TaskRelatedService relatedService) {
        this.relatedService = relatedService;
    }

    @GetMapping("/tasks/{id}/related")
    public List<TaskRelatedService.RelatedItem> related(
            @PathVariable("id") long id,
            @RequestParam(value = "limit", required = false) Integer limit) {
        return relatedService.related(id, UserContext.current(), TaskRelatedService.normalizeLimit(limit));
    }
}