-- 工作区在容器内的路径统一为 /workspace：容器只把当前工作区的宿主目录挂到 /workspace。
-- 宿主侧目录名单独存进 dir_name，root_path 不再承载“哪个子目录”的信息，
-- 这样 /workspace 下不会再出现与工作区同名的嵌套目录。
ALTER TABLE workspaces
    ADD COLUMN IF NOT EXISTS dir_name TEXT;

UPDATE workspaces
SET dir_name = NULLIF(regexp_replace(root_path, '^/workspace/?', ''), '')
WHERE dir_name IS NULL OR dir_name = '';

UPDATE workspaces
SET dir_name = name
WHERE dir_name IS NULL OR dir_name = '';

UPDATE workspaces
SET root_path = '/workspace';

ALTER TABLE workspaces
    ALTER COLUMN dir_name SET NOT NULL;
