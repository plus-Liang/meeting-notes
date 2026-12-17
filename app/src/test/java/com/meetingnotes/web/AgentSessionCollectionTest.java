package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.quota.QuotaGuard;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P3a：{@link AgentSessionController} 的**集合提问**路径（H2 MODE=PostgreSQL 跑真实成员解析 SQL）。
 *
 * <p>契约：{@code collection_id} 与 {@code material_ids}/{@code task_id} 三选一；
 * 集合解析为「最近加入的 5 条本人 DONE 未软删材料」，再走 P0 多选同一路径；
 * 非本人/不存在/已软删集合 → 404；集合可用成员为空 → 409；输入/额度顺序与旧路径一致。
 */
@ExtendWith(MockitoExtension.class)
class AgentSessionCollectionTest {

    private static final String URL = "jdbc:h2:mem:agent_collection;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER = 7L;
    private static final long OTHER_USER = 8L;
    private static final String SESSION = "6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c";
    private static final String QUESTION = "这个集合里的材料有哪些共同行动项？";

    private final ObjectMapper mapper = new ObjectMapper();

    @Mock
    private AgentProxyClient proxy;
    @Mock
    private QuotaGuard quotaGuard;
    @Mock
    private HttpServletRequest request;

    private JdbcTemplate jdbc;
    private AgentSessionController controller;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("""
                CREATE TABLE task (
                    id BIGINT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    deleted_at TIMESTAMP WITH TIME ZONE
                )
                """);
        jdbc.execute("""
                CREATE TABLE note_collection (
                    id BIGSERIAL PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    name TEXT NOT NULL,
                    description TEXT,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    deleted_at TIMESTAMP WITH TIME ZONE
                )
                """);
        jdbc.execute("""
                CREATE TABLE note_collection_item (
                    id BIGSERIAL PRIMARY KEY,
                    collection_id BIGINT NOT NULL,
                    task_id BIGINT NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    CONSTRAINT uq_note_collection_item_pair UNIQUE (collection_id, task_id)
                )
                """);
        for (long id = 951; id <= 957; id++) {
            insertTask(id, USER, "DONE", false);
        }
        insertTask(958, USER, "RUNNING", false);
        insertTask(959, OTHER_USER, "DONE", false);
        insertTask(960, USER, "DONE", true);
        UserContext.set(USER);
        controller = new AgentSessionController(proxy, quotaGuard, jdbc);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /* ---------------- 夹具 ---------------- */

    private void insertTask(long id, long userId, String status, boolean deleted) {
        jdbc.update("INSERT INTO task (id, user_id, status, deleted_at) VALUES (?, ?, ?, "
                        + (deleted ? "CURRENT_TIMESTAMP" : "NULL") + ")",
                id, userId, status);
    }

    private long insertCollection(long userId, boolean deleted) {
        jdbc.update("INSERT INTO note_collection (user_id, name, deleted_at) VALUES (?, '集合', "
                + (deleted ? "CURRENT_TIMESTAMP" : "NULL") + ")", userId);
        return jdbc.queryForObject("SELECT MAX(id) FROM note_collection WHERE user_id = ?",
                Long.class, userId);
    }

    private void insertItem(long collectionId, long taskId, String createdAt) {
        jdbc.update("INSERT INTO note_collection_item (collection_id, task_id, created_at) "
                        + "VALUES (?, ?, ?)",
                collectionId, taskId, java.sql.Timestamp.valueOf(createdAt));
    }

    private JsonNode body(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private AgentSessionView session() {
        return AgentSessionView.from(body("{\"session_id\":\"" + SESSION
                + "\",\"status\":\"queued\",\"reused\":false,\"attempt\":1,\"goal\":\"ask\"}"));
    }

    private void unlimitedQuota() {
        when(quotaGuard.status(USER)).thenReturn(new QuotaGuard.Status("free", null, null,
                new QuotaGuard.AgentMeter(3L, null, null), null));
    }

    private ApiException rejected(int status, String code, Executable call) {
        ApiException e = assertThrows(ApiException.class, call);
        assertEquals(status, e.getStatus(), "HTTP 状态");
        assertEquals(code, e.getCode(), "错误码");
        return e;
    }

    private JsonNode ask(long collectionId) {
        return body("{\"collection_id\":" + collectionId + ",\"question\":\"" + QUESTION + "\"}");
    }

    /* ---------------- 解析：最近 5 条 DONE ---------------- */

    @Test
    void resolvesLatestFiveDoneMembersAndForwardsAsMulti() {
        long collectionId = insertCollection(USER, false);
        for (long id = 951; id <= 957; id++) {
            insertItem(collectionId, id, "2026-12-01 10:00:0" + (id - 950));
        }
        unlimitedQuota();
        when(proxy.createMulti(USER, List.of(957L, 956L, 955L, 954L, 953L), QUESTION))
                .thenReturn(session());

        ResponseEntity<?> response = controller.create(ask(collectionId), request);

        assertEquals(202, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertNotNull(response.getBody());
        verify(proxy).createMulti(USER, List.of(957L, 956L, 955L, 954L, 953L), QUESTION);
    }

    @Test
    void resolutionSkipsNonDoneDeletedAndForeignMembers() {
        long collectionId = insertCollection(USER, false);
        insertItem(collectionId, 951, "2026-12-01 10:00:01");
        insertItem(collectionId, 958, "2026-12-01 10:00:02"); // RUNNING
        insertItem(collectionId, 959, "2026-12-01 10:00:03"); // 他人
        insertItem(collectionId, 960, "2026-12-01 10:00:04"); // 软删
        unlimitedQuota();
        when(proxy.createMulti(USER, List.of(951L), QUESTION)).thenReturn(session());

        assertEquals(202, controller.create(ask(collectionId), request).getStatusCode().value());
        verify(proxy).createMulti(USER, List.of(951L), QUESTION);
    }

    @Test
    void numericStringCollectionIdIsAccepted() {
        long collectionId = insertCollection(USER, false);
        insertItem(collectionId, 951, "2026-12-01 10:00:01");
        unlimitedQuota();
        when(proxy.createMulti(USER, List.of(951L), QUESTION)).thenReturn(session());

        ResponseEntity<?> response = controller.create(body("{\"collection_id\":\"" + collectionId
                + "\",\"question\":\"" + QUESTION + "\",\"goal\":\"ask\"}"), request);

        assertEquals(202, response.getStatusCode().value());
    }

    /* ---------------- 404 / 409 ---------------- */

    @Test
    void foreignMissingOrSoftDeletedCollectionIsNotFound() {
        long foreign = insertCollection(OTHER_USER, false);
        insertItem(foreign, 959, "2026-12-01 10:00:01");
        long deleted = insertCollection(USER, true);
        insertItem(deleted, 951, "2026-12-01 10:00:01");

        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.create(ask(foreign), request));
        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.create(ask(9999), request));
        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.create(ask(deleted), request));
        verifyNoInteractions(proxy);
    }

    @Test
    void emptyOrAllInvalidCollectionIsConflictWithFrozenCopy() {
        long empty = insertCollection(USER, false);
        long invalid = insertCollection(USER, false);
        insertItem(invalid, 958, "2026-12-01 10:00:01"); // RUNNING

        ApiException e = rejected(409, "COLLECTION_EMPTY",
                () -> controller.create(ask(empty), request));
        assertEquals("这个笔记集里还没有已完成的材料", e.getMessage());
        rejected(409, "COLLECTION_EMPTY", () -> controller.create(ask(invalid), request));
        verifyNoInteractions(proxy);
    }

    /* ---------------- 输入形状 ---------------- */

    @Test
    void rejectsMixedShapesMissingQuestionAndUnknownKeys() {
        long collectionId = insertCollection(USER, false);
        insertItem(collectionId, 951, "2026-12-01 10:00:01");

        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"collection_id\":" + collectionId + ",\"material_ids\":[951],\"question\":\"" + QUESTION + "\"}"),
                request));
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"collection_id\":" + collectionId + ",\"task_id\":951,\"question\":\"" + QUESTION + "\"}"),
                request));
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"collection_id\":" + collectionId + "}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"collection_id\":" + collectionId + ",\"question\":\"   \"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"collection_id\":" + collectionId + ",\"question\":\"" + "问".repeat(501) + "\"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"collection_id\":" + collectionId + ",\"question\":\"" + QUESTION + "\",\"goal\":\"weekly\"}"),
                request));
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"collection_id\":" + collectionId + ",\"question\":\"" + QUESTION + "\",\"user_id\":7}"),
                request));
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"collection_id\":\"abc\",\"question\":\"" + QUESTION + "\"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"collection_id\":0,\"question\":\"" + QUESTION + "\"}"), request));
        verifyNoInteractions(proxy);
    }

    /* ---------------- 额度顺序 ---------------- */

    @Test
    void quotaIsCheckedAfterCollectionResolution() {
        long collectionId = insertCollection(USER, false);
        insertItem(collectionId, 951, "2026-12-01 10:00:01");
        when(quotaGuard.status(USER)).thenReturn(new QuotaGuard.Status("free", null, null,
                new QuotaGuard.AgentMeter(30L, 30L, 0L), null));

        rejected(429, "AGENT_QUOTA_EXCEEDED", () -> controller.create(ask(collectionId), request));

        long foreign = insertCollection(OTHER_USER, false);
        insertItem(foreign, 959, "2026-12-01 10:00:01");
        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.create(ask(foreign), request));
        verifyNoInteractions(proxy);
    }

    /* ---------------- 旧路径回归（同一 controller 上单材料/多选不回归） ---------------- */

    @Test
    void singleAndMultiPathsStillWorkWithCollectionTablesPresent() {
        unlimitedQuota();
        when(proxy.create(USER, 951L, "action_items")).thenReturn(session());
        assertEquals(202, controller.create(body("{\"task_id\":951,\"goal\":\"action_items\"}"),
                request).getStatusCode().value());

        when(proxy.createAutoHints(USER, QUESTION, List.of(951L, 952L), null)).thenReturn(session());
        assertEquals(202, controller.create(body("{\"material_ids\":[951,952],\"question\":\""
                + QUESTION + "\",\"goal\":\"ask\"}"), request).getStatusCode().value());

        verify(proxy).create(USER, 951L, "action_items");
        verify(proxy).createAutoHints(USER, QUESTION, List.of(951L, 952L), null);
    }
}