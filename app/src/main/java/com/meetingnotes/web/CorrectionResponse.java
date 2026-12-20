package com.meetingnotes.web;

/**
 * POST /api/v1/tasks/{id}/corrections 响应体（T3.5）。
 * {@code replaced_count} 口径（e）：transcript 出现次数 + summary 出现次数
 * + keywords 命中**元素数**（三段合计）；
 * 词库功能已删除，响应不再回传词条。
 */
public record CorrectionResponse(
        long taskId,
        int replacedCount) {
}
