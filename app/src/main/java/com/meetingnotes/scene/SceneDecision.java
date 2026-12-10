package com.meetingnotes.scene;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 一次场景判定：scene + 置信度（0–1，落库 3 位小数）+ 依据（写给日志/评测集，不落库）。
 *
 * <p>合并口径写死（P3-C1 任务卡）：
 * <ol>
 *   <li>规则置信度 ≥ {@value #DIRECT_THRESHOLD} → 直接采信规则，不调用 LLM；</li>
 *   <li>否则有一次 LLM 分类结果且置信度 ≥ {@value #LLM_FLOOR} → 采信 LLM；</li>
 *   <li>LLM 置信度 &lt; {@value #LLM_FLOOR} → {@link Scene#GENERIC}，置信度保留 LLM 原值（不伪造 1.0）；</li>
 *   <li>没调 LLM（离线/空 Key/纯离线任务/调用失败）：<b>规则有命中就保留规则场景</b>（confidence 保留规则分，
 *       允许 &lt; {@value #LLM_FLOOR}）；只有规则无命中（scene=generic / 分数 0）才落 {@link Scene#GENERIC}，
 *       置信度取规则分。否则离线用户永远得不到 course/shortvideo，与「本地优先」定位冲突。</li>
 * </ol>
 *
 * <p>置信度统一 clamp 到 [0,1] 并保留 3 位小数（与 V22 的 {@code NUMERIC(4,3)} 对齐）；
 * NaN/无穷按 0 处理——宁可显示「通用 0%」，也不写非法值让 CHECK 约束把任务拖失败。
 */
public record SceneDecision(Scene scene, double confidence, String reason) {

    /** 规则直接定场景的阈值：≥ 此值不再调用 LLM。 */
    public static final double DIRECT_THRESHOLD = 0.8;
    /** LLM 分类的最低采信阈值：< 此值落 generic。 */
    public static final double LLM_FLOOR = 0.6;

    private static final int CONFIDENCE_SCALE = 3;

    public SceneDecision {
        scene = scene == null ? Scene.GENERIC : scene;
        confidence = round(clamp(confidence));
        reason = reason == null ? "" : reason;
    }

    /** 无场景线索/离线兜底：统一落 generic。 */
    public static SceneDecision generic(double confidence, String reason) {
        return new SceneDecision(Scene.GENERIC, confidence, reason);
    }

    /** 规则与 LLM 的合并（口径见类注释；llm 为 null 表示没调用或调用失败）。 */
    public static SceneDecision resolve(SceneDecision rules, SceneDecision llm) {
        if (rules != null && rules.confidence() >= DIRECT_THRESHOLD) {
            return rules;
        }
        if (llm != null) {
            if (llm.confidence() >= LLM_FLOOR) {
                return llm;
            }
            return new SceneDecision(Scene.GENERIC, llm.confidence(),
                    "LLM 置信度 " + llm.confidence() + " < " + LLM_FLOOR + " → generic");
        }
        double ruleScore = rules == null ? 0.0 : rules.confidence();
        // 离线/空 Key/调用失败：规则有命中就保留规则场景（即使分数 <0.8 / <0.6），只有无命中才 generic
        if (rules != null && rules.scene() != Scene.GENERIC && ruleScore > 0.0) {
            return rules;
        }
        return generic(ruleScore, "规则未命中（离线/未调用 LLM），置信度取规则分 " + ruleScore);
    }

    private static double clamp(double value) {
        if (!Double.isFinite(value)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static double round(double value) {
        return BigDecimal.valueOf(value).setScale(CONFIDENCE_SCALE, RoundingMode.HALF_UP).doubleValue();
    }
}