package com.meetingnotes.usage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P1-C2 线程内累加：真实 usage 与估算可混合，合并成一条 LLM 行；无上下文时全部 no-op。 */
class UsageMeterTest {

    @AfterEach
    void tearDown() {
        UsageMeter.clear();
    }

    @Test
    void realUsageSumsWithoutEstimatedFlag() {
        UsageMeter.begin(7L);
        UsageMeter.record("prompt-a", "completion-a", 10, 20);
        UsageMeter.record("prompt-b", "completion-b", 5, 6);
        UsageSnapshot snapshot = UsageMeter.finish();

        assertEquals(15L, snapshot.promptTokens());
        assertEquals(26L, snapshot.completionTokens());
        assertEquals(2, snapshot.llmCalls());
        assertFalse(snapshot.estimated(), "全部拿到真实 usage → estimated=false");
    }

    @Test
    void missingUsageFallsBackToCharacterEstimate() {
        UsageMeter.begin(8L);
        UsageMeter.record("你好世界", null, null, null);
        UsageSnapshot snapshot = UsageMeter.finish();

        assertEquals(2L, snapshot.promptTokens(), "4 个汉字 → 2.4 → 2");
        assertEquals(0L, snapshot.completionTokens());
        assertEquals(1, snapshot.llmCalls());
        assertTrue(snapshot.estimated(), "取不到真实 usage 必须 estimated=true");
    }

    @Test
    void estimatedFlagSticksWhenMixedWithRealUsage() {
        UsageMeter.begin(9L);
        UsageMeter.record("prompt", "completion", 4, 5);
        UsageMeter.record("二三四五", null, null, null);
        UsageSnapshot snapshot = UsageMeter.finish();

        assertEquals(4L + 2L, snapshot.promptTokens());
        assertTrue(snapshot.estimated(), "任一段估算 → 整行 estimated=true");
    }

    @Test
    void asrSecondsAndFinishLifecycle() {
        UsageMeter.begin(10L);
        UsageMeter.asrAudioSeconds(12.5);
        UsageMeter.asrAudioSeconds(-1.0);
        UsageSnapshot snapshot = UsageMeter.finish();

        assertEquals(12.5, snapshot.asrSeconds(), 1e-9, "非法负数忽略，正常值保留");
        assertNull(UsageMeter.finish(), "finish 后上下文清空");
        assertFalse(UsageMeter.active());
    }

    @Test
    void callsOutsideTaskContextAreNoOps() {
        UsageMeter.asrAudioSeconds(99.0);
        UsageMeter.record("prompt", "completion", 1, 1);
        UsageMeter.useUserKey();
        assertNull(UsageMeter.finish(), "没有 begin 时不产生快照");
    }

    /* ---- P4-C3b：BYOK 出资标记 ---- */

    @Test
    void userKeyFlagIsCarriedInSnapshotAndIdempotent() {
        UsageMeter.begin(11L);
        UsageMeter.useUserKey();
        UsageMeter.useUserKey();
        UsageSnapshot snapshot = UsageMeter.finish();

        assertTrue(snapshot.userFunded(), "用用户 Key → 快照必须带 funded_by=user 标记");
    }

    @Test
    void userFundedDefaultsFalse() {
        UsageMeter.begin(12L);
        UsageMeter.record("prompt", "completion", 1, 1);
        UsageSnapshot snapshot = UsageMeter.finish();

        assertFalse(snapshot.userFunded(), "平台 Key 路径默认 platform");
    }
}
