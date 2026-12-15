package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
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

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * P6-WRITEBACK：{@link AgentSummaryWritebackController} 的**真实 DB 行为**。
 *
 * <p>H2 {@code MODE=PostgreSQL} + {@code CREATE DOMAIN jsonb AS JSON}：读写走生产同一段 SQL
 * （{@code ?::jsonb} / {@code FOR UPDATE}），不是测试副本；H2 会把 JSON 参数存成字符串包装，
 * 读路径（{@link AgentSummaryWritebackService#parseTodos}）多解一层，与生产语义一致。
 *
 * <p>覆盖：只 append 不覆盖、what+who+when 去重、重复调用跳过、版本冲突 409 不写、
 * 非 DONE 409、跨用户/软删 404、未勾选 400、行动项不属于卡 400、未知键 400、
 * 新待办 source/confirmation 字段、who/what/when/evidence/source_task_id 保留、
 * 不新建任务/不改任务元数据、控制器不依赖 B（{@link AgentProxyClient}）。
 */
@ExtendWith(MockitoExtension.class)
class AgentSummaryWritebackControllerTest {

    private static final String URL = "jdbc:h2:mem:agent_summary_writeback;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER = 7L;
    private static final long OTHER_USER = 8L;
    private static final long TASK = 951L;
    private static final long OTHER_TASK = 952L;
    private static final OffsetDateTime TASK_UPDATED =
            OffsetDateTime.parse("2026-12-14T08:26:25.602749+08:00");

    private static final String EXISTING_TODOS = "["
            + "{\"action\":\"推进渠道拆分\",\"owner\":\"周会\",\"deadline\":\"周三周四\"},"
            + "{\"action\":\"提交直播预告文案\",\"owner\":\"王五\",\"deadline\":\"周五前\"},"
            + "{\"action\":\"把方案发到群里\",\"owner\":\"张三\",\"deadline\":\"明天下午三点前\"},"
            + "{\"action\":\"整理附件\",\"owner\":\"李四\",\"deadline\":null}]";

    private final ObjectMapper mapper = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .addModule(new JavaTimeModule())
            .build();

    @Mock
    private HttpServletRequest request;

    private JdbcTemplate jdbc;
    private AgentSummaryCardStore store;
    private AgentSummaryWritebackController controller;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE DOMAIN jsonb AS JSON");
        jdbc.execute("""
                CREATE TABLE agent_summary_card (
                    id BIGSERIAL PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    title TEXT NOT NULL,
                    summary TEXT NOT NULL,
                    action_items jsonb NOT NULL,
                    sources jsonb NOT NULL,
                    notes jsonb NOT NULL,
                    content_md TEXT NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(),
                    deleted_at TIMESTAMP WITH TIME ZONE,
                    CONSTRAINT ck_agent_summary_card_title_len CHECK (char_length(title) BETWEEN 1 AND 80)
                )
                """);
        jdbc.execute("""
                CREATE TABLE task (
                    id BIGINT PRIMARY KEY,
                    user_id BIGINT NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    deleted_at TIMESTAMP WITH TIME ZONE
                )
                """);
        jdbc.execute("CREATE TABLE task_result (task_id BIGINT PRIMARY KEY, todos jsonb)");

        insertTask(TASK, USER, "DONE", TASK_UPDATED, null);
        jdbc.update("INSERT INTO task_result (task_id, todos) VALUES (?, ?::jsonb)", TASK, EXISTING_TODOS);
        insertTask(OTHER_TASK, OTHER_USER, "DONE", TASK_UPDATED, null);
        jdbc.update("INSERT INTO task_result (task_id, todos) VALUES (?, ?::jsonb)",
                OTHER_TASK, EXISTING_TODOS);

        UserContext.set(USER);
        store = new AgentSummaryCardStore(jdbc, mapper);
        controller = new AgentSummaryWritebackController(store,
                new AgentSummaryWritebackService(jdbc, mapper));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /* ---------------- 夹具 ---------------- */

    private void insertTask(long id, long userId, String status, OffsetDateTime updatedAt,
                            OffsetDateTime deletedAt) {
        jdbc.update("INSERT INTO task (id, user_id, status, updated_at, deleted_at) VALUES (?, ?, ?, ?, ?)",
                id, userId, status, updatedAt, deletedAt);
    }

    private AgentSessionView.ActionItem item(String id, String who, String what, String when,
                                             String sourceTaskId, String evidence) {
        return new AgentSessionView.ActionItem(id, who, what, when, null, sourceTaskId, 0.9,
                evidence, null, "explicit", null, null, null, "pending");
    }

    /** 默认卡：a1/a2/a3 与既有待办重复，a4 是新的；a5 的 what 为空（不应写空待办）。 */
    private AgentSummaryCardView createCard() {
        return store.create(new AgentSummaryCardStore.Draft(USER, "写回测试卡", "摘要",
                List.of(
                        item("a1", "张三", "把方案发到群里", "明天下午三点前", "951", "张三说三点前发"),
                        item("a2", "李四", "整理附件", null, "951", null),
                        item("a3", "王五", "提交直播预告文案", "周五前", "951", null),
                        item("a4", "赵六", "准备周报模板", "下周一", "951", "赵六下周一带模板"),
                        item("a5", null, "   ", null, null, null)),
                List.of(), List.of()));
    }

    private JsonNode body(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private JsonNode writeback(long cardId, String bodyJson) {
        ResponseEntity<?> response = controller.writeback(String.valueOf(cardId), body(bodyJson), request);
        assertEquals(200, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        return mapper.valueToTree(response.getBody());
    }

    private ApiException rejected(int status, String code, Executable call) {
        ApiException e = assertThrows(ApiException.class, call);
        assertEquals(status, e.getStatus(), "HTTP 状态");
        assertEquals(code, e.getCode(), "错误码");
        return e;
    }

    private JsonNode storedTodos(long taskId) {
        String raw = jdbc.queryForObject("SELECT todos FROM task_result WHERE task_id = ?",
                String.class, taskId);
        try {
            JsonNode node = raw == null ? null : mapper.readTree(raw);
            if (node != null && node.isTextual()) {
                node = mapper.readTree(node.asText());
            }
            return node;
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private int taskCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM task", Integer.class);
    }

    /* ---------------- 只追加 / 不覆盖 / 字段 ---------------- */

    @Test
    void appendsSelectedItemsOnlyAndNeverOverwritesExistingTodos() {
        AgentSummaryCardView card = createCard();
        JsonNode result = writeback(card.id(), "{\"task_id\":951,"
                + "\"action_ids\":[\"a1\",\"a2\",\"a3\",\"a4\"]}");

        assertEquals(card.id(), result.path("card_id").asLong());
        assertEquals(951, result.path("task_id").asLong());
        assertEquals(1, result.path("added").asInt(), "只有 a4 是新待办");
        assertEquals(3, result.path("skipped").asInt(), "a1/a2/a3 与既有 what+who+when 重复");
        assertEquals(5, result.path("total").asInt());

        JsonNode todos = storedTodos(TASK);
        assertNotNull(todos);
        assertEquals(5, todos.size(), "追加 1 条，不覆盖原 4 条");

        JsonNode original = body(EXISTING_TODOS);
        for (int i = 0; i < original.size(); i++) {
            assertEquals(original.get(i), todos.get(i), "原有第 " + (i + 1) + " 条待办必须原样保留");
        }

        JsonNode added = todos.get(4);
        assertEquals("准备周报模板", added.path("action").asText());
        assertEquals("赵六", added.path("owner").asText());
        assertEquals("下周一", added.path("deadline").asText());
        assertFalse(added.path("done").asBoolean(true));
        assertEquals("agent_card:" + card.id(), added.path("source").asText(),
                "source 必须能追溯回这张卡");
        assertEquals("pending", added.path("confirmation").asText(),
                "写回后仍需人工确认");
        assertEquals("951", added.path("source_task_id").asText(), "保留来源材料 id");
        assertEquals("赵六下周一带模板", added.path("evidence").asText(), "保留证据");

        assertEquals(2, taskCount(), "不得新建任务（原有 2 个）");
        assertEquals("DONE", jdbc.queryForObject(
                "SELECT status FROM task WHERE id = ?", String.class, TASK), "不改任务状态");
        assertEquals(TASK_UPDATED.toInstant(), jdbc.queryForObject(
                "SELECT updated_at FROM task WHERE id = ?", OffsetDateTime.class, TASK).toInstant(),
                "写回不修改任务元数据（版本基准保持不变）");
    }

    @Test
    void repeatedWritebackSkipsEverythingAndDoesNotGrowTodos() {
        AgentSummaryCardView card = createCard();
        JsonNode first = writeback(card.id(), "{\"task_id\":951,\"action_ids\":[\"a4\"]}");
        assertEquals(1, first.path("added").asInt());
        assertEquals(0, first.path("skipped").asInt());
        int afterFirst = storedTodos(TASK).size();

        JsonNode second = writeback(card.id(), "{\"task_id\":951,\"action_ids\":[\"a4\"]}");
        assertEquals(0, second.path("added").asInt(), "重复写回不得重复追加");
        assertEquals(1, second.path("skipped").asInt());
        assertEquals(afterFirst, storedTodos(TASK).size());
        assertEquals(5, storedTodos(TASK).size());
    }

    @Test
    void duplicateIdsInOneRequestAreSentOnce() {
        AgentSummaryCardView card = createCard();
        JsonNode result = writeback(card.id(), "{\"task_id\":951,"
                + "\"action_ids\":[\"a4\",\"a4\",\" a4 \"]}");
        assertEquals(1, result.path("added").asInt());
        assertEquals(0, result.path("skipped").asInt());
        assertEquals(5, storedTodos(TASK).size());
    }

    @Test
    void blankWhatIsSkippedInsteadOfWritingEmptyTodo() {
        AgentSummaryCardView card = createCard();
        JsonNode result = writeback(card.id(), "{\"task_id\":951,\"action_ids\":[\"a5\"]}");
        assertEquals(0, result.path("added").asInt());
        assertEquals(1, result.path("skipped").asInt());
        assertEquals(4, storedTodos(TASK).size());
    }

    @Test
    void nullOwnerAndDeadlineAreStoredAsJsonNull() {
        AgentSummaryCardView card = store.create(new AgentSummaryCardStore.Draft(USER, "空字段", "摘要",
                List.of(item("x1", null, "补一份排期", null, "951", null)),
                List.of(), List.of()));
        writeback(card.id(), "{\"task_id\":951,\"action_ids\":[\"x1\"]}");

        JsonNode todo = storedTodos(TASK).get(4);
        assertEquals("补一份排期", todo.path("action").asText());
        assertTrue(todo.has("owner") && todo.get("owner").isNull());
        assertTrue(todo.has("deadline") && todo.get("deadline").isNull());
        assertTrue(todo.has("source_task_id") && !todo.get("source_task_id").isNull());
    }

    /* ---------------- 版本乐观锁 ---------------- */

    @Test
    void matchingExpectedUpdatedAtSucceeds() {
        AgentSummaryCardView card = createCard();
        JsonNode result = writeback(card.id(), "{\"task_id\":951,\"action_ids\":[\"a4\"],"
                + "\"expected_updated_at\":\"2026-12-14T00:26:25.602749Z\"}");
        assertEquals(1, result.path("added").asInt(), "同一时刻不同写法（Z vs +08:00）视为相等");
    }

    @Test
    void staleExpectedUpdatedAtIs409AndNothingIsWritten() {
        AgentSummaryCardView card = createCard();
        ApiException e = rejected(409, AgentSummaryWritebackContract.CODE_VERSION_CONFLICT,
                () -> controller.writeback(String.valueOf(card.id()),
                        body("{\"task_id\":951,\"action_ids\":[\"a4\"],"
                                + "\"expected_updated_at\":\"2026-12-14T00:26:26.602749Z\"}"), request));
        assertEquals("目标材料已更新，请刷新后重试", e.getMessage());
        assertEquals(4, storedTodos(TASK).size(), "版本冲突必须一个字节都不写");
    }

    @Test
    void malformedExpectedUpdatedAtIs400() {
        AgentSummaryCardView card = createCard();
        rejected(400, "INVALID_PARAM", () -> controller.writeback(String.valueOf(card.id()),
                body("{\"task_id\":951,\"action_ids\":[\"a4\"],"
                        + "\"expected_updated_at\":\"2026-12-14 08:26:25\"}"), request));
        assertEquals(4, storedTodos(TASK).size());
    }

    /* ---------------- 目标校验 ---------------- */

    @Test
    void taskThatIsNotDoneIs409AndNothingIsWritten() {
        jdbc.update("UPDATE task SET status = 'RUNNING' WHERE id = ?", TASK);
        AgentSummaryCardView card = createCard();
        ApiException e = rejected(409, AgentSummaryWritebackContract.CODE_TASK_NOT_DONE,
                () -> controller.writeback(String.valueOf(card.id()),
                        body("{\"task_id\":951,\"action_ids\":[\"a4\"]}"), request));
        assertEquals("只有已完成的任务才能写回待办", e.getMessage());
        assertEquals(4, storedTodos(TASK).size());
    }

    @Test
    void foreignTaskIs404() {
        AgentSummaryCardView card = createCard();
        rejected(404, AgentSummaryWritebackContract.CODE_TASK_NOT_FOUND,
                () -> controller.writeback(String.valueOf(card.id()),
                        body("{\"task_id\":952,\"action_ids\":[\"a4\"]}"), request));
    }

    @Test
    void softDeletedTaskIs404() {
        jdbc.update("UPDATE task SET deleted_at = now() WHERE id = ?", TASK);
        AgentSummaryCardView card = createCard();
        rejected(404, AgentSummaryWritebackContract.CODE_TASK_NOT_FOUND,
                () -> controller.writeback(String.valueOf(card.id()),
                        body("{\"task_id\":951,\"action_ids\":[\"a4\"]}"), request));
    }

    @Test
    void foreignOrSoftDeletedCardIs404() {
        AgentSummaryCardView other = store.create(new AgentSummaryCardStore.Draft(OTHER_USER,
                "别人的卡", "摘要", List.of(item("b1", "谁", "做什么", null, "951", null)),
                List.of(), List.of()));
        rejected(404, AgentSummaryCardContract.CODE_NOT_FOUND,
                () -> controller.writeback(String.valueOf(other.id()),
                        body("{\"task_id\":951,\"action_ids\":[\"b1\"]}"), request));

        AgentSummaryCardView mine = createCard();
        store.softDelete(USER, mine.id());
        rejected(404, AgentSummaryCardContract.CODE_NOT_FOUND,
                () -> controller.writeback(String.valueOf(mine.id()),
                        body("{\"task_id\":951,\"action_ids\":[\"a4\"]}"), request));
        assertEquals(4, storedTodos(TASK).size());
    }

    @Test
    void malformedCardIdIs404() {
        rejected(404, AgentSummaryCardContract.CODE_NOT_FOUND, () -> controller.writeback(
                "abc", body("{\"task_id\":951,\"action_ids\":[\"a4\"]}"), request));
        rejected(404, AgentSummaryCardContract.CODE_NOT_FOUND, () -> controller.writeback(
                "0", body("{\"task_id\":951,\"action_ids\":[\"a4\"]}"), request));
    }

    @Test
    void missingTaskResultRowIs409() {
        jdbc.update("DELETE FROM task_result WHERE task_id = ?", TASK);
        AgentSummaryCardView card = createCard();
        rejected(409, AgentSummaryWritebackContract.CODE_RESULT_MISSING,
                () -> controller.writeback(String.valueOf(card.id()),
                        body("{\"task_id\":951,\"action_ids\":[\"a4\"]}"), request));
    }

    @Test
    void corruptTodosIs409AndIsNotOverwritten() {
        jdbc.update("UPDATE task_result SET todos = ?::jsonb WHERE task_id = ?", "{\"x\":1}", TASK);
        AgentSummaryCardView card = createCard();
        rejected(409, AgentSummaryWritebackContract.CODE_RESULT_INVALID,
                () -> controller.writeback(String.valueOf(card.id()),
                        body("{\"task_id\":951,\"action_ids\":[\"a4\"]}"), request));
        assertFalse(storedTodos(TASK).isArray(), "坏数据不得被静默覆盖");
    }

    /* ---------------- 请求校验 ---------------- */

    @Test
    void emptyOrMissingActionIdsIs400() {
        AgentSummaryCardView card = createCard();
        for (String json : List.of(
                "{\"task_id\":951}",
                "{\"task_id\":951,\"action_ids\":[]}",
                "{\"task_id\":951,\"action_ids\":\"a4\"}")) {
            rejected(400, AgentSummaryWritebackContract.CODE_NO_SELECTION,
                    () -> controller.writeback(String.valueOf(card.id()), body(json), request));
        }
        assertEquals(4, storedTodos(TASK).size());
    }

    @Test
    void actionItemThatDoesNotBelongToCardIs400() {
        AgentSummaryCardView card = createCard();
        rejected(400, "INVALID_PARAM", () -> controller.writeback(String.valueOf(card.id()),
                body("{\"task_id\":951,\"action_ids\":[\"a4\",\"not-in-card\"]}"), request));
        assertEquals(4, storedTodos(TASK).size());
    }

    @Test
    void unknownBodyKeysAre400() {
        AgentSummaryCardView card = createCard();
        for (String json : List.of(
                "{\"task_id\":951,\"action_ids\":[\"a4\"],\"user_id\":7}",
                "{\"task_id\":951,\"action_ids\":[\"a4\"],\"summary\":\"伪造\"}",
                "[]")) {
            rejected(400, "INVALID_PARAM",
                    () -> controller.writeback(String.valueOf(card.id()), body(json), request));
        }
        assertEquals(4, storedTodos(TASK).size());
    }

    @Test
    void invalidTaskIdIs400() {
        AgentSummaryCardView card = createCard();
        for (String json : List.of(
                "{\"action_ids\":[\"a4\"]}",
                "{\"task_id\":0,\"action_ids\":[\"a4\"]}",
                "{\"task_id\":\"951\",\"action_ids\":[\"a4\"]}",
                "{\"task_id\":951.5,\"action_ids\":[\"a4\"]}")) {
            rejected(400, "INVALID_PARAM",
                    () -> controller.writeback(String.valueOf(card.id()), body(json), request));
        }
    }

    @Test
    void oversizedBodyIsRejectedBeforeAnyLookup() {
        when(request.getContentLengthLong()).thenReturn(AgentSummaryWritebackController.MAX_BODY_BYTES + 1);
        rejected(400, "INVALID_PARAM", () -> controller.writeback(
                "999999", body("{\"task_id\":951,\"action_ids\":[\"a4\"]}"), request));
    }

    /* ---------------- 边界 / 纪律 ---------------- */

    @Test
    void endpointDoesNotDependOnAgentProxy() {
        boolean dependsOnAgent = Arrays.stream(
                        AgentSummaryWritebackController.class.getDeclaredConstructors())
                .flatMap(c -> Arrays.stream(c.getParameterTypes()))
                .anyMatch(type -> type.equals(AgentProxyClient.class));
        assertFalse(dependsOnAgent, "写回路径不得依赖 B（AgentProxyClient）");
        boolean serviceDependsOnAgent = Arrays.stream(
                        AgentSummaryWritebackService.class.getDeclaredConstructors())
                .flatMap(c -> Arrays.stream(c.getParameterTypes()))
                .anyMatch(type -> type.equals(AgentProxyClient.class));
        assertFalse(serviceDependsOnAgent);
    }

    @Test
    void writebackKeepsExistingTodoCountAndOtherTasksUntouched() {
        AgentSummaryCardView card = createCard();
        int before = storedTodos(OTHER_TASK).size();
        writeback(card.id(), "{\"task_id\":951,\"action_ids\":[\"a4\"]}");
        assertEquals(before, storedTodos(OTHER_TASK).size(), "不得写其他任务");
        assertEquals(2, taskCount(), "不新建任务");
    }
}