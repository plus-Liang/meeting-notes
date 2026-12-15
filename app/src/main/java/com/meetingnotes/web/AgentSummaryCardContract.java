package com.meetingnotes.web;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * P2b：A 侧「汇总卡」的**冻结契约常量**（与 {@link AgentSummaryCardController} /
 * {@link AgentSummaryCardStore} 共用一份，避免文案/上限三处漂移）。
 *
 * <p>边界（写死）：
 * <ul>
 *   <li>请求体白名单只有 {@code session_id} + 可选 {@code title}；出现 {@code summary} /
 *       {@code action_items} / {@code user_id} 等任何其它键 → 400（不信任前端产物）；</li>
 *   <li>会话内容只从 B 的**已完成会话**读取（经 {@link AgentSessionView} 白名单重建），
 *       只落 {@code summary/action_items/sources/notes}；reason/debug/transcript 不进库；</li>
 *   <li>title 1..80 字符；空/全空白 → 取 summary 前 {@value #TITLE_FROM_SUMMARY_CHARS} 字生成；</li>
 *   <li>合并结果没有 {@code session_id} → 明确提示暂不支持保存；</li>
 *   <li>软删：列表/详情都带 {@code deleted_at IS NULL}；不物理删除。</li>
 * </ul>
 */
public final class AgentSummaryCardContract {

    /** POST /api/v1/agent/summaries 请求体白名单（身份字段一律拒绝）。 */
    public static final Set<String> CREATE_INPUT_KEYS = Set.of("session_id", "title");

    /** 标题上限（字符，含中文；应用层校验 + V30 CHECK 兜底）。 */
    public static final int MAX_TITLE_CHARS = 80;

    /** 空标题时从 summary 取的字符数（「前 24 字」）。 */
    public static final int TITLE_FROM_SUMMARY_CHARS = 24;

    /** summary 为空且未给标题时的兜底（不编造内容，只是给用户一个可改的名字）。 */
    public static final String DEFAULT_TITLE = "未命名汇总卡";

    /** 列表默认/上限条数（与回答历史同一口径）。 */
    public static final int MAX_LIST_LIMIT = 20;

    /** 列表摘要截断（详情返回全文；列表只给一两行，避免 20 条 × 长文撑大响应）。 */
    public static final int LIST_SUMMARY_CHARS = 120;

    /** 入库 summary 上限（防单条异常长文撑爆行；超出截断，不影响页面已有回答）。 */
    public static final int MAX_SUMMARY_CHARS = 4000;

    /** 单条备注上限（白名单字段，但仍是模型产物：防超长单行）。 */
    public static final int MAX_NOTE_CHARS = 1000;

    /** 单条卡的来源上限（与代理视图 source 上限同口径，去重后最多 12）。 */
    public static final int MAX_SOURCES = 12;

    /* ---------------- 错误码与固定文案 ---------------- */

    /** 卡不存在 / 非本人 / 已软删（不泄露存在性）。 */
    public static final String CODE_NOT_FOUND = "SUMMARY_NOT_FOUND";
    public static final String MSG_NOT_FOUND = "汇总卡不存在或无权访问";

    /** 会话尚未完成（queued/running/failed）→ 不能保存。 */
    public static final String CODE_SESSION_NOT_SUCCEEDED = "SUMMARY_SESSION_NOT_SUCCEEDED";
    public static final String MSG_SESSION_NOT_SUCCEEDED = "只有已完成的回答才能保存为汇总卡";

    /** 会话已完成但没有可保存的产物（artifact 为空）。 */
    public static final String CODE_EMPTY = "SUMMARY_EMPTY";
    public static final String MSG_EMPTY = "这条回答没有可保存的内容";

    /** 合并结果没有 session_id：明确提示暂不支持，而不是让用户以为保存成功了。 */
    public static final String CODE_MERGE_UNSUPPORTED = "SUMMARY_MERGE_UNSUPPORTED";
    public static final String MSG_MERGE_UNSUPPORTED = "合并结果暂不支持保存，请保存单条回答的汇总卡";

    /** 通用 400（文案与既有代理面一致）。 */
    public static final String CODE_INVALID_PARAM = AgentSessionContract.CODE_INVALID_PARAM;
    public static final String MSG_INVALID_PARAM = AgentSessionContract.MSG_INVALID_PARAM;

    /** 会话 id 形状（B 生成 32 位 hex）；不符按「会话不存在」处理。 */
    public static final String SESSION_ID_PATTERN = "^[0-9a-fA-F]{32}$";

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private AgentSummaryCardContract() {
    }

    /**
     * 标题归一化：空白折叠为单个空格并 trim。
     *
     * @param raw 用户传的标题（可 null）
     * @return 归一化后的标题；无有效内容 → 空串
     */
    public static String normalizeTitle(String raw) {
        if (raw == null) {
            return "";
        }
        return WHITESPACE.matcher(raw.replace('\u3000', ' ')).replaceAll(" ").trim();
    }

    /**
     * 空标题兜底：取 summary 归一化后的前 {@value #TITLE_FROM_SUMMARY_CHARS} 字。
     *
     * @param summary 已完成回答的摘要（可 null）
     * @return 非空标题（summary 也空 → {@link #DEFAULT_TITLE}）
     */
    public static String deriveTitle(String summary) {
        String text = normalizeTitle(summary);
        if (text.isEmpty()) {
            return DEFAULT_TITLE;
        }
        return text.length() <= TITLE_FROM_SUMMARY_CHARS
                ? text : text.substring(0, TITLE_FROM_SUMMARY_CHARS).trim();
    }

    /** 文本截断（超长才动，null 保持 null）。 */
    public static String clip(String value, int limit) {
        if (value == null) {
            return null;
        }
        return value.length() <= limit ? value : value.substring(0, limit);
    }
}