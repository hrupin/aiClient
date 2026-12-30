package `in`.hrup.aiclient.infrastructure.providers

import `in`.hrup.aiclient.AiClient
import `in`.hrup.aiclient.AiClientConfig
import `in`.hrup.aiclient.AiProviderConfig
import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.infrastructure.providers.text.ProviderResponseException
import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.conversation.AiToolCall
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import `in`.hrup.aiclient.model.generation.AiUsage
import `in`.hrup.aiclient.model.generation.JsonResponseFormat
import `in`.hrup.aiclient.model.tool.AiTool
import `in`.hrup.aiclient.model.value.AiValue
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** Wire bodies and public results of aiClient 0.1.15, including its default handling of reasoning. */
class Chat015BaselineTest {
    private val models = mapOf(AiProviderId.KIMI to "kimi-k3.1-pro", AiProviderId.ZAI to "glm-5.3")
    private val question = AiMessage(AiRole.USER, listOf(AiContentPart.Text("Answer")))
    private val userJson = """{"role":"user","content":"Answer"}"""
    private val schema = AiValue.Object(mapOf("type" to AiValue.Text("object")))
    private val format = JsonResponseFormat("answer", schema)
    private val tool = AiTool("read", "Read", schema)
    private val toolJson = """{"type":"function","function":{"name":"read","description":"Read","parameters":{"type":"object"}}}"""
    private val emptyObject = AiValue.Object(emptyMap())
    private val call = AiToolCall("c1", "read", emptyObject)
    private val callJson = """{"id":"c1","type":"function","function":{"name":"read","arguments":"{}"}}"""
    private val usageJson = """{"prompt_tokens":8,"completion_tokens":2,"total_tokens":10}"""
    private val usage = AiUsage(8, 2, 10)

    @Test
    fun textAndStructuredOutput() = runBlocking {
        val instruction = """{"role":"system","content":"Return exactly one JSON object matching the following JSON Schema. Do not include Markdown or any text outside the JSON object.\n{\"type\":\"object\"}"}"""
        for ((provider, model) in models) {
            for (structured in listOf(false, true)) {
                val text = if (structured) "{}" else "ok"
                val messages = if (structured) "$instruction,$userJson" else userJson
                val formatJson = if (structured) ""","response_format":{"type":"json_object"}""" else ""
                val request = AiRequest(AiModel(model), listOf(question), responseFormat = format.takeIf { structured })
                val output = AiMessage(AiRole.ASSISTANT, listOf(AiContentPart.Text(text)))
                val generateBody = """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"$text","reasoning_content":"private"}}],"usage":$usageJson}"""
                val streamBody = sse(
                    """{"choices":[{"index":0,"delta":{"reasoning_content":"private"}}]}""",
                    """{"choices":[{"index":0,"delta":{"content":"$text"},"finish_reason":"stop"}],"usage":$usageJson}""",
                    "[DONE]",
                )
                for (streaming in listOf(false, true)) {
                    val streamFlag = if (streaming) ",\"stream\":true" else ""
                    val wire = """{"model":"$model","messages":[$messages]$formatJson$streamFlag}"""
                    val raw = if (streaming) streamBody else generateBody
                    val expected = AiResponse(listOf(output), usage, emptyObject.takeIf { structured }, provider.name.lowercase(), model, wire, raw)
                    exchange(provider, wire, raw, streaming) { client ->
                        if (streaming) {
                            assertEquals(listOf(AiStreamEvent.TextDelta(0, 0, text), AiStreamEvent.OutputItemCompleted(0, output), AiStreamEvent.Completed(expected)), client.stream(request).toList())
                        } else {
                            assertEquals(expected, client.generate(request))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun toolCallWithThinking() = runBlocking {
        for ((provider, model) in models) {
            val request = AiRequest(AiModel(model), listOf(question), listOf(tool))
            for (streaming in listOf(false, true)) {
                val streamFlag = if (streaming) ",\"stream\":true" else ""
                val toolStream = if (streaming && provider == AiProviderId.ZAI) ",\"tool_stream\":true" else ""
                val thinking = if (provider == AiProviderId.ZAI) ",\"thinking\":{\"clear_thinking\":false}" else ""
                val wire = """{"model":"$model","messages":[$userJson]$streamFlag,"tools":[$toolJson],"tool_choice":"auto"$toolStream$thinking}"""
                val raw = if (streaming) sse(
                    """{"choices":[{"index":0,"delta":{"reasoning_content":"private","tool_calls":[{"index":0,${callJson.drop(1)}]},"finish_reason":"tool_calls"}]}""",
                    "[DONE]",
                ) else """{"choices":[{"message":{"role":"assistant","content":null,"reasoning_content":"private","tool_calls":[$callJson]},"finish_reason":"tool_calls"}]}"""
                val expected = AiResponse(listOf(call), provider = provider.name.lowercase(), model = model, request = wire, response = raw)
                exchange(provider, wire, raw, streaming) { client ->
                    if (streaming) {
                        assertEquals(listOf(AiStreamEvent.OutputItemCompleted(0, call), AiStreamEvent.Completed(expected)), client.stream(request).toList())
                    } else {
                        assertEquals(expected, client.generate(request))
                    }
                }
            }
        }
    }

    @Test
    fun httpAndRefusalErrors() = runBlocking {
        for ((provider, model) in models) {
            val name = if (provider == AiProviderId.ZAI) "Z.ai" else "Kimi"
            val request = AiRequest(AiModel(model), listOf(question))
            for (streaming in listOf(false, true)) {
                val streamFlag = if (streaming) ",\"stream\":true" else ""
                val wire = """{"model":"$model","messages":[$userJson]$streamFlag}"""
                for (status in listOf(HttpStatusCode.OK, HttpStatusCode.TooManyRequests)) {
                    val refused = status == HttpStatusCode.OK
                    val raw = when {
                        !refused -> """{"error":{"code":"quota","message":"rate limit"}}"""
                        streaming -> sse("""{"choices":[{"index":0,"delta":{"refusal":"declined"}}]}""", "[DONE]")
                        else -> """{"choices":[{"finish_reason":"stop","message":{"refusal":"declined"}}]}"""
                    }
                    exchange(provider, wire, raw, streaming, status) { client ->
                        val failure = assertFailsWith<ProviderResponseException> {
                            if (streaming) client.stream(request).toList() else client.generate(request)
                        }
                        assertEquals(ProviderResponseException::class, failure::class)
                        assertEquals(name, failure.provider)
                        assertEquals(status.value, failure.httpStatus)
                        assertEquals(if (streaming && refused) null else "request-015", failure.requestId)
                        assertEquals(if (refused) "refusal" else "quota", failure.code)
                        assertEquals(if (refused) "declined" else "rate limit", failure.message)
                    }
                }
            }
        }
    }

    private fun sse(vararg frames: String) = frames.joinToString("") { "data: $it\n\n" }

    private suspend fun exchange(
        provider: AiProviderId,
        wire: String,
        raw: String,
        streaming: Boolean,
        status: HttpStatusCode = HttpStatusCode.OK,
        verify: suspend (AiClient) -> Unit,
    ) {
        var count = 0
        HttpClient(MockEngine { request ->
            count++
            assertEquals(wire, assertIs<OutgoingContent.ByteArrayContent>(request.body).bytes().decodeToString())
            val type = if (streaming && status == HttpStatusCode.OK) "text/event-stream" else "application/json"
            respond(raw, status, headersOf(HttpHeaders.ContentType to listOf(type), "x-request-id" to listOf("request-015")))
        }).use { http ->
            val config = AiClientConfig(provider, mapOf(provider to AiProviderConfig("test-key")))
            verify(AiClient(http, config))
        }
        assertEquals(1, count)
    }
}
