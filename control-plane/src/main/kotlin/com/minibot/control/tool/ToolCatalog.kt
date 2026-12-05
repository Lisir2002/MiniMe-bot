package com.minibot.control.tool

import com.minibot.control.model.ModelToolDefinition
import com.minibot.kernel.ToolPolicy

object ToolCatalog {
    private val shellExecParameters = """
        {
          "type": "object",
          "properties": {
            "command": {
              "type": "string",
              "description": "Shell command to run inside the container workspace."
            },
            "cwd": {
              "type": "string",
              "description": "Optional working directory inside /workspace."
            },
            "timeoutMs": {
              "type": "integer",
              "description": "Optional timeout from 1 to 600 seconds.",
              "minimum": 1000,
              "maximum": 600000
            }
          },
          "required": ["command"],
          "additionalProperties": false
        }
    """.trimIndent()

    private val fsReadParameters = """
        {
          "type": "object",
          "properties": {
            "path": {
              "type": "string",
              "description": "File path inside /workspace. Relative paths are resolved against /workspace."
            },
            "startLine": { "type": "integer", "minimum": 1, "description": "First line, 1-based." },
            "endLine": { "type": "integer", "minimum": 1, "description": "Last line, inclusive. At most 5000 lines per call." }
          },
          "required": ["path"],
          "additionalProperties": false
        }
    """.trimIndent()

    private val fsListParameters = """
        {
          "type": "object",
          "properties": {
            "path": {
              "type": "string",
              "description": "Directory inside /workspace. Defaults to the workspace root."
            }
          },
          "additionalProperties": false
        }
    """.trimIndent()

    private val fsSearchParameters = """
        {
          "type": "object",
          "properties": {
            "pattern": { "type": "string", "description": "Text or regular expression to search for." },
            "path": { "type": "string", "description": "File or directory inside /workspace." },
            "maxResults": { "type": "integer", "minimum": 1, "maximum": 1000, "description": "Per-file match limit." }
          },
          "required": ["pattern"],
          "additionalProperties": false
        }
    """.trimIndent()

    private val fsWriteParameters = """
        {
          "type": "object",
          "properties": {
            "path": { "type": "string", "description": "Target file inside /workspace. Parent folders are created." },
            "content": { "type": "string", "description": "Full file content, at most 32KB per call." }
          },
          "required": ["path", "content"],
          "additionalProperties": false
        }
    """.trimIndent()

    fun definitions(): List<ModelToolDefinition> {
        return listOf(
            ModelToolDefinition(
                name = ToolPolicy.FS_READ,
                description = "Read a text file inside the container workspace. " +
                    "Prefer this over `sed`/`cat` when you only need to inspect a file.",
                parametersJson = fsReadParameters,
            ),
            ModelToolDefinition(
                name = ToolPolicy.FS_LIST,
                description = "List a directory inside the container workspace.",
                parametersJson = fsListParameters,
            ),
            ModelToolDefinition(
                name = ToolPolicy.FS_SEARCH,
                description = "Search text or a regular expression across files in the workspace.",
                parametersJson = fsSearchParameters,
            ),
            ModelToolDefinition(
                name = ToolPolicy.FS_WRITE,
                description = "Create or overwrite a file inside the workspace. Requires user approval.",
                parametersJson = fsWriteParameters,
            ),
            ModelToolDefinition(
                name = ToolPolicy.SHELL_EXEC,
                description = "Run a shell command inside the cloud container. " +
                    "Use /workspace for files and keep commands short-lived.",
                parametersJson = shellExecParameters,
            ),
        )
    }
}
