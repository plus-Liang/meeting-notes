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

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P2b：{@link AgentSummaryCardController} 的**真实 DB 行为**（H2 MODE=PostgreSQL 执行与生产同一段 SQL，
 * {@link AgentProxyClient} 用 mock——会话快照本身由既有 {@code AgentSessionControllerTest} /
 * {@code AgentSessionViewTest} 覆盖）。
 *
 * <p>H2 用 {@code CREATE DOMAIN jsonb AS JSON} 支持 {@code ?::jsonb}，因此写入/读取走的是生产 SQL，
 * 不是测试副本；H2 会把 JSON 参数存成字符串包装，读路径多解一层（见 {@link AgentSummaryCardStore}）。
 *
 * <p>覆盖：会话 404/非本人、非 succeeded 409、空产物 409、合并结果明确 400、
 * 请求体白名单（summary/action_items/user_id 一律拒）、title 1..80 边界与空标题自动生成、
 * 用户隔离（列表/详情/删除）、软删后列表与详情都不返回、白名单无 reason/debug/transcript、
 * 不写 task/task_result、content_md 由白名单字段生成。
 */
@ExtendWith(MockitoExtension.class)
class AgentSummaryCardControllerTest {

    private static final String URL = "jdbc:h2:mem:agent_summary_card;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER = 7L;
    private static final long OTHER_USER = 8L;
    private static final String SESSION = "6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c";
    private static final String SUMMARY =
            "下周计划：张三负责周报，李四整理素材，王五跟进客户回访；周五前完成初稿并同步全员。";

    private final ObjectMapper mapper = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .addModule(new JavaTimeModule())
            .build();

    @Mock
    private AgentProxyClient proxy;
    @Mock
    private HttpServletRequest request;

    private JdbcTemplate jdbc;
    private AgentSummaryCardController controller;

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
        jdbc.execute("CREATE TABLE task (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, status VARCHAR(16))");
        jdbc.execute("CREATE TABLE task_result (task_id BIGINT PRIMARY KEY, summary TEXT)");
        jdbc.update("INSERT INTO task (id, user_id, status) VALUES (951, 7, 'DONE')");
        jdbc.update("INSERT INTO task_result (task_id, summary) VALUES (951, '既有摘要')");
        UserContext.set(USER);
        controller = new AgentSummaryCardController(proxy, new AgentSummaryCardStore(jdbc, mapper));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /* ---------------- 夹具 ---------------- */

    private JsonNode body(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** 完成态会话：artifact 里故意混入 reason/debug/transcript，验证它们到不了库。 */
    private AgentSessionView succeeded(String summary) {
        String artifact = "{\"summary\":\"" + summary + "\","
                + "\"action_items\":[{\"id\":\"a1\",\"who\":\"张三\",\"what\":\"发周报\",\"when\":\"周五\","
                + "\"source_turn\":2,\"source_task_id\":\"951\",\"confidence\":0.8,"
                + "\"evidence\":\"张三说周五前发\",\"owner_status\":\"explicit\",\"priority\":\"high\","
                + "\"confirmation\":\"confirmed\"}],"
                + "\"notes\":[\"备注一\"],"
                + "\"sources\":[{\"task_id\":951,\"turn\":2,\"quote\":\"周报\"}],"
                + "\"reason\":\"secret-reason\",\"debug\":{\"x\":1},\"transcript\":\"secret-transcript\"}";
        return view("succeeded", artifact);
    }

    private AgentSessionView view(String status, String artifactJson) {
        String json = "{\"session_id\":\"" + SESSION + "\",\"status\":\"" + status + "\","
                + "\"goal\":\"action_items\",\"task_id\":951"
                + (artifactJson == null ? "" : ",\"artifact\":" + artifactJson)
                + ",\"source_task_ids\":[951],\"reason\":\"secret-top\",\"debug\":\"secret-debug\","
                + "\"transcript\":\"secret-top-transcript\"}";
        return AgentSessionView.from(body(json));
    }

    private ApiException rejected(int status, String code, Executable call) {
        ApiException e = assertThrows(ApiException.class, call);
        assertEquals(status, e.getStatus(), "HTTP 状态");
        assertEquals(code, e.getCode(), "错误码");
        return e;
    }

    /** H2 把 JSON 参数存成字符串包装；断言前先按测试库语义解开。 */
    private JsonNode h2Json(String raw) {
        try {
            JsonNode node = mapper.readTree(raw);
            return node != null && node.isTextual() ? mapper.readTree(node.asText()) : node;
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private int cardCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM agent_summary_card", Integer.class);
    }

    /* ---------------- 保存：白名单 / 不写 task ---------------- */

    @Test
    void saveReadsOwnSessionAndStoresWhitelistOnly() {
        when(proxy.get(USER, SESSION)).thenReturn(succeeded(SUMMARY));

        ResponseEntity<?> response = controller.create(
                body("{\"session_id\":\"" + SESSION + "\",\"title\":\"我的汇总卡\"}"), request);

        assertEquals(201, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        AgentSummaryCardView card = (AgentSummaryCardView) response.getBody();
        assertNotNull(card);
        assertEquals("我的汇总卡", card.title());
        assertEquals(SUMMARY, card.summary());
        assertEquals(1, card.actionItems().size());
        assertEquals("发周报", card.actionItems().get(0).what());
        assertEquals("pending", card.actionItems().get(0).confirmation(),
                "Agent 行动项落库前必须强制 pending（B 传 confirmed 也不认）");
        assertEquals(List.of(951L), card.sourceTaskIds());
        assertNotNull(card.createdAt());
        assertNotNull(card.updatedAt());

        String[] row = jdbc.queryForObject(
                "SELECT title, summary, action_items, sources, notes, content_md "
                        + "FROM agent_summary_card WHERE id = ?",
                (rs, rowNum) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6)},
                card.id());
        assertNotNull(row);
        assertEquals("我的汇总卡", row[0]);
        String itemsRaw = row[2];
        String sourcesRaw = row[3];
        String notesRaw = row[4];
        String contentMd = row[5];
        for (String sensitive : List.of("secret", "reason", "debug", "transcript", "confirmed")) {
            assertFalse(itemsRaw.contains(sensitive), "action_items 不得含 " + sensitive);
            assertFalse(sourcesRaw.contains(sensitive), "sources 不得含 " + sensitive);
            assertFalse(notesRaw.contains(sensitive), "notes 不得含 " + sensitive);
            assertFalse(contentMd.contains(sensitive), "content_md 不得含 " + sensitive);
        }
        JsonNode storedItems = h2Json(itemsRaw);
        Set<String> keys = new HashSet<>();
        storedItems.get(0).fieldNames().forEachRemaining(keys::add);
        assertEquals(Set.of("id", "who", "what", "when", "source_turn", "source_task_id", "confidence",
                        "evidence", "time_position", "owner_status", "priority", "dependency",
                        "risk", "confirmation"), keys,
                "action_items 只存 AgentSessionView 白名单字段");
        assertTrue(contentMd.contains("# 我的汇总卡"), "content_md 由标题确定性生成");
        assertTrue(contentMd.contains("## 行动项") && contentMd.contains("发周报"),
                "content_md 含白名单行动项");

        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM task", Integer.class),
                "保存汇总卡不得写 task");
        assertEquals("既有摘要", jdbc.queryForObject(
                "SELECT summary FROM task_result WHERE task_id = 951", String.class),
                "保存汇总卡不得写 task_result");
    }

    @Test
    void titleFallsBackToFirstTwentyFourCharsOfSummary() {
        String summary = "一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十";
        when(proxy.get(USER, SESSION)).thenReturn(view("succeeded", "{\"summary\":\"" + summary + "\"}"));

        ResponseEntity<?> response = controller.create(
                body("{\"session_id\":\"" + SESSION + "\",\"title\":\"   \"}"), request);

        assertEquals(201, response.getStatusCode().value());
        AgentSummaryCardView card = (AgentSummaryCardView) response.getBody();
        assertEquals(summary.substring(0, 24), card.title(),
                "空标题取 summary 前 24 字（不补省略号）");
    }

    @Test
    void titleBoundaryIsOneToEightyCharacters() {
        when(proxy.get(USER, SESSION)).thenReturn(succeeded(SUMMARY));

        ResponseEntity<?> ok = controller.create(
                body("{\"session_id\":\"" + SESSION + "\",\"title\":\"" + "题".repeat(80) + "\"}"), request);
        assertEquals(201, ok.getStatusCode().value());
        assertEquals(80, ((AgentSummaryCardView) ok.getBody()).title().length());

        ApiException e = rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"session_id\":\"" + SESSION + "\",\"title\":\"" + "题".repeat(81) + "\"}"), request));
        assertEquals("标题最多 80 个字符", e.getMessage());
        assertEquals(1, cardCount(), "超长标题不得落库");
    }

    @Test
    void singleCharacterTitleIsAccepted() {
        when(proxy.get(USER, SESSION)).thenReturn(succeeded(SUMMARY));

        ResponseEntity<?> response = controller.create(
                body("{\"session_id\":\"" + SESSION + "\",\"title\":\"卡\"}"), request);

        assertEquals(201, response.getStatusCode().value());
        assertEquals("卡", ((AgentSummaryCardView) response.getBody()).title());
    }

    /* ---------------- 保存：拒绝路径 ---------------- */

    @Test
    void foreignOrMissingSessionIs404AndNothingIsStored() {
        when(proxy.get(USER, SESSION)).thenThrow(new ApiException(404,
                AgentSessionContract.CODE_SESSION_NOT_FOUND, AgentSessionContract.MSG_SESSION_NOT_FOUND));

        ApiException e = rejected(404, "SESSION_NOT_FOUND", () -> controller.create(
                body("{\"session_id\":\"" + SESSION + "\"}"), request));
        assertEquals("会话不存在或无权访问", e.getMessage());
        assertEquals(0, cardCount(), "非本人/不存在的会话不得落库");

        rejected(404, "SESSION_NOT_FOUND", () -> controller.create(
                body("{\"session_id\":\"not-a-session\"}"), request));
    }

    @Test
    void sessionThatIsNotSucceededIs409() {
        when(proxy.get(USER, SESSION)).thenReturn(view("running", null));

        ApiException e = rejected(409, "SUMMARY_SESSION_NOT_SUCCEEDED", () -> controller.create(
                body("{\"session_id\":\"" + SESSION + "\"}"), request));
        assertEquals("只有已完成的回答才能保存为汇总卡", e.getMessage());
        assertEquals(0, cardCount());
    }

    @Test
    void succeededSessionWithoutArtifactIs409() {
        when(proxy.get(USER, SESSION)).thenReturn(view("succeeded", null));

        rejected(409, "SUMMARY_EMPTY", () -> controller.create(
                body("{\"session_id\":\"" + SESSION + "\"}"), request));
        assertEquals(0, cardCount());
    }

    @Test
    void frontendSuppliedContentOrIdentityIsRejectedBeforeCallingAgent() {
        for (String json : List.of(
                "{\"session_id\":\"" + SESSION + "\",\"summary\":\"前端伪造摘要\"}",
                "{\"session_id\":\"" + SESSION + "\",\"action_items\":[]}",
                "{\"session_id\":\"" + SESSION + "\",\"user_id\":7}",
                "{\"session_id\":\"" + SESSION + "\",\"title\":123}",
                "[]")) {
            rejected(400, "INVALID_PARAM", () -> controller.create(body(json), request));
        }
        verifyNoInteractions(proxy);
        assertEquals(0, cardCount());
    }

    @Test
    void mergedResultWithoutSessionIdGetsExplicitUnsupportedMessage() {
        ApiException e = rejected(400, "SUMMARY_MERGE_UNSUPPORTED", () -> controller.create(
                body("{\"title\":\"合并结果\"}"), request));

        assertEquals("合并结果暂不支持保存，请保存单条回答的汇总卡", e.getMessage());
        verifyNoInteractions(proxy);
        assertEquals(0, cardCount());
    }

    @Test
    void oversizedBodyIsRejectedWithoutCallingAgent() {
        when(request.getContentLengthLong()).thenReturn(AgentSummaryCardController.MAX_BODY_BYTES + 1);

        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"session_id\":\"" + SESSION + "\"}"), request));
        verifyNoInteractions(proxy);
    }

    /* ---------------- 列表 / 详情 / 软删（用户隔离） ---------------- */

    @Test
    void listShowsOnlyOwnUndeletedCardsAndDeleteIsSoft() throws Exception {
        when(proxy.get(USER, SESSION)).thenReturn(succeeded(SUMMARY));
        AgentSummaryCardView first = (AgentSummaryCardView) controller.create(
                body("{\"session_id\":\"" + SESSION + "\",\"title\":\"A1\"}"), request).getBody();
        AgentSummaryCardView second = (AgentSummaryCardView) controller.create(
                body("{\"session_id\":\"" + SESSION + "\",\"title\":\"A2\"}"), request).getBody();
        assertNotNull(first);
        assertNotNull(second);

        UserContext.set(OTHER_USER);
        when(proxy.get(OTHER_USER, SESSION)).thenReturn(succeeded(SUMMARY));
        AgentSummaryCardView other = (AgentSummaryCardView) controller.create(
                body("{\"session_id\":\"" + SESSION + "\",\"title\":\"B1\"}"), request).getBody();
        assertNotNull(other);

        UserContext.set(USER);
        ResponseEntity<?> listResponse = controller.list(null);
        assertEquals(200, listResponse.getStatusCode().value());
        assertEquals("no-store", listResponse.getHeaders().getCacheControl());
        AgentSummaryCardView.Page page = (AgentSummaryCardView.Page) listResponse.getBody();
        assertNotNull(page);
        assertEquals(2, page.items().size(), "列表只返回本人未软删的卡");
        assertEquals(List.of("A2", "A1"), page.items().stream()
                .map(AgentSummaryCardView.Item::title).toList(), "按创建时间倒序");
        assertEquals(List.of(951L), page.items().get(0).sourceTaskIds(), "列表带来源材料 id");

        /* 他人卡：详情/删除都 404（不泄露存在性） */
        UserContext.set(OTHER_USER);
        rejected(404, "SUMMARY_NOT_FOUND", () -> controller.get(String.valueOf(first.id())));
        rejected(404, "SUMMARY_NOT_FOUND", () -> controller.delete(String.valueOf(first.id())));
        AgentSummaryCardView.Page otherPage = (AgentSummaryCardView.Page) controller.list(null).getBody();
        assertNotNull(otherPage);
        assertEquals(1, otherPage.items().size(), "他人的列表只有自己 1 张卡（B1）");

        /* 本人软删：行仍在、deleted_at 非空、列表与详情都不再返回 */
        UserContext.set(USER);
        ResponseEntity<?> deleted = controller.delete(String.valueOf(first.id()));
        assertEquals(200, deleted.getStatusCode().value());
        assertEquals(new AgentSummaryCardView.Deleted(true), deleted.getBody());
        assertEquals(3, cardCount(), "软删不物理删行");
        assertNotNull(jdbc.queryForObject(
                "SELECT deleted_at FROM agent_summary_card WHERE id = ?", Object.class, first.id()));

        AgentSummaryCardView.Page after = (AgentSummaryCardView.Page) controller.list("20").getBody();
        assertNotNull(after);
        assertEquals(1, after.items().size(), "软删后列表不返回");
        assertEquals("A2", after.items().get(0).title());
        rejected(404, "SUMMARY_NOT_FOUND", () -> controller.get(String.valueOf(first.id())));
        rejected(404, "SUMMARY_NOT_FOUND", () -> controller.delete(String.valueOf(first.id())));
    }

    @Test
    void detailReturnsWhitelistFieldsOnly() throws Exception {
        when(proxy.get(USER, SESSION)).thenReturn(succeeded(SUMMARY));
        AgentSummaryCardView created = (AgentSummaryCardView) controller.create(
                body("{\"session_id\":\"" + SESSION + "\"}"), request).getBody();
        assertNotNull(created);

        ResponseEntity<?> response = controller.get(String.valueOf(created.id()));
        assertEquals(200, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        AgentSummaryCardView card = (AgentSummaryCardView) response.getBody();
        assertNotNull(card);
        assertEquals(24, card.title().length(), "未传标题时由 summary 前 24 字生成");
        assertEquals(SUMMARY, card.summary());
        assertEquals(1, card.notes().size());
        assertEquals(1, card.sources().size());

        String json = mapper.writeValueAsString(card);
        assertTrue(json.contains("\"action_items\""));
        assertTrue(json.contains("\"source_task_ids\""));
        assertFalse(json.contains("content_md"), "content_md 只落库不出参");
        assertFalse(json.contains("secret"));

        UserContext.set(OTHER_USER);
        rejected(404, "SUMMARY_NOT_FOUND", () -> controller.get(String.valueOf(created.id())));
    }

    @Test
    void listDerivesSourceTaskIdsFromActionItemsWhenArtifactHasNoSources() {
        when(proxy.get(USER, SESSION)).thenReturn(view("succeeded",
                "{\"summary\":\"单材料回答没有 sources\","
                        + "\"action_items\":[{\"what\":\"发周报\",\"source_task_id\":\"951\"}]}"));

        ResponseEntity<?> saved = controller.create(
                body("{\"session_id\":\"" + SESSION + "\"}"), request);
        assertEquals(201, saved.getStatusCode().value());

        AgentSummaryCardView.Page page = (AgentSummaryCardView.Page) controller.list(null).getBody();
        assertNotNull(page);
        assertEquals(List.of(951L), page.items().get(0).sourceTaskIds(),
                "单材料产物没有 sources 时，列表用行动项 source_task_id 兜底（与详情同口径）");
    }

    @Test
    void listRejectsInvalidLimitWithoutTouchingAgent() {
        for (String limit : List.of("0", "21", "abc", "-1")) {
            rejected(400, "INVALID_PARAM", () -> controller.list(limit));
        }
        verifyNoInteractions(proxy);
    }

    @Test
    void malformedCardIdIs404() {
        rejected(404, "SUMMARY_NOT_FOUND", () -> controller.get("abc"));
        rejected(404, "SUMMARY_NOT_FOUND", () -> controller.delete("0"));
        rejected(404, "SUMMARY_NOT_FOUND", () -> controller.delete("-3"));
        verifyNoInteractions(proxy);
    }
}