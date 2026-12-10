package com.meetingnotes.quota;

import java.math.BigDecimal;

/**
 * P4-C3：提交前的任务成本预估（预算护栏用）。
 *
 * <p>生产实现 {@link ModelCostEstimator} 复用 P2 的 {@code ModelEstimateService}，单价只读
 * {@code model_catalog}；接口单独抽出是为了让额度/预算规则可以脱离目录与 Key 做确定性单测
 * （目录缺失/模型不可用时实现按 0 元兜底，绝不把「估不出来」变成提交失败）。
 */
@FunctionalInterface
public interface CostEstimator {

    /**
     * @param asrSeconds ASR 音频秒数（PASTE=0）
     * @param textChars  文本字符数（上传/链接的转写尚未产生，传 0）
     * @param asrModel   任务 ASR 选型（{@code provider/model}；null=目录缺省）
     * @param llmModel   任务 LLM 选型（null=纯离线）
     * @return 预估金额（元），非负；估不出来返回 0
     */
    BigDecimal estimateCny(long asrSeconds, long textChars, String asrModel, String llmModel);
}
