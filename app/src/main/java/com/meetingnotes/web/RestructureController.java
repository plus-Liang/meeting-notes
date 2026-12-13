package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.scene.Scene;
import com.meetingnotes.task.RestructureService;
import com.meetingnotes.task.TemplateResolver;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 换模板重跑 / 场景改判端点（T4.26 / F-17 / P3-C1，从 TaskController 独立成类，先例同 TaskCountsController）：
 * <ul>
 *   <li>{@code POST /api/v1/tasks/{id}/restructure}，body {@code {"template":"course"}}；</li>
 *   <li>{@code POST /api/v1/tasks/{id}/scene}，body {@code {"scene":"meeting|course|shortvideo|generic"}}。</li>
 * </ul>
 * 两者都只重跑结构化：不重跑 ASR、不新建任务、不扣任务配额；成功覆盖 summary/keywords/todos/keypoints/ai_tier/template，
 * 失败保留旧值不写半截；并发第二个请求 409 {@code TASK_BUSY}（NOWAIT 行锁）。
 * 模板 / 场景非法 → 400 {@code INVALID_PARAM}（模板 message 沿用 D-085 固定文案，不静默回落）。
 * P6 内容优先：重新生成只接受 5 个场景模板（meeting/course/interview/podcast/shortvideo）；
 * {@code content} 只用于首次生成，传给本端点 → 400（{@link com.meetingnotes.ai.TemplatePrompts#RESTRUCTURE_INVALID_MESSAGE}）。
 *
 * <p>改判语义（P3-C1）：先写 {@code task.scene} 并清空 {@code scene_confidence}（人工判断无模型置信度），
 * 再按 scene → 既有模板映射触发一次结构化；返回 202 + 任务 id/状态（P3-C3 前端据此刷新详情）。
 */
@RestController
@RequestMapping("/api/v1")
public class RestructureController {


    private final RestructureService restructureService;

    public RestructureController(RestructureService restructureService) {
        this.restructureService = restructureService;
    }

    /** 重跑请求体（只带模板；显式必填——空白/缺失 → 400，不回落当前模板）。 */
    public record RestructureRequest(String template) {
    }

    /** 改判请求体（只带 scene；interview 不单独支持，按需求归入 generic）。 */
    public record SceneChangeRequest(String scene) {
    }

    @PostMapping(value = "/tasks/{id}/restructure", consumes = MediaType.APPLICATION_JSON_VALUE)
    public RestructureService.RestructureResponse restructure(@PathVariable("id") long id,
                                                              @RequestBody(required = false) RestructureRequest body) {
        String template = TemplateResolver.validateRestructureExplicit(body == null ? null : body.template());
        if (template == null) {
            throw new ApiException(400, "INVALID_PARAM",
                    "template 必填（meeting/course/interview/podcast/shortvideo 5 选 1）");
        }
        return restructureService.restructure(UserContext.current(), id, template);
    }

    /** P3-C1 改判：合法 scene 4 选 1；非法/缺失/interview → 400，不静默回落。 */
    @PostMapping(value = "/tasks/{id}/scene", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RestructureService.SceneChangeResponse> changeScene(
            @PathVariable("id") long id,
            @RequestBody(required = false) SceneChangeRequest body) {
        Scene scene = Scene.fromApi(body == null ? null : body.scene());
        if (scene == null) {
            throw new ApiException(400, "INVALID_PARAM",
                    "scene 必填且只支持 meeting/course/shortvideo/generic（interview 归入 generic）");
        }
        RestructureService.SceneChangeResponse response =
                restructureService.changeScene(UserContext.current(), id, scene.code());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }
}