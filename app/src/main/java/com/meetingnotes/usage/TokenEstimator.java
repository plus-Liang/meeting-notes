package com.meetingnotes.usage;

/**
 * 无真实 usage 时的 token 估算（P1-C2）：汉字 ≈ 0.6 token/字，其它非空白字符 ≈ 0.25 token/字符，
 * 加权求和后四舍五入取整。**只用于 estimated=true 的行**，不得伪装成精确值。
 *
 * <p>口径说明：estimate 是「字符数加权」而非分词器实测——同一文本换模型会略有偏差，
 * 所以写入行必须带 estimated=true，对账时只看量级、不当成精确账单。
 */
public final class TokenEstimator {

    /** 汉字/日文假名/韩文等 CJK 字符的经验 token 系数。 */
    static final double CJK_TOKENS_PER_CHAR = 0.6;
    /** 英文等其它可见字符的经验 token 系数（约 4 字符 ≈ 1 token）。 */
    static final double OTHER_TOKENS_PER_CHAR = 0.25;

    private TokenEstimator() {
    }

    /** 文本 → 估算 token 数；null/空串为 0，空白不计。 */
    public static long estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        double weighted = 0.0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            i += Character.charCount(codePoint);
            if (Character.isWhitespace(codePoint)) {
                continue;
            }
            weighted += isCjk(codePoint) ? CJK_TOKENS_PER_CHAR : OTHER_TOKENS_PER_CHAR;
        }
        return Math.round(weighted);
    }

    /** 汉字 + 日文假名 + 韩文：按 0.6 token/字估算；其余可见字符按 0.25。 */
    static boolean isCjk(int codePoint) {
        Character.UnicodeScript script = Character.UnicodeScript.of(codePoint);
        return script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HANGUL;
    }
}