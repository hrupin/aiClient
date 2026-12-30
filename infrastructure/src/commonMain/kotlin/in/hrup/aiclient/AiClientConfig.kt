package `in`.hrup.aiclient

import `in`.hrup.aiclient.infrastructure.mcp.McpToolOptions
import `in`.hrup.aiclient.model.generation.ReasoningEffort
import kotlinx.serialization.Serializable

@Serializable
enum class AiProviderId(internal val defaultModelId: String, val apiKeySetting: String) {
    OPENAI("gpt-6-luna", "OPENAI_API_KEY"),
    DEEPSEEK("deepseek-flash", "DEEPSEEK_API_KEY"),
    XAI("grok-4.7", "XAI_API_KEY"),
    ZAI("glm-5.3", "ZAI_API_KEY"),
    KIMI("kimi-k3.1-pro", "KIMI_API_KEY"),
    PERPLEXITY("perplexity/sonar", "PERPLEXITY_API_KEY"),
    BFL("flux-3-image", "BFL_API_KEY"),
}

class AiProviderConfig(
    val apiKey: String? = null,
    val defaultModel: String? = null,
    val endpoint: String? = null,
) {
    /** Output token budget per text generation request, including each MCP round. */
    var maxOutputTokens: Int? = null
        private set

    /** Default reasoning effort for text requests to this provider. */
    var reasoningEffort: ReasoningEffort? = null
        private set

    /** Overrides response storage for providers that expose this setting. */
    var store: Boolean? = null
        private set

    constructor(
        apiKey: String? = null,
        defaultModel: String? = null,
        endpoint: String? = null,
        maxOutputTokens: Int?,
    ) : this(apiKey, defaultModel, endpoint) {
        require(maxOutputTokens == null || maxOutputTokens > 0) { "maxOutputTokens must be positive" }
        this.maxOutputTokens = maxOutputTokens
    }

    @OptIn(ExperimentalVersionOverloading::class)
    constructor(
        apiKey: String? = null,
        defaultModel: String? = null,
        endpoint: String? = null,
        maxOutputTokens: Int? = null,
        reasoningEffort: ReasoningEffort? = null,
        @IntroducedAt("0.1.16") store: Boolean? = null,
    ) : this(apiKey, defaultModel, endpoint, maxOutputTokens) {
        this.reasoningEffort = reasoningEffort
        this.store = store
    }
}

/** Connection settings for a named MCP server. */
class McpServerConfig(
    val endpoint: String,
    headers: Map<String, String> = emptyMap(),
) {
    val headers = headers.toMap()
}

class AiClientConfig(
    val defaultProvider: AiProviderId = AiProviderId.OPENAI,
    providers: Map<AiProviderId, AiProviderConfig> = emptyMap(),
    mcpServers: Map<String, McpServerConfig> = emptyMap(),
) {
    val providers = providers.toMap()
    val mcpServers = mcpServers.toMap()
    var mcpToolOptions: McpToolOptions = McpToolOptions()
        private set

    constructor(
        defaultProvider: AiProviderId = AiProviderId.OPENAI,
        providers: Map<AiProviderId, AiProviderConfig> = emptyMap(),
        mcpServers: Map<String, McpServerConfig> = emptyMap(),
        mcpToolOptions: McpToolOptions,
    ) : this(defaultProvider, providers, mcpServers) {
        this.mcpToolOptions = mcpToolOptions
    }
}

class MissingAiApiKeyException(val provider: AiProviderId) :
    IllegalStateException("API key is not configured for ${provider.name}. Set ${provider.apiKeySetting}.")
