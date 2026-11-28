package `in`.hrup.aiclient.infrastructure.providers.text

import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.ReasoningEffort
import `in`.hrup.aiclient.model.generation.ReasoningEffort.*
import kotlinx.serialization.Serializable

@Serializable
internal data class ResponsesReasoning(val effort: String)

private val lowHighMax = setOf(LOW, HIGH, MAX)
private val lowToXhigh = setOf(LOW, MEDIUM, HIGH, XHIGH)
private val openAiModelSnapshot = Regex("-[0-9]{4}-[0-9]{2}-[0-9]{2}$")

internal fun AiRequest.validatedReasoningEffort(provider: AiProviderId?): String? {
    val effort = reasoningEffort ?: return null
    val modelId = model.id
    val levels: Set<ReasoningEffort> = when (provider) {
        AiProviderId.OPENAI -> when (modelId.replace(openAiModelSnapshot, "")) {
            "gpt-6.2-astra", "gpt-6.2-sol" -> lowToXhigh + MAX
            "gpt-6.1-terra", "gpt-6-luna" -> lowToXhigh + setOf(NONE, MAX)
            "gpt-5.4", "gpt-5.4-mini" -> lowToXhigh + NONE
            else -> emptySet()
        }
        AiProviderId.DEEPSEEK -> when (modelId) {
            "deepseek-flash", "deepseek-v4-pro" -> lowHighMax + NONE
            else -> emptySet()
        }
        AiProviderId.XAI -> when (modelId) {
            "grok-4.7", "grok-4.6", "grok-4.20-multi-agent" -> lowToXhigh
            "grok-4.5" -> setOf(LOW, MEDIUM, HIGH)
            "grok-4.3" -> setOf(NONE, LOW, MEDIUM)
            else -> emptySet()
        }
        AiProviderId.ZAI -> when (modelId) {
            "glm-5.3", "glm-5.3-flash", "glm-5.3-flashx" -> lowHighMax
            "glm-5.2" -> ReasoningEffort.entries.toSet()
            else -> emptySet()
        }
        AiProviderId.KIMI -> when (modelId) {
            "kimi-k3.1-pro", "kimi-k3.1-pro-highspeed", "kimi-k3" -> lowHighMax
            else -> emptySet()
        }
        else -> emptySet()
    }
    require(levels.isNotEmpty()) { "Reasoning effort is not supported for model $modelId" }
    require(effort in levels) {
        "Reasoning effort ${effort.name.lowercase()} is not supported for model $modelId. " +
            "Supported levels: ${levels.joinToString { it.name.lowercase() }}"
    }
    return effort.name.lowercase()
}
