package com.meetingnotes.ai;

import com.meetingnotes.key.ByokUnavailableException;
import com.meetingnotes.key.UserKeyModelProvider;
import com.meetingnotes.model.TaskRuntimeModels;
import com.meetingnotes.usage.UsageMeter;
import com.meetingnotes.usage.UsageSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P4-C3b：结构化的 BYOK 执行路由——有 active 用户 Key 时**只**用用户 Key 模型（平台 ChatModel 零调用）、
 * 计量打 {@code funded_by=user}；无 Key 走平台路径；用户 Key 调用失败抛 {@link ByokUnavailableException}
 * 让任务按 {@code BYOK_UNAVAILABLE} 失败，**绝不静默回退平台 Key / 抽取式**。
 */
@ExtendWith(MockitoExtension.class)
class StructuringServiceByokTest {

    private static final String TRANSCRIPT = "由张三负责整理材料，下周三截止。";
    private static final String VALID_JSON = "{\"summary\":\"会议讨论了材料整理\",\"keywords\":[\"材料整理\"],"
            + "\"todos\":[{\"action\":\"整理材料\",\"owner\":\"张三\",\"deadline\":\"下周三\"}]}";

    @Mock
    private ChatModel cloudModel;
    @Mock
    private ChatModel localModel;
    @Mock
    private ChatModel userModel;
    @Mock
    private ObjectProvider<ChatModel> cloudProvider;
    @Mock
    private ObjectProvider<ChatModel> localProvider;
    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private OllamaProbe probe;
    @Mock
    private GlossaryTermSource termSource;
    @Mock
    private UserKeyModelProvider byok;

    private final TodoService todoService = new TodoService();

    @AfterEach
    void tearDown() {
        UsageMeter.clear();
    }

    private StructuringService service() {
        AiStructuringRouter router = new AiStructuringRouter(true, false, false, "", probe);
        return new StructuringService(cloudProvider, localProvider, router, todoService, termSource, jdbc,
                true, 8000, byok);
    }

    private static ChatResponse response(String text, String finishReason) {
        Generation generation = new Generation(new AssistantMessage(text == null ? "" : text),
                ChatGenerationMetadata.builder().finishReason(finishReason).build());
        return new ChatResponse(List.of(generation));
    }

    private void stubTaskModels(long taskId, String llmModel) {
        Map<String, Object> row = new HashMap<>();
        row.put("asr_model", "local/faster-whisper-small");
        row.put("llm_model", llmModel);
        when(jdbc.queryForList(TaskRuntimeModels.SELECT_TASK_MODELS, taskId)).thenReturn(List.of(row));
    }

    private UsageSnapshot runAndFinish(long taskId) {
        UsageMeter.begin(taskId);
        try {
            assertTrue(service().structure(taskId, TRANSCRIPT));
            return UsageMeter.finish();
        } finally {
            UsageMeter.clear();
        }
    }

    /** 有 active 用户 Key：用户 Key 模型是唯一被调用的模型，且计量记 user。 */
    @Test
    void activeUserKeyIsTheOnlyModelCalledAndUsageIsUserFunded() {
        stubTaskModels(90L, "deepseek/deepseek-v4-pro");
        UserKeyModelProvider.Scope real = new UserKeyModelProvider.Scope(userModel);
        when(byok.openForTask(90L)).thenReturn(real);
        when(userModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        UsageSnapshot usage = runAndFinish(90L);

        verify(userModel, times(1)).call(any(Prompt.class));
        verifyNoInteractions(cloudModel, localModel); // 有 Key 仍走平台 Key 是反例
        assertTrue(usage.userFunded(), "用用户 Key → funded_by=user");
        assertEquals("deepseek-v4-pro", usage.llmModel());
        verify(jdbc).update(contains("UPDATE task_result"), eq("会议讨论了材料整理"),
                anyString(), anyString(), isNull(), eq("CLOUD"), eq("meeting"), eq(90L));
    }

    /** 没有 active Key：完全走平台路径，计量记 platform（与 C3b 之前一致）。 */
    @Test
    void noUserKeyKeepsPlatformPathAndPlatformFunding() {
        stubTaskModels(91L, "deepseek/deepseek-flash");
        when(byok.openForTask(91L)).thenReturn(null);
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        UsageSnapshot usage = runAndFinish(91L);

        verify(cloudModel, times(1)).call(any(Prompt.class));
        verifyNoInteractions(userModel);
        assertFalse(usage.userFunded());
        assertEquals("deepseek-flash", usage.llmModel());
    }

    /** 用户 Key 401：任务失败（BYOK_UNAVAILABLE），不降档、不落库、不碰平台模型。 */
    @Test
    void userKeyCallFailureFailsTaskWithoutPlatformFallback() {
        stubTaskModels(92L, "deepseek/deepseek-v4-pro");
        when(byok.openForTask(92L)).thenAnswer(inv -> new UserKeyModelProvider.Scope(userModel));
        when(userModel.call(any(Prompt.class))).thenThrow(new RuntimeException("401 Unauthorized"));

        assertThrows(ByokUnavailableException.class, () -> service().structure(92L, TRANSCRIPT));

        verify(userModel, times(1)).call(any(Prompt.class)); // pro 失败即止：不再试 flash
        verifyNoInteractions(cloudModel, localModel);
        verify(jdbc, never()).update(contains("UPDATE task_result"),
                anyString(), anyString(), anyString(), any(), anyString(), anyString(), eq(92L));
    }

    /** 解密失败（provider 抛固定异常）：原样上抛给 worker，不得被吞成抽取式。 */
    @Test
    void decryptFailurePropagatesAsByokUnavailable() {
        stubTaskModels(93L, "deepseek/deepseek-flash");
        when(byok.openForTask(93L)).thenThrow(new ByokUnavailableException());

        assertThrows(ByokUnavailableException.class, () -> service().structure(93L, TRANSCRIPT));

        verifyNoInteractions(cloudModel, localModel, userModel);
    }

    /** 用户 Key 200 但不是合法 JSON：属于「输出不可用」而非「调用失败」——沿用既有降级（EXTRACTIVE），仍记 user。 */
    @Test
    void userKeyGarbageOutputStillDegradesToExtractiveButStaysUserFunded() {
        stubTaskModels(94L, "deepseek/deepseek-flash");
        when(byok.openForTask(94L)).thenAnswer(inv -> new UserKeyModelProvider.Scope(userModel));
        when(userModel.call(any(Prompt.class))).thenReturn(response("这不是 JSON", "stop"));

        UsageSnapshot usage = runAndFinish(94L);

        verify(jdbc).update(contains("UPDATE task_result"), anyString(), anyString(), anyString(),
                isNull(), eq("EXTRACTIVE"), eq("meeting"), eq(94L));
        assertTrue(usage.userFunded(), "tokens 已由用户 Key 消耗 → 仍记 user");
        verifyNoInteractions(cloudModel, localModel);
    }

    /** 超长稿分段（N+1 次调用）同样走用户 Key：次数不变、平台模型零调用。 */
    @Test
    void longTranscriptSegmentationAlsoUsesUserKey() {
        stubTaskModels(95L, "deepseek/deepseek-flash");
        AiStructuringRouter router = new AiStructuringRouter(true, false, false, "", probe);
        StructuringService segmented = new StructuringService(cloudProvider, localProvider, router, todoService,
                termSource, jdbc, true, 200, byok);
        when(byok.openForTask(95L)).thenAnswer(inv -> new UserKeyModelProvider.Scope(userModel));
        when(userModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));
        String text = "段一：" + "\u7532".repeat(98) + "。\n\n" + "段二：" + "\u4e59".repeat(98) + "。"; // 206 字 → 2 段

        UsageMeter.begin(95L);
        try {
            assertTrue(segmented.structure(95L, text));
        } finally {
            UsageMeter.clear();
        }

        verify(userModel, times(3)).call(any(Prompt.class)); // 2 段 + 1 次合并
        verifyNoInteractions(cloudModel, localModel);
    }

    /** 旧三档路径（查不到任务行）不做 BYOK（无从知道归属）：行为与 C3b 之前逐字一致。 */
    @Test
    void legacyPlanDoesNotResolveUserKey() {
        // jdbc.queryForList 未打桩 → 返回空列表 = 任务行查不到 → legacy
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        assertTrue(service().structure(96L, TRANSCRIPT));

        verify(cloudModel).call(any(Prompt.class));
        verify(byok, never()).openForTask(96L);
        verifyNoInteractions(userModel);
    }

    /** 任务级模型请求的 model 必须仍是 P2 的任务模型（BYOK 只换 Key、不换模型链）。 */
    @Test
    void userKeyModelStillGetsPerRequestTaskModel() {
        stubTaskModels(97L, "deepseek/deepseek-v4-pro");
        when(byok.openForTask(97L)).thenAnswer(inv -> new UserKeyModelProvider.Scope(userModel));
        when(userModel.call(any(Prompt.class))).thenReturn(response(VALID_JSON, "stop"));

        org.mockito.ArgumentCaptor<Prompt> captor = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        assertTrue(service().structure(97L, TRANSCRIPT));
        verify(userModel).call(captor.capture());

        OpenAiChatOptions options = (OpenAiChatOptions) captor.getValue().getOptions();
        assertEquals("deepseek-v4-pro", options.getModel(), "BYOK 不改变 P2 的任务模型选择");
    }
}
