-- P2 复现用：在隔离库里造与产品同构的合成数据（不动 meetingnotes 库）。
-- 用法（仓根，PowerShell）：
--   docker exec -i meeting-notes-postgres-1 psql -U mn -d perf_lab -f - < docs/sql/perf-lab-seed.sql
-- 规模：task 50,000 行 / dead_letter 10,000 / share_link 20,000 / task_result 50,000，
--       其中 user_id=1 占 45,000（自托管单用户形态），其余 19 个账号分 5,000。

\timing off
BEGIN;

TRUNCATE task_result, dead_letter, share_link, task RESTART IDENTITY CASCADE;

-- 1) task：45k 归 user 1，5k 分给 user 2..20；状态按真实分布；deleted_at 5%
INSERT INTO task (user_id, source_type, source_uri, content_hash, duration_sec, size_bytes,
                  status, attempts, error_code, created_at, updated_at, deleted_at)
SELECT
  1,
  (ARRAY['UPLOAD','FETCH','PASTE','RECORD'])[1 + (g % 4)],
  'https://example.com/lecture/' || g,
  'perfhash-' || g,
  600 + (g % 3600),
  1024::bigint * (100 + (g % 900)),
  (ARRAY['DONE','DONE','DONE','DONE','DEAD','RUNNING','PENDING','RETRYING'])[1 + (g % 8)],
  (g % 3),
  CASE WHEN (g % 8) = 4 THEN 'ASR_TIMEOUT' ELSE NULL END,
  now() - ((g % 180) || ' days')::interval - ((g % 86400) || ' seconds')::interval,
  now() - ((g % 180) || ' days')::interval,
  CASE WHEN (g % 20) = 0 THEN now() - ((g % 7) || ' days')::interval ELSE NULL END
FROM generate_series(1, 45000) AS g;

INSERT INTO task (user_id, source_type, source_uri, content_hash, duration_sec, size_bytes,
                  status, attempts, created_at, updated_at)
SELECT
  2 + (g % 19),
  'UPLOAD',
  'https://example.com/other/' || g,
  'perfhash-other-' || g,
  300 + (g % 600),
  1024::bigint * (10 + (g % 90)),
  (ARRAY['DONE','DEAD','PENDING'])[1 + (g % 3)],
  0,
  now() - ((g % 90) || ' days')::interval,
  now()
FROM generate_series(1, 5000) AS g;

-- 2) task_result：每个 task 一行（transcript 约 200 字，够压 index/IO 但不吹体积）
INSERT INTO task_result (task_id, transcript, summary, todos, keywords, speaker_map, ai_tier, template)
SELECT id,
       repeat('这是一段用于性能对比的合成转写文本，不含真实数据。', 8),
       '合成摘要：用于 EXPLAIN 对比，不承载业务含义。',
       '[{"text":"待办 A","owner":"甲"},{"text":"待办 B","owner":"乙"}]'::jsonb,
       '["合成","性能","EXPLAIN"]'::jsonb,
       '{}'::jsonb,
       (ARRAY['CLOUD','LOCAL','EXTRACTIVE'])[1 + (id % 3)],
       (ARRAY['meeting','course','interview','podcast','shortvideo'])[1 + (id % 5)]
FROM task;

-- 3) dead_letter：10k 条，挂在 id 取模的 task 上（真实场景：失败重试落死信）
INSERT INTO dead_letter (task_id, reason, payload, created_at)
SELECT 1 + (g % 45000),
       '合成失败原因 #' || g,
       jsonb_build_object('attempt', g % 4, 'stage', 'asr'),
       now() - ((g % 30) || ' days')::interval
FROM generate_series(1, 10000) AS g;

-- 4) share_link：20k 条（见 docs/sql/q1-daily-aggregate.sql 的 LEFT JOIN 聚合）
INSERT INTO share_link (task_id, token_hash, user_id, expires_at, revoked_at, created_at, view_count, last_viewed_at)
SELECT 1 + (g % 45000),
       md5('token-' || g),
       1,
       now() + ((g % 30) || ' days')::interval,
       CASE WHEN (g % 10) = 0 THEN now() - ((g % 5) || ' days')::interval ELSE NULL END,
       now() - ((g % 180) || ' days')::interval,
       g % 50,
       now() - ((g % 20) || ' days')::interval
FROM generate_series(1, 20000) AS g;

COMMIT;

ANALYZE task;
ANALYZE task_result;
ANALYZE dead_letter;
ANALYZE share_link;

SELECT 'task' AS t, count(*) FROM task
UNION ALL SELECT 'task_result', count(*) FROM task_result
UNION ALL SELECT 'dead_letter', count(*) FROM dead_letter
UNION ALL SELECT 'share_link', count(*) FROM share_link;
