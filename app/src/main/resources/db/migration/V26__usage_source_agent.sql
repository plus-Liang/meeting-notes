-- V26（P5-C2）：usage_record.source 增加 'agent'——A 内部 LLM 代理（B / insight-agent 调用）的单独归属。
--
-- 目的：B 不直连模型/不持 Key，所有 LLM 调用走 A 的 /api/v1/internal/agent/chat；这部分用量必须
--   与任务主链路（task）/ 场景识别（scene）/ 自测题（quiz）分开对账，且是 free 用户「月 30 次」的计数口径
--   （SELECT COUNT(*) FROM usage_record WHERE source='agent' AND user_id=? AND created_at >= 本月）。
-- 口径：只扩 CHECK 的允许值，不回填、不改历史行；V23 的默认值 'task' 与其余语义全部不变。
-- 纯增量：不动 V1–V25 任何列/数据。

ALTER TABLE usage_record DROP CONSTRAINT ck_usage_record_source;
ALTER TABLE usage_record ADD CONSTRAINT ck_usage_record_source
    CHECK (source IN ('task', 'scene', 'quiz', 'agent'));

COMMENT ON COLUMN usage_record.source IS
    '用量归属：task=任务主链路（ASR/结构化）/ scene=场景识别分类 / quiz=自测题（P3-C2）/ agent=内部 LLM 代理（P5-C2）；默认 task 兼容历史行';