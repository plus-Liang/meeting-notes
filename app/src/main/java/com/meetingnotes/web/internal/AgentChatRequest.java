package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * P5-C2：内部 LLM 代理 {@code POST /api/v1/internal/agent/chat} 的请求体解析与**字段白名单校验**。
 *
 * <p>校验口径写死（卡面逐字），任一项不合法 → 400 {@code INVALID_PARAM}，不触达 DB/模型：
 * <ul>
 *   <li>{@code user_id} 必须是正整数且**等于**调用方的 {@code X-User-Id}（不一致 400，防代理串号）；</li>
 *   <li>{@code task_id} 必须是正整数（归属校验在 controller，跨用户/不存在 → 404）；</li>
 *   <li>{@code messages} 1..20 条；每条 role ∈ {system,user,assistant}，content 非空且 ≤8000 字符；</li>
 *   <li>{@code max_tokens} 整数 1..8192；{@code temperature} 数值 0..0.7（含端点）。</li>
 * </ul>
 *
 * <p>{@code max_tokens} 上限：用户 2026-12-11 批准从 4096 放宽到 8192——deepseek-flash 是推理模型，
 * 推理 token 与正文共享额度，4096 会被思考链占满导致 JSON 截断（{@code finish_reason=length}）；
 * 8192 与云档默认值一致（D-071）。只放宽**上限**，下限与整数校验不变。
 *
 * <p>本类是不碰 Spring/DB 的纯函数，便于把边界矩阵直接钉死在单测里；未知字段忽略，不做宽松兼容
 * （B 侧契约见任务卡，宁缺毋滥）。错误文案固定，不回显任何请求内容（避免把用户输入带进日志/响应）。
 */
final class AgentChatRequest {

    static final int MAX_MESSAGES = 20;
    static final int MAX_CONTENT_CHARS = 8000;
    /** 用户 2026-12-11 批准从 4096 放宽到 8192：推理 token 会占满 4096 导致 JSON 截断。 */
    static final int MAX_TOKENS_LIMIT = 8192;
    static final double MAX_TEMPERATURE = 0.7;
    static final Set<String> ROLES = Set.of("system", "user", "assistant");

    private AgentChatRequest() {
    }

    /** 一条对话消息（role 已在解析期白名单校验）。 */
    record Message(String role, String content) {
    }

    /** 校验后的请求：userId 取 X-User-Id（body 的同名字段只用于一致性校验）。 */
    record Parsed(long userId, long taskId, List<Message> messages, int maxTokens, double temperature) {
    }

    static Parsed parse(JsonNode body, long headerUserId) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体必须是 JSON 对象");
        }
        long bodyUserId = requireLong(body.get("user_id"), "user_id", 1, Long.MAX_VALUE);
        if (bodyUserId != headerUserId) {
            throw invalid("user_id 必须等于 X-User-Id");
        }
        long taskId = requireLong(body.get("task_id"), "task_id", 1, Long.MAX_VALUE);
        List<Message> messages = parseMessages(body.get("messages"));
        int maxTokens = (int) requireLong(body.get("max_tokens"), "max_tokens", 1, MAX_TOKENS_LIMIT);
        double temperature = parseTemperature(body.get("temperature"));
        return new Parsed(headerUserId, taskId, messages, maxTokens, temperature);
    }

    private static List<Message> parseMessages(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw invalid("messages 必须是数组");
        }
        if (node.size() < 1 || node.size() > MAX_MESSAGES) {
            throw invalid("messages 必须为 1.." + MAX_MESSAGES + " 条");
        }
        List<Message> messages = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            if (item == null || !item.isObject()) {
                throw invalid("messages 的每一项必须是对象");
            }
            JsonNode roleNode = item.get("role");
            if (roleNode == null || !roleNode.isTextual() || !ROLES.contains(roleNode.asText())) {
                throw invalid("role 只支持 system / user / assistant");
            }
            JsonNode contentNode = item.get("content");
            if (contentNode == null || !contentNode.isTextual()) {
                throw invalid("content 必须是非空字符串");
            }
            String content = contentNode.asText();
            if (content.isBlank()) {
                throw invalid("content 必须是非空字符串");
            }
            if (content.length() > MAX_CONTENT_CHARS) {
                throw invalid("content 超过 " + MAX_CONTENT_CHARS + " 字符上限");
            }
            messages.add(new Message(roleNode.asText(), content));
        }
        return List.copyOf(messages);
    }

    private static double parseTemperature(JsonNode node) {
        if (node == null || !node.isNumber()) {
            throw invalid("temperature 必须是 0.." + MAX_TEMPERATURE + " 的数值");
        }
        double value = node.asDouble();
        if (!Double.isFinite(value) || value < 0 || value > MAX_TEMPERATURE) {
            throw invalid("temperature 必须是 0.." + MAX_TEMPERATURE + " 的数值");
        }
        return value;
    }

    /** 只接受 JSON 整数且落在 [min,max]；BigInteger 越界由 canConvertToLong 拦住（不冒泡 500）。 */
    private static long requireLong(JsonNode node, String name, long min, long max) {
        if (node == null || node.isNull() || !node.isIntegralNumber() || !node.canConvertToLong()) {
            throw invalid(name + " 必须是整数");
        }
        long value = node.asLong();
        if (value < min || value > max) {
            throw invalid(name + " 超出允许范围（" + min + ".." + max + "）");
        }
        return value;
    }

    private static ApiException invalid(String message) {
        return new ApiException(400, "INVALID_PARAM", message);
    }
}