-- carpet schema V1：P0 需要的四张表（见 docs/PLAN.md §5）
-- 由 store/migration/SchemaMigrator 执行；每个语句以分号结尾。

CREATE TABLE provider (
  id            TEXT PRIMARY KEY,            -- 短标识，如 xf；模型 ID 形如 xf/gpt-4o
  name          TEXT NOT NULL,
  preset        TEXT,                        -- 预设标识（决定默认 base_url / 协议），P0 可空
  base_url      TEXT NOT NULL,               -- 如 https://api.example.com/v1
  protocol      TEXT NOT NULL DEFAULT 'openai-chat',
  extra_headers TEXT,                        -- JSON 对象，个别中转站需要额外的头
  error_remap   TEXT,                        -- JSON，错误码重映射（PLAN §4.10）
  enabled       INTEGER NOT NULL DEFAULT 1,
  created_at    INTEGER NOT NULL,
  updated_at    INTEGER NOT NULL
);

CREATE TABLE provider_key (
  id              TEXT PRIMARY KEY,
  provider_id     TEXT NOT NULL REFERENCES provider(id) ON DELETE CASCADE,
  name            TEXT,
  secret_cipher   BLOB NOT NULL,             -- AES-GCM 密文（IV || ciphertext），永不存明文
  hint            TEXT NOT NULL,             -- 仅展示：sk-****1234
  fingerprint     TEXT NOT NULL UNIQUE,      -- 明文的 SHA-256，用于去重
  weight          INTEGER NOT NULL DEFAULT 1,
  priority        INTEGER NOT NULL DEFAULT 0, -- 数值小的先用
  health          TEXT NOT NULL DEFAULT 'HEALTHY',  -- HEALTHY / DEGRADED / DISABLED / HALF_OPEN
  fail_streak     INTEGER NOT NULL DEFAULT 0,
  disabled_until  INTEGER,                   -- epoch ms
  disabled_reason TEXT,
  last_used_at    INTEGER,
  created_at      INTEGER NOT NULL,
  updated_at      INTEGER NOT NULL
);
CREATE INDEX idx_provider_key_provider ON provider_key(provider_id, priority);

CREATE TABLE model (
  id                 TEXT PRIMARY KEY,       -- provider_id/model_id
  provider_id        TEXT NOT NULL REFERENCES provider(id) ON DELETE CASCADE,
  model_id           TEXT NOT NULL,          -- 上游原名
  display_name       TEXT,
  context_window     INTEGER,
  max_output         INTEGER,
  supports_tools     INTEGER NOT NULL DEFAULT 1,
  supports_vision    INTEGER NOT NULL DEFAULT 0,
  supports_reasoning INTEGER NOT NULL DEFAULT 0,
  input_price        REAL NOT NULL DEFAULT 0,   -- 每百万 token
  output_price       REAL NOT NULL DEFAULT 0,
  cache_read_price   REAL NOT NULL DEFAULT 0,
  available          INTEGER NOT NULL DEFAULT 1,  -- MODEL_GONE 时置 0
  source             TEXT NOT NULL DEFAULT 'manual', -- manual / vendor / models.dev
  created_at         INTEGER NOT NULL,
  updated_at         INTEGER NOT NULL,
  UNIQUE (provider_id, model_id)
);

CREATE TABLE gateway_key (
  id                TEXT PRIMARY KEY,
  name              TEXT NOT NULL,           -- 如 codex / dsh / colleague-a
  token_hash        TEXT NOT NULL UNIQUE,    -- cp_xxx 的 SHA-256；只存哈希，不存明文
  token_hint        TEXT NOT NULL,           -- cp_****abcd
  enabled           INTEGER NOT NULL DEFAULT 1,
  allowed_models    TEXT,                    -- JSON 数组，空 = 全部；P5 启用
  daily_token_limit INTEGER,                 -- P5
  daily_cost_limit  REAL,                    -- P5
  last_used_at      INTEGER,
  created_at        INTEGER NOT NULL,
  updated_at        INTEGER NOT NULL
);
