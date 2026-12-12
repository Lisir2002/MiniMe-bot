package com.minibot.control.tool

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CloudFileVersionsTest {
    @Test
    fun `records and reads fingerprint per session`() {
        val versions = CloudFileVersions()
        versions.record("s1", "/workspace/a.md", "12:1700000000")
        assertEquals("12:1700000000", versions.get("s1", "/workspace/a.md"))
        // 另一个会话没读过这个文件，不该继承别人的基线。
        assertNull(versions.get("s2", "/workspace/a.md"))
    }

    @Test
    fun `write refresh keeps later writes clean`() {
        val versions = CloudFileVersions()
        versions.record("s1", "/workspace/a.md", "12:1")
        assertEquals("12:1", versions.get("s1", "/workspace/a.md"))
        versions.record("s1", "/workspace/a.md", "20:2")
        assertEquals("20:2", versions.get("s1", "/workspace/a.md"))
    }

    @Test
    fun `blank identifiers are ignored`() {
        val versions = CloudFileVersions()
        versions.record("", "/workspace/a.md", "1:1")
        versions.record("s1", "  ", "1:1")
        versions.record("s1", "/workspace/a.md", " ")
        assertNull(versions.get("s1", "/workspace/a.md"))
        assertEquals(0, versions.trackedSessionCount())
    }

    @Test
    fun `oldest entries are evicted past the cap`() {
        val versions = CloudFileVersions(maxEntriesPerSession = 2)
        versions.record("s1", "a", "1")
        versions.record("s1", "b", "2")
        versions.record("s1", "c", "3")
        assertEquals(2, versions.trackedEntryCount("s1"))
        assertNull(versions.get("s1", "a"))
        assertEquals("3", versions.get("s1", "c"))
    }

    @Test
    fun `clear session drops everything`() {
        val versions = CloudFileVersions()
        versions.record("s1", "a", "1")
        versions.clearSession("s1")
        assertNull(versions.get("s1", "a"))
        assertEquals(0, versions.trackedSessionCount())
    }
}
