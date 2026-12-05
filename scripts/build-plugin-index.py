#!/usr/bin/env python3
"""从 plugins/samples 生成插件商店索引 plugins/store/index.json。

索引格式遵循宿主 PluginIndexParser 的校验规则：
schema_version=1，插件 ID 唯一，author 只能是 a-z0-9-，repository 必须是 GitHub 地址。

用法：
    python3 scripts/build-plugin-index.py            # 生成并写回
    python3 scripts/build-plugin-index.py --check    # 只校验，与磁盘不一致时退出码 1

插件包不打进仓库，发布在 tags 形如 plugins-v* 的 Release 里，
资产名 {id}_{version}.zip，客户端按索引里的 version 精确匹配。
"""

from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SAMPLES = ROOT / "plugins/samples"
STORE = ROOT / "plugins/store/index.json"
REPOSITORY = "https://github.com/Lisir2002/MiniMe-bot"
ASSET_BASE = os.environ.get(
    "PLUGIN_ASSET_BASE",
    "https://github.com/Lisir2002/MiniMe-bot/releases/download/plugins-current/",
)

# contributes 键 → 商店标签，一个插件最多四个，按此顺序取。
TAG_RULES = [
    ("providers", "provider"),
    ("tools", "tool"),
    ("workspaceTools", "tool"),
    ("skills", "skill"),
    ("agents", "agent"),
    ("mcp", "mcp"),
    ("uiEntries", "ui"),
    ("configPage", "ui"),
    ("overlay", "ui"),
    ("hooks", "integration"),
]
MAX_TAGS = 4


def fail(message: str) -> None:
    print(f"错误: {message}", file=sys.stderr)
    raise SystemExit(1)


def author_of(plugin_id: str) -> str:
    return plugin_id.split(".", 1)[0]


def tags_of(contributes: dict) -> list[str]:
    tags: list[str] = []
    for key, tag in TAG_RULES:
        if key in contributes and tag not in tags:
            tags.append(tag)
    return tags[:MAX_TAGS] or ["other"]


def localized(value, field: str, plugin_id: str):
    if isinstance(value, str):
        return value.strip()
    if isinstance(value, dict) and value:
        return {str(k).lower(): str(v).strip() for k, v in value.items()}
    fail(f"{plugin_id} 的 {field} 缺失或格式非法")


def build() -> dict:
    if not SAMPLES.is_dir():
        fail(f"找不到示例插件目录: {SAMPLES}")
    entries = []
    seen = set()
    for manifest_path in sorted(SAMPLES.glob("*/plugin.json")):
        try:
            manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            fail(f"读取 {manifest_path} 失败: {exc}")
        plugin_id = manifest.get("id", "")
        if not plugin_id:
            fail(f"{manifest_path} 缺少 id")
        if plugin_id in seen:
            fail(f"插件 ID 重复: {plugin_id}")
        seen.add(plugin_id)
        version = manifest.get("version", "")
        if not version:
            fail(f"{plugin_id} 缺少版本号")
        entry = {
            "id": plugin_id,
            "name": localized(manifest.get("name"), "name", plugin_id),
            "description": localized(manifest.get("description"), "description", plugin_id),
            "author": author_of(plugin_id),
            "repository": REPOSITORY,
            "license": manifest.get("license") or "MIT",
            "tags": tags_of(manifest.get("contributes") or {}),
            "version": version,
            # 直链下载：客户端不再逐插件请求 GitHub Release API，避免 60 次/小时限流。
            "download_url": f"{ASSET_BASE}{plugin_id}_{version}.zip",
        }
        entries.append(entry)
    if not entries:
        fail("没有找到任何插件")
    return {"schema_version": 1, "plugins": entries}


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true", help="只校验索引是否与插件清单一致")
    args = parser.parse_args()

    document = build()
    text = json.dumps(document, ensure_ascii=False, indent=2) + "\n"

    if args.check:
        if not STORE.is_file():
            fail(f"索引不存在: {STORE}")
        current = STORE.read_text(encoding="utf-8")
        if current != text:
            fail("插件索引与 plugins/samples 不一致，请运行 python3 scripts/build-plugin-index.py")
        print(f"索引一致，共 {len(document['plugins'])} 个插件")
        return

    STORE.parent.mkdir(parents=True, exist_ok=True)
    STORE.write_text(text, encoding="utf-8")
    print(f"已写入 {STORE.relative_to(ROOT)}，共 {len(document['plugins'])} 个插件")


if __name__ == "__main__":
    main()
