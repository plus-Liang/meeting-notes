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
 * P3b：A → B（insight-agent）的**知识库问答**转发客户端（{@code POST /api/v1/knowledge/ask}）。
 *
 * <p>为什么与 {@link AgentProxyClient} 分开：知识库是同步只读问答，不建会话、不占会话并发闸，
 * 错误面也不同（429 = 额度用完，不是 AGENT_BUSY）；独立后既有 session 代理一字不动。
 *
 * <p>边界（与 session 代理同纪律）：身份只取调用方 {@code userId}（body 里带 user_id 是 B 的内网契约）；
 * B 的响应经 {@link AgentKnowledgeView} 白名单重建（reason/debug/正文到不了浏览器）；B 的英文 message
 * 一律不外露；只记 {@code op/user_id/status/http/latency_ms}，不记正文与 token。
 * 超时语义：connect 2s / read 60s（知识库含本地向量 + LLM rerank，10s 会误杀）；读超时 504、连接被拒 503、不自动重试。
 */
@Component
public class AgentKnowledgeProxyClient {

    private static final Logger log = LoggerFactory.getLogger(AgentKnowledgeProxyClient.class);

    static final String TOKEN_HEADER = "X-Agent-Token";
    static final String USER_HEADER = "X-User-Id";
    static final String PATH_KNOWLEDGE = "/api/v1/knowledge/ask";

    /** 一次转发的原始结果（知识库没有 Retry-After 语义，不读该头）。 */
    record Raw(int status, String body) {
    }

    /** 传输层：生产走 RestClient，单测注入桩（不启网络）。 */
    @FunctionalInterface
    interface Exchange {
        Raw send(String path, JsonNode body, long userId);
    }

    private final AgentProxyProperties properties;
    private final ObjectMapper mapper;
    private final Exchange exchange;

    @Autowired
    public AgentKnowledgeProxyClient(AgentProxyProperties properties, ObjectMapper mapper) {
        this(properties, mapper, restExchange(properties));
    }

    /** 单测构造：注入桩传输层。 */
    AgentKnowledgeProxyClient(AgentProxyProperties properties, ObjectMapper mapper, Exchange exchange) {
        this.properties = properties;
        this.mapper = mapper;
        this.exchange = exchange;
    }

    /**
     * 发起一次知识库问答（同步）：成功返回白名单视图；失败按 HTTP 状态映射成 A 的固定错误体。
     *
     * @throws ApiException 400/429/502/503/504（见 {@link AgentKnowledgeContract}）
     */
    public AgentKnowledgeView askKnowledge(long userId, String question) {
        if (!properties.isEnabled()) {
            throw unavailable();
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("user_id", userId);
        body.put("question", question);
        long startedAt = System.currentTimeMillis();
        Raw raw;
        try {
            raw = exchange.send(PATH_KNOWLEDGE, body, userId);
        } catch (ResourceAccessException e) {
            throw transportFailure(e);
        } catch (RestClientException e) {
            log.warn("agent knowledge 代理传输失败（非 IO）：user_id={} {}", userId,
                    e.getClass().getSimpleName());
            throw badResponse();
        }
        if (raw.status() < 200 || raw.status() >= 300) {
            log.warn("agent knowledge 代理拒绝：http={}", raw.status());
            throw rejection(raw);
        }
        AgentKnowledgeView view = AgentKnowledgeView.from(parse(raw.body()));
        log.info("agent knowledge 代理：op=KNOWLEDGE user_id={} sources={} http={} latency_ms={}",
                userId, view.sources().size(), raw.status(), System.currentTimeMillis() - startedAt);
        return view;
    }

    /* ---------------- 错误落码 ---------------- */

    /**
     * 400 参数；429 额度（知识库没有并发闸，不会出现 AGENT_BUSY）；503 按 B 的 body code 区分
     * 「模型不可用 / Key 不可用 / 额度 / 服务不可用」；504 超时；404/409/其它 → 502/503。
     */
    private ApiException rejection(Raw raw) {
        int status = raw.status();
        String code = bodyCode(raw);
        if (status == 400) {
            return new ApiException(400, AgentKnowledgeContract.CODE_INVALID_PARAM,
                    AgentKnowledgeContract.MSG_INVALID_PARAM);
        }
        if (status == 401 || status == 403) {
            return unavailable();
        }
        if (status == 429) {
            return new ApiException(429, AgentKnowledgeContract.CODE_AGENT_QUOTA_EXCEEDED,
                    AgentKnowledgeContract.MSG_AGENT_QUOTA_EXCEEDED);
        }
        if (status == 503) {
            if (AgentKnowledgeContract.CODE_MODEL_UNAVAILABLE.equals(code)) {
                return new ApiException(503, AgentKnowledgeContract.CODE_MODEL_UNAVAILABLE,
                        AgentKnowledgeContract.MSG_MODEL_UNAVAILABLE);
            }
            if (AgentKnowledgeContract.CODE_BYOK_UNAVAILABLE.equals(code)) {
                return new ApiException(503, AgentKnowledgeContract.CODE_BYOK_UNAVAILABLE,
                        AgentKnowledgeContract.MSG_BYOK_UNAVAILABLE);
            }
            if (AgentKnowledgeContract.CODE_AGENT_QUOTA_EXCEEDED.equals(code)) {
                return new ApiException(429, AgentKnowledgeContract.CODE_AGENT_QUOTA_EXCEEDED,
                        AgentKnowledgeContract.MSG_AGENT_QUOTA_EXCEEDED);
            }
            return unavailable();
        }
        if (status == 504) {
            return new ApiException(504, AgentKnowledgeContract.CODE_AGENT_TIMEOUT,
                    AgentKnowledgeContract.MSG_AGENT_TIMEOUT);
        }
        if (status == 404 || status == 409 || status == 502) {
            return badResponse();
        }
        return status >= 500 ? unavailable() : badResponse();
    }

    /** 连接类异常分流：超时 504、连不上 503（其余按不可用快速失败，不猜原因）。 */
    private ApiException transportFailure(ResourceAccessException e) {
        Throwable cause = e;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        boolean timeout = cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException;
        log.warn("agent knowledge 代理不可达：cause={}（不自动重试，交给页面显式重试）",
                cause.getClass().getSimpleName());
        return timeout
                ? new ApiException(504, AgentKnowledgeContract.CODE_AGENT_TIMEOUT,
                        AgentKnowledgeContract.MSG_AGENT_TIMEOUT)
                : unavailable();
    }

    private static ApiException unavailable() {
        return new ApiException(503, AgentKnowledgeContract.CODE_AGENT_UNAVAILABLE,
                AgentKnowledgeContract.MSG_AGENT_UNAVAILABLE);
    }

    private static ApiException badResponse() {
        return new ApiException(502, AgentKnowledgeContract.CODE_AGENT_BAD_RESPONSE,
                AgentKnowledgeContract.MSG_AGENT_BAD_RESPONSE);
    }

    /** 只读 {@code {code}} 字段；坏 JSON/缺字段 → null（绝不回显正文）。 */
    private String bodyCode(Raw raw) {
        JsonNode node = tryParse(raw.body());
        JsonNode code = node == null ? null : node.get("code");
        return code != null && code.isTextual() ? code.asText() : null;
    }

    private JsonNode parse(String body) {
        JsonNode node = tryParse(body);
        if (node == null) {
            throw badResponse();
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

    /* ---------------- 生产传输层（RestClient，2s/10s） ---------------- */

    private static Exchange restExchange(AgentProxyProperties properties) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getConnectTimeoutMs());
        factory.setReadTimeout(60_000);
        RestClient.Builder builder = RestClient.builder().requestFactory(factory);
        String baseUrl = properties.normalizedBaseUrl();
        if (!baseUrl.isEmpty()) {
            builder.baseUrl(baseUrl);
        }
        RestClient client = builder.build();
        String token = properties.effectiveToken();
        return (path, body, userId) -> {
            RestClient.RequestBodySpec spec = client.method(HttpMethod.POST)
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
            log.warn("读取 agent 知识库响应体失败：{}", e.getClass().getSimpleName());
            return "";
        }
    }
}