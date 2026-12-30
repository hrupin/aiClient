package `in`.hrup.aiclient.infrastructure.providers.text

import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.infrastructure.catalog.directCapabilities
import `in`.hrup.aiclient.model.conversation.AiReasoningItem
import `in`.hrup.aiclient.model.generation.AiRequest
import kotlinx.serialization.json.JsonObject

internal class ProviderReasoning(provider: AiProviderId, model: String, val payload: JsonObject) :
    AiReasoningItem(provider.name.lowercase(), model) {
    override fun equals(other: Any?): Boolean = other is ProviderReasoning &&
        provider == other.provider && model == other.model && payload == other.payload

    override fun hashCode(): Int = 31 * (31 * provider.hashCode() + model.hashCode()) + payload.hashCode()
}

internal fun AiRequest.forProvider(provider: AiProviderId): AiRequest {
    require(parallelToolCalls == null || provider.directCapabilities(model).parallelToolCalls) {
        "parallelToolCalls is not supported for ${provider.name}/${model.id}"
    }
    if (input.none { it is AiReasoningItem }) return this
    val history = input.filter { item ->
        item !is AiReasoningItem || (includeReasoning && item is ProviderReasoning &&
            item.provider == provider.name.lowercase() && item.model == model.id)
    }
    return if (history.size == input.size) this else copy(input = history)
}
