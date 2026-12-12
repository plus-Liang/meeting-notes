package com.meetingnotes.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P6-S2A：PASTE 转写 → 带说话人的结构化段（纯函数、纯 Java，不读库、不调模型、不落库）。
 *
 * <p>为什么需要：音频任务的 {@code task_result.segments} 有句子级 start/end；PASTE 任务没有时间轴，
 * segments 恒 null，B 只能拿到空 snippets，无法引用"哪句话、谁说的"。本类只把**已读到内存的 transcript**
 * 按行派生 speaker/text/line，**不写回 task_result**；PASTE 无时间戳，所以输出**没有时间字段**（上层响应里
 * start/end 为 null，绝不编时间）。
 *
 * <p>切分口径（卡面写死）：
 * <ul>
 *   <li>按换行切段、过滤空行；{@code line} 是原文 1-based 行号（跳过的空行仍占行号）；</li>
 *   <li>行首尾空白先剥离再匹配（缩进/粘贴带的尾随空格不应让说话人识别失效）；</li>
 *   <li>行匹配 {@code ^([\u4e00-\u9fa5A-Za-z]{2,4})\s*[：:]\s*(.+)$} → speaker=冒号前前缀、text=冒号后正文；</li>
 *   <li>不匹配 → speaker=null、text=整行（不猜说话人）；</li>
 *   <li>最多 {@value #MAX_SEGMENTS} 段、每段最多 {@value #MAX_TEXT_CHARS} 字（超出截断并置 {@code truncated}）。</li>
 * </ul>
 */
public final class TranscriptSegmenter {

    /** 段数上限（响应体积护栏；超出部分不再返回，不报错）。 */
    public static final int MAX_SEGMENTS = 400;
    /** 单段字符上限（一条粘贴行超长时截断并标记，防灌爆响应）。 */
    public static final int MAX_TEXT_CHARS = 4000;

    /** 说话人前缀：2–4 个汉字/英文字母 + 中英文冒号 + 非空正文。 */
    private static final Pattern SPEAKER_PREFIX =
            Pattern.compile("^([\\u4e00-\\u9fa5A-Za-z]{2,4})\\s*[：:]\\s*(.+)$");

    private TranscriptSegmenter() {
    }

    /**
     * 结构化片段：{@code text} 正文、{@code speaker} 说话人（识别不到为 null）、
     * {@code line} 原文 1-based 行号、{@code truncated} 是否因超长被截断。**没有时间字段**（PASTE 无时间戳）。
     */
    public record Segment(String text, String speaker, int line, boolean truncated) {
    }

    /** null/空白 → 空列表；任何输入都不抛（坏数据只是少几段，不 500）。 */
    public static List<Segment> segment(String transcript) {
        if (transcript == null || transcript.isBlank()) {
            return List.of();
        }
        String[] lines = transcript.split("\\R", -1);
        List<Segment> out = new ArrayList<>();
        for (int i = 0; i < lines.length && out.size() < MAX_SEGMENTS; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) {
                continue;
            }
            String speaker = null;
            String text = line;
            Matcher matcher = SPEAKER_PREFIX.matcher(line);
            if (matcher.matches()) {
                speaker = matcher.group(1);
                text = matcher.group(2);
            }
            boolean truncated = text.length() > MAX_TEXT_CHARS;
            if (truncated) {
                text = text.substring(0, MAX_TEXT_CHARS);
            }
            out.add(new Segment(text, speaker, i + 1, truncated));
        }
        return List.copyOf(out);
    }
}