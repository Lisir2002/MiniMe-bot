# 云端服务端

「云端服务端」指自己部署的一台服务器，Mini-AIBOT 的手机端通过它运行云端会话：会话、容器、模型凭据都留在服务器上，手机关掉再打开也能接着用。

这一章讲怎么把服务端跑起来、怎么和手机配对、怎么排障，是本书唯一需要服务器知识的部分。只在手机上用本地容器的话，整章可以跳过。

## 组成

一次云端会话涉及四样东西，都装在同一台服务器上：

- **控制面 `minibot-control`**：Kotlin/Ktor 写的常驻服务，默认监听 8787 端口，负责配对、会话、审批、模型配置与容器编排。
- **PostgreSQL 16**：存会话、消息、事件、审批、容器档案与模型配置，安装器会自动以 `minibot-postgres` 容器拉起。
- **Docker**：每个云端容器是一个真实容器，镜像为 `ghcr.io/lisir2002/minibot-base`，工作目录挂载在宿主机上。
- **Caddy（可选）**：只有绑定域名、需要 HTTPS 时才装，负责证书与反向代理。

## 两种接入模式

| 模式 | 地址形态 | 适用 |
| --- | --- | --- |
| `ip` | `http://服务器IP:8787` | 自用测试，流量明文 |
| `domain` | `https://你的域名` | 长期使用，自动申请证书 |

两种模式在安装时用参数选定，之后重跑安装器可以改。

## 数据放在哪

- `/opt/minibot`：程序本体（`bin/` 与 `lib/`）。
- `/etc/minibot/control.env`：环境变量与数据库口令。
- `/var/lib/minibot`：`master.key`（加密模型凭据的主密钥）、`bootstrap.token`（一次性配对码）、`postgres/`（数据库文件）、`workspaces/`（各容器的宿主工作区）。

`master.key` 一旦丢失，已保存的模型 API Key 无法解密，只能重新填。备份服务端时至少带上 `/var/lib/minibot/master.key` 与 `/etc/minibot/control.env`。

## 本章内容

- [部署控制面](/cloud/deploy)：一条命令装好服务，改配置、升级与卸载。
- [配对与设备](/cloud/pairing)：配对码怎么用、设备令牌存在哪、怎么撤销。
- [云端容器与工作区](/cloud/containers)：容器怎么创建、代码存在哪、删除会丢什么。
- [云端模型与凭据](/cloud/models)：API Key 如何加密保存、会话如何绑定模型。
- [排障与维护](/cloud/troubleshooting)：日志、健康检查、备份与常见报错。
