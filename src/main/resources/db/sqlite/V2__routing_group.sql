-- carpet schema V2：P2 的路由组（跨模型降级链，见 PLAN §4.5）
-- 由 store/migration/SchemaMigrator 执行；改动此文件会让校验和变化，历史库需要新迁移而不是改旧文件。

CREATE TABLE routing_group (
  id              TEXT PRIMARY KEY,           -- 组名，客户端写 group/<id>
  description     TEXT,
  mode            TEXT NOT NULL DEFAULT 'order',  -- P2 只实现 order
  require_tools   INTEGER NOT NULL DEFAULT 0, -- 闸门：候选必须支持工具调用
  min_context     INTEGER,                    -- 闸门：候选上下文窗口下限（NULL = 不要求）
  max_price_ratio REAL,                       -- 闸门：候选单价不得高于首选的这个倍数
  enabled         INTEGER NOT NULL DEFAULT 1,
  created_at      INTEGER NOT NULL,
  updated_at      INTEGER NOT NULL
);

CREATE TABLE routing_group_member (
  id         TEXT PRIMARY KEY,
  group_id   TEXT NOT NULL REFERENCES routing_group(id) ON DELETE CASCADE,
  model_id   TEXT NOT NULL,                   -- 形如 xf/deepseek-v4-pro
  position   INTEGER NOT NULL DEFAULT 0,      -- 小的是首选
  enabled    INTEGER NOT NULL DEFAULT 1,
  UNIQUE (group_id, model_id)
);
CREATE INDEX idx_routing_group_member_position ON routing_group_member(group_id, position);
