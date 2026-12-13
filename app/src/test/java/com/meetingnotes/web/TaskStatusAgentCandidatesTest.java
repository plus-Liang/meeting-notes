package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P5-C6：任务详情新增 {@code agent_candidates} 键（只增、末尾、旧键顺序不变）。
 *
 * <p>H2 夹具把 jsonb 列建成 TEXT（与 C1 测试同口径），验证 SQL 方向、字段集合与解析；
 * 真 PostgreSQL 的 JSONB 行为由隔离栈 curl 覆盖。
 */
class TaskStatusAgentCandidatesTest {

    private static final String URL = "jdbc:h2:mem:taskstatuscandidates;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER = 1L;

    private JdbcTemplate jdbc;
    private TaskStatusAssembler assembler;
    private ObjectMapper snaky;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        for (String ddl : schema()) {
            jdbc.execute(ddl);
        }
        jdbc.update("INSERT INTO app_user (id, username) VALUES (1, 'admin')");
        ObjectMapper mapper = new ObjectMapper();
        assembler = new TaskStatusAssembler(jdbc, mapper);
        snaky = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .build();
    }

    @Test
    void detailHasThirtyThreeKeysWithAgentCandidatesLast() throws Exception {
        long id = insertTask("candidates", "{\"sessions\":{\"s1\":{\"items\":["
                + "{\"agent_item_id\":\"a1\",\"who\":\"张三\",\"what\":\"提交预算\",\"when\":\"周五\","
                + "\"source_turn\":1,\"source_task_id\":null,\"confidence\":0.9},"
                + "{\"agent_item_id\":\"a2\",\"who\":null,\"what\":\"整理清单\",\"when\":null,"
                + "\"source_turn\":null,\"source_task_id\":\"7\",\"confidence\":0.7}]}}}}");

        TaskStatusResponse response = assembler.assemble(id, USER);
        JsonNode json = snaky.readTree(snaky.writeValueAsString(response));

        List<String> names = new ArrayList<>();
        Iterator<String> it = json.fieldNames();
        it.forEachRemaining(names::add);
        assertEquals(35, names.size(), "33 键 + P6 卡片 ai_title/updated_at = 35 键");
        assertEquals("updated_at", names.get(names.size() - 1), "新键只增在末尾");
        assertEquals("ai_title", names.get(names.size() - 2), "P6 卡片两键按 record 声明序追加");
        assertEquals("agent_candidates", names.get(names.size() - 3), "旧最后一键顺序不变");
        assertEquals(2, json.path("agent_candidates").size());
        assertEquals("a1", json.path("agent_candidates").get(0).path("agent_item_id").asText());
        assertEquals("提交预算", json.path("agent_candidates").get(0).path("what").asText());
        assertEquals(1, json.path("agent_candidates").get(0).path("source_turn").asInt());
    }

    @Test
    void noCandidatesIsNullNotNullEmptyArray() throws Exception {
        long id = insertTask("none", null);
        TaskStatusResponse response = assembler.assemble(id, USER);
        assertNull(response.agentCandidates(), "无候选 → null（不是空数组）");
        JsonNode json = snaky.readTree(snaky.writeValueAsString(response));
        assertTrue(json.path("agent_candidates").isNull());
    }

    @Test
    void otherUsersTaskIs404() {
        long id = insertTask("other", null);
        ApiException e = assertThrows(ApiException.class, () -> assembler.assemble(id, 99L));
        assertEquals(404, e.getStatus());
    }

    private long insertTask(String hash, String candidates) {
        jdbc.update("INSERT INTO task (user_id, source_type, source_uri, content_hash, duration_sec, size_bytes, "
                        + "status, attempts, labels, favorite, display_name, scene, scene_confidence) "
                        + "VALUES (?, 'PASTE', ?, ?, NULL, NULL, 'DONE', 0, '[]', FALSE, ?, 'meeting', 0.900)",
                USER, "s3://meetingnotes/tasks/" + hash + ".txt", "hash-" + hash, "展示名-" + hash);
        Long id = jdbc.queryForObject("SELECT id FROM task WHERE content_hash = ?", Long.class, "hash-" + hash);
        jdbc.update("INSERT INTO task_result (task_id, summary, todos, keywords, keypoints, ai_tier, template, "
                        + "agent_candidates) VALUES (?, '摘要', '[]', '[]', '[]', 'EXTRACTIVE', 'meeting', ?)",
                id, candidates);
        return id;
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
                        + "scene_output TEXT, quiz TEXT, agent_candidates TEXT, ai_title TEXT, ai_tier VARCHAR(16), "
                        + "template VARCHAR(32), created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())",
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