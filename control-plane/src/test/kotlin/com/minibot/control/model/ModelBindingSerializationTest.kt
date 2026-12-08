package com.minibot.control.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/** 绑定列表直接走 Ktor 内容协商；DTO 必须可序列化，否则接口会以 500 结束。 */
class ModelBindingSerializationTest {

    @Test
    fun `binding roundtrip keeps all fields`() {
        val binding = ModelBinding(
            id = "binding-1",
            profileId = "profile-1",
            modelDefinitionId = "definition-1",
            credentialId = "credential-1",
            status = "ACTIVE",
            createdAt = "2026-12-08T00:00:00Z",
            updatedAt = "2026-12-08T00:00:00Z",
        )

        val json = Json { encodeDefaults = true }
        val encoded = json.encodeToString(ModelBinding.serializer(), binding)
        val decoded = json.decodeFromString(ModelBinding.serializer(), encoded)

        assertEquals(binding, decoded)
    }
}
