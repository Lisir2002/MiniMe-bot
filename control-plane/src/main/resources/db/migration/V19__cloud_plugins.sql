-- 云端插件：每个 profile 独立安装、独立启停，插件文件落在 profile 卷的 .minibot/plugins 下。
-- manifest_json 保存安装时的清单原文，升级失败或清单解析异常时仍能展示旧信息。
CREATE TABLE IF NOT EXISTS cloud_plugins (
    profile_id UUID NOT NULL,
    plugin_id TEXT NOT NULL,
    version TEXT NOT NULL,
    name TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    manifest_json TEXT NOT NULL,
    install_dir TEXT NOT NULL,
    package_sha256 TEXT NOT NULL,
    content_sha256 TEXT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    source TEXT NOT NULL DEFAULT 'upload',
    installed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error TEXT,
    PRIMARY KEY (profile_id, plugin_id)
);

CREATE INDEX IF NOT EXISTS idx_cloud_plugins_profile_enabled
    ON cloud_plugins (profile_id, enabled);

-- 插件私有配置：明文不落库，与其它密钥一样用 AES/GCM 加密后存密文与 nonce。
CREATE TABLE IF NOT EXISTS cloud_plugin_secrets (
    profile_id UUID NOT NULL,
    plugin_id TEXT NOT NULL,
    key TEXT NOT NULL,
    ciphertext BYTEA NOT NULL,
    nonce BYTEA NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (profile_id, plugin_id, key)
);