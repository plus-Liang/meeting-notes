-- V23（P3-C1）：用量归属 usage_record.source + 自测题存储 task_result.quiz
--
-- 目的：
--   1) 一条用量到底花在「任务主链路」还是「场景识别」还是「自测题」上，必须能分开对账，
--      否则场景分类与 quiz 的费用会混进任务结构化那一行，账单口径说不清（D-269 要求 quiz 单独记账）。
--   2) 自测题按需生成（D-269）且默认不出，结果需要独立列存放，不能污染 summary/keypoints。
--
-- 口径（写死，避免验收争议）：
--   - source 给 DEFAULT 'task'：V21/V22 已写入的历史行全部落到 task，语义即「任务主链路 ASR/结构化」；
--     不回填、不区分 asr/llm（kind 列已经区分）。
--   - 新增行由应用层显式写入 'scene'（场景分类）或 'quiz'（P3-C2 自测题）；CHECK 只允许三值。
--   - quiz 用 JSONB 与既有 segments/keywords/todos 一致；NULL = 未生成（课程默认即 NULL）。
--   - 纯增量：只加列/约束/注释，不改 V1–V22 已有列与数据。

ALTER TABLE usage_record ADD COLUMN source TEXT NOT NULL DEFAULT 'task';
ALTER TABLE usage_record ADD CONSTRAINT ck_usage_record_source
    CHECK (source IN ('task', 'scene', 'quiz'));

COMMENT ON COLUMN usage_record.source IS
    '用量归属：task=任务主链路（ASR/结构化）/ scene=场景识别分类 / quiz=自测题（P3-C2）；默认 task 兼容历史行';

ALTER TABLE task_result ADD COLUMN quiz JSONB;

COMMENT ON COLUMN task_result.quiz IS
    '按需生成的自测题（P3-C2 写入，JSONB）；NULL=未生成，课程默认不出题（D-269）';