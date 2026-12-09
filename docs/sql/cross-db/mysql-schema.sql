-- MySQL 8 端对照 schema：与 pg-schema.sql 逐列等价（类型按 MySQL 方言映射）。
-- 关键映射：TIMESTAMPTZ -> DATETIME(6)（数据本身是 UTC 墙钟时间）、JSONB -> JSON、
-- BOOLEAN -> TINYINT(1)、BIGSERIAL -> BIGINT AUTO_INCREMENT。
-- 注意：MySQL 8 **不支持部分索引（partial index）**，所以 PG 的
-- `ix_task_user_id_desc ... WHERE deleted_at IS NULL` 在这里没有等价物（见 docs/sql-cross-db.md）。
DROP TABLE IF EXISTS share_link, dead_letter, task_result, task;

CREATE TABLE task (
    id           BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id      BIGINT       NOT NULL DEFAULT 1,
    source_type  VARCHAR(16)  NOT NULL,
    source_uri   TEXT,
    content_hash VARCHAR(64)  NOT NULL,
    duration_sec INT,
    size_bytes   BIGINT,
    status       VARCHAR(16)  NOT NULL,
    attempts     INT          NOT NULL DEFAULT 0,
    error_code   VARCHAR(64)  NULL,
    created_at   DATETIME(6)  NOT NULL,
    updated_at   DATETIME(6)  NOT NULL,
    deleted_at   DATETIME(6)  NULL,
    labels       JSON         NOT NULL,
    favorite     TINYINT(1)   NOT NULL DEFAULT 0,
    KEY ix_task_created (created_at DESC),
    KEY ix_task_deleted (user_id, deleted_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE task_result (
    task_id     BIGINT NOT NULL PRIMARY KEY,
    transcript  MEDIUMTEXT,
    summary     TEXT,
    todos       JSON,
    keywords    JSON,
    speaker_map JSON,
    ai_tier     VARCHAR(16),
    template    VARCHAR(32),
    created_at  DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE dead_letter (
    id         BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    task_id    BIGINT NULL,
    reason     TEXT,
    payload    JSON,
    created_at DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE share_link (
    id             BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    task_id        BIGINT NOT NULL,
    user_id        BIGINT NOT NULL,
    token_hash     VARCHAR(64) NOT NULL,
    expires_at     DATETIME(6) NOT NULL,
    revoked_at     DATETIME(6) NULL,
    created_at     DATETIME(6) NOT NULL,
    view_count     INT NOT NULL DEFAULT 0,
    last_viewed_at DATETIME(6) NULL,
    KEY ix_share_link_task (task_id),
    KEY ix_share_link_user_task (user_id, task_id, created_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
