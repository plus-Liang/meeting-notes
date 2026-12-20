package com.meetingnotes.key;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * D-419：BYOK 真实可用性探测——用用户的 Key 发一次最小请求，避免"格式对但已失效"的 Key
 * 被标成可用、之后任务失败且不回退平台 Key。
 *
 * <p>只访问<b>管理员配置的</b>云 LLM base-url（用户无法指定地址，避免 SSRF），路径固定
 * {@code /models}；Key 只在内存里用一次，不落日志、不进异常消息。
 *
 * <p>结果口径：
 * <ul>
 *   <li>{@link Status#OK}：2xx；</li>
 *   <li>{@link Status#INVALID}：401/403（Key 无效/过期）；</li>
 *   <li>{@link Status#RATE_LIMITED}：429；</li>
 *   <li>{@link Status#UNREACHABLE}：超时/连接失败/5xx；</li>
 *   <li>{@link Status#NOT_CONFIGURED}：未配置云 LLM（{@code LLM_BASE_URL} 为空）。</li>
 * </ul>
 */
@Component
public class DeepSeekKeyProbe {

    public enum Status { OK, INVALID, RATE_LIMITED, UNREACHABLE, NOT_CONFIGURED }

    public record Result(Status status, int httpStatus) {
        static Result of(Status status, int httpStatus) {
            return new Result(status, httpStatus);
        }
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final String baseUrl;
    private final Duration timeout;
    private final HttpClient client;

    @org.springframework.beans.factory.annotation.Autowired
    public DeepSeekKeyProbe(@Value("${spring.ai.openai.base-url:}") String baseUrl) {
        this(baseUrl, TIMEOUT, HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
    }

    /** 测试用：可注入更短超时与自定义 client。 */
    DeepSeekKeyProbe(String baseUrl, Duration timeout, HttpClient client) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.trim();
        this.timeout = timeout;
        this.client = client;
    }

    public Result probe(String apiKey) {
        if (baseUrl.isEmpty()) {
            return Result.of(Status.NOT_CONFIGURED, 0);
        }
        URI uri;
        try {
            uri = URI.create(baseUrl.replaceAll("/+$", "") + "/models");
        } catch (IllegalArgumentException e) {
            return Result.of(Status.NOT_CONFIGURED, 0);
        }
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .header("Accept", "application/json")
                .GET()
                .build();
        try {
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            int code = response.statusCode();
            if (code >= 200 && code < 300) {
                return Result.of(Status.OK, code);
            }
            if (code == 401 || code == 403) {
                return Result.of(Status.INVALID, code);
            }
            if (code == 429) {
                return Result.of(Status.RATE_LIMITED, code);
            }
            return Result.of(Status.UNREACHABLE, code);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.of(Status.UNREACHABLE, 0);
        } catch (Exception e) {
            // 超时/连接失败/协议异常：不打印 Key，也不回显底层细节
            return Result.of(Status.UNREACHABLE, 0);
        }
    }
}
