-- V19：死信原因子查询索引（P2 性能补强，仅一条索引）
--
-- 背景（实测见 docs/sql-optimization.md，隔离库 perf_lab 50,000 task / 10,000 dead_letter）：
--   任务列表 TaskQueryService#list 每行带一条相关子查询
--     SELECT d.reason FROM dead_letter d WHERE d.task_id = t.id ORDER BY d.id DESC LIMIT 1
--   dead_letter 此前只有主键索引（task_id 无索引）→ 每次全表扫 10,000 行；列表一页 21 行
--   在 3a 场景里贡献 5.9ms/6.8ms，单独放大到 5,000 次查询时是 1051ms → 5.6ms。
--
-- 已评估但**未采纳**：task (user_id, id DESC) 组合索引（3c 场景 0.087ms → 0.067ms，
-- 收益不足一次写放大的成本；单用户自托管时 1 号账号占多数，pkey 倒扫本就够快）。
--
-- 只加索引、不动表结构与数据，可重入（IF NOT EXISTS）。
CREATE INDEX IF NOT EXISTS ix_dead_letter_task_id_desc
    ON dead_letter (task_id, id DESC);
