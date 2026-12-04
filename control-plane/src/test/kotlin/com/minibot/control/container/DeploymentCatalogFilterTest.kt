package com.minibot.control.container

import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class DeploymentCatalogFilterTest {
    @Test
    fun `only images present in the registry are offered`() {
        val catalog = DeploymentCatalog(
            tagsProvider = { setOf("alpine-amd64") },
        )

        val images = catalog.options().images

        assertEquals(1, images.size)
        assertEquals("alpine-amd64", images.single().id)
        assertEquals("ghcr.io/lisir2002/minibot-base:alpine-amd64", images.single().imageRef)
    }

    @Test
    fun `probe failure keeps the full list so the wizard stays usable`() {
        val catalog = DeploymentCatalog(tagsProvider = { null })

        assertEquals(6, catalog.options().images.size)
    }

    @Test
    fun `unknown tags never leak into the options`() {
        val catalog = DeploymentCatalog(
            tagsProvider = { setOf("alpine-amd64", "test", "latest") },
        )

        val ids = catalog.options().images.map { it.id }

        assertEquals(listOf("alpine-amd64"), ids)
    }

    @Test
    fun `cached tags are reused within the ttl`() {
        var calls = 0
        val catalog = DeploymentCatalog(
            tagsProvider = {
                calls += 1
                setOf("alpine-amd64", "debian-amd64")
            },
        )

        catalog.options()
        catalog.options()

        assertEquals(1, calls)
        assertTrue(catalog.options().images.any { it.id == "debian-amd64" })
    }
}
