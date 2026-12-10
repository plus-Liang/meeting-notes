package com.meetingnotes.scene;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3-C1 规则层：各场景命中、时长门槛、问号密度/单双人线索、访谈降级、规则分不伪造。
 * 断言的是「场景 + 置信度区间 + 是否达到直判阈值」，不锁死具体小数值之外的实现细节。
 */
class SceneRuleEngineTest {

    private static final String MEETING_TEXT = """
            主持人：今天的议程有三项，先对齐目标。
            嘉宾：我们决定下周上线，风险项由老王跟进。
            主持人：下次评审定在周五下午。
            """;

    private static final String COURSE_TEXT = """
            我们来看这一节。先讲例题，公式是这样推导的，大家注意边界条件。
            例题的结论要记住，这一节课后把公式再推一遍。
            """;

    private static final String SHORTVIDEO_TEXT = "我觉得这件事特别重要。我认为大多数人把方向搞反了。"
            + "说白了，先把最小闭环跑通，再去谈放大。";

    @Test
    void meetingKeywordsAndMultiSpeakerHitDirectly() {
        SceneDecision decision = SceneRuleEngine.classify(MEETING_TEXT, 1800);

        assertEquals(Scene.MEETING, decision.scene());
        assertTrue(decision.confidence() >= SceneDecision.DIRECT_THRESHOLD,
                "会议三关键词 + 多人线索应达到直判阈值，实际 " + decision.confidence());
        assertTrue(decision.confidence() <= 1.0);
        assertTrue(decision.reason().contains("会议关键词"));
    }

    @Test
    void courseKeywordsHitDirectly() {
        SceneDecision decision = SceneRuleEngine.classify(COURSE_TEXT, 1200);

        assertEquals(Scene.COURSE, decision.scene());
        assertTrue(decision.confidence() >= SceneDecision.DIRECT_THRESHOLD,
                "课程四关键词应达到直判阈值，实际 " + decision.confidence());
    }

    @Test
    void shortvideoNeedsShortDurationAndViewpointWords() {
        SceneDecision decision = SceneRuleEngine.classify(SHORTVIDEO_TEXT, 180);

        assertEquals(Scene.SHORTVIDEO, decision.scene());
        assertTrue(decision.confidence() >= SceneDecision.DIRECT_THRESHOLD,
                "3 个观点词 + 短视频时长应直判，实际 " + decision.confidence());
    }

    @Test
    void pasteWithoutDurationEstimatesShortDurationForShortVideo() {
        // PASTE/字幕没有 duration_sec：按 4 字/秒折算，60 字 ≈ 15s，仍是短视频
        SceneDecision decision = SceneRuleEngine.classify(SHORTVIDEO_TEXT, null);

        assertEquals(Scene.SHORTVIDEO, decision.scene());
        assertTrue(decision.confidence() >= SceneDecision.DIRECT_THRESHOLD);
    }

    @Test
    void longTextWithoutKeywordsIsNotShortVideo() {
        String longText = "甲".repeat(2000);

        SceneDecision decision = SceneRuleEngine.classify(longText, null);

        // 2000 字 ≈ 500s ≥ 5 分钟且无关键词：三场景都无命中 → generic 0
        assertTrue(decision.confidence() < 0.8, "长文本不能被短视频规则命中");
        assertEquals(SceneDecision.resolve(decision, null).scene(), Scene.GENERIC);
    }

    @Test
    void noKeywordHitGoesGenericWithZeroConfidence() {
        SceneDecision rules = SceneRuleEngine.classify("今天上海天气不错，适合出门散步。", null);

        assertEquals(Scene.GENERIC, rules.scene(), "没有任何支持信号时不能被基础分冒充命中");
        assertEquals(0.0, rules.confidence(), 1e-9);
        assertEquals(Scene.GENERIC, SceneDecision.resolve(rules, null).scene());
    }

    @Test
    void singleMeetingKeywordIsARealHitAndPreservedOffline() {
        // 验收阻塞样例：纯离线任务文本「决定明天再讨论一次。」→ 规则 meeting=0.6，不能被丢成 generic
        SceneDecision rules = SceneRuleEngine.classify("决定明天再讨论一次。", 120);

        assertEquals(Scene.MEETING, rules.scene());
        assertEquals(0.60, rules.confidence(), 1e-9);

        SceneDecision resolved = SceneDecision.resolve(rules, null);
        assertEquals(Scene.MEETING, resolved.scene(), "离线规则有命中必须保留规则场景");
        assertEquals(0.60, resolved.confidence(), 1e-9);
    }

    @Test
    void singleViewpointWordIsARealHitAndPreservedOffline() {
        SceneDecision rules = SceneRuleEngine.classify("我觉得这个思路可以再简化一点。", 120);

        assertEquals(Scene.SHORTVIDEO, rules.scene(), "有观点词且时长 <5min 即规则命中");
        assertTrue(rules.confidence() > 0.0 && rules.confidence() < SceneDecision.DIRECT_THRESHOLD);

        SceneDecision resolved = SceneDecision.resolve(rules, null);
        assertEquals(Scene.SHORTVIDEO, resolved.scene(), "离线也保留 shortvideo，不能落 generic");
        assertEquals(rules.confidence(), resolved.confidence(), 1e-9);
    }

    @Test
    void questionAnswerPatternDowngradesInterviewToGeneric() {
        String interview = """
                主持人：你怎么看这次调整？
                嘉宾：还要再观察。
                主持人：那下一步呢？
                嘉宾：先按原计划。
                """;

        SceneDecision decision = SceneRuleEngine.classify(interview, 1800);

        assertEquals(Scene.GENERIC, decision.scene(), "访谈/播客按需求降级为 generic");
        assertEquals(0.70, decision.confidence(), 1e-9);
        assertTrue(decision.reason().contains("访谈"));
    }

    @Test
    void emptyTextGetsGenericZero() {
        SceneDecision decision = SceneRuleEngine.classify("   \n\t ", 600);

        assertEquals(Scene.GENERIC, decision.scene());
        assertEquals(0.0, decision.confidence(), 1e-9);
    }

    @Test
    void interviewAndPodcastFromLlmMapToGeneric() {
        assertEquals(Scene.GENERIC, Scene.fromLlm("interview"));
        assertEquals(Scene.GENERIC, Scene.fromLlm("Podcast"));
        assertEquals(Scene.COURSE, Scene.fromLlm(" COURSE "));
        assertEquals(null, Scene.fromLlm("unknown-scene"));
        assertEquals(null, Scene.fromApi("interview"), "改判 API 不接受 interview");
        assertEquals(Scene.GENERIC, Scene.fromApi("GENERIC"));
    }
}