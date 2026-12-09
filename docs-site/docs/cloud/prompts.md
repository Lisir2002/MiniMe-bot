# 云端提示词

云端主代理和子代理的静态规则与本地 App 的 `assets/prompts` 同源：控制面构建时把本地片段复制到分发包的 `prompts/local/`，不再维护一份独立的云端文案。这样本地改一条编码纪律或安全边界，云端下一次构建就会同步。

## 组成

- **静态片段**：`00-identity`、`10-communication`、`15-project-rules`、`20-coding-discipline`、`30-comments`、`40-approach`、`50-safety`、`60-tools-and-paths`、`70-skills-and-mcp`、`99-runtime-context`，按编号顺序拼接。
- **运行期上下文**：当前工作区路径（如 `/workspace/隆鼻`）、云端环境、日期，以及记忆、项目规则、技能清单和可用子代理。
- **项目规则**：profile 的 `AGENTS.md`（没有则 `CLAUDE.md`）与当前工作区根的 `AGENTS.md`（没有则 `CLAUDE.md`），工作区规则覆盖全局规则。
- **自定义片段**：工作区 `.minibot/prompts.custom/` 或 profile 的 `prompts.custom/`，规则与本地一致：顶层 `NN-名称.md` 按编号覆盖或新增，`agent/` 按精确同名覆盖；存在 `.no-builtin` 时只用自定义片段。
- **技能**：profile 的 `skills/` 与工作区 `.minibot/skills/` 会生成名称和描述清单；模型需要正文时调用 `loadSkill`，不会把全部技能正文塞进系统提示。全局技能目录以只读方式挂到容器 root 的 `/root/.minibot/skills`，技能附带的脚本可直接读取；项目技能位于 `/workspace/.minibot/skills`，随工作区可写。

设置页只保留一个「技能」入口，内容跟随当前选择的容器：选中云端容器时调用控制面 `/containers/{id}/skills`，全局技能从 profile 卷读写，项目技能从工作区 `.minibot/skills` 读写，支持新建、编辑、启停、删除；未选中云端容器时显示本机（或当前 SSH 工作区）技能。切换容器会立即重新加载对应技能，容器里的全局挂载仍是只读。

## 云端差异

云端容器没有 Android 宿主、目标循环和 MCP 连接管理，因此云端渲染会移除 `Shizuku`、`goalStatus`、`manageMcp`、本地内置文档目录等只在手机宿主成立的说明，并在提示词里明确写出边界。其余编码纪律、工具路径、技能、子代理和安全规则与本地保持一致。

云端容器以 root 运行，`50-safety` 中“本地可逆操作可直接执行”的表述会替换为按审批结果执行；删除、覆盖、系统包安装等仍须确认。

## 修改方式

- 改通用规则：直接改 `app/src/main/assets/prompts/`，随后重新构建并部署控制面；云端和本地 App 会同时生效。
- 改单个项目：在项目工作区 `.minibot/prompts.custom/` 写同名片段，下一轮生效。
- 完全接管某个项目的提示词：在 `.minibot/prompts.custom/` 放 `.no-builtin`，再写需要保留的数字片段。
