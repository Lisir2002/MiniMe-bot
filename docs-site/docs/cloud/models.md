# 云端模型与凭据

云端会话不在手机上调模型，而是由服务器直接请求模型接口。因此模型配置也要落到服务端，这一节讲它是怎么过去的。

## 自动同步

第一次在某个云端容器里发消息时，手机端会把当前使用的提供商同步到服务端，分三步：

1. **凭据**：提供商类型、接口地址与 API Key。
2. **模型定义**：模型名，如 `deepseek-chat`、`gpt-4o-mini`。
3. **绑定**：把「凭据 + 模型」绑定到当前容器档案，之后这个容器的会话都用它。

同一套「地址 + 模型」只会建一次，重复会话直接复用已有绑定。

## 前提

- 只支持 **OpenAI 兼容接口**。Claude、Gemini 等原生协议暂不支持，需要经中转转成 OpenAI 格式。
- 提供商里必须填好 API Key 与模型名，缺一项同步就会失败，手机端会提示「本地提供商缺少模型名」或「缺少 API Key」。
- 服务端要能访问该接口地址。香港、海外服务器访问国内中转地址时尤其要确认连通性。

## 凭据怎么存

API Key 用 `master.key` 做对称加密后写入 PostgreSQL，表中不存明文。手机端只在同步时上传一次，之后不再读取。

- `master.key` 丢失等于所有已存 Key 失效，必须重新同步。
- 备份服务端时把 `master.key` 和数据库一起备份，只备数据库无法解密。
- 换服务器迁移时，把 `master.key` 一起带走，凭据可以直接复用。

## 在服务端查看

数据库里有三张表：`model_credentials`（凭据）、`model_definitions`（模型）、`model_bindings`（绑定）。

```bash
docker exec -it minibot-postgres psql -U minibot -d minibot \
  -c "select id, provider, base_url, display_name from model_credentials;" \
  -c "select id, provider, model from model_definitions;" \
  -c "select id, profile_id, status from model_bindings;"
```

也可用接口查：`/api/v1/model-credentials`、`/api/v1/model-definitions`、`/api/v1/model-bindings`，都需带设备令牌。

## 换模型

在手机端换掉当前提供商的模型，再新建一个云端会话即可。旧会话仍用旧绑定，新会话用新绑定，互不影响。想彻底重来，把三张表里的记录删掉再同步。
