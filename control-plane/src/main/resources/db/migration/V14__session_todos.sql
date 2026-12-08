-- 云端会话待办：与本地 Room 的 TodoItemEntity 对齐，按会话保存完整清单。
-- 模型每次提交的是整张快照，这里不存历史版本；会话删除时级联清理。

CREATE TABLE IF NOT EXISTS session_todos (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    session_id UUID NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    subject TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL DEFAULT 'pending',
    priority INTEGER NOT NULL DEFAULT 0,
    position INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_session_todos_session
    ON session_todos (session_id, position ASC);
