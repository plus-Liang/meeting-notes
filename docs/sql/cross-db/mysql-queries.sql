-- MySQL 8 端对照查询：与 pg-queries.sql 逐条语义等价。
-- 方言改写点（对应 docs/sql-cross-db.md 的「方言差异」表）：
--   1) count(*) FILTER (WHERE …)  ->  SUM(CASE WHEN … THEN 1 ELSE 0 END)
--   2) t.created_at::date         ->  DATE(t.created_at)
--   3) string_agg(… ORDER BY)     ->  GROUP_CONCAT(… ORDER BY … SEPARATOR '\n') + MD5()
--   4) extract(epoch FROM a-b)    ->  TIMESTAMPDIFF(SECOND, b, a)
--   5) timestamptz 字面量          ->  DATETIME 字面量（数据本身是 UTC 墙钟时间）
--   6) 命名窗口 WINDOW w AS …      ->  MySQL 8.0 同样支持
--   7) 指针先聚合再外层拼串（两边同一写法，规避 ONLY_FULL_GROUP_BY 差异）
SET SESSION group_concat_max_len = 16777216;

SELECT '=== Q1 display ===' AS section;
SELECT DATE(t.created_at)                                    AS day,
       r.ai_tier,
       COUNT(*)                                              AS tasks,
       SUM(CASE WHEN t.status = 'DONE' THEN 1 ELSE 0 END)    AS done,
       SUM(CASE WHEN t.status = 'DEAD' THEN 1 ELSE 0 END)    AS dead,
       ROUND(AVG(t.duration_sec) / 60, 1)                    AS avg_minutes,
       COALESCE(SUM(s.shares), 0)                            AS shares,
       COALESCE(SUM(s.views), 0)                             AS share_views
FROM task t
LEFT JOIN task_result r ON r.task_id = t.id
LEFT JOIN (SELECT task_id, COUNT(*) AS shares, SUM(view_count) AS views
           FROM share_link WHERE revoked_at IS NULL GROUP BY task_id) s ON s.task_id = t.id
WHERE t.deleted_at IS NULL
  AND t.created_at >= '2026-11-01 00:00:00'
  AND t.created_at <  '2026-12-01 00:00:00'
GROUP BY DATE(t.created_at), r.ai_tier
ORDER BY day DESC, ai_tier;

SELECT '=== Q1 fingerprint ===' AS section;
SELECT MD5(GROUP_CONCAT(line ORDER BY d, ai_tier SEPARATOR '\n')) AS fingerprint FROM (
  SELECT g.d, g.ai_tier,
         CONCAT_WS('|', DATE_FORMAT(g.d, '%Y-%m-%d'), COALESCE(g.ai_tier, 'NULL'),
         g.tasks, g.done, g.dead, g.sum_dur, g.shares, g.views) AS line
  FROM (
    SELECT DATE(t.created_at)                                AS d,
           r.ai_tier                                         AS ai_tier,
           COUNT(*)                                          AS tasks,
           SUM(CASE WHEN t.status = 'DONE' THEN 1 ELSE 0 END) AS done,
           SUM(CASE WHEN t.status = 'DEAD' THEN 1 ELSE 0 END) AS dead,
           SUM(t.duration_sec)                               AS sum_dur,
           COALESCE(SUM(s.shares), 0)                        AS shares,
           COALESCE(SUM(s.views), 0)                         AS views
    FROM task t
    LEFT JOIN task_result r ON r.task_id = t.id
    LEFT JOIN (SELECT task_id, COUNT(*) AS shares, SUM(view_count) AS views
               FROM share_link WHERE revoked_at IS NULL GROUP BY task_id) s ON s.task_id = t.id
    WHERE t.deleted_at IS NULL
      AND t.created_at >= '2026-11-01 00:00:00'
      AND t.created_at <  '2026-12-01 00:00:00'
    GROUP BY DATE(t.created_at), r.ai_tier
  ) g
) q;

SELECT '=== Q2 display ===' AS section;
WITH ranked AS (
  SELECT t.id, t.user_id, t.status, t.created_at,
         ROW_NUMBER() OVER w AS rn,
         LAG(t.created_at) OVER w AS prev_created_at,
         COUNT(*) OVER (PARTITION BY t.user_id) AS user_total
  FROM task t
  WHERE t.deleted_at IS NULL
  WINDOW w AS (PARTITION BY t.user_id ORDER BY t.created_at DESC, t.id DESC)
)
SELECT user_id, id, status, rn, user_total,
       ROUND(TIMESTAMPDIFF(SECOND, created_at, prev_created_at) / 3600, 1) AS hours_since_prev
FROM ranked WHERE rn <= 5
ORDER BY user_id, rn;

SELECT '=== Q2 fingerprint ===' AS section;
WITH ranked AS (
  SELECT t.id, t.user_id, t.status,
         ROW_NUMBER() OVER w AS rn,
         TIMESTAMPDIFF(SECOND, t.created_at, LAG(t.created_at) OVER w) AS sec_since_prev
  FROM task t
  WHERE t.deleted_at IS NULL
  WINDOW w AS (PARTITION BY t.user_id ORDER BY t.created_at DESC, t.id DESC)
)
SELECT MD5(GROUP_CONCAT(line ORDER BY user_id, rn SEPARATOR '\n')) AS fingerprint FROM (
  SELECT user_id, rn,
         CONCAT_WS('|', user_id, id, status, rn,
         COALESCE(CAST(ROUND(sec_since_prev) AS SIGNED), 'NULL')) AS line
  FROM ranked WHERE rn <= 5
) q;

SELECT '=== Q3 display ===' AS section;
SELECT t.id, t.status, t.created_at, t.error_code,
       COALESCE((SELECT d.reason FROM dead_letter d
                 WHERE d.task_id = t.id ORDER BY d.id DESC LIMIT 1), NULL) AS error_message
FROM task t
WHERE t.user_id = 1 AND t.deleted_at IS NULL
ORDER BY t.id DESC
LIMIT 21;

SELECT '=== Q3 fingerprint ===' AS section;
SELECT MD5(GROUP_CONCAT(line ORDER BY id DESC SEPARATOR '\n')) AS fingerprint FROM (
  SELECT t.id, CONCAT_WS('|', t.id, t.status,
         COALESCE((SELECT d.reason FROM dead_letter d
                   WHERE d.task_id = t.id ORDER BY d.id DESC LIMIT 1), 'NULL')) AS line
  FROM task t
  WHERE t.user_id = 1 AND t.deleted_at IS NULL
  ORDER BY t.id DESC
  LIMIT 21
) q;

SELECT '=== Q3a EXPLAIN ANALYZE: 列表页 ===' AS section;
EXPLAIN ANALYZE
SELECT t.id, t.status, t.created_at, t.error_code,
       COALESCE((SELECT d.reason FROM dead_letter d
                 WHERE d.task_id = t.id ORDER BY d.id DESC LIMIT 1), NULL) AS error_message
FROM task t
WHERE t.user_id = 1 AND t.deleted_at IS NULL
ORDER BY t.id DESC
LIMIT 21;

SELECT '=== Q3d EXPLAIN ANALYZE: 死信子查询 ×5,000 ===' AS section;
EXPLAIN ANALYZE
SELECT d.task_id, (SELECT d2.reason FROM dead_letter d2
                   WHERE d2.task_id = d.task_id ORDER BY d2.id DESC LIMIT 1)
FROM (SELECT DISTINCT task_id FROM dead_letter LIMIT 5000) d;
