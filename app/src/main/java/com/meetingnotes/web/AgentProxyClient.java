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
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

import java.util.List;

/**
 * P6-C2（t3/t10）：A → B（insight-agent）的**服务间转发客户端**（契约 §2/§3.4/§5.1/§6.5）。
 *
 * <p>职责边界（写死）：只转发三个端点；身份**只**取调用方 {@code userId}（不读请求体的身份字段）；
 * B 的响应经 {@link AgentSessionView#from} 白名单重建（reason/debug/transcript 到不了浏览器）；
 * B 的错误码按 HTTP 状态映射回 A 的冻结码与固定中文（§5.1）；日志只记
 * {@code op/user_id/session_id/status/http/latency_ms}（§6.3），不记正文/token/Key。
 *
 * <p>超时语义（§5.3）：connect 2s / read 10s 只覆盖「受理/读取」一跳（B 异步回 202/200）→ 读超时 504、
 * 连接被拒 503。A **不自动重试**（POST 超时后 B 可能已建会话，页面重试同键会命中幂等会话）。
 *
 * <p>本类只保留「调用语义 + 响应白名单重建」；生产传输层在 {@link AgentProxyTransport}，
 * 状态码落码在 {@link AgentProxyErrors}。
 */
@Component
public class AgentProxyClient {

    private static final Logger log = LoggerFactory.getLogger(AgentProxyClient.class);

    static final String PATH_SESSIONS = "/api/v1/sessions";
    static final String PATH_SESSIONS_MERGE = PATH_SESSIONS + "/merge";

    /** 一次转发的原始结果：状态 + 响应体 + 429 的 {@code Retry-After} 头（不解析，先判状态）。 */
    record Raw(int status, String body, String retryAfterHeader) {
    }

    /** 传输层：生产走 RestClient，单测注入桩（不启网络）。 */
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

    /** 调用语义：只影响 409 的落码（建会话=任务未完成；重试=不可重试；合并=回答未完成；读取=结构异常）。 */
    enum Operation {
        CREATE, GET, RETRY, LIST, MERGE
    }

    private final AgentProxyProperties properties;
    private final ObjectMapper mapper;
    private final Exchange exchange;

    @Autowired
    public AgentProxyClient(AgentProxyProperties properties, ObjectMapper mapper) {
        this(properties, mapper, AgentProxyTransport.restExchange(properties));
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
        return create(userId, taskId, goal, null);
    }

    /** D-376：带会话 id 的单材料创建；conversationId 为空时行为与旧版逐字节一致。 */
    public AgentSessionView create(long userId, long taskId, String goal, String conversationId) {
        ObjectNode body = mapper.createObjectNode();
        body.put("user_id", userId);
        body.put("task_id", taskId);
        body.put("goal", goal);
        if (conversationId != null && !conversationId.isBlank()) {
            body.put("conversation_id", conversationId);
        }
        return send(HttpMethod.POST, PATH_SESSIONS, body, userId, Operation.CREATE);
    }

    /**
     * P0 多选：1..5 条材料 + 自由问题（goal 固定 {@code ask}）。
     *
     * <p>与单材料 {@link #create} 并列、互不覆盖：语义差别只在请求体三键（{@code material_ids} /
     * {@code question} / {@code goal=ask}），错误码映射、超时语义与响应白名单完全复用同一跳。
     */
    public AgentSessionView createMulti(long userId, List<Long> materialIds, String question) {
        return createMulti(userId, materialIds, question, null);
    }

    /** D-376：带会话 id 的多选创建；conversationId 为空时行为与旧版逐字节一致。 */
    public AgentSessionView createMulti(long userId, List<Long> materialIds, String question,
                                        String conversationId) {
        ObjectNode body = mapper.createObjectNode();
        body.put("user_id", userId);
        var array = body.putArray("material_ids");
        for (Long id : materialIds) {
            array.add(id);
        }
        body.put("question", question);
        body.put("goal", AgentSessionContract.GOAL_ASK);
        if (conversationId != null && !conversationId.isBlank()) {
            body.put("conversation_id", conversationId);
        }
        return send(HttpMethod.POST, PATH_SESSIONS, body, userId, Operation.CREATE);
    }

    /** D-381：不选材料的自由提问（B 自动检索候选材料后作答）。 */
    public AgentSessionView createAuto(long userId, String question, String conversationId) {
        ObjectNode body = mapper.createObjectNode();
        body.put("user_id", userId);
        body.put("question", question);
        body.put("goal", AgentSessionContract.GOAL_ASK);
        if (conversationId != null && !conversationId.isBlank()) {
            body.put("conversation_id", conversationId);
        }
        return send(HttpMethod.POST, PATH_SESSIONS, body, userId, Operation.CREATE);
    }

    /** D-382：自动检索 + 材料提示（选的材料只是"先在这几条里找"）。 */
    public AgentSessionView createAutoHints(long userId, String question,
                                            List<Long> materialIds, String conversationId) {
        ObjectNode body = mapper.createObjectNode();
        body.put("user_id", userId);
        body.put("question", question);
        body.put("goal", AgentSessionContract.GOAL_ASK);
        body.put("hint_mode", true);
        if (materialIds != null && !materialIds.isEmpty()) {
            var array = body.putArray("material_ids");
            for (Long id : materialIds) {
                array.add(id);
            }
        }
        if (conversationId != null && !conversationId.isBlank()) {
            body.put("conversation_id", conversationId);
        }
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

    /**
     * P1a 回答历史：B 只回白名单字段（summary<=120 / has_action_items），A 再按
     * {@link AgentSessionList} 重建。列表是只读操作，不占额度、不建会话。
     */
    public AgentSessionList list(long userId, int limit) {
        Raw raw = sendRaw(HttpMethod.GET, PATH_SESSIONS + "?limit=" + limit, null, userId, Operation.LIST);
        AgentProxyErrors.requireSuccess(raw, Operation.LIST, log);
        AgentSessionList list = AgentSessionList.from(parse(raw.body()));
        log.info("agent session 代理：op=LIST user_id={} items={} http={}",
                userId, list.items().size(), raw.status());
        return list;
    }

    /**
     * P1a 合并两条回答：身份仍只来自调用参数（body 里带 user_id 是 B 的内网契约），
     * 合并结果按 {@link AgentMergeView} 白名单重建。B 的 409 → {@code SESSION_NOT_SUCCEEDED}。
     */
    public AgentMergeView merge(long userId, List<String> sessionIds, String question) {
        ObjectNode body = mapper.createObjectNode();
        body.put("user_id", userId);
        var array = body.putArray("session_ids");
        for (String sessionId : sessionIds) {
            array.add(sessionId);
        }
        if (question != null && !question.isBlank()) {
            body.put("question", question);
        }
        Raw raw = sendRaw(HttpMethod.POST, PATH_SESSIONS_MERGE, body, userId, Operation.MERGE);
        AgentProxyErrors.requireSuccess(raw, Operation.MERGE, log);
        AgentMergeView view = AgentMergeView.from(parse(raw.body()));
        log.info("agent session 代理：op=MERGE user_id={} sessions={} http={}",
                userId, sessionIds.size(), raw.status());
        return view;
    }

    private static String sessionPath(String sessionId) {
        return PATH_SESSIONS + "/" + sessionId;
    }

    /* ---------------- 转发与落码 ---------------- */

    private AgentSessionView send(HttpMethod method, String path, JsonNode body, long userId, Operation operation) {
        long startedAt = System.currentTimeMillis();
        Raw raw = sendRaw(method, path, body, userId, operation);
        AgentSessionView view = interpret(raw, operation);
        log.info("agent session 代理：op={} user_id={} session_id={} status={} http={} latency_ms={}",
                operation, userId, view.sessionId(), view.status(), raw.status(),
                System.currentTimeMillis() - startedAt);
        return view;
    }

    /** 受理/读取前的通用闸：代理未配置 → 503，且不发请求。 */
    private Raw sendRaw(HttpMethod method, String path, JsonNode body, long userId, Operation operation) {
        if (!properties.isEnabled()) {
            throw new ApiException(503, AgentSessionContract.CODE_AGENT_UNAVAILABLE,
                    AgentSessionContract.MSG_AGENT_UNAVAILABLE);
        }
        return exchange(method, path, body, userId, operation);
    }

    private AgentSessionView interpret(Raw raw, Operation operation) {
        AgentProxyErrors.requireSuccess(raw, operation, log);
        return AgentSessionView.from(parse(raw.body()));
    }

    private Raw exchange(HttpMethod method, String path, JsonNode body, long userId, Operation operation) {
        try {
            return exchange.send(method, path, body, userId);
        } catch (ResourceAccessException e) {
            throw AgentProxyErrors.transportFailure(e, operation, log);
        } catch (RestClientException e) {
            log.warn("agent session 代理传输失败（非 IO）：op={} user_id={} {}",
                    operation, userId, e.getClass().getSimpleName());
            throw new ApiException(502, AgentSessionContract.CODE_AGENT_BAD_RESPONSE,
                    AgentSessionContract.MSG_AGENT_BAD_RESPONSE);
        }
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
}
