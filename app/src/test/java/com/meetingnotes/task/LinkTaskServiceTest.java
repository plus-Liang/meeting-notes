package com.meetingnotes.task;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.TaskCreatedResponse;
import com.meetingnotes.fetch.MediaFetcher;
import com.meetingnotes.upload.AudioDurationProbe;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * T4.32a：链接导入管线单测——fetch（stub）→ magic → 时长 → 幂等（ON CONFLICT，冲突不耗配额）→
 * 配额 → MinIO → 入队，与上传管线同序（卡：复用现有上传管线）；source_type='LINK'；
 * 安全违规/非媒体/空 url 在管线早期短路且无副作用。
 */
@ExtendWith(MockitoExtension.class)
class LinkTaskServiceTest {

    private static final byte[] WAV = ByteBuffer.allocate(44)
            .put((byte) 'R').put((byte) 'I').put((byte) 'F').put((byte) 'F')
            .putInt(36).put((byte) 'W').put((byte) 'A').put((byte) 'V').put((byte) 'E')
            .array();

    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private S3Client s3;
    @Mock
    private AudioDurationProbe probe;
    @Mock
    private QuotaService quotaService;
    @Mock
    private QueuePublisher queuePublisher;
    @Mock
    private TaskRequeueSupport taskRequeueSupport;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private MediaFetcher fetcher;
    @Mock
    private com.meetingnotes.fetch.ProcessMediaFetcher byofFetcher;

    private LinkTaskService newService() {
        return new LinkTaskService(jdbc, s3, probe, quotaService, queuePublisher, taskRequeueSupport,
                transactionTemplate, fetcher, byofFetcher, 3600L, "meetingnotes",
                new com.meetingnotes.storage.StorageGuard(2048, 256)); // T4.92：默认探测目录恒放行
    }

    @SuppressWarnings("unchecked")
    private void txExecutesCallback() {
        when(transactionTemplate.execute(any())).thenAnswer(inv ->
                ((TransactionCallback<Long>) inv.getArgument(0)).doInTransaction(null));
    }

    /** stub 抓取器：把指定字节写到目标临时文件（模拟成功下载）。 */
    private void fetcherWrites(byte[] data) {
        doAnswer(inv -> {
            Files.write((Path) inv.getArgument(1), data);
            return new MediaFetcher.FetchResult("audio/wav", data.length);
        }).when(fetcher).fetch(anyString(), any(Path.class));
    }

    @SuppressWarnings("unchecked")
    private void stubInsertInserts(long newId) {
        when(jdbc.query(contains("INSERT INTO task"), ArgumentMatchers.<ResultSetExtractor<Long>>any(),
                eq(1L), anyString(), anyLong(), anyLong(), any(), org.mockito.ArgumentMatchers.isNull()) /* T4.99：language */).thenReturn(newId);
    }

    @SuppressWarnings("unchecked")
    private void stubConflict() {
        when(jdbc.query(contains("INSERT INTO task"), ArgumentMatchers.<ResultSetExtractor<Long>>any(),
                eq(1L), anyString(), anyLong(), anyLong(), any(), org.mockito.ArgumentMatchers.isNull()) /* T4.99：language */).thenReturn(null);
    }

    @SuppressWarnings("unchecked")
    private void stubExisting(LinkTaskService.ExistingTask existing) {
        when(jdbc.query(contains("FROM task WHERE content_hash"),
                ArgumentMatchers.<ResultSetExtractor<LinkTaskService.ExistingTask>>any(),
                any(), any())).thenReturn(existing);
    }


    @org.junit.jupiter.api.BeforeEach
    void setUpUserContextT437a() {
        com.meetingnotes.common.UserContext.set(1L);
    }

    @org.junit.jupiter.api.AfterEach
    void clearUserContextT437a() {
        com.meetingnotes.common.UserContext.clear();
    }

    @Test
    void linkCreatesTaskStoresObjectAndEnqueues() throws Exception {
        fetcherWrites(WAV);
        txExecutesCallback();
        stubInsertInserts(9L);
        when(probe.durationSeconds(any(Path.class))).thenReturn(2.0);

        TaskCreatedResponse resp = newService().createLink("http://example.com/a/sample.wav", false);

        assertEquals(9L, resp.taskId());
        assertEquals("PENDING", resp.status());
        assertEquals(2L, resp.durationSec());
        assertEquals(WAV.length, resp.sizeBytes());
        assertEquals(false, resp.reused());
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sql.capture(), ArgumentMatchers.<ResultSetExtractor<Long>>any(),
                eq(1L), anyString(), anyLong(), anyLong(), any(), org.mockito.ArgumentMatchers.isNull()) /* T4.99：language */;
        assertTrue(sql.getValue().contains("'LINK'"), "source_type 用卡面逐字的 LINK（V1 无 CHECK 约束）");
        assertTrue(sql.getValue().contains("ON CONFLICT (user_id, content_hash) DO NOTHING"), "幂等靠唯一约束裁决");
        verify(quotaService).consume(1L, 1, 2L, 0L, null);
        ArgumentCaptor<PutObjectRequest> put = ArgumentCaptor.forClass(PutObjectRequest.class);
        verify(s3).putObject(put.capture(), any(RequestBody.class));
        assertTrue(put.getValue().key().endsWith("/sample.wav"), "对象 key 取 URL 文件名：" + put.getValue().key());
        verify(jdbc).update(contains("source_uri"), contains("s3://meetingnotes/tasks/9/sample.wav"), eq(9L));
        verify(jdbc).update(contains("INSERT INTO task_result"), eq(9L), eq("content")); /* P6：直链默认内容总结 */
        verify(queuePublisher).publish(9L);
    }

    /** T4.52 B1：Redis 不可用时建链接任务必须 503（不得假成功 201）。 */
    @Test
    void linkCreateFails503WhenQueueDown() throws Exception {
        fetcherWrites(WAV);
        txExecutesCallback();
        stubInsertInserts(9L);
        when(probe.durationSeconds(any(Path.class))).thenReturn(2.0);
        doThrow(new ApiException(503, "QUEUE_UNAVAILABLE", "队列暂不可用，请稍后重试"))
                .when(queuePublisher).publish(9L);

        ApiException e = assertThrows(ApiException.class,
                () -> newService().createLink("http://example.com/a/sample.wav", false));

        assertEquals(503, e.getStatus());
        assertEquals("QUEUE_UNAVAILABLE", e.getCode());
    }

    /** T4.52 B1：幂等命中 PENDING 必须重新入队（重提即自愈），返回语义 reused=true/PENDING 不变。 */
    @Test
    void linkIdempotentHitPendingRequeuesT452() throws Exception {
        fetcherWrites(WAV);
        txExecutesCallback();
        stubConflict();
        stubExisting(new LinkTaskService.ExistingTask(9L, "PENDING", false));
        when(probe.durationSeconds(any(Path.class))).thenReturn(2.0);

        TaskCreatedResponse resp = newService().createLink("http://example.com/a/sample.wav", false);

        assertEquals(9L, resp.taskId());
        assertEquals("PENDING", resp.status());
        assertTrue(resp.reused());
        verify(taskRequeueSupport).publishPending(eq(9L), ArgumentMatchers.contains("重提命中 PENDING"));
        verify(quotaService, never()).consume(anyLong(), anyInt(), anyLong(), anyLong(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void blankOrNullUrlRejectedBeforeAnySideEffect() {
        LinkTaskService service = newService();
        ApiException blank = assertThrows(ApiException.class, () -> service.createLink("   ", false));
        assertEquals(400, blank.getStatus());
        assertEquals("INVALID_PARAM", blank.getCode());
        ApiException nullUrl = assertThrows(ApiException.class, () -> service.createLink(null, false));
        assertEquals(400, nullUrl.getStatus());
        verify(fetcher, never()).fetch(anyString(), any(Path.class));
        verify(jdbc, never()).query(anyString(), ArgumentMatchers.<ResultSetExtractor<Object>>any());
    }

    @Test
    void fetcherSecurityRejectionPropagatesWithoutSideEffects() {
        doAnswer(inv -> {
            throw new ApiException(400, "URL_BLOCKED", "目标地址指向被保护网段");
        }).when(fetcher).fetch(anyString(), any(Path.class));
        ApiException e = assertThrows(ApiException.class, () -> newService().createLink("http://127.0.0.1/x.wav", false));
        assertEquals(400, e.getStatus());
        assertEquals("URL_BLOCKED", e.getCode());
        verify(jdbc, never()).query(anyString(), ArgumentMatchers.<ResultSetExtractor<Object>>any());
        verify(quotaService, never()).consume(anyLong(), anyInt(), anyLong(), anyLong(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void nonMediaBytesRejectedAsInvalidMedia() {
        fetcherWrites("plain text, not media".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ApiException e = assertThrows(ApiException.class, () -> newService().createLink("http://example.com/a/x.bin", false));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_MEDIA", e.getCode());
        verify(quotaService, never()).consume(anyLong(), anyInt(), anyLong(), anyLong(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void overlongDurationRejected() {
        fetcherWrites(WAV);
        when(probe.durationSeconds(any(Path.class))).thenReturn(7200.0);
        ApiException e = assertThrows(ApiException.class, () -> newService().createLink("http://example.com/a/x.wav", false));
        assertEquals(400, e.getStatus());
        assertEquals("DURATION_EXCEEDED", e.getCode());
        /* T4.116/S8：与 TaskService 同一措辞（分钟数 (3600+59)/60=60），保证两处不漂 */
        assertTrue(e.getMessage().contains("当前上限 " + ((3600L + 59) / 60) + " 分钟"), "实际：" + e.getMessage());
        assertTrue(e.getMessage().contains("可用环境变量 TASK_MAX_DURATION_SEC 调整"), "实际：" + e.getMessage());
        assertFalse(e.getMessage().contains("120" + " 分钟"), "旧文案必须消失，实际：" + e.getMessage());
        verify(quotaService, never()).consume(anyLong(), anyInt(), anyLong(), anyLong(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void idempotentHitReturnsExistingStatusAndConsumesNoQuota() {
        fetcherWrites(WAV);
        txExecutesCallback();
        stubConflict();
        stubExisting(new LinkTaskService.ExistingTask(9L, "DONE", false));
        when(probe.durationSeconds(any(Path.class))).thenReturn(2.0);

        TaskCreatedResponse resp = newService().createLink("http://example.com/a/sample.wav", false);

        assertEquals(9L, resp.taskId());
        assertEquals("DONE", resp.status());
        assertTrue(resp.reused());
        verify(quotaService, never()).consume(anyLong(), anyInt(), anyLong(), anyLong(), org.mockito.ArgumentMatchers.any());
        verify(queuePublisher, never()).publish(anyLong());
    }

    /** T4.32b：use_byof=true 且未配置 FETCHER_CMD → 400 FETCHER_UNAVAILABLE（新码，码表只增）。 */
    @Test
    void byofRequestedButUnconfiguredRejectedWithFetcherUnavailable() {
        when(byofFetcher.isConfigured()).thenReturn(false);
        ApiException e = assertThrows(ApiException.class,
                () -> newService().createLink("http://example.com/some/page", true));
        assertEquals(400, e.getStatus());
        assertEquals("FETCHER_UNAVAILABLE", e.getCode());
        verify(fetcher, never()).fetch(anyString(), any(Path.class));
        verify(byofFetcher, never()).fetch(anyString(), any(Path.class));
        verify(quotaService, never()).consume(anyLong(), anyInt(), anyLong(), anyLong(), org.mockito.ArgumentMatchers.any());
    }

    /** T4.32b：use_byof=true 时走 BYOF 抓取器（不是直链下载器），抓到的内容进同一条建任务管线。 */
    @Test
    void byofRequestedRoutesToByofFetcherAndCreatesTask() throws Exception {
        when(byofFetcher.isConfigured()).thenReturn(true);
        doAnswer(inv -> {
            Files.write((Path) inv.getArgument(1), WAV);
            return new MediaFetcher.FetchResult("application/octet-stream", WAV.length);
        }).when(byofFetcher).fetch(anyString(), any(Path.class));
        txExecutesCallback();
        stubInsertInserts(9L);
        when(probe.durationSeconds(any(Path.class))).thenReturn(2.0);

        TaskCreatedResponse resp = newService().createLink("http://example.com/some/page", true);

        assertEquals(9L, resp.taskId());
        verify(byofFetcher).fetch(anyString(), any(Path.class));
        verify(fetcher, never()).fetch(anyString(), any(Path.class));
    }

    /* ---- T4.99/C2/C9：link 入口 language 校验（非法 400 逐字；合法落 INSERT） ---- */

    @Test
    void linkLanguageInvalidRejectedWithVerbatimMessage() {
        ApiException e = assertThrows(ApiException.class, () -> newService().createLink("https://example.com/a.mp3", false, "xx1"));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertEquals("language 只支持 2–3 位小写语言码（如 zh、en、ja），或 auto", e.getMessage(), "文案逐字（Lead A7）");
        assertEquals("INVALID_PARAM", assertThrows(ApiException.class,
                () -> newService().createLink("https://example.com/a.mp3", false, "中文")).getCode());
    }
}
