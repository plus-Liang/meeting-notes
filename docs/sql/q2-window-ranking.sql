-- Q2 / 窗口函数（P2 第 2 条）：每个账号"最近 5 条任务"的排名 + 与上一条的时间差
--   ROW_NUMBER / RANK / LAG 三个窗口函数一次用上；典型"排行榜 / 最近 N 条"写法。
-- 在隔离库 perf_lab 上跑（见 docs/sql/perf-lab-seed.sql）。
EXPLAIN (ANALYZE, BUFFERS)
WITH ranked AS (
  SELECT t.id,
         t.user_id,
         t.status,
         t.created_at,
         row_number() OVER (PARTITION BY t.user_id ORDER BY t.created_at DESC, t.id DESC) AS rn,
         lag(t.created_at) OVER (PARTITION BY t.user_id ORDER BY t.created_at DESC, t.id DESC) AS prev_created_at,
         count(*) OVER (PARTITION BY t.user_id) AS user_total
  FROM task t
  WHERE t.deleted_at IS NULL
)
SELECT user_id,
       id,
       status,
       created_at,
       rn,
       user_total,
       round(extract(epoch FROM (prev_created_at - created_at)) / 3600.0, 1) AS hours_since_prev
FROM ranked
WHERE rn <= 5
ORDER BY user_id, rn;
