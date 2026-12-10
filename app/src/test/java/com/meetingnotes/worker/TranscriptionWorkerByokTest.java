package com.meetingnotes.worker;

import com.meetingnotes.key.ByokUnavailableException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.s3.S3Client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P4-C3b：用户 Key 不可用是**任务级失败**——错误码固定 {@code BYOK_UNAVAILABLE}、reason 为固定文案
 * （不含 Key/cipher/include 内部地址），走既有重试/死信语义；失败时绝不置 DONE、不跑标点、不写计量。
 */
@ExtendWith(MockitoExtension.class)
class TranscriptionWorkerByokTest {

    @Mock
    private StringRedisTemplate redis;
    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private S3Client s3;
    @Mock
    private com.meetingnotes.asr.AsrClient asrClient;
    @Mock
    private com.meetingnotes.ai.StructuringService structuringService;
    @Mock
    private com.meetingnotes.ai.TranscriptPunctuator punctuator;
    @Mock
    private PasteTextReader pasteTextReader;
    @Mock
    private MonoWavExtractor monoWavExtractor;
    @Mock
    private com.meetingnotes.webhook.WebhookDeliveryService webhookService;
    @Mock
    private com.meetingnotes.task.QueuePublisher queuePublisher;
    @Mock
    private com.meetingnotes.task.DeadTaskRecorder deadTaskRecorder;
    @Mock
    private TaskHeartbeat taskHeartbeat;
    @Mock
    private TaskAttempts taskAttempts;

    private TranscriptionWorker newWorker() {
        return new TranscriptionWorker(redis, jdbc, s3, asrClient,
                structuringService, punctuator, webhookService, pasteTextReader, monoWavExtractor,
                queuePublisher, deadTaskRecorder, taskHeartbeat, "meetingnotes:task-queue", 10, "meetingnotes", 3,
                new RedisUnavailableReporter(60, 2, java.time.Clock.systemUTC()), taskAttempts,
                new com.meetingnotes.worker.TaskTranscriber(asrClient,
                        new com.meetingnotes.task.AudioSlicer("ffmpeg", "ffprobe", 600)),
                new RetryBackoff(30, 300, 5000));
    }

    /** 重试未耗尽：RETRYING + error_code=BYOK_UNAVAILABLE（既有退避语义不变）。 */
    @Test
    void byokFailureUnderRetryLimitMarksRetryingWithByokCode() {
        TranscriptionWorker worker = newWorker();
        when(taskAttempts.read(140L)).thenReturn(1);

        ReflectionTestUtils.invokeMethod(worker, "markFailure", 140L, new ByokUnavailableException());

        verify(jdbc).update(contains("'RETRYING'"), eq("BYOK_UNAVAILABLE"), ArgumentMatchers.any(), eq(140L));
        verify(queuePublisher, never()).tryPublishToTail(anyLong());
    }

    /** 重试耗尽：DEAD + dead_letter，reason 是固定文案（不含 Key/异常类名/内部地址）。 */
    @Test
    void byokFailureExhaustedMarksDeadWithFixedReason() {
        TranscriptionWorker worker = newWorker();
        when(taskAttempts.read(141L)).thenReturn(3);

        ReflectionTestUtils.invokeMethod(worker, "markFailure", 141L, new ByokUnavailableException());

        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        verify(deadTaskRecorder).markDead(eq(141L), eq("BYOK_UNAVAILABLE"), reason.capture());
        assertEquals(ByokUnavailableException.MESSAGE, reason.getValue(), "reason 必须是固定文案");
        assertFalse(reason.getValue().contains("sk-"), "不得回显 Key 前缀");
        assertFalse(reason.getValue().contains("http"), "不得含内部地址");
        assertFalse(reason.getValue().contains("Exception"), "不得含异常类名");
    }

    /** 收口：结构化抛 BYOK 失败 → 原样上抛（交 markFailure），不置 DONE、不跑标点、不写计量。 */
    @Test
    void finalizeResultPropagatesByokFailureWithoutMarkingDone() {
        TranscriptionWorker worker = newWorker();
        when(structuringService.structure(anyLong(), anyString()))
                .thenThrow(new ByokUnavailableException());

        assertThrows(ByokUnavailableException.class, () -> worker.finalizeResult(142L, "会议内容", null));

        verify(jdbc).update(contains("INSERT INTO task_result"), eq(142L), eq("会议内容"), ArgumentMatchers.isNull());
        verify(jdbc, never()).update(contains("'DONE'"), eq(142L));
        verifyNoInteractions(punctuator);
    }
}
