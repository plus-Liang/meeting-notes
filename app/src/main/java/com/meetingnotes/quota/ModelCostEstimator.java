package com.meetingnotes.quota;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.model.EstimateRequest;
import com.meetingnotes.model.ModelEstimateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * P4-C3：预算预估的生产实现——复用 P2 {@link ModelEstimateService} 的公式与目录单价
 * （不另写一套金额口径，避免预估与账单各算各的）。
 *
 * <p>兜底（写死，避免验收争议）：
 * <ul>
 *   <li>ASR 任务按探测到的音频秒数估；**转写文本尚未产生**，chars 传 0 → LLM 部分计 0
 *       （即预算护栏对 ASR 任务只按 ASR 成本预估，偏保守）；</li>
 *   <li>PASTE/字幕按已知字符数估 LLM 成本，音频 0；</li>
 *   <li>目录里没有可用模型 / Key 缺失（{@code MODEL_UNAVAILABLE}）等 → WARN 后按 0 元预估，
 *       **不阻塞提交**；此时预算仍由「已用平台金额 ≥ 预算」兜底拦截。</li>
 * </ul>
 */
@Component
public class ModelCostEstimator implements CostEstimator {

    private static final Logger log = LoggerFactory.getLogger(ModelCostEstimator.class);

    private final ModelEstimateService estimateService;

    public ModelCostEstimator(ModelEstimateService estimateService) {
        this.estimateService = estimateService;
    }

    @Override
    public BigDecimal estimateCny(long asrSeconds, long textChars, String asrModel, String llmModel) {
        try {
            return estimateService.estimate(new EstimateRequest(
                    normalize(asrModel), normalize(llmModel),
                    (double) Math.max(0L, asrSeconds), Math.max(0L, textChars))).totalCny();
        } catch (ApiException e) {
            log.warn("预算预估不可用（code={}，{}），本次按 0 元计、不阻塞提交", e.getCode(), e.getMessage());
            return BigDecimal.ZERO;
        }
    }

    private static String normalize(String selector) {
        return selector == null || selector.isBlank() ? null : selector;
    }
}
