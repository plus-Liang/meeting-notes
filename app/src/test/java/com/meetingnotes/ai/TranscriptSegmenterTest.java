package com.meetingnotes.ai;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6-S2A：PASTE 转写 → 带说话人行级片段的纯函数测试（无 DB/无网络）。
 *
 * <p>覆盖卡面判据：说话人前缀、无前缀行不猜、空 transcript、空行过滤但行号保真、
 * 超长截断标记、400 段上限，以及"输出里没有时间字段"（PASTE 不编时间）。
 */
class TranscriptSegmenterTest {

    @Test
    void speakerPrefixedLinesBecomeSegmentsWithSpeakerLineAndText() {
        List<TranscriptSegmenter.Segment> segments =
                TranscriptSegmenter.segment("张三：预算要冻结到年底\n李四: 延迟因为供应商");

        assertEquals(2, segments.size());
        assertEquals(new TranscriptSegmenter.Segment("预算要冻结到年底", "张三", 1, false), segments.get(0));
        assertEquals(new TranscriptSegmenter.Segment("延迟因为供应商", "李四", 2, false), segments.get(1));
    }

    @Test
    void lineWithoutSpeakerPrefixKeepsWholeLineAndNullSpeaker() {
        List<TranscriptSegmenter.Segment> segments = TranscriptSegmenter.segment("这是一段没有说话人的正文");

        assertEquals(1, segments.size());
        assertNull(segments.get(0).speaker(), "识别不到说话人必须为 null，不许猜");
        assertEquals("这是一段没有说话人的正文", segments.get(0).text());
        assertEquals(1, segments.get(0).line());
    }

    @Test
    void colonWithoutBodyIsNotASpeakerLine() {
        List<TranscriptSegmenter.Segment> segments = TranscriptSegmenter.segment("张三：");

        assertEquals(1, segments.size());
        assertNull(segments.get(0).speaker(), "冒号后无正文不算说话人行");
        assertEquals("张三：", segments.get(0).text());
    }

    @Test
    void emptyTranscriptGivesEmptyList() {
        assertTrue(TranscriptSegmenter.segment(null).isEmpty());
        assertTrue(TranscriptSegmenter.segment("").isEmpty());
        assertTrue(TranscriptSegmenter.segment("   \n\t\n  ").isEmpty());
    }

    @Test
    void blankLinesAreSkippedButOriginalLineNumbersArePreserved() {
        String transcript = "\n张三：第一句\r\n\r\n  李四：第二句  \n";
        List<TranscriptSegmenter.Segment> segments = TranscriptSegmenter.segment(transcript);

        assertEquals(2, segments.size());
        assertEquals(2, segments.get(0).line());
        assertEquals("第一句", segments.get(0).text());
        assertEquals(4, segments.get(1).line());
        assertEquals("李四", segments.get(1).speaker(), "行首缩进不影响说话人识别");
        assertEquals("第二句", segments.get(1).text(), "行尾空白被剥离");
    }

    @Test
    void overlongLineIsTruncatedAndFlagged() {
        String longLine = "长".repeat(TranscriptSegmenter.MAX_TEXT_CHARS + 5);
        List<TranscriptSegmenter.Segment> segments = TranscriptSegmenter.segment("张三：" + longLine);

        assertEquals(1, segments.size());
        assertEquals(TranscriptSegmenter.MAX_TEXT_CHARS, segments.get(0).text().length());
        assertTrue(segments.get(0).truncated());
        assertEquals("张三", segments.get(0).speaker());
    }

    @Test
    void normalLinesAreNotMarkedTruncated() {
        assertFalse(TranscriptSegmenter.segment("张三：短句").get(0).truncated());
    }

    @Test
    void atMostFourHundredSegments() {
        String transcript = String.join("\n",
                IntStream.rangeClosed(1, TranscriptSegmenter.MAX_SEGMENTS + 20)
                        .mapToObj(i -> "第" + i + "行内容")
                        .toList());

        List<TranscriptSegmenter.Segment> segments = TranscriptSegmenter.segment(transcript);

        assertEquals(TranscriptSegmenter.MAX_SEGMENTS, segments.size());
        assertEquals(TranscriptSegmenter.MAX_SEGMENTS, segments.get(segments.size() - 1).line());
    }

    @Test
    void outputHasNoTimeFields() {
        List<String> fields = Arrays.stream(TranscriptSegmenter.Segment.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName)
                .toList();

        assertEquals(List.of("text", "speaker", "line", "truncated"), fields,
                "PASTE 没有时间戳：段记录里不得出现 start/end/time 字段");
    }
}