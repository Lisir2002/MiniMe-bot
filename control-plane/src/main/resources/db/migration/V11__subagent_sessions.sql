ALTER TABLE sessions
    ADD COLUMN IF NOT EXISTS parent_session_id UUID REFERENCES sessions (id) ON DELETE CASCADE,
    ADD COLUMN IF NOT EXISTS root_session_id UUID,
    ADD COLUMN IF NOT EXISTS subagent_depth INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS subagent_type TEXT,
    ADD COLUMN IF NOT EXISTS subagent_state TEXT;

CREATE INDEX IF NOT EXISTS idx_sessions_parent
    ON sessions (parent_session_id, created_at);

CREATE INDEX IF NOT EXISTS idx_sessions_root
    ON sessions (root_session_id, created_at);

CREATE INDEX IF NOT EXISTS idx_sessions_running_subagents
    ON sessions (profile_id, subagent_state)
    WHERE subagent_depth > 0;

UPDATE sessions SET root_session_id = id WHERE root_session_id IS NULL;
