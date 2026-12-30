package `in`.hrup.aiclient.infrastructure.providers

import `in`.hrup.aiclient.AiClient
import `in`.hrup.aiclient.AiClientConfig
import `in`.hrup.aiclient.AiProviderConfig
import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.infrastructure.http.HttpTransport
import `in`.hrup.aiclient.infrastructure.providers.kimi.KimiChatProvider
import `in`.hrup.aiclient.infrastructure.providers.text.ProviderResponseException
import `in`.hrup.aiclient.infrastructure.providers.zai.ZaiChatProvider
import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiConversationItem
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiReasoningItem
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.conversation.AiToolCall
import `in`.hrup.aiclient.model.conversation.AiToolResult
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import `in`.hrup.aiclient.model.generation.JsonResponseFormat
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

class ChatReasoningTest {
    private val models = mapOf(AiProviderId.KIMI to "kimi-k3.1-pro", AiProviderId.ZAI to "glm-5.3")
    private val schema = AiValue.Object(mapOf("type" to AiValue.Text("object")))
    private val tool = AiTool("inspect", "Inspect", schema)
    private val user = AiMessage(AiRole.USER, listOf(AiContentPart.Text("Check")))

    @Test
    fun externalAndSessionHistoryReplayEachAssistantOnce() = runBlocking {
        for ((provider, model) in models) {
            for (stream in listOf(false, true)) {
                for (scoped in listOf(false, true)) {
                    val callsByTurn = listOf(listOf("a", "b"), listOf("c"), emptyList())
                    var step = 0
                    HttpClient(MockEngine { req ->
                        val body = assertIs<OutgoingContent.ByteArrayContent>(req.body).bytes().decodeToString()
                        val wire = Json.parseToJsonElement(body).jsonObject
                        val messages = wire.getValue("messages").jsonArray.map { it.jsonObject }
                        val assistants = messages.filter { it.text("role") == "assistant" }
                        assertEquals(step, assistants.size)
                        for ((index, assistant) in assistants.withIndex()) {
                            assertEquals("private-$index", assistant.text("reasoning_content"))
                            assertEquals(callsByTurn[index], assistant.getValue("tool_calls").jsonArray.map { it.jsonObject.text("id") })
                        }
                        val previousIds = callsByTurn.take(step).flatten()
                        val results = messages.filter { it.text("role") == "tool" }
                        assertEquals(previousIds, results.map { it.text("tool_call_id") })
                        assertEquals(previousIds.map { "result-$it" }, results.map { it.text("content") })
                        results.forEach { assertEquals("inspect".takeIf { provider == AiProviderId.KIMI }, it.text("name")) }
                        assertEquals("json_object", wire.getValue("response_format").jsonObject.text("type"))
                        val reply = reply(callsByTurn[step], "private-${step++}", stream)
                        respond(reply, headers = headersOf(HttpHeaders.ContentType, if (stream) "text/event-stream" else "application/json"))
                    }).use { http ->
                        val client = AiClient(http, AiClientConfig(provider, mapOf(provider to AiProviderConfig("key"))))
                        val session = if (!scoped) null else when (provider) {
                            AiProviderId.KIMI -> KimiChatProvider(HttpTransport(http), "key").openToolSession(100_000)
                            else -> ZaiChatProvider(HttpTransport(http), "key").openToolSession(100_000)
                        }
                        var input: List<AiConversationItem> = listOf(user)
                        for ((round, expectedIds) in callsByTurn.withIndex()) {
                            val request = AiRequest(AiModel(model), input, listOf(tool), JsonResponseFormat("result", schema), includeReasoning = true)
                            val response = if (!stream) session?.generate(request) ?: client.generate(request) else {
                                val events = (session?.stream(request) ?: client.stream(request)).toList()
                                val completed = assertIs<AiStreamEvent.Completed>(events.last()).response
                                val items = events.filterIsInstance<AiStreamEvent.OutputItemCompleted>()
                                assertEquals(completed.output.indices.toList(), items.map { it.outputIndex })
                                assertEquals(completed.output, items.map { it.item })
                                assertEquals(completed.content, events.filterIsInstance<AiStreamEvent.TextDelta>().joinToString("") { it.text })
                                completed
                            }
                            val calls = response.output.filterIsInstance<AiToolCall>()
                            assertEquals(expectedIds, calls.map { it.id })
                            assertEquals(if (expectedIds.isEmpty()) "{}" else "draft", response.content)
                            val reasoning = response.output.filterIsInstance<AiReasoningItem>().single()
                            assertEquals(model, reasoning.model)
                            assertEquals(provider.name.lowercase(), reasoning.provider)
                            assertFalse("private-$round" in reasoning.toString())
                            assertFalse("private-$round" in response.toString())
                            input = input + response.output + calls.map { AiToolResult(it.id, listOf(AiContentPart.Text("result-${it.id}"))) }
                        }
                        assertEquals(3, step)
                    }
                }
            }
        }
    }

    @Test
    fun textOnlyHistoryRespectsOptInProviderAndModel() = runBlocking {
        for ((provider, model) in models) {
            for (stream in listOf(false, true)) {
                val inputs = mutableListOf<String>()
                HttpClient(MockEngine { req ->
                    inputs += assertIs<OutgoingContent.ByteArrayContent>(req.body).bytes().decodeToString()
                    respond(reply(emptyList(), "private-ordinary", stream),
                        headers = headersOf(HttpHeaders.ContentType, if (stream) "text/event-stream" else "application/json"))
                }).use { http ->
                    val client = AiClient(http, AiClientConfig(provider, models.mapValues { AiProviderConfig("test") }))
                    suspend fun generate(request: AiRequest, target: AiProviderId = provider): AiResponse =
                        if (stream) assertIs<AiStreamEvent.Completed>(client.stream(request, target).toList().last()).response
                        else client.generate(request, target)

                    val first = AiRequest(AiModel(model), listOf(user), includeReasoning = true)
                    val second = first.copy(input = first.input + generate(first).output + user)
                    generate(second)
                    generate(second.copy(includeReasoning = false))
                    generate(second.copy(model = AiModel("${model}-other")))
                    generate(second, models.keys.single { it != provider })
                    val messages = Json.parseToJsonElement(inputs[1]).jsonObject.getValue("messages").jsonArray
                    assertEquals(listOf("user", "assistant", "user"), messages.map { it.jsonObject.text("role") })
                    assertEquals("private-ordinary", messages[1].jsonObject.text("reasoning_content"))
                    inputs.drop(2).forEach { assertFalse("private-ordinary" in it) }
                }
            }
        }
    }

    @Test
    fun reasoningOnlyTurnsRequireTextOrAToolCall() = runBlocking {
        for ((id, model) in models) for (streaming in listOf(false, true)) {
            for (content in listOf("null", "\"\"")) {
                val message = """{"role":"assistant","content":$content,"reasoning_content":"private"}"""
                val body = if (streaming) {
                    "data: " + """{"choices":[{"index":0,"delta":$message,"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"
                } else """{"choices":[{"message":$message,"finish_reason":"stop"}]}"""
                HttpClient(MockEngine {
                    respond(body, headers = headersOf(HttpHeaders.ContentType, if (streaming) "text/event-stream" else "application/json"))
                }).use { http ->
                    val client = AiClient(http, AiClientConfig(id, mapOf(id to AiProviderConfig("test"))))
                    for (tools in listOf(emptyList(), listOf(tool))) {
                        val request = AiRequest(AiModel(model), listOf(user), tools, includeReasoning = true)
                        val events = mutableListOf<AiStreamEvent>()
                        val error = assertFailsWith<ProviderResponseException> {
                            if (streaming) client.stream(request).toList(events) else client.generate(request)
                        }
                        val kind = if (streaming) "stream" else "response"
                        assertEquals("${error.provider} $kind is missing output text", error.message)
                        assertFalse(events.any { it is AiStreamEvent.Completed })
                    }
                }
            }
        }
    }

    private fun JsonObject.text(key: String) = get(key)?.jsonPrimitive?.content

    private fun reply(ids: List<String>, reasoning: String, stream: Boolean): String {
        val calls = ids.mapIndexed { index, id ->
            val position = if (stream) """"index":$index,""" else ""
            """{${position}"id":"$id","type":"function","function":{"name":"inspect","arguments":"{}"}}"""
        }
        val callsField = if (calls.isEmpty()) "" else ""","tool_calls":[${calls.joinToString(",")}]"""
        val content = if (ids.isEmpty()) "{}" else "draft"
        val finish = if (ids.isEmpty()) "stop" else "tool_calls"
        if (!stream) {
            return """{"choices":[{"finish_reason":"$finish","message":{"role":"assistant","content":"$content","reasoning_content":"$reasoning"$callsField}}]}"""
        }
        val first = JsonPrimitive(reasoning.take(3))
        val rest = JsonPrimitive(reasoning.drop(3))
        return listOf(
            """{"choices":[{"index":0,"delta":{"reasoning_content":$first}}]}""",
            """{"choices":[{"index":0,"delta":{"content":"$content","reasoning_content":$rest$callsField},"finish_reason":"$finish"}]}""",
            "[DONE]",
        ).joinToString("") { "data: $it\n\n" }
    }
}
