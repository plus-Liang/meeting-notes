package com.meetingnotes.worker;

import com.meetingnotes.ai.StructuringService;
import com.meetingnotes.ai.TranscriptPunctuator;
import com.meetingnotes.asr.AsrClient;
import com.meetingnotes.scene.SceneRecognitionService;
import com.meetingnotes.task.DeadTaskRecorder;
import com.meetingnotes.task.QueuePublisher;
import com.meetingnotes.webhook.WebhookDeliveryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.s3.S3Client;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3-C1：转写收口时「先场景识别、再结构化」的顺序，以及场景识别异常**不得**让任务失败。
 * 场景服务用 optional 字段注入（与 UsageRecorder 同先例），测试用 ReflectionTestUtils 塞入 mock。
 */
@ExtendWith(MockitoExtension.class)
class TranscriptionWorkerSceneTest {

    private static final long TASK_ID = 7L;
    private static final String TEXT = "主持人：今天的议程有三项。";

    @Mock
    private StringRedisTemplate redis;
    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private S3Client s3;
    @Mock
    private AsrClient asrClient;
    @Mock
    private StructuringService structuringService;
    @Mock
    private TranscriptPunctuator punctuator;
    @Mock
    private WebhookDeliveryService webhookService;
    @Mock
    private PasteTextReader pasteTextReader;
    @Mock
    private MonoWavExtractor monoWavExtractor;
    @Mock
    private QueuePublisher queuePublisher;
    @Mock
    private DeadTaskRecorder deadTaskRecorder;
    @Mock
    private TaskHeartbeat taskHeartbeat;
    @Mock
    private TaskAttempts taskAttempts;
    @Mock
    private SceneRecognitionService sceneRecognition;

    private TranscriptionWorker newWorker() {
        return new TranscriptionWorker(redis, jdbc, s3, asrClient, structuringService, punctuator,
                webhookService, pasteTextReader, monoWavExtractor, queuePublisher, deadTaskRecorder,
                taskHeartbeat, "meetingnotes:task-queue", 2, "meetingnotes", 3,
                new RedisUnavailableReporter(60, 2, java.time.Clock.systemUTC()), taskAttempts,
                new TaskTranscriber(asrClient,
                        new com.meetingnotes.task.AudioSlicer("ffmpeg", "ffprobe", 600)),
                new RetryBackoff(30, 300, 5000));
    }

    @Test
    void sceneRunsAfterTranscriptBeforeStructuring() {
        TranscriptionWorker worker = newWorker();
        ReflectionTestUtils.setField(worker, "sceneRecognition", sceneRecognition);
        when(sceneRecognition.recognize(TASK_ID, TEXT)).thenReturn(true);
        when(structuringService.structure(TASK_ID, TEXT)).thenReturn(true);
        when(punctuator.punctuateAndPersist(TASK_ID, TEXT)).thenReturn(true);

        assertDoesNotThrow(() -> worker.finalizeResult(TASK_ID, TEXT, null));

        InOrder order = inOrder(sceneRecognition, structuringService);
        order.verify(sceneRecognition).recognize(TASK_ID, TEXT);
        order.verify(structuringService).structure(TASK_ID, TEXT);
        verify(jdbc).update(contains("UPDATE task SET status = 'DONE'"), eq(TASK_ID));
    }

    @Test
    void sceneFailureIsLoggedAndTaskStillDone() {
        TranscriptionWorker worker = newWorker();
        ReflectionTestUtils.setField(worker, "sceneRecognition", sceneRecognition);
        when(sceneRecognition.recognize(TASK_ID, TEXT)).thenThrow(new RuntimeException("分类超时"));
        when(structuringService.structure(TASK_ID, TEXT)).thenReturn(true);
        when(punctuator.punctuateAndPersist(TASK_ID, TEXT)).thenReturn(true);

        worker.finalizeResult(TASK_ID, TEXT, null);

        verify(jdbc).update(contains("UPDATE task SET status = 'DONE'"), eq(TASK_ID));
        verify(webhookService).onTerminal(TASK_ID, "DONE");
    }

    @Test
    void missingSceneServiceSkipsRecognitionWithoutFailing() {
        TranscriptionWorker worker = newWorker();
        when(structuringService.structure(TASK_ID, TEXT)).thenReturn(true);

        worker.finalizeResult(TASK_ID, TEXT, null);

        verify(sceneRecognition, never()).recognize(anyLong(), anyString());
        verify(jdbc).update(contains("UPDATE task SET status = 'DONE'"), eq(TASK_ID));
    }
}