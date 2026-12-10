package com.meetingnotes.key;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;

/**
 * P4-C3b：用**用户自带 Key** 现场构建一个云档 {@link ChatModel}（OpenAI 兼容，单次任务作用域）。
 *
 * <p>口径写死（与平台 Key 路径对齐，换的只有 api-key）：
 * <ul>
 *   <li>base-url / completions-path / 默认 max-tokens / temperature 全部取现有 {@code spring.ai.openai.*}
 *       配置——BYOK 不改供应商、不改模型降级链（P2 的 per-request {@code ChatOptions.model(...)} 照常生效）；</li>
 *   <li>超时/错误处理复用容器的 {@link RestClient.Builder}（{@code AsrHttpClientConfig} 的 5s/120s 路由）
 *       与 Spring AI 的 {@link RetryTemplate}/{@link ResponseErrorHandler} 自动配置，行为与平台 Key 一致；</li>
 *   <li>明文 Key 只在 {@link #create(String)} 方法栈内存在：不写字段、不写日志、不进异常 message；
 *       构建出的 model 由调用方在 try-with-resources 里用、用完即丢（{@link UserKeyModelProvider.Scope}）。</li>
 * </ul>
 *
 * <p>base-url 为空（本部署未启用云档）时 {@link #configured()} 为 false：BYOK 无处可调，
 * 执行侧按平台路径继续（不伪造一个供应商地址）。
 */
@Component
public class ByokChatModelFactory {

    private final String baseUrl;
    private final String completionsPath;
    private final String defaultModel;
    private final Integer maxTokens;
    private final Double temperature;
    private final RestClient.Builder restClientBuilder;
    private final ObjectProvider<RetryTemplate> retryTemplate;
    private final ObjectProvider<ResponseErrorHandler> responseErrorHandler;

    public ByokChatModelFactory(
            @Value("${spring.ai.openai.base-url:}") String baseUrl,
            @Value("${spring.ai.openai.chat.completions-path:/v1/chat/completions}") String completionsPath,
            @Value("${spring.ai.openai.chat.options.model:}") String defaultModel,
            @Value("${spring.ai.openai.chat.options.max-tokens:8192}") Integer maxTokens,
            @Value("${spring.ai.openai.chat.options.temperature:0.0}") Double temperature,
            RestClient.Builder restClientBuilder,
            ObjectProvider<RetryTemplate> retryTemplate,
            ObjectProvider<ResponseErrorHandler> responseErrorHandler) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.completionsPath = completionsPath == null ? "" : completionsPath.trim();
        this.defaultModel = defaultModel == null ? "" : defaultModel.trim();
        this.maxTokens = maxTokens;
        this.temperature = temperature;
        this.restClientBuilder = restClientBuilder;
        this.retryTemplate = retryTemplate;
        this.responseErrorHandler = responseErrorHandler;
    }

    /** 有 base-url 才能构建（否则本部署没有云档入口，BYOK 不生效）。 */
    public boolean configured() {
        return !baseUrl.isEmpty();
    }

    /**
     * 用给定明文 Key 构建一次性的云档 ChatModel。
     *
     * <p>每个 model 独占一个 {@link OpenAiApi}（api-key 只在其中）；调用方必须保证不跨任务复用、
     * 不放进静态字段/缓存/日志。apiKey 由调用方从密文解出，本方法不做任何持久化。
     */
    public ChatModel create(String apiKey) {
        OpenAiApi.Builder apiBuilder = OpenAiApi.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .completionsPath(completionsPath)
                .restClientBuilder(restClientBuilder.clone());
        ResponseErrorHandler errorHandler = responseErrorHandler.getIfAvailable();
        if (errorHandler != null) {
            apiBuilder.responseErrorHandler(errorHandler);
        }
        OpenAiApi api = apiBuilder.build();
        OpenAiChatModel.Builder builder = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(defaultOptions());
        RetryTemplate template = retryTemplate.getIfAvailable();
        if (template != null) {
            builder.retryTemplate(template);
        }
        return builder.build();
    }

    /**
     * 默认选项：与平台云档同源（{@code spring.ai.openai.chat.options.*}）。
     * 模型名留空时不设——P2 的 per-request {@code ChatOptions.model(...)} 会覆盖；平台配置了默认模型时跟随它。
     */
    private OpenAiChatOptions defaultOptions() {
        OpenAiChatOptions.Builder options = OpenAiChatOptions.builder();
        if (!defaultModel.isEmpty()) {
            options.model(defaultModel);
        }
        if (maxTokens != null) {
            options.maxTokens(maxTokens);
        }
        if (temperature != null) {
            options.temperature(temperature);
        }
        return options.build();
    }
}
