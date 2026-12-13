package com.meetingnotes.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.usage.ModelCatalogRepository;
import com.meetingnotes.task.AudioStreamService;
import com.meetingnotes.task.QuizService;
import com.meetingnotes.task.ShareService;
import com.meetingnotes.task.TaskDeleteService;
import com.meetingnotes.task.TaskQueryService;
import com.meetingnotes.task.TaskRequeueSupport;
import com.meetingnotes.task.TaskRetryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * P4-C1：多用户隔离**负向**测试（真 H2 MODE=PostgreSQL + 真服务 SQL，不 mock jdbc——mock 证不了
 * WHERE user_id 的方向，K-229）。
 *
 * <p>矩阵：A（user_id=1）建任务，B（user_id=2）访问 A 的任务 → 列表不含、详情/导出/分享/音频/删除/重试/自测题
 * 一律 404（或删除的 NOT_FOUND 结果），且 A 自己的访问正常；反向再测一次：管理员 id=1 走**普通**任务端点
 * 也读不到 B 的任务（除已有管理端点外不越权）。
 *
 * <p>覆盖不到的：restructure/scene 的 SQL 含 {@code FOR UPDATE NOWAIT}（H2 不支持），其负向口径由
 * 隔离栈（真 PG）的 HTTP 矩阵验证；本测试覆盖 get/status/export/share/audio/delete/list/retry/quiz。
 */
class TaskIsolationDbTest {

    private static final String URL = "jdbc:h2:mem:taskisolation;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long OWNER_A = 1L;
    private static final long OWNER_B = 2L;

    private JdbcTemplate jdbc;
    private ObjectMapper mapper;
    private TaskQueryService queryService;
    private TaskStatusAssembler statusAssembler;
    private TaskDeleteService deleteService;
    private TaskRetryService retryService;
    private AudioStreamService audioService;
    private ShareService shareService;
    private QuizService quizService;

    private long taskOfA;
    private long taskOfB;

    @BeforeEach
    void createSchemaAndSeed() {
        DriverManagerDataSource ds = new DriverManagerDataSource(URL);
        jdbc = new JdbcTemplate(ds);
        mapper = new ObjectMapper();
        // DB_CLOSE_DELAY=-1 让同 JVM 的用例共享内存库：每个用例先清表，保证夹具确定
        for (String table : new String[]{"share_link", "usage_record", "dead_letter", "task_result", "task"}) {
            jdbc.execute("DROP TABLE IF EXISTS " + table);
        }
        for (String ddl : schema()) {
            jdbc.execute(ddl);
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        queryService = new TaskQueryService(jdbc, "meetingnotes", 30);
        statusAssembler = new TaskStatusAssembler(jdbc, mapper);
        deleteService = new TaskDeleteService(jdbc, tx, Mockito.mock(S3Client.class), "meetingnotes");
        retryService = new TaskRetryService(jdbc, Mockito.mock(TaskRequeueSupport.class));
        audioService = new AudioStreamService(jdbc, "t4-test-token", 600);
        shareService = new ShareService(jdbc, 7);
        quizService = newQuizService();

        taskOfA = insertTask(OWNER_A, "task-of-a");
        taskOfB = insertTask(OWNER_B, "task-of-b");
    }

    @AfterEach
    void clearContext() {
        UserContext.clear();
    }

    @SuppressWarnings("unchecked")
    private QuizService newQuizService() {
        ObjectProvider<ChatModel> provider = Mockito.mock(ObjectProvider.class);
        return new QuizService(jdbc, provider, Mockito.mock(ModelCatalogRepository.class), true, null);
    }

    /* ---------------- 列表 ---------------- */

    @Test
    void listOnlyReturnsOwnTasks() {
        var listOfA = queryService.list(OWNER_A, null, 20, null, null, null, null, null, false);
        var listOfB = queryService.list(OWNER_B, null, 20, null, null, null, null, null, false);

        assertEquals(1, listOfA.items().size(), "A 只看到自己的 1 条");
        assertEquals("task-of-a.wav", listOfA.items().get(0).originalName());
        assertEquals(1, listOfB.items().size(), "B 只看到自己的 1 条");
        assertEquals("task-of-b.wav", listOfB.items().get(0).originalName());
        assertEquals(1L, listOfA.total());
        assertEquals(1L, listOfB.total());
    }

    /* ---------------- 详情（get/status） ---------------- */

    @Test
    void statusOfOthersTaskIs404AndOwnerSeesIt() {
        ApiException e = assertThrows(ApiException.class, () -> statusAssembler.assemble(taskOfA, OWNER_B));
        assertEquals(404, e.getStatus());
        assertEquals("TASK_NOT_FOUND", e.getCode());

        TaskStatusResponse own = statusAssembler.assemble(taskOfA, OWNER_A);
        assertEquals(taskOfA, own.taskId());
        assertEquals("DONE", own.status());
    }

    /* ---------------- 导出 ---------------- */

    @Test
    void exportOfOthersTaskIsNotFound() {
        Set<String> sections = Set.of(TaskMarkdownExporter.SECTION_SUMMARY,
                TaskMarkdownExporter.SECTION_TRANSCRIPT);

        TaskExportController.RenderedExport denied =
                TaskExportController.render(taskOfA, OWNER_B, jdbc, mapper, sections);
        assertNull(denied.markdown());
        assertEquals("NOT_FOUND", denied.skipReason(), "B 导出 A 的任务必须 NOT_FOUND（控制器映射 404）");

        TaskExportController.RenderedExport own =
                TaskExportController.render(taskOfA, OWNER_A, jdbc, mapper, sections);
        assertNull(own.skipReason());
        assertNotNull(own.markdown());
        assertEquals(true, own.markdown().contains("A 的转写"));
    }

    /* ---------------- 分享 ---------------- */

    @Test
    void shareEndpointsOfOthersTaskAre404() {
        ApiException create = assertThrows(ApiException.class,
                () -> shareService.create(OWNER_B, taskOfA));
        assertEquals(404, create.getStatus());
        ApiException list = assertThrows(ApiException.class, () -> shareService.list(OWNER_B, taskOfA));
        assertEquals(404, list.getStatus());
        ApiException revoke = assertThrows(ApiException.class, () -> shareService.revokeAll(OWNER_B, taskOfA));
        assertEquals(404, revoke.getStatus());

        // A 自己能建分享（DONE 任务）
        assertNotNull(shareService.create(OWNER_A, taskOfA).token());
    }

    /* ---------------- 音频 ---------------- */

    @Test
    void audioTokenOfOthersTaskIs404AndOwnerCanIssue() {
        ApiException e = assertThrows(ApiException.class, () -> audioService.issue(taskOfA, OWNER_B));
        assertEquals(404, e.getStatus());
        assertEquals("TASK_NOT_FOUND", e.getCode());

        assertNotNull(audioService.issue(taskOfA, OWNER_A).url());
    }

    /* ---------------- 删除 ---------------- */

    @Test
    void deleteOfOthersTaskIsNotFoundAndDoesNotTouchRow() {
        UserContext.set(OWNER_B);
        TaskDeleteService.DeleteOutcome denied = deleteService.deleteOne(taskOfA);
        clearContextNow();
        assertEquals(false, denied.deleted());
        assertEquals("NOT_FOUND", denied.reason(), "B 删除 A 的任务 → NOT_FOUND（控制器映射 404）");
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM task WHERE id = ? AND deleted_at IS NOT NULL", Integer.class, taskOfA),
                "越权删除绝不能改 deleted_at");

        UserContext.set(OWNER_A);
        TaskDeleteService.DeleteOutcome own = deleteService.deleteOne(taskOfA);
        assertEquals(true, own.deleted(), "A 自己可以删除");
    }

    /* ---------------- 重试 ---------------- */

    @Test
    void retryOfOthersTaskIsSkippedNotFound() {
        UserContext.set(OWNER_B);
        TaskRetryService.RetryOutcome denied = retryService.retry(List.of(taskOfA));
        clearContextNow();
        assertEquals(0, denied.retried().size());
        assertEquals("NOT_FOUND", denied.skipped().get(0).reason());

        UserContext.set(OWNER_A);
        TaskRetryService.RetryOutcome own = retryService.retry(List.of(taskOfA));
        assertEquals(0, own.retried().size());
        assertEquals("NOT_DEAD", own.skipped().get(0).reason(), "A 能看到任务（DONE 不可重试）");
    }

    /* ---------------- 自测题 ---------------- */

    @Test
    void quizOfOthersTaskIs404() {
        ApiException e = assertThrows(ApiException.class, () -> quizService.generate(OWNER_B, taskOfA));
        assertEquals(404, e.getStatus());
    }

    /* ---------------- 反向：管理员普通端点不越权 ---------------- */

    @Test
    void adminOrdinaryEndpointsCannotReadOtherUsersTask() {
        ApiException status = assertThrows(ApiException.class, () -> statusAssembler.assemble(taskOfB, OWNER_A));
        assertEquals(404, status.getStatus(), "管理员走普通详情端点也读不到 B 的任务");

        TaskExportController.RenderedExport export = TaskExportController.render(
                taskOfB, OWNER_A, jdbc, mapper, Set.of(TaskMarkdownExporter.SECTION_TRANSCRIPT));
        assertEquals("NOT_FOUND", export.skipReason());
    }

    /* ---------------- 夹具 ---------------- */

    private void clearContextNow() {
        UserContext.clear();
    }

    private long insertTask(long userId, String originalName) {
        jdbc.update("INSERT INTO task (user_id, source_type, source_uri, content_hash, duration_sec, size_bytes, "
                        + "status, attempts, labels, favorite) VALUES (?, 'UPLOAD', ?, ?, 60, 1024, 'DONE', 1, '[]', FALSE)",
                userId, "s3://meetingnotes/tasks/" + userId + "/" + originalName + ".wav", "hash-" + originalName);
        long id = jdbc.queryForObject("SELECT id FROM task WHERE content_hash = ?", Long.class, "hash-" + originalName);
        jdbc.update("INSERT INTO task_result (task_id, transcript, summary, todos, keywords, speaker_map, "
                        + "keypoints, ai_tier, template, segments) VALUES (?, ?, ?, '[]', '[\"关键词\"]', '{}', '[]', "
                        + "'EXTRACTIVE', 'meeting', '[]')",
                id, "A 的转写", "A 的摘要");
        jdbc.update("INSERT INTO usage_record (task_id, user_id, provider, model, kind, units_in, units_out, "
                        + "unit_price_in, unit_price_out, amount_cny, funded_by, estimated, source) VALUES "
                        + "(?, ?, 'local', 'faster-whisper-small', 'asr', 60, 0, 0.001, 0, 0.06, 'platform', FALSE, 'task')",
                id, userId);
        return id;
    }

    private static String[] schema() {
        return new String[]{
                "CREATE TABLE task ("
                        + "id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "user_id BIGINT NOT NULL DEFAULT 1, source_type VARCHAR(16) NOT NULL, source_uri TEXT, "
                        + "content_hash VARCHAR(64) NOT NULL, duration_sec INT, size_bytes BIGINT, "
                        + "status VARCHAR(16) NOT NULL, attempts INT NOT NULL DEFAULT 0, error_code VARCHAR(64), "
                        + "callback_url TEXT, created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), "
                        + "updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), "
                        + "deleted_at TIMESTAMP WITH TIME ZONE, display_name VARCHAR(120), labels JSON, "
                        + "favorite BOOLEAN NOT NULL DEFAULT FALSE, scene VARCHAR(16), scene_confidence NUMERIC(4,3), "
                        + "asr_model TEXT, llm_model TEXT, model_selection_snapshot JSON, "
                        + "slice_done INT, slice_total INT)",
                "CREATE TABLE task_result ("
                        + "task_id BIGINT PRIMARY KEY, transcript TEXT, transcript_punctuated TEXT, summary TEXT, "
                        + "todos JSON, keywords JSON, speaker_map JSON, keypoints JSON, segments JSON, "
                        + "scene_output JSON, quiz JSON, agent_candidates JSON, ai_title VARCHAR(30), ai_tier VARCHAR(16), template VARCHAR(32), "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())",
                "CREATE TABLE dead_letter (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "task_id BIGINT, reason TEXT, payload JSON, "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())",
                "CREATE TABLE usage_record (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "task_id BIGINT NOT NULL, user_id BIGINT NOT NULL, provider VARCHAR(64) NOT NULL, "
                        + "model VARCHAR(64) NOT NULL, kind VARCHAR(16) NOT NULL, units_in NUMERIC NOT NULL, "
                        + "units_out NUMERIC NOT NULL DEFAULT 0, unit_price_in NUMERIC NOT NULL, "
                        + "unit_price_out NUMERIC NOT NULL DEFAULT 0, amount_cny NUMERIC NOT NULL, "
                        + "funded_by VARCHAR(16) NOT NULL, estimated BOOLEAN NOT NULL DEFAULT FALSE, "
                        + "source VARCHAR(16) NOT NULL DEFAULT 'task', "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())",
                "CREATE TABLE share_link (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "task_id BIGINT NOT NULL, user_id BIGINT NOT NULL, token_hash VARCHAR(64) NOT NULL UNIQUE, "
                        + "expires_at TIMESTAMP WITH TIME ZONE NOT NULL, revoked_at TIMESTAMP WITH TIME ZONE, "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), "
                        + "view_count INT NOT NULL DEFAULT 0, last_viewed_at TIMESTAMP WITH TIME ZONE)"
        };
    }
}
