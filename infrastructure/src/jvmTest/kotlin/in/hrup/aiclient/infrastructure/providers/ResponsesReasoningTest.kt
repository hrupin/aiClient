package `in`.hrup.aiclient.infrastructure.providers

import `in`.hrup.aiclient.AiClient
import `in`.hrup.aiclient.AiClientConfig
import `in`.hrup.aiclient.AiProviderConfig
import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.infrastructure.http.HttpTransport
import `in`.hrup.aiclient.infrastructure.providers.deepseek.DeepSeekResponsesException
import `in`.hrup.aiclient.infrastructure.providers.deepseek.DeepSeekResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.openai.OpenAiResponsesException
import `in`.hrup.aiclient.infrastructure.providers.openai.OpenAiResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.perplexity.PerplexityAgentProvider
import `in`.hrup.aiclient.infrastructure.providers.text.ProviderResponseException
import `in`.hrup.aiclient.infrastructure.providers.xai.XaiResponsesProvider
import `in`.hrup.aiclient.infrastructure.structured.parseJsonResponseFormat
import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiReasoningItem
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.conversation.AiToolCall
import `in`.hrup.aiclient.model.conversation.AiToolResult
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import `in`.hrup.aiclient.model.generation.StructuredOutputException
import `in`.hrup.aiclient.model.tool.AiTool
import `in`.hrup.aiclient.model.value.AiValue
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ResponsesReasoningTest {
    private val models = mapOf(
        AiProviderId.OPENAI to "gpt-6-luna",
        AiProviderId.XAI to "grok-4.7",
        AiProviderId.DEEPSEEK to "deepseek-flash",
        AiProviderId.PERPLEXITY to "anthropic/claude-sonnet-5-5",
    )
    private val question = AiMessage(AiRole.USER, listOf(AiContentPart.Text("Check")))
    private val schema = """{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"],"additionalProperties":false}"""
    private val format = parseJsonResponseFormat("result", schema)
    private val lookup = AiTool("lookup", "Look up", AiValue.Object(mapOf("type" to AiValue.Text("object"))))
    private val finalItem = """{"type":"message","role":"assistant","content":[{"type":"output_text","text":"{\"n\":3}"}]}"""

    @Test
    fun externalToolsContinueTwoRoundsWithExactReasoningAndParallelCallIds() = runBlocking {
        for ((id, model) in models) for (streaming in listOf(false, true)) {
            val first = listOf(reasoning("a"), call("1", id), reasoning("b"), call("2", id))
            val second = listOf(reasoning("c"), call("3", id))
            val last = listOf(reasoning("d"), finalItem)
            val rounds = listOf(first, second, last)
            val user = if (id == AiProviderId.PERPLEXITY) """{"type":"message","role":"user","content":"Check"}"""
                else """{"role":"user","content":"Check"}"""
            val wireHistory = mutableListOf(user)
            var round = 0
            HttpClient(MockEngine { http ->
                val body = assertIs<OutgoingContent.ByteArrayContent>(http.body).bytes().decodeToString()
                val payload = Json.parseToJsonElement(body).jsonObject
                assertEquals(Json.parseToJsonElement(wireHistory.joinToString(",", "[", "]")), payload["input"], "$id round $round")
                assertTrue(if (id == AiProviderId.PERPLEXITY) "response_format" in payload else "text" in payload)
                assertEquals(id in setOf(AiProviderId.OPENAI, AiProviderId.XAI), "include" in payload)
                respond(reply(rounds[round++], streaming), headers = headers(streaming))
            }).use { http ->
                val client = AiClient(http, AiClientConfig(id, mapOf(id to AiProviderConfig("test"))))
                var request = AiRequest(AiModel(model), listOf(question), listOf(lookup), format, includeReasoning = true)
                for ((index, items) in rounds.withIndex()) {
                    val response = invoke(client, request, streaming)
                    assertFalse(response.toString().contains("secret-"))
                    assertFalse(response.content.contains("secret-"))
                    for (item in response.output.filterIsInstance<AiReasoningItem>()) {
                        assertEquals(id.name.lowercase(), item.provider)
                        assertEquals(model, item.model)
                        assertFalse(item.toString().contains("secret-"))
                    }
                    val calls = response.output.filterIsInstance<AiToolCall>()
                    val expectedCalls = listOf(listOf("1", "2"), listOf("3"), emptyList())[index]
                    assertEquals(expectedCalls, calls.map { it.id })
                    if (expectedCalls.isEmpty()) {
                        assertEquals(AiValue.Object(mapOf("n" to AiValue.Number("3"))), response.structuredOutput)
                        assertEquals("""{"n":3}""", response.content)
                    } else {
                        assertEquals(null, response.structuredOutput)
                        val results = calls.map { AiToolResult(it.id, listOf(AiContentPart.Text("result ${it.id}"))) }
                        request = request.copy(input = request.input + response.output + results)
                        wireHistory += items.filter { id != AiProviderId.PERPLEXITY || !it.contains("\"type\":\"reasoning\"") }
                        wireHistory += expectedCalls.map { """{"type":"function_call_output","call_id":"$it","output":"result $it"}""" }
                    }
                }
                assertEquals(3, round)
            }
        }
    }

    @Test
    fun plainTurnsPreserveOriginalValidationAndFilterForeignOrDisabledHistory() = runBlocking {
        for ((id, model) in models) for (streaming in listOf(false, true)) {
            val first = listOf(reasoning("only"), finalItem)
            val bodies = mutableListOf<String>()
            HttpClient(MockEngine { http ->
                bodies += assertIs<OutgoingContent.ByteArrayContent>(http.body).bytes().decodeToString()
                respond(reply(first, streaming), headers = headers(streaming))
            }).use { http ->
                val client = AiClient(http, AiClientConfig(id, mapOf(id to AiProviderConfig("test"))))
                val request = AiRequest(AiModel(model), listOf(question), includeReasoning = true)
                val output = invoke(client, request, streaming).output
                assertIs<AiReasoningItem>(output[0])
                val next = request.copy(input = request.input + output + question)
                invoke(client, next, streaming)
                val input = Json.parseToJsonElement(bodies[1]).jsonObject.getValue("input").jsonArray
                if (id == AiProviderId.PERPLEXITY) assertEquals(3, input.size) else {
                    assertEquals(4, input.size)
                    assertEquals(Json.parseToJsonElement(reasoning("only")), input[1])
                }
                invoke(client, next.copy(includeReasoning = false), streaming)
                assertFalse(bodies.last().contains("secret-"))
                val otherModel = if (id == AiProviderId.DEEPSEEK) "deepseek-v4-pro" else "another-model"
                invoke(client, next.copy(model = AiModel(otherModel)), streaming)
                assertFalse(bodies.last().contains("secret-"))
                val otherProvider = if (id == AiProviderId.XAI) AiProviderId.OPENAI else AiProviderId.XAI
                val other = AiClient(http, AiClientConfig(otherProvider, mapOf(otherProvider to AiProviderConfig("test"))))
                invoke(other, next, streaming)
                assertFalse(bodies.last().contains("secret-"))
            }
        }
    }

    @Test
    fun reasoningWithoutAMessageOrToolCallFailsInBothModes() = runBlocking {
        for ((id, model) in models) for (streaming in listOf(false, true)) {
            val body = reply(listOf(reasoning("unfinished")), streaming)
            HttpClient(MockEngine { respond(body, headers = headers(streaming)) }).use { http ->
                val client = AiClient(http, AiClientConfig(id, mapOf(id to AiProviderConfig("test"))))
                for (tools in listOf(emptyList(), listOf(lookup))) for (responseFormat in listOf(null, format)) {
                    val request = AiRequest(AiModel(model), listOf(question), tools, responseFormat, includeReasoning = true)
                    val events = mutableListOf<AiStreamEvent>()
                    val error = assertFails {
                        if (streaming) client.stream(request).toList(events) else client.generate(request)
                    }
                    assertTrue(events.none { it is AiStreamEvent.Completed })
                    when {
                        tools.isNotEmpty() -> {
                            assertIs<ProviderResponseException>(error)
                            assertEquals("AI tool response is missing output", error.message)
                        }
                        id == AiProviderId.OPENAI && responseFormat != null -> assertIs<StructuredOutputException>(error)
                        id == AiProviderId.OPENAI -> assertIs<OpenAiResponsesException>(error)
                        id == AiProviderId.DEEPSEEK -> {
                            assertIs<DeepSeekResponsesException>(error)
                            assertEquals(if (streaming) "DeepSeek response is missing output text"
                                else "DeepSeek response is missing an output message", error.message)
                        }
                        else -> {
                            assertIs<ProviderResponseException>(error)
                            assertEquals("${error.provider} response is missing output text", error.message)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun scopedSessionReplaysEachWireItemOnce() = runBlocking {
        for ((id, model) in models) {
            val items = listOf(reasoning("scoped"), call("1", id))
            val inputs = mutableListOf<JsonArray>()
            HttpClient(MockEngine { http ->
                val payload = assertIs<OutgoingContent.ByteArrayContent>(http.body).bytes().decodeToString()
                inputs += listOf(Json.parseToJsonElement(payload).jsonObject.getValue("input").jsonArray)
                val output = if (inputs.size == 1) items else listOf(finalItem)
                respond(reply(output, false))
            }).use { http ->
                val transport = HttpTransport(http)
                val session = when (id) {
                    AiProviderId.OPENAI -> OpenAiResponsesProvider(transport, "test").openToolSession(64000)
                    AiProviderId.XAI -> XaiResponsesProvider(transport, "test").openToolSession(64000)
                    AiProviderId.DEEPSEEK -> DeepSeekResponsesProvider(transport, "test").openToolSession(64000)
                    AiProviderId.PERPLEXITY -> PerplexityAgentProvider(transport, "test").openToolSession(64000)
                    else -> error("Unexpected fixture provider")
                }
                val request = AiRequest(AiModel(model), listOf(question), listOf(lookup), includeReasoning = true)
                val output = session.generate(request).output
                session.generate(request.copy(input = request.input + output + AiToolResult("1", listOf(AiContentPart.Text("ok")))))
                val replay = inputs[1].drop(1).dropLast(1)
                val expected = if (id == AiProviderId.PERPLEXITY) items.takeLast(1) else items
                assertEquals(expected.map(Json::parseToJsonElement), replay)
            }
        }
    }

    private suspend fun invoke(client: AiClient, request: AiRequest, streaming: Boolean): AiResponse {
        if (!streaming) return client.generate(request)
        val events = client.stream(request).toList()
        val result = assertIs<AiStreamEvent.Completed>(events.last()).response
        val completed = events.filterIsInstance<AiStreamEvent.OutputItemCompleted>()
        assertEquals(result.output.indices.toList(), completed.map { it.outputIndex })
        assertEquals(result.output, completed.map { it.item })
        if (request.includeReasoning) assertFalse(events.toString().contains("secret-"))
        return result
    }

    private fun reasoning(id: String) =
        """{"type":"reasoning","id":"r-$id","content":[{"type":"reasoning_text","text":"secret-$id"}],"opaque_extension":{"n":1}}"""

    private fun call(id: String, provider: AiProviderId): String {
        val signature = if (provider == AiProviderId.PERPLEXITY) ""","thought_signature":"secret-sig-$id"""" else ""
        return """{"type":"function_call","call_id":"$id","name":"lookup","arguments":"{}"$signature}"""
    }

    private fun headers(streaming: Boolean) = headersOf(HttpHeaders.ContentType, if (streaming) "text/event-stream" else "application/json")

    private fun reply(items: List<String>, streaming: Boolean): String {
        val envelope = """{"status":"completed","output":[${items.joinToString(",")}]}"""
        if (!streaming) return envelope
        return buildString {
            for ((index, item) in items.withIndex()) {
                val type = Json.parseToJsonElement(item).jsonObject.getValue("type").jsonPrimitive.content
                append("data: " + """{"type":"response.output_item.added","output_index":$index,"item":{"type":"$type"}}""" + "\n\n")
                append("data: " + """{"type":"response.output_item.done","output_index":$index,"item":$item}""" + "\n\n")
            }
            append("data: " + """{"type":"response.completed","response":$envelope}""" + "\n\n")
        }
    }
}
