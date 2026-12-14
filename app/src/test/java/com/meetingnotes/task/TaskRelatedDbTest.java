package com.meetingnotes.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6-RELATED：相关材料端点**真 SQL** 测试（H2 MODE=PostgreSQL，不 mock jdbc——mock 证不了
 * user_id/scene/deleted_at 过滤方向，K-229 同口径）。
 *
 * <p>覆盖卡面要求的六类：同场景 / 跨用户排除 / 自身排除 / 关键词排序 / limit 上限 / 空数组；
 * 另补回收站排除与 404（不存在 / 非本人）。
 */
class TaskRelatedDbTest {

    private static final String URL = "jdbc:h2:mem:taskrelated;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long OWNER = 1L;
    private static final long OTHER = 2L;

    private JdbcTemplate jdbc;
    private TaskRelatedService service;
    private long currentId;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(URL);
        jdbc = new JdbcTemplate(ds);
        for (String table : new String[]{"task_result", "task"}) {
            jdbc.execute("DROP TABLE IF EXISTS " + table);
        }
        for (String ddl : schema()) {
            jdbc.execute(ddl);
        }
        service = new TaskRelatedService(jdbc, new ObjectMapper());

        currentId = insertTask(OWNER, "current", "meeting", "DONE",
                "s3://meetingnotes/tasks/1/会议记录.wav", null, "2026-12-05T09:00:00+08:00");
        insertResult(currentId, "[\"预算\",\"排期\"]", "当前任务的摘要", null);
    }

    /* ---------------- 1) 同场景 + 关键词排序 ---------------- */

    @Test
    void sameSceneAndKeywordOverlapRanking() {
        long low = insertResultTask(OWNER, "low", "meeting", "DONE", "c-低相关",
                "[\"预算\"]", "2026-12-03T10:00:00+08:00");
        long high = insertResultTask(OWNER, "high", "meeting", "DONE", "c-高相关",
                "[\"预算\",\"排期\",\"风险\"]", "2026-12-01T10:00:00+08:00");
        long otherScene = insertResultTask(OWNER, "other-scene", "course", "DONE", "c-跨场景",
                "[\"预算\",\"排期\"]", "2026-12-04T10:00:00+08:00");
        long zero = insertResultTask(OWNER, "zero", "meeting", "DONE", "c-零重合",
                "[\"天气\"]", "2026-12-06T10:00:00+08:00");
        long newerLow = insertResultTask(OWNER, "newer-low", "meeting", "DONE", "c-较新低相关",
                "[\"预算\"]", "2026-12-04T10:00:00+08:00");

        List<TaskRelatedService.RelatedItem> items = service.related(currentId, OWNER, 10);

        assertEquals(List.of(high, newerLow, low), ids(items),
                "重合数优先（2 条 > 1 条），同重合按 updated_at DESC；零重合/跨场景不出现");
        assertFalse(ids(items).contains(otherScene));
        assertFalse(ids(items).contains(zero));
        assertFalse(ids(items).contains(currentId), "自身必须排除");
        items.forEach(item -> assertEquals("meeting", item.scene()));
    }

    /* ---------------- 2) 跨用户排除 ---------------- */

    @Test
    void otherUsersTaskIsExcluded() {
        insertResultTask(OWNER, "mine", "meeting", "DONE", "c-本人",
                "[\"预算\"]", "2026-12-03T10:00:00+08:00");
        long others = insertResultTask(OTHER, "others", "meeting", "DONE", "c-他人",
                "[\"预算\",\"排期\"]", "2026-12-04T10:00:00+08:00");

        List<TaskRelatedService.RelatedItem> items = service.related(currentId, OWNER, 10);

        assertEquals(1, items.size());
        assertFalse(ids(items).contains(others), "他人任务（哪怕重合更多）必须排除");
    }

    /* ---------------- 3) 自身排除 + 删除/非 DONE 排除 ---------------- */

    @Test
    void selfDeletedAndNonDoneAreExcluded() {
        long deleted = insertResultTask(OWNER, "deleted", "meeting", "DONE", "c-已删除",
                "[\"预算\",\"排期\"]", "2026-12-04T10:00:00+08:00");
        jdbc.update("UPDATE task SET deleted_at = ? WHERE id = ?", OffsetDateTime.now(), deleted);
        long pending = insertResultTask(OWNER, "pending", "meeting", "PENDING", "c-未完成",
                "[\"预算\",\"排期\"]", "2026-12-04T10:00:00+08:00");
        long kept = insertResultTask(OWNER, "kept", "meeting", "DONE", "c-保留",
                "[\"预算\"]", "2026-12-03T10:00:00+08:00");

        List<TaskRelatedService.RelatedItem> items = service.related(currentId, OWNER, 10);

        assertEquals(List.of(kept), ids(items));
        assertFalse(ids(items).contains(deleted), "回收站任务必须排除");
        assertFalse(ids(items).contains(pending), "非 DONE 必须排除");
    }

    /* ---------------- 4) limit 上限 ---------------- */

    @Test
    void limitCapsAtServiceLevelAndDefaultIsThree() {
        for (int i = 1; i <= 12; i++) {
            insertResultTask(OWNER, "c" + i, "meeting", "DONE", "c-" + i,
                    "[\"预算\"]", "2026-12-0" + ((i % 9) + 1) + "T10:00:00+08:00");
        }

        assertEquals(3, service.related(currentId, OWNER, TaskRelatedService.DEFAULT_LIMIT).size());
        assertEquals(10, service.related(currentId, OWNER, TaskRelatedService.MAX_LIMIT).size());
    }

    /* ---------------- 5) 空数组 ---------------- */

    @Test
    void emptyArrayWhenNoKeywordOverlapOrNoCandidates() {
        insertResultTask(OWNER, "weather", "meeting", "DONE", "c-天气",
                "[\"天气\"]", "2026-12-03T10:00:00+08:00");
        assertTrue(service.related(currentId, OWNER, 10).isEmpty(), "同场景但零重合 → 空数组");

        jdbc.update("DELETE FROM task_result WHERE task_id = ?", currentId);
        assertTrue(service.related(currentId, OWNER, 10).isEmpty(), "当前任务无关键词 → 空数组");
    }

    /* ---------------- 6) 404：不存在 / 非本人 ---------------- */

    @Test
    void currentTaskMissingOrNotOwnedIs404() {
        ApiException missing = assertThrows(ApiException.class, () -> service.related(9999L, OWNER, 10));
        assertEquals(404, missing.getStatus());
        assertEquals("TASK_NOT_FOUND", missing.getCode());

        ApiException notMine = assertThrows(ApiException.class, () -> service.related(currentId, OTHER, 10));
        assertEquals(404, notMine.getStatus());
        assertEquals("TASK_NOT_FOUND", notMine.getCode());
    }

    /* ---------------- 7) 响应字段：display_title / summary_head / updated_at ---------------- */

    @Test
    void responseCarriesDisplayTitleSummaryHeadAndUpdatedAt() {
        long candidate = insertTask(OWNER, "titled", "meeting", "DONE",
                "s3://meetingnotes/tasks/1/原始文件.wav", "自定义标题", "2026-12-03T10:00:00+08:00");
        insertResult(candidate, "[\"预算\"]",
                "这是一段超过四十个字符的摘要用于验证 summary_head 截断是否会如实截到四十字而不是整段返回", "AI 标题");

        List<TaskRelatedService.RelatedItem> items = service.related(currentId, OWNER, 1);

        assertEquals(1, items.size());
        TaskRelatedService.RelatedItem item = items.get(0);
        assertEquals(candidate, item.taskId());
        assertEquals("自定义标题", item.displayTitle(), "display_name 优先于 ai_title");
        assertEquals(40, item.summaryHead().length(), "summary_head 截前 40 字");
        assertEquals("meeting", item.scene());
        assertEquals(OffsetDateTime.parse("2026-12-03T10:00:00+08:00"), item.updatedAt());
    }

    /* ---------------- 夹具 ---------------- */

    private long insertResultTask(long userId, String hash, String scene, String status,
                                  String summary, String keywordsJson, String updatedAt) {
        long id = insertTask(userId, hash, scene, status,
                "s3://meetingnotes/tasks/" + userId + "/" + hash + ".wav", null, updatedAt);
        insertResult(id, keywordsJson, summary, null);
        return id;
    }

    private long insertTask(long userId, String hash, String scene, String status,
                            String sourceUri, String displayName, String updatedAt) {
        jdbc.update("INSERT INTO task (user_id, source_type, source_uri, content_hash, status, "
                        + "display_name, scene, updated_at) VALUES (?, 'UPLOAD', ?, ?, ?, ?, ?, ?)",
                userId, sourceUri, "hash-" + hash + "-" + userId, status, displayName, scene,
                OffsetDateTime.parse(updatedAt));
        return jdbc.queryForObject("SELECT id FROM task WHERE content_hash = ?", Long.class,
                "hash-" + hash + "-" + userId);
    }

    private void insertResult(long taskId, String keywordsJson, String summary, String aiTitle) {
        /* H2 JSON 列：VARCHAR 参数默认被存成 JSON 字符串（多一层引号），必须 FORMAT JSON 才能落成数组；
         * 生产 PostgreSQL 的 jsonb 参数直接按文本写入，不需要该子句（本测试只在 H2 跑）。 */
        jdbc.update("INSERT INTO task_result (task_id, summary, keywords, ai_title) VALUES (?, ?, ? FORMAT JSON, ?)",
                taskId, summary, keywordsJson, aiTitle);
    }

    private static List<Long> ids(List<TaskRelatedService.RelatedItem> items) {
        return items.stream().map(TaskRelatedService.RelatedItem::taskId).toList();
    }

    private static String[] schema() {
        return new String[]{
                "CREATE TABLE task ("
                        + "id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "user_id BIGINT NOT NULL DEFAULT 1, source_type VARCHAR(16) NOT NULL, source_uri TEXT, "
                        + "content_hash VARCHAR(64) NOT NULL, status VARCHAR(16) NOT NULL, "
                        + "updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), "
                        + "deleted_at TIMESTAMP WITH TIME ZONE, display_name VARCHAR(120), scene VARCHAR(16))",
                "CREATE TABLE task_result ("
                        + "task_id BIGINT PRIMARY KEY, summary TEXT, keywords JSON, ai_title VARCHAR(30))"
        };
    }
}