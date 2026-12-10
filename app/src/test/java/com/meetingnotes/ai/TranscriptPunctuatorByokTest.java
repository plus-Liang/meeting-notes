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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P4-C3b：标点步骤的 BYOK 路由——有用户 Key 用用户 Key（计量 funded_by=user）；
 * 调用失败抛 {@link ByokUnavailableException}（任务失败），**不**像原来那样只留空继续。
 */
@ExtendWith(MockitoExtension.class)
class TranscriptPunctuatorByokTest {

    private static final String TRANSCRIPT = "我们开会讨论一下项目进度然后张三说下周三之前要提交材料大家都同意了";
    private static final String PUNCTUATED = "我们开会讨论一下项目进度。然后张三说，下周三之前要提交材料，大家都同意了。";

    @Mock
    private ChatModel cloudModel;
    @Mock
    private ChatModel userModel;
    @Mock
    private ObjectProvider<ChatModel> cloudProvider;
    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private UserKeyModelProvider byok;

    @AfterEach
    void tearDown() {
        UsageMeter.clear();
    }

    private TranscriptPunctuator punctuator() {
        return new TranscriptPunctuator(cloudProvider, jdbc, 6000, byok);
    }

    private static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text),
                ChatGenerationMetadata.builder().finishReason("stop").build())));
    }

    private void stubTaskModel(long taskId) {
        Map<String, Object> row = new HashMap<>();
        row.put("asr_model", null);
        row.put("llm_model", "deepseek/deepseek-flash");
        when(jdbc.queryForList(TaskRuntimeModels.SELECT_TASK_MODELS, taskId)).thenReturn(List.of(row));
    }

    @Test
    void userKeyIsUsedForPunctuationAndMarkedUserFunded() {
        stubTaskModel(120L);
        when(byok.openForTask(120L)).thenReturn(new UserKeyModelProvider.Scope(userModel));
        when(userModel.call(any(Prompt.class))).thenReturn(response(PUNCTUATED));

        UsageMeter.begin(120L);
        UsageSnapshot usage;
        try {
            assertTrue(punctuator().punctuateAndPersist(120L, TRANSCRIPT));
            usage = UsageMeter.finish();
        } finally {
            UsageMeter.clear();
        }

        verify(userModel).call(any(Prompt.class));
        verifyNoInteractions(cloudModel); // 有 Key 仍调平台模型是反例
        verify(jdbc).update(contains("transcript_punctuated"), eq(PUNCTUATED), eq(120L));
        assertTrue(usage.userFunded());
    }

    @Test
    void userKeyFailureFailsTaskInsteadOfSilentlyLeavingPunctuationEmpty() {
        stubTaskModel(121L);
        when(byok.openForTask(121L)).thenReturn(new UserKeyModelProvider.Scope(userModel));
        when(userModel.call(any(Prompt.class))).thenThrow(new RuntimeException("403 Forbidden"));

        assertThrows(ByokUnavailableException.class, () -> punctuator().punctuateAndPersist(121L, TRANSCRIPT));

        verifyNoInteractions(cloudModel);
        verify(jdbc, never()).update(anyString(), any(), any());
    }

    @Test
    void withoutUserKeyPlatformModelIsStillUsed() {
        stubTaskModel(122L);
        when(byok.openForTask(122L)).thenReturn(null);
        when(cloudProvider.getIfAvailable()).thenReturn(cloudModel);
        when(cloudModel.call(any(Prompt.class))).thenReturn(response(PUNCTUATED));

        UsageMeter.begin(122L);
        UsageSnapshot usage;
        try {
            assertTrue(punctuator().punctuateAndPersist(122L, TRANSCRIPT));
            usage = UsageMeter.finish();
        } finally {
            UsageMeter.clear();
        }

        verify(cloudModel).call(any(Prompt.class));
        verifyNoInteractions(userModel);
        assertFalse(usage.userFunded());
        verify(jdbc).update(contains("transcript_punctuated"), eq(PUNCTUATED), eq(122L));
    }
}
