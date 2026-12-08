CREATE TABLE IF NOT EXISTS browser_requests (
    id UUID PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
    turn_id UUID NOT NULL REFERENCES turns(id) ON DELETE CASCADE,
    profile_id UUID NOT NULL,
    workspace_id UUID,
    workspace_path TEXT,
    action TEXT NOT NULL,
    arguments_json JSONB NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING',
    result_json JSONB,
    error_code TEXT,
    error_message TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_browser_requests_pending
    ON browser_requests (session_id, status, created_at);

CREATE INDEX IF NOT EXISTS idx_browser_requests_profile_pending
    ON browser_requests (profile_id, status, created_at);
