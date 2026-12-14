package com.meetingnotes.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.config.AgentProxyProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;

/**
 * P6-C2（t3）：A → B（insight-agent）的**服务间转发客户端**（契约 §2 数据流、§3.4、§5.1）。
 *
 * <p>职责边界（写死）：
 * <ul>
 *   <li>只转发三个端点：{@code POST /sessions}、{@code GET /sessions/{id}}、{@code POST /sessions/{id}/retry}；</li>
 *   <li>身份**只**来自调用方传入的 {@code userId}（controller 从登录令牌取），绝不读请求体的身份字段；</li>
 *   <li>B 的响应**不原样透传**：统一经 {@link AgentSessionView#from} 按白名单重建，
 *       英文 {@code reason}/{@code debug}/{@code transcript} 永远到不了浏览器；</li>
 *   <li>B 的错误码**不原样透传**：按 HTTP 状态映射回 A 的冻结码与固定中文文案（§5.1）；</li>
 *   <li>日志只记 {@code op/user_id/session_id/status/http/latency_ms}（§6.3），不记正文/token/Key。</li>
 * </ul>
 *
 * <p>超时语义（§5.3）：connect 2s / read 10s 只覆盖「受理/读取」一跳。B 异步执行并立即回 202/200，
 * 所以读超时等于 B 不可用 → 504；连接被拒 → 503。A **不自动重试**：POST 超时后 B 可能已建会话，
 * 页面重试同一 (task,goal) 会命中同一会话（幂等），自动重试反而变成「重复请求」。
 */
@Component
public class AgentProxyClient {

    private static final Logger log = LoggerFactory.getLogger(AgentProxyClient.class);

    static final String TOKEN_HEADER = "X-Agent-Token";
    static final String USER_HEADER = "X-User-Id";
    static final String PATH_SESSIONS = "/api/v1/sessions";
    /** B 未给 {@code retry_after_seconds} 时的兜底（契约 §6.5：B 判定 5 秒，A 原样透传）。 */
    static final int DEFAULT_RETRY_AFTER_SECONDS = 5;

    /** 一次转发的原始结果：HTTP 状态 + 响应体文本（不解析，先判状态）。 */
    record Raw(int status, String body) {
    }

    /** 可替换的传输层：生产走 RestClient，单测注入桩（不启网络）。 */
    @FunctionalInterface
    interface Exchange {
        Raw send(HttpMethod method, String path, JsonNode body, long userId);
    }

    /** B 侧「不同键且已有 running」→ 429 {@code AGENT_BUSY}；带 B 透传的等待秒数（走 Retry-After 头）。 */
    public static final class BusyException extends ApiException {

        private final int retryAfterSeconds;

        BusyException(int retryAfterSeconds) {
            super(429, AgentSessionContract.CODE_AGENT_BUSY,
                    AgentSessionContract.busyMessage(retryAfterSeconds));
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public int retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    /** 调用语义：只影响 409 的落码（建会话=任务未完成；重试=不可重试；读取=结构异常）。 */
    private enum Operation {
        CREATE, GET, RETRY
    }

    private final AgentProxyProperties properties;
    private final ObjectMapper mapper;
    private final Exchange exchange;

    @Autowired
    public AgentProxyClient(AgentProxyProperties properties, ObjectMapper mapper) {
        this(properties, mapper, restExchange(properties));
    }

    /** 单测构造：注入桩传输层。 */
    AgentProxyClient(AgentProxyProperties properties, ObjectMapper mapper, Exchange exchange) {
        this.properties = properties;
        this.mapper = mapper;
        this.exchange = exchange;
    }

    /**
     * 发起会话（幂等由 B 判定）：新会话 202、已存在会话 202/200，由 controller 决定 HTTP 状态。
     *
     * @throws ApiException 400/404/409/429/502/503/504（见 §5.1）
     */
    public AgentSessionView create(long userId, long taskId, String goal) {
        ObjectNode body = mapper.createObjectNode();
        body.put("user_id", userId);
        body.put("task_id", taskId);
        body.put("goal", goal);
        return send(HttpMethod.POST, PATH_SESSIONS, body, userId, Operation.CREATE);
    }

    /** 轮询/读取（幂等）：归属由 B 按 {@code user_id} 过滤，跨用户 → 404。 */
    public AgentSessionView get(long userId, String sessionId) {
        return send(HttpMethod.GET, sessionPath(sessionId), null, userId, Operation.GET);
    }

    /** 重试（仅 B 侧 {@code status=failed} 允许）：新建 {@code attempt+1}，旧会话行保留。 */
    public AgentSessionView retry(long userId, String sessionId) {
        return send(HttpMethod.POST, sessionPath(sessionId) + "/retry", null, userId, Operation.RETRY);
    }

    private static String sessionPath(String sessionId) {
        return PATH_SESSIONS + "/" + sessionId;
    }

    /* ---------------- 转发与落码 ---------------- */

    private AgentSessionView send(HttpMethod method, String path, JsonNode body, long userId, Operation operation) {
        if (!properties.isEnabled()) {
            throw new ApiException(503, AgentSessionContract.CODE_AGENT_UNAVAILABLE,
                    AgentSessionContract.MSG_AGENT_UNAVAILABLE);
        }
        long startedAt = System.currentTimeMillis();
        Raw raw = exchange(method, path, body, userId, operation);
        AgentSessionView view = interpret(raw, operation);
        log.info("agent session 代理：op={} user_id={} session_id={} status={} http={} latency_ms={}",
                operation, userId, view.sessionId(), view.status(), raw.status(),
                System.currentTimeMillis() - startedAt);
        return view;
    }

    private Raw exchange(HttpMethod method, String path, JsonNode body, long userId, Operation operation) {
        try {
            return exchange.send(method, path, body, userId);
        } catch (ResourceAccessException e) {
            throw transportFailure(e, operation);
        } catch (RestClientException e) {
            log.warn("agent session 代理传输失败（非 IO）：op={} user_id={} {}",
                    operation, userId, e.getClass().getSimpleName());
            throw new ApiException(502, AgentSessionContract.CODE_AGENT_BAD_RESPONSE,
                    AgentSessionContract.MSG_AGENT_BAD_RESPONSE);
        }
    }

    /** 连接类异常分流：超时 504、连不上 503（其余 IO 一律按「不可用」快速失败，不猜原因）。 */
    private ApiException transportFailure(ResourceAccessException e, Operation operation) {
        Throwable cause = rootCause(e);
        boolean timeout = cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException;
        log.warn("agent session 代理不可达：op={} cause={}（不自动重试，交给页面显式重试）",
                operation, cause.getClass().getSimpleName());
        if (timeout) {
            return new ApiException(504, AgentSessionContract.CODE_AGENT_TIMEOUT,
                    AgentSessionContract.MSG_AGENT_TIMEOUT);
        }
        return new ApiException(503, AgentSessionContract.CODE_AGENT_UNAVAILABLE,
                AgentSessionContract.MSG_AGENT_UNAVAILABLE);
    }

    private AgentSessionView interpret(Raw raw, Operation operation) {
        int status = raw.status();
        if (status >= 200 && status < 300) {
            return AgentSessionView.from(parse(raw.body()));
        }
        log.warn("agent session 代理拒绝：op={} http={}", operation, status);
        throw rejection(status, raw.body(), operation);
    }

    private ApiException rejection(int status, String body, Operation operation) {
        return switch (status) {
            case 400 -> new ApiException(400, AgentSessionContract.CODE_INVALID_PARAM,
                    AgentSessionContract.MSG_INVALID_PARAM);
            // 服务间凭据/网段不被接受 = A 侧配置错误：按「服务未就绪」对外，绝不泄漏内部鉴权细节
            case 401, 403 -> new ApiException(503, AgentSessionContract.CODE_AGENT_UNAVAILABLE,
                    AgentSessionContract.MSG_AGENT_UNAVAILABLE);
            case 404 -> new ApiException(404, AgentSessionContract.CODE_SESSION_NOT_FOUND,
                    AgentSessionContract.MSG_SESSION_NOT_FOUND);
            case 409 -> conflict(operation);
            case 429 -> busy(body);
            case 504 -> new ApiException(504, AgentSessionContract.CODE_AGENT_TIMEOUT,
                    AgentSessionContract.MSG_AGENT_TIMEOUT);
            default -> status >= 500
                    ? new ApiException(503, AgentSessionContract.CODE_AGENT_UNAVAILABLE,
                            AgentSessionContract.MSG_AGENT_UNAVAILABLE)
                    : new ApiException(502, AgentSessionContract.CODE_AGENT_BAD_RESPONSE,
                            AgentSessionContract.MSG_AGENT_BAD_RESPONSE);
        };
    }

    /** 同一个 409 在不同语义下含义不同：建会话 = 材料未处理完；重试 = 该会话不可重试。 */
    private ApiException conflict(Operation operation) {
        if (operation == Operation.CREATE) {
            return new ApiException(409, AgentSessionContract.CODE_TASK_NOT_DONE,
                    AgentSessionContract.MSG_TASK_NOT_DONE);
        }
        if (operation == Operation.RETRY) {
            return new ApiException(409, AgentSessionContract.CODE_SESSION_NOT_RETRYABLE,
                    AgentSessionContract.MSG_SESSION_NOT_RETRYABLE);
        }
        return new ApiException(502, AgentSessionContract.CODE_AGENT_BAD_RESPONSE,
                AgentSessionContract.MSG_AGENT_BAD_RESPONSE);
    }

    /** 429 只可能是 B 的并发闸：等待秒数取 B 的 {@code retry_after_seconds}，缺失用 5。 */
    private BusyException busy(String body) {
        int seconds = DEFAULT_RETRY_AFTER_SECONDS;
        JsonNode node = tryParse(body);
        if (node != null) {
            JsonNode value = node.get("retry_after_seconds");
            if (value != null && value.isIntegralNumber() && value.canConvertToInt() && value.asInt() > 0) {
                seconds = value.asInt();
            }
        }
        return new BusyException(seconds);
    }

    private JsonNode parse(String body) {
        JsonNode node = tryParse(body);
        if (node == null) {
            throw new ApiException(502, AgentSessionContract.CODE_AGENT_BAD_RESPONSE,
                    AgentSessionContract.MSG_AGENT_BAD_RESPONSE);
        }
        return node;
    }

    private JsonNode tryParse(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(body);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    /* ---------------- 生产传输层（RestClient，2s/10s） ---------------- */

    private static Exchange restExchange(AgentProxyProperties properties) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getConnectTimeoutMs());
        factory.setReadTimeout(properties.getReadTimeoutMs());
        RestClient.Builder builder = RestClient.builder().requestFactory(factory);
        String baseUrl = properties.normalizedBaseUrl();
        if (!baseUrl.isEmpty()) {
            // 未配置时（代理面禁用）不设 base-url：send() 在 isEnabled() 处就会 503，永远走不到这里
            builder.baseUrl(baseUrl);
        }
        RestClient client = builder.build();
        String token = properties.getToken();
        return (method, path, body, userId) -> {
            RestClient.RequestBodySpec spec = client.method(method)
                    .uri(path)
                    .header(TOKEN_HEADER, token)
                    .header(USER_HEADER, String.valueOf(userId))
                    .accept(MediaType.APPLICATION_JSON);
            if (body != null) {
                spec.contentType(MediaType.APPLICATION_JSON).body(body.toString());
            }
            return spec.exchange((request, response) -> new Raw(
                    response.getStatusCode().value(), readBody(response)));
        };
    }

    private static String readBody(org.springframework.http.client.ClientHttpResponse response) {
        try {
            return StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("读取 agent 响应体失败：{}", e.getClass().getSimpleName());
            return "";
        }
    }
}