-- ============================================================================
-- V22（P1-C3）：用户 Key / 套餐 / 任务级模型与场景列
--
-- 三块一次到位，纯增量：只加表 / 列 / 约束与注释，不改已有列类型、不回填历史数据。
--   1) user_model_key  用户自带 Key（BYOK）：只存密文 + 掩码，明文永不落库
--   2) app_user        加 plan（套餐）/ invite_code（邀请码关系）/ budget_cny（预算上限）
--   3) task            加 scene（场景）/ scene_confidence / asr_model / llm_model /
--                      model_selection_snapshot（本次任务实际选型的快照）
--
-- 历史数据口径（写死，避免验收争议）：
--   - task.scene 一律 NULL = 「未知场景」，**不回填** 184 条存量任务：
--     强行标成 meeting 会伪造场景分布，进评测口径就错。前端兜底显示「通用」。
--   - app_user.plan 走 DEFAULT 'free'：存量账号全部落到 free，语义即「平台额度」。
--   - 不加任何索引：P1 只在写入路径使用这些列，还没有按 scene / plan / invite_code
--     的查询模式；等 P2/P3 出现真实慢查询再按需补（口径同 V19）。
-- ============================================================================

-- ---------------------------------------------------------------------------
-- 1) user_model_key：用户自带模型 Key
--    key_cipher 存应用层加密后的密文（AES-GCM 等，加密密钥在环境变量/KMS，不进库）；
--    key_mask 只存回显掩码（形如 sk-****abcd），接口永远只回 mask，不回 cipher。
--    故意**不加** app_user 外键：用户注销时由应用层在同一事务里删 Key 行，
--    避免删除 / 注销路径因外键检查去锁 app_user；自托管单库，一致性由应用层保证。
-- ---------------------------------------------------------------------------
CREATE TABLE user_model_key (
    id          BIGSERIAL   PRIMARY KEY,
    user_id     BIGINT      NOT NULL,
    provider    TEXT        NOT NULL,
    key_cipher  TEXT        NOT NULL,
    key_mask    TEXT        NOT NULL,
    status      TEXT        NOT NULL DEFAULT 'unverified',
    verified_at TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_user_model_key_status
        CHECK (status IN ('unverified', 'active', 'invalid')),
    -- 一个用户同一 provider 只留一条 Key（换 Key = 覆盖更新，不留历史避免密文堆积）
    CONSTRAINT ux_user_model_key_user_provider UNIQUE (user_id, provider)
);

COMMENT ON TABLE user_model_key IS '用户自带模型 Key（BYOK）：仅存密文与掩码，明文不落库；注销由应用层清理';
COMMENT ON COLUMN user_model_key.key_cipher IS '应用层加密后的密文（禁止明文）；加密密钥在环境变量/KMS，不入库';
COMMENT ON COLUMN user_model_key.key_mask IS '仅用于回显的掩码（如 sk-****abcd）；接口不回 cipher';
COMMENT ON COLUMN user_model_key.status IS 'unverified=刚录入未校验 / active=校验可用 / invalid=校验失败或已吊销';
COMMENT ON COLUMN user_model_key.verified_at IS '最近一次校验通过的时间；NULL=从未校验通过';

-- ---------------------------------------------------------------------------
-- 2) app_user：套餐 / 邀请码关系 / 预算上限
--    plan：free=平台额度（默认，存量账号全落这里）/ byok=自带 Key / subscription=订阅
--    invite_code：邀请码关系（谁邀请的 / 我发出的，语义由 P3 邀请功能定），可空
--    budget_cny：CNY 预算上限，NULL=不限；NUMERIC(12,2) 精确到分（金额禁用浮点）
-- ---------------------------------------------------------------------------
ALTER TABLE app_user ADD COLUMN plan TEXT NOT NULL DEFAULT 'free';
ALTER TABLE app_user ADD CONSTRAINT ck_app_user_plan
    CHECK (plan IN ('free', 'byok', 'subscription'));
ALTER TABLE app_user ADD COLUMN invite_code TEXT;
ALTER TABLE app_user ADD COLUMN budget_cny NUMERIC(12,2);
-- 预算为负没有业务含义；NULL 仍表示「不限」，不受此约束影响
ALTER TABLE app_user ADD CONSTRAINT ck_app_user_budget_cny_nonneg
    CHECK (budget_cny IS NULL OR budget_cny >= 0);

COMMENT ON COLUMN app_user.plan IS '套餐：free=平台额度（默认）/ byok=自带 Key / subscription=订阅';
COMMENT ON COLUMN app_user.invite_code IS '邀请码关系（可空）；唯一性/归属语义留待 P3 邀请功能确定，暂不建索引';
COMMENT ON COLUMN app_user.budget_cny IS 'CNY 预算上限，NULL=不限；NUMERIC(12,2) 精确到分';

-- ---------------------------------------------------------------------------
-- 3) task：任务级场景 + 本次实际使用的模型（含选型快照）
--    scene：NULL=未知场景（存量 184 条一律 NULL，不回填；前端兜底显示「通用」）
--    scene_confidence：0–1 的分类置信度，NULL=无置信度（人工指定或未分类）
--    asr_model / llm_model：实际选型的落点，重跑时据此复现同一模型；故意不加
--    外键到 model_catalog——模型下架后历史任务仍要可读、可复现，不能因目录行
--    删改而级联失败。
--    model_selection_snapshot：选型当时的完整依据（catalog 版本/单价/候选集），
--    用 JSONB 而非拆多列，P2 调口径时不必再改表结构。
-- ---------------------------------------------------------------------------
ALTER TABLE task ADD COLUMN scene TEXT;
ALTER TABLE task ADD COLUMN scene_confidence NUMERIC(4,3);
ALTER TABLE task ADD COLUMN asr_model TEXT;
ALTER TABLE task ADD COLUMN llm_model TEXT;
ALTER TABLE task ADD COLUMN model_selection_snapshot JSONB;

ALTER TABLE task ADD CONSTRAINT ck_task_scene_confidence_range
    CHECK (scene_confidence IS NULL OR (scene_confidence >= 0 AND scene_confidence <= 1));

COMMENT ON COLUMN task.scene IS '场景（meeting 等）；NULL=未知场景——存量任务不回填，前端兜底显示「通用」';
COMMENT ON COLUMN task.scene_confidence IS '场景分类置信度 0–1；NULL=无置信度（人工指定或未分类）';
COMMENT ON COLUMN task.asr_model IS '本任务实际使用的 ASR 模型标识（对应 model_catalog.model_id）';
COMMENT ON COLUMN task.llm_model IS '本任务实际使用的 LLM 模型标识（对应 model_catalog.model_id）';
COMMENT ON COLUMN task.model_selection_snapshot IS '任务创建时的选型快照（JSONB）：catalog 版本/单价/候选集，重跑按快照复现';