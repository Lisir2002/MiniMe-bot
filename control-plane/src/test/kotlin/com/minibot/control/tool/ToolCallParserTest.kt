package com.minibot.control.tool

import com.minibot.control.model.ModelToolCall
import com.minibot.control.session.SessionRecord
import com.minibot.control.session.TurnRecord
import com.minibot.control.session.TurnStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ToolCallParserTest {
    private val turn = TurnRecord(
        id = "turn-1",
        sessionId = "session-1",
        clientMessageId = null,
        status = TurnStatus.RUNNING,
        queueOrder = 1,
        createdSeq = 1,
        createdAt = "2026-01-01T00:00:00Z",
        startedAt = null,
        finishedAt = null,
        errorCode = null,
        errorMessage = null,
    )
    private val session = SessionRecord(
        id = "session-1",
        profileId = "profile-1",
        workspaceId = "ws",
        title = "t",
        modelBindingId = null,
        lastSeq = 0,
        createdAt = "2026-01-01T00:00:00Z",
        updatedAt = "2026-01-01T00:00:00Z",
    )

    private fun call(name: String, arguments: String) = ModelToolCall(id = "call-1", name = name, arguments = arguments)

    @Test
    fun `read tool builds a bounded sed command`() {
        val request = ToolCallParser.parse(
            call("fs.read", """{"path":"README.md","startLine":10,"endLine":20}"""),
            turn,
            session,
        )
        assertEquals("/workspace", request.cwd)
        assertTrue(request.command.startsWith("sed -n '10,20p' -- '/workspace/README.md'"))
        // 写前版本校验要靠这个字段定位文件，读路径必须一起带上。
        assertEquals("/workspace/README.md", request.filePath)
    }

    @Test
    fun `path traversal is rejected`() {
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("fs.read", """{"path":"../../etc/passwd"}"""), turn, session)
        }
    }

    @Test
    fun `container absolute path outside workspace is allowed`() {
        // 与本地一致：容器自身文件系统可以直接读写，真正的边界是容器隔离而非路径白名单。
        val read = ToolCallParser.parse(call("fs.read", """{"path":"/etc/passwd"}"""), turn, session)
        assertTrue(read.command.endsWith("'/etc/passwd'"), read.command)
        val write = ToolCallParser.parse(call("fs.write", """{"path":"/tmp/a.sh","content":"x"}"""), turn, session)
        assertTrue(write.command.contains("'/tmp/a.sh'"), write.command)
    }

    @Test
    fun `logical workspace path maps to real root only once`() {
        val scoped = session.copy(workspacePath = "/workspace/cloud-file")

        val list = ToolCallParser.parse(call("list", """{"args":"-la /workspace"}"""), turn, scoped)
        assertTrue(list.command.contains("'/workspace/cloud-file'"))
        assertTrue(!list.command.contains("/workspace/cloud-file/cloud-file"))

        val read = ToolCallParser.parse(call("readFile", """{"path":"/workspace/doc2.txt"}"""), turn, scoped)
        assertTrue(read.command.endsWith("'/workspace/cloud-file/doc2.txt'"))

        val relative = ToolCallParser.parse(call("readFile", """{"path":"doc2.txt"}"""), turn, scoped)
        assertTrue(relative.command.endsWith("'/workspace/cloud-file/doc2.txt'"))

        val real = ToolCallParser.parse(call("list", """{"args":"-la /workspace/cloud-file"}"""), turn, scoped)
        assertTrue(real.command.contains("'/workspace/cloud-file'"))
        assertTrue(!real.command.contains("/workspace/cloud-file/cloud-file"))

        val search = ToolCallParser.parse(
            call("search", """{"args":"Linux /workspace/cloud-file"}"""),
            turn,
            scoped,
        )
        assertTrue(search.command.contains("'/workspace/cloud-file'"))
        assertTrue(!search.command.contains("/workspace/cloud-file/cloud-file"))
    }


    @Test
    fun `browser keeps action and raw arguments for the app bridge`() {
        val request = ToolCallParser.parse(
            call("browser", """{"action":"navigate","url":"https://example.com"}"""),
            turn,
            session.copy(workspacePath = "/workspace/cloud-file"),
        )
        assertEquals("browser", request.tool)
        assertEquals("browser navigate https://example.com", request.command)
        assertEquals("navigate", request.browser?.action)
        assertTrue(request.browser?.argumentsJson?.contains("example.com") == true)
        assertEquals("/workspace/cloud-file", request.cwd)
    }

    @Test
    fun `browser rejects unknown actions`() {
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("browser", """{"action":"rm -rf"}"""), turn, session)
        }
    }

    @Test
    fun `memory parses shared local parameters`() {
        val request = ToolCallParser.parse(
            call(
                "memory",
                """{"action":"edit","name":"conventions","scope":"global","edits":[{"old_string":"旧","new_string":"新"}]}""",
            ),
            turn,
            session,
        )
        assertEquals("memory", request.tool)
        assertEquals("memory edit", request.command)
        assertEquals("global", request.memory?.scope)
        assertEquals("conventions", request.memory?.name)
        assertEquals("新", request.memory?.edits?.single()?.newString)
    }

    @Test
    fun `search tolerates no matches and escapes quotes`() {
        val request = ToolCallParser.parse(
            call("fs.search", """{"pattern":"it's","path":"src"}"""),
            turn,
            session,
        )
        assertTrue(request.command.endsWith("|| true"))
        assertTrue(request.command.contains("'it'\\''s'"))
    }

    @Test
    fun `appendFile appends instead of overwriting`() {
        val request = ToolCallParser.parse(
            call("appendFile", """{"path":"log.md","content":"tail"}"""),
            turn,
            session,
        )
        // 追加先拷原文件到临时文件，再逐块 >> 到临时文件，最后 mv 收口，不会写坏已有内容。
        val command = request.command
        assertTrue(command.contains("cat -- '/workspace/log.md' > '/workspace/log.md.minibot-tmp'"), command)
        assertTrue(command.contains("base64 -d >> '/workspace/log.md.minibot-tmp'"), command)
        assertTrue(command.contains("mv -f -- '/workspace/log.md.minibot-tmp' '/workspace/log.md'"), command)
        assertTrue(request.append)
    }

    @Test
    fun `write rejects oversized content and carries payload as base64`() {
        // 内容里的换行与脚本标记不再需要特判：命令走 base64 单行传递。
        val tricky = ToolCallParser.parse(
            call("fs.write", """{"path":"a.txt","content":"line\nMINIBOT_EOF\n$(rm -rf /)\nline"}"""),
            turn,
            session,
        )
        assertTrue(tricky.command.contains("base64 -d"), tricky.command)
        assertTrue(!tricky.command.contains("MINIBOT_EOF"), tricky.command)
        assertTrue(!tricky.command.contains("rm -rf"), tricky.command)
        // 40KB 现在会自动分块，不再要求模型自己拆；只有超过 4MB 才拒绝。
        val large = ToolCallParser.parse(
            call("fs.write", """{"path":"a.txt","content":"${"x".repeat(40_000)}"}"""),
            turn,
            session,
        )
        assertTrue(large.command.split("base64 -d").size - 1 >= 4, "应分成多块写入")
        assertFailsWith<ToolException> {
            ToolCallParser.parse(
                call("fs.write", """{"path":"a.txt","content":"${"x".repeat(5 * 1024 * 1024)}"}"""),
                turn,
                session,
            )
        }
    }


    @Test
    fun `definitions use local container names`() {
        assertEquals(
            listOf("readFile", "list", "search", "writeFile", "appendFile", "editFile", "Bash", "webfetch", "websearch", "viewImage", "browser", "todo", "askUserQuestion", "planMode", "sendFile", "generateImage", "terminal", "loadSkill", "installSkill", "memory", "task", "messageParent"),
            ToolCatalog.definitions().map { it.name },
        )
    }

    @Test
    fun `loadSkill parses skill name`() {
        val request = ToolCallParser.parse(
            call("loadSkill", """{"skill_name":"demo"}"""),
            turn,
            session,
        )
        assertEquals("loadSkill", request.tool)
        assertEquals("demo", request.skillName)
        assertTrue(request.command.startsWith("loadSkill "))
    }

    @Test
    fun `websearch parses query without container dependency`() {
        val request = ToolCallParser.parse(
            call("websearch", """{"query":"MiniMe 云端搜索"}"""),
            turn,
            session,
        )
        assertEquals("websearch", request.tool)
        assertEquals("MiniMe 云端搜索", request.webSearch?.query)
        assertTrue(request.webSearch != null)
    }

    @Test
    fun `todo parses complete snapshot`() {
        val request = ToolCallParser.parse(
            call(
                "todo",
                """{"items":[{"subject":"分析项目结构","status":"completed"},{"subject":"补齐测试","priority":2}]}""",
            ),
            turn,
            session,
        )
        assertEquals("todo", request.tool)
        assertTrue(request.todo?.itemsJson?.contains("分析项目结构") == true)
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("todo", """{"items":"not-array"}"""), turn, session)
        }
    }

    @Test
    fun `editFile parses exact edits and maps workspace path`() {
        val request = ToolCallParser.parse(
            call(
                "editFile",
                """{"path":"/workspace/app/Main.kt","edits":[{"old_string":"fun a()","new_string":"fun b()","replace_all":true}]}""",
            ),
            turn,
            session,
        )
        assertEquals("editFile", request.tool)
        assertEquals("app/Main.kt", request.fileEdit?.path)
        assertEquals(1, request.fileEdit?.edits?.size)
        assertEquals(true, request.fileEdit?.edits?.first()?.replaceAll)
        assertEquals("editFile /workspace/app/Main.kt", request.command)
        // 编辑与写入共用同一套版本校验，必须带上容器内绝对路径才能比对指纹。
        assertEquals("/workspace/app/Main.kt", request.filePath)
    }

    @Test
    fun `editFile outside workspace routes to container path`() {
        val request = ToolCallParser.parse(
            call("editFile", """{"path":"/etc/hosts","edits":[{"old_string":"a","new_string":"b"}]}"""),
            turn,
            session,
        )
        assertEquals("/etc/hosts", request.fileEdit?.containerPath)
    }

    @Test
    fun `readFile accepts local parameter names`() {
        val request = ToolCallParser.parse(
            call("readFile", """{"path":"src/a.kt","start_line":10,"end_line":20}"""),
            turn,
            session,
        )
        assertEquals("readFile", request.tool)
        assertEquals("/workspace", request.cwd)
        assertTrue(request.command.startsWith("sed -n '10,20p' -- '/workspace/src/a.kt'"))
    }

    @Test
    fun `writeFile honors overwrite flag`() {
        val request = ToolCallParser.parse(
            call("writeFile", """{"path":"a.txt","content":"x","overwrite":false}"""),
            turn,
            session,
        )
        assertTrue(request.command.contains("if [ -e '/workspace/a.txt' ]"))
        assertTrue(request.command.contains("exit 17"))
        assertTrue(request.command.contains("Wrote %s (%s bytes)"))
        assertTrue(request.command.contains("mv -f -- '/workspace/a.txt.minibot-tmp' '/workspace/a.txt'"))
    }

    @Test
    fun `list accepts ls style args and bounds output`() {
        val request = ToolCallParser.parse(
            call("list", """{"args":"-la /workspace"}"""),
            turn,
            session,
        )
        assertEquals("list", request.tool)
        assertEquals("ls --color=never -la '/workspace' | head -n 500", request.command)
    }

    @Test
    fun `search accepts rg style args and rejects paths outside workspace`() {
        val request = ToolCallParser.parse(
            call("search", """{"args":"-n \"fun main\" /workspace/app"}"""),
            turn,
            session,
        )
        assertTrue(request.command.contains("rg --line-number --no-heading --with-filename --color=never"))
        assertTrue(request.command.contains("grep -rIn"))
        assertTrue(request.command.contains("'/workspace/app'"))
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("search", """{"args":"-n foo /etc/passwd"}"""), turn, session)
        }
    }

    @Test
    fun `Bash uses seconds timeout and elevate flag`() {
        val request = ToolCallParser.parse(
            call("Bash", """{"command":"pwd","timeout":1800,"elevate":true}"""),
            turn,
            session,
        )
        assertEquals("Bash", request.tool)
        assertEquals(1_800_000L, request.timeoutMs)
        assertTrue(request.elevate)
    }

    @Test
    fun `unknown tools are rejected`() {
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("browser.open", "{}"), turn, session)
        }
    }

    @Test
    fun `ask user question accepts one to four questions`() {
        val request = ToolCallParser.parse(
            call(
                "askUserQuestion",
                """{"questions":[{"question":"选哪个？","header":"方案","options":[{"label":"A","description":"甲"},{"label":"B","description":"乙"}]}]}""",
            ),
            turn,
            session,
        )
        assertEquals("askUserQuestion 1 questions", request.command)
        assertTrue(request.askUserQuestion?.questionsJson.orEmpty().contains("选哪个"))
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("askUserQuestion", """{"questions":[]}"""), turn, session)
        }
    }

    @Test
    fun `plan mode requires enter or exit and a reason`() {
        val request = ToolCallParser.parse(
            call("planMode", """{"action":"enter","reason":"先设计方案"}"""),
            turn,
            session,
        )
        assertEquals("enter", request.planMode?.action)
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("planMode", """{"action":"jump","reason":"x"}"""), turn, session)
        }
    }

    @Test
    fun `send file and generate image carry structured requests`() {
        val send = ToolCallParser.parse(
            call("sendFile", """{"paths":["/workspace/a.txt"],"names":["报告"]}"""),
            turn,
            session,
        )
        assertEquals(listOf("/workspace/a.txt"), send.sendFile?.paths)
        assertEquals(listOf("报告"), send.sendFile?.names)

        val image = ToolCallParser.parse(
            call("generateImage", """{"prompt":"一只猫","size":"1024x1024","n":2,"output_path":"generated/cat.jpg"}"""),
            turn,
            session,
        )
        assertEquals("一只猫", image.generateImage?.prompt)
        assertEquals(2, image.generateImage?.n)
    }

    @Test
    fun `terminal parses tab actions`() {
        val start = ToolCallParser.parse(
            call("terminal", """{"action":"start","command":"python3 -m http.server","title":"服务","notify":true}"""),
            turn,
            session,
        )
        assertEquals("start", start.terminal?.action)
        assertEquals(true, start.terminal?.notify)

        val read = ToolCallParser.parse(
            call("terminal", """{"action":"read","tab_id":"term-1","full":true}"""),
            turn,
            session,
        )
        assertEquals(true, read.terminal?.full)
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("terminal", """{"action":"sleep"}"""), turn, session)
        }
    }

    @Test
    fun `viewImage takes local parameter names`() {
        val multiple = ToolCallParser.parse(
            call("viewImage", """{"images":["a.png","/tmp/shot.jpg"],"prompt":"看报错","detail":"original"}""" ),
            turn,
            session,
        )
        assertEquals(listOf("/workspace/a.png", "/tmp/shot.jpg"), multiple.imageView?.paths)
        assertEquals("看报错", multiple.imageView?.prompt)
        assertEquals("original", multiple.imageView?.detail)

        val followUp = ToolCallParser.parse(
            call("viewImage", """{"id":"ab12cd34","prompt":"第二张里的数字是多少"}"""),
            turn,
            session,
        )
        assertEquals("ab12cd34", followUp.imageView?.id)
        assertEquals(emptyList<String>(), followUp.imageView?.paths)

        // images 与 id 同时给是歧义用法，直接报错；空 images + id 是正常的追问。
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("viewImage", """{"images":["a.png"],"id":"x"}"""), turn, session)
        }
        assertFailsWith<ToolException> {
            ToolCallParser.parse(
                call("viewImage", """{"images":["a.png","b.png","c.png","d.png","e.png","f.png"]}"""),
                turn,
                session,
            )
        }
        assertFailsWith<ToolException> {
            ToolCallParser.parse(call("viewImage", """{}"""), turn, session)
        }
    }

    @Test
    fun `generateImage accepts quality and background`() {
        val image = ToolCallParser.parse(
            call(
                "generateImage",
                """{"prompt":"贴纸","n":3,"quality":"hd","background":"transparent","moderation":"strict"}""",
            ),
            turn,
            session,
        )
        assertEquals("hd", image.generateImage?.quality)
        assertEquals("transparent", image.generateImage?.background)
        assertEquals("strict", image.generateImage?.moderation)
        assertEquals(3, image.generateImage?.n)
    }
}
