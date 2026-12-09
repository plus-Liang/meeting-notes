-- V20（P1-C1）：模型注册表 model_catalog + 场景模板 scene_template
--
-- 目的：把「用哪个模型 / 什么价 / 能不能用」从配置/代码里挪进库，供后续选型与计费读取；
--       场景模板给出各场景的 output_schema 版本，便于按 scene+version 灰度。
-- 只建两张新表 + 恰好 4+4 行种子，不改 V1–V19 的任何表结构与数据。
--
-- 约定：
--   * 价格单位——ASR 为「元 / 音频小时」，LLM 为「元 / 百万 token」；currency 默认 CNY。
--   * 单价是否必填由 kind 决定，用 CHECK 强制：asr 必须有 price_per_audio_hour；
--     llm 必须有 price_in_per_m 与 price_out_per_m（两者缺一即违约）。
--   * capabilities 只放展示/筛选用的标签，不参与计费判断。

CREATE TABLE model_catalog (
    id                   BIGSERIAL PRIMARY KEY,
    provider             TEXT        NOT NULL,
    model                TEXT        NOT NULL,
    kind                 TEXT        NOT NULL,
    price_per_audio_hour NUMERIC,
    price_in_per_m       NUMERIC,
    price_out_per_m      NUMERIC,
    currency             TEXT        NOT NULL DEFAULT 'CNY',
    capabilities         JSONB       NOT NULL DEFAULT '{}'::jsonb,
    enabled              BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_model_catalog_kind
        CHECK (kind IN ('asr', 'llm', 'embed')),
    CONSTRAINT ck_model_catalog_asr_price
        CHECK (kind <> 'asr' OR price_per_audio_hour IS NOT NULL),
    CONSTRAINT ck_model_catalog_llm_price
        CHECK (kind <> 'llm' OR (price_in_per_m IS NOT NULL AND price_out_per_m IS NOT NULL)),
    CONSTRAINT uk_model_catalog_provider_model_kind
        UNIQUE (provider, model, kind)
);

-- 种子 4 行：本地 ASR 一条（0.01 元/音频小时，估算价、离线）、云端 ASR 一条、两档 LLM。
INSERT INTO model_catalog
    (provider, model, kind, price_per_audio_hour, price_in_per_m, price_out_per_m, capabilities)
VALUES
    ('local', 'faster-whisper-small', 'asr', 0.01, NULL, NULL,
     '{"language": "zh", "languages": ["zh", "en"], "offline": true, "estimate": true}'::jsonb),
    ('deepseek', 'asr', 'asr', 0.83, NULL, NULL,
     '{"language": "zh", "languages": ["zh", "en"], "offline": false, "estimate": true}'::jsonb),
    ('deepseek', 'deepseek-flash', 'llm', NULL, 0.3, 1.2,
     '{"language": "zh", "languages": ["zh", "en"], "offline": false}'::jsonb),
    ('deepseek', 'deepseek-v4-pro', 'llm', NULL, 1.32, 3.96,
     '{"language": "zh", "languages": ["zh", "en"], "offline": false}'::jsonb);

CREATE TABLE scene_template (
    scene         TEXT        NOT NULL,
    version       INT         NOT NULL,
    output_schema JSONB       NOT NULL,
    enabled       BOOLEAN     NOT NULL DEFAULT TRUE,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT pk_scene_template PRIMARY KEY (scene, version),
    CONSTRAINT ck_scene_template_scene
        CHECK (scene IN ('meeting', 'course', 'shortvideo', 'generic', 'interview')),
    CONSTRAINT ck_scene_template_version
        CHECK (version >= 1)
);

-- 种子 4 行：四个已启用场景，version=1。
-- output_schema 统一为 JSON Schema 对象形态（type/properties/required，array 字段带 items）。
-- 语义按已冻结决策：D-268（短视频只做「理解」，不做制作）、D-269（自测题默认不出）、
-- 需求确认单 §2（通用兜底 = 摘要 + 要点 + 待办）。v1 默认模板不含任何评分/取舍类判断字段。
INSERT INTO scene_template (scene, version, output_schema, enabled)
VALUES
    ('meeting', 1,
     '{
        "type": "object",
        "properties": {
          "background": {"type": "array", "items": {"type": "string"}},
          "decisions":  {"type": "array", "items": {"type": "string"}},
          "todos":      {"type": "array", "items": {"type": "string"}},
          "risks":      {"type": "array", "items": {"type": "string"}}
        },
        "required": ["background", "decisions", "todos", "risks"]
      }'::jsonb, TRUE),
    ('course', 1,
     '{
        "type": "object",
        "properties": {
          "outline":     {"type": "array", "items": {"type": "string"}},
          "keypoints":   {"type": "array", "items": {"type": "string"}},
          "definitions": {"type": "array", "items": {"type": "string"}},
          "examples":    {"type": "array", "items": {"type": "string"}},
          "glossary":    {"type": "array", "items": {"type": "string"}}
        },
        "required": ["outline", "keypoints", "definitions", "examples", "glossary"]
      }'::jsonb, TRUE),
    ('shortvideo', 1,
     '{
        "type": "object",
        "properties": {
          "core_viewpoints":   {"type": "array", "items": {"type": "string"}},
          "arguments":         {"type": "array", "items": {"type": "string"}},
          "actions":           {"type": "array", "items": {"type": "string"}},
          "one_line_summary":  {"type": "string"}
        },
        "required": ["core_viewpoints", "arguments", "actions", "one_line_summary"]
      }'::jsonb, TRUE),
    ('generic', 1,
     '{
        "type": "object",
        "properties": {
          "summary":  {"type": "string"},
          "keypoints": {"type": "array", "items": {"type": "string"}},
          "todos":    {"type": "array", "items": {"type": "string"}}
        },
        "required": ["summary", "keypoints", "todos"]
      }'::jsonb, TRUE);
