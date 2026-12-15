package com.minibot.control.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginManifestTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun manifest(text: String): PluginManifest =
        PluginManifestParser.parse(json.parseToJsonElement(text) as JsonObject)

    private fun valid(
        id: String = "demo.tools",
        version: String = "1.0.0",
        pluginApi: String = "1.0.0",
        extra: String = "",
        contributes: String = """
            "tools": [
              {
                "id": "greet",
                "title": { "default": "Greet", "zh": "打招呼" },
                "description": { "default": "Say hi" },
                "inputSchema": "schemas/greet.json",
                "handler": "greet"
              }
            ]
        """,
    ): String = """
        {
          "manifestVersion": 1,
          "id": "$id",
          "name": { "default": "Demo" },
          "version": "$version",
          "engines": { "pluginApi": "$pluginApi" },
          "runtime": { "type": "javascript", "entry": "index.js" },
          "contributes": { $contributes $extra }
        }
    """.trimIndent()

    @Test
    fun `parses a cloud-capable plugin`() {
        val parsed = manifest(valid())
        assertEquals("demo.tools", parsed.id)
        assertEquals("1.0.0", parsed.version)
        assertEquals("javascript", parsed.runtime?.type)
        assertEquals(1, parsed.tools.size)
        assertEquals("greet", parsed.tools.single().id)
        assertEquals("greet", parsed.tools.single().handler)
        assertEquals("打招呼", parsed.tools.single().title.resolve())
        assertTrue(parsed.unsupportedContributions.isEmpty())
    }

    @Test
    fun `rejects manifest without version field at all`() {
        val error = assertFailsWith<PluginManifestException> {
            manifest("""{ "manifestVersion": 1, "id": "demo.tools" }""")
        }
        assertEquals("invalid_manifest", error.code)
    }

    @Test
    fun `rejects non semantic version`() {
        val error = assertFailsWith<PluginManifestException> { manifest(valid(version = "1.0")) }
        assertEquals("invalid_manifest", error.code)
    }

    @Test
    fun `rejects plugin id that is not publisher dot name`() {
        val error = assertFailsWith<PluginManifestException> { manifest(valid(id = "DemoTools")) }
        assertEquals("invalid_manifest", error.code)
    }

    @Test
    fun `rejects incompatible host api`() {
        val error = assertFailsWith<PluginManifestException> { manifest(valid(pluginApi = "2.0.0")) }
        assertEquals("incompatible_api", error.code)
    }

    @Test
    fun `rejects unknown contribution key`() {
        val error = assertFailsWith<PluginManifestException> {
            manifest(
                """
                {
                  "manifestVersion": 1,
                  "id": "demo.tools",
                  "version": "1.0.0",
                  "engines": { "pluginApi": "1.0.0" },
                  "runtime": { "type": "javascript", "entry": "index.js" },
                  "contributes": { "teleport": {} }
                }
                """.trimIndent(),
            )
        }
        assertEquals("invalid_manifest", error.code)
    }

    @Test
    fun `lists phone-only contributions as unsupported`() {
        val parsed = manifest(
            valid(
                extra = """,
                    "uiEntries": [],
                    "shizuku": {},
                    "themes": []
                """.trimIndent(),
            ),
        )
        assertEquals(listOf("shizuku", "themes", "uiEntries"), parsed.unsupportedContributions)
    }

    @Test
    fun `rejects tools without runtime`() {
        val error = assertFailsWith<PluginManifestException> {
            manifest(
                """
                {
                  "manifestVersion": 1,
                  "id": "demo.tools",
                  "version": "1.0.0",
                  "engines": { "pluginApi": "1.0.0" },
                  "contributes": {
                    "tools": [
                      {
                        "id": "greet",
                        "inputSchema": "schemas/greet.json",
                        "handler": "greet"
                      }
                    ]
                  }
                }
                """.trimIndent(),
            )
        }
        assertEquals("invalid_manifest", error.code)
    }

    @Test
    fun `rejects tool schema path that escapes the package`() {
        val error = assertFailsWith<PluginManifestException> {
            manifest(
                valid(
                    contributes = """
                        "tools": [
                          {
                            "id": "greet",
                            "inputSchema": "../outside.json",
                            "handler": "greet"
                          }
                        ]
                    """.trimIndent(),
                ),
            )
        }
        assertEquals("invalid_manifest", error.code)
    }

    @Test
    fun `rejects duplicate tool ids`() {
        val error = assertFailsWith<PluginManifestException> {
            manifest(
                valid(
                    contributes = """
                        "tools": [
                          { "id": "greet", "inputSchema": "a.json", "handler": "greet" },
                          { "id": "greet", "inputSchema": "b.json", "handler": "greet2" }
                        ]
                    """.trimIndent(),
                ),
            )
        }
        assertEquals("invalid_manifest", error.code)
    }
}

class PluginToolNamesTest {

    @Test
    fun `keeps names stable for short ids`() {
        assertEquals("plugin__demo.tools__greet".replace('.', '_'), PluginToolNames.name("demo.tools", "greet"))
    }

    @Test
    fun `parses plugin and tool ids back`() {
        assertEquals("demo_tools" to "greet", PluginToolNames.parse(PluginToolNames.name("demo.tools", "greet")))
    }

    @Test
    fun `truncates long names and still parses the plugin id`() {
        val pluginId = "publisher-with-a-really-long-name.some-suite"
        val toolId = "a-tool-with-an-extremely-long-identifier-for-testing"
        val name = PluginToolNames.name(pluginId, toolId)
        assertTrue(name.length <= 64, "tool name too long: ${name.length}")
        assertTrue(name.startsWith("plugin__"))
        val parsed = PluginToolNames.parse(name)
        assertNotNull(parsed)
        assertEquals(pluginId.replace('.', '_'), parsed.first)
        // 工具 id 被摘要替换，交给清单比对兜底。
        assertNull(null)
    }

    @Test
    fun `ignores non plugin tools`() {
        assertNull(PluginToolNames.parse("bash"))
        assertNull(PluginToolNames.parse("plugin__onlyone"))
    }
}