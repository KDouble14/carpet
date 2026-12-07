-- carpet schema V3：请求台账（P3 的用量与成本，见 PLAN §6.2）
-- ts 是毫秒时间戳；cost 在**写入时**按当时的模型单价算好并冻结，之后改价不追溯历史。

CREATE TABLE request_log (
  id                INTEGER PRIMARY KEY AUTOINCREMENT,
  ts                INTEGER NOT NULL,
  trace_id          TEXT,
  subject           TEXT,                    -- 调用方：网关 Key 名字 / loopback
  route             TEXT,                    -- 客户端请求里的 model（可能是 group/daily）
  model_actual      TEXT,                    -- 实际使用的模型
  provider_id       TEXT,
  key_id            TEXT,                    -- 上游 Key 的 id（用于「哪把 Key 最费钱」）
  key_hint          TEXT,
  status            INTEGER NOT NULL,
  stream            INTEGER NOT NULL DEFAULT 0,
  latency_ms        INTEGER NOT NULL DEFAULT 0,
  ttft_ms           INTEGER,
  prompt_tokens     INTEGER NOT NULL DEFAULT 0,
  completion_tokens INTEGER NOT NULL DEFAULT 0,
  cached_tokens     INTEGER NOT NULL DEFAULT 0,
  reasoning_tokens  INTEGER NOT NULL DEFAULT 0,
  total_tokens      INTEGER NOT NULL DEFAULT 0,
  estimated         INTEGER NOT NULL DEFAULT 0,
  cost              REAL NOT NULL DEFAULT 0,
  fallback_reason   TEXT,
  error_code        TEXT,
  client_aborted    INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX idx_request_log_ts ON request_log(ts);
CREATE INDEX idx_request_log_model ON request_log(model_actual, ts);
CREATE INDEX idx_request_log_key ON request_log(key_id, ts);
