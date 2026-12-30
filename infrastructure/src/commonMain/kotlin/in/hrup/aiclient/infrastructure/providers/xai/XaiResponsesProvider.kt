package `in`.hrup.aiclient.infrastructure.providers.xai

import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.infrastructure.catalog.adapterCapabilities
import `in`.hrup.aiclient.infrastructure.http.HttpTransport
import `in`.hrup.aiclient.infrastructure.providers.text.ResponsesReasoning
import `in`.hrup.aiclient.infrastructure.providers.text.ResponsesToolCalling
import `in`.hrup.aiclient.infrastructure.providers.text.ResponsesToolDialect
import `in`.hrup.aiclient.infrastructure.providers.text.forProvider
import `in`.hrup.aiclient.infrastructure.providers.text.hasToolConversation
import `in`.hrup.aiclient.infrastructure.providers.text.TextMessage
import `in`.hrup.aiclient.infrastructure.providers.text.TextProviderHttp
import `in`.hrup.aiclient.infrastructure.providers.text.generateResponses
import `in`.hrup.aiclient.infrastructure.providers.text.streamResponses
import `in`.hrup.aiclient.infrastructure.providers.text.textMessages
import `in`.hrup.aiclient.infrastructure.providers.text.responsesContent
import `in`.hrup.aiclient.infrastructure.structured.JsonStructuredOutput
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import `in`.hrup.aiclient.provider.AiToolCapableProvider
import `in`.hrup.aiclient.provider.AiToolCapabilities
import `in`.hrup.aiclient.provider.StreamingAiProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

class XaiResponsesProvider internal constructor(
    transport: HttpTransport,
    apiKey: String,
    endpoint: String?,
    maxOutputTokens: Int?,
    private val store: Boolean? = null,
) : StreamingAiProvider, AiToolCapableProvider {
    internal constructor(transport: HttpTransport, apiKey: String, endpoint: String?, maxOutputTokens: Int?) :
        this(transport, apiKey, endpoint, maxOutputTokens, null)

    constructor(transport: HttpTransport, apiKey: String, endpoint: String = DEFAULT_ENDPOINT) :
        this(transport, apiKey, endpoint, null)

    override fun toolCapabilities(model: AiModel): AiToolCapabilities =
        AiProviderId.XAI.adapterCapabilities(model)

    private val http = TextProviderHttp("xAI", transport, endpoint ?: DEFAULT_ENDPOINT, apiKey, maxOutputTokens, AiProviderId.XAI)
    private val metadataTypes = setOf("reasoning")

    override fun openToolSession(maxContextBytes: Int): StreamingAiProvider = toolAdapter(maxContextBytes)

    private fun toolAdapter(maxContextBytes: Int? = null) =
        ResponsesToolCalling(http, ResponsesToolDialect.XAI, maxContextBytes, store = store) { plain, streaming ->
            val structured = plain.responseFormat?.let(::JsonStructuredOutput)
            http.json.encodeToString(plain.toPayload(structured).copy(stream = streaming))
        }

    override suspend fun generate(request: AiRequest): AiResponse {
        val effective = request.forProvider(AiProviderId.XAI)
        if (effective.hasToolConversation() || effective.includeReasoning) return toolAdapter().generate(effective)
        val structured = effective.responseFormat?.let(::JsonStructuredOutput)
        val payload = effective.toPayload(structured)
        return http.generateResponses(http.json.encodeToString(payload), structured, metadataTypes)
    }
    override fun stream(request: AiRequest): Flow<AiStreamEvent> = flow {
        val effective = request.forProvider(AiProviderId.XAI)
        if (effective.hasToolConversation() || effective.includeReasoning) {
            emitAll(toolAdapter().stream(effective))
            return@flow
        }
        val structured = effective.responseFormat?.let(::JsonStructuredOutput)
        val payload = effective.toPayload(structured).copy(stream = true)
        emitAll(http.streamResponses(http.json.encodeToString(payload), structured, metadataTypes))
    }

    private fun AiRequest.toPayload(structured: JsonStructuredOutput?): XaiRequest {
        val input = textMessages(http.provider, ::responsesContent)
        return XaiRequest(
            maxOutputTokens = http.maxOutputTokens,
            reasoning = http.reasoningEffort(this)?.let(::ResponsesReasoning),
            model = model.id,
            input = input,
            store = store ?: if (input.any { it.content is JsonArray }) false else null,
            text = structured?.let { XaiText(XaiFormat("json_schema", requireNotNull(responseFormat).name, it.definition, strict = true)) },
        )
    }
}

@Serializable
private data class XaiRequest(
    val model: String,
    val input: List<TextMessage>,
    val text: XaiText? = null,
    val stream: Boolean = false,
    @SerialName("max_output_tokens") val maxOutputTokens: Int? = null,
    val reasoning: ResponsesReasoning? = null,
    val store: Boolean? = null,
)

@Serializable
private data class XaiText(val format: XaiFormat)

@Serializable
private data class XaiFormat(val type: String, val name: String, val schema: JsonObject, val strict: Boolean)

private const val DEFAULT_ENDPOINT = "https://api.x.ai/v1/responses"
