package com.meetingnotes.scene;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P3-C1 规则层（纯函数，无 Spring / 无 DB / 无网络）：时长、问号密度、单双人线索、关键词。
 *
 * <p>打分口径（写死，测试逐条锁定）：
 * <ul>
 *   <li>会议：至少 1 个会议关键词才给分；基础 0.35 + 每个会议关键词 0.25 + 多人线索 0.10，封顶 0.95；</li>
 *   <li>课程：至少 1 个课程关键词才给分；基础 0.40 + 每个课程关键词 0.25 + 单人线索 0.10，封顶 0.95；</li>
 *   <li>短视频：硬条件「时长 &lt; 5 分钟 + 至少 1 个观点词」才给分；基础 0.40 + 每个观点词 0.20 +
 *       问号密度低 0.10，封顶 0.95；</li>
 *   <li>三场景都无命中（均 0）且问号密度 ≥ 2.0/百字、存在说话人线索 → 问答交替，访谈/播客降级 generic 0.70；</li>
 *   <li>其余无命中 → generic 0.0（「规则无命中」= 没有任何支持信号，不拿基础分冒充命中）。</li>
 * </ul>
 *
 * <p>注意：命中但分数可能低于 0.6/0.8（例如只有 1 个会议关键词 = 0.60）。这类命中在离线路径由
 * {@link SceneDecision#resolve} 保留为具体场景，只在「无命中」时落 generic——与「本地优先」定位一致。
 *
 * <p>时长缺失（PASTE/字幕没有音频时长）时按「非空白字符数 ÷ 4 字/秒」折算，仅用于判断「短/长」，
 * 不写回 task.duration_sec——避免伪造真实时长。规则分 < 0.8 时由调用方决定是否走小 LLM 分类。
 *
 * <p>关键词集合按任务卡给定：会议=议程/决定/下次；课程=我们来看/例题/公式/这一节；
 * 短视频观点词取「我觉得/我认为/说白了/其实/一定要/千万不要」（任务卡只写"观点词"，此处显式收敛，便于评测复现）。
 */
public final class SceneRuleEngine {

    /** 短视频硬条件：时长 < 5 分钟。 */
    static final int SHORTVIDEO_MAX_SECONDS = 5 * 60;
    /** PASTE 无时长时的折算系数：中文口语约 4 字/秒。 */
    static final double CHARS_PER_SECOND = 4.0;
    /** 高问号密度阈值（每 100 个非空白字符），访谈/播客线索。 */
    static final double QUESTION_DENSITY_HIGH = 2.0;
    /** 短视频「口语化、少设问」的密度上限。 */
    static final double QUESTION_DENSITY_LOW = 0.5;
    /** 访谈/播客降级 generic 的固定置信度（不伪造 1.0）。 */
    static final double INTERVIEW_FALLBACK_CONFIDENCE = 0.70;

    static final String[] MEETING_KEYWORDS = {"议程", "决定", "下次"};
    static final String[] COURSE_KEYWORDS = {"我们来看", "例题", "公式", "这一节"};
    static final String[] SHORTVIDEO_VIEW_WORDS = {"我觉得", "我认为", "说白了", "其实", "一定要", "千万不要"};

    /** 行首说话人标签（支持「说话人1：」「主持人：」「问：」「答：」等常见转写格式）。 */
    private static final Pattern SPEAKER_LABEL = Pattern.compile(
            "(?m)^\\s*(说话人|发言人|主持人|嘉宾|讲师|老师|学生|问|答)[0-9一二三四五六七八九十]*\\s*[:：]");

    /** 显式优先级：仅用于分数完全相同时的确定性选择（课程 → 会议 → 短视频）。 */
    private static final Scene[] TIE_PRIORITY = {Scene.COURSE, Scene.MEETING, Scene.SHORTVIDEO};

    private SceneRuleEngine() {
    }

    /** 规则分类入口：返回最高分场景与置信度；无任何线索时返回 generic 0.0。 */
    public static SceneDecision classify(String text, Integer durationSec) {
        String content = text == null ? "" : text;
        int chars = nonWhitespaceCount(content);
        if (chars == 0) {
            return SceneDecision.generic(0.0, "空文本，无场景线索");
        }
        double durationSecValue = effectiveDuration(durationSec, chars);
        double questionDensity = questionDensity(content, chars);
        Set<String> labels = speakerLabels(content);
        int meetingHits = hits(content, MEETING_KEYWORDS);
        int courseHits = hits(content, COURSE_KEYWORDS);
        int viewHits = hits(content, SHORTVIDEO_VIEW_WORDS);
        boolean multiSpeaker = labels.size() >= 2;
        boolean singleSpeaker = labels.size() == 1;

        double meeting = meetingHits == 0 ? 0.0
                : Math.min(0.95, 0.35 + 0.25 * meetingHits + (multiSpeaker ? 0.10 : 0.0));
        double course = courseHits == 0 ? 0.0
                : Math.min(0.95, 0.40 + 0.25 * courseHits + (singleSpeaker ? 0.10 : 0.0));
        double shortvideo = durationSecValue < SHORTVIDEO_MAX_SECONDS && viewHits > 0
                ? Math.min(0.95, 0.40 + 0.20 * viewHits
                        + (questionDensity < QUESTION_DENSITY_LOW ? 0.10 : 0.0))
                : 0.0;

        double top = Math.max(meeting, Math.max(course, shortvideo));
        if (top < SceneDecision.LLM_FLOOR && questionDensity >= QUESTION_DENSITY_HIGH
                && (!labels.isEmpty() || content.contains("你怎么看"))) {
            return SceneDecision.generic(INTERVIEW_FALLBACK_CONFIDENCE,
                    "问答交替（问号密度 " + oneDecimal(questionDensity) + "/百字），访谈/播客降级 generic");
        }
        if (top <= 0.0) {
            return SceneDecision.generic(0.0, "规则未命中");
        }
        Scene best = pick(meeting, course, shortvideo);
        double bestScore = switch (best) {
            case MEETING -> meeting;
            case COURSE -> course;
            default -> shortvideo;
        };
        return new SceneDecision(best, bestScore,
                reasonOf(best, meetingHits, courseHits, viewHits, multiSpeaker, singleSpeaker,
                        durationSecValue, questionDensity));
    }

    /** 时长：真实时长优先；缺失按字符数折算（只服务短/长判定）。 */
    static double effectiveDuration(Integer durationSec, int chars) {
        if (durationSec != null && durationSec > 0) {
            return durationSec;
        }
        return chars / CHARS_PER_SECOND;
    }

    static int nonWhitespaceCount(String text) {
        int count = 0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            i += Character.charCount(codePoint);
            if (!Character.isWhitespace(codePoint)) {
                count++;
            }
        }
        return count;
    }

    /** 问号密度：每 100 个非空白字符的问号数（全角/半角都算）。 */
    static double questionDensity(String text, int chars) {
        if (chars <= 0) {
            return 0.0;
        }
        int marks = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '?' || c == '？') {
                marks++;
            }
        }
        return marks * 100.0 / chars;
    }

    static Set<String> speakerLabels(String text) {
        Set<String> labels = new LinkedHashSet<>();
        Matcher matcher = SPEAKER_LABEL.matcher(text);
        while (matcher.find()) {
            labels.add(matcher.group(1));
        }
        return labels;
    }

    private static int hits(String text, String[] keywords) {
        int count = 0;
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                count++;
            }
        }
        return count;
    }

    /** 最高分场景；分数相同按 {@link #TIE_PRIORITY} 顺序（确定性，不随机挑）。 */
    private static Scene pick(double meeting, double course, double shortvideo) {
        Scene best = TIE_PRIORITY[0];
        double bestScore = scoreOf(best, meeting, course, shortvideo);
        for (int i = 1; i < TIE_PRIORITY.length; i++) {
            Scene candidate = TIE_PRIORITY[i];
            double score = scoreOf(candidate, meeting, course, shortvideo);
            if (score > bestScore) {
                best = candidate;
                bestScore = score;
            }
        }
        return best;
    }

    private static double scoreOf(Scene scene, double meeting, double course, double shortvideo) {
        return switch (scene) {
            case MEETING -> meeting;
            case COURSE -> course;
            default -> shortvideo;
        };
    }

    private static String reasonOf(Scene scene, int meetingHits, int courseHits, int viewHits,
                                   boolean multiSpeaker, boolean singleSpeaker,
                                   double durationSec, double questionDensity) {
        return switch (scene) {
            case MEETING -> "会议关键词 " + meetingHits + " 个" + (multiSpeaker ? " + 多人线索" : "");
            case COURSE -> "课程关键词 " + courseHits + " 个" + (singleSpeaker ? " + 单人线索" : "");
            default -> "短视频：时长 " + (int) durationSec + "s < " + SHORTVIDEO_MAX_SECONDS
                    + "s，观点词 " + viewHits + " 个，问号密度 " + oneDecimal(questionDensity) + "/百字";
        };
    }

    private static String oneDecimal(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }
}