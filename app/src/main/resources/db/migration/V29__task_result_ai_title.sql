-- V29（P6 卡片 AI 字段）：任务台账卡片的 AI 标题
--
-- 目的：卡片标题 = display_name || ai_title || original_name（用户重命名 display_name 优先级最高）。
-- ai_title 在结构化落库时**只写一次**：keypoints[0].title 优先（≤30 字）；
-- 无 keypoints 时取 summary 第一分句（仍 ≤30 字）。之后重跑/重新生成都不覆盖；
-- 用户重命名只改 task.display_name，与 AI 标题互不覆写（展示层优先级见 tasks-page.js）。
--
-- 纯增量：只加一列 + 注释，不改/不删 V1–V28 的列与数据。
ALTER TABLE task_result ADD COLUMN ai_title TEXT;

COMMENT ON COLUMN task_result.ai_title IS
    'AI 标题（P6 卡片）：结构化首次成功时写入一次（keypoints[0].title 优先，否则 summary 第一分句，均 ≤30 字）；NULL = 未生成（V29 之前的旧任务），展示层回退 display_name/original_name';

-- updated_at **不新增列**：V1 已有 task.updated_at（NOT NULL DEFAULT now()），且现有更新点最全
-- （任务创建默认 now()、状态变化、重命名、软删除/恢复、场景改判都写 updated_at），
-- 卡片「更新于」直接复用它——这是「现有更新点最少」的方案（不引入第二份时间列）。
-- 旧任务该列早已有值（创建即 now()），正常库无需回填；下面只作防御：仅补 NULL 行
-- （正常库为 0 行，绝不覆盖任何历史时间/队列时延统计）。
COMMENT ON COLUMN task.updated_at IS
    '任务内容/状态最后更新时间（P6 卡片「更新于」；V1 起已有列，V29 直接复用，不新增列）';

UPDATE task SET updated_at = created_at WHERE updated_at IS NULL;