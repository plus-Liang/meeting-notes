package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.key.ByokMasterKey;
import com.meetingnotes.key.ByokUnavailableException;
import com.meetingnotes.key.UserKeyModelProvider;
import com.meetingnotes.usage.AgentUsageRecorder;
import com.meetingnotes.usage.TokenEstimator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P5-C2：内部 LLM 代理的**编排行为矩阵**（真 H2 SQL + mock 模型/Key 提供方）。
 *
 * <p>覆盖：平台 Key / 用户 Key 路由与 {@code funded_by}、用户 Key 失败不回退平台、免费用户
 * 「任务 + chat 共享 30 次/月总池」的调用前拦截（任务级按任务去重、chat 行逐次计入且不抬高
 * 任务去重计数）、套餐/ADMIN 不限、任务归属 404、模型/温度/最大 token 透传、
 * 缺 usage 时估算、失败路径不记账。
 *
 * <p>真实 model_catalog 快照落库在 {@link AgentUsageRecorderDbTest}；完整链路（真 PG + stub LLM）在隔离栈。
 */
class AgentLlmControllerTest {

    private static final String URL = "jdbc:h2:mem:agentllm;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER = 2L;
    private static final long BYOK_USER = 5L;
    private static final long SUB_USER = 6L;
    private static final long ADMIN = 1L;
    private static final long TASK = 9L;
    private static final long OTHER_TASK = 10L;
    private static final long DELETED_TASK = 11L;
    /** 固定时钟：2026-12-10 18:00 Asia/Shanghai → 本月窗口从 2026-12-01 00:00 +08:00 起。 */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-10T10:00:00Z"), ZoneOffset.UTC);

    private final ObjectMapper mapper = new ObjectMapper();

    private JdbcTemplate jdbc;
    private ChatModel platformModel;
    private ChatModel userModel;
    private ObjectProvider<ChatModel> platformProvider;
    private UserKeyModelProvider byok;
    private ByokMasterKey masterKey;
    private AgentUsageRecorder recorder;
    private AgentLlmController controller;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        for (String ddl : schema()) {
            jdbc.execute(ddl);
        }
        jdbc.update("INSERT INTO app_user (id, username, plan, role) VALUES (1,'admin','free','ADMIN')");
        jdbc.update("INSERT INTO app_user (id, username, plan, role) VALUES (2,'bob','free','USER')");
        jdbc.update("INSERT INTO app_user (id, username, plan, role) VALUES (5,'vip','byok','USER')");
        jdbc.update("INSERT INTO app_user (id, username, plan, role) VALUES (6,'sub','subscription','USER')");
        insertTask(TASK, USER, "deepseek/deepseek-v4-pro", false);
        insertTask(OTHER_TASK, 3L, null, false);
        insertTask(DELETED_TASK, USER, null, true);
        insertTask(20L, BYOK_USER, null, false);
        insertTask(21L, SUB_USER, null, false);
        insertTask(22L, ADMIN, null, false);

        platformModel = Mockito.mock(ChatModel.class);
        userModel = Mockito.mock(ChatModel.class);
        platformProvider = Mockito.mock(ObjectProvider.class);
        when(platformProvider.getIfAvailable()).thenReturn(platformModel);
        byok = Mockito.mock(UserKeyModelProvider.class);
        masterKey = Mockito.mock(ByokMasterKey.class);
        when(masterKey.enabled()).thenReturn(true);
        recorder = Mockito.mock(AgentUsageRecorder.class);
        controller = controller("deepseek-flash", false, 30);
    }

    private AgentLlmController controller(String defaultModel, boolean offline, long limit) {
        return new AgentLlmController(jdbc, platformProvider, byok, masterKey, recorder,
                defaultModel, offline, limit, CLOCK);
    }

    /* ---------------- 平台 Key 路径 ---------------- */

    @Test
    void platformIsUsedWhenNoUserKeyAndUsageIsRecordedOnce() throws Exception {
        when(platformModel.call(any(Prompt.class))).thenReturn(response("会议结论", "deepseek-flash", 12, 7));

        AgentLlmController.ChatResponseView view = controller.chat(USER, body(USER, TASK));

        assertEquals("会议结论", view.content());
        assertEquals("deepseek-flash", view.model());
        assertEquals(new AgentLlmController.UsageView(12, 7, 19), view.usage());
        assertEquals("platform", view.fundedBy());
        verify(recorder, times(1)).record(
                new AgentUsageRecorder.AgentCallUsage(TASK, USER, "deepseek-flash", 12, 7, false, false));
        verify(byok, never()).openForTask(anyLong());

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(platformModel).call(captor.capture());
        OpenAiChatOptions options = (OpenAiChatOptions) captor.getValue().getOptions();
        assertEquals("deepseek-flash", options.getModel(), "平台模型取配置默认");
        assertEquals(128, options.getMaxTokens());
        assertEquals(0.2, options.getTemperature(), 1e-9);
        assertEquals(2, captor.getValue().getInstructions().size());
    }

    @Test
    void missingUsageIsEstimatedAndFlagged() throws Exception {
        when(platformModel.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(
                new Generation(new AssistantMessage("答")))));

        AgentLlmController.ChatResponseView view = controller.chat(USER, body(USER, TASK));

        long prompt = TokenEstimator.estimate("system: 你是助手\nuser: 你好");
        long completion = TokenEstimator.estimate("答");
        assertEquals(prompt, view.usage().promptTokens());
        assertEquals(completion, view.usage().completionTokens());
        verify(recorder).record(new AgentUsageRecorder.AgentCallUsage(
                TASK, USER, "deepseek-flash", prompt, completion, true, false));
    }

    @Test
    void modelFallsBackToTaskSelectionWhenConfigIsEmpty() throws Exception {
        AgentLlmController noDefault = controller("", false, 30);
        when(platformModel.call(any(Prompt.class))).thenReturn(response("ok", "deepseek-v4-pro", 3, 4));

        noDefault.chat(USER, body(USER, TASK));

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(platformModel).call(captor.capture());
        assertEquals("deepseek-v4-pro", ((OpenAiChatOptions) captor.getValue().getOptions()).getModel());
    }

    @Test
    void platformModelMissingIs503() throws Exception {
        when(platformProvider.getIfAvailable()).thenReturn(null);
        ApiException e = assertThrows(ApiException.class, () -> controller.chat(USER, body(USER, TASK)));
        assertEquals(503, e.getStatus());
        assertEquals("MODEL_UNAVAILABLE", e.getCode());
        verifyNoInteractions(recorder);
    }

    @Test
    void platformCallFailureIs503WithoutUsage() throws Exception {
        when(platformModel.call(any(Prompt.class))).thenThrow(new RuntimeException("upstream 500"));
        ApiException e = assertThrows(ApiException.class, () -> controller.chat(USER, body(USER, TASK)));
        assertEquals(503, e.getStatus());
        assertEquals("MODEL_UNAVAILABLE", e.getCode());
        verify(recorder, never()).record(any());
    }

    @Test
    void offlineModeIs503WithoutCallingAnyModel() throws Exception {
        AgentLlmController offline = controller("deepseek-flash", true, 30);
        ApiException e = assertThrows(ApiException.class, () -> offline.chat(USER, body(USER, TASK)));
        assertEquals(503, e.getStatus());
        assertEquals("MODEL_UNAVAILABLE", e.getCode());
        verifyNoInteractions(platformModel, recorder);
    }

    /* ---------------- 用户自带 Key 路径 ---------------- */

    @Test
    void activeUserKeyIsTheOnlyModelCalledAndFundedByUser() throws Exception {
        insertUserKey(USER);
        UserKeyModelProvider.Scope scope = new UserKeyModelProvider.Scope(userModel);
        when(byok.openForTask(TASK)).thenReturn(scope);
        when(userModel.call(any(Prompt.class))).thenReturn(response("用户 Key 的答案", "deepseek-flash", 8, 3));

        AgentLlmController.ChatResponseView view = controller.chat(USER, body(USER, TASK));

        assertEquals("user", view.fundedBy());
        verify(userModel).call(any(Prompt.class));
        verify(platformProvider, never()).getIfAvailable();
        verify(recorder).record(new AgentUsageRecorder.AgentCallUsage(
                TASK, USER, "deepseek-flash", 8, 3, false, true));
        assertThrows(IllegalStateException.class, scope::model, "用户 Key 作用域必须用完即关");
    }

    @Test
    void userKeyFailureIs503WithoutPlatformFallbackOrUsage() throws Exception {
        insertUserKey(USER);
        when(byok.openForTask(TASK)).thenAnswer(inv -> new UserKeyModelProvider.Scope(userModel));
        when(userModel.call(any(Prompt.class))).thenThrow(new RuntimeException("401 Unauthorized"));

        assertThrows(ByokUnavailableException.class, () -> controller.chat(USER, body(USER, TASK)));

        verify(userModel).call(any(Prompt.class));
        verify(platformProvider, never()).getIfAvailable();
        verifyNoInteractions(recorder);
    }

    @Test
    void activeKeyWithDisabledMasterKeyIs503() throws Exception {
        insertUserKey(USER);
        when(masterKey.enabled()).thenReturn(false);

        assertThrows(ByokUnavailableException.class, () -> controller.chat(USER, body(USER, TASK)));
        verify(byok, never()).openForTask(anyLong());
        verifyNoInteractions(platformModel, recorder);
    }

    @Test
    void activeKeyWithoutScopeIs503NotPlatform() throws Exception {
        insertUserKey(USER);
        when(byok.openForTask(TASK)).thenReturn(null);

        assertThrows(ByokUnavailableException.class, () -> controller.chat(USER, body(USER, TASK)));
        verify(platformProvider, never()).getIfAvailable();
        verifyNoInteractions(recorder);
    }

    /* ---------------- 归属与额度 ---------------- */

    @Test
    void crossUserAndUnknownTasksAre404() throws Exception {
        ApiException cross = assertThrows(ApiException.class, () -> controller.chat(USER, body(USER, OTHER_TASK)));
        assertEquals(404, cross.getStatus());
        assertEquals("TASK_NOT_FOUND", cross.getCode());
        ApiException unknown = assertThrows(ApiException.class, () -> controller.chat(USER, body(USER, 999_999L)));
        assertEquals(404, unknown.getStatus());
        ApiException deleted = assertThrows(ApiException.class, () -> controller.chat(USER, body(USER, DELETED_TASK)));
        assertEquals(404, deleted.getStatus());
        verifyNoInteractions(platformModel, recorder);
    }

    @Test
    void freeUserAtThirtyCombinedTaskAndChatIs429BeforeCallingModel() throws Exception {
        insertTaskLevelUsage(USER, 20, true);   // 20 个任务的任务级 LLM 用量（DISTINCT task_id = 20）
        insertUsage(USER, "agent", 10, true);   // 10 次 chat → 合计 30

        ApiException e = assertThrows(ApiException.class, () -> controller.chat(USER, body(USER, TASK)));

        assertEquals(429, e.getStatus());
        assertEquals("AGENT_QUOTA_EXCEEDED", e.getCode());
        assertTrue(e.getMessage().contains("30/30 次"), e.getMessage());
        assertTrue(e.getMessage().contains("任务+对话合计"), e.getMessage());
        verifyNoInteractions(platformModel, recorder);
    }

    @Test
    void freeUserAtTwentyNineCombinedIsAllowed() throws Exception {
        insertTaskLevelUsage(USER, 19, true);   // 19 个任务
        insertUsage(USER, "agent", 10, true);   // + 10 次 chat = 29 < 30
        when(platformModel.call(any(Prompt.class))).thenReturn(response("ok", "deepseek-flash", 1, 1));

        assertEquals("platform", controller.chat(USER, body(USER, TASK)).fundedBy());
        verify(platformModel).call(any(Prompt.class));
    }

    @Test
    void freeUserAtThirtyChatRowsAloneIs429() throws Exception {
        insertUsage(USER, "agent", 30, true);   // 0 个任务、30 次 chat：原行为仍是 429

        ApiException e = assertThrows(ApiException.class, () -> controller.chat(USER, body(USER, TASK)));

        assertEquals(429, e.getStatus());
        assertEquals("AGENT_QUOTA_EXCEEDED", e.getCode());
        verifyNoInteractions(platformModel, recorder);
    }

    @Test
    void quotaMessageMentionsCombinedTaskAndChatPool() throws Exception {
        insertUsage(USER, "agent", 30, true);

        ApiException e = assertThrows(ApiException.class, () -> controller.chat(USER, body(USER, TASK)));

        assertTrue(e.getMessage().contains("本月 Agent 已用 30/30 次"), e.getMessage());
        assertTrue(e.getMessage().contains("任务+对话合计"), e.getMessage());
    }

    @Test
    void quotaCountsCombinedPoolOnlyInCurrentMonth() throws Exception {
        insertUsage(USER, "agent", 29, true);            // 本月 29 次 chat
        insertUsage(USER, "agent", 7, false);            // 上上个月，不计
        insertTaskLevelUsage(USER, 50, false);           // 上上个月 50 个任务，不计
        when(platformModel.call(any(Prompt.class))).thenReturn(response("ok", "deepseek-flash", 1, 1));

        assertEquals("platform", controller.chat(USER, body(USER, TASK)).fundedBy());
    }

    @Test
    void currentMonthTaskLevelUsageConsumesTheSharedPool() throws Exception {
        insertUsage(USER, "agent", 29, true);   // 29 次 chat
        insertTaskLevelUsage(USER, 1, true);    // + 本月 1 个任务 = 30 → 下一次 chat 429

        ApiException e = assertThrows(ApiException.class, () -> controller.chat(USER, body(USER, TASK)));

        assertEquals(429, e.getStatus());
        assertEquals("AGENT_QUOTA_EXCEEDED", e.getCode());
    }

    @Test
    void chatRowsCountOnceWithoutInflatingDistinctTaskCount() throws Exception {
        insertTaskLevelUsage(USER, 25, true);            // 25 个任务
        insertChatUsageOnTask(USER, 1_000L, 10, true);   // 10 次 chat 全落在第 1 个任务上
        // 正确口径：25 个任务 + 10 次 chat = 35；若把 chat 行算进 DISTINCT task_id 则仍是 25 < 30（漏拦）。

        ApiException e = assertThrows(ApiException.class, () -> controller.chat(USER, body(USER, TASK)));

        assertEquals(429, e.getStatus());
        assertTrue(e.getMessage().contains("35/30 次"), e.getMessage());
    }

    @Test
    void byokSubscriptionAndAdminAreUnlimited() throws Exception {
        for (long userId : new long[]{BYOK_USER, SUB_USER, ADMIN}) {
            insertTaskLevelUsage(userId, 40, true);
            insertUsage(userId, "agent", 40, true);
        }
        long[] tasks = {20L, 21L, 22L};
        long[] users = {BYOK_USER, SUB_USER, ADMIN};
        when(platformModel.call(any(Prompt.class))).thenReturn(response("ok", "deepseek-flash", 1, 1));
        for (int i = 0; i < users.length; i++) {
            controller.chat(users[i], body(users[i], tasks[i]));
        }
        verify(platformModel, times(3)).call(any(Prompt.class));
    }

    @Test
    void quotaLimitZeroDisablesCheck() throws Exception {
        insertUsage(USER, "agent", 100, true);
        AgentLlmController unlimited = controller("deepseek-flash", false, 0);
        when(platformModel.call(any(Prompt.class))).thenReturn(response("ok", "deepseek-flash", 1, 1));

        assertEquals("platform", unlimited.chat(USER, body(USER, TASK)).fundedBy());
    }

    @Test
    void mismatchedBodyUserIdIs400BeforeAnyQueryOrCall() throws Exception {
        ApiException e = assertThrows(ApiException.class, () -> controller.chat(USER, body(3L, TASK)));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        verifyNoInteractions(platformModel, recorder);
    }

    /* ---------------- 夹具 ---------------- */

    private void insertTask(long id, long userId, String llmModel, boolean deleted) {
        jdbc.update("INSERT INTO task (id, user_id, llm_model) VALUES (?, ?, ?)", id, userId, llmModel);
        if (deleted) {
            jdbc.update("UPDATE task SET deleted_at = now() WHERE id = ?", id);
        }
    }

    private void insertUserKey(long userId) {
        jdbc.update("INSERT INTO user_model_key (user_id, provider, status) VALUES (?, 'deepseek', 'active')",
                userId);
    }

    @Test
    void emptyFirstReplyIsRetriedOnceAndBothCallsAreRecorded() throws Exception {
        when(platformModel.call(any(Prompt.class)))
                .thenReturn(response("", "deepseek-flash", 5, 0))
                .thenReturn(response("第二次有内容", "deepseek-flash", 6, 2));

        AgentLlmController.ChatResponseView view = controller.chat(USER, body(USER, TASK));

        assertEquals("第二次有内容", view.content());
        assertEquals(new AgentLlmController.UsageView(6, 2, 8), view.usage());
        verify(platformModel, times(2)).call(any(Prompt.class));
        verify(recorder, times(2)).record(any());
    }

    @Test
    void bothRepliesEmptyReturnEmptyAndStillRecordBothCalls() throws Exception {
        when(platformModel.call(any(Prompt.class)))
                .thenReturn(response("", "deepseek-flash", 5, 0));

        AgentLlmController.ChatResponseView view = controller.chat(USER, body(USER, TASK));

        assertEquals("", view.content());
        verify(platformModel, times(2)).call(any(Prompt.class));
        verify(recorder, times(2)).record(any());
    }

    @Test
    void whitespaceOnlyReplyCountsAsEmptyAndIsRetried() throws Exception {
        when(platformModel.call(any(Prompt.class)))
                .thenReturn(response("   ", "deepseek-flash", 5, 0))
                .thenReturn(response("正文", "deepseek-flash", 7, 1));

        AgentLlmController.ChatResponseView view = controller.chat(USER, body(USER, TASK));

        assertEquals("正文", view.content());
        verify(platformModel, times(2)).call(any(Prompt.class));
    }

    private void insertUsage(long userId, String source, int rows, boolean currentMonth) {
        for (int i = 0; i < rows; i++) {
            insertUsageRow(userId, 1L, "llm", source, currentMonth);
        }
    }

    /** 任务级 Agent 用量：每个任务 id 1 条 llm 行（COUNT(DISTINCT task_id) 口径），1000+ 与 chat 夹具隔开。 */
    private void insertTaskLevelUsage(long userId, int tasks, boolean currentMonth) {
        for (int i = 0; i < tasks; i++) {
            insertUsageRow(userId, 1_000L + i, "llm", "task", currentMonth);
        }
    }

    /** chat 行全部落在同一任务上：验证逐次计入总池、但不抬高 DISTINCT task_id 计数。 */
    private void insertChatUsageOnTask(long userId, long taskId, int rows, boolean currentMonth) {
        for (int i = 0; i < rows; i++) {
            insertUsageRow(userId, taskId, "llm", "agent", currentMonth);
        }
    }

    private void insertUsageRow(long userId, long taskId, String kind, String source, boolean currentMonth) {
        if (currentMonth) {
            jdbc.update("INSERT INTO usage_record (task_id, user_id, kind, source) VALUES (?, ?, ?, ?)",
                    taskId, userId, kind, source);
        } else {
            jdbc.update("INSERT INTO usage_record (task_id, user_id, kind, source, created_at)"
                    + " VALUES (?, ?, ?, ?, DATEADD('MONTH', -2, CURRENT_TIMESTAMP))", taskId, userId, kind, source);
        }
    }

    private JsonNode body(long userId, long taskId) throws Exception {
        return mapper.readTree("{\"user_id\":" + userId + ",\"task_id\":" + taskId
                + ",\"messages\":[{\"role\":\"system\",\"content\":\"你是助手\"},"
                + "{\"role\":\"user\",\"content\":\"你好\"}],"
                + "\"max_tokens\":128,\"temperature\":0.2}");
    }

    private static ChatResponse response(String text, String model, int promptTokens, int completionTokens) {
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .model(model)
                .usage(new DefaultUsage(promptTokens, completionTokens))
                .build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))), metadata);
    }

    private static String[] schema() {
        return new String[]{
                "CREATE TABLE app_user (id BIGINT PRIMARY KEY, username VARCHAR(32) NOT NULL, "
                        + "plan VARCHAR(16) NOT NULL DEFAULT 'free', role VARCHAR(16) NOT NULL DEFAULT 'USER')",
                "CREATE TABLE task (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, llm_model TEXT, "
                        + "deleted_at TIMESTAMP WITH TIME ZONE)",
                "CREATE TABLE user_model_key (user_id BIGINT NOT NULL, provider VARCHAR(16) NOT NULL, "
                        + "status VARCHAR(16) NOT NULL)",
                "CREATE TABLE usage_record (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "task_id BIGINT NOT NULL, user_id BIGINT NOT NULL, "
                        + "kind VARCHAR(16) NOT NULL DEFAULT 'llm', source VARCHAR(16) NOT NULL, "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())"
        };
    }
}
