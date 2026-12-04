package com.minibot.control.container

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.jupiter.api.Test

class RegistryTagProbeTest {
    @Test
    fun `ghcr tags response is parsed into tag names`() {
        val body = """{"name":"lisir2002/minibot-base","tags":["alpine-amd64"]}"""

        assertEquals(setOf("alpine-amd64"), RegistryTagProbe.tagsFromJson(body))
    }

    @Test
    fun `multiple tags are all returned`() {
        val body = """{"name":"lisir2002/minibot-base","tags":["alpine-amd64","debian-amd64","ubuntu-arm64"]}"""

        assertEquals(
            setOf("alpine-amd64", "debian-amd64", "ubuntu-arm64"),
            RegistryTagProbe.tagsFromJson(body),
        )
    }

    @Test
    fun `response without tags yields an empty set`() {
        assertEquals(emptySet(), RegistryTagProbe.tagsFromJson("""{"name":"lisir2002/minibot-base"}"""))
    }

    @Test
    fun `malformed body does not throw`() {
        assertEquals(emptySet(), RegistryTagProbe.tagsFromJson("not json"))
    }

    @Test
    fun `token is read from token field`() {
        assertEquals("abc", RegistryTagProbe.tokenFromJson("""{"token":"abc"}"""))
    }

    @Test
    fun `docker hub access_token field is supported`() {
        assertEquals("abc", RegistryTagProbe.tokenFromJson("""{"access_token":"abc"}"""))
    }

    @Test
    fun `missing token returns null`() {
        assertNull(RegistryTagProbe.tokenFromJson("""{"error":"unauthorized"}"""))
    }
}
