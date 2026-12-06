-- 会话置顶：与本地会话一致的列表能力，侧边栏可长按设置。
ALTER TABLE sessions ADD COLUMN pinned BOOLEAN NOT NULL DEFAULT false;

CREATE INDEX IF NOT EXISTS idx_sessions_pinned ON sessions (pinned, updated_at DESC);
