package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;

/**
 * P6-C2（t3）：A 侧 Agent 会话代理的**冻结契约常量**（错误码 / 固定中文文案 / 白名单）。
 *
 * <p>唯一依据：{@code docs/项目/录音纪要平台/方案-Agent页接真实数据.md} §3（输入）、§4（输出）、
 * §5（失败态）、§6（权限与配额）。本类只放常量与纯函数，不含 IO —— 让 controller / proxy / view
 * 三处引用同一份码与文案，避免同一句话在三处漂移。
 *
 * <p>三层码的关系（写死，页面按 **HTTP 状态**分流，不要只看 {@code error_code}）：
 * <ul>
 *   <li>请求层（非 2xx，{@code ErrorResponse{code,message}}）：14 条，见 §5.1；</li>
 *   <li>会话层（HTTP 200 + {@code status=failed}，{@code error_code}）：7 条，见 §5.2；
 *       {@code AGENT_QUOTA_EXCEEDED} 两层同名，语义分别是「还没开始」与「跑一半没额度」。</li>
 * </ul>
 *
 * <p>文案口径：§5.1/§5.2 的「页面文案（固定）」**逐字**落在这里（t4 按此渲染，t5/t6 按此逐字比对）。
 * 只有两处带变量：额度上限（{@code FREE_AGENT_CALLS_PER_MONTH}，默认 30，与
 * {@code QuotaGuard}/{@code AgentLlmController} 同源）与 busy 的等待秒数（B 判定，A 透传）。
 */
public final class AgentSessionContract {

    /* ---------------- 输入白名单（§3.1） ---------------- */

    /**
     * v1 只接受 {@code task_id} + {@code goal}；P0 多选再接受 {@code material_ids} + {@code question}；
     * P3a 再接受 {@code collection_id} + {@code question}（三选一，互斥，见 {@link AgentSessionController}）。
     * 请求体出现其它键（含 {@code user_id}）一律 400。
     */
    public static final Set<String> ALLOWED_INPUT_KEYS =
            Set.of("task_id", "goal", "material_ids", "question", "collection_id", "conversation_id");

    /** D-376 会话 id：可选，1..64 个 `[A-Za-z0-9_-]`；同一 id 下面的多次提问共享短记忆。 */
    public static final int MAX_CONVERSATION_ID_CHARS = 64;

    /**
     * P1a 合并请求体白名单：{@code session_ids}（恰好两条）+ 可选的 {@code question}；
     * 出现其它键（含 {@code user_id}）一律 400。
     */
    public static final Set<String> MERGE_INPUT_KEYS = Set.of("session_ids", "question");

    /* ---------------- P1b：行动项可验证字段（白名单/枚举/截断口径） ---------------- */

    /** P1b owner_status 白名单；白名单外 = null（不替 B 猜）。 */
    public static final Set<String> ACTION_OWNER_STATUSES =
            Set.of("explicit", "unconfirmed", "ai_suggested");
    /** P1b priority 白名单；白名单外 = null。 */
    public static final Set<String> ACTION_PRIORITIES = Set.of("high", "medium", "low");
    /** Agent 行动项恒为待确认；B 误传 confirmed 也不透出。 */
    public static final String ACTION_CONFIRMATION_PENDING = "pending";
    public static final int ACTION_EVIDENCE_MAX_CHARS = 200;
    public static final int ACTION_TEXT_MAX_CHARS = 200;

    /** 文本字段白名单截断；null 保持 null（不补空串）。 */
    public static String clippedText(String value, int limit) {
        return value != null && value.length() > limit ? value.substring(0, limit) : value;
    }

    /** 枚举字段只收白名单值；缺失/非法 → null。 */
    public static String actionEnum(JsonNode node, String field, Set<String> allowed) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) {
            return null;
        }
        String text = value.asText();
        return allowed.contains(text) ? text : null;
    }

    /** 目标白名单（B 只有三个提示词模板，多一个就是编造映射）。 */
    public static final Set<String> GOALS = Set.of("action_items", "weekly", "study_plan");

    /** P0 多选模式的固定 goal（单材料三 goal 的映射不变，多选只走这一个模板）。 */
    public static final String GOAL_ASK = "ask";

    /** 多选上限（1..5；A/B/页面三处同口径，超过即 400 INVALID_PARAM）。 */
    public static final int MAX_MATERIALS = 5;

    /** 自由问题长度上限（字符；空白或超长 → 400 INVALID_PARAM）。 */
    public static final int MAX_QUESTION_CHARS = 500;

    /* ---------------- P1a：回答历史 + 两条回答合并 ---------------- */

    /** 历史列表每页上限（A 的 limit 默认/上限同源；超过即 400）。 */
    public static final int MAX_HISTORY_LIMIT = 20;

    /** 历史摘要上限（字符；A 再兜一层，防 B 未来放宽）。 */
    public static final int HISTORY_SUMMARY_CHARS = 120;

    /** 合并恰好两条：少于/多于/同一条都 400（语义校验在 B）。 */
    public static final int MERGE_SESSIONS = 2;

    /** 合并结果来源上限（两条回答去重后可能多于单条会话的 12）。 */
    public static final int MERGE_SOURCE_LIMIT = 24;

    /* ---------------- 会话状态机（§4.1） ---------------- */

    public static final String STATUS_QUEUED = "queued";
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_SUCCEEDED = "succeeded";
    public static final String STATUS_FAILED = "failed";
    public static final Set<String> STATUSES = Set.of(STATUS_QUEUED, STATUS_RUNNING, STATUS_SUCCEEDED, STATUS_FAILED);

    /** 锚点材料状态：只有 DONE 能发起（转写/结构化未完 → 409）。 */
    public static final String TASK_STATUS_DONE = "DONE";

    /* ---------------- 请求层错误码（§5.1） ---------------- */

    public static final String CODE_INVALID_PARAM = "INVALID_PARAM";
    public static final String CODE_UNSUPPORTED_GOAL = "UNSUPPORTED_GOAL";
    public static final String CODE_TASK_NOT_FOUND = "TASK_NOT_FOUND";
    public static final String CODE_SESSION_NOT_FOUND = "SESSION_NOT_FOUND";
    public static final String CODE_TASK_NOT_DONE = "TASK_NOT_DONE";
    public static final String CODE_SESSION_NOT_RETRYABLE = "SESSION_NOT_RETRYABLE";
    public static final String CODE_SESSION_NOT_SUCCEEDED = "SESSION_NOT_SUCCEEDED";
    public static final String CODE_AGENT_QUOTA_EXCEEDED = "AGENT_QUOTA_EXCEEDED";
    public static final String CODE_AGENT_BUSY = "AGENT_BUSY";
    public static final String CODE_AGENT_BAD_RESPONSE = "AGENT_BAD_RESPONSE";
    public static final String CODE_AGENT_UNAVAILABLE = "AGENT_UNAVAILABLE";
    public static final String CODE_AGENT_TIMEOUT = "AGENT_TIMEOUT";
    public static final String CODE_INTERNAL_ERROR = "INTERNAL_ERROR";

    public static final String MSG_INVALID_PARAM = "请求参数不合法";
    public static final String MSG_UNSUPPORTED_GOAL = "暂时只支持三种：整理待办、本周回顾、复习计划";
    public static final String MSG_TASK_NOT_FOUND = "材料不存在或无权访问";
    public static final String MSG_SESSION_NOT_FOUND = "会话不存在或无权访问";
    public static final String MSG_TASK_NOT_DONE = "这条材料还没处理完，完成后再让 Agent 分析";
    public static final String MSG_SESSION_NOT_RETRYABLE = "这次会话不需要重试";
    public static final String MSG_SESSION_NOT_SUCCEEDED = "只能合并两条已完成的回答";
    public static final String MSG_AGENT_BAD_RESPONSE = "Agent 返回异常，请稍后重试";
    public static final String MSG_AGENT_UNAVAILABLE = "Agent 服务未启动或暂不可用";
    public static final String MSG_AGENT_TIMEOUT = "Agent 服务响应超时，请稍后重试";
    public static final String MSG_INTERNAL_ERROR = "服务器内部错误";

    /** 免费档默认上限（仅用于文案兜底；真实上限永远取接口/配置里的值）。 */
    static final long DEFAULT_FREE_AGENT_CALLS = 30L;

    /* ---------------- 会话层 error_code 与固定文案（§5.2） ---------------- */

    public static final String ERROR_STEP_LIMIT = "STEP_LIMIT";
    public static final String ERROR_TIMEOUT = "TIMEOUT";
    public static final String ERROR_TOOL_FAILED = "TOOL_FAILED";
    public static final String ERROR_SCHEMA_INVALID = "SCHEMA_INVALID";
    public static final String ERROR_AGENT_QUOTA_EXCEEDED = "AGENT_QUOTA_EXCEEDED";
    public static final String ERROR_MODEL_UNAVAILABLE = "MODEL_UNAVAILABLE";
    public static final String ERROR_BYOK_UNAVAILABLE = "BYOK_UNAVAILABLE";

    /** 会话失败的通用兜底（B 回了白名单外的码时用；契约里的 7 条各有逐字文案）。 */
    static final String MSG_SESSION_FAILED_GENERIC = "本次会话失败，可稍后重试";

    private static final Map<String, String> SESSION_FAILURE_MESSAGES = Map.of(
            ERROR_STEP_LIMIT, "这个材料需要的步骤太多，本次没能完成",
            ERROR_TIMEOUT, "处理超时，本次没能完成",
            ERROR_TOOL_FAILED, "读取材料或调用模型失败，本次没能完成",
            ERROR_SCHEMA_INVALID, "模型输出格式不符合要求，本次没能完成",
            ERROR_AGENT_QUOTA_EXCEEDED, "额度用完，处理中断",
            ERROR_MODEL_UNAVAILABLE, "模型不可用，处理中断",
            ERROR_BYOK_UNAVAILABLE, "你的 Key 不可用，处理中断");

    /** 会话层 error_code 白名单；白名单外的码一律按「未知」处理（不把 B 的内部码透给浏览器）。 */
    public static final Set<String> SESSION_ERROR_CODES = SESSION_FAILURE_MESSAGES.keySet();

    private AgentSessionContract() {
    }

    /**
     * 会话层失败码 → 用户可见中文（§5.2 逐字）。
     *
     * @param errorCode B 的 {@code error_code}（可 null）
     * @return 固定文案；码为 null 或不在白名单内 → 通用兜底（不编具体原因）
     */
    public static String sessionFailureMessage(String errorCode) {
        if (errorCode == null) {
            return MSG_SESSION_FAILED_GENERIC;
        }
        return SESSION_FAILURE_MESSAGES.getOrDefault(errorCode, MSG_SESSION_FAILED_GENERIC);
    }

    /**
     * 免费额度用尽文案（§5.1 逐字，上限取实时配置值）。
     *
     * @param limit 本月 Agent 次数上限（{@code agent_calls_month.limit}，可 null → 用默认 30 表述）
     */
    public static String quotaMessage(Long limit) {
        long value = limit == null ? DEFAULT_FREE_AGENT_CALLS : limit;
        return "本月 Agent 额度已用完（任务 + 对话合计 " + value + " 次），下月 1 日重置";
    }

    /**
     * B 侧忙文案（§5.1 逐字，等待秒数取 B 透传值，默认 5）。
     *
     * @param retryAfterSeconds B 判定并透传的等待秒数
     */
    public static String busyMessage(int retryAfterSeconds) {
        return "Agent 正在处理另一条请求，请约 " + retryAfterSeconds + " 秒后重试";
    }
}
