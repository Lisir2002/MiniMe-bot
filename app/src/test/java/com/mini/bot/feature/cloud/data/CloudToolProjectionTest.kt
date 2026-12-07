package com.mini.bot.feature.cloud.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class CloudToolProjectionTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `legacy names project to local tool names`() {
        assertEquals("readFile", CloudToolProjection.name("fs.read"))
        assertEquals("list", CloudToolProjection.name("fs.list"))
        assertEquals("search", CloudToolProjection.name("fs.search"))
        assertEquals("writeFile", CloudToolProjection.name("fs.write"))
        assertEquals("editFile", CloudToolProjection.name("fs.edit"))
        assertEquals("bash", CloudToolProjection.name("shell.exec"))
        assertEquals("bash", CloudToolProjection.name("Bash"))
    }

    @Test
    fun `file commands expose a path argument for the shared card`() {
        val edit = CloudToolProjection.args("editFile", "editFile /workspace/app/Main.kt")
        assertEquals("/workspace/app/Main.kt", json.parseToJsonElement(edit).jsonObject["path"]?.jsonPrimitive?.content)

        val read = CloudToolProjection.args("readFile", "sed -n '1,20p' -- '/workspace/a.txt'")
        assertEquals("/workspace/a.txt", json.parseToJsonElement(read).jsonObject["path"]?.jsonPrimitive?.content)

        val write = CloudToolProjection.args("writeFile", "mkdir -p -- '/workspace/app' && cat > '/workspace/app/a.kt' <<'EOF'\nx\nEOF")
        assertEquals("/workspace/app/a.kt", json.parseToJsonElement(write).jsonObject["path"]?.jsonPrimitive?.content)
    }
}
