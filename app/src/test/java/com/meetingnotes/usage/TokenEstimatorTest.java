package com.meetingnotes.usage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** P1-C2 估算口径：汉字 0.6 token/字、其它可见字符 0.25 token/字符，四舍五入。 */
class TokenEstimatorTest {

    @Test
    void chineseUsesPointSixPerCharacter() {
        assertEquals(6L, TokenEstimator.estimate("一二三四五六七八九十"), "10 个汉字 → 6 token");
        assertEquals(2L, TokenEstimator.estimate("你好世界"), "4 个汉字 → 2.4 → 2 token");
    }

    @Test
    void englishUsesPointTwoFivePerVisibleCharacter() {
        assertEquals(3L, TokenEstimator.estimate("hello world"), "10 个可见字符 → 2.5 → 3 token");
        assertEquals(25L, TokenEstimator.estimate("a".repeat(100)));
    }

    @Test
    void mixedAndWhitespace() {
        assertEquals(2L, TokenEstimator.estimate("abc中文"), "3×0.25 + 2×0.6 = 1.95 → 2");
        assertEquals(0L, TokenEstimator.estimate("   \n\t  "), "空白不计");
        assertEquals(0L, TokenEstimator.estimate(null));
        assertEquals(0L, TokenEstimator.estimate(""));
    }
}