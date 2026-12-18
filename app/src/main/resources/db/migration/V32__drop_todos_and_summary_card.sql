-- V32（2026-12-18，用户要求）：彻底删除待办（todos）产品线与汇总卡/写回
--
-- 背景：产品线删除——不再产出、展示、编辑、导出待办；汇总卡（agent_summary_card）与
--   候选行动项写回（task_result.agent_candidates）只服务于待办，一并删除。
-- 口径（写死）：
--   - 不保留隐藏开关、不保留兼容列；用户已明确**不需要备份**，本迁移不做任何数据导出/回填；
--   - task_result.todos 删除（历史待办随列一起删除）；
--   - task_result.agent_candidates 删除（B 候选行动项的唯一用途是写回待办）；
--   - agent_summary_card 整表删除（V30 建表，只存汇总卡快照；写回端点同时删除）；
--   - scene_template 的 generic output_schema 去掉 todos 字段（generic 只派生 summary/keypoints）；
--   - 不改其它场景的自定义字段（course/shortvideo 等保持原样）。
ALTER TABLE task_result DROP COLUMN IF EXISTS todos;
ALTER TABLE task_result DROP COLUMN IF EXISTS agent_candidates;

DROP TABLE IF EXISTS agent_summary_card;

UPDATE scene_template
SET output_schema = '{
      "type": "object",
      "properties": {
        "summary":   {"type": "string"},
        "keypoints": {"type": "array", "items": {"type": "string"}}
      },
      "required": ["summary", "keypoints"]
    }'::jsonb
WHERE scene = 'generic' AND version = 1;