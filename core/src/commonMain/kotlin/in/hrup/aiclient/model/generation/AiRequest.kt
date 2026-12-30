package `in`.hrup.aiclient.model.generation

import `in`.hrup.aiclient.model.conversation.AiConversationItem
import `in`.hrup.aiclient.model.tool.AiTool

@OptIn(ExperimentalVersionOverloading::class)
data class AiRequest(
    val model: AiModel,
    val input: List<AiConversationItem>,
    val tools: List<AiTool> = emptyList(),
    val responseFormat: JsonResponseFormat? = null,
    /** Overrides the configured provider default when specified. */
    val reasoningEffort: ReasoningEffort? = null,
    /** Keep provider-specific reasoning in [AiResponse.output] for the next turn. */
    @IntroducedAt("0.1.16") val includeReasoning: Boolean = false,
    /** Override a supported provider's parallel function-call setting. */
    @IntroducedAt("0.1.16") val parallelToolCalls: Boolean? = null,
)
