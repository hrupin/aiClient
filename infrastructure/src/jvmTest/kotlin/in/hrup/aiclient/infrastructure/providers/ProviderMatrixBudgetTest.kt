package `in`.hrup.aiclient.infrastructure.providers

import `in`.hrup.aiclient.AiProviderId
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ProviderMatrixBudgetTest {
    @Test
    fun onlySonarReceivesTheSearchRestrictionAndUpdatedLength() = runBlocking {
        val request = """{"model":"perplexity/sonar","tools":[{"type":"web_search"}]}"""
        for (provider in listOf(AiProviderId.PERPLEXITY, AiProviderId.XAI)) {
            val expected = if (provider == AiProviderId.PERPLEXITY) {
                """{"model":"perplexity/sonar","tools":[{"type":"web_search"}],"tool_choice":"none"}"""
            } else request
            var dispatched = 0
            HttpClient(MockEngine { call ->
                dispatched++
                val body = call.body as OutgoingContent.ByteArrayContent
                assertEquals(expected, body.bytes().decodeToString())
                assertEquals(expected.length.toLong(), body.contentLength)
                if (provider == AiProviderId.PERPLEXITY) assertNull(call.headers[HttpHeaders.ContentLength])
                respond("OK")
            }).use { http ->
                val budget = MatrixRequestBudget(provider, 1, expected.length)
                budget.install(http)
                suspend fun submit() {
                    http.post("https://matrix.example") {
                        if (provider == AiProviderId.PERPLEXITY) header(HttpHeaders.ContentLength, request.length)
                        contentType(ContentType.Application.Json)
                        setBody(request)
                    }
                }
                submit()
                assertFailsWith<IllegalStateException> { submit() }
                assertEquals(1, budget.posts)
                assertEquals(1, dispatched)
            }
        }
    }

    @Test
    fun fullMatrixReservesBeforeDispatchAndKeepsFailedCharges() = runBlocking {
        val wire = """{"model":"gpt-6.2-sol","max_output_tokens":512}"""
        val spend = MatrixSpendLimit(20_000) // One reservation fits, two do not.
        var dispatched = 0
        HttpClient(MockEngine { call ->
            dispatched++
            val body = (call.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            assertEquals(wire.dropLast(1) + ""","service_tier":"default"}""", body)
            respond("{}", io.ktor.http.HttpStatusCode.InternalServerError)
        }).use { http ->
            val budget = MatrixRequestBudget(AiProviderId.OPENAI, 3, 8192, "gpt-6.2-sol", spend)
            budget.install(http)
            suspend fun send(payload: String) = http.post("https://matrix.example") {
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            assertFailsWith<IllegalStateException> { send(wire.replace("512", "2048")) }
            send(wire)
            assertFailsWith<IllegalStateException> { send(wire) }
            assertEquals(1, budget.posts)
            assertEquals(1, dispatched)
        }
    }

    @Test
    fun requestLimitAppliesAfterAddingToolChoice(): Unit = runBlocking {
        HttpClient(MockEngine { error("Oversized request reached the transport") }).use { http ->
            val budget = MatrixRequestBudget(AiProviderId.PERPLEXITY, 1, 2)
            budget.install(http)
            val error = assertFailsWith<IllegalStateException> {
                http.post("https://matrix.example") {
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }
            }
            assertEquals("Model request exceeds 2 bytes", error.message)
            assertEquals(0, budget.posts)
        }
    }
}
