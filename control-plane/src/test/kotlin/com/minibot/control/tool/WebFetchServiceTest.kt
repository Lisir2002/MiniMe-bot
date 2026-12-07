package com.minibot.control.tool

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WebFetchServiceTest {
    private val service = WebFetchService()

    @Test
    fun `rejects non http schemes`() {
        val error = assertFailsWith<ToolException> { service.fetch(WebFetchRequest("file:///etc/passwd")) }
        assertEquals("invalid_url", error.code)
    }

    @Test
    fun `rejects loopback targets`() {
        val error = assertFailsWith<ToolException> { service.fetch(WebFetchRequest("http://127.0.0.1:8787/")) }
        assertEquals("invalid_url", error.code)
    }

    @Test
    fun `rejects private network targets`() {
        val error = assertFailsWith<ToolException> { service.fetch(WebFetchRequest("http://192.168.1.1/")) }
        assertEquals("invalid_url", error.code)
    }
}
