CREATE TABLE IF NOT EXISTS memories (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    profile_id UUID NOT NULL,
    workspace_id UUID NULL,
    scope TEXT NOT NULL CHECK (scope IN ('global', 'project')),
    name TEXT NOT NULL,
    description TEXT NOT NULL,
    content TEXT NOT NULL,
    version INTEGER NOT NULL DEFAULT 1,
    source_session_id UUID NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_memories_global_name
    ON memories (profile_id, lower(name))
    WHERE scope = 'global';

CREATE UNIQUE INDEX IF NOT EXISTS idx_memories_project_name
    ON memories (profile_id, workspace_id, lower(name))
    WHERE scope = 'project';

CREATE INDEX IF NOT EXISTS idx_memories_profile_workspace
    ON memories (profile_id, workspace_id);
