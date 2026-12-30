package `in`.hrup.aiclient.infrastructure.providers.zai

import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.infrastructure.catalog.adapterCapabilities
import `in`.hrup.aiclient.infrastructure.http.HttpTransport
import `in`.hrup.aiclient.infrastructure.providers.text.ChatCompletionsText
import `in`.hrup.aiclient.infrastructure.providers.text.TextProviderHttp
import `in`.hrup.aiclient.infrastructure.providers.text.forProvider
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import `in`.hrup.aiclient.provider.AiToolCapableProvider
import `in`.hrup.aiclient.provider.AiToolCapabilities
import `in`.hrup.aiclient.provider.StreamingAiProvider
import kotlinx.coroutines.flow.Flow

class ZaiChatProvider internal constructor(
    transport: HttpTransport,
    apiKey: String,
    endpoint: String?,
    maxOutputTokens: Int?,
) : StreamingAiProvider, AiToolCapableProvider {
    constructor(transport: HttpTransport, apiKey: String, endpoint: String = DEFAULT_ENDPOINT) :
        this(transport, apiKey, endpoint, null)

    override fun toolCapabilities(model: AiModel): AiToolCapabilities =
        AiProviderId.ZAI.adapterCapabilities(model)

    private val chat = ChatCompletionsText(
        TextProviderHttp("Z.ai", transport, endpoint ?: DEFAULT_ENDPOINT, apiKey, maxOutputTokens, AiProviderId.ZAI),
        supportsToolStreamParameter = true,
        diagnoseZaiLength = true,
    )

    override fun openToolSession(maxContextBytes: Int): StreamingAiProvider {
        val session = chat.toolSession(maxContextBytes)
        return object : StreamingAiProvider {
            override suspend fun generate(request: AiRequest): AiResponse = session.generate(request.forProvider(AiProviderId.ZAI))
            override fun stream(request: AiRequest): Flow<AiStreamEvent> = session.stream(request.forProvider(AiProviderId.ZAI))
        }
    }

    override suspend fun generate(request: AiRequest): AiResponse = chat.generate(request.forProvider(AiProviderId.ZAI))

    override fun stream(request: AiRequest): Flow<AiStreamEvent> = chat.stream(request.forProvider(AiProviderId.ZAI))

}

private const val DEFAULT_ENDPOINT = "https://api.z.ai/api/paas/v4/chat/completions"
