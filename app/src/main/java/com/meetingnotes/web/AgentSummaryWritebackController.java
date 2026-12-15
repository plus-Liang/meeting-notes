package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * P6-WRITEBACK：汇总卡 → 指定任务待办的**唯一公开写回端点**。
 *
 * <p>{@code POST /api/v1/agent/summaries/{id}/writeback}，body
 * {@code {task_id, action_ids, expected_updated_at?}}：
 * <ul>
 *   <li>卡：本人、未软删（{@link AgentSummaryCardStore#find}，否则 404 SUMMARY_NOT_FOUND）；</li>
 *   <li>任务：本人、未删除、DONE（否则 404 TASK_NOT_FOUND / 409 TASK_NOT_DONE）；</li>
 *   <li>行动项：必须属于这张卡（未知 id → 400）；未勾选 → 400；</li>
 *   <li>只 append 到 {@code task_result.todos}，同 what+who+when 跳过；</li>
 *   <li>版本冲突 → 409 VERSION_CONFLICT 且不写；</li>
 *   <li>不调用 B、不消耗 Agent 额度、不新增任务（本类不依赖 {@link AgentProxyClient}）。</li>
 * </ul>
 *
 * <p>与 {@link AgentSummaryCardController} 共用同一 base path，仅方法不同；
 * 既有保存/列表/详情/软删四个端点与其行为一个字不改。
 */
@RestController
@RequestMapping("/api/v1/agent/summaries")
public class AgentSummaryWritebackController {

    private static final Logger log = LoggerFactory.getLogger(AgentSummaryWritebackController.class);

    /** 请求体上限（与保存端点同口径 8KB）；超限 400，不进业务解析。 */
    static final long MAX_BODY_BYTES = 8192L;

    private final AgentSummaryCardStore cards;
    private final AgentSummaryWritebackService service;

    public AgentSummaryWritebackController(AgentSummaryCardStore cards,
                                           AgentSummaryWritebackService service) {
        this.cards = cards;
        this.service = service;
    }

    @PostMapping("/{id}/writeback")
    public ResponseEntity<?> writeback(@PathVariable("id") String id,
                                       @RequestBody(required = false) JsonNode body,
                                       HttpServletRequest request) {
        long userId = UserContext.current();
        ensureBodySize(request);
        long cardId = parseCardId(id);
        AgentSummaryCardView card = cards.find(userId, cardId).orElseThrow(this::cardNotFound);
        AgentSummaryWritebackService.Result result = service.write(userId, card, body);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(result);
    }

    /* ---------------- 路径参数 / 请求体大小 ---------------- */

    /** 形状不符按「卡不存在」处理（与详情/软删端点同口径，不暴露内部 id 规则）。 */
    private long parseCardId(String id) {
        String text = id == null ? "" : id.trim();
        if (!text.matches(AgentSummaryWritebackContract.ID_PATTERN)) {
            throw cardNotFound();
        }
        long value = Long.parseLong(text);
        if (value <= 0) {
            throw cardNotFound();
        }
        return value;
    }

    private void ensureBodySize(HttpServletRequest request) {
        if (request != null && request.getContentLengthLong() > MAX_BODY_BYTES) {
            throw new ApiException(400, AgentSummaryCardContract.CODE_INVALID_PARAM,
                    AgentSummaryCardContract.MSG_INVALID_PARAM);
        }
    }

    private ApiException cardNotFound() {
        return new ApiException(404, AgentSummaryCardContract.CODE_NOT_FOUND,
                AgentSummaryCardContract.MSG_NOT_FOUND);
    }
}