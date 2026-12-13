package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.meetingnotes.model.MoneySerializer;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * GET /api/v1/tasks/{id} 响应体（T1.5 / T1.6 追加 error_code，S-3 / T3.1 追加摘要三字段 /
 * T3.2 追加 todos，T3.9 追加 template，T4.17 追加 keypoints，T4.18 追加 transcript_punctuated——只增不改）。
 *
 * <p>对外契约字段 snake_case（D-041）：{@code task_id / status / duration_sec / size_bytes /
 * created_at / transcript / error_code / summary / keywords / ai_tier / todos / keypoints /
 * transcript_punctuated / template}。
 * 任务未到 DONE 时 transcript 恒为 null（接入方以 status 为准轮询）；{@code error_code} 仅 RETRYING/DEAD 有值
 * （稳定错误码，如 ASR_ERROR），其余为 null（D-047，只增不改）；{@code summary/keywords/ai_tier}
 * 为摘要结果（D-068）；{@code todos} 为待办数组（元素 snake_case：action/owner/deadline，
 * T3.5 起元素**只增** `done`（勾选状态，老数据无此字段按 false 读），owner/deadline 未知为 null），
 * AI 未启用或失败时为 null（T3.2/D-069）；{@code keypoints} 为要点数组（元素 title/detail，
 * T4.17/D-109 第 13 键）：LLM 输出缺失/形状不合法或历史任务为 null（与「未生成」同语义，
 * 不影响 summary/keywords/todos）；{@code transcript_punctuated} 为 AI 加标点转写全文（T4.18 第 14 键）：
 * 仅 CLOUD 档可用且未超长/未失败时非 null，否则 null（前端回退原始 transcript，任务不受影响）；
 * {@code template} 为摘要模板（T3.9 → P6）：新任务默认 {@code content}（内容总结），
 * 也可为 meeting/course/interview/podcast/shortvideo（显式选择或之后重新生成）；T3.9 之前的旧任务为 null；{@code segments} 为句子级时间戳（T4.35a 第 15 键，元素 start/end 秒 + text）：
 * 新音频任务非空数组（空音频是 []，有响应无内容；旧任务无该列 → null，不是 []）；
 * P6-DETAIL 起元素**只增** {@code speaker}/{@code line}：音频任务保持 null（库里没有这两列，不猜也不从
 * speaker_map 反填），PASTE 任务库列为 null/空且 transcript 非空时由 {@code TranscriptSegmenter}
 * **只在响应里**派生（start/end 为 null〔不编时间〕、speaker/line 有值，绝不写回 task_result），
 * 前端据此隐藏播放器（T4.35c）；{@code speaker_map} 为手工说话人标注（T4.36 第 16 键，键=句子下标
 * 字符串、值=标签）：未标注/清除/旧任务为 null（不是 {}），PATCH /tasks/{id}/speaker-map 写入；
 * {@code display_name} 为用户自定义展示名（T4.43 第 17 键，PATCH /tasks/{id} 写入）：
 * 未命名/清除/旧任务为 null（不是空串），前端回退清洗文件名展示；原文件名（source_uri）不动。
 * {@code error_message} 为人话失败原因（T4.95/C3 第 18 键）= dead_letter 最新一条 reason
 * （可移植 LIMIT 子查询；DEAD 有人话，RETRYING 通常无 dead_letter 行为 null，前端用
 * FailureReason 映射按 error_code 兜底；后端不按状态裁剪）；{@code attempts} 为已尝试次数
 * （T4.95/C3 第 19 键，task.attempts 原值，非负整数、失败/崩溃每次 +1）；
 * {@code slice_done}/{@code slice_total} 为分段转写进度（T4.115 第 20/21 键）：仅 RUNNING 且
 * slice_total >= 2 时有值（单片段不显示进度），其余状态恒 null（V18 迁移终态清列）。
 *
 * <p><b>P2-C2（末尾只增 6 键）</b>：{@code asr_model}/{@code llm_model} 为任务创建时锁定的模型
 * （{@code provider/model} 标识；{@code llm_model=null} = 纯离线）；{@code model_selection} 为
 * 选型快照摘要（source=user/preset/default、preset_id、selected_at、三项单价）——旧任务无快照为 null；
 * {@code cost_cny} 为本任务 {@code usage_record.amount_cny} 之和（8 位小数，null=尚无费用）；
 * {@code cost_state}：{@code "pending"}=任务未 DONE 或没有任何用量行，{@code "settled"}=DONE 且有用量行；
 * {@code cost_estimated}：settled 时 = 任一行 estimated（true 表示含估算行），pending 时 null。
 * 费用口径直接来自 usage_record 的**写入时快照**，不按当前价格重算。
 *
 * <p><b>P2-C3（末尾只增 1 键 = 28 键）</b>：{@code llm_fallback_model} 为降级解释键——任务选的 LLM 与
 * usage_record 实际模型不一致时给出实际模型名（{@code deepseek-flash}；零调用兜底为 {@code extractive}），
 * 未降级/纯离线为 null。费用仍只按 usage_record 求和，该键仅用于前端解释"选 pro 实际用 flash"。
 *
 * <p><b>P3-C2（末尾只增 2 键 = 30 键）</b>：{@code scene_output} 为按 {@code task.scene} 对应
 * {@code scene_template.output_schema} 过滤后的场景结构化结果（course 的 outline/keypoints/definitions/
 * examples/glossary、shortvideo 的四段、generic 的 summary/keypoints/todos）；旧任务/meeting/纯离线为 null。
 * {@code quiz} 为按需生成的自测题（{@code {"questions":[{"question","answer","explanation"?}]}}，D-269
 * 默认不出题，用户点击 POST /tasks/{id}/quiz 后才有值），未生成为 null。两键只增在末尾，旧键语义不变。
 *
 * <p><b>P3-C3（末尾只增 2 键 = 32 键）</b>：{@code scene} 为任务场景（meeting/course/shortvideo/generic；
 * 旧任务/识别失败为 null，前端兜底「通用」）；{@code scene_confidence} 为场景分类置信度（0–1，人工改判后为 null）。
 * 两键只增在末尾，旧 30 键顺序与语义不变。
 *
 * <p><b>P5-C6（末尾只增 1 键 = 34 键）</b>：{@code agent_candidates} 为 B 回传的候选行动项数组
 * （元素 agent_item_id/who/what/when/source_turn/source_task_id/confidence）；无候选为 null（不是空数组），
 * 只返回本人的任务（SQL 已带 user_id）。候选**不会自动变待办**，需用户在详情页勾选后写回。
 *
 * <p><b>P6 卡片（末尾只增 2 键 = 35 键）</b>：{@code ai_title} 为结构化首次成功时写入的 AI 标题
 * （≤30 字，keypoints[0].title 优先，否则 summary 第一分句；只写一次，重跑不覆盖；旧任务为 null），
 * {@code updated_at} 为任务内容/状态最后更新时间（卡片「更新于」；用户重命名/状态变化/结构化都会刷新）。
 * 两键只增在末尾，旧键语义与顺序不变；列表接口同名只增字段，列表仍不返回 transcript。
 */
public record TaskStatusResponse(
        long taskId,
        String status,
        Long durationSec,
        Long sizeBytes,
        OffsetDateTime createdAt,
        String transcript,
        String errorCode,
        String summary,
        List<String> keywords,
        String aiTier,
        List<TodoItemView> todos,
        List<KeypointView> keypoints,
        String transcriptPunctuated,
        String template,
        List<SegmentView> segments,
        Map<String, String> speakerMap,
        String displayName,
        String errorMessage,
        Integer attempts,
        Integer sliceDone,
        Integer sliceTotal,
        String asrModel,
        String llmModel,
        ModelSelectionView modelSelection,
        @JsonSerialize(using = MoneySerializer.class) BigDecimal costCny,
        String costState,
        Boolean costEstimated,
        String llmFallbackModel,
        JsonNode sceneOutput,
        JsonNode quiz,
        String scene,
        Double sceneConfidence,
        JsonNode agentCandidates,
        String aiTitle,
        OffsetDateTime updatedAt) {

    /**
     * 句子/行级片段元素（T4.35a 三键 + P6-DETAIL 只增两键，键序 start/end/text/speaker/line）：
     * <ul>
     *   <li>音频任务（库里 {@code task_result.segments}）：start/end 秒、text 句子文本，speaker/line 为 null
     *       （这两列在库里不存在，不猜、不从 speaker_map 反填——前端已有 speaker_map 兜底）；</li>
     *   <li>PASTE 任务（详情响应派生，不写库）：start/end 为 null（无时间轴，绝不编），text/speaker/line 来自
     *       {@code TranscriptSegmenter}（无说话人前缀行 speaker=null、line=原文 1-based 行号）。</li>
     * </ul>
     * start/end 用包装类型以表达「没有时间」；音频任务两值恒非 null，JSON 输出与 T4.35a 完全一致。
     */
    public record SegmentView(Double start, Double end, String text, String speaker, Integer line) {
    }

    /**
     * P2-C2：选型快照的只读摘要（原文在 {@code task.model_selection_snapshot}，一次写入永不更新）。
     * 单价来自快照当时的 model_catalog 值，不随改价变化；纯离线时 llm 三项为 null。
     */
    public record ModelSelectionView(
            String source,
            String presetId,
            OffsetDateTime selectedAt,
            BigDecimal pricePerAudioHour,
            BigDecimal priceInPerM,
            BigDecimal priceOutPerM) {
    }
}