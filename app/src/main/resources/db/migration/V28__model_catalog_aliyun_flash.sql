-- V28（P6 临时模型接入）：阿里云 token-plan OpenAI 兼容端点上的 deepseek-v4.1-flash
-- 说明：价格按 deepseek-flash 同档暂估（0.3 / 1.2 元/百万 token），token-plan 实际为预付费套餐；
--       真实单价确认后单独迁移修正，不影响模型可用性。capabilities.estimate=true 标记为估算价。
INSERT INTO model_catalog
    (provider, model, kind, price_in_per_m, price_out_per_m, capabilities)
VALUES
    ('aliyun', 'deepseek-v4.1-flash', 'llm', 0.3, 1.2,
     '{"language": "zh", "languages": ["zh", "en"], "offline": false, "estimate": true}'::jsonb)
ON CONFLICT (provider, model, kind) DO NOTHING;