-- V21（P1-C2）：任务级计量 usage_record
--
-- 目的：把每次任务实际消耗的 ASR 音频秒数 / LLM token 按「当时单价快照」落成可对账的行。
--   * provider/model 原样取自 model_catalog（P1-C1 的 V20），单价也取自该表——
--     不在 Java 里硬编码价格；价格后续调整不影响历史行（快照语义）。
--   * amount_cny 只是「重算结果的冗余列」，判据脚本会用 units_* × unit_price_* 复算，
--     误差必须 < 1e-6；写入口径见 app/src/main/java/com/meetingnotes/usage/Pricing.java。
--   * funded_by：P1 阶段一律 platform（BYOK 在 P4 接，user 值先占位）。
--
-- 为什么**不**加 task 外键：
--   1) task 有软删（task.deleted_at）；历史任务被回收/清空后，对账仍必须保留计量行；
--   2) 计量是财务/成本基线，不应随业务行级联删除（ON DELETE CASCADE 会直接丢账）；
--   3) 历史库/归档库可能只保留 usage_record 做长期对账。
--   因此 task_id 只建普通索引，由应用保证写入时任务存在。

CREATE TABLE usage_record (
    id             BIGSERIAL   PRIMARY KEY,
    task_id        BIGINT      NOT NULL,
    user_id        BIGINT      NOT NULL,
    provider       TEXT        NOT NULL,
    model          TEXT        NOT NULL,
    kind           TEXT        NOT NULL,
    units_in       NUMERIC     NOT NULL,
    units_out      NUMERIC     NOT NULL DEFAULT 0,
    unit_price_in  NUMERIC     NOT NULL,
    unit_price_out NUMERIC     NOT NULL DEFAULT 0,
    amount_cny     NUMERIC     NOT NULL,
    funded_by      TEXT        NOT NULL,
    estimated      BOOLEAN     NOT NULL DEFAULT FALSE,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_usage_record_kind
        CHECK (kind IN ('asr', 'llm', 'embed')),
    CONSTRAINT ck_usage_record_funded_by
        CHECK (funded_by IN ('platform', 'user'))
);

-- 对账/按任务查询用；不唯一：允许一次任务多次 LLM 调用各记一行（P1 允许合并，也允许逐次）。
CREATE INDEX ix_usage_record_task_id ON usage_record (task_id);

COMMENT ON TABLE usage_record IS
    '任务级计量（ASR 秒 / LLM token），单价为写入时 model_catalog 快照；故意不建 task 外键以保留软删/历史任务的账';
COMMENT ON COLUMN usage_record.units_in IS
    'ASR=音频秒数；LLM=prompt tokens；embed=输入字符/token（P3 使用）';
COMMENT ON COLUMN usage_record.units_out IS
    'LLM=completion tokens；ASR/embed 为 0';
COMMENT ON COLUMN usage_record.unit_price_in IS
    'ASR=元/秒（price_per_audio_hour/3600）；LLM=元/token（price_in_per_m/1e6）';
COMMENT ON COLUMN usage_record.unit_price_out IS
    'LLM=元/token（price_out_per_m/1e6）；ASR 为 0';
COMMENT ON COLUMN usage_record.estimated IS
    'true=usage 非真实返回值（401/超时/EXTRACTIVE 兜底等），units 按字符估算';