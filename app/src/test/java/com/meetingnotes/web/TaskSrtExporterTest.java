package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D-399：字幕（srt）导出口径——时间码格式、段内切分与时间插值、无段/空文本的处理。
 */
class TaskSrtExporterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode segments(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    @Test
    void timecodeUsesSubRipFormat() {
        assertEquals("00:00:00,000", TaskSrtExporter.timecode(0));
        assertEquals("00:00:03,120", TaskSrtExporter.timecode(3.12));
        assertEquals("01:02:03,456", TaskSrtExporter.timecode(3723.456));
        // 负数按 0 处理，不产生 "-00:00:01"
        assertEquals("00:00:00,000", TaskSrtExporter.timecode(-1));
    }

    @Test
    void oneSegmentBecomesOneCueWithRealTimestamps() throws Exception {
        JsonNode segs = segments("""
                [{"start": 3.2, "end": 7.5, "text": "今天讨论停车问题。"},
                 {"start": 7.5, "end": 11.0, "text": "外来车辆不能过夜。"}]
                """);

        String srt = TaskSrtExporter.export(segs);

        assertTrue(srt.startsWith("1\n00:00:03,200 --> 00:00:07,500\n今天讨论停车问题。\n"), srt);
        assertTrue(srt.contains("2\n00:00:07,500 --> 00:00:11,000\n外来车辆不能过夜。\n"), srt);
        // 段与段之间空一行，便于播放器解析
        assertTrue(srt.contains("。\n\n2\n"), srt);
    }

    @Test
    void longSegmentIsSplitInsideItsOwnTimeRange() throws Exception {
        JsonNode segs = segments("""
                [{"start": 10.0, "end": 20.0,
                  "text": "第一件事是把小区车辆统一登记，第二件事是外来车辆不允许在小区过夜，第三件事是车位早来早停。"}]
                """);

        List<TaskSrtExporter.Cue> cues = TaskSrtExporter.toCues(segs);

        assertTrue(cues.size() > 1, "超长段应被切成多条字幕");
        for (TaskSrtExporter.Cue cue : cues) {
            assertTrue(cue.text().length() <= TaskSrtExporter.MAX_CUE_CHARS + 1,
                    "单条字幕不应超长：" + cue.text());
            assertTrue(cue.start() >= 10.0 - 1e-6 && cue.end() <= 20.0 + 1e-6,
                    "段内切分的时间必须落在原段区间内");
        }
        // 首条从原段起点开始，末条到原段终点结束，且相邻不重叠
        assertEquals(10.0, cues.get(0).start(), 1e-6);
        assertEquals(20.0, cues.get(cues.size() - 1).end(), 1e-6);
        for (int i = 1; i < cues.size(); i++) {
            assertEquals(cues.get(i - 1).end(), cues.get(i).start(), 1e-6);
        }
    }

    @Test
    void emptyTextSegmentsAreSkippedAndNumberingStaysContiguous() throws Exception {
        JsonNode segs = segments("""
                [{"start": 1.0, "end": 2.0, "text": "  "},
                 {"start": 2.0, "end": 3.5, "text": "有内容的一句。"},
                 {"start": 3.5, "end": 4.0, "text": ""}]
                """);

        String srt = TaskSrtExporter.export(segs);

        assertTrue(srt.startsWith("1\n00:00:02,000 --> 00:00:03,500\n有内容的一句。\n"), srt);
        assertFalse(srt.contains("\n2\n"), "空文本段不应产生第 2 条");
    }

    @Test
    void noSegmentsIsAnError() {
        assertThrows(IllegalArgumentException.class, () -> TaskSrtExporter.export(null));
        assertThrows(IllegalArgumentException.class, () -> TaskSrtExporter.export(MAPPER.createArrayNode()));
    }

    @Test
    void zeroLengthSegmentGetsMinimumDuration() throws Exception {
        JsonNode segs = segments("""
                [{"start": 5.0, "end": 5.0, "text": "嗯。"}]
                """);

        List<TaskSrtExporter.Cue> cues = TaskSrtExporter.toCues(segs);

        assertEquals(1, cues.size());
        assertTrue(cues.get(0).end() > cues.get(0).start(), "零时长字幕要补最小间隔");
    }

    @Test
    void splitterKeepsPunctuationAndRespectsLimit() {
        // 短句（合计 ≤ 上限）不切：一条字幕更自然
        assertEquals(List.of("甲乙丙丁，戊己庚辛。壬癸。"),
                TaskSrtExporter.splitForCues("甲乙丙丁，戊己庚辛。壬癸。"));

        // 长句按标点切成多条，每条不超上限，标点保留
        String longText = "第一件事是把小区车辆统一登记，第二件事是外来车辆不允许在小区过夜，第三件事是车位早来早停。";
        List<String> pieces = TaskSrtExporter.splitForCues(longText);
        assertTrue(pieces.size() >= 2, pieces.toString());
        for (String piece : pieces) {
            assertTrue(piece.length() <= TaskSrtExporter.MAX_CUE_CHARS, piece);
        }
        assertEquals(longText, String.join("", pieces), "切分不丢字、不重字");
        assertTrue(String.join("", pieces).contains("。"), "标点应保留在字幕文本里");
    }
}
