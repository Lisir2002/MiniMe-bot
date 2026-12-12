# 排障与维护

云端出问题时先分清是三类里的哪一类，再按对应步骤查。

## 先看三件事

```bash
systemctl status minibot-control          # 1. 服务活着吗
curl -s http://127.0.0.1:8787/health       # 2. 数据库通吗
docker ps --filter "name=minibot-"         # 3. 容器在吗
```

`/health` 正常但手机仍报错，问题一般在网络、令牌或具体接口；服务没起来看 `journalctl -u minibot-control -n 100`。

## 日志

```bash
journalctl -u minibot-control --since '-1h' -o cat | tail -100
journalctl -u minibot-control -f           # 实时跟踪
```

日志里每条请求都有一行状态码，例如 `200 OK: GET - /api/v1/sessions in 12ms`。先看哪个接口在报 500，再往上翻对应的异常栈。

## 常见现象

**手机提示「云端会话加载失败：Internal server error」**

这是服务端接口返回 500。看日志定位异常；如果是控制面自身的问题，升级到最新控制面版本通常即可修复。数据本身不会因此丢失。

**手机提示「发送失败」且容器无响应**

容器可能已停止或崩溃。`docker ps -a | grep minibot-` 看状态，`docker logs minibot-xxxx --tail 100` 看原因，必要时在手机端重启容器。

**模型返回 `Model connection failed`**

凭据或地址有问题：确认服务器能访问该接口地址（`curl -v <接口地址>`），确认模型名在服务端存在，必要时重新同步。

**云端会话跑到一半提示工具步数用尽**

控制面给单轮对话设了模型调用轮数上限，默认 200 轮。本地 Agent 不设这个上限，所以同一个任务在手机上能跑完、在云端却会中途停下。确实需要更长时，在 `/etc/minibot/control.env` 里把 `MINIBOT_MAX_MODEL_STEPS` 调大（最大 1000）并重启服务。

**配对失败提示 `device_already_paired`**

服务端已绑定过一台设备，先解除再配对，见[配对与设备](/cloud/pairing)。

**打不开 8787 端口**

检查云厂商安全组、系统防火墙与 `MINIBOT_HOST`。`ip` 模式才对外监听 8787；`domain` 模式只开 80/443。

## 审批没人点会怎样

审批按风险分三档计时：读改写文件、普通命令 30 分钟，判定为安全操作的 10 分钟，判定为高危的 45 分钟。到时没人点，这条命令不会执行，但**整轮不会中断**：模型被告知这一步被跳过，继续做剩下的部分，最终回复里会说明哪一步没做。

聊天页会留一条"上一条命令未及时确认，已跳过"的提示，点"重试这一步"就会把原命令重新发一遍，重新确认后才真正运行。同一轮里同一条命令超时后八小时内不再重复弹审批，避免反复问同一件事。

审批的风险判定只是"要不要打扰你"的启发式，靠命令文本匹配，绕过去并不难，别当安全边界用。真正的边界是容器内没有宿主写权限、对外只有白名单出口。

## 备份

要备份的只有两处：

```bash
tar -czf minibot-key.tgz /var/lib/minibot/master.key /etc/minibot/control.env
docker exec minibot-postgres pg_dump -U minibot minibot | gzip > minibot-db.sql.gz
```

工作区代码量大的话单独用 Git 或 rsync 备份 `/var/lib/minibot/workspaces`。

## 磁盘与清理

- `docker system df` 看镜像与容器的空间占用。
- 旧镜像可以用 `docker image prune -a` 清，注意别删掉还在用的 `minibot-base` 标签。
- 日志长期不清理会涨，`journalctl --vacuum-size=200M` 可限制大小。

## 升级与回滚

升级走安装器重跑，保留数据。回滚就是把旧版本的分发包再装一次，控制面数据库结构向后兼容，降级不会丢会话记录。
