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
 * P6-C1：材料列表接口的**真 SQL** 测试（H2 MODE=PostgreSQL，不 mock jdbc——mock 证不了
 * WHERE user_id/status/deleted_at/scene 的方向）。
 *
 * <p>核心断言：只回本用户 DONE、未删除；scene 过滤；updated_at DESC；limit 生效；
 * snippets 来自既有 {@code task_result.segments}（结构化 text/start/end）而不是 transcript 全文；
 * 缺失字段/缺失结果行给空数组与 null，不 500；序列化结果不含 transcript 字样或正文。
 */
class AgentMaterialsDbTest {

    private static final String URL = "jdbc:h2:mem:agentmaterials;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER_A = 1L;
    private static final long USER_B = 2L;
    private static final long USER_C = 3L;
    private static final String SECRET_TRANSCRIPT = "绝密转写正文不得出现在材料列表响应里";

    private JdbcTemplate jdbc;
    private AgentInternalController controller;

    private long m1;
    private long m2;
    private long m3;
    private long course;
    private long generic;
    private long shortvideo;
    private long noResult;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        for (String ddl : schema()) {
            jdbc.execute(ddl);
        }
        controller = new AgentInternalController(jdbc, new ObjectMapper());

        jdbc.update("INSERT INTO app_user (id, username) VALUES (1, 'admin')");
        jdbc.update("INSERT INTO app_user (id, username) VALUES (2, 'bob')");
        jdbc.update("INSERT INTO app_user (id, username) VALUES (3, 'carol')");

        m1 = insertTask(USER_A, "m1", "DONE", "meeting", false, "2026-01-01T00:00:01Z");
        insertResult(m1, "摘要-m1",
                "[{\"title\":\"要点一\",\"detail\":\"说明一\"}]",
                "[{\"start\":1.5,\"end\":9.25,\"text\":\"结构化片段\"}]",
                "[{\"action\":\"跟进\",\"owner\":\"张三\",\"deadline\":\"周五\",\"done\":false}]");
        m2 = insertTask(USER_A, "m2", "DONE", "meeting", false, "2026-01-01T00:00:02Z");
        insertResult(m2, "摘要-m2", null, null, null);
        m3 = insertTask(USER_A, "m3", "DONE", "meeting", false, "2026-01-01T00:00:03Z");
        insertResult(m3, "摘要-m3", null, null, null);
        course = insertTask(USER_A, "course", "DONE", "course", false, "2026-01-01T00:00:04Z");
        insertResult(course, "摘要-course", null, null, null);
        generic = insertTask(USER_A, "generic", "DONE", "generic", false, "2026-01-01T00:00:05Z");
        insertResult(generic, "摘要-generic", null, null, null);
        shortvideo = insertTask(USER_A, "shortvideo", "DONE", "shortvideo", false, "2026-01-01T00:00:06Z");
        insertResult(shortvideo, "摘要-shortvideo", null, null, null);
        noResult = insertTask(USER_A, "no-result", "DONE", "meeting", false, "2026-01-01T00:00:07Z");
        // 非 DONE / 回收站 / 他人数据：都不允许出现
        long pending = insertTask(USER_A, "pending", "PENDING", "meeting", false, "2026-01-01T00:00:09Z");
        insertResult(pending, "摘要-pending", null, null, null);
        long deleted = insertTask(USER_A, "deleted", "DONE", "meeting", true, "2026-01-01T00:00:10Z");
        insertResult(deleted, "摘要-deleted", null, null, null);
        long other = insertTask(USER_B, "other", "DONE", "meeting", false, "2026-01-01T00:00:11Z");
        insertResult(other, "摘要-other", null, null, null);
    }

    @Test
    void onlyDoneOwnUndeletedOrderedByUpdatedAtDesc() {
        AgentInternalController.MaterialsView view = controller.materials(USER_A, null, 20);
        assertEquals(List.of(noResult, shortvideo, generic, course, m3, m2, m1),
                view.items().stream().map(AgentInternalController.MaterialView::taskId).toList(),
                "只回本用户 DONE 未删除，按 updated_at DESC");
        assertTrue(view.items().stream().noneMatch(item -> "摘要-deleted".equals(item.summary())));
        assertTrue(view.items().stream().noneMatch(item -> "摘要-pending".equals(item.summary())));
        assertTrue(view.items().stream().noneMatch(item -> "摘要-other".equals(item.summary())), "不得跨用户");
    }

    @Test
    void sceneFilterOnlyReturnsThatSceneAndNullMeansAll() {
        List<Long> meeting = controller.materials(USER_A, "meeting", 20).items().stream()
                .map(AgentInternalController.MaterialView::taskId).toList();
        assertEquals(List.of(noResult, m3, m2, m1), meeting);
        assertEquals(List.of(course), controller.materials(USER_A, "course", 20).items().stream()
                .map(AgentInternalController.MaterialView::taskId).toList());
        assertEquals(List.of(shortvideo), controller.materials(USER_A, "shortvideo", 20).items().stream()
                .map(AgentInternalController.MaterialView::taskId).toList());
        assertEquals(List.of(generic), controller.materials(USER_A, "generic", 20).items().stream()
                .map(AgentInternalController.MaterialView::taskId).toList());
        assertEquals(7, controller.materials(USER_A, null, 20).items().size());
    }

    @Test
    void limitIsAppliedIncludingBoundsOneAndHundred() {
        assertEquals(List.of(noResult, shortvideo), controller.materials(USER_A, null, 2).items().stream()
                .map(AgentInternalController.MaterialView::taskId).toList());
        assertEquals(1, controller.materials(USER_A, null, 1).items().size());
        assertEquals(noResult, controller.materials(USER_A, null, 1).items().get(0).taskId());
        assertEquals(7, controller.materials(USER_A, null, 100).items().size());
    }

    @Test
    void snippetsComeFromStructuredSegmentsNotTranscript() {
        AgentInternalController.MaterialView item = controller.materials(USER_A, null, 20).items().stream()
                .filter(m -> m.taskId() == m1).findFirst().orElseThrow();
        assertEquals("摘要-m1", item.summary());
        assertEquals("要点一", item.keypoints().get(0).title());
        assertEquals(1, item.snippets().size());
        assertEquals("结构化片段", item.snippets().get(0).text());
        assertEquals(1.5, item.snippets().get(0).start(), 1e-9);
        assertEquals(9.25, item.snippets().get(0).end(), 1e-9);
        assertEquals("跟进", item.todos().get(0).action());
        assertEquals("张三", item.todos().get(0).owner());
        assertNotNull(item.updatedAt());
    }

    @Test
    void missingResultRowGivesNullSummaryAndEmptyArrays() {
        AgentInternalController.MaterialView item = controller.materials(USER_A, null, 20).items().stream()
                .filter(m -> m.taskId() == noResult).findFirst().orElseThrow();
        assertNull(item.summary());
        assertTrue(item.keypoints().isEmpty());
        assertTrue(item.snippets().isEmpty());
        assertTrue(item.todos().isEmpty());
        assertNotNull(item.updatedAt());
    }

    @Test
    void emptyResultIsEmptyItems() {
        assertTrue(controller.materials(USER_C, null, 20).items().isEmpty(), "无材料 → 空数组");
        assertTrue(controller.materials(USER_A, "course", 20).items().size() == 1);
    }

    @Test
    void payloadHasOnlyAllowedFieldsAndNeverTranscript() throws Exception {
        ObjectMapper snaky = snakyMapper();
        JsonNode root = snaky.readTree(snaky.writeValueAsString(controller.materials(USER_A, null, 20)));
        assertTrue(root.has("items"));
        assertEquals(7, root.get("items").size());
        for (JsonNode item : root.get("items")) {
            Set<String> names = new HashSet<>();
            Iterator<String> it = item.fieldNames();
            it.forEachRemaining(names::add);
            assertEquals(Set.of("task_id", "scene", "summary", "keypoints", "snippets", "todos", "updated_at"),
                    names, "材料条目只允许这些字段");
        }
        String body = snaky.writeValueAsString(controller.materials(USER_A, null, 100));
        assertFalse(body.contains("transcript"), "响应不得出现 transcript 字段： " + body);
        assertFalse(body.contains(SECRET_TRANSCRIPT), "响应不得出现转写正文： " + body);
        assertFalse(body.contains("raw_text"), "响应不得出现正文原文： " + body);
    }

    /* ---------------- 夹具 ---------------- */

    private long insertTask(long userId, String hash, String status, String scene,
                            boolean deleted, String updatedAt) {
        jdbc.update("INSERT INTO task (user_id, source_type, source_uri, content_hash, duration_sec, size_bytes, "
                        + "status, attempts, labels, favorite, display_name, scene, scene_confidence, updated_at) "
                        + "VALUES (?, 'UPLOAD', ?, ?, 60, 1024, ?, 1, '[]', FALSE, ?, ?, 0.900, ?)",
                userId, "s3://meetingnotes/tasks/" + userId + "/" + hash + ".wav", "hash-" + hash,
                status, "展示名-" + hash, scene, OffsetDateTime.parse(updatedAt));
        Long id = jdbc.queryForObject("SELECT id FROM task WHERE content_hash = ?", Long.class, "hash-" + hash);
        if (deleted) {
            jdbc.update("UPDATE task SET deleted_at = now() WHERE id = ?", id);
        }
        return id;
    }

    private void insertResult(long taskId, String summary, String keypoints, String segments, String todos) {
        jdbc.update("INSERT INTO task_result (task_id, transcript, transcript_punctuated, summary, todos, "
                        + "keywords, speaker_map, keypoints, segments, scene_output, ai_tier, template) "
                        + "VALUES (?, ?, ?, ?, ?, '[]', '{}', ?, ?, NULL, 'EXTRACTIVE', 'meeting')",
                taskId, SECRET_TRANSCRIPT, SECRET_TRANSCRIPT, summary, todos, keypoints, segments);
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
                        + "task_id BIGINT PRIMARY KEY, transcript TEXT, transcript_punctuated TEXT, summary TEXT, "
                        + "todos TEXT, keywords TEXT, speaker_map TEXT, keypoints TEXT, segments TEXT, "
                        + "scene_output TEXT, quiz TEXT, agent_candidates TEXT, ai_tier VARCHAR(16), template VARCHAR(32), "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())"
        };
    }
}