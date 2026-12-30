package `in`.hrup.aiclient.infrastructure.catalog

import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.provider.AiToolCapabilities

internal fun AiProviderId.adapterCapabilities(model: AiModel): AiToolCapabilities {
    val catalogModel = model in providerModelCatalog[name.lowercase()].orEmpty()
    val native = when (this) {
        AiProviderId.OPENAI -> model.id.startsWith("gpt-6") || model.id.startsWith("gpt-5") ||
            model.id.startsWith("gpt-4.1") || model.id.startsWith("gpt-4o")
        AiProviderId.XAI, AiProviderId.DEEPSEEK, AiProviderId.KIMI -> catalogModel
        AiProviderId.ZAI -> catalogModel && model.id != "glm-5v-turbo"
        AiProviderId.PERPLEXITY -> model.id == "anthropic/claude-sonnet-5-5"
        AiProviderId.BFL -> false
    }
    val structured = when (this) {
        AiProviderId.DEEPSEEK -> catalogModel
        AiProviderId.ZAI -> model.id != "glm-5v-turbo"
        AiProviderId.BFL -> false
        else -> true
    }
    return AiToolCapabilities(
        structuredOutput = structured,
        nativeToolCalling = native,
        streamingToolCalling = native,
        toolsWithStructuredOutput = this == AiProviderId.OPENAI && native,
        parallelToolCalls = native && (this == AiProviderId.OPENAI || this == AiProviderId.XAI),
    )
}

internal fun AiProviderId.directCapabilities(model: AiModel): AiToolCapabilities {
    if (model !in providerModelCatalog[name.lowercase()].orEmpty()) return AiToolCapabilities()
    val capabilities = adapterCapabilities(model)
    // This model accepts application-managed tools. Its legacy automatic MCP strategy is separate.
    return if (this == AiProviderId.ZAI && model.id == "glm-5v-turbo") {
        capabilities.copy(nativeToolCalling = true, streamingToolCalling = true)
    } else capabilities
}
