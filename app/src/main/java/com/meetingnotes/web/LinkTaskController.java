package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.TaskCreatedResponse;
import com.meetingnotes.model.TaskModelSelection;
import com.meetingnotes.model.TaskModelSelectionService;
import com.meetingnotes.task.LinkTaskService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 链接导入入口（T4.32a）：POST /api/v1/tasks/link —— 贴 http(s) 音/视频直链建任务。
 *
 * <p>认证由 ApiTokenFilter 横切（/api/v1/** 全 Bearer，K-46）；请求体 {@code {"url":"https://..."}}
 * 可选 {@code use_byof:true}（T4.32b BYOF，默认 false）；P2-C2 起还可选
 * {@code asr_model}/{@code llm_model}/{@code preset}（三选一，语义同 PASTE）。
 * 响应与上传同形 {@link TaskCreatedResponse}（201）。
 * 错误语义（固定码，接入指南 §3.9）：400 URL_BLOCKED / 400 NOT_DIRECT_MEDIA / 413 SIZE_EXCEEDED /
 * 502 FETCH_FAILED / 400 INVALID_PARAM（url 空）/ 400 FETCHER_UNAVAILABLE（T4.32b，use_byof 且未配 FETCHER_CMD）。
 */
@RestController
@RequestMapping("/api/v1")
public class LinkTaskController {

    private final LinkTaskService linkTaskService;
    private final TaskModelSelectionService modelSelectionService;

    public LinkTaskController(LinkTaskService linkTaskService,
                              TaskModelSelectionService modelSelectionService) {
        this.linkTaskService = linkTaskService;
        this.modelSelectionService = modelSelectionService;
    }

    @PostMapping(value = "/tasks/link", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TaskCreatedResponse> link(@RequestBody LinkRequest body) {
        LinkRequest req = body == null ? new LinkRequest(null, null, null, null, null, null) : body;
        TaskModelSelection selection = modelSelectionService.select(
                req.asrModel(), req.asrModel() != null, textOrNull(req.llmModel()), req.llmModel() != null,
                req.preset());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(linkTaskService.createLink(req.url(), req.useByofRequested(), req.language(), selection)); /* T4.99 */
    }

    /** 与 TaskController 同一口径：缺省与显式 null 都视为「没选 llm_model」（= 纯离线由 service 判定）。 */
    private static String textOrNull(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }
}