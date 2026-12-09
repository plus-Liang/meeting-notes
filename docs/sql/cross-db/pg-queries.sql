-- PostgreSQL 端对照查询（与 MySQL 8 端逐条等价，见 docs/sql/cross-db/mysql-queries.sql）
-- 每条查询两个版本：
--   A. 展示版：给人看（avg 分钟 / 小时差等易读列）
--   B. 指纹版：给「结果一致性校验」用，只输出整数/字符串，NULL 统一写 'NULL'；
--      先在子查询里聚合，再在外层拼串（避免两个引擎对分组表达式函数的判定差异）。
-- 用法：psql -d crosscheck -v ON_ERROR_STOP=1 -f pg-queries.sql

\echo '=== Q1 display: 最近 30 天 × AI 档位 多表聚合 ==='
SELECT t.created_at::date                                      AS day,
       r.ai_tier,
       count(*)                                                AS tasks,
       count(*) FILTER (WHERE t.status = 'DONE')               AS done,
       count(*) FILTER (WHERE t.status = 'DEAD')               AS dead,
       round(avg(t.duration_sec) / 60.0, 1)                    AS avg_minutes,
       coalesce(sum(s.shares), 0)                              AS shares,
       coalesce(sum(s.views), 0)                               AS share_views
FROM task t
LEFT JOIN task_result r ON r.task_id = t.id
LEFT JOIN (SELECT task_id, count(*) AS shares, sum(view_count) AS views
           FROM share_link WHERE revoked_at IS NULL GROUP BY task_id) s ON s.task_id = t.id
WHERE t.deleted_at IS NULL
  AND t.created_at >= timestamptz '2026-11-01 00:00:00+00'
  AND t.created_at <  timestamptz '2026-12-01 00:00:00+00'
GROUP BY t.created_at::date, r.ai_tier
ORDER BY day DESC, ai_tier;

\echo '=== Q1 fingerprint ==='
SELECT md5(string_agg(line, E'\n' ORDER BY d, ai_tier)) AS fingerprint FROM (
  SELECT g.d, g.ai_tier,
         concat_ws('|', to_char(g.d, 'YYYY-MM-DD'), coalesce(g.ai_tier, 'NULL'),
         g.tasks, g.done, g.dead, g.sum_dur, g.shares, g.views) AS line
  FROM (
    SELECT t.created_at::date                        AS d,
           r.ai_tier                                 AS ai_tier,
           count(*)                                  AS tasks,
           count(*) FILTER (WHERE t.status = 'DONE') AS done,
           count(*) FILTER (WHERE t.status = 'DEAD') AS dead,
           sum(t.duration_sec)                       AS sum_dur,
           coalesce(sum(s.shares), 0)                AS shares,
           coalesce(sum(s.views), 0)                 AS views
    FROM task t
    LEFT JOIN task_result r ON r.task_id = t.id
    LEFT JOIN (SELECT task_id, count(*) AS shares, sum(view_count) AS views
               FROM share_link WHERE revoked_at IS NULL GROUP BY task_id) s ON s.task_id = t.id
    WHERE t.deleted_at IS NULL
      AND t.created_at >= timestamptz '2026-11-01 00:00:00+00'
      AND t.created_at <  timestamptz '2026-12-01 00:00:00+00'
    GROUP BY t.created_at::date, r.ai_tier
  ) g
) q;

\echo '=== Q2 display: 每个账号最近 5 条（窗口函数） ==='
WITH ranked AS (
  SELECT t.id, t.user_id, t.status, t.created_at,
         row_number() OVER w AS rn,
         lag(t.created_at) OVER w AS prev_created_at,
         count(*) OVER (PARTITION BY t.user_id) AS user_total
  FROM task t WHERE t.deleted_at IS NULL
  WINDOW w AS (PARTITION BY t.user_id ORDER BY t.created_at DESC, t.id DESC)
)
SELECT user_id, id, status, rn, user_total,
       round(extract(epoch FROM (prev_created_at - created_at)) / 3600.0, 1) AS hours_since_prev
FROM ranked WHERE rn <= 5
ORDER BY user_id, rn;

\echo '=== Q2 fingerprint ==='
WITH ranked AS (
  SELECT t.id, t.user_id, t.status,
         row_number() OVER w AS rn,
         extract(epoch FROM (lag(t.created_at) OVER w - t.created_at)) AS sec_since_prev
  FROM task t WHERE t.deleted_at IS NULL
  WINDOW w AS (PARTITION BY t.user_id ORDER BY t.created_at DESC, t.id DESC)
)
SELECT md5(string_agg(line, E'\n' ORDER BY user_id, rn)) AS fingerprint FROM (
  SELECT user_id, rn,
         concat_ws('|', user_id, id, status, rn,
         coalesce(round(sec_since_prev)::bigint::text, 'NULL')) AS line
  FROM ranked WHERE rn <= 5
) q;

\echo '=== Q3 display: 真实列表端点形状（keyset + 死信子查询） ==='
SELECT t.id, t.status, t.created_at, t.error_code,
       COALESCE((SELECT d.reason FROM dead_letter d
                 WHERE d.task_id = t.id ORDER BY d.id DESC LIMIT 1), NULL) AS error_message
FROM task t
WHERE t.user_id = 1 AND t.deleted_at IS NULL
ORDER BY t.id DESC
LIMIT 21;

\echo '=== Q3 fingerprint ==='
SELECT md5(string_agg(line, E'\n' ORDER BY id DESC)) AS fingerprint FROM (
  SELECT t.id, concat_ws('|', t.id, t.status,
         coalesce((SELECT d.reason FROM dead_letter d
                   WHERE d.task_id = t.id ORDER BY d.id DESC LIMIT 1), 'NULL')) AS line
  FROM task t
  WHERE t.user_id = 1 AND t.deleted_at IS NULL
  ORDER BY t.id DESC
  LIMIT 21
) q;

\echo '=== Q3a EXPLAIN ANALYZE: 列表页 ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT t.id, t.status, t.created_at, t.error_code,
       COALESCE((SELECT d.reason FROM dead_letter d
                 WHERE d.task_id = t.id ORDER BY d.id DESC LIMIT 1), NULL) AS error_message
FROM task t
WHERE t.user_id = 1 AND t.deleted_at IS NULL
ORDER BY t.id DESC
LIMIT 21;

\echo '=== Q3d EXPLAIN ANALYZE: 死信子查询 ×5,000 ==='
EXPLAIN (ANALYZE, BUFFERS)
SELECT d.task_id, (SELECT d2.reason FROM dead_letter d2
                   WHERE d2.task_id = d.task_id ORDER BY d2.id DESC LIMIT 1)
FROM (SELECT DISTINCT task_id FROM dead_letter LIMIT 5000) d;
