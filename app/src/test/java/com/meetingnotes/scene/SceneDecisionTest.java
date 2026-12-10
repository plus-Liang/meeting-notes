package com.meetingnotes.scene;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P3-C1 判定合并：规则 ≥0.8 直判、LLM 门槛 0.6、离线保留规则命中、无命中才 generic、置信度 clamp/3 位小数。 */
class SceneDecisionTest {

    private static final SceneDecision STRONG_RULES =
            new SceneDecision(Scene.MEETING, 0.95, "会议关键词 3 个");
    private static final SceneDecision WEAK_RULES =
            new SceneDecision(Scene.SHORTVIDEO, 0.50, "观点词不足");

    @Test
    void strongRulesWinWithoutCallingLlm() {
        SceneDecision resolved = SceneDecision.resolve(STRONG_RULES,
                new SceneDecision(Scene.COURSE, 0.99, "LLM"));

        assertEquals(Scene.MEETING, resolved.scene(), "规则 ≥0.8 直接定，LLM 结果不得覆盖");
        assertEquals(0.95, resolved.confidence(), 1e-9);
    }

    @Test
    void llmAboveFloorIsUsed() {
        SceneDecision resolved = SceneDecision.resolve(WEAK_RULES,
                new SceneDecision(Scene.COURSE, 0.88, "LLM: 有例题"));

        assertEquals(Scene.COURSE, resolved.scene());
        assertEquals(0.88, resolved.confidence(), 1e-9);
    }

    @Test
    void llmBelowFloorFallsToGenericKeepingItsConfidence() {
        SceneDecision resolved = SceneDecision.resolve(WEAK_RULES,
                new SceneDecision(Scene.COURSE, 0.40, "LLM 拿不准"));

        assertEquals(Scene.GENERIC, resolved.scene());
        assertEquals(0.40, resolved.confidence(), 1e-9);
        assertTrue(resolved.reason().contains("0.6"));
    }

    @Test
    void noLlmKeepsShortVideoRuleHitBelowThreshold() {
        SceneDecision resolved = SceneDecision.resolve(WEAK_RULES, null);

        assertEquals(Scene.SHORTVIDEO, resolved.scene(),
                "离线/不调 LLM 时规则有命中必须保留具体场景（即使 0.5 < 0.6）");
        assertEquals(0.50, resolved.confidence(), 1e-9);
        assertTrue(resolved.confidence() < 1.0, "离线不得伪造 1.0");
    }

    @Test
    void noLlmKeepsMeetingRuleHitBelowThreshold() {
        SceneDecision resolved = SceneDecision.resolve(
                new SceneDecision(Scene.MEETING, 0.60, "会议关键词 1 个"), null);

        assertEquals(Scene.MEETING, resolved.scene(),
                "单个会议关键词（0.6）离线也必须保留 meeting，不能丢成 generic");
        assertEquals(0.60, resolved.confidence(), 1e-9);
    }

    @Test
    void noLlmWithoutAnyRuleHitFallsToGeneric() {
        SceneDecision resolved = SceneDecision.resolve(SceneDecision.generic(0.0, "规则未命中"), null);

        assertEquals(Scene.GENERIC, resolved.scene());
        assertEquals(0.0, resolved.confidence(), 1e-9);
    }

    @Test
    void confidenceIsClampedAndRoundedToThreeDecimals() {
        assertEquals(0.877, new SceneDecision(Scene.MEETING, 0.87654, "").confidence(), 1e-9);
        assertEquals(0.0, new SceneDecision(Scene.MEETING, -3.0, "").confidence(), 1e-9);
        assertEquals(1.0, new SceneDecision(Scene.MEETING, 9.0, "").confidence(), 1e-9);
        assertEquals(0.0, new SceneDecision(Scene.MEETING, Double.NaN, "").confidence(), 1e-9);
    }

    @Test
    void missingSceneBecomesGeneric() {
        assertEquals(Scene.GENERIC, new SceneDecision(null, 0.5, "").scene());
    }
}