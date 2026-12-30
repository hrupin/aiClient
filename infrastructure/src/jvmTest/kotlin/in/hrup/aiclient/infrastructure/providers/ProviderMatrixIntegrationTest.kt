package `in`.hrup.aiclient.infrastructure.providers

import `in`.hrup.aiclient.AiClient
import `in`.hrup.aiclient.AiClientConfig
import `in`.hrup.aiclient.AiProviderConfig
import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.infrastructure.catalog.adapterCapabilities
import `in`.hrup.aiclient.infrastructure.catalog.providerModelCatalog
import `in`.hrup.aiclient.infrastructure.http.HttpTransport
import `in`.hrup.aiclient.infrastructure.http.createHttpClient
import `in`.hrup.aiclient.infrastructure.mcp.McpAvailableTool
import `in`.hrup.aiclient.infrastructure.mcp.McpToolOptions
import `in`.hrup.aiclient.infrastructure.mcp.StreamableHttpMcpClient
import `in`.hrup.aiclient.infrastructure.mcp.generateWithMcpTools
import `in`.hrup.aiclient.infrastructure.providers.bfl.BflImageException
import `in`.hrup.aiclient.infrastructure.providers.deepseek.DeepSeekResponsesException
import `in`.hrup.aiclient.infrastructure.providers.deepseek.DeepSeekResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.kimi.KimiChatProvider
import `in`.hrup.aiclient.infrastructure.providers.openai.OpenAiResponsesException
import `in`.hrup.aiclient.infrastructure.providers.openai.OpenAiResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.perplexity.PerplexityAgentProvider
import `in`.hrup.aiclient.infrastructure.providers.text.ProviderResponseException
import `in`.hrup.aiclient.infrastructure.providers.xai.XaiResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.zai.ZaiChatProvider
import `in`.hrup.aiclient.infrastructure.structured.parseJsonResponseFormat
import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.conversation.AiToolCall
import `in`.hrup.aiclient.model.conversation.AiToolResult
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import `in`.hrup.aiclient.model.generation.ReasoningEffort
import `in`.hrup.aiclient.model.image.AiImageFormat
import `in`.hrup.aiclient.model.tool.AiTool
import `in`.hrup.aiclient.model.value.AiValue
import `in`.hrup.aiclient.provider.AiToolCapabilities
import `in`.hrup.aiclient.provider.StreamingAiProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.encodedPath
import io.ktor.http.headersOf
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@RunWith(Parameterized::class)
class ProviderMatrixIntegrationTest(private val providerName: String, private val model: String) {
    private val provider = AiProviderId.valueOf(providerName)
    private val tool = AiTool("get_available_models", "List available model IDs", parseJsonResponseFormat(
        "empty_input", """{"type":"object","properties":{},"additionalProperties":false}""",
    ).schema)

    @Test
    fun bufferedWithoutSchema() = textCase(1) { client ->
        assertAnswer(client.generate(request("6 times 7? Reply with the number.")).content)
    }

    @Test
    fun bufferedWithSchema() = textCase(1, { it.structuredOutput }) { client ->
        val request = request("Return the product of 6 and 7 in the integer property value.").copy(responseFormat = arithmeticFormat())
        val result = client.generate(request)
        assertTrue(result.structuredOutput == AiValue.Object(mapOf("value" to AiValue.Number("42"))), "Expected structured value 42")
    }

    @Test
    fun streamingWithoutSchema() = textCase(1) { client ->
        val events = client.stream(request("6 times 7? Reply with the number.")).toList()
        val answer = (events.lastOrNull() as? AiStreamEvent.Completed)?.response?.content
            ?: error("Missing final stream event")
        assertAnswer(answer)
        assertTrue(answer == events.filterIsInstance<AiStreamEvent.TextDelta>().joinToString("") { it.text }, "Stream deltas differ from final answer")
    }

    @Test
    fun applicationToolRoundTrip() = textCase(2, { it.nativeToolCalling }) { client ->
        val first = request("Call get_available_models once. Return only the exact model ID from its result.").copy(
            tools = listOf(tool), includeReasoning = true,
        )
        val response = client.generate(first)
        val calls = response.output.filterIsInstance<AiToolCall>()
        assertEquals(1, calls.size, "Expected one application tool call")
        val call = calls.single()
        assertTrue(call.name == tool.name, "Unexpected function name")
        assertTrue(call.arguments == AiValue.Object(emptyMap()), "Unexpected function arguments")
        val result = AiToolResult(call.id, structuredContent = AiValue.Object(mapOf("id" to AiValue.Text("matrix-7b"))))
        val second = client.generate(first.copy(input = first.input + response.output + result))
        assertTrue("matrix-7b" in second.content, "Final answer omitted the tool result ID")
        assertTrue(second.output.none { it is AiToolCall }, "Unexpected second tool call")
    }

    @Test
    fun mcpBufferedWithoutSchema() = runBlocking {
        assumeTrue(provider != AiProviderId.BFL)
        val legacyMcp = provider.adapterCapabilities(AiModel(model))
        supported(legacyMcp.nativeToolCalling || legacyMcp.structuredOutput)
        // The JSON planner has a separate turn for the final answer.
        val turns = if (legacyMcp.nativeToolCalling) 2 else 3
        withTextClient(turns, { it.nativeToolCalling || it.structuredOutput }) { _, http, key ->
            val endpoint = System.getProperty("aiMcpUrl")
            var toolCalls = 0
            val mcpHttp = if (endpoint == null) mcpFixture { toolCalls++ } else createHttpClient()
            mcpHttp.use {
                val mcp = StreamableHttpMcpClient(HttpTransport(mcpHttp), endpoint ?: "https://mcp.example", setOf(tool.name))
                val definition = if (endpoint == null) tool else mcp.listTools().single { it.name == tool.name }
                val response = createProvider(HttpTransport(http), key).generateWithMcpTools(
                    request("Call get_available_models once. Return the exact ID of the first model from the result."),
                    listOf(McpAvailableTool(mcp, definition)),
                    McpToolOptions(maxToolIterations = 1, maxToolCalls = 1, maxContextBytes = maxRequestBytes),
                )
                if (endpoint == null) {
                    assertEquals(1, toolCalls)
                    assertTrue("fixture-model" in response.content)
                } else {
                    assertTrue(response.content.isNotBlank())
                }
            }
        }
    }

    @Test
    fun image() = runBlocking {
        assumeTrue(provider == AiProviderId.BFL)
        val key = apiKey()
        val http = matrixHttpClient()
        http.use {
            var posts = 0
            var polls = 0
            http.plugin(HttpSend).intercept { call ->
                if (call.method == HttpMethod.Post) {
                    check(posts == 0) { "Image generation request budget exceeded" }
                    val bytes = (call.body as OutgoingContent.ByteArrayContent).bytes()
                    check(bytes.size <= 256) { "Image request exceeds the matrix limit" }
                    val fields = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                    check(call.url.encodedPath == "/v1/flux-3-image-klein" &&
                        fields["width"] == JsonPrimitive(768) && fields["height"] == JsonPrimitive(768) &&
                        fields.keys == setOf("prompt", "output_format", "width", "height")) {
                        "Unexpected image model, dimensions or options"
                    }
                    posts++
                } else {
                    check(call.method == HttpMethod.Get && ++polls <= 120) { "Image polling budget exceeded" }
                }
                execute(call)
            }
            val response = try {
                client(http, key).generateImage(
                    "A blue square", model = model, outputFormat = AiImageFormat.PNG, width = 768, height = 768,
                )
            } catch (e: BflImageException) {
                error("BFL HTTP ${e.httpStatus} (${matrixFailureReason(e.httpStatus, null, e.message)}); POST=$posts GET=$polls")
            } catch (e: Exception) {
                error("BFL generation: ${e.javaClass.simpleName}; POST=$posts GET=$polls")
            }
            assertEquals(model, response.model)
            assertTrue(response.imageUrl.startsWith("https://"))
            assertTrue(response.requestId.isNotBlank())
            // The delivery URL receives no API credentials. One download verifies the actual image.
            matrixHttpClient().use { delivery ->
                val image = try {
                    withTimeout(60_000) { HttpTransport(delivery).execute(response.imageUrl) }
                } catch (e: Exception) {
                    // Delivery exceptions can contain the signed URL.
                    error("BFL image delivery: ${e.javaClass.simpleName}")
                }
                assertEquals(HttpStatusCode.OK, image.head.status)
                val header = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
                assertContentEquals(header, image.body.take(header.size).toByteArray())
            }
            println("POST=$posts, GET=${polls + 1}, credits=${response.costCredits}")
        }
    }

    private fun assertAnswer(text: String) {
        assertTrue(Regex("""\b42\b""").containsMatchIn(text), "Expected 42 in the answer")
    }

    private fun textCase(
        turns: Int,
        supports: (AiToolCapabilities) -> Boolean = { true },
        run: suspend (AiClient) -> Unit,
    ) = runBlocking {
        assumeTrue(provider != AiProviderId.BFL)
        withTextClient(turns, supports) { client, _, _ -> run(client) }
    }

    private suspend fun withTextClient(
        turns: Int,
        supports: (AiToolCapabilities) -> Boolean,
        run: suspend (AiClient, HttpClient, String) -> Unit,
    ) {
        matrixHttpClient().use { http ->
            supported(supports(AiClient(http, AiClientConfig()).capabilities(provider, model)))
            val key = apiKey()
            val budget = MatrixRequestBudget(provider, turns, maxRequestBytes, model = model, spend = spend)
            budget.install(http)
            // Providers may echo key fragments in authentication errors. Keep server text out of reports.
            try {
                withTimeout(120_000) { run(client(http, key), http, key) }
            } catch (e: OpenAiResponsesException) {
                error("$provider HTTP ${e.httpStatus} (${matrixFailureReason(e.httpStatus, e.code, e.message)})")
            } catch (e: DeepSeekResponsesException) {
                error("$provider HTTP ${e.httpStatus} (${matrixFailureReason(e.httpStatus, e.code, e.message)})")
            } catch (e: ProviderResponseException) {
                error("$provider HTTP ${e.httpStatus} (${matrixFailureReason(e.httpStatus, e.code, e.message)})")
            } catch (e: TimeoutCancellationException) {
                error("$provider scenario timed out after 120s")
            } catch (e: Exception) {
                // Serialization and transport exceptions can include provider input, output, or URLs.
                // Drop the cause as well, since Gradle serializes nested exceptions into JUnit XML.
                val reason = when (e.message) {
                    "Matrix spend reservation exhausted before POST" -> "spend reservation exhausted before POST"
                    "Missing matrix output token limit" -> "output cap missing before POST"
                    "Model request budget exceeded" -> "POST count exceeded"
                    "Model request exceeds $maxRequestBytes bytes" -> "request exceeds byte limit"
                    "Missing final stream event" -> "missing final stream event"
                    else -> e.javaClass.simpleName
                }
                error("$provider: $reason")
            } finally {
                println("POST=${budget.posts} reserved_micro_usd=${budget.reservedMicroUsd}")
            }
            assertEquals(turns, budget.posts)
        }
    }

    private fun client(http: HttpClient, key: String) = AiClient(http, AiClientConfig(
        defaultProvider = provider,
        providers = mapOf(provider to AiProviderConfig(apiKey = key, maxOutputTokens = maxOutputTokens)),
    ))

    private fun apiKey(): String {
        val key = liveSetting(readLiveEnv()[provider.apiKeySetting])
        if (key == null) {
            println("не проверено: нет ключа")
            assumeTrue("не проверено: нет ключа", false)
        }
        return checkNotNull(key)
    }

    private fun supported(value: Boolean) {
        if (!value) println("не поддерживается")
        assumeTrue("не поддерживается", value)
    }

    private fun request(text: String) = AiRequest(
        AiModel(model), listOf(AiMessage(AiRole.USER, listOf(AiContentPart.Text(text)))),
        reasoningEffort = when {
            model in setOf("gpt-6.2-astra", "gpt-6.2-sol") -> ReasoningEffort.LOW
            provider == AiProviderId.OPENAI || provider == AiProviderId.DEEPSEEK || model == "glm-5.2" -> ReasoningEffort.NONE
            provider == AiProviderId.XAI || provider == AiProviderId.KIMI || model.startsWith("glm-5.3") -> ReasoningEffort.LOW
            else -> null
        },
    )

    private fun mcpFixture(onCall: () -> Unit): HttpClient {
        var step = 0
        return HttpClient(MockEngine { request ->
            val current = ++step
            if (current > 1) {
                assertEquals("matrix-session", request.headers["Mcp-Session-Id"])
                assertEquals("2025-11-25", request.headers["MCP-Protocol-Version"])
            }
            if (current == 4) {
                assertEquals(HttpMethod.Delete, request.method)
                return@MockEngine respond("", HttpStatusCode.NoContent)
            }
            assertEquals(HttpMethod.Post, request.method)
            val body = assertIs<OutgoingContent.ByteArrayContent>(request.body).bytes().decodeToString()
            val payload = Json.parseToJsonElement(body).jsonObject
            val method = payload.getValue("method").jsonPrimitive.content
            assertEquals(listOf("initialize", "notifications/initialized", "tools/call")[current - 1], method)
            val id = payload["id"]
            when (current) {
                1 -> respond(
                    """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"matrix","version":"1"}}}""",
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf("application/json"),
                        "Mcp-Session-Id" to listOf("matrix-session"),
                    ),
                )
                2 -> respond("", HttpStatusCode.Accepted)
                else -> {
                    onCall()
                    assertEquals("get_available_models", payload.getValue("params").jsonObject.getValue("name").jsonPrimitive.content)
                    respond(
                        """data: {"jsonrpc":"2.0","id":$id,"result":{"content":[],"structuredContent":{"models":[{"id":"fixture-model","provider":"fixture-provider"}]}}}""" + "\n\n",
                        headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
                    )
                }
            }
        })
    }

    private fun createProvider(http: HttpTransport, key: String): StreamingAiProvider = when (provider) {
        AiProviderId.OPENAI -> OpenAiResponsesProvider(http, key, endpoint = null, maxOutputTokens = maxOutputTokens)
        AiProviderId.DEEPSEEK -> DeepSeekResponsesProvider(http, key, endpoint = null, maxOutputTokens = maxOutputTokens)
        AiProviderId.XAI -> XaiResponsesProvider(http, key, endpoint = null, maxOutputTokens = maxOutputTokens)
        AiProviderId.ZAI -> ZaiChatProvider(http, key, endpoint = null, maxOutputTokens = maxOutputTokens)
        AiProviderId.KIMI -> KimiChatProvider(http, key, endpoint = null, maxOutputTokens = maxOutputTokens)
        AiProviderId.PERPLEXITY -> PerplexityAgentProvider(http, key, endpoint = null, maxOutputTokens = maxOutputTokens)
        AiProviderId.BFL -> error("BFL uses image generation")
    }

    companion object {
        // One full parameterized suite per JVM. Keep $0.008 for the single BFL image.
        private val spend = MatrixSpendLimit(2_702_000)
        private const val maxRequestBytes = 8192
        private const val maxOutputTokens = 512
        @JvmStatic
        @Parameterized.Parameters(name = "{0}/{1}")
        fun providers(): List<Array<String>> {
            val providerFilter = System.getProperty("aiProvider")
            val modelFilter = System.getProperty("aiModel")
            return providerModelCatalog.flatMap { (provider, models) ->
                models.filter { model ->
                    (provider != "bfl" || model.id == "flux-3-image-klein") &&
                        (providerFilter == null || provider.equals(providerFilter, ignoreCase = true)) &&
                        (modelFilter == null || model.id == modelFilter)
                }.map { arrayOf(provider.uppercase(), it.id) }
            }
        }
    }
}


private fun matrixHttpClient() = createHttpClient { install(HttpSend) { maxSendCount = 1 } }

internal class MatrixRequestBudget(
    private val provider: AiProviderId,
    private val maxPosts: Int,
    private val maxBytes: Int,
    private val model: String? = null,
    private val spend: MatrixSpendLimit? = null,
) {
    var posts = 0
        private set

    var reservedMicroUsd = 0L
        private set

    fun install(client: HttpClient) {
        client.plugin(HttpSend).intercept { call ->
            check(call.method == HttpMethod.Post && posts < maxPosts) { "Model request budget exceeded" }
            val original = call.body as OutgoingContent.ByteArrayContent
            val option = when {
                provider == AiProviderId.PERPLEXITY -> "tool_choice" to JsonPrimitive("none")
                // Keep project defaults such as priority processing out of the full matrix estimate.
                provider == AiProviderId.OPENAI && spend != null -> "service_tier" to JsonPrimitive("default")
                else -> null
            }
            val payload = if (option != null) {
                val fields = Json.parseToJsonElement(original.bytes().decodeToString()).jsonObject
                val body = JsonObject(fields + option).toString()
                TextContent(body, original.contentType ?: ContentType.Application.Json).also {
                    call.headers.remove(HttpHeaders.ContentLength)
                    call.setBody(it)
                }
            } else original
            val bytes = payload.bytes()
            check(bytes.size <= maxBytes) { "Model request exceeds $maxBytes bytes" }
            if (spend != null) {
                val fields = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                check(fields["model"] == JsonPrimitive(model)) { "Unexpected model on matrix request" }
                val limit = fields["max_output_tokens"] ?: fields["max_tokens"]
                check(limit == JsonPrimitive(512)) { "Missing matrix output token limit" }
                reservedMicroUsd += spend.reserve(provider, checkNotNull(model), bytes.size, 512)
            }
            posts++
            execute(call)
        }
    }
}

/** Reservations are never refunded. A provider may still bill a timed-out or failed POST. */
internal class MatrixSpendLimit(private val limitMicroUsd: Long) {
    private var reserved = 0L

    @Synchronized
    fun reserve(provider: AiProviderId, model: String, bodyBytes: Int, maxOutput: Int): Long {
        // Whole micro-USD per token, rounded upward. Kimi/OpenAI include cache writes.
        val (input, output) = when (model) {
            "gpt-6.2-astra" -> 18 to 40
            "gpt-6.2-sol" -> 5 to 10
            "gpt-6.1-terra" -> 3 to 5
            "gpt-6-luna" -> 1 to 1
            "gpt-5.4" -> 3 to 15
            "gpt-5.4-mini" -> 1 to 5
            "deepseek-flash", "deepseek-v4-pro" -> 2 to 4
            "grok-4.6", "grok-4.7" -> 3 to 8
            "glm-5.3", "glm-5.3-flash", "glm-5.3-flashx", "glm-5.2", "glm-5.1",
            "glm-5", "glm-5v-turbo", "glm-4.7", "glm-4.6" -> 2 to 5
            "kimi-k3.1-pro" -> 4 to 10
            "kimi-k3.1-pro-highspeed" -> 8 to 20
            "kimi-k3" -> 6 to 15
            "perplexity/sonar" -> 2 to 4
            else -> error("Missing matrix rate for $model")
        }
        // Wire bytes include tool definitions and any replayed reasoning. Allow another 1024
        // tokens for server framing, an extra Sonar request charge, and 25% tariff headroom.
        val inputAllowance = bodyBytes.toLong() + 1024
        val requestFee = if (provider == AiProviderId.PERPLEXITY) 10_000 else 0
        val cost = ((inputAllowance * input + maxOutput.toLong() * output + requestFee) * 5 + 3) / 4
        check(cost <= limitMicroUsd - reserved) { "Matrix spend reservation exhausted before POST" }
        reserved += cost
        return cost
    }
}

// Only emit fixed labels and known provider codes; raw error bodies can contain credentials.
private fun matrixFailureReason(status: Int, code: String?, message: String?): String {
    val known = setOf("rate_limit_exceeded", "insufficient_quota", "invalid_api_key", "model_not_found",
        "invalid_request_error", "unsupported_parameter", "unsupported_value", "invalid_value",
        "max_output_tokens", "length", "content_filter", "refusal", "context_length_exceeded")
    if (code in known) return checkNotNull(code)
    val detail = message.orEmpty().lowercase()
    return when {
        "balance" in detail || "quota" in detail || status == 402 -> "billing or quota"
        "not support" in detail || "unsupported" in detail -> "unsupported option"
        "schema" in detail -> "schema rejected"
        "reasoning_effort" in detail -> "reasoning effort rejected"
        "model" in detail && ("not found" in detail || "does not exist" in detail) -> "model unavailable"
        "missing output" in detail -> "missing output"
        status == 401 -> "authentication"
        status == 403 -> "access denied"
        status == 404 -> "not found"
        status == 429 -> "rate limited"
        status >= 500 -> "provider error"
        status == 200 -> "invalid provider response"
        else -> "request rejected"
    }
}
