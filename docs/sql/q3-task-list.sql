-- Q3 / 慢查询优化（P2 第 3 条）：真实列表端点的 SQL 形状（TaskQueryService#list）
--   ① keyset 分页：WHERE user_id = ? AND deleted_at IS NULL ORDER BY id DESC LIMIT 21
--   ② 每行一条相关子查询取最近一条死信原因（T4.95/C2 的 error_message）
--   优化前 = 现有索引；优化后 = V19__task_list_and_dead_letter_index.sql 加的两个索引。
-- 在隔离库 perf_lab 上跑（见 docs/sql/perf-lab-seed.sql）。

-- 3a) 列表主体（keyset 第一页，limit=20 → 多取 1 行判断 hasMore）
EXPLAIN (ANALYZE, BUFFERS)
SELECT t.id, t.status, t.source_uri, t.duration_sec, t.created_at, t.error_code,
       COALESCE((SELECT d.reason FROM dead_letter d
                 WHERE d.task_id = t.id
                 ORDER BY d.id DESC LIMIT 1), NULL) AS error_message,
       t.deleted_at
FROM task t
WHERE t.user_id = 1
  AND t.deleted_at IS NULL
ORDER BY t.id DESC
LIMIT 21;

-- 3b) 同条件的 total（列表与 COUNT 共用 WHERE；前端分页要总数）
EXPLAIN (ANALYZE, BUFFERS)
SELECT count(*)
FROM task t
WHERE t.user_id = 1
  AND t.deleted_at IS NULL;

-- 3c) 同一查询换「次账号」（user_id=2，行占比低）——多账号/团队场景的形状；
--     单用户自托管时 1 号账号占多数，3a 会走 pkey 倒扫，差别主要看 3c 与 3d。
EXPLAIN (ANALYZE, BUFFERS)
SELECT t.id, t.status, t.created_at
FROM task t
WHERE t.user_id = 2
  AND t.deleted_at IS NULL
ORDER BY t.id DESC
LIMIT 21;

-- 3d) 死信子查询单独计时（3a 里 loops=21 的那一段）：5000 个 task 各取最近一条 dead_letter
EXPLAIN (ANALYZE, BUFFERS)
SELECT d.task_id, (SELECT d2.reason FROM dead_letter d2
                   WHERE d2.task_id = d.task_id ORDER BY d2.id DESC LIMIT 1)
FROM (SELECT DISTINCT task_id FROM dead_letter LIMIT 5000) d;
