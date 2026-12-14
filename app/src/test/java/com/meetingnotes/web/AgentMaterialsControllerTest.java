package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0 多选笔记：{@link AgentMaterialsController} 的只读列表（弹窗数据源）。
 *
 * <p>覆盖：只回当前用户 + DONE + 未软删；类型由既有字段派生（source_type 优先、UPLOAD 按扩展名）；
 * q 在标题/文件名/摘要上参数化匹配；非法 type/limit → 400；响应不含 transcript/正文。
 */
class AgentMaterialsControllerTest {

    private static final String URL = "jdbc:h2:mem:agent_materials;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER = 7L;
    private static final long OTHER_USER = 8L;

    private final ObjectMapper mapper = new ObjectMapper()
            .findAndRegisterModules()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
    private JdbcTemplate jdbc;
    private AgentMaterialsController controller;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("""
                CREATE TABLE task (
                    id BIGINT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    source_type VARCHAR(16) NOT NULL,
                    source_uri TEXT,
                    display_name VARCHAR(255),
                    deleted_at TIMESTAMP WITH TIME ZONE,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE task_result (
                    task_id BIGINT PRIMARY KEY,
                    summary TEXT,
                    ai_title TEXT
                )
                """);
        insert(1, USER, "DONE", "UPLOAD", "s3://bucket/tasks/1/会议录音.m4a", "周会纪要", null);
        insert(2, USER, "DONE", "PASTE", null, null, null);
        insert(3, USER, "DONE", "FETCH", "https://example.com/post", null, null);
        insert(4, USER, "DONE", "UPLOAD", "s3://bucket/tasks/4/截图.PNG", null, null);
        insert(5, USER, "DONE", "UPLOAD", "s3://bucket/tasks/5/方案.pdf", null, null);
        insert(6, USER, "RUNNING", "UPLOAD", "s3://bucket/tasks/6/run.m4a", null, null);
        insert(7, OTHER_USER, "DONE", "UPLOAD", "s3://bucket/tasks/7/other.m4a", null, null);
        insert(8, USER, "DONE", "UPLOAD", "s3://bucket/tasks/8/deleted.m4a", null, "2026-12-01T00:00:00Z");
        insert(9, USER, "DONE", "UPLOAD", "s3://bucket/tasks/9/UPPER.MP3", null, null);
        jdbc.update("INSERT INTO task_result (task_id, summary, ai_title) VALUES (1, ?, NULL)",
                "预算周五前出初稿，客户反馈要整理");
        jdbc.update("INSERT INTO task_result (task_id, summary, ai_title) VALUES (2, ?, ?)",
                "第一章：序列与极限", "课程笔记第一章");
        UserContext.set(USER);
        controller = new AgentMaterialsController(jdbc);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private void insert(long id, long userId, String status, String sourceType, String sourceUri,
                        String displayName, String deletedAt) {
        jdbc.update("INSERT INTO task (id, user_id, status, source_type, source_uri, display_name,"
                        + " deleted_at, created_at) VALUES (?, ?, ?, ?, ?, ?,"
                        + " CAST(? AS TIMESTAMP WITH TIME ZONE),"
                        + " TIMESTAMP WITH TIME ZONE '2026-12-10 10:00:00+08')",
                id, userId, status, sourceType, sourceUri, displayName, deletedAt);
    }

    private List<AgentMaterialsController.MaterialItem> items(String type, String q) {
        return controller.list(q, type, null).getBody().items();
    }

    private List<Long> ids(List<AgentMaterialsController.MaterialItem> items) {
        return items.stream().map(AgentMaterialsController.MaterialItem::id).toList();
    }

    private ApiException rejected(Executable call) {
        return assertThrows(ApiException.class, call);
    }

    /* ---------------- 范围与派生 ---------------- */

    @Test
    void listsOnlyOwnDoneAndNotDeletedMaterials() {
        List<Long> ids = ids(items(null, null));
        assertEquals(List.of(9L, 5L, 4L, 3L, 2L, 1L), ids, "只回自己 + DONE + 未软删，按创建时间倒序");
    }

    @Test
    void derivesTypeFromExistingFields() {
        assertEquals(List.of(9L, 1L), ids(items("audio", null)), "UPLOAD 的音频扩展名（大小写不敏感）");
        assertEquals(List.of(4L), ids(items("image", null)));
        assertEquals(List.of(3L), ids(items("link", null)));
        assertEquals(List.of(2L), ids(items("text", null)));
        assertEquals(List.of(5L), ids(items("document", null)));
    }

    @Test
    void titleFallsBackFromDisplayNameToAiTitleToFileName() {
        List<AgentMaterialsController.MaterialItem> all = items(null, null);
        AgentMaterialsController.MaterialItem meeting = byId(all, 1);
        assertEquals("周会纪要", meeting.title());
        assertEquals("预算周五前出初稿，客户反馈要整理", meeting.summary());
        assertEquals("课程笔记第一章", byId(all, 2).title());
        assertEquals("方案.pdf", byId(all, 5).title(), "没有标题时用文件名，不编内容");
        assertNull(byId(all, 5).summary());
        assertTrue(meeting.createdAt() != null, "created_at 必须原样返回");
    }

    @Test
    void searchMatchesTitleFileNameAndSummary() {
        assertEquals(List.of(1L), ids(items(null, "周会")));
        assertEquals(List.of(5L), ids(items(null, "方案.pdf")));
        assertEquals(List.of(1L), ids(items(null, "客户反馈")));
        assertEquals(List.of(2L), ids(items(null, "序列")));
        assertTrue(items(null, "不存在的关键词").isEmpty());
    }

    @Test
    void searchAndTypeFilterCombine() {
        assertEquals(List.of(5L), ids(items("document", "方案")));
        assertTrue(items("audio", "方案").isEmpty());
    }

    /* ---------------- 入参校验 ---------------- */

    @Test
    void rejectsUnknownTypeAndBadLimit() {
        assertEquals("INVALID_PARAM", rejected(() -> controller.list(null, "video", null)).getCode());
        assertEquals("INVALID_PARAM", rejected(() -> controller.list(null, null, "0")).getCode());
        assertEquals("INVALID_PARAM", rejected(() -> controller.list(null, null, "101")).getCode());
        assertEquals("INVALID_PARAM", rejected(() -> controller.list(null, null, "abc")).getCode());
        assertEquals("INVALID_PARAM", rejected(() -> controller.list("x".repeat(101), null, null)).getCode());
    }

    @Test
    void limitIsApplied() {
        jdbc.update("DELETE FROM task");
        jdbc.update("DELETE FROM task_result");
        for (int i = 1; i <= 5; i++) {
            insert(i, USER, "DONE", "PASTE", null, "材料" + i, null);
        }
        assertEquals(3, controller.list(null, null, "3").getBody().items().size());
        assertEquals(5, controller.list(null, null, "100").getBody().items().size());
    }

    /* ---------------- 白名单：不泄露正文 ---------------- */

    @Test
    void responseNeverCarriesTranscriptOrUnlistedFields() {
        JsonNode json = mapper.valueToTree(controller.list(null, null, null).getBody());
        JsonNode first = json.get("items").get(0);
        for (String field : List.of("id", "title", "summary", "type", "created_at")) {
            assertTrue(first.has(field), "缺少白名单字段 " + field);
        }
        assertEquals(5, first.size(), "只允许 5 个字段，实际 " + first);
        assertTrue(!json.toString().contains("transcript"), "不得出现 transcript");
    }

    private static AgentMaterialsController.MaterialItem byId(
            List<AgentMaterialsController.MaterialItem> items, long id) {
        return items.stream().filter(item -> item.id() == id).findFirst().orElseThrow();
    }
}