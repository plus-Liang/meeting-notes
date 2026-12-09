-- MySQL 8 端数据加载（同一份 CSV，容器内路径 /tmp/*.csv）
-- 空串 -> NULL：MySQL 的 LOAD DATA 不会把空串自动变 NULL，必须显式 NULLIF。
SET SESSION sql_mode = 'STRICT_ALL_TABLES';
SET FOREIGN_KEY_CHECKS = 0;
TRUNCATE TABLE share_link;
TRUNCATE TABLE dead_letter;
TRUNCATE TABLE task_result;
TRUNCATE TABLE task;

LOAD DATA LOCAL INFILE '/tmp/task.csv'
INTO TABLE task
FIELDS TERMINATED BY ',' OPTIONALLY ENCLOSED BY '"'
LINES TERMINATED BY '\n'
(id, user_id, source_type, source_uri, content_hash, duration_sec, size_bytes,
 status, attempts, @error_code, created_at, updated_at, @deleted_at, labels, favorite)
SET error_code = NULLIF(@error_code, ''), deleted_at = NULLIF(@deleted_at, '');

LOAD DATA LOCAL INFILE '/tmp/task_result.csv'
INTO TABLE task_result
FIELDS TERMINATED BY ',' OPTIONALLY ENCLOSED BY '"'
LINES TERMINATED BY '\n'
(task_id, transcript, summary, todos, keywords, speaker_map, ai_tier, template, created_at);

LOAD DATA LOCAL INFILE '/tmp/dead_letter.csv'
INTO TABLE dead_letter
FIELDS TERMINATED BY ',' OPTIONALLY ENCLOSED BY '"'
LINES TERMINATED BY '\n'
(id, task_id, reason, payload, created_at);

LOAD DATA LOCAL INFILE '/tmp/share_link.csv'
INTO TABLE share_link
FIELDS TERMINATED BY ',' OPTIONALLY ENCLOSED BY '"'
LINES TERMINATED BY '\n'
(id, task_id, user_id, token_hash, expires_at, @revoked_at, created_at, view_count, @last_viewed_at)
SET revoked_at = NULLIF(@revoked_at, ''), last_viewed_at = NULLIF(@last_viewed_at, '');

ANALYZE TABLE task, task_result, dead_letter, share_link;

SELECT 'task' AS t, COUNT(*) AS n FROM task
UNION ALL SELECT 'task_result', COUNT(*) FROM task_result
UNION ALL SELECT 'dead_letter', COUNT(*) FROM dead_letter
UNION ALL SELECT 'share_link', COUNT(*) FROM share_link;
