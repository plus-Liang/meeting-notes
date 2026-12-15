package com.meetingnotes.web;

import java.util.Set;

/**
 * P3b 知识库问答的**冻结契约常量**（请求白名单 / 错误码 / 固定中文文案 / 上限）。
 *
 * <p>与 {@link AgentSessionContract} 分开：知识库是同步只读问答，不建会话、不占额度并发闸，
 * 错误面更窄；共用码沿用同名但文案按知识库语义重写，避免复用「会话」措辞。
 *
 * <p>页面按 **HTTP 状态**分流（与 Agent 页现有纪律一致），不要只看 {@code error_code}：
 * 400 请求不合法；429 额度用完；503 服务/模型不可用；504 超时；502 上游返回异常。
 */
public final class AgentKnowledgeContract {

    /** 请求体白名单：只认 {@code question}（含 {@code user_id} 在内的其它键一律 400）。 */
    public static final Set<String> INPUT_KEYS = Set.of("question");

    /** 问题长度 1..500（与 Agent 页自由提问同口径）。 */
    public static final int MAX_QUESTION_CHARS = 500;

    /** 来源上限（B 最多 top 5 条材料，这里再兜一层防未来放宽）。 */
    public static final int MAX_SOURCES = 12;

    /** 单条引用上限（字符）。 */
    public static final int MAX_QUOTE_CHARS = 200;

    /** 答案上限（字符）；B 自身已截断到 4000，这里只做出口兜底。 */
    public static final int MAX_ANSWER_CHARS = 8000;

    public static final String CODE_INVALID_PARAM = "INVALID_PARAM";
    public static final String CODE_AGENT_QUOTA_EXCEEDED = "AGENT_QUOTA_EXCEEDED";
    public static final String CODE_MODEL_UNAVAILABLE = "MODEL_UNAVAILABLE";
    public static final String CODE_BYOK_UNAVAILABLE = "BYOK_UNAVAILABLE";
    public static final String CODE_AGENT_BAD_RESPONSE = "AGENT_BAD_RESPONSE";
    public static final String CODE_AGENT_UNAVAILABLE = "AGENT_UNAVAILABLE";
    public static final String CODE_AGENT_TIMEOUT = "AGENT_TIMEOUT";

    public static final String MSG_INVALID_PARAM = "请求参数不合法";
    public static final String MSG_AGENT_QUOTA_EXCEEDED = "本月 Agent 额度已用完，下月 1 日重置";
    public static final String MSG_MODEL_UNAVAILABLE = "当前没有可用模型，请稍后重试";
    public static final String MSG_BYOK_UNAVAILABLE = "你的模型 Key 不可用，请检查后重试";
    public static final String MSG_AGENT_BAD_RESPONSE = "知识库返回异常，请稍后重试";
    public static final String MSG_AGENT_UNAVAILABLE = "知识库服务未启动或暂不可用";
    public static final String MSG_AGENT_TIMEOUT = "知识库服务响应超时，请稍后重试";

    private AgentKnowledgeContract() {
    }
}