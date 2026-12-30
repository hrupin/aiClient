package `in`.hrup.aiclient.infrastructure.providers.text

import `in`.hrup.aiclient.infrastructure.mcp.McpRoundContext
import `in`.hrup.aiclient.infrastructure.providers.zai.ZaiPartialToolCall
import `in`.hrup.aiclient.infrastructure.providers.zai.ZaiStreamLengthException
import `in`.hrup.aiclient.infrastructure.structured.JsonStructuredOutput
import `in`.hrup.aiclient.model.conversation.AiConversationItem
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiReasoningItem
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.conversation.AiToolCall
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import `in`.hrup.aiclient.model.generation.AiUsage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class ChatCompletionsText(
    private val http: TextProviderHttp,
    private val nativeSchemaModels: Set<String> = emptySet(),
    private val allowsRemoteImageUrls: Boolean = true,
    private val supportsToolStreamParameter: Boolean = false,
    private val includeToolResultName: Boolean = false,
    private val maxContextBytes: Int? = null,
    private val diagnoseZaiLength: Boolean = false,
) {
    private val toolHistory = ChatToolHistory(maxContextBytes, includeToolResultName)

    fun toolSession(maxContextBytes: Int) = ChatCompletionsText(
        http, nativeSchemaModels, allowsRemoteImageUrls, supportsToolStreamParameter, includeToolResultName, maxContextBytes,
        diagnoseZaiLength,
    )

    private fun List<AiConversationItem>.withReasoning(request: AiRequest, text: String?): List<AiConversationItem> {
        if (!request.includeReasoning || text == null) return this
        val payload = buildJsonObject {
            put("reasoning_content", text)
            put("call_ids", JsonArray(filterIsInstance<AiToolCall>().map { JsonPrimitive(it.id) }))
        }
        return this + ProviderReasoning(requireNotNull(http.reasoningProvider), request.model.id, payload)
    }

    suspend fun generate(request: AiRequest, normalizeStructured: ((String) -> String)? = null): AiResponse {
        val structured = request.responseFormat?.let(::JsonStructuredOutput)
        val payload = request.toPayload(structured)
        val response = http.post(encode(payload))
        val decoded = response.decode<ChatResponse>(http.json)
        val choice = decoded.choices.singleOrNull()
            ?: response.fail("${http.provider} response must contain one choice")
        val message = response.copy(body = choice.message.toString()).decode<ChatMessage>(http.json)
        message.refusal?.let { response.fail(it, "refusal") }
        if (request.hasToolConversation() && choice.finishReason == "tool_calls" && message.toolCalls.isNotEmpty()) {
            val output = response.chatToolOutput(message.content, message.toolCalls).withReasoning(request, message.reasoningContent)
            toolHistory.remember(request, output, choice.message)
            return AiResponse(output, decoded.usage?.toAiUsage())
        }
        if (choice.finishReason != "stop" || message.toolCalls.isNotEmpty()) {
            response.fail("${http.provider} response finished with ${choice.finishReason}", choice.finishReason)
        }
        val text = message.content
        if (text == null || (request.includeReasoning && text.isEmpty() && message.reasoningContent != null)) {
            response.fail("${http.provider} response is missing output text")
        }
        val output = if (structured != null && normalizeStructured != null) normalizeStructured(text) else text
        val result = response.toAiResponse(listOf(listOf(output)), decoded.usage?.toAiUsage(), structured)
        return result.copy(output = result.output.withReasoning(request, message.reasoningContent))
    }

    fun stream(request: AiRequest, normalizeStructured: ((String) -> String)? = null): Flow<AiStreamEvent> = flow {
        val structured = request.responseFormat?.let(::JsonStructuredOutput)
        val payload = request.toPayload(structured).copy(
            stream = true,
            toolStream = true.takeIf { supportsToolStreamParameter && request.tools.isNotEmpty() },
        )
        val response = http.streamResponse()
        val text = StringBuilder()
        val toolConversation = request.hasToolConversation()
        val deltas = ChatToolDeltas(maxContextBytes).takeIf { toolConversation || request.includeReasoning }
        val normalize = normalizeStructured.takeIf { structured != null }
        // Wait for the first non-whitespace character before deciding whether to emit raw deltas.
        var streamAsReceived: Boolean? = if (normalize == null) true else null
        var usage: AiUsage? = null
        var finishReason: String? = null
        var textBytes = 0L
        var done = false
        http.stream(encode(payload)).takeWhile { frame ->
            done = frame.data == "[DONE]"
            !done
        }.collect { frame ->
            val event = http.streamResponse(frame.data)
            val chunk = event.decode<ChatStreamChunk>(http.json)
            if (chunk.error != null && chunk.error != JsonNull) {
                event.failFrom(event.decode<JsonObject>(http.json), "${http.provider} streaming error")
            }
            chunk.usage?.let { usage = it.toAiUsage() }
            for (choice in chunk.choices) {
                if ((finishReason != null && finishReason != "length") || choice.index != 0) {
                    response.fail("Unexpected ${http.provider} streaming choice")
                }
                choice.delta?.refusal?.let { response.fail(it, "refusal") }
                choice.finishReason?.takeIf { finishReason != "length" }?.let { reason ->
                    if (reason != "stop" && reason != "tool_calls" && !(diagnoseZaiLength && reason == "length")) {
                        response.fail("${http.provider} stream finished with $reason", reason)
                    }
                    finishReason = reason
                }
                choice.delta?.let { delta ->
                    if (toolConversation) deltas?.add(delta) else deltas?.addReasoning(delta.reasoningContent)
                }
                choice.delta?.content?.takeIf(String::isNotEmpty)?.let { delta ->
                    if (maxContextBytes != null) {
                        textBytes += delta.utf8Size()
                        if (textBytes > maxContextBytes) response.fail("Chat text exceeds the context size limit")
                    }
                    text.append(delta)
                    when (streamAsReceived) {
                        true -> emit(AiStreamEvent.TextDelta(0, 0, delta))
                        false -> Unit
                        null -> delta.firstOrNull { !it.isWhitespace() }?.let { first ->
                            streamAsReceived = first == '{'
                            if (first == '{') emit(AiStreamEvent.TextDelta(0, 0, text.toString()))
                        }
                    }
                }
            }
        }
        if (finishReason == "length") {
            throw ZaiStreamLengthException(
                model = request.model.id,
                maxOutputTokens = payload.maxTokens,
                reasoningEffort = request.reasoningEffort,
                usage = usage,
                mcpRound = currentCoroutineContext()[McpRoundContext]?.number,
                doneReceived = done,
                partialText = text.toString(),
                partialToolCalls = deltas?.calls().orEmpty().map { call ->
                    ZaiPartialToolCall(
                        index = checkNotNull(call.index),
                        id = call.id,
                        name = call.function?.name?.takeIf { it.isNotEmpty() },
                        arguments = call.function?.arguments.orEmpty(),
                    )
                },
            )
        }
        if (!done || finishReason == null) response.fail("${http.provider} stream ended before successful completion")
        val calls = deltas?.calls().orEmpty()
        if (finishReason == "tool_calls") {
            if (calls.isEmpty() || deltas == null) response.fail("Chat stream finished without requested tool calls")
            val output = response.chatToolOutput(text.toString(), calls).withReasoning(request, deltas.reasoningContent)
            toolHistory.remember(request, output, deltas.message(text.toString(), output, calls))
            output.forEachIndexed { index, item -> emit(AiStreamEvent.OutputItemCompleted(index, item)) }
            emit(AiStreamEvent.Completed(AiResponse(output, usage)))
            return@flow
        }
        if (calls.isNotEmpty()) response.fail("Chat stream returned tool calls without tool completion")
        if (text.isEmpty()) response.fail("${http.provider} stream is missing output text")
        val received = text.toString()
        val output = normalize?.invoke(received) ?: received
        val result = response.toAiResponse(listOf(listOf(output)), usage, structured)
        if (streamAsReceived != true) emit(AiStreamEvent.TextDelta(0, 0, output))
        val items = result.output.withReasoning(request, deltas?.reasoningContent)
        items.forEachIndexed { index, item -> emit(AiStreamEvent.OutputItemCompleted(index, item)) }
        emit(AiStreamEvent.Completed(result.copy(output = items)))
    }

    private fun encode(payload: ChatRequest): String {
        val encoded = http.json.encodeToString(payload)
        check(maxContextBytes == null || encoded.utf8Size() <= maxContextBytes) {
            "Chat tool request exceeds the wire context size limit"
        }
        return encoded
    }

    private fun AiRequest.toPayload(structured: JsonStructuredOutput?): ChatRequest {
        val toolConversation = hasToolConversation()
        val messages = if (!toolConversation && input.none { it is AiReasoningItem }) {
            textMessages(http.provider) { chatContent(it, http.provider, allowsRemoteImageUrls) }
                .map { chatWireMessage(it.role, it.content) }
        } else {
            require(input.isNotEmpty()) { "${http.provider} input must contain a message" }
            toolHistory.messages(this) { message ->
                require(message.role != AiRole.DEVELOPER && message.content.isNotEmpty()) { "Invalid chat message" }
                chatWireMessage(message.role.name.lowercase(), chatContent(message.content, http.provider, allowsRemoteImageUrls))
            }
        }
        val request = ChatRequest(
            model.id,
            messages,
            maxTokens = http.maxOutputTokens,
            reasoningEffort = http.reasoningEffort(this),
            tools = tools.map { it.toChatTool() }.takeIf { it.isNotEmpty() },
            toolChoice = "auto".takeIf { tools.isNotEmpty() },
            thinking = if (toolConversation && supportsToolStreamParameter) {
                buildJsonObject { put("clear_thinking", false) }
            } else null,
        )
        if (structured == null) return request
        if (model.id in nativeSchemaModels) {
            return request.copy(responseFormat = ChatResponseFormat(
                "json_schema", ChatJsonSchema(requireNotNull(responseFormat).name, structured.definition, strict = true),
            ))
        }
        val instruction = chatWireMessage(
            role = if (toolConversation) "user" else "system",
            content = JsonPrimitive(
                "Return exactly one JSON object matching the following JSON Schema. " +
                    "Do not include Markdown or any text outside the JSON object.\n${structured.definition}",
            ),
        )
        return request.copy(
            messages = if (toolConversation) messages + instruction else listOf(instruction) + messages,
            responseFormat = ChatResponseFormat("json_object"),
        )
    }
}

@Serializable
private data class ChatRequest(
    val model: String,
    val messages: List<JsonObject>,
    @SerialName("response_format") val responseFormat: ChatResponseFormat? = null,
    val stream: Boolean = false,
    @SerialName("max_tokens") val maxTokens: Int? = null,
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
    val tools: List<JsonObject>? = null,
    @SerialName("tool_choice") val toolChoice: String? = null,
    @SerialName("tool_stream") val toolStream: Boolean? = null,
    val thinking: JsonObject? = null,
)

@Serializable
private data class ChatResponseFormat(
    val type: String,
    @SerialName("json_schema") val jsonSchema: ChatJsonSchema? = null,
)

@Serializable
private data class ChatJsonSchema(
    val name: String,
    val schema: JsonObject,
    val strict: Boolean,
)

@Serializable
private data class ChatResponse(val choices: List<ChatChoice>, val usage: TextUsage? = null)

@Serializable
private data class ChatChoice(
    @SerialName("finish_reason") val finishReason: String,
    val message: JsonObject,
)

@Serializable
internal data class ChatMessage(
    val content: String? = null,
    val refusal: String? = null,
    @SerialName("reasoning_content") val reasoningContent: String? = null,
    @SerialName("tool_calls") val toolCalls: List<ChatFunctionCall> = emptyList(),
)

@Serializable
private data class ChatStreamChunk(
    val choices: List<ChatStreamChoice> = emptyList(),
    val usage: TextUsage? = null,
    val error: JsonElement? = null,
)

@Serializable
private data class ChatStreamChoice(
    val index: Int,
    val delta: ChatMessage? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)
