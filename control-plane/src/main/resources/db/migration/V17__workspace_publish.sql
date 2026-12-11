-- 工作区对外发布：容器内端口固定由用户声明，宿主端口从控制面的端口池里分配。
-- 宿主端口只绑回环，公网入口由反向代理按这个端口转发，因此这里存的是反代的 upstream 端口。
ALTER TABLE workspaces
    ADD COLUMN IF NOT EXISTS publish_enabled BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS published_container_port INT,
    ADD COLUMN IF NOT EXISTS published_host_port INT;

CREATE UNIQUE INDEX IF NOT EXISTS idx_workspaces_published_host_port
    ON workspaces (published_host_port)
    WHERE published_host_port IS NOT NULL;
