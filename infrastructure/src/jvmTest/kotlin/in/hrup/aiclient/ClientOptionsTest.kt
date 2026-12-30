package `in`.hrup.aiclient

import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiConversationItem
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiToolCall
import `in`.hrup.aiclient.model.conversation.AiToolResult
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import `in`.hrup.aiclient.model.tool.AiTool
import `in`.hrup.aiclient.model.value.AiValue
import `in`.hrup.aiclient.provider.AiToolCapabilities
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import `in`.hrup.aiclient.infrastructure.providers.text.ProviderResponseException
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ClientOptionsTest {
    private val prompt = AiMessage(AiRole.USER, listOf(AiContentPart.Text("Hello")))
    private val tool = AiTool("hello", "Say hello", AiValue.Object(mapOf("type" to AiValue.Text("object"))))

    @Test
    fun capabilitiesCanBeReadBeforeCredentialsAreAvailable() {
        HttpClient(MockEngine { error("Unexpected HTTP request") }).use { http ->
            val client = AiClient(http, AiClientConfig(AiProviderId.ZAI, mapOf(
                AiProviderId.ZAI to AiProviderConfig(defaultModel = "glm-5v-turbo"),
            )))
            assertTrue(client.capabilities().nativeToolCalling)
            assertFalse(client.capabilities().structuredOutput)
            for ((provider, models) in AiCatalog.modelsByProvider) {
                for (model in models) {
                    val caps = client.capabilities(provider, model.modelId)
                    assertEquals(provider !in setOf(AiProviderId.BFL, AiProviderId.PERPLEXITY), caps.nativeToolCalling)
                    assertEquals(provider != AiProviderId.BFL && model.modelId != "glm-5v-turbo", caps.structuredOutput)
                    assertEquals(provider == AiProviderId.OPENAI || provider == AiProviderId.XAI, caps.parallelToolCalls)
                }
            }
            assertEquals(AiToolCapabilities(), client.capabilities(AiProviderId.OPENAI, "unlisted"))
        }
    }

    @Test
    fun unsupportedExplicitOptionsFailBeforeAnyProviderOrMcpRequest() = runBlocking {
        HttpClient(MockEngine { error("Unexpected HTTP request") }).use { http ->
            for (provider in AiProviderId.entries) {
                for (flag in listOf(true, false)) {
                    if (provider !in setOf(AiProviderId.OPENAI, AiProviderId.XAI, AiProviderId.PERPLEXITY)) {
                        val client = AiClient(http, AiClientConfig(provider, mapOf(
                            provider to AiProviderConfig(apiKey = "test", store = flag),
                        )))
                        val failure = assertFailsWith<IllegalArgumentException> {
                            if (provider == AiProviderId.BFL) client.generateImage("Hello") else client.generate("Hello")
                        }
                        assertTrue("store" in failure.message.orEmpty())
                    }
                    if (provider in setOf(AiProviderId.BFL, AiProviderId.OPENAI, AiProviderId.XAI)) continue
                    val client = AiClient(http, AiClientConfig(provider, mapOf(provider to AiProviderConfig("test"))))
                    val request = AiRequest(AiModel(provider.defaultModelId), listOf(prompt), parallelToolCalls = flag)
                    val selection = mapOf("unconfigured" to setOf("hello"))
                    assertTrue("parallelToolCalls" in assertFailsWith<IllegalArgumentException> {
                        client.generate(request, mcpTools = selection)
                    }.message.orEmpty())
                    assertTrue("parallelToolCalls" in assertFailsWith<IllegalArgumentException> {
                        client.stream(request, mcpTools = selection).last()
                    }.message.orEmpty())
                }
            }
        }
    }

    @Test
    fun optedInToolTurnsPropagateHttpRefusalAndIncompleteErrors() = runBlocking {
        val refusal = """{"type":"message","content":[{"type":"refusal","refusal":"declined"}]}"""
        val responses = """{"status":"completed","output":[$refusal]}"""
        for (provider in AiProviderId.entries.filter { it != AiProviderId.BFL }) {
            val chat = provider == AiProviderId.KIMI || provider == AiProviderId.ZAI
            for (streaming in listOf(false, true)) {
                val refused = when {
                    chat && streaming -> "data: " + """{"choices":[{"index":0,"delta":{"refusal":"declined"}}]}""" + "\n\n"
                    chat -> """{"choices":[{"finish_reason":"stop","message":{"refusal":"declined"}}]}"""
                    streaming -> "data: " + """{"type":"response.completed","response":$responses}""" + "\n\n"
                    else -> responses
                }
                val incomplete = when {
                    streaming && chat -> "data: " + """{"choices":[{"index":0,"delta":{"reasoning_content":"fixture"}}]}""" + "\n\n"
                    streaming -> "data: " + """{"type":"response.output_item.added","output_index":0,"item":{"type":"reasoning"}}""" + "\n\n"
                    chat -> """{"choices":[{"finish_reason":"length","message":{"content":"partial"}}]}"""
                    else -> """{"status":"incomplete","output":[],"incomplete_details":{"reason":"max_output_tokens"}}"""
                }
                val cases = listOf(
                    Triple(HttpStatusCode.TooManyRequests, """{"error":{"code":"limited","message":"wait"}}""", "limited"),
                    Triple(HttpStatusCode.OK, refused, "refusal"),
                    Triple(HttpStatusCode.OK, incomplete, if (streaming) null else if (chat) "length" else "max_output_tokens"),
                )
                for ((status, body, code) in cases) {
                    HttpClient(MockEngine { respond(body, status, headersOf(HttpHeaders.ContentType,
                        if (streaming && status == HttpStatusCode.OK) "text/event-stream" else "application/json")) }).use { http ->
                        val client = AiClient(http, AiClientConfig(provider, mapOf(provider to AiProviderConfig("test"))))
                        val request = AiRequest(AiModel(provider.defaultModelId), listOf(prompt), listOf(tool), includeReasoning = true)
                        val error = assertFailsWith<ProviderResponseException> {
                            if (streaming) client.stream(request).last() else client.generate(request)
                        }
                        assertEquals(status.value, error.httpStatus, provider.name)
                        assertEquals(code, error.code, provider.name)
                    }
                }
            }
        }
    }

    @Test
    fun storeAppliesToAllRequestsAndParallelCallsOnlyToDeclaredTools() = runBlocking {
        val history = listOf(prompt, AiToolCall("c1", "hello", AiValue.Object(emptyMap())),
            AiToolResult("c1", listOf(AiContentPart.Text("from tool"))))
        val inputCases = listOf<Pair<List<AiConversationItem>, List<AiTool>>>(
            listOf(prompt) to emptyList(), listOf(prompt) to listOf(tool), history to emptyList(),
        )
        val message = """{"type":"message","content":[{"type":"output_text","text":"ok"}]}"""
        val response = """{"status":"completed","output":[$message]}"""
        for (provider in listOf(AiProviderId.OPENAI, AiProviderId.XAI, AiProviderId.PERPLEXITY)) {
            for (flag in listOf(false, true)) {
                var count = 0
                var expectedParallel: JsonPrimitive? = null
                HttpClient(MockEngine { call ->
                    count++
                    val body = (call.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    val json = Json.parseToJsonElement(body).jsonObject
                    assertEquals(JsonPrimitive(flag), json["store"])
                    assertEquals(expectedParallel, json["parallel_tool_calls"])
                    if (json["stream"] == JsonPrimitive(true)) {
                        respond("data: " + """{"type":"response.completed","response":$response}""" + "\n\n",
                            headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
                    } else respond(response)
                }).use { http ->
                    val client = AiClient(http, AiClientConfig(provider, mapOf(provider to AiProviderConfig("test", store = flag))))
                    for ((input, tools) in inputCases) {
                        expectedParallel = JsonPrimitive(flag).takeIf { provider != AiProviderId.PERPLEXITY && tools.isNotEmpty() }
                        for (reasoning in listOf(false, true)) {
                            val request = AiRequest(AiModel(provider.defaultModelId), input, tools,
                                includeReasoning = reasoning, parallelToolCalls = flag.takeUnless { provider == AiProviderId.PERPLEXITY })
                            val results = listOf(client.generate(request), assertIs<AiStreamEvent.Completed>(client.stream(request).last()).response)
                            for (result in results) {
                                assertEquals("ok", result.content)
                                assertTrue(result.request.isNotEmpty() && result.response.isNotEmpty())
                                assertEquals(!reasoning, result.response in result.toString())
                                assertEquals(!reasoning, result.request in result.copy().toString())
                            }
                        }
                    }
                    assertEquals(12, count)
                }
            }
        }
    }
}
