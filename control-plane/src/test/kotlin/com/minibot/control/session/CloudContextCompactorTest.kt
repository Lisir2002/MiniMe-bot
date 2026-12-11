package com.minibot.control.session

import com.minibot.control.model.BindingStatus
import com.minibot.control.model.CredentialScope
import com.minibot.control.model.CredentialStatus
import com.minibot.control.model.FakeModelStore
import com.minibot.control.model.ModelBinding
import com.minibot.control.model.ModelDefinition
import com.minibot.control.model.ModelGateway
import com.minibot.control.model.ModelService
import com.minibot.control.security.SecretVault
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CloudContextCompactorTest {
    private val profile = "11111111-1111-1111-1111-111111111111"

    private data class Fixture(
        val store: FakeSessionStore,
        val models: ModelService,
        val gateway: ModelGateway,
        val binding: com.minibot.control.model.ResolvedModelBinding,
        val session: SessionRecord,
        val server: HttpServer,
    )

    private fun fixture(summaryResponse: String = "handoff", status: Int = 200): Fixture {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newSingleThreadExecutor()
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            if (status != 200) {
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
                return@createContext
            }
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use {
                val escaped = summaryResponse.replace("\\", "\\\\").replace("\"", "\\\"")
                it.write(
                    """
                    data: {"choices":[{"delta":{"content":"$escaped"},"finish_reason":null}]}

                    data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """.trimIndent().toByteArray(),
                )
            }
        }
        server.start()
        val store = FakeSessionStore()
        val modelStore = FakeModelStore()
        val vault = SecretVault(ByteArray(32) { it.toByte() })
        val encrypted = vault.encrypt("sk-test")
        val credentialId = UUID.randomUUID().toString()
        modelStore.credentials[credentialId] = com.minibot.control.model.ProviderCredential(
            id = credentialId,
            scope = CredentialScope.CLOUD_SERVER,
            provider = "openai",
            baseUrl = "http://127.0.0.1:${server.address.port}/v1",
            encryptedSecret = encrypted.ciphertext,
            secretNonce = encrypted.nonce,
            keyVersion = encrypted.keyVersion,
            status = CredentialStatus.ACTIVE,
            createdAt = "2026-12-08T00:00:00Z",
            revokedAt = null,
        )
        val definitionId = UUID.randomUUID().toString()
        modelStore.definitions[definitionId] = ModelDefinition(
            id = definitionId,
            provider = "openai",
            model = "gpt-4o-mini",
            displayName = "test",
            capabilitiesJson = "[]",
            // 必须高于模型压缩的最小窗口阈值，否则压缩器会退回确定性裁剪，测不到摘要路径。
            contextWindow = 200_000,
            inputPrice = 0.0,
            outputPrice = 0.0,
            createdAt = "2026-12-08T00:00:00Z",
        )
        val bindingId = UUID.randomUUID().toString()
        modelStore.bindings[bindingId] = ModelBinding(
            id = bindingId,
            profileId = profile,
            modelDefinitionId = definitionId,
            credentialId = credentialId,
            status = BindingStatus.ACTIVE.name,
            createdAt = "2026-12-08T00:00:00Z",
            updatedAt = "2026-12-08T00:00:00Z",
        )
        val models = ModelService(modelStore, vault, FakeContainerService())
        val session = store.createSession(profile, "workspace", "压缩测试", bindingId)
        return Fixture(store, models, ModelGateway(models), models.resolve(bindingId, profile), session, server)
    }

    @Test
    fun `forced compaction appends checkpoint and keeps original messages`() = runBlocking {
        val fixture = fixture()
        try {
            val store = fixture.store
            repeat(80) { index ->
                store.createMessage(
                    sessionId = fixture.session.id,
                    turnId = null,
                    role = if (index % 2 == 0) "user" else "assistant",
                    content = "历史材料$index " + "汉".repeat(400),
                    contentJson = "{}",
                )
            }
            val beforeCount = store.allMessages(fixture.session.id).size
            val compactor = CloudContextCompactor(
                store = store,
                models = fixture.models,
                gateway = fixture.gateway,
                events = EventStore(store, EventHub()),
            )
            val result = compactor.compactIfNeeded(
                session = fixture.session,
                binding = fixture.binding,
                systemPrompt = "system",
                tools = emptyList(),
                force = true,
            )
            assertTrue(result.compacted)
            assertTrue(result.tokensAfter < result.tokensBefore)
            val compaction = assertNotNull(store.latestCompaction(fixture.session.id))
            assertEquals("handoff", compaction.summary)
            assertEquals(beforeCount, store.allMessages(fixture.session.id).size)
            assertTrue(compaction.coveredMessageCount > 0)
        } finally {
            fixture.server.stop(0)
        }
    }

    @Test
    fun `below threshold does not call the model`() = runBlocking {
        val fixture = fixture()
        try {
            repeat(3) {
                fixture.store.createMessage(
                    sessionId = fixture.session.id,
                    turnId = null,
                    role = "user",
                    content = "短消息$it",
                    contentJson = "{}",
                )
            }
            val compactor = CloudContextCompactor(
                store = fixture.store,
                models = fixture.models,
                gateway = fixture.gateway,
                events = EventStore(fixture.store, EventHub()),
            )
            val result = compactor.compactIfNeeded(
                session = fixture.session,
                binding = fixture.binding,
                systemPrompt = "system",
                tools = emptyList(),
            )
            assertFalse(result.compacted)
            assertEquals(null, fixture.store.latestCompaction(fixture.session.id))
        } finally {
            fixture.server.stop(0)
        }
    }

    @Test
    fun `failed summary leaves no checkpoint`() = runBlocking {
        val fixture = fixture(status = 400)
        try {
            repeat(80) {
                fixture.store.createMessage(
                    sessionId = fixture.session.id,
                    turnId = null,
                    role = if (it % 2 == 0) "user" else "assistant",
                    content = "历史$it " + "汉".repeat(400),
                    contentJson = "{}",
                )
            }
            val compactor = CloudContextCompactor(
                store = fixture.store,
                models = fixture.models,
                gateway = fixture.gateway,
                events = EventStore(fixture.store, EventHub()),
            )
            val result = compactor.compactIfNeeded(
                session = fixture.session,
                binding = fixture.binding,
                systemPrompt = "system",
                tools = emptyList(),
                force = true,
            )
            assertFalse(result.compacted)
            assertEquals(null, fixture.store.latestCompaction(fixture.session.id))
            assertTrue(fixture.store.allMessages(fixture.session.id).isNotEmpty())
        } finally {
            fixture.server.stop(0)
        }
    }
}
