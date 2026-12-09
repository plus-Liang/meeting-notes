-- Q1 / 多表聚合（P2 第 1 条）：最近 30 天，按天 + 按 AI 档位统计
--   task × task_result × share_link（LEFT JOIN 聚合），再用 FILTER 拆成功/失败占比。
-- 用途：运营视角的"每天产出多少、失败多少、分享出去多少"；也是典型的 GROUP BY + 多表聚合。
-- 在隔离库 perf_lab 上跑（见 docs/sql/perf-lab-seed.sql）。
EXPLAIN (ANALYZE, BUFFERS)
SELECT t.created_at::date                                  AS day,
       r.ai_tier,
       count(*)                                            AS tasks,
       count(*) FILTER (WHERE t.status = 'DONE')           AS done,
       count(*) FILTER (WHERE t.status = 'DEAD')           AS dead,
       round(avg(t.duration_sec) / 60.0, 1)                AS avg_minutes,
       coalesce(sum(s.shares), 0)                          AS shares,
       coalesce(sum(s.views), 0)                           AS share_views
FROM task t
LEFT JOIN task_result r ON r.task_id = t.id
LEFT JOIN (SELECT task_id, count(*) AS shares, sum(view_count) AS views
           FROM share_link
           WHERE revoked_at IS NULL
           GROUP BY task_id) s ON s.task_id = t.id
WHERE t.deleted_at IS NULL
  AND t.created_at >= now() - interval '30 days'
GROUP BY t.created_at::date, r.ai_tier
ORDER BY day DESC, tasks DESC
LIMIT 60;
