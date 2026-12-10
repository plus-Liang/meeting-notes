-- V24（P3-C2）：场景模板结构化输出 task_result.scene_output
--
-- 目的：course / shortvideo / generic 按 scene_template.output_schema 产出的专属结构化结果
-- 需要独立列存放，不能污染既有的 summary/keypoints/todos/keywords（meeting 回归不变量）。
--
-- 口径（写死，避免验收争议）：
--   - 只加一列 JSONB，NULL = 未生成（旧任务 / meeting 不写 / 纯离线抽取式 / 模型输出不可用）；
--   - 字段必须落在当次 scene_template.output_schema.properties 内，多余字段应用层丢弃并 WARN；
--   - 纯增量：只加列 + 注释，不改 V1–V23 既有列与数据。
ALTER TABLE task_result ADD COLUMN scene_output JSONB;

COMMENT ON COLUMN task_result.scene_output IS
    '场景模板结构化输出（P3-C2 写入，JSONB）：按 task.scene 对应 scene_template.output_schema 过滤后的字段；NULL=未生成（旧任务/meeting/纯离线）';