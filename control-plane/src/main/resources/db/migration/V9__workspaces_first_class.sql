ALTER TABLE workspaces
    ADD COLUMN IF NOT EXISTS is_default BOOLEAN NOT NULL DEFAULT false;

ALTER TABLE workspaces
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT now();

-- 一个容器只允许一个默认工作区；cloud-file 是新建会话的落点。
CREATE UNIQUE INDEX IF NOT EXISTS idx_workspaces_one_default
    ON workspaces (profile_id)
    WHERE is_default;
