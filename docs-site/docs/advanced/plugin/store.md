# 插件商店与自建索引

插件商店不是独立仓库，索引与插件包都放在本仓库里，跟着 App 一起发布。这样做的好处是版本对得上：装到哪一版 App，看到的索引就是同一次提交里的那份。

## 目录约定

```
plugins/
├── samples/            插件源码，一个目录一个插件
└── store/
    ├── index.json      商店索引，由脚本生成，不要手改
    └── README.md       维护说明
```

索引地址固定为 `https://raw.githubusercontent.com/Lisir2002/MiniMe-bot/main/plugins/store/index.json`，App 内置的「官方」来源就指向它。

## 索引长什么样

```json
{
  "schema_version": 1,
  "plugins": [
    {
      "id": "demo.memory",
      "name": { "default": "Memory Manager", "zh-cn": "记忆管理" },
      "description": { "default": "...", "zh-cn": "..." },
      "author": "demo",
      "repository": "https://github.com/Lisir2002/MiniMe-bot",
      "license": "MIT",
      "tags": ["ui"],
      "version": "1.0.1",
      "download_url": "https://github.com/Lisir2002/MiniMe-bot/releases/download/plugins-current/demo.memory_1.0.1.zip"
    }
  ]
}
```

要点：

- `author` 只允许小写字母、数字与连字符。
- `repository` 必须是 GitHub 地址；同一仓库可以承载多个插件。
- `version` 对应 Release 资产里的版本号，客户端据此精确匹配 `{id}_{version}.zip`。
- `tags` 最多四个，超出或填了不认识的标签会被客户端归入 `other`。
- `download_url` 是插件包直链，客户端拿到就直接下载，不再逐个插件查 Release API。

## 生成与校验

索引由脚本从各插件的 `plugin.json` 汇总，避免手写漂移：

```bash
python3 scripts/build-plugin-index.py          # 重新生成 plugins/store/index.json
python3 scripts/build-plugin-index.py --check  # CI 里校验索引是否与插件清单一致
```

改了任一 `plugin.json` 的版本或描述，都要重新生成索引并提交。

## 发布插件包

打包脚本从 `src` 重新构建产物，再按商店要求的资产名出包：

```bash
python3 scripts/package-plugins.py --clean --asset-names
```

产物在 `plugin-packages/`，形如 `demo.memory_1.0.1.zip`。打 `plugins-v*` 标签推送后，`Plugins Release` 工作流会构建全部插件、校验索引并把这些资产挂到该 Release 上，不需要另建仓库、也不用手工上传。

资产统一覆盖上传到固定 tag `plugins-current`，索引里的直链因此保持稳定；应用安装包和插件包共用一个仓库，互不干扰。

## 上架检查清单

1. `plugin.json` 的 `id`、`version`、`publisher` 填好，`id` 前缀与 `publisher` 一致。
2. 跑 `python3 scripts/build-plugin-index.py` 生成索引。
3. 打 `plugins-vN` 标签，等 `Plugins Release` 绿。
4. 手机端「设置 → 插件 → 商店」刷新，确认能装、能启用、能跑通主要能力。
