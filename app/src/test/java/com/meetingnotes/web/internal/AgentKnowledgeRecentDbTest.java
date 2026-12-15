package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3b：知识库 recent 端点的**真 SQL** 测试（H2 MODE=PostgreSQL，不 mock jdbc）。
 *
 * <p>核心断言：只回本用户 DONE 未删除、按 updated_at DESC、limit 生效；q 只过滤
 * 标题/摘要且大小写不敏感；title 回退顺序（display_name → ai_title → 文件名 → 材料 #id）；
 * snippets **只**来自既有 segments，transcript-only 的 PASTE 任务给空数组，
 * 响应里任何位置都不出现 transcript/raw_text。
 */
class AgentKnowledgeRecentDbTest {

    private static final String URL = "jdbc:h2:mem:knowledge_recent;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER_A = 1L;
    private static final long USER_B = 2L;
    private static final String SECRET_TRANSCRIPT = "知识库不得读取的绝密转写正文";

    private JdbcTemplate jdbc;
    private AgentRecentMaterialsController controller;

    private long weekly;
    private long course;
    private long fileNamed;
    private long anonymous;
    private long paste;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        for (String ddl : schema()) {
            jdbc.execute(ddl);
        }
        controller = new AgentRecentMaterialsController(jdbc, new ObjectMapper());

        jdbc.update("INSERT INTO app_user (id, username) VALUES (1, 'admin')");
        jdbc.update("INSERT INTO app_user (id, username) VALUES (2, 'bob')");

        weekly = insertTask(USER_A, "weekly", "项目周会", "DONE", "s3://bucket/weekly.wav",
                "2026-01-01T00:00:01Z");
        insertResult(weekly, SECRET_TRANSCRIPT, null, "项目预算与客户反馈",
                "[{\"title\":\"预算\",\"detail\":\"已确认\"}]",
                "[{\"start\":1.5,\"end\":9.25,\"text\":\"结构化片段\"}]",
                "[{\"action\":\"跟进\",\"owner\":\"张三\",\"deadline\":\"周五\",\"done\":false}]");

        course = insertTask(USER_A, "course", null, "DONE", "s3://bucket/course.wav",
                "2026-01-01T00:00:02Z");
        insertResult(course, null, "课程设计", "课程大纲与作业安排", null, null, null);

        fileNamed = insertTask(USER_A, "file", null, "DONE", "s3://bucket/季度报告.pdf",
                "2026-01-01T00:00:03Z");
        insertResult(fileNamed, null, null, "季度报告摘要", null, null, null);

        anonymous = insertTask(USER_A, "anonymous", null, "DONE", "s3://bucket/",
                "2026-01-01T00:00:04Z");
        insertResult(anonymous, null, null, "无标题材料摘要", null, null, null);

        // PASTE：只有 transcript，没有 segments —— 本端点不派生、不读全文
        paste = insertTask(USER_A, "paste", null, "DONE", "s3://bucket/paste.txt",
                "2026-01-01T00:00:05Z");
        insertResult(paste, "张三：这是知识库不该看到的全文", null, "粘贴材料摘要", null, null, null);

        long pending = insertTask(USER_A, "pending", null, "PENDING", "s3://bucket/pending.wav",
                "2026-01-01T00:00:09Z");
        insertResult(pending, null, null, "未完成摘要", null, null, null);
        long deleted = insertTask(USER_A, "deleted", null, "DONE", "s3://bucket/deleted.wav",
                "2026-01-01T00:00:10Z");
        insertResult(deleted, null, null, "回收站摘要", null, null, null);
        long other = insertTask(USER_B, "other", null, "DONE", "s3://bucket/other.wav",
                "2026-01-01T00:00:11Z");
        insertResult(other, "别人的全文", null, "他人材料摘要", null, null, null);
        jdbc.update("UPDATE task SET deleted_at = now() WHERE id = ?", deleted);
    }

    @Test
    void onlyDoneOwnUndeletedOrderedByUpdatedAtDesc() {
        List<Long> ids = controller.recent(USER_A, null, 50).items().stream()
                .map(AgentRecentMaterialsController.RecentMaterialView::taskId).toList();
        assertEquals(List.of(paste, anonymous, fileNamed, course, weekly), ids,
                "只回本用户 DONE 未删除，按 updated_at DESC");
        assertTrue(controller.recent(USER_A, null, 50).items().stream()
                .noneMatch(item -> "未完成摘要".equals(item.summary())));
        assertTrue(controller.recent(USER_A, null, 50).items().stream()
                .noneMatch(item -> "回收站摘要".equals(item.summary())));
        assertTrue(controller.recent(USER_A, null, 50).items().stream()
                .noneMatch(item -> "他人材料摘要".equals(item.summary())), "不得跨用户");
    }

    @Test
    void limitIsApplied() {
        assertEquals(2, controller.recent(USER_A, null, 2).items().size());
        assertEquals(paste, controller.recent(USER_A, null, 1).items().get(0).taskId());
        assertEquals(5, controller.recent(USER_A, null, 50).items().size());
    }

    @Test
    void qFiltersTitleAndSummaryCaseInsensitively() {
        assertEquals(List.of(weekly), ids("项目"));
        assertEquals(List.of(weekly), ids("预算"));
        assertEquals(List.of(course), ids("课程"));
        assertEquals(List.of(fileNamed), ids("报告"));
        assertTrue(ids("不存在关键词").isEmpty());
        assertEquals(5, ids(null).size(), "q=null 不过滤");
        assertEquals(5, ids("   ").size(), "q 空白不过滤（过滤器已归一，这里双保险）");
    }

    @Test
    void titleFallsBackFromDisplayNameToAiTitleToFileNameToId() {
        assertEquals("项目周会", itemFor(weekly).title(), "用户改名优先");
        assertEquals("课程设计", itemFor(course).title(), "其次 AI 标题");
        assertEquals("季度报告.pdf", itemFor(fileNamed).title(), "再次文件名");
        assertEquals("材料 #" + anonymous, itemFor(anonymous).title(), "都没有才用 id 兜底");
    }

    @Test
    void snippetsComeFromSegmentsOnlyAndTranscriptIsNeverRead() {
        AgentRecentMaterialsController.RecentMaterialView item = itemFor(weekly);
        assertEquals(1, item.snippets().size());
        assertEquals("结构化片段", item.snippets().get(0).text());
        assertNull(item.snippets().get(0).speaker(), "不凭空补说话人");
        assertNull(item.snippets().get(0).line(), "不凭空补行号");
        assertTrue(itemFor(paste).snippets().isEmpty(),
                "transcript-only 的 PASTE 任务不派生片段（本端点不读全文）");
    }

    @Test
    void payloadHasOnlyWhitelistedFieldsAndNeverTranscript() throws Exception {
        ObjectMapper snaky = snakyMapper();
        JsonNode root = snaky.readTree(snaky.writeValueAsString(
                controller.recent(USER_A, null, 50)));
        assertEquals(5, root.get("items").size());
        for (JsonNode item : root.get("items")) {
            Set<String> names = new HashSet<>();
            Iterator<String> it = item.fieldNames();
            it.forEachRemaining(names::add);
            assertEquals(Set.of("task_id", "title", "summary", "keypoints", "todos", "snippets"), names,
                    "recent 条目只允许这 6 个字段");
        }
        String body = snaky.writeValueAsString(root);
        assertFalse(body.contains("transcript"), "响应不得出现 transcript 字段：" + body);
        assertFalse(body.contains(SECRET_TRANSCRIPT), "响应不得出现转写正文：" + body);
        assertFalse(body.contains("张三是知识库"), "PASTE 全文不得出现在响应里：" + body);
        assertFalse(body.contains("raw_text"));
        assertFalse(body.contains("\"scene\""));
    }

    @Test
    void emptyResultIsEmptyItems() {
        List<AgentRecentMaterialsController.RecentMaterialView> otherItems =
                controller.recent(USER_B, null, 50).items();
        assertEquals(1, otherItems.size(), "他人用户只看到自己的材料");
        assertEquals("他人材料摘要", otherItems.get(0).summary());
        assertTrue(controller.recent(3, null, 50).items().isEmpty(), "无材料 → 空数组");
        assertNotNull(controller.recent(USER_A, null, 50).items().get(0).taskId());
    }

    private List<Long> ids(String q) {
        return controller.recent(USER_A, q, 50).items().stream()
                .map(AgentRecentMaterialsController.RecentMaterialView::taskId).toList();
    }

    private AgentRecentMaterialsController.RecentMaterialView itemFor(long taskId) {
        return controller.recent(USER_A, null, 50).items().stream()
                .filter(item -> item.taskId() == taskId)
                .findFirst().orElseThrow();
    }

    /* ---------------- 夹具 ---------------- */

    private long insertTask(long userId, String hash, String displayName, String status,
                            String sourceUri, String updatedAt) {
        jdbc.update("INSERT INTO task (user_id, source_type, source_uri, content_hash, duration_sec, size_bytes, "
                        + "status, attempts, labels, favorite, display_name, scene, scene_confidence, updated_at) "
                        + "VALUES (?, 'UPLOAD', ?, ?, 60, 1024, ?, 1, '[]', FALSE, ?, 'meeting', 0.900, ?)",
                userId, sourceUri, "hash-" + hash, status, displayName, OffsetDateTime.parse(updatedAt));
        return jdbc.queryForObject("SELECT id FROM task WHERE content_hash = ?", Long.class, "hash-" + hash);
    }

    private void insertResult(long taskId, String transcript, String aiTitle, String summary,
                              String keypoints, String segments, String todos) {
        jdbc.update("INSERT INTO task_result (task_id, transcript, transcript_punctuated, ai_title, summary, "
                        + "todos, keywords, speaker_map, keypoints, segments, scene_output, ai_tier, template) "
                        + "VALUES (?, ?, ?, ?, ?, ?, '[]', '{}', ?, ?, NULL, 'EXTRACTIVE', 'meeting')",
                taskId, transcript, transcript, aiTitle, summary, todos, keypoints, segments);
    }

    private static ObjectMapper snakyMapper() {
        return JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .build();
    }

    private static String[] schema() {
        return new String[]{
                "CREATE TABLE app_user (id BIGINT PRIMARY KEY, username VARCHAR(32) NOT NULL)",
                "CREATE TABLE task ("
                        + "id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "user_id BIGINT NOT NULL DEFAULT 1, source_type VARCHAR(16) NOT NULL, source_uri TEXT, "
                        + "content_hash VARCHAR(64) NOT NULL, duration_sec INT, size_bytes BIGINT, "
                        + "status VARCHAR(16) NOT NULL, attempts INT NOT NULL DEFAULT 0, error_code VARCHAR(64), "
                        + "callback_url TEXT, created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), "
                        + "updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), "
                        + "deleted_at TIMESTAMP WITH TIME ZONE, display_name VARCHAR(120), labels TEXT, "
                        + "favorite BOOLEAN NOT NULL DEFAULT FALSE, scene VARCHAR(16), scene_confidence NUMERIC(4,3), "
                        + "asr_model TEXT, llm_model TEXT, model_selection_snapshot TEXT, "
                        + "slice_done INT, slice_total INT)",
                "CREATE TABLE task_result ("
                        + "task_id BIGINT PRIMARY KEY, transcript TEXT, transcript_punctuated TEXT, "
                        + "ai_title VARCHAR(120), summary TEXT, todos TEXT, keywords TEXT, speaker_map TEXT, "
                        + "keypoints TEXT, segments TEXT, scene_output TEXT, quiz TEXT, agent_candidates TEXT, "
                        + "ai_tier VARCHAR(16), template VARCHAR(32), "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())"
        };
    }
}