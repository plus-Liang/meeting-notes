package com.meetingnotes.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.key.ByokUnavailableException;
import com.meetingnotes.key.UserKeyModelProvider;
import com.meetingnotes.usage.CatalogRow;
import com.meetingnotes.usage.ModelCatalogRepository;
import com.meetingnotes.usage.Pricing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3-C2 / D-269：自测题按需生成——3 题带答案、单独 usage(source='quiz')、纯离线 400、
 * LLM 不可用 503、失败不覆盖已有 quiz、用任务选定模型。
 */
@ExtendWith(MockitoExtension.class)
class QuizServiceTest {

    private static final long TASK_ID = 7L;
    private static final long USER_ID = 1L;
    private static final String MODEL_SELECTOR = "deepseek/deepseek-v4-pro";
    private static final CatalogRow PRO = new CatalogRow(4, "deepseek", "deepseek-v4-pro", "llm",
            null, new BigDecimal("1.32"), new BigDecimal("3.96"));
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String THREE_QUESTIONS = """
            {"questions":[
              {"question":"一元二次方程的判别式是什么？","answer":"b²-4ac","explanation":"由求根公式推出"},
              {"question":"判别式大于 0 代表什么？","answer":"有两个不相等的实根"},
              {"question":"例题 x²-2x-3=0 的解是什么？","answer":"x=3 或 x=-1","explanation":"因式分解"}
            ]}
            """;

    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private ObjectProvider<ChatModel> provider;
    @Mock
    private ChatModel chatModel;
    @Mock
    private ChatModel userModel;
    @Mock
    private com.meetingnotes.key.UserKeyModelProvider byok;
    @Mock
    private ModelCatalogRepository catalog;

    private QuizService service(boolean offlineMode) {
        return new QuizService(jdbc, provider, catalog, offlineMode, null);
    }

    private QuizService service(boolean offlineMode, com.meetingnotes.key.UserKeyModelProvider byokProvider) {
        return new QuizService(jdbc, provider, catalog, offlineMode, byokProvider);
    }

    private void stubTask(String status, String llmModel) {
        when(jdbc.query(contains("SELECT t.user_id"), 
                ArgumentMatchers.<ResultSetExtractor<QuizService.TaskMaterial>>any(), eq(TASK_ID), eq(USER_ID)))
                .thenReturn(new QuizService.TaskMaterial(USER_ID, status, llmModel,
                        "这一节讲一元二次方程，判别式 b²-4ac。", "课程摘要", "[{\"title\":\"判别式\"}]",
                        "{\"outline\":[\"定义\"]}"));
    }

    private static ChatResponse response(String text, int promptTokens, int completionTokens) {
        Generation generation = new Generation(new AssistantMessage(text),
                ChatGenerationMetadata.builder().finishReason("stop").build());
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(new DefaultUsage(promptTokens, completionTokens)).build();
        return new ChatResponse(List.of(generation), metadata);
    }

    @Test
    void generatesExactlyThreeQuestionsWithAnswersAndPersistsQuiz() throws Exception {
        stubTask("DONE", MODEL_SELECTOR);
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenReturn(response(THREE_QUESTIONS, 120, 60));
        when(catalog.load("llm")).thenReturn(List.of(PRO));

        QuizService.QuizResponse response = service(false).generate(USER_ID, TASK_ID);

        assertEquals(TASK_ID, response.taskId());
        assertEquals(3, response.questions().size(), "一次生成 3 题");
        assertEquals("b²-4ac", response.questions().get(0).answer());
        assertEquals("由求根公式推出", response.questions().get(0).explanation());

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(promptCaptor.capture());
        assertTrue(promptCaptor.getValue().getContents().contains("3 道自测题"), "提示词明确 3 题");
        assertEquals("deepseek-v4-pro",
                ((OpenAiChatOptions) promptCaptor.getValue().getOptions()).getModel(),
                "必须用 task.llm_model 的模型");

        ArgumentCaptor<String> quizJson = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE task_result SET quiz"), quizJson.capture(), eq(TASK_ID));
        JsonNode stored = MAPPER.readTree(quizJson.getValue());
        assertEquals(3, stored.get("questions").size());
        assertEquals("一元二次方程的判别式是什么？", stored.get("questions").get(0).get("question").asText());
        assertEquals("b²-4ac", stored.get("questions").get(0).get("answer").asText());
    }

    @Test
    void eachCallWritesOneQuizUsageRowWithPricingAndSourceQuiz() {
        stubTask("DONE", MODEL_SELECTOR);
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenReturn(response(THREE_QUESTIONS, 120, 60));
        when(catalog.load("llm")).thenReturn(List.of(PRO));

        service(false).generate(USER_ID, TASK_ID);

        BigDecimal unitsIn = BigDecimal.valueOf(120);
        BigDecimal unitsOut = BigDecimal.valueOf(60);
        BigDecimal priceIn = Pricing.llmUnitPrice(PRO.priceInPerM());
        BigDecimal priceOut = Pricing.llmUnitPrice(PRO.priceOutPerM());
        verify(jdbc).update(contains("INSERT INTO usage_record"),
                eq(TASK_ID), eq(USER_ID), eq("deepseek"), eq("deepseek-v4-pro"), eq("llm"),
                eq(unitsIn), eq(unitsOut), eq(priceIn), eq(priceOut),
                eq(Pricing.amount(unitsIn, priceIn, unitsOut, priceOut)),
                eq("platform"), eq(false), eq("quiz"));
    }

    @Test
    void pureOfflineTaskReturns400BeforeAnyLlmCall() {
        stubTask("DONE", null);

        ApiException e = assertThrows(ApiException.class, () -> service(false).generate(USER_ID, TASK_ID));

        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertEquals("纯离线任务无法生成自测题", e.getMessage(), "卡面固定文案");
        verify(provider, never()).getIfAvailable();
        verify(jdbc, never()).update(contains("UPDATE task_result SET quiz"), any(), any());
    }

    @Test
    void nonDoneOrMissingTaskIsRejectedWithoutWriting() {
        stubTask("RUNNING", MODEL_SELECTOR);
        ApiException busy = assertThrows(ApiException.class, () -> service(false).generate(USER_ID, TASK_ID));
        assertEquals(409, busy.getStatus());
        assertEquals("TASK_BUSY", busy.getCode());

        when(jdbc.query(contains("SELECT t.user_id"),
                ArgumentMatchers.<ResultSetExtractor<QuizService.TaskMaterial>>any(), eq(9L), eq(USER_ID)))
                .thenReturn(null);
        ApiException missing = assertThrows(ApiException.class, () -> service(false).generate(USER_ID, 9L));
        assertEquals(404, missing.getStatus());
        assertEquals("TASK_NOT_FOUND", missing.getCode());
    }

    @Test
    void unavailableLlmReturns503WithoutWritingQuizOrUsage() {
        stubTask("DONE", MODEL_SELECTOR);
        when(provider.getIfAvailable()).thenReturn(null);

        ApiException e = assertThrows(ApiException.class, () -> service(false).generate(USER_ID, TASK_ID));

        assertEquals(503, e.getStatus());
        assertEquals("MODEL_UNAVAILABLE", e.getCode());
        verify(jdbc, never()).update(contains("UPDATE task_result SET quiz"), any(), any());
        verify(jdbc, never()).update(contains("INSERT INTO usage_record"), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void offlineModeReturns503EvenWithTaskModel() {
        stubTask("DONE", MODEL_SELECTOR);

        ApiException e = assertThrows(ApiException.class, () -> service(true).generate(USER_ID, TASK_ID));

        assertEquals(503, e.getStatus());
        assertEquals("MODEL_UNAVAILABLE", e.getCode());
        verify(provider, never()).getIfAvailable();
    }

    @Test
    void llmFailureStillMetersEstimatedQuizUsageAndNeverOverwritesExistingQuiz() {
        stubTask("DONE", MODEL_SELECTOR);
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("LLM 超时"));
        when(catalog.load("llm")).thenReturn(List.of(PRO));

        ApiException e = assertThrows(ApiException.class, () -> service(false).generate(USER_ID, TASK_ID));

        assertEquals(503, e.getStatus());
        assertEquals("MODEL_UNAVAILABLE", e.getCode());
        verify(jdbc).update(contains("INSERT INTO usage_record"),
                eq(TASK_ID), eq(USER_ID), eq("deepseek"), eq("deepseek-v4-pro"), eq("llm"),
                any(BigDecimal.class), eq(BigDecimal.ZERO), any(BigDecimal.class), any(BigDecimal.class),
                any(BigDecimal.class), eq("platform"), eq(true), eq("quiz"));
        verify(jdbc, never()).update(contains("UPDATE task_result SET quiz"), any(), any());
    }

    @Test
    void unusableOutputDoesNotOverwriteExistingQuiz() {
        stubTask("DONE", MODEL_SELECTOR);
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"questions\":[{\"question\":\"只有一题？\",\"answer\":\"是\"}]}", 80, 20));
        when(catalog.load("llm")).thenReturn(List.of(PRO));

        ApiException e = assertThrows(ApiException.class, () -> service(false).generate(USER_ID, TASK_ID));

        assertEquals(503, e.getStatus());
        assertEquals(QuizService.BAD_OUTPUT_MESSAGE, e.getMessage());
        verify(jdbc, never()).update(contains("UPDATE task_result SET quiz"), any(), any());
    }

    /** 用户 Key 生成自测题：只调用户 Key 模型、usage(source='quiz') 记 user、Scope 请求内关闭。 */
    @Test
    void userKeyIsUsedForQuizAndUsageIsUserFunded() {
        stubTask("DONE", MODEL_SELECTOR);
        java.util.List<UserKeyModelProvider.Scope> scopes = new java.util.ArrayList<>();
        when(byok.openForTask(TASK_ID)).thenAnswer(invocation -> {
            UserKeyModelProvider.Scope scope = new UserKeyModelProvider.Scope(userModel);
            scopes.add(scope);
            return scope;
        });
        when(userModel.call(any(Prompt.class))).thenReturn(response(THREE_QUESTIONS, 120, 60));
        when(catalog.load("llm")).thenReturn(List.of(PRO));

        QuizService.QuizResponse response = service(false, byok).generate(USER_ID, TASK_ID);

        assertEquals(3, response.questions().size());
        verify(userModel).call(any(Prompt.class));
        verify(provider, never()).getIfAvailable(); // 有 Key 仍调平台模型是反例
        BigDecimal unitsIn = BigDecimal.valueOf(120);
        BigDecimal unitsOut = BigDecimal.valueOf(60);
        BigDecimal priceIn = Pricing.llmUnitPrice(PRO.priceInPerM());
        BigDecimal priceOut = Pricing.llmUnitPrice(PRO.priceOutPerM());
        verify(jdbc).update(contains("INSERT INTO usage_record"),
                eq(TASK_ID), eq(USER_ID), eq("deepseek"), eq("deepseek-v4-pro"), eq("llm"),
                eq(unitsIn), eq(unitsOut), eq(priceIn), eq(priceOut),
                eq(Pricing.amount(unitsIn, priceIn, unitsOut, priceOut)),
                eq("user"), eq(false), eq("quiz"));
        assertThrows(IllegalStateException.class, scopes.get(0)::model, "Scope 必须在请求内关闭");
    }

    /** 用户 Key 调用失败 → 503 BYOK_UNAVAILABLE（固定码），不回退平台 Key、不记账、不覆盖 quiz。 */
    @Test
    void userKeyFailureReturns503ByokUnavailableWithoutPlatformFallback() {
        stubTask("DONE", MODEL_SELECTOR);
        when(byok.openForTask(TASK_ID))
                .thenAnswer(invocation -> new UserKeyModelProvider.Scope(userModel));
        when(userModel.call(any(Prompt.class))).thenThrow(new RuntimeException("401 Unauthorized"));

        ByokUnavailableException e = assertThrows(ByokUnavailableException.class,
                () -> service(false, byok).generate(USER_ID, TASK_ID));

        assertEquals(503, e.getStatus(), "同步入口由 ApiExceptionHandler 出 503（不是 500）");
        assertEquals(ByokUnavailableException.CODE, e.getCode());
        verify(provider, never()).getIfAvailable();
        verify(jdbc, never()).update(contains("INSERT INTO usage_record"), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any());
        verify(jdbc, never()).update(contains("UPDATE task_result SET quiz"), any(), any());
    }

    /** 解密失败（provider 抛固定异常）→ 503 BYOK_UNAVAILABLE，不冒泡 500。 */
    @Test
    void decryptFailureReturns503ByokUnavailable() {
        stubTask("DONE", MODEL_SELECTOR);
        when(byok.openForTask(TASK_ID)).thenThrow(new ByokUnavailableException());

        ApiException e = assertThrows(ApiException.class, () -> service(false, byok).generate(USER_ID, TASK_ID));

        assertEquals(503, e.getStatus());
        assertEquals("BYOK_UNAVAILABLE", e.getCode());
    }

    @Test
    void extraQuestionsAreTruncatedToThree() throws Exception {
        stubTask("DONE", MODEL_SELECTOR);
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenReturn(response("""
                {"questions":[{"question":"Q1","answer":"A1"},{"question":"Q2","answer":"A2"},
                {"question":"Q3","answer":"A3"},{"question":"Q4","answer":"A4"}]}
                """, 10, 5));
        when(catalog.load("llm")).thenReturn(List.of(PRO));

        QuizService.QuizResponse response = service(false).generate(USER_ID, TASK_ID);

        assertEquals(3, response.questions().size(), "最多存 3 题");
        verify(jdbc).update(contains("UPDATE task_result SET quiz"), any(String.class), eq(TASK_ID));
    }
}
