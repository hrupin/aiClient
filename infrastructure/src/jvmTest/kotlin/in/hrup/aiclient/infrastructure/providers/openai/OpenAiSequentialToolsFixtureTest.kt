package `in`.hrup.aiclient.infrastructure.providers.openai

import `in`.hrup.aiclient.infrastructure.providers.MatrixSpendLimit
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.request.post
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OpenAiSequentialToolsFixtureTest {
    @Test
    fun fourOfflineCasesUseRealRequestAndResponseMappings() = runBlocking {
        val cases = OpenAiSequentialToolsIntegrationTest.cases()
        assertEquals(4, cases.size)
        val fixtureBudget = MatrixSpendLimit(500_000)
        for ((modelArg, streamArg) in cases) {
            val model = modelArg as String
            val stream = streamArg as Boolean
            var turn = 0
            HttpClient(MockEngine { call ->
                assertEquals("https://api.openai.com/v1/responses", call.url.toString())
                turn++
                val text = when (turn) {
                    3 -> "blue-72"
                    4 -> "batch-39"
                    5 -> "batch-39/blue-72"
                    else -> null
                }
                val item = when (turn) {
                    1 -> functionCall("first-call", """{"ticket":"start"}""")
                    2 -> functionCall("second-call", """{"ticket":"batch-39"}""")
                    3, 4, 5 -> """{"type":"message","content":[{"type":"output_text","text":${JsonPrimitive(text)}}]}"""
                    else -> error("Unexpected fixture turn")
                }
                // First turn includes two opaque records on opposite sides of the call.
                // Second turn includes no reasoning, which is also a valid endpoint response.
                val output = when (turn) {
                    1 -> listOf(reasoning("first"), item, reasoning("second"))
                    2 -> listOf(item)
                    else -> listOf(reasoning("round-$turn"), item)
                }
                val body = """{"status":"completed","output":[${output.joinToString(",")}],"usage":{"input_tokens":5,"output_tokens":3,"total_tokens":8}}"""
                if (stream) {
                    val frames = buildList {
                        for ((index, record) in output.withIndex()) {
                            add("""{"type":"response.output_item.added","output_index":$index,"item":$record}""")
                            if (text != null && index == 1) {
                                add("""{"type":"response.output_text.delta","output_index":1,"content_index":0,"delta":${JsonPrimitive(text)}}""")
                            }
                            // The terminal event completes the second opaque record on the first turn.
                            if (turn != 1 || index != 2) {
                                add("""{"type":"response.output_item.done","output_index":$index,"item":$record}""")
                            }
                        }
                        add("""{"type":"response.completed","response":$body}""")
                    }
                    respond(frames.joinToString("") { "data: $it\n\n" }, headers = headersOf(HttpHeaders.ContentType, "text/event-stream"))
                } else {
                    respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                }
            }) { focusedSingleSend() }.use { http ->
                val report = mutableListOf<String>()
                openAiSequentialTurns(http, "mock-key", model, stream, fixtureBudget, report::add)
                assertEquals(5, turn)
                assertEquals(listOf(
                    "turn=1 status=pass posts=1 tools=1 reasoning=2 input=5 output=3",
                    "turn=2 status=pass posts=2 tools=1 reasoning=0 input=5 output=3",
                    "turn=3 status=pass posts=3 tools=0 reasoning=1 input=5 output=3",
                    "turn=4 status=pass posts=4 tools=0 reasoning=1 input=5 output=3",
                    "turn=5 status=pass posts=5 tools=0 reasoning=1 input=5 output=3",
                ), report)
                assertTrue(report.none { "opaque-" in it })
            }
        }
    }

    @Test
    fun reportsEarlierUsageAndRedactsHttpErrors() = runBlocking {
        for ((providerCode, reportedCode) in listOf("rate_limit_exceeded" to "rate_limit_exceeded", "secret-code" to "unclassified")) {
            var sent = 0
            HttpClient(MockEngine {
                if (++sent == 1) {
                    val call = functionCall("call1", """{"ticket":"start"}""")
                    respond("""{"status":"completed","output":[$call],"usage":{"input_tokens":5,"output_tokens":3,"total_tokens":8}}""")
                } else {
                    respond("""{"error":{"code":"$providerCode","message":"secret-body invalid encrypted_content"}}""", HttpStatusCode.TooManyRequests)
                }
            }) { focusedSingleSend() }.use { http ->
                val report = mutableListOf<String>()
                val error = assertFailsWith<AssertionError> {
                    openAiSequentialTurns(http, "secret-key", "gpt-6.1-terra", false, MatrixSpendLimit(500_000), report::add)
                }
                assertEquals(listOf(
                    "turn=1 status=pass posts=1 tools=1 reasoning=0 input=5 output=3",
                    "turn=2 status=fail posts=2 tools=? reasoning=? input=? output=? phase=request http=429 code=$reportedCode detail=encrypted_reasoning",
                ), report)
                assertEquals(report.last(), error.message)
                assertEquals(null, error.cause)
                assertEquals(2, sent)
            }
        }
    }

    @Test
    fun spendCeilingStopsBeforeTheFirstPost() = runBlocking {
        var dispatched = 0
        HttpClient(MockEngine {
            dispatched++
            respond("unreachable")
        }) { focusedSingleSend() }.use { http ->
            val report = mutableListOf<String>()
            assertFailsWith<AssertionError> {
                openAiSequentialTurns(http, "mock-key", "gpt-6.2-sol", false, MatrixSpendLimit(1), report::add)
            }
            assertEquals(listOf("turn=1 status=fail posts=0 tools=? reasoning=? input=? output=? phase=request reason=cost_ceiling"), report)
            assertEquals(0, dispatched)
        }
    }

    @Test
    fun secondTransportSendIsBlockedBeforeReachingTheEngine() = runBlocking {
        var dispatched = 0
        HttpClient(MockEngine {
            dispatched++
            respond("busy", HttpStatusCode.ServiceUnavailable)
        }) { focusedSingleSend() }.use { http ->
            http.plugin(HttpSend).intercept { request ->
                execute(request)
                execute(request)
            }
            assertFailsWith<io.ktor.client.plugins.SendCountExceedException> { http.post("https://matrix.example") }
            assertEquals(1, dispatched)
        }
    }

    private fun functionCall(id: String, args: String) =
        """{"type":"function_call","call_id":"$id","name":"lookup","arguments":${JsonPrimitive(args)}}"""

    private fun reasoning(id: String) =
        """{"type":"reasoning","id":"$id","encrypted_content":"opaque-$id","summary":[]}"""
}
