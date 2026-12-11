# 部署控制面

## 前置条件

- 一台能上外网的 Linux 服务器（x86_64 或 arm64），root 权限。
- 2 核 2 GB 起步；只有一两个容器够用，跑大项目建议 4 核 4 GB 以上。
- 服务器上不需要预装 Docker 和数据库，安装器会处理。

## 安装

从 GitHub Release 取安装器，带上分发包地址即可。以下命令对应 `ip` 模式：

```bash
curl -fsSL https://github.com/Lisir2002/MiniMe-bot/releases/download/control-plane-v0.1.7/install.sh | \
  sudo bash -s -- \
  --dist-url https://github.com/Lisir2002/MiniMe-bot/releases/download/control-plane-v0.1.7/minibot-control-dist.tar.gz \
  --dist-sha256 <同目录 minibot-control-dist.tar.gz.sha256 里的值> \
  --access ip \
  --server-name "我的云端"
```

安装完成后终端会打印配对码，手机端「部署云端容器」里要用到它。配对码同时写在 `/var/lib/minibot/bootstrap.token`，随时可查。

绑定域名、自动 HTTPS：

```bash
sudo bash install.sh --dist-url ... --domain bot.example.com --acme-email you@example.com
```

`domain` 模式下控制面只监听 `127.0.0.1:8787`，对外由 Caddy 用 443 端口转发。

## 参数

| 参数 | 说明 |
| --- | --- |
| `--dist-url` / `--dist-sha256` | 分发包地址与校验值，二者配套使用 |
| `--binary` | 改用手头已有的可执行文件安装 |
| `--bootstrap` | 指定配对码，不填则随机生成 |
| `--server-name` | 手机端显示的服务器名 |
| `--db-url` / `--db-user` / `--db-password` | 接入已有 PostgreSQL，不给则用内置容器 |
| `--access ip` | 明文 HTTP 模式，监听 `0.0.0.0:8787` |
| `--domain` / `--acme-email` | HTTPS 模式与证书邮箱 |

## 环境变量

装在 `/etc/minibot/control.env`，改完执行 `systemctl restart minibot-control` 生效。

- `MINIBOT_HOST` / `MINIBOT_PORT`：监听地址与端口。
- `MINIBOT_DB_URL` / `MINIBOT_DB_USER` / `MINIBOT_DB_PASSWORD`：数据库连接。
- `MINIBOT_SERVER_NAME`：服务器显示名。
- `MINIBOT_DATA_DIR`：数据目录，默认 `/var/lib/minibot`。
- `MINIBOT_MASTER_KEY_PATH`：主密钥路径，默认 `/var/lib/minibot/master.key`。
- `MINIBOT_BOOTSTRAP_TOKEN_FILE`：配对码文件。
- `MINIBOT_PAIRING_TTL_SECONDS`：配对码有效期，默认 3600 秒。
- `MINIBOT_DOCKER_HOST`：Docker 套接字，默认 `unix:///var/run/docker.sock`。
- `MINIBOT_REGISTRY_HOST` / `_USERNAME` / `_TOKEN`：私有镜像仓库凭据，仅对同域镜像生效。
- `MINIBOT_ACCESS_MODE` / `MINIBOT_PUBLIC_URL` / `MINIBOT_DOMAIN`：接入模式与外网地址。

## 容器隔离与对外访问

安装脚本会顺手把两块服务器配置做好，重跑脚本是幂等的：

- **用户命名空间隔离**：写入 `/etc/subuid`、`/etc/subgid` 的 `minibot:100000:65536`，并在 `/etc/docker/daemon.json` 打开 `userns-remap`。容器内的 root 在宿主上变成非特权身份，容器被攻破也拿不到宿主权限。首次启用时会重启 Docker，已有容器需要重建。
- **工作区入口**：安装 nginx，`/etc/nginx/conf.d/minibot-ingress.conf` 反向包含 `/var/lib/minibot/ingress/*.conf`，并给 `minibot` 用户放行 `nginx -t` 与 reload。控制面按工作区发布端口生成配置，端口池是 21000–21999。

`--domain` 模式下 80 端口由 Caddy 占用，脚本会跳过 nginx，工作区对外访问保持关闭。

## 日常运维

```bash
systemctl status minibot-control     # 运行状态
systemctl restart minibot-control    # 重启
journalctl -u minibot-control -f     # 跟踪日志
curl http://127.0.0.1:8787/health    # 健康检查
```

`/health` 返回 `{"status":"ok",...}` 表示进程与数据库都正常。

## 升级

重新执行安装器并指向新版本的分发包即可。安装器会保留 `control.env`、数据库与工作区，只替换 `/opt/minibot` 下的程序并重启服务。

```bash
curl -fsSL <新版本>/install.sh | sudo bash -s -- --dist-url <新版本>/minibot-control-dist.tar.gz --dist-sha256 <新校验值>
```

升级前建议先备份 `/var/lib/minibot/master.key` 与数据库。

## 卸载

```bash
systemctl disable --now minibot-control
rm -rf /opt/minibot /etc/minibot /var/lib/minibot
docker rm -f minibot-postgres
```

数据库与容器数据都在 `/var/lib/minibot` 内，删掉即不可恢复。
