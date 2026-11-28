package `in`.hrup.aiclient.infrastructure.providers.zai

import `in`.hrup.aiclient.infrastructure.providers.text.ProviderResponseException
import `in`.hrup.aiclient.model.generation.AiUsage
import `in`.hrup.aiclient.model.generation.ReasoningEffort

/** The stream reached its generation limit. Partial output may be incomplete or invalid JSON. */
class ZaiStreamLengthException internal constructor(
    val model: String,
    val maxOutputTokens: Int?,
    val reasoningEffort: ReasoningEffort?,
    val usage: AiUsage?,
    /** One-based model request number within an automatic MCP conversation. */
    val mcpRound: Int?,
    val doneReceived: Boolean,
    val partialText: String,
    val partialToolCalls: List<ZaiPartialToolCall>,
) : ProviderResponseException(
    provider = "Z.ai",
    httpStatus = 200,
    requestId = null,
    code = "length",
    message = "Z.ai stream finished with length " +
        "(model=$model, max_tokens=${maxOutputTokens ?: "provider default"}, " +
        "reasoning_effort=${reasoningEffort?.name?.lowercase() ?: "provider default"}, " +
        "usage=${usage ?: "unavailable"}, mcpRound=${mcpRound ?: "none"}, " +
        "doneReceived=$doneReceived, partialTextChars=${partialText.length}, partialToolCalls=${partialToolCalls.size})",
)

/** Assembled wire arguments, which can end partway through a JSON value. */
data class ZaiPartialToolCall(
    val index: Int,
    val id: String?,
    val name: String?,
    val arguments: String,
)
