package com.meetingnotes.scene;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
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
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3-C1 小 LLM 分类器：一次调用、max_tokens ≤300、模型名去 provider 前缀、JSON 解析/降级、真实与估算计量。
 */
@ExtendWith(MockitoExtension.class)
class SceneLlmClassifierTest {

    @Mock
    private ObjectProvider<ChatModel> provider;
    @Mock
    private ChatModel chatModel;

    private SceneLlmClassifier classifier() {
        return new SceneLlmClassifier(provider);
    }

    @Test
    void callsOnceWithTaskModelAnd300TokenCap() {
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"scene\":\"course\",\"confidence\":0.88,\"reason\":\"有例题和公式\"}", 120, 40));

        SceneLlmClassifier.Outcome outcome = classifier()
                .classify("deepseek/deepseek-flash", "我们来看例题", 120);

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(captor.capture());
        Prompt prompt = captor.getValue();
        OpenAiChatOptions options = (OpenAiChatOptions) prompt.getOptions();
        assertEquals("deepseek-flash", options.getModel(), "请求模型名必须去掉 provider/ 前缀");
        assertEquals(300, options.getMaxTokens(), "分类输出 ≤300 token");
        assertTrue(prompt.getContents().contains("\"scene\""), "提示词必须要求 scene 字段");

        assertEquals(Scene.COURSE, outcome.decision().scene());
        assertEquals(0.88, outcome.decision().confidence(), 1e-9);
        assertEquals(120L, outcome.promptTokens());
        assertEquals(40L, outcome.completionTokens());
        assertFalse(outcome.estimated(), "有真实 usage 时不得标估算");
    }

    @Test
    void interviewOutputIsDowngradedToGeneric() {
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"scene\":\"interview\",\"confidence\":0.9,\"reason\":\"问答\"}", 10, 5));

        SceneLlmClassifier.Outcome outcome = classifier().classify("deepseek-flash", "问：你怎么看？答：还行。", 600);

        assertEquals(Scene.GENERIC, outcome.decision().scene());
    }

    @Test
    void invalidJsonReturnsFailureButKeepsMetering() {
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenReturn(response("不是 JSON", 10, 5));

        SceneLlmClassifier.Outcome outcome = classifier().classify("deepseek-flash", "文本", 60);

        assertNull(outcome.decision(), "非法输出按分类失败处理");
        assertEquals(10L, outcome.promptTokens(), "token 已消耗，仍要记账");
        assertFalse(outcome.estimated());
    }

    @Test
    void missingUsageIsEstimated() {
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"scene\":\"meeting\",\"confidence\":0.7,\"reason\":\"议程\"}", null, null));

        SceneLlmClassifier.Outcome outcome = classifier().classify("deepseek-flash", "今天的议程", 600);

        assertEquals(Scene.MEETING, outcome.decision().scene());
        assertTrue(outcome.estimated(), "无真实 usage 必须标 estimated=true");
        assertTrue(outcome.promptTokens() > 0);
    }

    @Test
    void failureBeforeResponseIsEstimatedAndDoesNotThrow() {
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("LLM 超时"));

        SceneLlmClassifier.Outcome outcome = classifier().classify("deepseek-flash", "文本", 60);

        assertNull(outcome.decision());
        assertTrue(outcome.estimated());
        assertTrue(outcome.promptTokens() > 0, "失败调用按提示词字符估算 prompt token");
        assertEquals(0L, outcome.completionTokens());
    }

    @Test
    void noCloudModelMeansNoCallAndNoMetering() {
        when(provider.getIfAvailable()).thenReturn(null);

        assertNull(classifier().classify("deepseek-flash", "文本", 60));
    }

    @Test
    void promptTruncatesVeryLongTranscript() {
        when(provider.getIfAvailable()).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class))).thenReturn(response(
                "{\"scene\":\"generic\",\"confidence\":0.3,\"reason\":\"长文\"}", 1, 1));

        String longTranscript = "甲".repeat(SceneLlmClassifier.MAX_TRANSCRIPT_CHARS + 500);
        classifier().classify("deepseek-flash", longTranscript, 3600);

        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(chatModel).call(captor.capture());
        assertTrue(captor.getValue().getContents().contains("后文省略"));
    }

    private static ChatResponse response(String text, Integer promptTokens, Integer completionTokens) {
        Generation generation = new Generation(new AssistantMessage(text),
                ChatGenerationMetadata.builder().finishReason("stop").build());
        ChatResponseMetadata metadata = promptTokens == null
                ? ChatResponseMetadata.builder().build()
                : ChatResponseMetadata.builder().usage(new DefaultUsage(promptTokens, completionTokens)).build();
        return new ChatResponse(List.of(generation), metadata);
    }
}