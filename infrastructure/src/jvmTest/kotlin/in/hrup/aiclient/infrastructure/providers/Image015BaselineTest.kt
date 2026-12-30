package `in`.hrup.aiclient.infrastructure.providers

import `in`.hrup.aiclient.infrastructure.http.HttpTransport
import `in`.hrup.aiclient.infrastructure.providers.bfl.BflImageException
import `in`.hrup.aiclient.infrastructure.providers.bfl.BflImageProvider
import `in`.hrup.aiclient.infrastructure.providers.deepseek.DeepSeekResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.kimi.KimiChatProvider
import `in`.hrup.aiclient.infrastructure.providers.openai.OpenAiResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.perplexity.PerplexityAgentProvider
import `in`.hrup.aiclient.infrastructure.providers.xai.XaiResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.zai.ZaiChatProvider
import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiImageSource
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.image.AiImageFormat
import `in`.hrup.aiclient.model.image.AiImageResponse
import `in`.hrup.aiclient.provider.AiProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class Image015BaselineTest {
    @Test
    fun inlineImageAndTextPreserveOrderAcrossAdapters() = runBlocking {
        val adapters = mapOf<String, (HttpTransport) -> AiProvider>(
            "gpt-6-luna" to { OpenAiResponsesProvider(it, "test") },
            "deepseek-flash" to { DeepSeekResponsesProvider(it, "test") },
            "grok-4.6" to { XaiResponsesProvider(it, "test") },
            "perplexity/sonar" to { PerplexityAgentProvider(it, "test") },
            "glm-5v-turbo" to { ZaiChatProvider(it, "test") },
            "kimi-k3" to { KimiChatProvider(it, "test") },
        )
        val response = AiResponse(listOf(AiMessage(AiRole.ASSISTANT, listOf(AiContentPart.Text("Square")))))
        for ((model, adapter) in adapters) {
            val chat = model == "kimi-k3" || model == "glm-5v-turbo"
            val expected = if (chat) {
                """{"model":"$model","messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/png;base64,AA=="}},{"type":"text","text":"Shape?"}]}]}"""
            } else {
                val options = when (model) {
                    "perplexity/sonar" -> ""","tools":[{"type":"web_search"}]"""
                    "grok-4.6" -> ""","store":false"""
                    else -> ""
                }
                """{"model":"$model","input":[{"role":"user","content":[{"type":"input_image","image_url":"data:image/png;base64,AA=="},{"type":"input_text","text":"Shape?"}]}]$options}"""
            }
            var submissions = 0
            HttpClient(MockEngine { call ->
                submissions++
                assertEquals(expected, (call.body as OutgoingContent.ByteArrayContent).bytes().decodeToString(), model)
                respond(if (chat) {
                    """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"Square"}}]}"""
                } else {
                    """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"Square"}]}]}"""
                })
            }).use { client ->
                val request = AiRequest(AiModel(model), listOf(AiMessage(AiRole.USER, listOf(
                    AiContentPart.Image(AiImageSource.Base64("AA==", "image/png")), AiContentPart.Text("Shape?"),
                ))))
                assertEquals(response, adapter(HttpTransport(client)).generate(request), model)
                assertEquals(1, submissions)
            }
        }
    }

    @Test
    fun bflSubmissionPollingAndImageResponse() = runBlocking {
        val reference = AiImageSource.Url("https://image.example/input.png")
        val encoded = AiImageSource.Base64("AA==", "image/png")
        val result = """{"id":"a","status":"Ready","result":{"sample":"https://delivery.bfl.ai/a.png"},"cost":2.5}"""
        val fixtures = mapOf(
            "flux-2-pro" to """{"prompt":"Square","output_format":"png","width":64,"height":64,"input_image":"https://image.example/input.png","input_image_2":"AA=="}""",
            "flux-3-image-klein" to """{"prompt":"Square","output_format":"png","width":64,"height":64,"images":["https://image.example/input.png","AA=="]}""",
        )
        for ((model, submission) in fixtures) {
            var requests = 0
            HttpClient(MockEngine { call ->
                assertEquals("test", call.headers["x-key"])
                when (++requests) {
                    1 -> {
                        assertEquals("https://api.bfl.ai/v1/$model", call.url.toString())
                        assertEquals(HttpMethod.Post, call.method)
                        assertEquals(submission, (call.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
                        respond("""{"id":"a","polling_url":"https://api.bfl.ai/v1/get_result?id=a","cost":3}""")
                    }
                    2 -> {
                        assertEquals(HttpMethod.Get, call.method)
                        assertEquals("https://api.bfl.ai/v1/get_result?id=a", call.url.toString())
                        respond(result)
                    }
                    else -> error("Unexpected image request")
                }
            }).use { client ->
                val response = BflImageProvider(HttpTransport(client), "test").generate(
                    "Square", listOf(reference, encoded), model, AiImageFormat.PNG, 64, 64,
                )
                assertEquals(AiImageResponse("bfl", model, "a", "https://delivery.bfl.ai/a.png", submission, result, 2.5), response)
                assertEquals(2, requests)
            }
        }
    }

    @Test
    fun bflHttpFailure() = runBlocking {
        val errorBody = """{"detail":"quota"}"""
        HttpClient(MockEngine { call ->
            assertEquals("""{"prompt":"Square"}""", (call.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
            respond(errorBody, HttpStatusCode.TooManyRequests)
        }).use { client ->
            val error = assertFailsWith<BflImageException> { BflImageProvider(HttpTransport(client), "test").generate("Square") }
            assertEquals("BFL returned HTTP 429", error.message)
            assertEquals(429, error.httpStatus)
            assertEquals(errorBody, error.responseBody)
        }
    }
}
