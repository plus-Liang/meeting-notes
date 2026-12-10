-- V27（P5-C6）：B（insight-agent）候选行动项的暂存列 task_result.agent_candidates
--
-- 目的：B 会话成功后把 action_items 作为「候选行动项」回传 A，A 在任务详情页展示，
--   由用户勾选确认后才写入 task_result.todos。候选本身**不是待办**，不能自动生效（Q8 默认不自动执行）。
--
-- 口径（写死，避免验收争议）：
--   - 只加一列 JSONB，NULL = 没有候选（旧任务 / B 未运行 / 会话失败）；
--   - 只存 B 产物（agent_item_id/who/what/when/source_turn/source_task_id/confidence），
--     **不存 transcript / 摘要全文 / 对话正文**；多余字段应用层丢弃并 WARN；
--   - 按 (task_id, session_id) 幂等：同 session 重投不重复、不覆盖同内容；结构为
--     {"sessions": {"<session_id>": {"items": [...]}}}，不同 session 的候选各自保留；
--   - 纯增量：只加列 + 注释，不改 V1–V26 既有列与数据、不回填。
ALTER TABLE task_result ADD COLUMN agent_candidates JSONB;

COMMENT ON COLUMN task_result.agent_candidates IS
    'B 候选行动项（P5-C6 写入，JSONB）：{"sessions":{"<session_id>":{"items":[{agent_item_id,who,what,when,source_turn,source_task_id,confidence}]}}}；NULL=无候选；仅人工勾选后由 /agent-todos 写入 todos，不存正文';