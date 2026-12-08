# 云端浏览器 sidecar

给 MiniMe-bot 控制面提供独立于 App 的 Chromium + Playwright 执行器。`browser` 工具
的 22 个动作仍由控制面解析和审批，sidecar 只负责在云端浏览器里执行并回传结果/截图。

## 构建与启动

```bash
docker build -t minibot-browser:test .
docker run -d --name minibot-browser \
  --restart unless-stopped \
  -p 127.0.0.1:8790:8790 \
  --memory=1500m --shm-size=256m \
  minibot-browser:test
```

控制面配置：

```env
MINIBOT_BROWSER_URL=http://127.0.0.1:8790
# 如果 sidecar 设置了 BROWSER_TOKEN，这里填同一个值
# MINIBOT_BROWSER_TOKEN=...
```

## 接口

- `POST /action`：动作执行。请求体 `profileId/sessionId/action/arguments`。
- `GET /health`：存活与浏览器状态。
- `GET /preview?sessionId=...`：当前标签页实时截图。
- `GET /view?sessionId=...`：带自动刷新的可视化预览页。

`profileId` 对应一个持久 BrowserContext，同一用户跨会话共享 Cookie；`sessionId`
对应标签页集合，跨轮次保留。截图以 base64 返回，由控制面落到当前工作区。
