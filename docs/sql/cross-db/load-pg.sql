-- PostgreSQL 端数据加载（同一份 CSV，服务端路径 /tmp/*.csv，由 run-crossdb.ps1 拷入容器）
-- 空串 -> NULL：deleted_at / error_code / revoked_at / last_viewed_at
\set ON_ERROR_STOP on
TRUNCATE share_link, dead_letter, task_result, task RESTART IDENTITY CASCADE;

COPY task (id, user_id, source_type, source_uri, content_hash, duration_sec, size_bytes,
           status, attempts, error_code, created_at, updated_at, deleted_at, labels, favorite)
  FROM '/tmp/task.csv' WITH (FORMAT csv, NULL '');

COPY task_result (task_id, transcript, summary, todos, keywords, speaker_map, ai_tier, template, created_at)
  FROM '/tmp/task_result.csv' WITH (FORMAT csv, NULL '');

COPY dead_letter (id, task_id, reason, payload, created_at)
  FROM '/tmp/dead_letter.csv' WITH (FORMAT csv, NULL '');

COPY share_link (id, task_id, user_id, token_hash, expires_at, revoked_at, created_at, view_count, last_viewed_at)
  FROM '/tmp/share_link.csv' WITH (FORMAT csv, NULL '');

SELECT setval('task_id_seq', (SELECT max(id) FROM task));
SELECT setval('dead_letter_id_seq', (SELECT max(id) FROM dead_letter));
SELECT setval('share_link_id_seq', (SELECT max(id) FROM share_link));

ANALYZE task; ANALYZE task_result; ANALYZE dead_letter; ANALYZE share_link;

SELECT 'task' AS t, count(*) FROM task
UNION ALL SELECT 'task_result', count(*) FROM task_result
UNION ALL SELECT 'dead_letter', count(*) FROM dead_letter
UNION ALL SELECT 'share_link', count(*) FROM share_link;
