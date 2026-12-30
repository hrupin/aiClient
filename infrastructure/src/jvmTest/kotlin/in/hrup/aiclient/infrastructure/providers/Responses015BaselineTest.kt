package `in`.hrup.aiclient.infrastructure.providers

import `in`.hrup.aiclient.AiClient
import `in`.hrup.aiclient.AiClientConfig
import `in`.hrup.aiclient.AiProviderConfig
import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.infrastructure.providers.deepseek.DeepSeekResponsesException
import `in`.hrup.aiclient.infrastructure.providers.openai.OpenAiResponsesException
import `in`.hrup.aiclient.infrastructure.providers.text.ProviderResponseException
import `in`.hrup.aiclient.infrastructure.structured.parseJsonResponseFormat
import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiImageSource
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.conversation.AiToolCall
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.generation.AiSearchSource
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import `in`.hrup.aiclient.model.generation.AiUsage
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

/** Public wire and domain contracts recorded with aiClient 0.1.15. */
class Responses015BaselineTest {
    private val schema = """{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"],"additionalProperties":false}"""
    private val format = parseJsonResponseFormat("result", schema)
    private val prompt = AiMessage(AiRole.USER, listOf(AiContentPart.Text("Return n")))
    private val textInput = """[{"role":"user","content":"Return n"}]"""
    private val search = ""","tools":[{"type":"web_search"}]"""
    private val reasoning = """{"type":"reasoning","id":"r0","summary":[]}"""
    private val answer = """{"type":"message","role":"assistant","content":[{"type":"output_text","text":"{\"n\":7}"}]}"""
    private val source = """{"type":"search_results","results":[{"id":1,"url":"https://example.org","title":"Report"}]}"""
    private val usage = """{"input_tokens":3,"output_tokens":7,"total_tokens":10}"""
    private val assistant = AiMessage(AiRole.ASSISTANT, listOf(AiContentPart.Text("""{"n":7}""")))
    private val cases = listOf(
        Case(AiProviderId.OPENAI, "OpenAI", "gpt-6-luna"),
        Case(AiProviderId.XAI, "xAI", "grok-4.7"),
        Case(AiProviderId.DEEPSEEK, "DeepSeek", "deepseek-flash"),
        Case(AiProviderId.PERPLEXITY, "Perplexity", "perplexity/sonar"),
    )

    @Test
    fun generateAndStreamWithAndWithoutSchema() = runBlocking {
        for (case in cases) for (structured in listOf(false, true)) for (streaming in listOf(false, true)) {
            val request = case.request().copy(responseFormat = format.takeIf { structured })
            val prefix = """{"model":"${case.model}","input":$textInput"""
            val streamField = if (streaming) ""","stream":true""" else ""
            val schemaField = if (!structured) "" else when (case.id) {
                AiProviderId.OPENAI -> ""","text":{"format":{"type":"json_schema","name":"result","strict":true,"schema":$schema}}"""
                AiProviderId.XAI -> ""","text":{"format":{"type":"json_schema","name":"result","schema":$schema,"strict":true}}"""
                AiProviderId.DEEPSEEK -> ""","text":{"format":{"type":"json_schema","name":"result","schema":$schema}}"""
                AiProviderId.PERPLEXITY -> ""","response_format":{"type":"json_schema","json_schema":{"name":"result","schema":$schema}}"""
                else -> error("Unknown fixture provider")
            }
            val body = when (case.id) {
                AiProviderId.OPENAI -> prefix + streamField + schemaField + "}"
                AiProviderId.PERPLEXITY -> prefix + search + schemaField + streamField + "}"
                else -> prefix + schemaField + streamField + "}"
            }
            val metadata = if (case.id == AiProviderId.PERPLEXITY) source else reasoning
            val terminal = """{"status":"completed","output":[$metadata,$answer],"usage":$usage}"""
            val reply = if (streaming) sse(
                """{"type":"response.output_item.added","output_index":0,"item":$metadata}""",
                """{"type":"response.output_item.done","output_index":0,"item":$metadata}""",
                """{"type":"response.output_item.added","output_index":1,"item":{"type":"message"}}""",
                """{"type":"response.output_text.delta","output_index":1,"content_index":0,"delta":"{\"n\":7}"}""",
                """{"type":"response.output_item.done","output_index":1,"item":$answer}""",
                """{"type":"response.completed","response":$terminal}""",
            ) else terminal
            val expected = AiResponse(
                listOf(assistant), AiUsage(3, 7, 10),
                if (structured) AiValue.Object(mapOf("n" to AiValue.Number("7"))) else null,
                case.id.name.lowercase(), case.model, body, reply,
                if (case.id == AiProviderId.PERPLEXITY) listOf(AiSearchSource(1, "https://example.org", "Report")) else emptyList(),
            )
            exchange(case, body, reply, streaming) { client ->
                if (streaming) assertEquals(listOf(
                    AiStreamEvent.TextDelta(0, 0, """{"n":7}"""),
                    AiStreamEvent.OutputItemCompleted(0, assistant),
                    AiStreamEvent.Completed(expected),
                ), client.stream(request).toList()) else assertEquals(expected, client.generate(request))
            }
        }
    }

    @Test
    fun multimodalInputKeepsProviderDefaults() = runBlocking {
        val content = """[{"type":"input_text","text":"Look"},{"type":"input_image","image_url":"data:image/png;base64,AA=="}]"""
        val input = AiMessage(AiRole.USER, listOf(AiContentPart.Text("Look"), AiContentPart.Image(AiImageSource.Base64("AA==", "image/png"))))
        for (case in cases) {
            val prefix = """{"model":"${case.model}","input":[{"role":"user","content":$content}]"""
            val body = prefix + when (case.id) {
                AiProviderId.XAI -> ""","store":false}"""
                AiProviderId.PERPLEXITY -> "$search}"
                else -> "}"
            }
            val reply = """{"status":"completed","output":[$answer]}"""
            exchange(case, body, reply, false) { client ->
                assertEquals(listOf(assistant), client.generate(case.request().copy(input = listOf(input))).output)
            }
        }
    }

    @Test
    fun explicitExternalToolsKeepLegacyWireOptionsAndOmitReasoning() = runBlocking {
        val toolSchema = AiValue.Object(mapOf("type" to AiValue.Text("object")))
        val tool = AiTool("lookup", "Look up", toolSchema)
        val wireCall = """{"type":"function_call","call_id":"c1","name":"lookup","arguments":"{}"}"""
        val domainCall = AiToolCall("c1", "lookup", AiValue.Object(emptyMap()))
        for (case in cases) for (streaming in listOf(false, true)) {
            val input = if (case.id == AiProviderId.PERPLEXITY) """[{"type":"message","role":"user","content":"Return n"}]""" else textInput
            val prefix = """{"model":"${case.model}","input":$input""" + if (streaming) ""","stream":true""" else ""
            val toolPrefix = """{"type":"function","name":"lookup","description":"Look up","parameters":{"type":"object"}"""
            val body = prefix + when (case.id) {
                AiProviderId.OPENAI, AiProviderId.XAI -> ""","store":false,"include":["reasoning.encrypted_content"],"tools":[$toolPrefix,"strict":false}]}"""
                AiProviderId.DEEPSEEK -> ""","tools":[$toolPrefix}]}"""
                AiProviderId.PERPLEXITY -> ""","store":false,"tools":[{"type":"web_search"},$toolPrefix}]}"""
                else -> error("Unknown fixture provider")
            }
            val terminal = """{"status":"completed","output":[$reasoning,$wireCall]}"""
            val reply = if (streaming) sse(
                """{"type":"response.output_item.done","output_index":0,"item":$reasoning}""",
                """{"type":"response.output_item.done","output_index":1,"item":$wireCall}""",
                """{"type":"response.completed","response":$terminal}""",
            ) else terminal
            exchange(case, body, reply, streaming) { client ->
                val request = case.request().copy(tools = listOf(tool))
                val expected = AiResponse(listOf(domainCall), provider = case.id.name.lowercase(), model = case.model, request = body, response = reply)
                if (streaming) assertEquals(listOf(AiStreamEvent.OutputItemCompleted(0, domainCall), AiStreamEvent.Completed(expected)),
                    client.stream(request).toList()) else assertEquals(expected, client.generate(request))
            }
        }
    }

    @Test
    fun errorTypeMessageStatusIdAndCodeAreStable() = runBlocking {
        for (case in cases) for (streaming in listOf(false, true)) {
            val incomplete = """{"status":"incomplete","output":[],"incomplete_details":{"reason":"max_output_tokens"}}"""
            val refusal = """{"status":"completed","output":[{"type":"message","content":[{"type":"refusal","refusal":"Unavailable"}]}]}"""
            val failures = listOf(
                Failure(HttpStatusCode.BadRequest, """{"error":{"message":"Bad argument","code":"bad_argument"}}""", "Bad argument", "bad_argument"),
                Failure(HttpStatusCode.OK, if (streaming) sse("""{"type":"response.completed","response":$refusal}""") else refusal, "Unavailable", "refusal"),
                Failure(HttpStatusCode.OK, if (streaming) sse("""{"type":"response.incomplete","response":$incomplete}""") else incomplete,
                    if (streaming && case.id != AiProviderId.OPENAI) "${case.name} stream finished with response.incomplete" else "${case.name} response status: incomplete",
                    "max_output_tokens"),
            )
            for (failure in failures) {
                val body = """{"model":"${case.model}","input":$textInput""" +
                    (if (case.id == AiProviderId.PERPLEXITY) search else "") + (if (streaming) ""","stream":true}""" else "}")
                exchange(case, body, failure.reply, streaming, failure.status) { client ->
                    val ex = assertFailsWith<IllegalStateException> {
                        if (streaming) client.stream(case.request()).toList() else client.generate(case.request())
                    }
                    assertEquals(failure.message, ex.message)
                    val actual = when (case.id) {
                        AiProviderId.OPENAI -> assertIs<OpenAiResponsesException>(ex).let { Triple(it.httpStatus, it.requestId, it.code) }
                        AiProviderId.DEEPSEEK -> assertIs<DeepSeekResponsesException>(ex).let { Triple(it.httpStatus, it.requestId, it.code) }
                        else -> assertIs<ProviderResponseException>(ex).let {
                            assertEquals(case.name, it.provider)
                            Triple(it.httpStatus, it.requestId, it.code)
                        }
                    }
                    val requestId = if (streaming && failure.status == HttpStatusCode.OK) null else "req-baseline"
                    assertEquals(Triple(failure.status.value, requestId, failure.code), actual)
                }
            }
        }
    }

    private data class Case(val id: AiProviderId, val name: String, val model: String)
    private data class Failure(val status: HttpStatusCode, val reply: String, val message: String, val code: String)
    private fun Case.request() = AiRequest(AiModel(model), listOf(prompt))
    private fun sse(vararg frames: String): String = frames.joinToString("") { "data: $it\n\n" }

    private suspend fun exchange(
        case: Case, expectedBody: String, reply: String, streaming: Boolean, status: HttpStatusCode = HttpStatusCode.OK,
        verify: suspend (AiClient) -> Unit,
    ) {
        HttpClient(MockEngine { call ->
            val body = assertIs<OutgoingContent.ByteArrayContent>(call.body).bytes().decodeToString()
            assertEquals(expectedBody, body, "${case.name} request")
            val mediaType = if (streaming && status == HttpStatusCode.OK) "text/event-stream" else "application/json"
            respond(reply, status, headersOf(HttpHeaders.ContentType to listOf(mediaType), "x-request-id" to listOf("req-baseline")))
        }).use { http ->
            val config = AiClientConfig(case.id, mapOf(case.id to AiProviderConfig("fixture-key")))
            verify(AiClient(http, config))
        }
    }
}
