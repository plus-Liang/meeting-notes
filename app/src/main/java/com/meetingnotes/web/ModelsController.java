package com.meetingnotes.web;

import com.meetingnotes.model.EstimateRequest;
import com.meetingnotes.model.EstimateResponse;
import com.meetingnotes.model.ModelCatalogResponse;
import com.meetingnotes.model.ModelCatalogService;
import com.meetingnotes.model.ModelEstimateService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * P2-C1：模型目录与预估（提交页模型栏的数据源）。
 *
 * <ul>
 *   <li>{@code GET /api/v1/models}：启用中的 asr/llm 目录（含单价、能力标签、可用性、不可用原因）
 *       + 固定 4 个预设；</li>
 *   <li>{@code POST /api/v1/models/estimate}：按模型选择与时长/字数预估金额（estimated=true）。</li>
 * </ul>
 *
 * <p>鉴权：两个端点都走既有 {@code ApiTokenFilter}（Bearer/账号令牌），**没有**在 filter 里新开
 * 匿名豁免——目录与价格属于登录后信息。业务拒绝由 {@code ApiExceptionHandler} 统一转
 * {@code {"code","message"}}（INVALID_MODEL / MODEL_UNAVAILABLE / INVALID_PARAM）。
 *
 * <p>响应键名遵循 D-041：对外 JSON 一律 snake_case，由全局 Jackson 策略统一转换
 * （{@code display_name / unavailable_reason / asr_cny / asr_model …}），DTO 内**不写逐字段注解**；
 * 唯一需要手写的是 {@code price} 这个 Map 的字面量键（{@code per_audio_hour / in_per_m / out_per_m}）。
 */
@RestController
public class ModelsController {

    private final ModelCatalogService catalogService;
    private final ModelEstimateService estimateService;

    public ModelsController(ModelCatalogService catalogService, ModelEstimateService estimateService) {
        this.catalogService = catalogService;
        this.estimateService = estimateService;
    }

    @GetMapping("/api/v1/models")
    public ModelCatalogResponse models() {
        return catalogService.catalog();
    }

    @PostMapping("/api/v1/models/estimate")
    public EstimateResponse estimate(@RequestBody EstimateRequest request) {
        return estimateService.estimate(request);
    }
}
