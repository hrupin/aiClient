package `in`.hrup.aiclient

import `in`.hrup.aiclient.infrastructure.http.HttpExchangeCapture
import `in`.hrup.aiclient.infrastructure.catalog.directCapabilities
import `in`.hrup.aiclient.infrastructure.http.HttpTransport
import `in`.hrup.aiclient.infrastructure.mcp.McpToolDiscovery
import `in`.hrup.aiclient.infrastructure.mcp.generateWithMcpTools
import `in`.hrup.aiclient.infrastructure.mcp.streamWithMcpTools
import `in`.hrup.aiclient.infrastructure.providers.bfl.BflImageProvider
import `in`.hrup.aiclient.infrastructure.providers.deepseek.DeepSeekResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.kimi.KimiChatProvider
import `in`.hrup.aiclient.infrastructure.providers.openai.OpenAiResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.perplexity.PerplexityAgentProvider
import `in`.hrup.aiclient.infrastructure.providers.text.validatedReasoningEffort
import `in`.hrup.aiclient.infrastructure.providers.text.forProvider
import `in`.hrup.aiclient.infrastructure.providers.xai.XaiResponsesProvider
import `in`.hrup.aiclient.infrastructure.providers.zai.ZaiChatProvider
import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiImageSource
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import `in`.hrup.aiclient.model.generation.JsonResponseFormat
import `in`.hrup.aiclient.model.image.AiImageFormat
import `in`.hrup.aiclient.model.image.AiImageResponse
import `in`.hrup.aiclient.provider.StreamingAiProvider
import `in`.hrup.aiclient.provider.AiToolCapabilities
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * DI entry point. The application owns and closes [httpClient].
 *
 * Each request's `mcpTools` maps configured server IDs to the tool names available
 * to that request. An empty selection makes no MCP requests.
 */
class AiClient(private val httpClient: HttpClient, private val config: AiClientConfig) {
    private val mcpDiscovery = McpToolDiscovery(HttpTransport(httpClient), config.mcpServers, config.mcpToolOptions)

    /** Bundled models in catalog order for providers with a configured API key. */
    val availableModelsByProvider: Map<AiProviderId, List<AiCatalogModel>>
        get() = AiCatalog.modelsByProvider.filterKeys { configuredApiKey(it) != null }

    /** Catalog capabilities for application-managed turns. Does not require a key or contact a provider. */
    fun capabilities(provider: AiProviderId = config.defaultProvider, model: String? = null): AiToolCapabilities =
        provider.directCapabilities(AiModel(model ?: config.providers[provider]?.defaultModel ?: provider.defaultModelId))

    suspend fun generateImage(
        prompt: String,
        model: String? = null,
        outputFormat: AiImageFormat? = null,
        width: Int? = null,
        height: Int? = null,
    ): AiImageResponse = generateImage(prompt, emptyList(), model, outputFormat, width, height)

    /** Generates an image using the supplied references in their original order. */
    suspend fun generateImage(
        prompt: String,
        images: List<AiImageSource>,
        model: String? = null,
        outputFormat: AiImageFormat? = null,
        width: Int? = null,
        height: Int? = null,
    ): AiImageResponse {
        val provider = AiProviderId.BFL
        val settings = config.providers[provider]
        validateStore(provider, settings)
        val key = apiKey(provider)
        val transport = HttpTransport(httpClient)
        val adapter = settings?.endpoint?.let { BflImageProvider(transport, key, it) }
            ?: BflImageProvider(transport, key)
        return adapter.generate(
            prompt, images, model ?: settings?.defaultModel ?: provider.defaultModelId, outputFormat, width, height,
        )
    }

    suspend fun generate(
        prompt: String,
        provider: AiProviderId = config.defaultProvider,
        model: String? = null,
        responseFormat: JsonResponseFormat? = null,
        mcpTools: Map<String, Set<String>> = emptyMap(),
    ): AiResponse = generate(textRequest(prompt, provider, model, responseFormat), provider, mcpTools)

    suspend fun generate(
        request: AiRequest,
        provider: AiProviderId = config.defaultProvider,
        mcpTools: Map<String, Set<String>> = emptyMap(),
    ): AiResponse {
        val capture = HttpExchangeCapture()
        val adapter = adapter(provider, HttpTransport(httpClient, capture))
        val effectiveRequest = request.forProvider(provider).withReasoningDefault(provider)
        return adapter.generateWithMcpTools(effectiveRequest, mcpDiscovery.discover(mcpTools), config.mcpToolOptions)
            .withRequestDetails(provider, request, capture)
    }

    fun stream(
        prompt: String,
        provider: AiProviderId = config.defaultProvider,
        model: String? = null,
        responseFormat: JsonResponseFormat? = null,
        mcpTools: Map<String, Set<String>> = emptyMap(),
    ): Flow<AiStreamEvent> = stream(textRequest(prompt, provider, model, responseFormat), provider, mcpTools)

    /** Resolves the provider and discovers its requested tools when the flow is collected. */
    fun stream(
        request: AiRequest,
        provider: AiProviderId = config.defaultProvider,
        mcpTools: Map<String, Set<String>> = emptyMap(),
    ): Flow<AiStreamEvent> {
        val selection = mcpTools.mapValues { (_, names) -> names.toSet() }
        return flow {
            val capture = HttpExchangeCapture()
            val adapter = adapter(provider, HttpTransport(httpClient, capture))
            val effectiveRequest = request.forProvider(provider).withReasoningDefault(provider)
            adapter.streamWithMcpTools(effectiveRequest, mcpDiscovery.discover(selection), config.mcpToolOptions).collect { event ->
                emit(when (event) {
                    is AiStreamEvent.Completed -> event.copy(response = event.response.withRequestDetails(provider, request, capture))
                    else -> event
                })
            }
        }
    }

    private fun AiRequest.withReasoningDefault(provider: AiProviderId): AiRequest {
        val effort = reasoningEffort ?: config.providers[provider]?.reasoningEffort ?: return this
        val effective = if (reasoningEffort == effort) this else copy(reasoningEffort = effort)
        effective.validatedReasoningEffort(provider)
        return effective
    }

    private fun AiResponse.withRequestDetails(
        provider: AiProviderId,
        request: AiRequest,
        capture: HttpExchangeCapture,
    ): AiResponse = copy(
        provider = provider.name.lowercase(),
        model = request.model.id,
        request = capture.requestBody,
        response = capture.responseBody(),
        redactHttpBodies = request.includeReasoning,
    )

    private fun textRequest(prompt: String, provider: AiProviderId, model: String?, format: JsonResponseFormat?) =
        AiRequest(
            model = AiModel(model ?: config.providers[provider]?.defaultModel ?: provider.defaultModelId),
            input = listOf(AiMessage(AiRole.USER, listOf(AiContentPart.Text(prompt)))),
            responseFormat = format,
        )

    private fun adapter(provider: AiProviderId, transport: HttpTransport): StreamingAiProvider {
        val settings = config.providers[provider]
        require(provider != AiProviderId.BFL) { "BFL image generation is available through generateImage()" }
        validateStore(provider, settings)
        val key = apiKey(provider)
        val endpoint = settings?.endpoint
        val maxOutputTokens = settings?.maxOutputTokens
        return when (provider) {
            AiProviderId.OPENAI -> OpenAiResponsesProvider(transport, key, endpoint, maxOutputTokens, settings?.store)
            AiProviderId.DEEPSEEK -> DeepSeekResponsesProvider(transport, key, endpoint, maxOutputTokens)
            AiProviderId.XAI -> XaiResponsesProvider(transport, key, endpoint, maxOutputTokens, settings?.store)
            AiProviderId.ZAI -> ZaiChatProvider(transport, key, endpoint, maxOutputTokens)
            AiProviderId.KIMI -> KimiChatProvider(transport, key, endpoint, maxOutputTokens)
            AiProviderId.PERPLEXITY -> PerplexityAgentProvider(transport, key, endpoint, maxOutputTokens, settings?.store)
            AiProviderId.BFL -> error("BFL is an image provider")
        }
    }

    private fun configuredApiKey(provider: AiProviderId): String? =
        config.providers[provider]?.apiKey?.takeIf(String::isNotBlank)

    private fun apiKey(provider: AiProviderId): String =
        configuredApiKey(provider) ?: throw MissingAiApiKeyException(provider)

    private fun validateStore(provider: AiProviderId, settings: AiProviderConfig?) {
        require(settings?.store == null || provider == AiProviderId.OPENAI ||
            provider == AiProviderId.XAI || provider == AiProviderId.PERPLEXITY) {
            "store is not supported for ${provider.name}"
        }
    }
}
