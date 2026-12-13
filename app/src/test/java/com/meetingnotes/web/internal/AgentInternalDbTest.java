package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.web.TaskStatusAssembler;
import com.meetingnotes.web.TaskStatusResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P5-C1：内网只读查询的**真 SQL** 测试（H2 MODE=PostgreSQL，不 mock jdbc——mock 证不了
 * WHERE user_id / scene / deleted_at 的方向，K-229）。
 *
 * <p>核心断言：
 * <ol>
 *   <li>元数据 / 结果与公开详情**同名字段逐字段相等**（同列同语义）；</li>
 *   <li>跨用户 / 不存在 / 回收站 → 404 TASK_NOT_FOUND（不泄露存在性）；</li>
 *   <li>siblings 只回本用户同 scene、排除自身、最近 N 条，且**绝不出现 transcript**；</li>
 *   <li>响应 JSON 里没有 transcript 字样，也没有转写正文。</li>
 * </ol>
 *
 * <p>H2 夹具把 jsonb 列建成 TEXT：本测试验证的是 SQL 方向与字段语义，jsonb 的真类型行为由隔离栈（真 PG）验证。
 */
class AgentInternalDbTest {

    private static final String URL = "jdbc:h2:mem:agentinternal;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER_A = 1L;
    private static final long USER_B = 2L;
    private static final String SECRET_TRANSCRIPT = "绝密转写正文不得出现在内网只读响应里";

    private JdbcTemplate jdbc;
    private ObjectMapper mapper;
    private AgentInternalController controller;
    private TaskStatusAssembler assembler;

    private long refTask;
    private long courseTask;
    private long noSceneTask;
    private long deletedTask;
    private long otherUserTask;
    private final List<Long> meetingSiblings = new ArrayList<>();

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        for (String ddl : schema()) {
            jdbc.execute(ddl);
        }
        mapper = new ObjectMapper();
        controller = new AgentInternalController(jdbc, mapper);
        assembler = new TaskStatusAssembler(jdbc, mapper);

        jdbc.update("INSERT INTO app_user (id, username) VALUES (1, 'admin')");
        jdbc.update("INSERT INTO app_user (id, username) VALUES (2, 'bob')");

        refTask = insertTask(USER_A, "ref", "DONE", "meeting", true);
        for (int i = 1; i <= 6; i++) {
            meetingSiblings.add(insertTask(USER_A, "sibling-" + i, "DONE", "meeting", true));
        }
        courseTask = insertTask(USER_A, "course", "DONE", "course", true);
        noSceneTask = insertTask(USER_A, "no-scene", "PENDING", null, false);
        deletedTask = insertTask(USER_A, "deleted", "DONE", "meeting", true);
        jdbc.update("UPDATE task SET deleted_at = now() WHERE id = ?", deletedTask);
        otherUserTask = insertTask(USER_B, "other-user", "DONE", "meeting", true);
    }

    /* ---------------- 同名字段一致性 ---------------- */

    @Test
    void metaMatchesPublicDetailOnSameNameFields() {
        TaskStatusResponse pub = assembler.assemble(refTask, USER_A);
        AgentInternalController.TaskMetaView meta = controller.task(refTask, USER_A);

        assertEquals(pub.taskId(), meta.taskId());
        assertEquals(pub.taskId(), meta.id(), "卡面字面键 id 与 task_id 同值");
        assertEquals(USER_A, meta.userId());
        assertEquals(pub.status(), meta.status());
        assertEquals(pub.scene(), meta.scene());
        assertEquals(pub.sceneConfidence(), meta.sceneConfidence());
        assertEquals(pub.displayName(), meta.displayName());
        assertEquals(pub.durationSec(), meta.durationSec());
        assertEquals(pub.createdAt(), meta.createdAt());
        assertNotNull(meta.updatedAt());
    }

    @Test
    void resultMatchesPublicDetailOnSameNameFields() {
        TaskStatusResponse pub = assembler.assemble(refTask, USER_A);
        AgentInternalController.TaskResultView result = controller.result(refTask, USER_A);

        assertEquals(refTask, result.taskId());
        assertEquals(pub.scene(), result.scene());
        assertEquals(pub.summary(), result.summary());
        assertEquals(pub.keypoints(), result.keypoints());
        assertEquals(pub.todos(), result.todos());
        assertEquals(pub.sceneOutput(), result.sceneOutput());
        assertEquals(pub.createdAt(), result.createdAt());
    }

    @Test
    void resultWithoutTaskResultRowReturnsNullsNot404() {
        AgentInternalController.TaskResultView result = controller.result(noSceneTask, USER_A);
        assertEquals(noSceneTask, result.taskId());
        assertNull(result.summary());
        assertNull(result.keypoints());
        assertNull(result.todos());
        assertNull(result.sceneOutput());
        assertNull(result.scene());
    }

    /* ---------------- 归属与存在性（负向） ---------------- */

    @Test
    void otherUsersTaskIs404() {
        ApiException e = assertThrows(ApiException.class, () -> controller.task(refTask, USER_B));
        assertEquals(404, e.getStatus());
        assertEquals("TASK_NOT_FOUND", e.getCode());
        assertThrows(ApiException.class, () -> controller.result(refTask, USER_B));
        assertThrows(ApiException.class, () -> controller.siblings(refTask, USER_B, 5));
    }

    @Test
    void unknownUserIs404() {
        ApiException e = assertThrows(ApiException.class, () -> controller.requireUser(99L));
        assertEquals(404, e.getStatus());
        assertEquals("TASK_NOT_FOUND", e.getCode());
    }

    @Test
    void deletedTaskIs404() {
        ApiException e = assertThrows(ApiException.class, () -> controller.task(deletedTask, USER_A));
        assertEquals(404, e.getStatus());
    }

    @Test
    void unknownTaskIs404() {
        ApiException e = assertThrows(ApiException.class, () -> controller.siblings(999_999L, USER_A, 5));
        assertEquals(404, e.getStatus());
    }

    /* ---------------- siblings ---------------- */

    @Test
    void siblingsAreSameSceneOwnedRecentAndExcludeSelf() {
        List<AgentInternalController.SiblingView> siblings = controller.siblings(refTask, USER_A, 5);
        assertEquals(5, siblings.size(), "最近 5 条");
        List<Long> expected = List.of(
                meetingSiblings.get(5), meetingSiblings.get(4), meetingSiblings.get(3),
                meetingSiblings.get(2), meetingSiblings.get(1));
        assertEquals(expected, siblings.stream().map(AgentInternalController.SiblingView::taskId).toList(),
                "created_at desc, id desc；排除自身");
        assertTrue(siblings.stream().noneMatch(s -> s.taskId() == refTask));
        assertTrue(siblings.stream().noneMatch(s -> s.taskId() == otherUserTask), "不得跨用户");
        assertTrue(siblings.stream().noneMatch(s -> s.taskId() == deletedTask), "排除回收站");
        assertTrue(siblings.stream().noneMatch(s -> s.taskId() == courseTask), "只回同 scene");
        assertTrue(siblings.stream().allMatch(s -> "meeting".equals(s.scene())));
        assertEquals("摘要-" + meetingSiblings.get(5), siblings.get(0).summary());
        assertNotNull(siblings.get(0).todos(), "todos 必须按公开口径解析出来");
        assertEquals("跟进事项", siblings.get(0).todos().get(0).action());
    }

    @Test
    void siblingsLimitIsAppliedAndOneIsValid() {
        assertEquals(2, controller.siblings(refTask, USER_A, 2).size());
        assertEquals(1, controller.siblings(refTask, USER_A, 1).size());
        assertEquals(meetingSiblings.get(5), controller.siblings(refTask, USER_A, 1).get(0).taskId());
    }

    @Test
    void siblingsOfNoSceneTaskIsEmpty() {
        assertTrue(controller.siblings(noSceneTask, USER_A, 5).isEmpty(), "scene 为空的旧任务没有同标签近邻");
    }

    /* ---------------- 响应字段集合与隐私 ---------------- */

    @Test
    void siblingPayloadHasOnlyAllowedFields() throws Exception {
        ObjectMapper snaky = snakyMapper();
        JsonNode array = snaky.readTree(snaky.writeValueAsString(controller.siblings(refTask, USER_A, 5)));
        assertEquals(5, array.size());
        for (JsonNode item : array) {
            Set<String> names = new java.util.HashSet<>();
            Iterator<String> it = item.fieldNames();
            it.forEachRemaining(names::add);
            assertEquals(Set.of("task_id", "scene", "summary", "todos", "created_at"), names,
                    "siblings 只允许摘要 + todos + 最小元数据");
        }
    }

    @Test
    void noPayloadEverContainsTranscriptOrBody() throws Exception {
        ObjectMapper snaky = snakyMapper();
        String meta = snaky.writeValueAsString(controller.task(refTask, USER_A));
        String result = snaky.writeValueAsString(controller.result(refTask, USER_A));
        String siblings = snaky.writeValueAsString(controller.siblings(refTask, USER_A, 5));
        for (String body : List.of(meta, result, siblings)) {
            assertFalse(body.contains("transcript"), "响应不得出现 transcript 字段： " + body);
            assertFalse(body.contains(SECRET_TRANSCRIPT), "响应不得出现转写正文： " + body);
            assertFalse(body.contains("api_key"), "响应不得出现 Key： " + body);
            assertFalse(body.contains("password"), "响应不得出现密码： " + body);
        }
    }

    /* ---------------- 夹具 ---------------- */

    private long insertTask(long userId, String hash, String status, String scene, boolean withResult) {
        jdbc.update("INSERT INTO task (user_id, source_type, source_uri, content_hash, duration_sec, size_bytes, "
                        + "status, attempts, labels, favorite, display_name, scene, scene_confidence) "
                        + "VALUES (?, 'UPLOAD', ?, ?, 60, 1024, ?, 1, '[]', FALSE, ?, ?, 0.900)",
                userId, "s3://meetingnotes/tasks/" + userId + "/" + hash + ".wav", "hash-" + hash,
                status, "展示名-" + hash, scene);
        Long id = jdbc.queryForObject("SELECT id FROM task WHERE content_hash = ?", Long.class, "hash-" + hash);
        if (withResult) {
            jdbc.update("INSERT INTO task_result (task_id, transcript, transcript_punctuated, summary, todos, "
                            + "keywords, speaker_map, keypoints, segments, scene_output, ai_tier, template) "
                            + "VALUES (?, ?, ?, ?, '[{\"action\":\"跟进事项\",\"owner\":\"张三\","
                            + "\"deadline\":\"周五\",\"done\":false}]', '[]', '{}', "
                            + "'[{\"title\":\"要点\",\"detail\":\"说明\"}]', '[]', "
                            + "'{\"outline\":[\"一\"]}', 'EXTRACTIVE', 'meeting')",
                    id, SECRET_TRANSCRIPT, SECRET_TRANSCRIPT, "摘要-" + id);
        }
        return id;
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
                        + "scene_output TEXT, quiz TEXT, agent_candidates TEXT, ai_title TEXT, ai_tier VARCHAR(16), template VARCHAR(32), "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())",
                "CREATE TABLE dead_letter (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "task_id BIGINT, reason TEXT, payload TEXT, "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())",
                "CREATE TABLE usage_record (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "task_id BIGINT NOT NULL, user_id BIGINT NOT NULL, provider VARCHAR(64) NOT NULL, "
                        + "model VARCHAR(64) NOT NULL, kind VARCHAR(16) NOT NULL, units_in NUMERIC NOT NULL, "
                        + "units_out NUMERIC NOT NULL DEFAULT 0, unit_price_in NUMERIC NOT NULL, "
                        + "unit_price_out NUMERIC NOT NULL DEFAULT 0, amount_cny NUMERIC NOT NULL, "
                        + "funded_by VARCHAR(16) NOT NULL, estimated BOOLEAN NOT NULL DEFAULT FALSE, "
                        + "source VARCHAR(16) NOT NULL DEFAULT 'task', "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())"
        };
    }
}