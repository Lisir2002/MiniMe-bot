package com.minibot.control.plugin

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PluginPackageTest {

    private fun zip(entries: Map<String, String>): ByteArray {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use { out ->
            entries.forEach { (name, content) ->
                out.putNextEntry(ZipEntry(name))
                out.write(content.toByteArray())
                out.closeEntry()
            }
        }
        return buffer.toByteArray()
    }

    private fun target(): Path = Files.createTempDirectory("plugin-target-")

    private val manifest = """
        {
          "manifestVersion": 1,
          "id": "demo.tools",
          "name": { "default": "Demo" },
          "version": "1.0.0",
          "engines": { "pluginApi": "1.0.0" },
          "runtime": { "type": "javascript", "entry": "index.js" },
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
    """.trimIndent()

    private val schema = """{ "type": "object", "properties": { "name": { "type": "string" } } }"""

    @Test
    fun `extracts a well formed package`() {
        val dir = target()
        val bytes = zip(
            mapOf(
                "plugin.json" to manifest,
                "index.js" to "export default {}",
                "schemas/greet.json" to schema,
            ),
        )
        val extracted = PluginPackage.extract(bytes.inputStream(), dir)
        assertEquals("demo.tools", extracted.manifest.id)
        assertEquals(3, extracted.entryCount)
        assertTrue(extracted.contentSha256.isNotBlank())
        assertTrue(Files.exists(dir.resolve("index.js")))
        assertEquals(extracted.contentSha256, PluginPackage.contentHash(dir))
    }

    @Test
    fun `rejects entries that escape the target directory`() {
        val dir = target()
        val bytes = zip(
            mapOf(
                "plugin.json" to manifest,
                "../evil.js" to "boom",
            ),
        )
        val error = assertFailsWith<PluginManifestException> {
            PluginPackage.extract(bytes.inputStream(), dir)
        }
        assertEquals("invalid_package", error.code)
    }

    @Test
    fun `rejects package without manifest`() {
        val dir = target()
        val bytes = zip(mapOf("index.js" to "export default {}"))
        val error = assertFailsWith<PluginManifestException> {
            PluginPackage.extract(bytes.inputStream(), dir)
        }
        assertEquals("invalid_package", error.code)
    }

    @Test
    fun `rejects package whose declared schema is missing`() {
        val dir = target()
        val bytes = zip(
            mapOf(
                "plugin.json" to manifest,
                "index.js" to "export default {}",
            ),
        )
        val error = assertFailsWith<PluginManifestException> {
            PluginPackage.extract(bytes.inputStream(), dir)
        }
        assertEquals("invalid_package", error.code)
    }

    @Test
    fun `rejects package whose runtime entry is missing`() {
        val dir = target()
        val bytes = zip(
            mapOf(
                "plugin.json" to manifest,
                "schemas/greet.json" to schema,
            ),
        )
        val error = assertFailsWith<PluginManifestException> {
            PluginPackage.extract(bytes.inputStream(), dir)
        }
        assertEquals("invalid_package", error.code)
    }

    @Test
    fun `rejects absolute path entries`() {
        val dir = target()
        val bytes = zip(
            mapOf(
                "plugin.json" to manifest,
                "/etc/evil.js" to "boom",
            ),
        )
        val error = assertFailsWith<PluginManifestException> {
            PluginPackage.extract(bytes.inputStream(), dir)
        }
        assertEquals("invalid_package", error.code)
    }
}