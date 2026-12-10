package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P5-C6：候选存储 + 人工确认写回的**纯逻辑 / 输入校验 / 归属**测试。
 *
 * <p>覆盖：契约字段过滤（多余字段丢弃）、无 source 丢弃、items > 50 → 400、
 * (task_id, session_id) 幂等（同 session 重投不重复/不覆盖；不同 session 各自保留）、
 * 写回只追加/不覆盖用户原有 todos/agent_item_id 幂等、空选择 400、非本人 404、无候选 400、
 * 详情扁平化与“无候选为 null”。
 *
 * <p>写路径的 SQL 使用 {@code ?::jsonb}，H2 不能执行；成功写库由隔离栈（真 PostgreSQL）
 * 的 curl 证据覆盖，这里只验纯逻辑与校验分支。
 */
class AgentTodoControllerTest {

    private static final String URL = "jdbc:h2:mem:agenttodo;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER = 2L;
    private static final long TASK = 9L;

    private ObjectMapper mapper;
    private JdbcTemplate jdbc;
    private AgentTodoController controller;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE task (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, "
                + "deleted_at TIMESTAMP WITH TIME ZONE)");
        jdbc.execute("CREATE TABLE task_result (task_id BIGINT PRIMARY KEY, agent_candidates TEXT, todos TEXT)");
        jdbc.update("INSERT INTO task (id, user_id) VALUES (?, ?)", TASK, USER);
        controller = new AgentTodoController(jdbc, mapper);
    }

    /* ---------------- 契约字段过滤 ---------------- */

    @Test
    void sanitizeKeepsOnlyContractFieldsAndDropsUnsourcedOrInvalidItems() {
        ArrayNode raw = mapper.createArrayNode();
        ObjectNode valid = raw.addObject();
        valid.put("agent_item_id", "a1").put("who", "张三").put("what", "提交预算")
                .put("when", "周五").put("source_turn", 1).putNull("source_task_id")
                .put("confidence", 0.9).put("transcript", "绝不能落库的正文")
                .put("extra_field", "dropped");

        ObjectNode unsourced = raw.addObject();
        unsourced.put("agent_item_id", "a2").put("what", "无来源事项")
                .putNull("source_turn").putNull("source_task_id");

        ObjectNode missingWhat = raw.addObject();
        missingWhat.put("agent_item_id", "a3").put("source_turn", 2);
        raw.addObject().put("what", "没有 id").put("source_turn", 1);
        raw.add("not-an-object");

        List<ObjectNode> items = AgentCandidateSupport.sanitizeItems(raw);

        assertEquals(1, items.size(), "只保留有 id + what + 来源的条目");
        ObjectNode item = items.get(0);
        assertEquals("a1", item.path("agent_item_id").asText());
        assertEquals("提交预算", item.path("what").asText());
        assertEquals(1, item.path("source_turn").asInt());
        assertTrue(item.path("source_task_id").isNull());
        assertFalse(item.has("transcript"), "正文/多余字段必须丢弃");
        assertFalse(item.has("extra_field"), "只接受契约字段");
        assertEquals(7, item.size(), "固定 7 个契约字段（含可为 null 的键）");
    }

    @Test
    void sanitizeDedupesSameAgentItemIdWithinOneRequest() {
        ArrayNode raw = mapper.createArrayNode();
        raw.addObject().put("agent_item_id", "dup").put("what", "第一条").put("source_turn", 1);
        raw.addObject().put("agent_item_id", "dup").put("what", "第二条").put("source_turn", 2);
        List<ObjectNode> items = AgentCandidateSupport.sanitizeItems(raw);
        assertEquals(1, items.size());
        assertEquals("第一条", items.get(0).path("what").asText());
    }

    @Test
    void invalidItemDoesNotReserveItsIdAgainstALaterValidItem() {
        ArrayNode raw = mapper.createArrayNode();
        raw.addObject().put("agent_item_id", "dup"); // 缺 what：不能占用 id
        raw.addObject().put("agent_item_id", "dup").put("what", "有效条目").put("source_turn", 1);
        List<ObjectNode> items = AgentCandidateSupport.sanitizeItems(raw);
        assertEquals(1, items.size());
        assertEquals("有效条目", items.get(0).path("what").asText());
    }

    /* ---------------- 端点输入校验 ---------------- */

    @Test
    void storeCandidatesRejectsBodyUserMismatchAndNeverTouchesDb() throws Exception {
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        AgentTodoController c = new AgentTodoController(mockJdbc, mapper);
        JsonNode body = mapper.readTree(candidatesBody(USER + 1, TASK, "s1", 1));
        ApiException e = assertThrows(ApiException.class, () -> c.storeCandidates(USER, body));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        verify(mockJdbc, never()).queryForList(anyString(), eq(Long.class), any(), any());
    }

    @Test
    void storeCandidatesRejectsMoreThanFiftyItems() throws Exception {
        JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
        AgentTodoController c = new AgentTodoController(mockJdbc, mapper);
        StringBuilder items = new StringBuilder("[");
        for (int i = 0; i < 51; i++) {
            if (i > 0) {
                items.append(',');
            }
            items.append("{\"agent_item_id\":\"a").append(i).append("\",\"what\":\"事项")
                    .append(i).append("\",\"source_turn\":1}");
        }
        items.append(']');
        JsonNode body = mapper.readTree("{\"user_id\":" + USER + ",\"task_id\":" + TASK
                + ",\"session_id\":\"s1\",\"items\":" + items + "}");
        ApiException e = assertThrows(ApiException.class, () -> c.storeCandidates(USER, body));
        assertEquals(400, e.getStatus());
        verify(mockJdbc, never()).queryForList(anyString(), eq(Long.class), any(), any());
    }

    @Test
    void unknownOrOtherUsersTaskIs404() {
        // 任务 9 属于 USER；换成别人 → 404，且不会读写 task_result
        ApiException e = assertThrows(ApiException.class,
                () -> controller.writeSelected(TASK, USER + 1, List.of("a1")));
        assertEquals(404, e.getStatus());
        assertEquals("TASK_NOT_FOUND", e.getCode());
    }

    @Test
    void emptySelectionIs400BeforeAnyDbRead() {
        ApiException e = assertThrows(ApiException.class,
                () -> controller.writeSelected(TASK, USER, List.of()));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertThrows(ApiException.class, () -> controller.writeSelected(TASK, USER, null));
    }

    @Test
    void noCandidatesIs400() {
        jdbc.update("INSERT INTO task_result (task_id, agent_candidates, todos) VALUES (?, NULL, NULL)", TASK);
        ApiException e = assertThrows(ApiException.class,
                () -> controller.writeSelected(TASK, USER, List.of("a1")));
        assertEquals(400, e.getStatus());
        assertTrue(e.getMessage().contains("候选"));
    }

    @Test
    void normalizeSelectionDedupesAndRejectsBlank() {
        assertEquals(List.of("a", "b"),
                AgentTodoController.normalizeSelection(List.of(" a ", "b", "a")));
        assertThrows(ApiException.class, () -> AgentTodoController.normalizeSelection(List.of("a", " ")));
        assertThrows(ApiException.class, () -> AgentTodoController.normalizeSelection(null));
    }

    /* ---------------- 幂等合并 ---------------- */

    @Test
    void sameSessionRepostIsIdempotentAndKeepsFirstContent() throws Exception {
        List<ObjectNode> first = List.of(candidate("a1", "提交预算", 1));
        AgentCandidateSupport.MergeResult r1 =
                AgentCandidateSupport.mergeCandidates(null, "s1", first, mapper);
        assertEquals(1, r1.stored());

        // 同 session 重投同 id 但内容被改：不覆盖，也不重复
        List<ObjectNode> changed = List.of(candidate("a1", "被篡改的内容", 1));
        AgentCandidateSupport.MergeResult r2 = AgentCandidateSupport.mergeCandidates(
                mapper.readTree(r1.json()), "s1", changed, mapper);
        assertEquals(1, r2.stored(), "同 session 重投不增长");
        assertEquals(0, r2.added());
        JsonNode stored = AgentCandidateSupport.candidatesForDetail(r2.json(), mapper);
        assertEquals("提交预算", stored.get(0).path("what").asText(), "首次内容不被覆盖");

        // 同 session 新增一条：只补新 id
        AgentCandidateSupport.MergeResult r3 = AgentCandidateSupport.mergeCandidates(
                mapper.readTree(r2.json()), "s1",
                List.of(candidate("a1", "提交预算", 1), candidate("a2", "整理清单", 2)), mapper);
        assertEquals(2, r3.stored());
        assertEquals(1, r3.added());
    }

    @Test
    void differentSessionsAreKeptSeparately() throws Exception {
        AgentCandidateSupport.MergeResult r1 = AgentCandidateSupport.mergeCandidates(
                null, "s1", List.of(candidate("a1", "预算", 1)), mapper);
        AgentCandidateSupport.MergeResult r2 = AgentCandidateSupport.mergeCandidates(
                mapper.readTree(r1.json()), "s2", List.of(candidate("b1", "周报", 2)), mapper);
        assertEquals(2, r2.stored(), "不同 session 的候选各自保留");
        Map<String, JsonNode> byId = AgentCandidateSupport.candidatesById(mapper.readTree(r2.json()));
        assertTrue(byId.containsKey("a1"));
        assertTrue(byId.containsKey("b1"));
    }

    /* ---------------- 写回只追加 / 幂等 ---------------- */

    @Test
    void appendOnlyAddsAgentTodosAndPreservesUserTodos() throws Exception {
        JsonNode userTodos = userTodo();
        Map<String, JsonNode> candidates = new LinkedHashMap<>();
        candidates.put("a1", candidate("a1", "提交预算", 1));
        candidates.put("a2", candidate("a2", "整理清单", 2));

        AgentTodoController.AppendResult first = AgentTodoController.appendAgentTodos(
                userTodos, candidates, List.of("a1", "a2"), mapper);

        assertEquals(2, first.written());
        assertEquals(0, first.skipped());
        assertEquals(3, first.total());
        JsonNode todos = mapper.readTree(first.json());
        assertEquals("用户原待办", todos.get(0).path("action").asText(), "用户原 todo 原样保留");
        assertEquals(4, todos.get(0).size(), "用户原有 todo 的 action/owner/deadline/done 字段不被改写/不新增");
        JsonNode agentTodo = todos.get(1);
        assertEquals("提交预算", agentTodo.path("action").asText());
        assertEquals("张三", agentTodo.path("owner").asText());
        assertEquals("周五", agentTodo.path("deadline").asText());
        assertEquals(false, agentTodo.path("done").asBoolean());
        assertEquals("agent", agentTodo.path("source").asText());
        assertEquals(1, agentTodo.path("source_turn").asInt());
        assertEquals("a1", agentTodo.path("agent_item_id").asText());

        // 重复提交同 2 条：不重复写
        AgentTodoController.AppendResult second = AgentTodoController.appendAgentTodos(
                mapper.readTree(first.json()), candidates, List.of("a1", "a2"), mapper);
        assertEquals(0, second.written());
        assertEquals(2, second.skipped());
        assertEquals(3, second.total());
    }

    @Test
    void appendSkipsUnknownSelectionButWritesKnownOnes() {
        Map<String, JsonNode> candidates = Map.of("a1", candidate("a1", "提交预算", 1));
        AgentTodoController.AppendResult result = AgentTodoController.appendAgentTodos(
                null, candidates, List.of("a1", "unknown"), mapper);
        assertEquals(1, result.written());
        assertEquals(1, result.skipped());
        assertEquals(1, result.total());
    }

    @Test
    void appendRejectsNonArrayTodosInsteadOfOverwriting() throws Exception {
        JsonNode bad = mapper.readTree("{\"not\":\"an array\"}");
        ApiException e = assertThrows(ApiException.class, () -> AgentTodoController.appendAgentTodos(
                bad, Map.of("a1", candidate("a1", "提交预算", 1)), List.of("a1"), mapper));
        assertEquals(400, e.getStatus());
    }

    /* ---------------- 详情扁平化 ---------------- */

    @Test
    void candidatesForDetailFlattensSessionsAndReturnsNullWhenEmpty() throws Exception {
        AgentCandidateSupport.MergeResult r1 = AgentCandidateSupport.mergeCandidates(
                null, "s1", List.of(candidate("a1", "预算", 1), candidate("a2", "清单", 2)), mapper);
        AgentCandidateSupport.MergeResult r2 = AgentCandidateSupport.mergeCandidates(
                mapper.readTree(r1.json()), "s2", List.of(candidate("b1", "周报", 3)), mapper);
        JsonNode flat = AgentCandidateSupport.candidatesForDetail(r2.json(), mapper);
        assertEquals(3, flat.size());
        assertEquals("a1", flat.get(0).path("agent_item_id").asText());
        assertEquals("b1", flat.get(2).path("agent_item_id").asText());

        assertNull(AgentCandidateSupport.candidatesForDetail(null, mapper));
        assertNull(AgentCandidateSupport.candidatesForDetail("", mapper));
        assertNull(AgentCandidateSupport.candidatesForDetail(
                "{\"sessions\":{\"s1\":{\"items\":[]}}}", mapper), "空候选 → null，不是空数组");
        assertNull(AgentCandidateSupport.candidatesForDetail("not-json", mapper), "坏数据降级 null");
    }

    /* ---------------- 夹具 ---------------- */

    private ObjectNode candidate(String id, String what, int turn) {
        ObjectNode item = mapper.createObjectNode();
        item.put("agent_item_id", id);
        item.put("who", "张三");
        item.put("what", what);
        item.put("when", "周五");
        item.put("source_turn", turn);
        item.putNull("source_task_id");
        item.put("confidence", 0.9);
        return item;
    }

    private JsonNode userTodo() {
        ArrayNode todos = mapper.createArrayNode();
        ObjectNode item = todos.addObject();
        item.put("action", "用户原待办").put("owner", "我").put("deadline", "今天").put("done", false);
        return todos;
    }

    private static String candidatesBody(long userId, long taskId, String sessionId, int items) {
        StringBuilder sb = new StringBuilder("{\"user_id\":" + userId + ",\"task_id\":" + taskId
                + ",\"session_id\":\"" + sessionId + "\",\"items\":[");
        for (int i = 0; i < items; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"agent_item_id\":\"a").append(i)
                    .append("\",\"what\":\"事项\",\"source_turn\":1}");
        }
        return sb.append("]}").toString();
    }
}