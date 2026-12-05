# 插件商店索引

这个目录就是应用内插件商店的数据源，不单独的仓库。

- `index.json`：商店索引，由 `python3 scripts/build-plugin-index.py` 从 `plugins/samples/*/plugin.json` 生成，不要手改。
- 客户端读取的官方地址：`https://raw.githubusercontent.com/Lisir2002/MiniMe-bot/main/plugins/store/index.json`。
- 插件包不放在 Git 里，挂在 `plugins-v*` 的 Release 下，资产名 `{id}_{version}.zip`。
- 发版：打 `plugins-v1` 之类的标签推送，`Plugins Release` 工作流会构建、打包并上传。

改了任一插件的版本号后，记得重新生成索引，CI 会用 `--check` 校验一致性。
