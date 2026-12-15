package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3a：{@link CollectionController} 的**真实 DB 行为**（H2 MODE=PostgreSQL，执行与生产同一段 SQL）。
 *
 * <p>覆盖：新建/改名/软删、name 1..40 与 description ≤200 边界、列表 item_count 只数可用成员、
 * 用户隔离（列表/详情/改/删/加成员全部按 user_id）、重复添加跳过、任一材料非法则一条都不加、
 * 移除成员、软删后列表与详情都看不见、请求体白名单（含 user_id 必拒）。
 */
class CollectionControllerTest {

    private static final String URL = "jdbc:h2:mem:collections;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER = 7L;
    private static final long OTHER_USER = 8L;
    private static final long AUDIO_DONE = 951L;
    private static final long DOC_DONE = 952L;
    private static final long RUNNING = 953L;
    private static final long DELETED = 954L;
    private static final long OTHER_DONE = 955L;

    private final ObjectMapper mapper = new ObjectMapper();

    private JdbcTemplate jdbc;
    private CollectionController controller;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("""
                CREATE TABLE task (
                    id BIGINT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    deleted_at TIMESTAMP WITH TIME ZONE,
                    display_name TEXT,
                    source_type VARCHAR(16),
                    source_uri TEXT,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("CREATE TABLE task_result (task_id BIGINT PRIMARY KEY, ai_title TEXT, summary TEXT)");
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
        insertTask(AUDIO_DONE, USER, "DONE", null, "会议一", "RECORD", "s3://audio/one.m4a");
        insertTask(DOC_DONE, USER, "DONE", null, null, "UPLOAD", "s3://docs/report.pdf");
        insertTask(RUNNING, USER, "RUNNING", null, "转写中", "PASTE", null);
        insertTask(DELETED, USER, "DONE", "CURRENT_TIMESTAMP", "已删材料", "PASTE", null);
        insertTask(OTHER_DONE, OTHER_USER, "DONE", null, "他人材料", "RECORD", "s3://audio/other.m4a");
        jdbc.update("INSERT INTO task_result (task_id, ai_title, summary) VALUES (?, ?, ?)",
                AUDIO_DONE, "AI 标题一", "会议一的摘要");
        jdbc.update("INSERT INTO task_result (task_id, ai_title, summary) VALUES (?, ?, ?)",
                DOC_DONE, null, "报告的摘要");
        UserContext.set(USER);
        controller = new CollectionController(new CollectionStore(jdbc));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /* ---------------- 夹具 ---------------- */

    private void insertTask(long id, long userId, String status, String deletedAt,
                            String displayName, String sourceType, String sourceUri) {
        jdbc.update("INSERT INTO task (id, user_id, status, deleted_at, display_name, source_type, source_uri) "
                        + "VALUES (?, ?, ?, " + (deletedAt == null ? "NULL" : deletedAt) + ", ?, ?, ?)",
                id, userId, status, displayName, sourceType, sourceUri);
    }

    private JsonNode body(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private ApiException rejected(int status, String code, Executable call) {
        ApiException e = assertThrows(ApiException.class, call);
        assertEquals(status, e.getStatus(), "HTTP 状态");
        assertEquals(code, e.getCode(), "错误码");
        return e;
    }

    private CollectionView.Item createCollection(String name) {
        return (CollectionView.Item) controller.create(body("{\"name\":\"" + name + "\"}")).getBody();
    }

    private CollectionView.Detail detail(long id) {
        return (CollectionView.Detail) controller.get(String.valueOf(id)).getBody();
    }

    private CollectionView.AddResult add(long collectionId, long... taskIds) {
        StringBuilder json = new StringBuilder("{\"task_ids\":[");
        for (int i = 0; i < taskIds.length; i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append(taskIds[i]);
        }
        json.append("]}");
        return (CollectionView.AddResult) controller.addItems(String.valueOf(collectionId),
                body(json.toString())).getBody();
    }

    private void insertMember(long collectionId, long taskId, String createdAt) {
        jdbc.update("INSERT INTO note_collection_item (collection_id, task_id, created_at) "
                + "VALUES (?, ?, " + (createdAt == null ? "CURRENT_TIMESTAMP" : "?") + ")",
                createdAt == null
                        ? new Object[]{collectionId, taskId}
                        : new Object[]{collectionId, taskId, java.sql.Timestamp.valueOf(createdAt)});
    }

    /* ---------------- 新建 / 字段边界 ---------------- */

    @Test
    void createTrimsNameAndReturns201WithZeroCount() {
        ResponseEntity<?> response = controller.create(body(
                "{\"name\":\"  客户会议  \",\"description\":\"  长期复盘用  \"}"));

        assertEquals(201, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        CollectionView.Item item = (CollectionView.Item) response.getBody();
        assertNotNull(item);
        assertEquals("客户会议", item.name());
        assertEquals("长期复盘用", item.description());
        assertEquals(0L, item.itemCount());
        assertNotNull(item.createdAt());
        assertNotNull(item.updatedAt());
    }

    @Test
    void createRejectsUnknownKeysAndNameDescriptionBoundaries() {
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"name\":\"集合\",\"user_id\":7}")));
        rejected(400, "INVALID_PARAM", () -> controller.create(body("{\"name\":\"\"}")));
        rejected(400, "INVALID_PARAM", () -> controller.create(body("{\"name\":\"   \"}")));
        rejected(400, "INVALID_PARAM", () -> controller.create(body("{\"name\":\"" + "题".repeat(41) + "\"}")));
        rejected(400, "INVALID_PARAM", () -> controller.create(body("{\"name\":123}")));
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"name\":\"合法\",\"description\":\"" + "描".repeat(201) + "\"}")));
        rejected(400, "INVALID_PARAM", () -> controller.create(null));

        assertEquals("题".repeat(40),
                ((CollectionView.Item) controller.create(body(
                        "{\"name\":\"" + "题".repeat(40) + "\"}")).getBody()).name(),
                "40 字边界必须通过");
    }

    /* ---------------- 列表：隔离 / item_count / 搜索 ---------------- */

    @Test
    void listCountsOnlyUsableMembersAndHidesOtherUsers() {
        CollectionView.Item mine = createCollection("我的集合");
        Long otherId = insertOtherCollection("他人的集合");
        add(mine.id(), AUDIO_DONE, DOC_DONE);

        CollectionView.Page page = (CollectionView.Page) controller.list(null, null).getBody();
        assertNotNull(page);
        assertEquals(1, page.items().size(), "只返回本人集合");
        assertEquals(2L, page.items().get(0).itemCount());

        jdbc.update("UPDATE task SET status = 'RUNNING' WHERE id = ?", DOC_DONE);
        jdbc.update("UPDATE task SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", AUDIO_DONE);
        CollectionView.Page after = (CollectionView.Page) controller.list(null, null).getBody();
        assertEquals(0L, after.items().get(0).itemCount(),
                "材料重跑/软删后 item_count 自然减少（与详情/Agent 同口径）");

        jdbc.update("UPDATE note_collection SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", otherId);
        jdbc.update("UPDATE note_collection SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", mine.id());
        assertEquals(0, ((CollectionView.Page) controller.list(null, null).getBody()).items().size(),
                "软删集合不出现在列表");
    }

    @Test
    void listSupportsSearchAndLimitBoundaries() {
        createCollection("客户会议");
        createCollection("周会");
        CollectionView.Page all = (CollectionView.Page) controller.list(null, null).getBody();
        assertEquals(2, all.items().size());

        CollectionView.Page hit = (CollectionView.Page) controller.list(null, "客户").getBody();
        assertEquals(1, hit.items().size());
        assertEquals("客户会议", hit.items().get(0).name());
        assertEquals(0, ((CollectionView.Page) controller.list(null, "不存在的词").getBody()).items().size());

        rejected(400, "INVALID_PARAM", () -> controller.list("0", null));
        rejected(400, "INVALID_PARAM", () -> controller.list("51", null));
        rejected(400, "INVALID_PARAM", () -> controller.list("abc", null));
        rejected(400, "INVALID_PARAM", () -> controller.list("20", "x".repeat(101)));
    }

    /* ---------------- 详情 ---------------- */

    @Test
    void detailReturnsMaterialWhitelistFieldsAndFiltersUnusableMembers() {
        CollectionView.Item item = createCollection("详情集合");
        /* 成员加入顺序：doc(10:00) → audio(11:00) → 失效材料(12:00)；失效材料不返回。 */
        insertMember(item.id(), DOC_DONE, "2026-12-01 10:00:00");
        insertMember(item.id(), AUDIO_DONE, "2026-12-01 11:00:00");
        insertMember(item.id(), DELETED, "2026-12-01 12:00:00");

        CollectionView.Detail detail = detail(item.id());
        assertEquals(item.id(), detail.id());
        assertEquals("详情集合", detail.name());
        assertEquals(2, detail.items().size(), "软删材料不出现在详情");
        assertEquals(2L, detail.itemCount());
        CollectionView.MaterialItem audio = detail.items().get(0);
        assertEquals(AUDIO_DONE, audio.id(), "按加入集合时间倒序");
        assertEquals("会议一", audio.title(), "标题优先 display_name");
        assertEquals("会议一的摘要", audio.summary());
        assertEquals("audio", audio.type(), "RECORD → audio");
        assertNotNull(audio.updatedAt());

        jdbc.update("UPDATE task SET status = 'RUNNING' WHERE id IN (?, ?)", AUDIO_DONE, DOC_DONE);
        assertEquals(0, detail(item.id()).items().size());
        assertEquals(0L, detail(item.id()).itemCount());
    }

    @Test
    void detailDerivesTitleAndTypeAndHidesForeignCollection() {
        CollectionView.Item item = createCollection("派生字段");
        add(item.id(), DOC_DONE);
        CollectionView.MaterialItem doc = detail(item.id()).items().get(0);
        assertEquals("report.pdf", doc.title(), "无 display_name/ai_title → 文件名");
        assertEquals("document", doc.type(), ".pdf → document");
        assertEquals("报告的摘要", doc.summary());

        CollectionView.Item other = createOtherCollectionWithUser(OTHER_USER, "他人集合");
        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.get(String.valueOf(other.id())));
        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.get("abc"));
        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.get("0"));
    }

    /* ---------------- 改名 / 软删 ---------------- */

    @Test
    void patchRenamesAndClearsDescriptionWithoutTouchingOtherFields() {
        CollectionView.Item item = createCollection("旧名");
        ResponseEntity<?> renamed = controller.update(String.valueOf(item.id()),
                body("{\"name\":\"  新名  \",\"description\":\"说明\"}"));
        assertEquals(200, renamed.getStatusCode().value());
        CollectionView.Item afterRename = (CollectionView.Item) renamed.getBody();
        assertEquals("新名", afterRename.name());
        assertEquals("说明", afterRename.description());

        CollectionView.Item afterClear = (CollectionView.Item) controller.update(
                String.valueOf(item.id()), body("{\"description\":\"   \"}")).getBody();
        assertEquals("新名", afterClear.name(), "未传 name 时保持原值");
        assertNull(afterClear.description(), "空描述 → NULL");

        rejected(400, "INVALID_PARAM", () -> controller.update(String.valueOf(item.id()), body("{}")));
        rejected(400, "INVALID_PARAM", () -> controller.update(String.valueOf(item.id()),
                body("{\"user_id\":7}")));
        rejected(400, "INVALID_PARAM", () -> controller.update(String.valueOf(item.id()),
                body("{\"name\":\"\"}")));

        CollectionView.Item other = createOtherCollectionWithUser(OTHER_USER, "他人集合");
        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.update(
                String.valueOf(other.id()), body("{\"name\":\"越权\"}")));
    }

    @Test
    void softDeleteHidesCollectionFromListAndDetailAndIsNotRepeatable() {
        CollectionView.Item item = createCollection("要删的");
        ResponseEntity<?> deleted = controller.delete(String.valueOf(item.id()));
        assertEquals(200, deleted.getStatusCode().value());
        assertTrue(((CollectionView.Deleted) deleted.getBody()).deleted());
        assertEquals(0, ((CollectionView.Page) controller.list(null, null).getBody()).items().size());
        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.get(String.valueOf(item.id())));
        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.delete(String.valueOf(item.id())));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM note_collection WHERE id = ?",
                Integer.class, item.id()), "软删不物理删行");
    }

    /* ---------------- 加成员：全部合法才加 / 重复跳过 ---------------- */

    @Test
    void addItemsIsAllOrNothingWhenAnyMaterialIsInvalid() {
        CollectionView.Item item = createCollection("添加");
        ApiException notDone = rejected(409, "TASK_NOT_DONE",
                () -> add(item.id(), AUDIO_DONE, RUNNING));
        assertEquals("这条材料还没处理完，完成后再让 Agent 分析", notDone.getMessage());
        assertEquals(0L, detail(item.id()).itemCount(), "任一未完成 → 一条都不加");

        rejected(404, "TASK_NOT_FOUND", () -> add(item.id(), AUDIO_DONE, OTHER_DONE));
        rejected(404, "TASK_NOT_FOUND", () -> add(item.id(), AUDIO_DONE, DELETED));
        rejected(404, "TASK_NOT_FOUND", () -> add(item.id(), AUDIO_DONE, 9999L));
        assertEquals(0L, detail(item.id()).itemCount(), "任一非法 → 一条都不加");

        CollectionView.AddResult first = add(item.id(), AUDIO_DONE, DOC_DONE);
        assertEquals(2, first.added());
        assertEquals(0, first.skipped());
        assertEquals(2L, first.itemCount());

        CollectionView.AddResult again = add(item.id(), AUDIO_DONE, DOC_DONE);
        assertEquals(0, again.added(), "已存在成员重复跳过");
        assertEquals(2, again.skipped());
        assertEquals(2L, again.itemCount());
        assertEquals(2, detail(item.id()).items().size(), "重复添加不产生重复行");
    }

    @Test
    void addItemsRejectsBadShapesAndForeignCollection() {
        CollectionView.Item item = createCollection("形状");
        rejected(400, "INVALID_PARAM", () -> controller.addItems(String.valueOf(item.id()),
                body("{\"task_ids\":[]}")));
        rejected(400, "INVALID_PARAM", () -> controller.addItems(String.valueOf(item.id()),
                body("{\"task_ids\":[951,0]}")));
        rejected(400, "INVALID_PARAM", () -> controller.addItems(String.valueOf(item.id()),
                body("{\"task_ids\":[\"abc\"]}")));
        rejected(400, "INVALID_PARAM", () -> controller.addItems(String.valueOf(item.id()),
                body("{\"task_ids\":[951],\"user_id\":7}")));
        StringBuilder many = new StringBuilder("{\"task_ids\":[");
        for (int i = 0; i < 51; i++) {
            if (i > 0) {
                many.append(',');
            }
            many.append(951 + i);
        }
        many.append("]}");
        rejected(400, "INVALID_PARAM", () -> controller.addItems(String.valueOf(item.id()),
                body(many.toString())));

        CollectionView.Item other = createOtherCollectionWithUser(OTHER_USER, "他人集合");
        rejected(404, "COLLECTION_NOT_FOUND", () -> add(other.id(), AUDIO_DONE));
    }

    /* ---------------- 移除成员 ---------------- */

    @Test
    void removeItemDeletesMembershipAndRejectsUnknown() {
        CollectionView.Item item = createCollection("移除");
        add(item.id(), AUDIO_DONE);
        ResponseEntity<?> removed = controller.removeItem(String.valueOf(item.id()), String.valueOf(AUDIO_DONE));
        assertEquals(200, removed.getStatusCode().value());
        assertTrue(((CollectionView.Deleted) removed.getBody()).deleted());
        assertEquals(0L, detail(item.id()).itemCount());

        rejected(404, "TASK_NOT_FOUND", () -> controller.removeItem(
                String.valueOf(item.id()), String.valueOf(AUDIO_DONE)));
        rejected(404, "TASK_NOT_FOUND", () -> controller.removeItem(
                String.valueOf(item.id()), "abc"));
        CollectionView.Item other = createOtherCollectionWithUser(OTHER_USER, "他人集合");
        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.removeItem(
                String.valueOf(other.id()), String.valueOf(AUDIO_DONE)));
        rejected(404, "COLLECTION_NOT_FOUND", () -> controller.removeItem("9999", "951"));
    }

    /* ---------------- 列表顺序 / 更新语义 ---------------- */

    @Test
    void listOrdersByUpdatedAtDescAndTouchingItemsMovesCollectionUp() {
        CollectionView.Item first = createCollection("先建");
        CollectionView.Item second = createCollection("后建");
        /* 固定时间，避免同一毫秒内 now() 让断言抖动 */
        jdbc.update("UPDATE note_collection SET updated_at = TIMESTAMP WITH TIME ZONE "
                + "'2026-12-01 10:00:00+08:00' WHERE id = ?", first.id());
        jdbc.update("UPDATE note_collection SET updated_at = TIMESTAMP WITH TIME ZONE "
                + "'2026-12-01 11:00:00+08:00' WHERE id = ?", second.id());
        CollectionView.Page page = (CollectionView.Page) controller.list(null, null).getBody();
        assertEquals(List.of(second.id(), first.id()),
                page.items().stream().map(CollectionView.Item::id).toList(),
                "updated_at 倒序，id 兜底");

        add(first.id(), AUDIO_DONE);
        CollectionView.Page afterTouch = (CollectionView.Page) controller.list(null, null).getBody();
        assertEquals(first.id(), afterTouch.items().get(0).id(), "加材料会更新 updated_at");
        assertFalse(afterTouch.items().get(0).updatedAt().isBefore(afterTouch.items().get(1).updatedAt()));
    }

    /* ---------------- 辅助 ---------------- */

    private CollectionView.Item createOtherCollectionWithUser(long userId, String name) {
        long saved = UserContext.current();
        try {
            UserContext.set(userId);
            return createCollection(name);
        } finally {
            UserContext.set(saved);
        }
    }

    private Long insertOtherCollection(String name) {
        jdbc.update("INSERT INTO note_collection (user_id, name) VALUES (?, ?)", OTHER_USER, name);
        return jdbc.queryForObject("SELECT MAX(id) FROM note_collection WHERE user_id = ?",
                Long.class, OTHER_USER);
    }
}