package com.minibot.tool

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ToolSpecTest {
    @Test
    fun `schema keeps required order and optional fields`() {
        val spec = ToolSpec(
            name = "readFile",
            description = "读取文件",
            parameters = listOf(
                ToolParameter("path", ParameterType.STRING, "路径"),
                ToolParameter("start_line", ParameterType.INTEGER, "起始行", required = false, schemaExtras = mapOf("minimum" to 1)),
            ),
            additionalProperties = false,
        )
        val map = spec.toJsonSchemaMap()
        assertEquals("object", map["type"])
        @Suppress("UNCHECKED_CAST")
        val required = map["required"] as List<String>
        assertEquals(listOf("path"), required)
        @Suppress("UNCHECKED_CAST")
        val properties = map["properties"] as Map<String, Map<String, Any>>
        assertEquals("integer", properties.getValue("start_line")["type"])
        assertEquals(1, properties.getValue("start_line")["minimum"])
        assertFalse(map.getValue("additionalProperties") as Boolean)
    }

    @Test
    fun `array parameter always carries items`() {
        val spec = ToolSpec(
            name = "todo",
            description = "待办",
            parameters = listOf(
                ToolParameter("items", ParameterType.ARRAY, "条目", itemsSchema = mapOf("type" to "object")),
            ),
        )
        val json = spec.toJsonSchema().toString()
        assertTrue(json.contains("\"items\":{\"type\":\"object\"}"))
    }
}

class MemoryToolSpecTest {
    @Test
    fun `memory spec exposes local actions and scopes`() {
        val spec = MemoryToolSpec.spec
        assertEquals("memory", spec.name)
        val action = spec.parameters.first { it.name == "action" }
        assertEquals(listOf("read", "save", "edit", "delete", "list"), action.enum)
        val scope = spec.parameters.first { it.name == "scope" }
        assertEquals(listOf("project", "global"), scope.enum)
        assertTrue(spec.toJsonSchema().toString().contains("\"items\""))
    }
}
