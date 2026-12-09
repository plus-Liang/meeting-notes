-- PostgreSQL 端对照 schema：只建与 3 条查询相关的 4 张表 + 现有索引（与 V1..V18 一致）。
-- 用于与 MySQL 8 端在同一份合成数据上做「同数量级、同查询形状」对照。
DROP TABLE IF EXISTS share_link, dead_letter, task_result, task CASCADE;

CREATE TABLE task (
    id             BIGSERIAL PRIMARY KEY,
    user_id        BIGINT       NOT NULL DEFAULT 1,
    source_type    VARCHAR(16)  NOT NULL,
    source_uri     TEXT,
    content_hash   VARCHAR(64)  NOT NULL,
    duration_sec   INT,
    size_bytes     BIGINT,
    status         VARCHAR(16)  NOT NULL,
    attempts       INT          NOT NULL DEFAULT 0,
    error_code     VARCHAR(64),
    created_at     TIMESTAMPTZ  NOT NULL,
    updated_at     TIMESTAMPTZ  NOT NULL,
    deleted_at     TIMESTAMPTZ,
    labels         JSONB        NOT NULL DEFAULT '[]'::jsonb,
    favorite       BOOLEAN      NOT NULL DEFAULT false
);
CREATE INDEX ix_task_created ON task (created_at DESC);
CREATE INDEX ix_task_deleted ON task (user_id, deleted_at);

CREATE TABLE task_result (
    task_id    BIGINT PRIMARY KEY,
    transcript TEXT,
    summary    TEXT,
    todos      JSONB,
    keywords   JSONB,
    speaker_map JSONB,
    ai_tier    VARCHAR(16),
    template   VARCHAR(32),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE dead_letter (
    id         BIGSERIAL PRIMARY KEY,
    task_id    BIGINT,
    reason     TEXT,
    payload    JSONB,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE share_link (
    id             BIGSERIAL PRIMARY KEY,
    task_id        BIGINT       NOT NULL,
    user_id        BIGINT       NOT NULL,
    token_hash     VARCHAR(64)  NOT NULL,
    expires_at     TIMESTAMPTZ  NOT NULL,
    revoked_at     TIMESTAMPTZ,
    created_at     TIMESTAMPTZ  NOT NULL,
    view_count     INT          NOT NULL DEFAULT 0,
    last_viewed_at TIMESTAMPTZ
);
CREATE INDEX ix_share_link_task ON share_link (task_id);
CREATE INDEX ix_share_link_user_task ON share_link (user_id, task_id, created_at DESC);
