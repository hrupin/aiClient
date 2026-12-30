package `in`.hrup.aiclient.infrastructure.mcp

import `in`.hrup.aiclient.infrastructure.http.HttpTransport
import `in`.hrup.aiclient.infrastructure.providers.deepseek.DeepSeekResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.kimi.KimiChatProvider
import `in`.hrup.aiclient.infrastructure.providers.openai.OpenAiResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.perplexity.PerplexityAgentProvider
import `in`.hrup.aiclient.infrastructure.providers.xai.XaiResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.zai.ZaiChatProvider
import `in`.hrup.aiclient.infrastructure.structured.parseJsonResponseFormat
import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import `in`.hrup.aiclient.model.generation.AiUsage
import `in`.hrup.aiclient.model.tool.AiTool
import `in`.hrup.aiclient.model.value.AiValue
import `in`.hrup.aiclient.provider.StreamingAiProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(Parameterized::class)
class Mcp015BaselineTest(private val adapter: String, private val model: String, private val streaming: Boolean) {
    private val planner = adapter == "sonar"
    private val chat = adapter == "kimi" || adapter == "zai"

    @Test
    fun mcpRoundTrip(): Unit = runBlocking {
        val requests = mutableListOf<String>()
        val transport = MockEngine { call ->
            val step = requests.size
            requests += (call.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val streamed = streaming && (!planner || step == 2)
            val body = when {
                planner && step == 0 -> responsesMessage("""{"calls":[{"name":"lookup","arguments":"{}"}]}""")
                planner && step == 1 -> responsesMessage("""{"calls":[]}""")
                step == 0 && chat -> chatReply(streamed, toolTurn = true)
                step == 0 -> responsesReply(streamed, toolTurn = true)
                step == 1 && chat -> chatReply(streamed, toolTurn = false)
                step == (if (planner) 2 else 1) -> responsesReply(streamed, toolTurn = false)
                else -> error("Unexpected model turn ${step + 1}")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, if (streamed) "text/event-stream" else "application/json"))
        }
        val schema = parseJsonResponseFormat("lookup", """{"type":"object","properties":{},"additionalProperties":false}""").schema
        var invocations = 0
        val route = McpToolRoute(this, AiTool("lookup", "Lookup", schema), {}) { name, arguments ->
            assertEquals("lookup", name)
            assertEquals(AiValue.Object(emptyMap()), arguments)
            invocations++
            AiValue.Object(mapOf("n" to AiValue.Number("7")))
        }
        val request = AiRequest(AiModel(model), listOf(AiMessage(AiRole.USER, listOf(AiContentPart.Text("Lookup")))))
        val options = McpToolOptions()
        val turns = if (planner) 3L else 2L
        val message = AiMessage(AiRole.ASSISTANT, listOf(AiContentPart.Text("Seven")))
        val expected = AiResponse(listOf(message), usage = AiUsage(turns, turns, turns * 2))
        HttpClient(transport).use { http ->
            val provider = create(HttpTransport(http))
            if (streaming) {
                val events = provider.streamMcpConversation(request, options) { listOf(route) }.toList()
                assertEquals(listOf(
                    AiStreamEvent.TextDelta(0, 0, "Seven"),
                    AiStreamEvent.OutputItemCompleted(0, message),
                    AiStreamEvent.Completed(expected),
                ), events)
            } else {
                assertEquals(expected, provider.runMcpConversation(request, listOf(route), options))
            }
        }
        assertEquals(1, invocations)
        assertEquals(turns.toInt(), requests.size)
        val fixture = "${adapter}-${if (streaming) "stream" else "generate"}.jsonl"
        val expectedRequests = checkNotNull(javaClass.getResource("/baseline-0.1.15/mcp/$fixture")).readText()
        assertEquals(expectedRequests, requests.joinToString("\n", postfix = "\n"))
    }

    private fun create(http: HttpTransport): StreamingAiProvider = when (adapter) {
        "openai" -> OpenAiResponsesProvider(http, "test")
        "deepseek" -> DeepSeekResponsesProvider(http, "test")
        "xai" -> XaiResponsesProvider(http, "test")
        "kimi" -> KimiChatProvider(http, "test")
        "zai" -> ZaiChatProvider(http, "test")
        "perplexity", "sonar" -> PerplexityAgentProvider(http, "test")
        else -> error("Unknown fixture provider")
    }

    private fun responsesMessage(text: String) = envelope(
        """{"type":"message","content":[{"type":"output_text","text":${JsonPrimitive(text)}}]}""",
    )

    private fun responsesReply(stream: Boolean, toolTurn: Boolean): String {
        val item = if (toolTurn) functionCall else answerMessage
        val body = if (toolTurn) envelope("$reasoning,$item") else envelope(item)
        if (!stream) return body
        val frames = buildList {
            if (!toolTurn) add("""{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"Seven"}""")
            add("""{"type":"response.output_item.done","output_index":${if (toolTurn) 1 else 0},"item":$item}""")
            add("""{"type":"response.completed","response":$body}""")
        }
        return frames.joinToString("") { "data: $it\n\n" }
    }

    private fun chatReply(stream: Boolean, toolTurn: Boolean): String {
        val finish = if (toolTurn) "tool_calls" else "stop"
        val call = """{"id":"c1","type":"function","function":{"name":"lookup","arguments":"{}"}}"""
        val usage = """{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}"""
        if (!stream) {
            val message = if (toolTurn) {
                """{"role":"assistant","content":null,"reasoning_content":"opaque","tool_calls":[$call]}"""
            } else {
                """{"role":"assistant","content":"Seven"}"""
            }
            return """{"choices":[{"message":$message,"finish_reason":"$finish"}],"usage":$usage}"""
        }
        val indexed = call.replaceFirst("{", """{"index":0,""")
        val delta = if (toolTurn) """{"reasoning_content":"opaque","tool_calls":[$indexed]}""" else """{"content":"Seven"}"""
        return "data: " + """{"choices":[{"index":0,"delta":$delta,"finish_reason":"$finish"}],"usage":$usage}""" + "\n\ndata: [DONE]\n\n"
    }

    private fun envelope(items: String) =
        """{"status":"completed","output":[$items],"usage":{"input_tokens":1,"output_tokens":1,"total_tokens":2}}"""

    companion object {
        private const val functionCall = """{"type":"function_call","call_id":"c1","name":"lookup","arguments":"{}"}"""
        private const val reasoning = """{"type":"reasoning","id":"r1","encrypted_content":"opaque","summary":[]}"""
        private const val answerMessage = """{"type":"message","content":[{"type":"output_text","text":"Seven"}]}"""

        @JvmStatic
        @Parameterized.Parameters(name = "{0}/{1} streaming={2}")
        fun cases(): List<Array<Any>> = mapOf(
            "openai" to "gpt-6-luna", "deepseek" to "deepseek-flash", "xai" to "grok-4.6",
            "kimi" to "kimi-k3", "zai" to "glm-5.3", "sonar" to "perplexity/sonar",
            "perplexity" to "anthropic/claude-sonnet-5-5",
        ).flatMap { (adapter, model) -> listOf(false, true).map { arrayOf<Any>(adapter, model, it) } }
    }
}
