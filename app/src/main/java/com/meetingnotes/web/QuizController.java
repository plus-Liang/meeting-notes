package com.meetingnotes.web;

import com.meetingnotes.common.UserContext;
import com.meetingnotes.task.QuizService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * P3-C2 / D-269：自测题按需生成端点（默认不出题，用户点击后才调用）。
 *
 * <ul>
 *   <li>{@code POST /api/v1/tasks/{id}/quiz}：无请求体；成功返回 {@code task_id + 3 道题}
 *       （元素 question/answer/explanation）；</li>
 *   <li>错误口径：任务不存在/非本人 → 404 {@code TASK_NOT_FOUND}；非 DONE → 409 {@code TASK_BUSY}；
 *       纯离线（{@code llm_model=NULL}）→ 400 {@code INVALID_PARAM}；LLM 不可用/输出不可用 → 503
 *       {@code MODEL_UNAVAILABLE}；失败不覆盖已有 quiz。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1")
public class QuizController {

    private final QuizService quizService;

    public QuizController(QuizService quizService) {
        this.quizService = quizService;
    }

    @PostMapping("/tasks/{id}/quiz")
    public QuizService.QuizResponse generate(@PathVariable("id") long id) {
        return quizService.generate(UserContext.current(), id);
    }
}