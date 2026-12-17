package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.config.AgentProxyProperties;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * P6-C2（t3）：{@link AgentSessionController} 的**就近失败与装配**（契约 §2/§3.3/§5.1/§6.2/§6.4）。
 *
 * <p>真 H2（{@code MODE=PostgreSQL}）跑材料归属/状态 SQL，额度用 mock {@link QuotaGuard}
 * （同源口径由 {@code QuotaGuardDbTest} 与 {@code QuotaControllerTest} 覆盖），{@link AgentProxyClient}
 * 用 mock 以断言"A 在转发前就拦掉"。
 *
 * <p>覆盖：请求体白名单（含 {@code user_id} 必拒）、task_id/goal 校验、8KB 上限、
 * 他人/已删/未完成材料、额度用尽（含 retry 重新预检）、202/200 语义、{@code no-store}、
 * 429 AGENT_BUSY 的 {@code Retry-After}、会话 id 形状、GET 不受额度拦截。
 */
@ExtendWith(MockitoExtension.class)
class AgentSessionControllerTest {

    private static final String URL = "jdbc:h2:mem:agent_session;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER = 7L;
    private static final long OTHER_USER = 8L;
    private static final long DONE_TASK = 951L;
    private static final long OTHER_TASK = 952L;
    private static final long RUNNING_TASK = 953L;
    private static final long DELETED_TASK = 954L;
    private static final String SESSION = "6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c";

    private final ObjectMapper mapper = new ObjectMapper();

    @Mock
    private AgentProxyClient proxy;
    @Mock
    private QuotaGuard quotaGuard;
    @Mock
    private HttpServletRequest request;

    private AgentSessionController controller;
    private JdbcTemplate jdbc;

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
        jdbc.update("INSERT INTO task (id, user_id, status, deleted_at) VALUES (?, ?, 'DONE', NULL)", DONE_TASK, USER);
        jdbc.update("INSERT INTO task (id, user_id, status, deleted_at) VALUES (?, ?, 'DONE', NULL)",
                OTHER_TASK, OTHER_USER);
        jdbc.update("INSERT INTO task (id, user_id, status, deleted_at) VALUES (?, ?, 'RUNNING', NULL)",
                RUNNING_TASK, USER);
        jdbc.update("INSERT INTO task (id, user_id, status, deleted_at) VALUES (?, ?, 'DONE', CURRENT_TIMESTAMP)",
                DELETED_TASK, USER);
        UserContext.set(USER);
        controller = new AgentSessionController(proxy, quotaGuard, jdbc);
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

    private AgentSessionView session(String status, boolean reused) {
        return AgentSessionView.from(body("{\"session_id\":\"" + SESSION + "\",\"status\":\"" + status
                + "\",\"reused\":" + reused + ",\"attempt\":1,\"goal\":\"action_items\",\"task_id\":951}"));
    }

    private void quota(long used, Long limit, Long remaining) {
        when(quotaGuard.status(USER)).thenReturn(new QuotaGuard.Status("free", null, null,
                new QuotaGuard.AgentMeter(used, limit, remaining), null));
    }

    private ApiException rejected(int status, String code, Executable call) {
        ApiException e = assertThrows(ApiException.class, call);
        assertEquals(status, e.getStatus(), "HTTP 状态");
        assertEquals(code, e.getCode(), "错误码");
        return e;
    }

    /* ---------------- 输入白名单（§3.1 / §6.2） ---------------- */

    @Test
    void rejectsUserIdInBodyAndNeverReachesTaskLookupOrProxy() {
        ApiException e = rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"task_id\":951,\"goal\":\"action_items\",\"user_id\":7}"), request));

        assertEquals("请求参数不合法", e.getMessage());
        verifyNoInteractions(proxy);
    }

    @Test
    void rejectsAnyKeyOutsideWhitelist() {
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"task_id\":951,\"goal\":\"action_items\",\"scene\":\"meeting\"}"), request));
        verifyNoInteractions(proxy);
    }

    @Test
    void rejectsUnsupportedGoalWithFrozenCopy() {
        ApiException e = rejected(400, "UNSUPPORTED_GOAL", () -> controller.create(
                body("{\"task_id\":951,\"goal\":\"chat\"}"), request));

        assertEquals("暂时只支持三种：整理待办、本周回顾、复习计划", e.getMessage());
        verifyNoInteractions(proxy);
    }

    @Test
    void rejectsMissingOrNonNumericTaskId() {
        rejected(400, "INVALID_PARAM", () -> controller.create(body("{\"goal\":\"action_items\"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"task_id\":\"abc\",\"goal\":\"action_items\"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"task_id\":0,\"goal\":\"action_items\"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(null, request));
        verifyNoInteractions(proxy);
    }

    @Test
    void rejectsOversizedBodyDeclaredByContentLength() {
        when(request.getContentLengthLong()).thenReturn(AgentSessionController.MAX_BODY_BYTES + 1);

        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"task_id\":951,\"goal\":\"action_items\"}"), request));
        verifyNoInteractions(proxy);
    }

    /* ---------------- 材料归属 / 状态（§2 预检、§6.2 越权判据） ---------------- */

    @Test
    void rejectsTaskOfAnotherUserAsNotFound() {
        ApiException e = rejected(404, "TASK_NOT_FOUND", () -> controller.create(
                body("{\"task_id\":952,\"goal\":\"action_items\"}"), request));

        assertEquals("材料不存在或无权访问", e.getMessage());
        verifyNoInteractions(proxy);
    }

    @Test
    void rejectsSoftDeletedTaskAsNotFound() {
        rejected(404, "TASK_NOT_FOUND", () -> controller.create(
                body("{\"task_id\":954,\"goal\":\"action_items\"}"), request));
        verifyNoInteractions(proxy);
    }

    @Test
    void rejectsTaskThatIsNotDone() {
        ApiException e = rejected(409, "TASK_NOT_DONE", () -> controller.create(
                body("{\"task_id\":953,\"goal\":\"action_items\"}"), request));

        assertEquals("这条材料还没处理完，完成后再让 Agent 分析", e.getMessage());
        verifyNoInteractions(proxy);
    }

    /* ---------------- 额度（§6.4：与 /api/v1/quota 同源） ---------------- */

    @Test
    void rejectsWhenMonthlyQuotaExhaustedWithFrozenCopy() {
        quota(30L, 30L, 0L);

        ApiException e = rejected(429, "AGENT_QUOTA_EXCEEDED", () -> controller.create(
                body("{\"task_id\":951,\"goal\":\"action_items\"}"), request));

        assertEquals("本月 Agent 额度已用完（任务 + 对话合计 30 次），下月 1 日重置", e.getMessage());
        verifyNoInteractions(proxy);
    }

    @Test
    void retryRechecksQuotaBeforeForwarding() {
        quota(30L, 30L, 0L);

        rejected(429, "AGENT_QUOTA_EXCEEDED", () -> controller.retry(SESSION));
        verifyNoInteractions(proxy);
    }

    @Test
    void unlimitedPlanPassesEvenWithZeroRemaining() {
        quota(12L, null, null);
        when(proxy.create(USER, DONE_TASK, "action_items")).thenReturn(session("queued", false));

        ResponseEntity<?> response = controller.create(
                body("{\"task_id\":951,\"goal\":\"action_items\"}"), request);

        assertEquals(202, response.getStatusCode().value());
        assertNull(((AgentSessionView) response.getBody()).quota().limit());
    }

    /* ---------------- 成功路径与状态码语义 ---------------- */

    @Test
    void createReturns202WithNoStoreAndRealtimeQuota() {
        quota(3L, 30L, 27L);
        when(proxy.create(USER, DONE_TASK, "action_items")).thenReturn(session("queued", false));

        ResponseEntity<?> response = controller.create(
                body("{\"task_id\":951,\"goal\":\"action_items\"}"), request);

        assertEquals(202, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        AgentSessionView view = (AgentSessionView) response.getBody();
        assertNotNull(view);
        assertEquals(3L, view.quota().used());
        assertEquals(30L, view.quota().limit());
        assertEquals(27L, view.quota().remaining());
        assertNull(view.message(), "进行中不显示失败文案");
    }

    @Test
    void acceptsNumericStringTaskId() {
        quota(0L, 30L, 30L);
        when(proxy.create(USER, DONE_TASK, "weekly")).thenReturn(session("queued", false));

        ResponseEntity<?> response = controller.create(
                body("{\"task_id\":\"951\",\"goal\":\"weekly\"}"), request);

        assertEquals(202, response.getStatusCode().value());
        verify(proxy).create(USER, DONE_TASK, "weekly");
    }

    @Test
    void reusedTerminalSessionReturns200() {
        quota(3L, 30L, 27L);
        when(proxy.create(USER, DONE_TASK, "action_items")).thenReturn(session("succeeded", true));

        ResponseEntity<?> response = controller.create(
                body("{\"task_id\":951,\"goal\":\"action_items\"}"), request);

        assertEquals(200, response.getStatusCode().value());
    }

    @Test
    void reusedRunningSessionStays202() {
        quota(3L, 30L, 27L);
        when(proxy.create(USER, DONE_TASK, "action_items")).thenReturn(session("running", true));

        ResponseEntity<?> response = controller.create(
                body("{\"task_id\":951,\"goal\":\"action_items\"}"), request);

        assertEquals(202, response.getStatusCode().value());
    }

    @Test
    void busyIsForwardedWithRetryAfterHeader() {
        quota(3L, 30L, 27L);
        when(proxy.create(USER, DONE_TASK, "action_items"))
                .thenThrow(new AgentProxyClient.BusyException(3));

        ResponseEntity<?> response = controller.create(
                body("{\"task_id\":951,\"goal\":\"action_items\"}"), request);

        assertEquals(429, response.getStatusCode().value());
        assertEquals("3", response.getHeaders().getFirst("Retry-After"));
        ErrorResponse error = (ErrorResponse) response.getBody();
        assertNotNull(error);
        assertEquals("AGENT_BUSY", error.code());
        assertEquals("Agent 正在处理另一条请求，请约 3 秒后重试", error.message());
    }

    /** t10/R2 全链：B 的 Retry-After 头 → BusyException 秒数 → A 自己的 Retry-After 头（不是常量 5）。 */
    @Test
    void busyRetryAfterHeaderFromBBecomesOwnRetryAfterHeader() {
        quota(3L, 30L, 27L);
        AgentProxyProperties properties = new AgentProxyProperties();
        properties.setBaseUrl("http://agent:8090");
        properties.setToken("shared-secret");
        AgentProxyClient realClient = new AgentProxyClient(properties, mapper,
                (method, path, json, userId) -> new AgentProxyClient.Raw(429,
                        "{\"code\":\"AGENT_BUSY\",\"message\":\"B english message\"}", "9"));
        AgentSessionController realController = new AgentSessionController(realClient, quotaGuard, jdbc);

        ResponseEntity<?> response = realController.create(
                body("{\"task_id\":951,\"goal\":\"action_items\"}"), request);

        assertEquals(429, response.getStatusCode().value());
        assertEquals("9", response.getHeaders().getFirst("Retry-After"), "A 必须原样透传 B 的秒数");
        assertEquals("Agent 正在处理另一条请求，请约 9 秒后重试", ((ErrorResponse) response.getBody()).message());
        assertTrue(!((ErrorResponse) response.getBody()).message().contains("B english"),
                "B 的英文 message 不得外露");
    }

    /* ---------------- GET / retry ---------------- */

    @Test
    void getRejectsMalformedSessionIdWithoutForwarding() {
        rejected(404, "SESSION_NOT_FOUND", () -> controller.get("not-a-session"));
        verifyNoInteractions(proxy);
    }

    @Test
    void getReturns200AndIsNotBlockedByExhaustedQuota() {
        quota(30L, 30L, 0L);
        when(proxy.get(USER, SESSION)).thenReturn(session("succeeded", false));

        ResponseEntity<?> response = controller.get(SESSION);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertEquals(0L, ((AgentSessionView) response.getBody()).quota().remaining());
    }

    @Test
    void retryReturns202WithAttemptFromB() {
        quota(4L, 30L, 26L);
        when(proxy.retry(USER, SESSION)).thenReturn(session("queued", false));

        ResponseEntity<?> response = controller.retry(SESSION);

        assertEquals(202, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        verify(proxy).retry(USER, SESSION);
    }

    @Test
    void proxyRejectionPropagatesToUnifiedHandler() {
        quota(3L, 30L, 27L);
        when(proxy.create(USER, DONE_TASK, "action_items"))
                .thenThrow(new ApiException(503, "AGENT_UNAVAILABLE", "Agent 服务未启动或暂不可用"));

        ApiException e = rejected(503, "AGENT_UNAVAILABLE", () -> controller.create(
                body("{\"task_id\":951,\"goal\":\"action_items\"}"), request));

        assertTrue(e.getMessage().contains("Agent 服务"));
    }

    /* ---------------- P0 多选：material_ids + question（1..5 条 DONE 材料） ---------------- */

    private static final String QUESTION = "这两条材料的共同点和差异？";
    private static final long SECOND_DONE_TASK = 955L;

    /** 多选成功路径：202 + no-store + 实时额度；代理收到规范化后的 id 列表与问题。 */
    @Test
    void multiCreateForwardsMaterialIdsAndQuestionWithGoalAsk() {
        jdbc.update("INSERT INTO task (id, user_id, status, deleted_at) VALUES (?, ?, 'DONE', NULL)",
                SECOND_DONE_TASK, USER);
        quota(3L, 30L, 27L);
        when(proxy.createAutoHints(USER, QUESTION, List.of(DONE_TASK, SECOND_DONE_TASK), null))
                .thenReturn(session("queued", false));

        ResponseEntity<?> response = controller.create(body("{\"material_ids\":[951,955],"
                + "\"question\":\"" + QUESTION + "\",\"goal\":\"ask\"}"), request);

        assertEquals(202, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        AgentSessionView view = (AgentSessionView) response.getBody();
        assertNotNull(view);
        assertEquals(27L, view.quota().remaining());
        verify(proxy).createAutoHints(USER, QUESTION, List.of(DONE_TASK, SECOND_DONE_TASK), null);
        verifyNoMoreInteractions(proxy);
    }

    /** goal 可省略（多选固定 ask）；数值字符串 id 与整数 id 等价。 */
    @Test
    void multiCreateAcceptsNumericStringIdsAndDefaultGoal() {
        quota(0L, 30L, 30L);
        when(proxy.createAutoHints(USER, QUESTION, List.of(DONE_TASK), null)).thenReturn(session("queued", false));

        ResponseEntity<?> response = controller.create(
                body("{\"material_ids\":[\"951\"],\"question\":\"" + QUESTION + "\"}"), request);

        assertEquals(202, response.getStatusCode().value());
        verify(proxy).createAutoHints(USER, QUESTION, List.of(DONE_TASK), null);
    }

    /* ---------------- D-376 会话 id ---------------- */

    @Test
    void conversationIdForwardedOnMultiCreate() {
        quota(3L, 30L, 27L);
        when(proxy.createAutoHints(USER, QUESTION, List.of(DONE_TASK), "c-abc123"))
                .thenReturn(session("queued", false));

        ResponseEntity<?> response = controller.create(body("{\"material_ids\":[951],"
                + "\"question\":\"" + QUESTION + "\",\"conversation_id\":\"c-abc123\"}"), request);

        assertEquals(202, response.getStatusCode().value());
        verify(proxy).createAutoHints(USER, QUESTION, List.of(DONE_TASK), "c-abc123");
    }

    @Test
    void conversationIdRejectsIllegalShapes() {
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"task_id\":951,\"goal\":\"action_items\",\"conversation_id\":\"has space\"}"),
                request));
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"task_id\":951,\"goal\":\"action_items\",\"conversation_id\":\"" +
                        "x".repeat(65) + "\"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(body(
                "{\"task_id\":951,\"goal\":\"action_items\",\"conversation_id\":123}"), request));
    }

    @Test
    void multiCreateRejectsMoreThanFiveDuplicatesOrEmptyList() {
        StringBuilder six = new StringBuilder("[951,952,953,954,955,956]");
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"material_ids\":" + six + ",\"question\":\"" + QUESTION + "\"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"material_ids\":[951,951],\"question\":\"" + QUESTION + "\"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"material_ids\":[],\"question\":\"" + QUESTION + "\"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"material_ids\":[951,0],\"question\":\"" + QUESTION + "\"}"), request));
        verifyNoInteractions(proxy);
    }

    @Test
    void multiCreateRejectsMixedShapeAndWrongGoalAndBadQuestion() {
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"task_id\":951,\"material_ids\":[951],\"question\":\"" + QUESTION + "\"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"material_ids\":[951],\"question\":\"" + QUESTION + "\",\"goal\":\"weekly\"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"material_ids\":[951]}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"material_ids\":[951],\"question\":\"   \"}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"material_ids\":[951],\"question\":\"" + "问".repeat(501) + "\"}"), request));
        verifyNoInteractions(proxy);
    }

    @Test
    void singleModeStillRejectsQuestionKey() {
        rejected(400, "INVALID_PARAM", () -> controller.create(
                body("{\"task_id\":951,\"goal\":\"action_items\",\"question\":\"为什么\"}"), request));
        verifyNoInteractions(proxy);
    }

    @Test
    void multiCreateRejectsForeignOrDeletedMaterialAsNotFound() {
        rejected(404, "TASK_NOT_FOUND", () -> controller.create(
                body("{\"material_ids\":[951,952],\"question\":\"" + QUESTION + "\"}"), request));
        rejected(404, "TASK_NOT_FOUND", () -> controller.create(
                body("{\"material_ids\":[951,954],\"question\":\"" + QUESTION + "\"}"), request));
        rejected(404, "TASK_NOT_FOUND", () -> controller.create(
                body("{\"material_ids\":[951,9999],\"question\":\"" + QUESTION + "\"}"), request));
        verifyNoInteractions(proxy);
    }

    @Test
    void multiCreateRejectsWhenAnyMaterialIsNotDone() {
        ApiException e = rejected(409, "TASK_NOT_DONE", () -> controller.create(
                body("{\"material_ids\":[951,953],\"question\":\"" + QUESTION + "\"}"), request));

        assertEquals("这条材料还没处理完，完成后再让 Agent 分析", e.getMessage());
        verifyNoInteractions(proxy);
    }

    @Test
    void multiCreateChecksQuotaAfterOwnership() {
        quota(30L, 30L, 0L);
        rejected(429, "AGENT_QUOTA_EXCEEDED", () -> controller.create(
                body("{\"material_ids\":[951],\"question\":\"" + QUESTION + "\"}"), request));
        // 越权优先于额度：他人的材料仍报 404，不泄露额度状态
        rejected(404, "TASK_NOT_FOUND", () -> controller.create(
                body("{\"material_ids\":[952],\"question\":\"" + QUESTION + "\"}"), request));
        verifyNoInteractions(proxy);
    }

    @Test
    void multiCreateBusyIsForwardedWithRetryAfter() {
        quota(3L, 30L, 27L);
        when(proxy.createAutoHints(USER, QUESTION, List.of(DONE_TASK), null))
                .thenThrow(new AgentProxyClient.BusyException(4));

        ResponseEntity<?> response = controller.create(
                body("{\"material_ids\":[951],\"question\":\"" + QUESTION + "\"}"), request);

        assertEquals(429, response.getStatusCode().value());
        assertEquals("4", response.getHeaders().getFirst("Retry-After"));
        assertEquals("AGENT_BUSY", ((ErrorResponse) response.getBody()).code());
    }

    /* ---------------- P1a：回答历史 + 合并两条回答 ---------------- */

    private static final String SESSION_B = "7a1c7a1c7a1c7a1c7a1c7a1c7a1c7a1c";

    @Test
    void listDefaultsToTwentyAndReturnsNoStore() {
        AgentSessionList page = new AgentSessionList(List.of(new AgentSessionList.Item(
                SESSION, "action_items", "succeeded", List.of(951L),
                "2026-12-14T02:11:03Z", "一句话", true)));
        when(proxy.list(USER, 20)).thenReturn(page);

        ResponseEntity<?> response = controller.list(null);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertEquals(page, response.getBody());
        verify(proxy).list(USER, 20);
        verifyNoInteractions(quotaGuard);
    }

    @Test
    void listRejectsLimitsOutsideOneToTwentyWithoutForwarding() {
        rejected(400, "INVALID_PARAM", () -> controller.list("0"));
        rejected(400, "INVALID_PARAM", () -> controller.list("21"));
        rejected(400, "INVALID_PARAM", () -> controller.list("abc"));
        rejected(400, "INVALID_PARAM", () -> controller.list("-1"));
        verifyNoInteractions(proxy);
    }

    @Test
    void listAcceptsExplicitLimitWithinRange() {
        when(proxy.list(USER, 5)).thenReturn(new AgentSessionList(List.of()));
        ResponseEntity<?> response = controller.list("5");
        assertEquals(200, response.getStatusCode().value());
        verify(proxy).list(USER, 5);
    }

    @Test
    void mergeForwardsTwoIdsAndReturnsNoStore() {
        AgentMergeView merged = AgentMergeView.from(body("""
                {"summary":"合并","action_items":[],"sources":[],"notes":[],
                 "stats":{"sessions":2,"action_items":0,"conflicts":0,"sources":0}}
                """));
        when(proxy.merge(USER, List.of(SESSION, SESSION_B), null)).thenReturn(merged);

        ResponseEntity<?> response = controller.merge(
                body("{\"session_ids\":[\"" + SESSION + "\",\"" + SESSION_B + "\"]}"), request);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertEquals(merged, response.getBody());
        verify(proxy).merge(USER, List.of(SESSION, SESSION_B), null);
        verifyNoInteractions(quotaGuard);
    }

    @Test
    void mergeAcceptsOptionalQuestionAndUppercaseIds() {
        AgentMergeView merged = AgentMergeView.from(body("{\"summary\":\"s\"}"));
        when(proxy.merge(USER, List.of(SESSION, SESSION_B), "共同点？")).thenReturn(merged);

        ResponseEntity<?> response = controller.merge(body("{\"session_ids\":[\""
                + SESSION.toUpperCase() + "\",\"" + SESSION_B.toUpperCase()
                + "\"],\"question\":\" 共同点？ \"}"), request);

        assertEquals(200, response.getStatusCode().value());
        verify(proxy).merge(USER, List.of(SESSION, SESSION_B), "共同点？");
    }

    @Test
    void mergeRejectsWrongCardinalityDuplicateBadShapeAndExtraKeys() {
        rejected(400, "INVALID_PARAM", () -> controller.merge(
                body("{\"session_ids\":[\"" + SESSION + "\"]}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.merge(
                body("{\"session_ids\":[\"" + SESSION + "\",\"" + SESSION + "\"]}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.merge(
                body("{\"session_ids\":[\"" + SESSION + "\",\"" + SESSION_B + "\",\""
                        + SESSION + "\"]}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.merge(
                body("{\"session_ids\":[\"" + SESSION + "\",\"bad\"]}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.merge(
                body("{\"session_ids\":[\"" + SESSION + "\",\"" + SESSION_B
                        + "\"],\"user_id\":7}"), request));
        rejected(400, "INVALID_PARAM", () -> controller.merge(
                body("{\"session_ids\":[\"" + SESSION + "\",\"" + SESSION_B
                        + "\"],\"question\":\"" + "问".repeat(501) + "\"}"), request));
        verifyNoInteractions(proxy, quotaGuard);
    }

    @Test
    void mergeBlankQuestionIsTreatedAsAbsent() {
        AgentMergeView merged = AgentMergeView.from(body("{\"summary\":\"s\"}"));
        when(proxy.merge(USER, List.of(SESSION, SESSION_B), null)).thenReturn(merged);

        controller.merge(body("{\"session_ids\":[\"" + SESSION + "\",\"" + SESSION_B
                + "\"],\"question\":\"   \"}"), request);

        verify(proxy).merge(USER, List.of(SESSION, SESSION_B), null);
    }
}
