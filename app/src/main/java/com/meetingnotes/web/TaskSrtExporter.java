package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 字幕（SubRip / .srt）导出：把转写分段（{@code segments}：start/end/text）转成标准字幕。
 *
 * <p>口径（写死，验收逐条对照）：
 * <ul>
 *   <li><b>一条字幕 = 一个转写段</b>，起止时间用该段真实时间，不按字数平均分配；</li>
 *   <li>段内文本超过 {@link #MAX_CUE_CHARS} 字时，**在段内按标点切分**并把段时长按字数比例
 *       分给各条字幕——注意这是<b>段内估算</b>（原转写只到段级时间），文档/前端提示必须写明；</li>
 *   <li>时间格式 {@code HH:MM:SS,mmm}；结束时间不早于开始时间 + 10ms（避免零时长字幕被播放器丢弃）；</li>
 *   <li>空文本段跳过；没有任何可用段 → {@link IllegalArgumentException}（由控制器转 400）；</li>
 *   <li>不写说话人（当前 {@code segments} 只有 start/end/text，没有说话人字段；有数据再加可选前缀）。</li>
 * </ul>
 */
final class TaskSrtExporter {

    /** 单条字幕建议最大字数（超出在段内按标点切分）。 */
    static final int MAX_CUE_CHARS = 20;
    /** 标点集合：按这些字符切句，保留标点（中文标点优先）。 */
    private static final String PUNCT = "。！？；…!?;，,、";

    private TaskSrtExporter() {
    }

    static String export(JsonNode segments) {
        List<Cue> cues = toCues(segments);
        if (cues.isEmpty()) {
            throw new IllegalArgumentException("segments 没有可用文本");
        }
        StringBuilder out = new StringBuilder(cues.size() * 80);
        for (int i = 0; i < cues.size(); i++) {
            Cue cue = cues.get(i);
            out.append(i + 1).append('\n');
            out.append(timecode(cue.start)).append(" --> ").append(timecode(cue.end)).append('\n');
            out.append(cue.text).append('\n');
            if (i < cues.size() - 1) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    /** 把段数组转成字幕条：段内超长文本按标点切成多条，时间按字数比例插值。 */
    static List<Cue> toCues(JsonNode segments) {
        List<Cue> cues = new ArrayList<>();
        if (segments == null || !segments.isArray()) {
            return cues;
        }
        for (JsonNode node : segments) {
            String text = node.path("text").asText("").trim();
            if (text.isEmpty()) {
                continue;
            }
            double start = node.path("start").asDouble(0.0);
            double end = node.path("end").asDouble(start);
            if (end < start) {
                end = start;
            }
            if (end - start < 0.01) {  // 零时长字幕会被部分播放器丢弃
                end = start + 0.01;
            }
            List<String> pieces = splitForCues(text);
            if (pieces.size() == 1) {
                cues.add(new Cue(start, end, pieces.get(0)));
                continue;
            }
            int total = 0;
            for (String piece : pieces) {
                total += piece.length();
            }
            double cursor = start;
            for (int i = 0; i < pieces.size(); i++) {
                String piece = pieces.get(i);
                double span = (end - start) * (piece.length() / (double) total);
                double pieceEnd = (i == pieces.size() - 1) ? end : cursor + span;
                cues.add(new Cue(cursor, pieceEnd, piece));
                cursor = pieceEnd;
            }
        }
        return cues;
    }

    /**
     * 段内文本切分：先按标点切（标点跟在前一句后面），再贪心合并到 {@link #MAX_CUE_CHARS} 以内。
     * 单个分句本身超过上限时，按字数硬切（不切断标点优先于长度，但硬切只在极长分句发生）。
     */
    static List<String> splitForCues(String text) {
        List<String> sentences = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (char ch : text.toCharArray()) {
            current.append(ch);
            if (PUNCT.indexOf(ch) >= 0) {
                sentences.add(current.toString().trim());
                current.setLength(0);
            }
        }
        if (!current.toString().trim().isEmpty()) {
            sentences.add(current.toString().trim());
        }
        sentences.removeIf(String::isEmpty);

        List<String> out = new ArrayList<>();
        StringBuilder merged = new StringBuilder();
        for (String sentence : sentences) {
            for (int offset = 0; offset < sentence.length(); offset += MAX_CUE_CHARS) {
                String part = sentence.substring(offset, Math.min(sentence.length(), offset + MAX_CUE_CHARS));
                if (merged.length() == 0) {
                    merged.append(part);
                } else if (merged.length() + part.length() <= MAX_CUE_CHARS) {
                    merged.append(part);
                } else {
                    out.add(merged.toString());
                    merged.setLength(0);
                    merged.append(part);
                }
            }
        }
        if (merged.length() > 0) {
            out.add(merged.toString());
        }
        if (out.isEmpty() && !text.trim().isEmpty()) {
            out.add(text.trim());
        }
        return out;
    }

    /** {@code HH:MM:SS,mmm}。 */
    static String timecode(double seconds) {
        long millis = Math.max(0L, Math.round(seconds * 1000));
        long hours = millis / 3_600_000;
        millis %= 3_600_000;
        long minutes = millis / 60_000;
        millis %= 60_000;
        long secs = millis / 1000;
        long ms = millis % 1000;
        return String.format("%02d:%02d:%02d,%03d", hours, minutes, secs, ms);
    }

    /** 一条字幕：起止秒 + 文本。 */
    record Cue(double start, double end, String text) {
    }
}
