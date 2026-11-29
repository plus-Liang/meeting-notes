-- V17（T4.113）：分享链接生命周期——访问计数 / 最近访问 / 用户维度列表索引。
-- 只加列/加索引，不改已有列类型、不删列（老数据原样可读：存量行 view_count=0、last_viewed_at=NULL）。
-- 不做访问者 IP/UA（卡面禁止项 8）——隐私面只记次数与最近时间。
ALTER TABLE share_link ADD COLUMN view_count INTEGER NOT NULL DEFAULT 0;
ALTER TABLE share_link ADD COLUMN last_viewed_at TIMESTAMPTZ;
CREATE INDEX ix_share_link_user_task ON share_link (user_id, task_id, created_at DESC);
