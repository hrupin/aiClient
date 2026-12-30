package `in`.hrup.aiclient.infrastructure.providers.openai

import `in`.hrup.aiclient.AiClient
import `in`.hrup.aiclient.AiClientConfig
import `in`.hrup.aiclient.AiProviderConfig
import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.infrastructure.http.createHttpClient
import `in`.hrup.aiclient.infrastructure.http.sse.SseDecoder
import `in`.hrup.aiclient.infrastructure.providers.MatrixSpendLimit
import `in`.hrup.aiclient.infrastructure.providers.MatrixRequestBudget
import `in`.hrup.aiclient.infrastructure.providers.liveSetting
import `in`.hrup.aiclient.infrastructure.providers.readLiveEnv
import `in`.hrup.aiclient.infrastructure.providers.text.ProviderResponseException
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
import `in`.hrup.aiclient.model.generation.ReasoningEffort
import `in`.hrup.aiclient.model.tool.AiTool
import `in`.hrup.aiclient.model.value.AiValue
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpSend
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(Parameterized::class)
class OpenAiSequentialToolsIntegrationTest(private val model: String, private val streaming: Boolean) {
    @Test
    fun twoDependentTools() = runBlocking {
        val key = liveSetting(readLiveEnv()["OPENAI_API_KEY"])
        if (key == null) println("не проверено: нет OPENAI_API_KEY")
        assumeTrue("не проверено: нет OPENAI_API_KEY", key != null)
        createHttpClient { focusedSingleSend() }.use { http ->
            val mode = if (streaming) "stream" else "generate"
            withTimeout(300_000) {
                openAiSequentialTurns(http, checkNotNull(key), model, streaming, runBudget) { line ->
                    println("$model $mode | $line")
                }
            }
        }
    }

    companion object {
        // All four cases in this parameterized JUnit class draw from the same USD 0.50 reservation.
        private val runBudget = MatrixSpendLimit(500_000)

        @JvmStatic
        @Parameterized.Parameters(name = "{0} streaming={1}")
        fun cases(): List<Array<Any>> = listOf("gpt-6.1-terra", "gpt-6.2-sol").flatMap { model ->
            listOf(false, true).map { arrayOf<Any>(model, it) }
        }
    }
}

// The JVM factory uses CIO (no default POST retries). Allow at most one transport send per logical request.
internal fun HttpClientConfig<*>.focusedSingleSend() {
    followRedirects = false
    install(HttpSend) { maxSendCount = 1 }
}

internal suspend fun openAiSequentialTurns(
    http: HttpClient,
    key: String,
    model: String,
    streaming: Boolean,
    spend: MatrixSpendLimit,
    report: (String) -> Unit,
) {
    val budget = MatrixRequestBudget(AiProviderId.OPENAI, 5, 8192, model = model, spend = spend)
    budget.install(http)
    val client = AiClient(http, AiClientConfig(providers = mapOf(
        AiProviderId.OPENAI to AiProviderConfig(apiKey = key, maxOutputTokens = 512),
    )))
    val prompt = "Call lookup with ticket=start. Call lookup again with the next_ticket from the first result. Reply only with the label from the second result."
    val tools = listOf(AiTool("lookup", "Look up a ticket to obtain a next_ticket or a final label", parseJsonResponseFormat(
        "ticket_args", """{"type":"object","properties":{"ticket":{"type":"string"}},"required":["ticket"],"additionalProperties":false}""",
    ).schema))
    var request = AiRequest(
        model = AiModel(model), input = listOf(AiMessage(AiRole.USER, listOf(AiContentPart.Text(prompt)))),
        tools = tools, reasoningEffort = ReasoningEffort.LOW, includeReasoning = true, parallelToolCalls = false,
    )
    val expectedInput = mutableListOf(buildJsonObject {
        put("role", "user")
        put("content", prompt)
    })
    val callIds = mutableSetOf<String>()
    repeat(5) { round ->
        var received: AiResponse? = null
        var phase = "request"
        fun progress(status: String): String {
            val response = received
            val calls = response?.output?.count { it is AiToolCall }
            val reasoning = response?.output?.count { it is AiReasoningItem }
            return "turn=${round + 1} status=$status posts=${budget.posts} tools=${calls ?: "?"} reasoning=${reasoning ?: "?"} " +
                "input=${response?.usage?.inputTokens ?: "?"} output=${response?.usage?.outputTokens ?: "?"}"
        }
        try {
            val response = if (streaming) readStream(client, request) { received = it } else client.generate(request)
            received = response
            phase = "usage_budget"
            response.usage?.inputTokens?.let { assertTrue(it <= 8192 + 1024, "Input exceeded budget including framing") }
            response.usage?.outputTokens?.let { assertTrue(it <= 512, "Output exceeded budget") }
            phase = "wire_history"
            val sent = Json.parseToJsonElement(response.request).jsonObject
            assertEquals(model, sent["model"]?.jsonPrimitive?.content)
            assertEquals(JsonPrimitive("default"), sent["service_tier"])
            if (round == 4) {
                assertTrue("tools" !in sent && "parallel_tool_calls" !in sent, "Last turn unexpectedly sent tool options")
            } else {
                assertEquals(JsonPrimitive(false), sent["parallel_tool_calls"])
                assertEquals("lookup", sent.getValue("tools").jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content)
            }
            assertEquals(JsonPrimitive(512), sent["max_output_tokens"])
            assertEquals(JsonPrimitive("low"), sent["reasoning"]?.jsonObject?.get("effort"))
            assertTrue(JsonPrimitive("reasoning.encrypted_content") in sent.getValue("include").jsonArray)
            assertTrue(sent.getValue("input").jsonArray == expectedInput, "History differs on turn ${round + 1}")
            val raw = outputFromWire(response.response, streaming)
            assertEquals(raw.size, response.output.size)
            for ((index, item) in response.output.withIndex()) {
                val wire = raw[index]
                val kind = wire.getValue("type").jsonPrimitive.content
                expectedInput += when (item) {
                    is AiReasoningItem -> {
                        assertEquals("reasoning", kind)
                        assertTrue(item.provider == "openai", "Reasoning provider differs")
                        assertEquals(model, item.model)
                        assertTrue(item.toString() == "AiReasoningItem(provider=openai, model=$model)", "Reasoning text was not redacted")
                        wire
                    }
                    is AiToolCall -> {
                        assertEquals("function_call", kind)
                        assertEquals(item.id, wire["call_id"]?.jsonPrimitive?.content)
                        assertEquals(item.name, wire["name"]?.jsonPrimitive?.content)
                        val args = Json.parseToJsonElement(wire.getValue("arguments").jsonPrimitive.content)
                        buildJsonObject {
                            put("type", "function_call")
                            put("call_id", item.id)
                            put("name", item.name)
                            put("arguments", args.toString())
                        }
                    }
                    is AiMessage -> {
                        assertEquals("message", kind)
                        assertEquals(AiRole.ASSISTANT, item.role)
                        buildJsonObject {
                            put("role", "assistant")
                            put("content", item.content.filterIsInstance<AiContentPart.Text>().joinToString("") { it.text })
                        }
                    }
                    is AiToolResult -> throw AssertionError("Unexpected tool result in provider output")
                }
            }
            phase = "tool_or_answer"
            val calls = response.output.filterIsInstance<AiToolCall>()
            if (round >= 2) {
                assertEquals(0, calls.size)
                val expectedAnswer = listOf("blue-72", "batch-39", "batch-39/blue-72")[round - 2]
                assertTrue(response.content.trim() == expectedAnswer, "Answer did not match the tool results")
                if (round < 4) {
                    val question = if (round == 2) {
                        "Which next_ticket was issued by the first lookup? Reply with just that ticket from the conversation. Do not call a tool."
                    } else {
                        "Combine that ticket and the final label. Reply with just ticket/label, replacing both words with their values."
                    }
                    expectedInput += buildJsonObject {
                        put("role", "user")
                        put("content", question)
                    }
                    val user = AiMessage(AiRole.USER, listOf(AiContentPart.Text(question)))
                    request = request.copy(input = request.input + response.output + user, tools = if (round == 3) emptyList() else tools)
                }
            } else {
                assertEquals(1, calls.size)
                val call = calls.single()
                assertTrue(call.id.isNotBlank() && callIds.add(call.id), "Missing or repeated call ID")
                assertTrue(call.name == "lookup", "Unexpected fixture function name")
                val ticket = if (round == 0) "start" else "batch-39"
                assertTrue(call.arguments == AiValue.Object(mapOf("ticket" to AiValue.Text(ticket))), "Unexpected ticket on turn ${round + 1}")
                val result = if (round == 0) """{"next_ticket":"batch-39"}""" else """{"label":"blue-72"}"""
                expectedInput += buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", call.id)
                    put("output", result)
                }
                request = request.copy(input = request.input + response.output + AiToolResult(call.id, listOf(AiContentPart.Text(result))))
            }
            report(progress("pass"))
        } catch (failure: AssertionError) {
            val diagnostic = "${progress("fail")} phase=$phase reason=assertion"
            report(diagnostic)
            throw AssertionError(diagnostic)
        } catch (failure: Exception) {
            val diagnostic = "${progress("fail")} phase=$phase ${safeFailure(failure)}"
            report(diagnostic)
            // The original exception and its causes may contain provider bodies or authentication errors.
            throw AssertionError(diagnostic)
        }
    }
    assertEquals(5, budget.posts)
}

private fun safeFailure(failure: Exception): String {
    val (status, code) = when (failure) {
        is ProviderResponseException -> failure.httpStatus to failure.code
        is OpenAiResponsesException -> failure.httpStatus to failure.code
        else -> return when (failure.message) {
            "Matrix spend reservation exhausted before POST" -> "reason=cost_ceiling"
            "Model request exceeds 8192 bytes" -> "reason=request_size"
            "Model request budget exceeded" -> "reason=request_count"
            else -> "reason=${failure.javaClass.simpleName}"
        }
    }
    val publicCodes = setOf(
        "invalid_request_error", "invalid_api_key", "rate_limit_exceeded", "insufficient_quota", "server_error",
        "invalid_parameter", "unsupported_parameter", "unsupported_value", "model_not_found", "context_length_exceeded",
        "max_output_tokens", "content_filter", "refusal", "invalid_encrypted_content", "invalid_input",
        "item_not_found", "missing_required_parameter",
    )
    val category = if (status in 400..499) classifyProtocolError(failure.message.orEmpty()) else ""
    return "http=$status code=${code?.takeIf { it in publicCodes } ?: "unclassified"}$category"
}

private fun classifyProtocolError(message: String): String {
    val lower = message.lowercase()
    return when {
        "encrypted_content" in lower || "encrypted content" in lower -> " detail=encrypted_reasoning"
        "parallel_tool_calls" in lower -> " detail=parallel_tool_calls"
        "function_call_output" in lower || "tool output" in lower -> " detail=function_call_output"
        "call_id" in lower || "tool call id" in lower -> " detail=call_id"
        "reasoning item" in lower -> " detail=reasoning_item"
        else -> ""
    }
}

private suspend fun readStream(client: AiClient, request: AiRequest, received: (AiResponse) -> Unit): AiResponse {
    val events = client.stream(request).toList()
    assertEquals(1, events.count { it is AiStreamEvent.Completed })
    assertTrue(events.last() is AiStreamEvent.Completed, "Missing terminal stream event")
    val response = (events.last() as AiStreamEvent.Completed).response
    received(response)
    val completions = events.filterIsInstance<AiStreamEvent.OutputItemCompleted>()
    val indices = completions.map { it.outputIndex }
    assertTrue(indices.distinct().size == indices.size && indices.all { it in response.output.indices }, "Invalid stream output indices")
    for (event in completions) {
        val terminal = response.output[event.outputIndex]
        // A provider may finish an opaque item in response.completed. Replay always uses that terminal item.
        if (event.item is AiReasoningItem) {
            val eventItem = event.item as AiReasoningItem
            assertTrue(terminal is AiReasoningItem && terminal.model == eventItem.model && terminal.provider == eventItem.provider,
                "Reasoning completion points outside reasoning output")
        } else {
            assertTrue(event.item == terminal, "Completed stream item differs from its final output item")
        }
    }
    val text = events.filterIsInstance<AiStreamEvent.TextDelta>().groupBy { it.outputIndex to it.contentIndex }
    val parts = response.output.flatMapIndexed { outputIndex, item ->
        (item as? AiMessage)?.content.orEmpty().mapIndexed { contentIndex, part ->
            (outputIndex to contentIndex) to (part as AiContentPart.Text).text
        }
    }.toMap()
    assertTrue(text.keys.all { it in parts }, "Text delta pointed outside message content")
    for ((position, deltas) in text) {
        val assembled = deltas.joinToString("") { it.text }
        assertTrue(parts.getValue(position).startsWith(assembled), "Streamed text differs from completed content")
    }
    return response
}

private suspend fun outputFromWire(body: String, streaming: Boolean): List<JsonObject> {
    val terminal = if (streaming) {
        var completed: JsonObject? = null
        SseDecoder().decode(body.encodeToByteArray()) { frame ->
            if (frame.data != "[DONE]") {
                val event = Json.parseToJsonElement(frame.data).jsonObject
                if (event["type"] == JsonPrimitive("response.completed")) completed = event.getValue("response").jsonObject
            }
        }
        checkNotNull(completed)
    } else Json.parseToJsonElement(body).jsonObject
    return terminal.getValue("output").jsonArray.map { it.jsonObject }
}
