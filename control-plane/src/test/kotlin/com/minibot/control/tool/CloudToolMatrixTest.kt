package com.minibot.control.tool

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CloudToolMatrixTest {
    @Test
    fun `matrix covers every local tool and matches the exposed catalog`() {
        assertEquals(25, CloudToolMatrix.all.size)
        assertEquals(25, CloudToolMatrix.all.map { it.name }.distinct().size)
        assertEquals(
            ToolCatalog.definitions().map { it.name }.toSet(),
            CloudToolMatrix.supported.map { it.name }.toSet(),
        )
        assertTrue(CloudToolMatrix.supported.all { it.reason == null })
        assertTrue(CloudToolMatrix.all.filterNot { it.available }.all { it.reason != null })
    }
}
