-- V30（P2b）：「汇总卡」持久化表 agent_summary_card
--
-- 目的：把一条**已完成**的 Agent 回答（单材料 3 goal / 多选提问）另存为一张可回看的汇总卡。
--   它是一份独立快照，**不是笔记正文**：不写 task / task_result，不自动写回待办，
--   候选行动项的 confirmation 仍是 pending（应用层写死）。
--
-- 口径（写死，避免验收争议）：
--   - 只存白名单：summary / action_items / sources / notes（+ 服务端生成的 content_md）；
--     reason / debug / transcript / stats / message / error_code 等一律不落库（应用层丢弃）；
--   - 用户隔离：所有读写 SQL 都带 user_id；deleted_at 非空 = 软删，列表与详情都看不见；
--   - title：1..80 字符（应用层校验 + 本表 CHECK 兜底）；空标题由服务端取 summary 前 24 字生成；
--   - 不建 task 外键、不存 session_id 列：A 不拥有 B 的会话，快照只保留来源材料 id（在 sources 里）；
--   - 纯增量：只建一张新表 + 索引，不改 V1–V29 的任何表/列/数据，不回填。
CREATE TABLE agent_summary_card (
    id           BIGSERIAL   PRIMARY KEY,
    user_id      BIGINT      NOT NULL,
    title        TEXT        NOT NULL,
    summary      TEXT        NOT NULL,
    action_items JSONB       NOT NULL,
    sources      JSONB       NOT NULL,
    notes        JSONB       NOT NULL,
    content_md   TEXT        NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    deleted_at   TIMESTAMPTZ,
    CONSTRAINT ck_agent_summary_card_title_len
        CHECK (char_length(title) BETWEEN 1 AND 80)
);

-- 列表只查「本人 + 未软删」，按创建时间倒序（同毫秒时用 id 兜底，见应用层 SQL）。
-- 说明：不建部分索引（WHERE deleted_at IS NULL）——H2 不支持，且软删行占比很小，
-- 普通联合索引足够；不为了微优化牺牲「迁移能在单测里真实执行」。
CREATE INDEX ix_agent_summary_card_user_created
    ON agent_summary_card (user_id, created_at);

COMMENT ON TABLE agent_summary_card IS
    'P2b 汇总卡快照（用户隔离、软删）：只存 summary/action_items/sources/notes 白名单 + 服务端生成的 content_md；不写 task/task_result，不自动写回待办';
COMMENT ON COLUMN agent_summary_card.user_id IS
    '卡归属用户（app_user.id）；所有读写 SQL 必须带该列做隔离';
COMMENT ON COLUMN agent_summary_card.title IS
    '卡标题 1..80 字符；用户留空时由服务端取 summary 前 24 字生成（应用层），CHECK 兜底防脏数据';
COMMENT ON COLUMN agent_summary_card.summary IS
    '回答结论/摘要快照（白名单字段，来自 A 白名单重建后的 artifact.summary）';
COMMENT ON COLUMN agent_summary_card.action_items IS
    '候选行动项快照（JSONB 数组，白名单字段；confirmation 恒为 pending，仅人工确认后才可能进待办）';
COMMENT ON COLUMN agent_summary_card.sources IS
    '来源快照（JSONB 数组：task_id/turn/quote；只保留白名单字段）';
COMMENT ON COLUMN agent_summary_card.notes IS
    '备注快照（JSONB 字符串数组，白名单字段）';
COMMENT ON COLUMN agent_summary_card.content_md IS
    '服务端由白名单字段确定性生成的 Markdown（供后续复制/导出复用；不由前端提供）';
COMMENT ON COLUMN agent_summary_card.deleted_at IS
    '软删时间：非空 = 用户已删除，列表/详情均不返回；不物理删除历史快照';