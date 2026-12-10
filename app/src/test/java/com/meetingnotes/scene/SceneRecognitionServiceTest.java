package com.meetingnotes.scene;

import com.meetingnotes.key.ByokUnavailableException;
import com.meetingnotes.key.UserKeyModelProvider;
import com.meetingnotes.usage.CatalogRow;
import com.meetingnotes.usage.ModelCatalogRepository;
import com.meetingnotes.usage.Pricing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.prompt.Prompt;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P3-C1 场景识别编排：规则 ≥0.8 不调模型、离线/空 Key/纯离线不调模型、LLM 结果采信与门槛、
 * usage_record(source='scene') 记账、任务行缺失/写库异常只降级不抛（任务不失败）。
 */
@ExtendWith(MockitoExtension.class)
class SceneRecognitionServiceTest {

    private static final long TASK_ID = 7L;
    private static final long USER_ID = 1L;
    private static final String LLM_SELECTOR = "deepseek/deepseek-flash";
    private static final String LOW_SIGNAL_TEXT = "今天上海天气不错，适合出门散步。";
    private static final String MEETING_TEXT = """
            主持人：今天的议程有三项。
            嘉宾：我们决定下周上线。
            主持人：下次评审定在周五。
            """;

    private static final CatalogRow FLASH = new CatalogRow(3, "deepseek", "deepseek-flash", "llm",
            null, new BigDecimal("0.3"), new BigDecimal("1.2"));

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

    private SceneRecognitionService service(boolean offlineMode) {
        return new SceneRecognitionService(jdbc, provider, catalog, offlineMode, null);
    }

    private SceneRecognitionService service(boolean offlineMode, com.meetingnotes.key.UserKeyModelProvider byokProvider) {
        return new SceneRecognitionService(jdbc, provider, catalog, offlineMode, byokProvider);
    }

    private void stubTask(Integer durationSec, String llmModel) {
        when(jdbc.query(contains("SELECT user_id, duration_sec, llm_model"),
                ArgumentMatchers.<ResultSetExtractor<SceneRecognitionService.TaskSceneRow>>any(), eq(TASK_ID)))
                .thenReturn(new SceneRecognitionService.TaskSceneRow(USER_ID, durationSec, llmModel));
    }

    private void stubLlm(String outputJson, int promptTokens, int completionTokens) {
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenReturn(response(outputJson, promptTokens, completionTokens));
        lenient().when(catalog.load("llm")).thenReturn(List.of(FLASH));
    }

    @Test
    void strongRulesWriteSceneWithoutCallingLlm() {
        stubTask(1800, LLM_SELECTOR);

        assertTrue(service(false).recognize(TASK_ID, MEETING_TEXT));

        verify(provider, never()).getIfAvailable();
        verify(jdbc).update(contains("UPDATE task SET scene"), eq("meeting"), eq(0.95), eq(TASK_ID));
        verify(jdbc, never()).update(contains("INSERT INTO usage_record"), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void pureOfflineTaskUsesRulesOnlyAndNeverCallsLlm() {
        stubTask(120, null);

        assertTrue(service(false).recognize(TASK_ID, LOW_SIGNAL_TEXT));

        verify(provider, never()).getIfAvailable();
        verify(jdbc).update(contains("UPDATE task SET scene"), eq("generic"), eq(0.0), eq(TASK_ID));
        verify(jdbc, never()).update(contains("INSERT INTO usage_record"), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void offlineModeBlocksLlmEvenWhenTaskModelConfigured() {
        stubTask(120, LLM_SELECTOR);

        assertTrue(service(true).recognize(TASK_ID, LOW_SIGNAL_TEXT));

        verify(provider, never()).getIfAvailable();
        verify(jdbc).update(contains("UPDATE task SET scene"), eq("generic"), eq(0.0), eq(TASK_ID));
    }

    @Test
    void emptyKeyBlocksLlmAndSceneStillWritten() {
        stubTask(120, LLM_SELECTOR);
        when(provider.getIfAvailable()).thenReturn(null);

        assertTrue(service(false).recognize(TASK_ID, LOW_SIGNAL_TEXT));

        verify(jdbc).update(contains("UPDATE task SET scene"), eq("generic"), eq(0.0), eq(TASK_ID));
        verify(jdbc, never()).update(contains("INSERT INTO usage_record"), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void llmDecisionIsStoredAndMeteredWithSceneSource() {
        stubTask(120, LLM_SELECTOR);
        stubLlm("{\"scene\":\"course\",\"confidence\":0.88,\"reason\":\"有例题和公式\"}", 120, 40);

        assertTrue(service(false).recognize(TASK_ID, LOW_SIGNAL_TEXT));

        verify(jdbc).update(contains("UPDATE task SET scene"), eq("course"), eq(0.88), eq(TASK_ID));
        BigDecimal unitsIn = BigDecimal.valueOf(120);
        BigDecimal unitsOut = BigDecimal.valueOf(40);
        BigDecimal priceIn = Pricing.llmUnitPrice(FLASH.priceInPerM());
        BigDecimal priceOut = Pricing.llmUnitPrice(FLASH.priceOutPerM());
        verify(jdbc).update(contains("INSERT INTO usage_record"),
                eq(TASK_ID), eq(USER_ID), eq("deepseek"), eq("deepseek-flash"), eq("llm"),
                eq(unitsIn), eq(unitsOut), eq(priceIn), eq(priceOut),
                eq(Pricing.amount(unitsIn, priceIn, unitsOut, priceOut)),
                eq("platform"), eq(false), eq("scene"));
    }

    @Test
    void llmBelowFloorFallsToGeneric() {
        stubTask(120, LLM_SELECTOR);
        stubLlm("{\"scene\":\"course\",\"confidence\":0.40,\"reason\":\"拿不准\"}", 10, 5);

        assertTrue(service(false).recognize(TASK_ID, LOW_SIGNAL_TEXT));

        verify(jdbc).update(contains("UPDATE task SET scene"), eq("generic"), eq(0.4), eq(TASK_ID));
    }

    @Test
    void llmInterviewMapsToGeneric() {
        stubTask(600, LLM_SELECTOR);
        stubLlm("{\"scene\":\"interview\",\"confidence\":0.9,\"reason\":\"问答\"}", 10, 5);

        assertTrue(service(false).recognize(TASK_ID, LOW_SIGNAL_TEXT));

        verify(jdbc).update(contains("UPDATE task SET scene"), eq("generic"), eq(0.9), eq(TASK_ID));
    }

    @Test
    void llmFailureFallsBackToRulesAndStillMetersEstimatedRow() {
        stubTask(120, LLM_SELECTOR);
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("LLM 超时"));
        when(catalog.load("llm")).thenReturn(List.of(FLASH));

        assertTrue(service(false).recognize(TASK_ID, LOW_SIGNAL_TEXT));

        verify(jdbc).update(contains("UPDATE task SET scene"), eq("generic"), eq(0.0), eq(TASK_ID));
        verify(jdbc).update(contains("INSERT INTO usage_record"),
                eq(TASK_ID), eq(USER_ID), eq("deepseek"), eq("deepseek-flash"), eq("llm"),
                any(BigDecimal.class), eq(BigDecimal.ZERO), any(BigDecimal.class), any(BigDecimal.class),
                any(BigDecimal.class), eq("platform"), eq(true), eq("scene"));
    }

    @Test
    void missingTaskDoesNotWriteOrThrow() {
        when(jdbc.query(contains("SELECT user_id, duration_sec, llm_model"),
                ArgumentMatchers.<ResultSetExtractor<SceneRecognitionService.TaskSceneRow>>any(), eq(TASK_ID)))
                .thenReturn(null);

        assertFalse(service(false).recognize(TASK_ID, MEETING_TEXT));

        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void databaseFailureIsCaughtSoTaskNeverFails() {
        stubTask(1800, LLM_SELECTOR);
        when(jdbc.update(contains("UPDATE task SET scene"), any(), any(), any()))
                .thenThrow(new RuntimeException("DB 瞬时故障"));

        assertFalse(service(false).recognize(TASK_ID, MEETING_TEXT));
    }

    /* ---- P4-C3b：场景分类的 BYOK 执行路由 ---- */

    /** 有 active 用户 Key：分类只调用户 Key 模型，usage(source='scene') 记 user，Scope 用完即关。 */
    @Test
    void userKeySceneClassificationUsesUserKeyAndUserFunding() {
        stubTask(120, LLM_SELECTOR);
        java.util.List<UserKeyModelProvider.Scope> scopes = new java.util.ArrayList<>();
        when(byok.openForTask(TASK_ID)).thenAnswer(invocation -> {
            UserKeyModelProvider.Scope scope = new UserKeyModelProvider.Scope(userModel);
            scopes.add(scope);
            return scope;
        });
        when(userModel.call(any(Prompt.class)))
                .thenReturn(response("{\"scene\":\"course\",\"confidence\":0.88,\"reason\":\"有例题\"}", 120, 40));
        when(catalog.load("llm")).thenReturn(List.of(FLASH));

        assertTrue(service(false, byok).recognize(TASK_ID, LOW_SIGNAL_TEXT));

        verify(userModel).call(any(Prompt.class));
        verify(provider, never()).getIfAvailable(); // 有 Key 仍调平台模型是反例
        verify(jdbc).update(contains("UPDATE task SET scene"), eq("course"), eq(0.88), eq(TASK_ID));
        BigDecimal unitsIn = BigDecimal.valueOf(120);
        BigDecimal unitsOut = BigDecimal.valueOf(40);
        BigDecimal priceIn = Pricing.llmUnitPrice(FLASH.priceInPerM());
        BigDecimal priceOut = Pricing.llmUnitPrice(FLASH.priceOutPerM());
        verify(jdbc).update(contains("INSERT INTO usage_record"),
                eq(TASK_ID), eq(USER_ID), eq("deepseek"), eq("deepseek-flash"), eq("llm"),
                eq(unitsIn), eq(unitsOut), eq(priceIn), eq(priceOut),
                eq(Pricing.amount(unitsIn, priceIn, unitsOut, priceOut)),
                eq("user"), eq(false), eq("scene"));
        assertEquals(1, scopes.size());
        assertThrows(IllegalStateException.class, scopes.get(0)::model, "Scope 必须在请求内关闭，不泄漏到请求之外");
    }

    /** BYOK 功能在但该用户没有 active Key → 保持平台 Key + funded_by=platform（现状）。 */
    @Test
    void noUserKeySceneClassificationStaysPlatformFunded() {
        stubTask(120, LLM_SELECTOR);
        when(byok.openForTask(TASK_ID)).thenReturn(null);
        stubLlm("{\"scene\":\"course\",\"confidence\":0.88,\"reason\":\"有例题\"}", 120, 40);

        assertTrue(service(false, byok).recognize(TASK_ID, LOW_SIGNAL_TEXT));

        verify(chatModel).call(any(Prompt.class));
        verifyNoInteractions(userModel);
        verify(jdbc).update(contains("INSERT INTO usage_record"),
                eq(TASK_ID), eq(USER_ID), eq("deepseek"), eq("deepseek-flash"), eq("llm"),
                any(BigDecimal.class), any(BigDecimal.class), any(BigDecimal.class), any(BigDecimal.class),
                any(BigDecimal.class), eq("platform"), eq(false), eq("scene"));
    }

    /** 用户 Key 分类调用失败：任务按 BYOK_UNAVAILABLE 失败，不吞成 generic、不写平台行。 */
    @Test
    void userKeyClassificationFailureFailsTaskWithoutPlatformFallback() {
        stubTask(120, LLM_SELECTOR);
        when(byok.openForTask(TASK_ID))
                .thenAnswer(invocation -> new UserKeyModelProvider.Scope(userModel));
        when(userModel.call(any(Prompt.class))).thenThrow(new RuntimeException("401 Unauthorized"));

        assertThrows(ByokUnavailableException.class, () -> service(false, byok).recognize(TASK_ID, LOW_SIGNAL_TEXT));

        verify(provider, never()).getIfAvailable();
        verify(jdbc, never()).update(contains("UPDATE task SET scene"), any(), any(), any());
        verify(jdbc, never()).update(contains("INSERT INTO usage_record"), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** 解密失败（provider 抛固定异常）→ 原样上抛给 worker，不被场景识别的兜底吞掉。 */
    @Test
    void decryptFailurePropagatesFromSceneRecognition() {
        stubTask(120, LLM_SELECTOR);
        when(byok.openForTask(TASK_ID)).thenThrow(new ByokUnavailableException());

        assertThrows(ByokUnavailableException.class, () -> service(false, byok).recognize(TASK_ID, LOW_SIGNAL_TEXT));

        verify(jdbc, never()).update(contains("UPDATE task SET scene"), any(), any(), any());
    }

    private static ChatResponse response(String text, int promptTokens, int completionTokens) {
        Generation generation = new Generation(new AssistantMessage(text),
                ChatGenerationMetadata.builder().finishReason("stop").build());
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(new DefaultUsage(promptTokens, completionTokens)).build();
        return new ChatResponse(List.of(generation), metadata);
    }
}
