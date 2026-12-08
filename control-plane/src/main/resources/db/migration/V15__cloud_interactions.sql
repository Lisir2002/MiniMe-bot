-- 云端人机交互：计划模式、结构化提问和计划审查，全部会话级持久化。
ALTER TABLE sessions ADD COLUMN IF NOT EXISTS mode TEXT NOT NULL DEFAULT 'BUILD';
ALTER TABLE sessions ADD COLUMN IF NOT EXISTS mode_before_plan TEXT;

CREATE TABLE IF NOT EXISTS user_questions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    session_id UUID NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    turn_id UUID REFERENCES turns (id) ON DELETE CASCADE,
    request_json TEXT NOT NULL,
    answer_json TEXT,
    status TEXT NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    answered_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_user_questions_session
    ON user_questions (session_id, created_at DESC);

CREATE TABLE IF NOT EXISTS plan_approvals (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    session_id UUID NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    turn_id UUID REFERENCES turns (id) ON DELETE CASCADE,
    reason TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING',
    decision TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_at TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_plan_approvals_session
    ON plan_approvals (session_id, created_at DESC);
