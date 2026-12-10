-- ============================================================================
-- V25（P4-C1）：邀请制注册——邀请码表
--
-- 口径（任务卡 P4-C1 / Q1 冻结：邀请制注册）：
--   - 管理员生成邀请码（POST /api/v1/admin/invites），新用户注册时必须凭码；
--   - 码的使用是**事务内条件自增**（used_count < max_uses 且未撤销且未过期），
--     0 行即按原因拒绝，绝不做「先查后更」的竞态写法；
--   - 注册成功后把使用的码写进 app_user.invite_code（V22 已加列，不改类型/不回填）；
--   - 存量账号（管理员 id=1）不迁移 owner：invite_code 保持 NULL，plan 保持 V22 的 'free'；
--   - 码明文落库存量查询（管理员列表可反复查看/复制），但**绝不写日志**（应用层纪律）。
--
-- 纯增量：只建一张新表 + 索引，不改任何既有表/列，不回填历史数据。
-- ============================================================================

CREATE TABLE invite_code (
    id          BIGSERIAL   PRIMARY KEY,
    -- 码本体：SecureRandom 生成、URL 安全字符；UNIQUE 是并发下的最终闸门（撞码重试）
    code        TEXT        NOT NULL UNIQUE,
    -- 生成者（app_user.id）。管理员座位固定为 1；不加外键，避免删号路径被邀请码历史拖住
    created_by  BIGINT      NOT NULL,
    max_uses    INT         NOT NULL DEFAULT 1 CHECK (max_uses >= 1),
    used_count  INT         NOT NULL DEFAULT 0 CHECK (used_count >= 0),
    -- 过期时间：NULL = 永不过期；使用条件里 (expires_at IS NULL OR expires_at > now())
    expires_at  TIMESTAMPTZ,
    -- 撤销时间：非空 = 已撤销（幂等撤销只写第一次 now()）；撤销后即使未用尽也不可用
    revoked_at  TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- 码查询索引（按 code 精确查找是注册/撤销的主路径）。UNIQUE 约束已隐含唯一索引，
-- 这里按任务卡口径显式声明一条同名业务索引，便于后续 EXPLAIN 与迁移阅读。
CREATE INDEX ix_invite_code_code ON invite_code (code);

COMMENT ON TABLE  invite_code              IS '邀请制注册的邀请码（P4-C1）：事务内条件自增消费，撤销/过期/用尽即不可用';
COMMENT ON COLUMN invite_code.code         IS '邀请码本体（SecureRandom、URL 安全）；UNIQUE 兜底并发撞码，禁止写日志';
COMMENT ON COLUMN invite_code.created_by   IS '生成者 app_user.id（管理员座位 = 1）；不加外键，删号不影响历史码';
COMMENT ON COLUMN invite_code.max_uses     IS '最大可用次数（>=1，默认 1）';
COMMENT ON COLUMN invite_code.used_count   IS '已成功使用次数（事务内条件自增，不超 max_uses）';
COMMENT ON COLUMN invite_code.expires_at   IS '过期时间；NULL=永不过期';
COMMENT ON COLUMN invite_code.revoked_at   IS '撤销时间；非空=已撤销（幂等撤销保留首次时间）';
