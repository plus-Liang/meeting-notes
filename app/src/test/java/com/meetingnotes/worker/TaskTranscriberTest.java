package com.meetingnotes.worker;

import com.meetingnotes.asr.AsrClient;
import com.meetingnotes.task.AudioSlicer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** T4.99/C5/C9：转写步骤独立组件——语言透传 + ASR_ERROR 人话脱敏（cause 保留）。
 *  T4.115/C3：多片转写——单片段走原 transcribe（行为不变）、多片 offset 叠加 + "\n" 连接 + 片失败 ASR_ERROR。 */
@ExtendWith(MockitoExtension.class)
class TaskTranscriberTest {

    @Mock
    private AsrClient asrClient;
    @Mock
    private AudioSlicer audioSlicer;

    @Test
    void languagePassesThroughToAsrClientAndEmptyBecomesNull() throws Exception {
        Path wav = Path.of("/tmp/x.wav");
        when(asrClient.transcribe(wav, null)).thenReturn(
                new AsrClient.Transcription("文本", List.of(), null));
        when(asrClient.transcribe(wav, "en")).thenReturn(
                new AsrClient.Transcription("hello", List.of(), "en"));

        assertEquals("文本", new TaskTranscriber(asrClient, audioSlicer).transcribe(null, wav).text(), "null 透传");
        assertEquals("hello", new TaskTranscriber(asrClient, audioSlicer).transcribe("en", wav).text(), "显式码透传");

        new TaskTranscriber(asrClient, audioSlicer).transcribe("", wav); /* COALESCE 占位 '' → null（不加字段） */
        verify(asrClient).transcribe(eq(wav), eq("en"));
        verify(asrClient, org.mockito.Mockito.times(2)).transcribe(eq(wav), eq((String) null)); /* null 与 '' 各一次 */
    }

    @Test
    void asrFailureBecomesSanitizedAsrErrorWithCauseKept() throws Exception {
        Path wav = Path.of("/tmp/x.wav");
        when(asrClient.transcribe(any(Path.class), eq("en")))
                .thenThrow(new RuntimeException("Connection refused: http://asr:8000/v1/audio/transcriptions"));

        ProcessingException e = assertThrows(ProcessingException.class,
                () -> new TaskTranscriber(asrClient, audioSlicer).transcribe("en", wav));

        assertEquals("ASR_ERROR", e.code, "稳定错误码不变（页面/台账依赖）");
        assertEquals("语音识别服务调用失败，请检查 ASR 服务是否正常（详见服务端日志）", e.getMessage(), "人话逐字（Lead A6）");
        assertFalse(e.getMessage().contains("http"), "不得含内部地址");
        assertFalse(e.getMessage().contains("asr:8000"), "不得含容器名/端口");
        assertFalse(e.getMessage().contains("Exception"), "不得含异常类名");
        assertNotEquals(e.getMessage(), e.getCause().getMessage(), "原文只进 cause（服务端日志），不进用户可见文案");
        assertNotNull(e.getCause(), "cause 必须保留（log.error 输出完整堆栈）");
        assertEquals("Connection refused: http://asr:8000/v1/audio/transcriptions", e.getCause().getMessage());
        assertTrue(new TaskTranscriber(asrClient, audioSlicer) instanceof TaskTranscriber);
    }

    /* ---- T4.115/C3：多片转写 ---- */

    private static AudioSlicer.Slice slice(Path f, double off, double len) {
        return new AudioSlicer.Slice(f, off, len);
    }

    /** 单片段（slicer 返 1 片）→ 直接走原 transcribe(language, wav)：ASR 只调一次且参数就是原 wav（A 场景逐字回归锚）。 */
    @Test
    void singleSliceGoesThroughLegacyTranscribeWithOriginalWav() throws Exception {
        Path wav = Path.of("/tmp/x.wav");
        when(audioSlicer.slice(eq(wav), any(Path.class), anyInt(), anyInt()))
                .thenReturn(List.of(slice(wav, 0.0, 30.0)));
        when(asrClient.transcribe(wav, null)).thenReturn(new AsrClient.Transcription("全文", List.of(), null));

        TaskTranscriber.Result r = new TaskTranscriber(asrClient, audioSlicer)
                .transcribeAll(null, wav, Path.of("/tmp/w"), 1800, 60, (d, t) -> { });

        assertEquals("全文", r.text());
        verify(asrClient, org.mockito.Mockito.times(1)).transcribe(any(Path.class), any());
    }

    /** 多片段：segments offset 平移叠加 + 各片文本非空者 "\n" 连接 + onSliceDone 逐片回调（done,total）。 */
    @Test
    void multiSliceShiftsSegmentsJoinsTextAndReportsProgress() throws Exception {
        Path wav = Path.of("/tmp/x.wav");
        Path s0 = Path.of("/tmp/w/slice-000.wav"), s1 = Path.of("/tmp/w/slice-001.wav");
        when(audioSlicer.slice(eq(wav), any(Path.class), anyInt(), anyInt()))
                .thenReturn(List.of(slice(s0, 0.0, 1800.0), slice(s1, 1795.5, 1805.0)));
        when(asrClient.transcribe(eq(s0), eq("en"))).thenReturn(new AsrClient.Transcription("第一片",
                List.of(new com.meetingnotes.asr.AsrResponseParser.Segment(1.0, 2.0, "a"),
                        new com.meetingnotes.asr.AsrResponseParser.Segment(3.0, 4.0, "b")), "en"));
        when(asrClient.transcribe(eq(s1), eq("en"))).thenReturn(new AsrClient.Transcription("第二片",
                List.of(new com.meetingnotes.asr.AsrResponseParser.Segment(0.5, 1.5, "c")), "en"));
        List<int[]> calls = new java.util.ArrayList<>();

        TaskTranscriber.Result r = new TaskTranscriber(asrClient, audioSlicer)
                .transcribeAll("en", wav, Path.of("/tmp/w"), 1800, 60, (d, t) -> calls.add(new int[] { d, t }));

        assertEquals("第一片\n第二片", r.text(), "非空文本用 \\n 连接");
        assertEquals(3, r.segments().size());
        assertEquals(1795.5 + 0.5, r.segments().get(2).start(), 1e-9, "第 2 片 segment start + offset 平移");
        assertEquals(2, calls.size());
        assertEquals(1, calls.get(0)[0]); assertEquals(2, calls.get(0)[1]);
        assertEquals(2, calls.get(1)[0]); assertEquals(2, calls.get(1)[1]);
    }

    /** 第 2 片抛异常 → ASR_ERROR（人话脱敏与单片路径同一句），第 1 片已回调过仍不算成功。 */
    @Test
    void secondSliceFailureBecomesSanitizedAsrError() throws Exception {
        Path wav = Path.of("/tmp/x.wav");
        Path s0 = Path.of("/tmp/w/slice-000.wav"), s1 = Path.of("/tmp/w/slice-001.wav");
        when(audioSlicer.slice(eq(wav), any(Path.class), anyInt(), anyInt()))
                .thenReturn(List.of(slice(s0, 0.0, 1800.0), slice(s1, 1800.0, 900.0)));
        when(asrClient.transcribe(eq(s0), eq((String) null)))
                .thenReturn(new AsrClient.Transcription("第一片", List.of(), null));
        when(asrClient.transcribe(eq(s1), eq((String) null)))
                .thenThrow(new RuntimeException("asr:8000 timeout"));

        ProcessingException e = assertThrows(ProcessingException.class, () -> new TaskTranscriber(asrClient, audioSlicer)
                .transcribeAll(null, wav, Path.of("/tmp/w"), 1800, 60, (d, t) -> { }));

        assertEquals("ASR_ERROR", e.code);
        assertEquals(TaskTranscriber.ASR_FAILURE_MESSAGE, e.getMessage(), "与单片路径同一句人话");
        assertNotNull(e.getCause());
    }
}
