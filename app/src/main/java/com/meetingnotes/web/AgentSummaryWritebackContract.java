package com.meetingnotes.web;

import java.util.Set;

/**
 * P6-WRITEBACK：汇总卡 → 指定任务待办的**冻结契约常量**（与
 * {@link AgentSummaryWritebackController} / {@link AgentSummaryWritebackService} 共用一份）。
 *
 * <p>边界（写死，验收按此断言）：
 * <ul>
 *   <li>请求体白名单只有 {@code task_id} / {@code action_ids} / 可选 {@code expected_updated_at}；
 *       出现其它键 → 400（身份与产物都不信任前端）；</li>
 *   <li>{@code action_ids} 必须非空（未勾选 = 400），且每一项都必须属于路径里的那张卡；</li>
 *   <li>目标任务必须属于当前用户、未软删、状态 {@code DONE}，否则 404 / 409；</li>
 *   <li>只 **append** 到 {@code task_result.todos}，绝不覆盖/删除用户原有待办；同
 *       what+who+when 已存在 → skipped；</li>
 *   <li>写入的新待办带 {@code source = "agent_card:<card_id>"} 与
 *       {@code confirmation = "pending"}（仍需人工在详情页确认）；</li>
 *   <li>{@code expected_updated_at} 与目标任务当前 {@code updated_at} 不一致 → 409
 *       {@link #CODE_VERSION_CONFLICT}，一个字节都不写；</li>
 *   <li>不调用 B（Agent 服务）、不消耗 Agent 额度、不新建任务、不改任务归属/状态/标题。</li>
 * </ul>
 */
public final class AgentSummaryWritebackContract {

    /** POST /api/v1/agent/summaries/{id}/writeback 请求体白名单。 */
    public static final Set<String> INPUT_KEYS =
            Set.of("task_id", "action_ids", "expected_updated_at");

    /** 单次最多写回的行动项条数（与卡内行动项上限同量级，防异常大请求）。 */
    public static final int MAX_ACTION_IDS = 50;

    /** 行动项 id 上限（B 生成，宽松兜底）。 */
    public static final int MAX_ACTION_ID_CHARS = 128;

    /** 新待办 source 前缀：{@code agent_card:<card_id>}（按卡可追溯，便于排查/清理）。 */
    public static final String SOURCE_PREFIX = "agent_card:";

    /** 新待办确认态：写回后仍需人工确认（与 P5-C6 候选同口径）。 */
    public static final String CONFIRMATION_PENDING = "pending";

    /** 任务 id 上限（BIGSERIAL 正常范围；过长按不存在处理）。 */
    public static final String ID_PATTERN = "\\d{1,18}";

    /** expected_updated_at 文本上限（ISO-8601 带时区，正常 < 40 字符）。 */
    public static final int MAX_TIMESTAMP_CHARS = 64;

    /* ---------------- 错误码与固定文案 ---------------- */

    /** 目标任务不存在 / 非本人 / 已软删（不泄露存在性）。 */
    public static final String CODE_TASK_NOT_FOUND = "TASK_NOT_FOUND";
    public static final String MSG_TASK_NOT_FOUND = "任务不存在或无权访问";

    /** 目标任务不是 DONE（进行中/失败/回收站外不可见）→ 只能对已完成材料写回。 */
    public static final String CODE_TASK_NOT_DONE = "TASK_NOT_DONE";
    public static final String MSG_TASK_NOT_DONE = "只有已完成的任务才能写回待办";

    /** 乐观锁冲突：用户打开选择器后目标材料被改过。 */
    public static final String CODE_VERSION_CONFLICT = "VERSION_CONFLICT";
    public static final String MSG_VERSION_CONFLICT = "目标材料已更新，请刷新后重试";

    /** DONE 任务缺 task_result 行（数据异常，不是用户输入问题）。 */
    public static final String CODE_RESULT_MISSING = "TASK_RESULT_MISSING";
    public static final String MSG_RESULT_MISSING = "任务结果不存在，无法写回待办";

    /** 任务待办列不是 JSON 数组（坏数据）：明确拒绝，绝不静默覆盖。 */
    public static final String CODE_RESULT_INVALID = "TASK_RESULT_INVALID";
    public static final String MSG_RESULT_INVALID = "任务的待办数据异常，未写回";

    /** 未勾选任何行动项。 */
    public static final String CODE_NO_SELECTION = "INVALID_PARAM";
    public static final String MSG_NO_SELECTION = "请先勾选要写回的行动项";

    private AgentSummaryWritebackContract() {
    }
}