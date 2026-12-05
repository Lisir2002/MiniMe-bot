# 配对与设备

云端会话需要手机端先和服务端「认亲」，这次握手叫配对。配对成功一次之后，手机端保存设备令牌，之后每次请求都带它，不用重复输配对码。

## 配对码从哪来

安装控制面时打印的那串字符，或直接读服务器上的文件：

```bash
cat /var/lib/minibot/bootstrap.token
```

它是一次性的，被成功使用后即失效；有效期默认 1 小时，可用 `MINIBOT_PAIRING_TTL_SECONDS` 调整。想重新配对就在服务器上重写该文件并重启服务，或安装时用 `--bootstrap` 指定。

## 在手机端配对

1. 打开「设置 → 部署云端容器」。
2. 填服务器地址：`ip` 模式填 `http://服务器IP:8787`，`domain` 模式填 `https://你的域名`。
3. 粘贴配对码，点配对。成功后进入创建容器步骤。

配对完成后，服务端会记录这台设备，抽屉顶部出现云端容器入口。

## 设备令牌

- 令牌保存在手机应用私有存储里，卸载应用或清除数据会一起丢失。
- 服务端只记录设备的公钥与名称，不保存明文令牌。
- 一个服务端对应一台已配对设备；再次配对会被拒绝并返回 `device_already_paired`，需要先在服务端解除。

## 在服务端查看与解除

```bash
curl -H "Authorization: Bearer <设备令牌>" http://127.0.0.1:8787/api/v1/server/info
```

能取到 `serverId`、`serverName`、`accessMode`、`paired` 即连通。想换手机或重装，清空 `sessions`/`server_device` 相关记录后重新配对即可：

```bash
docker exec -it minibot-postgres psql -U minibot -d minibot \
  -c "delete from server_device;"
systemctl restart minibot-control
```

清表会同时失效所有设备令牌，手机会回到未配对状态。

## 常见报错

- `401 Unauthorized`：没带令牌或令牌失效，重新配对。
- `409 device_already_paired`：服务端已有一台设备，先解除。
- 配对码无效或过期：确认读取的是当前 `bootstrap.token`，必要时重写并重启。
