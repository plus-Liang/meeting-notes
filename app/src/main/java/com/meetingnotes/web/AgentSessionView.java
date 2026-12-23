package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;

import java.util.ArrayList;
import java.util.List;

/**
 * P6-C2（t3）：A 侧 Agent 会话响应的**白名单视图**（契约 §4.1 + §4.2）。
 *
 * <p>为什么要有这一层：A **不得原样透传 B 的 JSON**。B 将来多回 {@code debug}/{@code transcript}/
 * {@code reason}/{@code model} 这类键时，A 必须在这里丢掉，浏览器只可能看到本类声明的字段
 * （判据：t1 验收 A9/A10）。因此本类是唯一出口：{@link AgentProxyClient} 只产出它，
 * controller 只加 {@code quota}（实时值），不做二次拼装。
 *
 * <p>口径（逐条对应契约）：
 * <ul>
 *   <li>{@code artifact} 仅 {@code succeeded} 非空；{@code failed} 即使 B 带了产物也不外露；</li>
 *   <li>{@code source_task_ids} 只收整型；非数字元素丢弃（不编来源）；缺省为空数组；</li>
 *   <li>{@code error_code} 只认 §5.2 的 7 条白名单；白名单外 → null + 通用文案（不透传内部码）；</li>
 *   <li>{@code message} 仅在 {@code failed} 时非空（§5.2 固定文案）；进行中/成功恒为 null；</li>
 *   <li>{@code quota} 由 controller 在请求时刻填入（实时值，不是会话时快照）。</li>
 * </ul>
 *
 * <p>结构不合法（非 JSON 对象、{@code session_id} 缺失、{@code status} 不在状态机里）→
 * 502 {@code AGENT_BAD_RESPONSE}（契约 §5.1），绝不把半截数据喂给页面。
 */
public record AgentSessionView(
        String sessionId,
        String status,
        Long taskId,
        Integer attempt,
        Boolean reused,
        Artifact artifact,
        List<Long> sourceTaskIds,
        QueryPlan queryPlan,
        Stats stats,
        String errorCode,
        String createdAt,
        String startedAt,
        String finishedAt,
        String message,
        Quota quota) {

    /** 产物：只保留契约 §4.1 声明的 ``summary`` / ``notes`` + P0 多选的 ``sources``，其它一律丢弃。 */
    public record Artifact(String summary, List<String> notes,
                           List<Source> sources) {
    }

    /**
     * P0 多选：一条来源（材料 id + 段号 + 可选引用）。
     *
     * <p>{@code turn} 是该材料片段的下标（1 起，"第 N 段"）；{@code null} 表示结论来自该材料的
 * 摘要/要点而不是某个具体片段——页面只显示「材料 #N」，**不编段号**。
     */
    public record Source(Long taskId, Integer turn, String quote) {
    }

    /** 运行统计：全部来自 B 的 {@code stats}，缺哪个给 null（不编数字）。 */
    public record Stats(Integer llmCalls, Integer totalTokens, Integer steps, Long latencyMs) {
    }

    /** D-427：用户可见的查询理解结果（时间/范围）；不包含 prompt、内部原因、置信度。 */
    public record QueryPlan(
            String intent,
            String timeLabel,
            String scopeMode,
            List<Long> materialIds,
            Boolean isCorrection,
            String source,
            String rewrittenQuery,
            String originalQuestion) {
    }

    /** 额度实时快照：{@code used/limit/remaining}；不限时 {@code limit/remaining=null}。 */
    public record Quota(Long used, Long limit, Long remaining) {
    }

    /** 填实时额度（controller 在响应前调用；其它字段不变）。 */
    public AgentSessionView withQuota(Quota value) {
        return new AgentSessionView(sessionId, status, taskId, attempt, reused, artifact,
                sourceTaskIds, queryPlan, stats, errorCode, createdAt, startedAt, finishedAt, message, value);
    }

    /**
     * 按白名单重建 B 的会话 JSON。
     *
     * @param node B 的响应体（解析后的 JSON）；结构不符 → 502 {@code AGENT_BAD_RESPONSE}
     * @return 只含契约字段的视图（{@code quota} 为 null，由 controller 填）
     * @throws ApiException 502 {@code AGENT_BAD_RESPONSE}：非对象 / 缺 {@code session_id} / 状态非法
     */
    public static AgentSessionView from(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw badResponse();
        }
        String sessionId = text(node, "session_id");
        String status = text(node, "status");
        if (sessionId == null || sessionId.isBlank() || status == null
                || !AgentSessionContract.STATUSES.contains(status)) {
            throw badResponse();
        }
        boolean failed = AgentSessionContract.STATUS_FAILED.equals(status);
        String errorCode = failed ? validErrorCode(text(node, "error_code")) : null;
        String message = failed ? AgentSessionContract.sessionFailureMessage(errorCode) : null;
        return new AgentSessionView(
                sessionId,
                status,
                longOrNull(node, "task_id"),
                intOrNull(node, "attempt"),
                boolOrNull(node, "reused"),
                artifact(node, status),
                sourceTaskIds(node),
                queryPlan(node),
                stats(node),
                errorCode,
                text(node, "created_at"),
                text(node, "started_at"),
                text(node, "finished_at"),
                message,
                null);
    }

    /** D-427：查询计划为可选字段；旧会话/旧 B 没有它时为 null，A 不得透传其它键。 */
    private static QueryPlan queryPlan(JsonNode node) {
        JsonNode raw = node.get("query_plan");
        if (raw == null || !raw.isObject()) {
            return null;
        }
        List<Long> ids = new ArrayList<>();
        JsonNode rawIds = raw.get("material_ids");
        if (rawIds != null && rawIds.isArray()) {
            for (JsonNode id : rawIds) {
                if (id != null && id.isIntegralNumber() && id.canConvertToLong() && id.asLong() > 0
                        && !ids.contains(id.asLong())) {
                    ids.add(id.asLong());
                }
            }
        }
        return new QueryPlan(
                text(raw, "intent"),
                text(raw, "time_label"),
                text(raw, "scope_mode"),
                List.copyOf(ids),
                boolOrNull(raw, "is_correction"),
                text(raw, "source"),
                text(raw, "rewritten_query"),
                text(raw, "original_question"));
    }

    /* ---------------- 白名单重建细节 ---------------- */

    private static ApiException badResponse() {
        return new ApiException(502, AgentSessionContract.CODE_AGENT_BAD_RESPONSE,
                AgentSessionContract.MSG_AGENT_BAD_RESPONSE);
    }

    /** 只有 §5.2 的 7 条码进响应；其它（含 B 未来新增的内部码）一律 null。 */
    private static String validErrorCode(String value) {
        return value != null && AgentSessionContract.SESSION_ERROR_CODES.contains(value) ? value : null;
    }

    private static Artifact artifact(JsonNode node, String status) {
        if (!AgentSessionContract.STATUS_SUCCEEDED.equals(status)) {
            return null;
        }
        JsonNode raw = node.get("artifact");
        if (raw == null || !raw.isObject()) {
            return null;
        }
        List<String> notes = new ArrayList<>();
        JsonNode noteArray = raw.get("notes");
        if (noteArray != null && noteArray.isArray()) {
            for (JsonNode note : noteArray) {
                if (note != null && note.isTextual()) {
                    notes.add(note.asText());
                }
            }
        }
        return new Artifact(text(raw, "summary"), List.copyOf(notes), sources(raw));
    }

    /**
     * P0 多选来源：只收 {@code {task_id>0, turn>0|null, quote<=200}}，其余键丢弃、重复项去重。
     *
 * <p>单材料的产物没有 ``sources`` 键 → 返回空数组（响应只多一个空数组，行为不变）；
     * 模型编一个不存在的材料 id 在这里拦不住（A 不知道本次选中集合），但 B 侧已在产物与响应
     * 两道闸按选中集合过滤过，A 只做结构白名单。
     */
    private static List<Source> sources(JsonNode artifact) {
        JsonNode array = artifact.get("sources");
        if (array == null || !array.isArray()) {
            return List.of();
        }
        List<Source> sources = new ArrayList<>();
        for (JsonNode item : array) {
            if (item == null || !item.isObject()) {
                continue;
            }
            Long taskId = longOrNumericString(item, "task_id");
            if (taskId == null || taskId <= 0) {
                continue;
            }
            Integer rawTurn = intOrNull(item, "turn");
            final Integer turn = rawTurn == null || rawTurn <= 0 ? null : rawTurn;
            String quote = text(item, "quote");
            if (quote != null && quote.length() > 200) {
                quote = quote.substring(0, 200);
            }
            boolean duplicated = sources.stream().anyMatch(
                    existing -> existing.taskId().equals(taskId)
                            && java.util.Objects.equals(existing.turn(), turn));
            if (!duplicated && sources.size() < 12) {
                sources.add(new Source(taskId, turn, quote));
            }
        }
        return List.copyOf(sources);
    }

    /** B 的 {@code source_task_ids}（派生值）：只收整型/纯数字字符串，去重保序，缺省空数组。 */
    private static List<Long> sourceTaskIds(JsonNode node) {
        JsonNode array = node.get("source_task_ids");
        if (array == null || !array.isArray()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (JsonNode id : array) {
            Long value = null;
            if (id != null && id.isIntegralNumber()) {
                value = id.asLong();
            } else if (id != null && id.isTextual() && id.asText().trim().matches("\\d{1,18}")) {
                value = Long.parseLong(id.asText().trim());
            }
            if (value != null && !ids.contains(value)) {
                ids.add(value);
            }
        }
        return List.copyOf(ids);
    }

    private static Stats stats(JsonNode node) {
        JsonNode raw = node.get("stats");
        if (raw == null || !raw.isObject()) {
            return null;
        }
        return new Stats(
                intOrNull(raw, "llm_calls"),
                intOrNull(raw, "total_tokens"),
                intOrNull(raw, "steps"),
                longOrNull(raw, "latency_ms"));
    }

    /* ---------------- 取值工具（类型不符一律按缺失） ---------------- */

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static Integer intOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isIntegralNumber() && value.canConvertToInt() ? value.asInt() : null;
    }

    private static Long longOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isIntegralNumber() && value.canConvertToLong() ? value.asLong() : null;
    }

    /** 兼容 B 侧把 id 序列化成字符串（{@code "952"}）的情况；其它类型按缺失。 */
    private static Long longOrNumericString(JsonNode node, String field) {
        Long value = longOrNull(node, field);
        if (value != null) {
            return value;
        }
        JsonNode raw = node.get(field);
        if (raw != null && raw.isTextual() && raw.asText().trim().matches("\\d{1,18}")) {
            return Long.parseLong(raw.asText().trim());
        }
        return null;
    }

    private static Boolean boolOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isBoolean() ? value.asBoolean() : null;
    }
}
