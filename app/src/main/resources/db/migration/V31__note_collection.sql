-- V31（P3a）：持久笔记集 note_collection + note_collection_item
--
-- 目的：用户把多条已完成（DONE）材料长期归成一个「笔记集」，Agent 页可直接按集合提问。
--   集合是**引用**，不是副本：只存 task_id 成员关系，标题/摘要/类型继续从 task/task_result 现读，
--   材料被软删或不再是 DONE 时集合里自然不再返回它（不复制正文、不写 task/task_result）。
--
-- 口径（写死，避免验收争议）：
--   - name 1..40 字符（应用层 trim 后校验 + 本表 CHECK 兜底）；description 可选，≤200 字符；
--   - 用户隔离：所有读/写 SQL 都带 user_id；deleted_at 非空 = 软删，列表/详情/Agent 解析都看不见；
--   - 成员唯一键 (collection_id, task_id)：重复添加在应用层跳过，DB 再兜底；
--   - 纯增量：只建两张新表 + 索引 + 注释，不改 V1–V30 的任何表/列/数据。

CREATE TABLE note_collection (
    id           BIGSERIAL   PRIMARY KEY,
    user_id      BIGINT      NOT NULL,
    name         TEXT        NOT NULL,
    description  TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at   TIMESTAMPTZ,
    CONSTRAINT ck_note_collection_name_len
        CHECK (char_length(name) BETWEEN 1 AND 40),
    CONSTRAINT ck_note_collection_description_len
        CHECK (description IS NULL OR char_length(description) <= 200)
);

-- 列表按「最近更新」倒序（加/删材料会更新 updated_at）；id 兜底同微秒排序。
CREATE INDEX ix_note_collection_user_updated
    ON note_collection (user_id, updated_at);

CREATE TABLE note_collection_item (
    id            BIGSERIAL   PRIMARY KEY,
    collection_id BIGINT      NOT NULL REFERENCES note_collection(id),
    task_id       BIGINT      NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_note_collection_item_pair
        UNIQUE (collection_id, task_id)
);

-- 详情/Agent 解析按「集合内最近加入」倒序；task_id 反查用于删除单个成员。
CREATE INDEX ix_note_collection_item_collection_created
    ON note_collection_item (collection_id, created_at);
CREATE INDEX ix_note_collection_item_task
    ON note_collection_item (task_id);

COMMENT ON TABLE note_collection IS
    'P3a 持久笔记集（用户隔离、软删）：把多条 DONE 材料长期归组；只存名称/描述，不复制材料正文';
COMMENT ON COLUMN note_collection.user_id IS
    '集合归属用户（app_user.id）；所有读/写 SQL 必须带该列做隔离';
COMMENT ON COLUMN note_collection.name IS
    '集合名 1..40 字符（应用层 trim 后校验，CHECK 兜底）';
COMMENT ON COLUMN note_collection.description IS
    '可选描述 ≤200 字符；NULL = 未填';
COMMENT ON COLUMN note_collection.deleted_at IS
    '软删时间：非空 = 用户已删除，列表/详情/Agent 解析都不返回；不物理删成员关系';
COMMENT ON TABLE note_collection_item IS
    'P3a 笔记集成员（只存 task_id 引用）：添加时校验 task 属于本人、DONE、未软删；读取时按当前状态再过滤';
COMMENT ON COLUMN note_collection_item.task_id IS
    '被归组的任务 id（task.id）；不建外键——材料软删后成员行保留，读取时由 JOIN 条件过滤';
COMMENT ON COLUMN note_collection_item.created_at IS
    '加入时间：详情与 Agent 集合提问取「最近加入的 5 条 DONE」时按它倒序';