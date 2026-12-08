package com.minibot.control.model

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelCapabilitiesTest {
    private fun definition(capabilities: String) = ModelDefinition(
        id = "test",
        provider = "custom",
        model = "test-model",
        displayName = "test",
        capabilitiesJson = capabilities,
        contextWindow = 32_768,
        inputPrice = 0.0,
        outputPrice = 0.0,
        createdAt = "2026-01-01T00:00:00Z",
    )

    @Test
    fun `array capabilities recognize vision aliases`() {
        assertTrue(ModelCapabilities.supportsVision(definition("""["vision","tools"]""")))
        assertTrue(ModelCapabilities.supportsVision(definition("""["multimodal"]""")))
        assertTrue(ModelCapabilities.supportsVision(definition("""["image_input"]""")))
        assertFalse(ModelCapabilities.supportsVision(definition("""["tools"]""")))
    }

    @Test
    fun `object capabilities accept boolean flags`() {
        assertTrue(ModelCapabilities.supportsVision(definition("""{"vision":true,"tools":true}""")))
        assertFalse(ModelCapabilities.supportsVision(definition("""{"vision":false}""")))
    }

    @Test
    fun `empty or invalid capabilities are not vision`() {
        assertFalse(ModelCapabilities.supportsVision(definition("[]")))
        assertFalse(ModelCapabilities.supportsVision(definition("")))
        assertFalse(ModelCapabilities.supportsVision(definition("not-json")))
    }
}
