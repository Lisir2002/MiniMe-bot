package com.minibot.control.tool

import com.minibot.control.model.ModelToolDefinition

/**
 * 云端容器对模型暴露的工具。名字、参数和说明与本地容器保持一致，
 * 模型在一端学会的调用方式可以直接迁移到另一端。
 */
object ToolCatalog {
    private val readFileParameters = """
        {
          "type": "object",
          "properties": {
            "path": {
              "type": "string",
              "description": "文件路径：/workspace 表示当前工作区根，/workspace/... 为工作区内的相对路径。"
            },
            "start_line": {
              "type": "integer",
              "minimum": 1,
              "description": "开始行号（从 1 计）。"
            },
            "end_line": {
              "type": "integer",
              "minimum": 1,
              "description": "结束行号；与 start_line 的跨度最多 2000 行，超出按 2000 行截断。"
            }
          },
          "required": ["path"],
          "additionalProperties": false
        }
    """.trimIndent()

    private val listParameters = """
        {
          "type": "object",
          "properties": {
            "args": {
              "type": "string",
              "description": "ls 风格参数，如 -la /workspace/app。不填等同 /workspace。支持 -a -A -l -R -d -1 -h -r -t -S -v -f --。支持末尾追加 `| head [-n N]` 截断输出；其它管道命令不支持。"
            }
          },
          "additionalProperties": false
        }
    """.trimIndent()

    private val searchParameters = """
        {
          "type": "object",
          "properties": {
            "args": {
              "type": "string",
              "description": "ripgrep 参数，如 -n \"fun main\" /workspace/app。不填无效。常用：-i -F -e -g --hidden --。支持末尾追加 `| head [-n N]` 截断输出；其它管道命令不支持。"
            }
          },
          "required": ["args"],
          "additionalProperties": false
        }
    """.trimIndent()

    private val writeFileParameters = """
        {
          "type": "object",
          "properties": {
            "path": {
              "type": "string",
              "description": "目标文件：/workspace 表示当前工作区根，/workspace/... 为工作区内的相对路径。父目录会自动创建。"
            },
            "content": {
              "type": "string",
              "description": "文件完整内容，单次最多 32KB。"
            },
            "overwrite": {
              "type": "boolean",
              "description": "目标已存在时是否覆盖。默认 true；设为 false 时若文件已存在则报错。"
            }
          },
          "required": ["path", "content"],
          "additionalProperties": false
        }
    """.trimIndent()

    private val editFileParameters = """
        {
          "type": "object",
          "properties": {
            "path": {
              "type": "string",
              "description": "文件路径：/workspace 表示当前工作区根，/workspace/... 为工作区内的相对路径。"
            },
            "edits": {
              "type": "array",
              "description": "要应用的编辑列表，按顺序依次生效，每个编辑在前一个的结果上匹配。",
              "minItems": 1,
              "maxItems": 32,
              "items": {
                "type": "object",
                "properties": {
                  "old_string": {
                    "type": "string",
                    "description": "要被替换的原文，除 LF/CRLF 换行差异外需与文件当前内容精确匹配（含缩进）。"
                  },
                  "new_string": {
                    "type": "string",
                    "description": "替换后的新内容，换行沿用匹配区域或文件的换行格式。传空字符串表示删除。"
                  },
                  "replace_all": {
                    "type": "boolean",
                    "description": "是否替换该 old_string 的全部匹配项。默认 false（要求唯一匹配）。"
                  }
                },
                "required": ["old_string", "new_string"],
                "additionalProperties": false
              }
            }
          },
          "required": ["path", "edits"],
          "additionalProperties": false
        }
    """.trimIndent()

    private val bashParameters = """
        {
          "type": "object",
          "properties": {
            "command": {
              "type": "string",
              "description": "要执行的 shell 命令。"
            },
            "timeout": {
              "type": "integer",
              "minimum": 1,
              "maximum": 1800,
              "description": "命令最长执行时间（秒），默认 120 秒，上限 1800 秒。"
            },
            "elevate": {
              "type": "boolean",
              "description": "命令被安全防护拒绝且确需执行时，设为 true 重试，通过弹窗申请用户单次授权。"
            }
          },
          "required": ["command"],
          "additionalProperties": false
        }
    """.trimIndent()

    fun definitions(): List<ModelToolDefinition> {
        return listOf(
            ModelToolDefinition(
                name = CloudToolNames.READ_FILE,
                description = "读取文件内容。单次读取有行数与字节上限，超出可用 start_line 分段续读。",
                parametersJson = readFileParameters,
            ),
            ModelToolDefinition(
                name = CloudToolNames.LIST,
                description = "按 ls 风格列出文件和目录。",
                parametersJson = listParameters,
            ),
            ModelToolDefinition(
                name = CloudToolNames.SEARCH,
                description = "使用 ripgrep（rg）搜索文本内容。",
                parametersJson = searchParameters,
            ),
            ModelToolDefinition(
                name = CloudToolNames.WRITE_FILE,
                description = "写入完整文件内容，文件不存在时自动创建（含父目录）。局部修改请用 editFile。",
                parametersJson = writeFileParameters,
            ),
            ModelToolDefinition(
                name = CloudToolNames.EDIT_FILE,
                description = "按精确字符串匹配局部修改已有文件，是修改文件的首选。edits 可一次提交多处修改，整批原子生效（任一处失败则全部回滚）。整文件重写用 writeFile。",
                parametersJson = editFileParameters,
            ),
            ModelToolDefinition(
                name = CloudToolNames.BASH,
                description = "在云端容器中执行短时、一次性的 Shell 命令，等待命令结束后返回输出。",
                parametersJson = bashParameters,
            ),
        )
    }
}
