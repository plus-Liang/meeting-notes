package com.meetingnotes.key;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * P4-C3b：用户 Key 模型的构建口径——**换的只有 Authorization**，base-url/completions-path/
 * 默认 max-tokens/temperature 与平台云档同源（spring.ai.openai.*），per-request model 照旧生效。
 *
 * <p>可证伪断言：Authorization 必须是用户 Key（不是平台 key）；请求体带任务模型与 8192 预算；
 * base-url 为空时 {@code configured()=false}（BYOK 无处可调，不得伪造地址）。
 */
class ByokChatModelFactoryTest {

    private static final String USER_KEY = "sk-user-p4c3b-test-aaaa1111";
    private static final String COMPLETION = "{\"id\":\"stub-1\",\"object\":\"chat.completion\",\"created\":1,"
            + "\"model\":\"deepseek-flash\",\"choices\":[{\"index\":0,"
            + "\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}";

    private static <T> ObjectProvider<T> emptyProvider() {
        return new ObjectProvider<>() {
            @Override public T getObject(Object... args) { return null; }
            @Override public T getIfAvailable() { return null; }
            @Override public T getIfUnique() { return null; }
            @Override public T getObject() { return null; }
        };
    }

    private static ByokChatModelFactory factory(RestClient.Builder builder, String baseUrl,
                                                String defaultModel, int maxTokens, double temperature) {
        return new ByokChatModelFactory(baseUrl, "/v1/chat/completions", defaultModel, maxTokens, temperature,
                builder, emptyProvider(), emptyProvider());
    }

    @Test
    void userKeyGoesToAuthorizationHeaderAndModelIsPerRequest() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(once(), requestTo("http://llm.test/v1/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer " + USER_KEY))
                .andExpect(jsonPath("$.model").value("deepseek-v4-pro"))
                .andExpect(jsonPath("$.max_tokens").value(8192))
                .andExpect(jsonPath("$.temperature").value(0.0))
                .andRespond(withSuccess(COMPLETION, MediaType.APPLICATION_JSON));

        ChatModel model = factory(builder, "http://llm.test", "deepseek-flash", 8192, 0.0).create(USER_KEY);
        ChatResponse response = model.call(new Prompt("你好",
                OpenAiChatOptions.builder().model("deepseek-v4-pro").build()));

        assertNotNull(response);
        assertEquals("ok", response.getResult().getOutput().getText());
        server.verify();
    }

    @Test
    void defaultOptionsFollowPlatformConfigWhenNoPerRequestOverride() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(once(), requestTo("http://llm.test/v1/chat/completions"))
                .andExpect(header("Authorization", "Bearer " + USER_KEY))
                .andExpect(jsonPath("$.model").value("deepseek-flash"))
                .andExpect(jsonPath("$.max_tokens").value(8192))
                .andExpect(jsonPath("$.temperature").value(0.0))
                .andRespond(withSuccess(COMPLETION, MediaType.APPLICATION_JSON));

        factory(builder, "http://llm.test", "deepseek-flash", 8192, 0.0).create(USER_KEY).call(new Prompt("hi"));

        server.verify();
    }

    @Test
    void blankBaseUrlMeansByokCannotBeRouted() {
        ByokChatModelFactory blank = factory(RestClient.builder(), "", "deepseek-flash", 8192, 0.0);
        ByokChatModelFactory spaced = factory(RestClient.builder(), "   ", "deepseek-flash", 8192, 0.0);

        assertFalse(blank.configured(), "未配置 base-url → BYOK 不生效（按平台路径）");
        assertFalse(spaced.configured());
        assertTrue(factory(RestClient.builder(), "http://llm.test", "", 8192, 0.0).configured());
    }
}
