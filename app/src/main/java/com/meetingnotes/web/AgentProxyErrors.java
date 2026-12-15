package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import org.slf4j.Logger;
import org.springframework.web.client.ResourceAccessException;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;

/**
 * A → B 转发的**错误落码**（从 {@link AgentProxyClient} 拆出，状态映射/固定中文/日志口径不变）。
 *
 * <p>B 的错误码按 HTTP 状态映射回 A 的冻结码与固定中文（契约 §5.1）；429 的等待秒数
 * 原样取 B 的 {@code Retry-After} 响应头，无头/不可解析 → 默认 5 秒。
 */
final class AgentProxyErrors {

    /** 429 的等待秒数只在响应头（B 的 app/api/sessions.py 只写这个头）。 */
    static final String RETRY_AFTER_HEADER = "Retry-After";

    /** B 的 429 没有 {@code Retry-After} 头时的兜底（= B 的 {@code BUSY_RETRY_AFTER_SECONDS}，契约 §6.5）。 */
    static final int DEFAULT_RETRY_AFTER_SECONDS = 5;

    private AgentProxyErrors() {
    }

    /** 2xx 放行；其余记一行 warn 后按状态落码抛出。 */
    static void requireSuccess(AgentProxyClient.Raw raw, AgentProxyClient.Operation operation, Logger log) {
        int status = raw.status();
        if (status >= 200 && status < 300) {
            return;
        }
        log.warn("agent session 代理拒绝：op={} http={}", operation, status);
        throw rejection(raw, operation, log);
    }

    /** 连接类异常分流：超时 504、连不上 503（其余 IO 一律按「不可用」快速失败，不猜原因）。 */
    static ApiException transportFailure(ResourceAccessException e, AgentProxyClient.Operation operation,
                                         Logger log) {
        Throwable cause = e;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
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

    static ApiException rejection(AgentProxyClient.Raw raw, AgentProxyClient.Operation operation, Logger log) {
        int status = raw.status();
        return switch (status) {
            case 400 -> new ApiException(400, AgentSessionContract.CODE_INVALID_PARAM,
                    AgentSessionContract.MSG_INVALID_PARAM);
            // 服务间凭据/网段不被接受 = A 侧配置错误：按「服务未就绪」对外，绝不泄漏内部鉴权细节
            case 401, 403 -> new ApiException(503, AgentSessionContract.CODE_AGENT_UNAVAILABLE,
                    AgentSessionContract.MSG_AGENT_UNAVAILABLE);
            case 404 -> new ApiException(404, AgentSessionContract.CODE_SESSION_NOT_FOUND,
                    AgentSessionContract.MSG_SESSION_NOT_FOUND);
            case 409 -> conflict(operation);
            case 429 -> busy(raw.retryAfterHeader(), log);
            case 504 -> new ApiException(504, AgentSessionContract.CODE_AGENT_TIMEOUT,
                    AgentSessionContract.MSG_AGENT_TIMEOUT);
            default -> status >= 500
                    ? new ApiException(503, AgentSessionContract.CODE_AGENT_UNAVAILABLE,
                            AgentSessionContract.MSG_AGENT_UNAVAILABLE)
                    : new ApiException(502, AgentSessionContract.CODE_AGENT_BAD_RESPONSE,
                            AgentSessionContract.MSG_AGENT_BAD_RESPONSE);
        };
    }

    /** 同一个 409 在不同语义下含义不同：建会话=材料未处理完；重试=不可重试；合并=回答未完成。 */
    private static ApiException conflict(AgentProxyClient.Operation operation) {
        if (operation == AgentProxyClient.Operation.CREATE) {
            return new ApiException(409, AgentSessionContract.CODE_TASK_NOT_DONE,
                    AgentSessionContract.MSG_TASK_NOT_DONE);
        }
        if (operation == AgentProxyClient.Operation.RETRY) {
            return new ApiException(409, AgentSessionContract.CODE_SESSION_NOT_RETRYABLE,
                    AgentSessionContract.MSG_SESSION_NOT_RETRYABLE);
        }
        if (operation == AgentProxyClient.Operation.MERGE) {
            return new ApiException(409, AgentSessionContract.CODE_SESSION_NOT_SUCCEEDED,
                    AgentSessionContract.MSG_SESSION_NOT_SUCCEEDED);
        }
        return new ApiException(502, AgentSessionContract.CODE_AGENT_BAD_RESPONSE,
                AgentSessionContract.MSG_AGENT_BAD_RESPONSE);
    }

    /**
     * 429 只可能是 B 的并发闸：等待秒数**原样取 B 的 {@code Retry-After} 响应头**（B 只把头写出去，
     * body 是 {@code {code,message}}）；无头/头不可解析 → 默认 5（B 的常量）。
     */
    private static AgentProxyClient.BusyException busy(String retryAfterHeader, Logger log) {
        Integer seconds = parseRetryAfter(retryAfterHeader, log);
        return new AgentProxyClient.BusyException(
                seconds == null ? DEFAULT_RETRY_AFTER_SECONDS : seconds);
    }

    /** 解析 {@code Retry-After}：B 发整数秒；空/非正整数/HTTP-date 视为「无头」→ null（不猜）。 */
    private static Integer parseRetryAfter(String header, Logger log) {
        String value = header == null ? "" : header.trim();
        if (value.isEmpty()) {
            return null;
        }
        try {
            int seconds = Integer.parseInt(value);
            return seconds > 0 ? seconds : null;
        } catch (NumberFormatException e) {
            log.warn("agent 429 的 Retry-After 头不是整数秒（{}），按默认 {} 秒处理",
                    value, DEFAULT_RETRY_AFTER_SECONDS);
            return null;
        }
    }
}
