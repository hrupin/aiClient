# aiClient

aiClient is a Kotlin Multiplatform library for text generation with OpenAI,
DeepSeek, xAI, Z.ai, Kimi, and Perplexity. It supports request–response
generation, streaming with Kotlin Flow, Structured Output validated against
JSON Schema, image analysis with vision-capable models, image generation
with Black Forest Labs, and tools executed by the application or through Local MCP.

Targets include JVM (server and Desktop), Android (API 24+), iOS arm64, and
iOS Simulator arm64.

See the [API reference](docs/api-reference.md) for request and response contracts,
MCP behavior, and error handling.

## Contents

- [Installation](#installation) · [What's new in 0.1.17](#whats-new-in-0117) · [What's new in 0.1.16](#whats-new-in-0116) · [Upgrading from 0.1.15](#upgrading-from-0115)
- [Dependency injection](#dependency-injection) · [Model catalog](#model-catalog) · [Choosing a fallback model](#choosing-a-fallback-model)
- [Four generation modes](#four-generation-modes) · [Conversation history](#conversation-roles-and-history) · [Provider logging](#final-results-and-provider-logging)
- [Application-managed tools](#application-managed-tools) · [Local MCP](#local-mcp-and-request-scoped-tools)
- [Image analysis](#image-analysis) · [BFL image generation](#image-generation-with-black-forest-labs)
- [Error handling](#error-handling) · [Tests](#tests) · [Development and publishing](#development-and-publishing) · [License](#license)

## Installation

To build from a Git tag, map the Gradle module to its repository in the
consumer's `settings.gradle.kts`.

```kotlin
sourceControl {
    gitRepository(uri("https://github.com/hrupin/aiClient.git")) {
        producesModule("in.hrup.aiclient:infrastructure")
    }
}
```

In a JVM or Android consumer's `build.gradle.kts`, use the dependency below.
For KMP, put the same `implementation` line in `commonMain.dependencies`.
Gradle matches the Git tag `v0.1.17` exactly. Git installation will
resolve once that tag is published.

```kotlin
dependencies {
    implementation("in.hrup.aiclient:infrastructure:v0.1.17")
}
```

For Maven Central, add `mavenCentral()` to your dependency repositories and use
the published artifact `in.hrup.aiclient:kmp`. Git uses the Gradle project
name `infrastructure`. The published client includes `core` transitively.
For domain models and contracts alone, use `in.hrup.aiclient:core`.

Maven Central currently provides `implementation("in.hrup.aiclient:kmp:0.1.15")`.

## What's new in 0.1.17

`AiClient.availableModelsByProvider` lists catalog models for providers
with a configured API key. Use it to populate a model picker or select
models for an agent. [Model catalog](#model-catalog)

## What's new in 0.1.16

| API | Use and default |
| --- | --- |
| `AiRequest.includeReasoning` | Defaults to `false`. Set it to `true` to carry available opaque reasoning into the next turn. OpenAI, DeepSeek and xAI replay reasoning items. Kimi and Z.ai restore `reasoning_content`. Perplexity replays a function call's signature when supplied on models with external tools. A model may return an answer or call without any reasoning. |
| `AiRequest.parallelToolCalls` | Defaults to `null`. On listed OpenAI and xAI models, set `false` to request sequential calls or `true` to permit parallel calls. The setting is sent only when the request declares tools. An explicit value on an unsupported model raises `IllegalArgumentException`. |
| `AiProviderConfig.store` | Defaults to `null`, which preserves the adapter's existing storage setting for each request. OpenAI, xAI and Perplexity accept an explicit `true` or `false`. Other providers reject either value with `IllegalArgumentException`. The provider's retention policy still applies. |
| `AiClient.capabilities()` | Reads local model metadata on demand. Omitting arguments uses the client's default provider and its configured or built-in default model. Unknown models and BFL return all flags as `false`. |

The existing `reasoningEffort` asks the model how deeply to reason.
`includeReasoning` controls which continuation data the application receives
and can send back. See the [request options](docs/api-reference.md#application-managed-tools)
and [reasoning effort](docs/api-reference.md#reasoning-effort). For the storage
defaults on each request path, see [response storage](docs/api-reference.md#response-storage).

## Dependency injection

Register an `AiClient` in your application's dependency container. Pass in
the application configuration and a shared `HttpClient`. The application
loads secrets and closes the HTTP client at shutdown. You can inject your
own Ktor client or use `createHttpClient()`, which selects CIO on JVM,
OkHttp on Android, and Darwin on iOS.

```kotlin
import `in`.hrup.aiclient.AiClient
import `in`.hrup.aiclient.AiClientConfig
import `in`.hrup.aiclient.AiProviderConfig
import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.McpServerConfig
import `in`.hrup.aiclient.infrastructure.http.createHttpClient

val httpClient = createHttpClient()
val ai = AiClient(
    httpClient = httpClient,
    config = AiClientConfig(
        defaultProvider = AiProviderId.OPENAI,
        providers = mapOf(
            AiProviderId.OPENAI to AiProviderConfig(apiKey = openAiKey),
            AiProviderId.KIMI to AiProviderConfig(
                apiKey = kimiKey,
                defaultModel = "kimi-k3",
            ),
        ),
        mcpServers = mapOf(
            "catalog" to McpServerConfig(endpoint = "https://mcp.example.com/mcp"),
        ),
    ),
)
```

The application supplies `openAiKey` and `kimiKey`. Use
`AiProviderConfig.endpoint` to override the full provider URL. To authenticate
to an MCP server, pass connection headers to `McpServerConfig`, such as
`headers = mapOf("Authorization" to "Bearer $mcpToken")`.

OpenAI is the default provider. For prompt-based calls, model selection uses
the call's `model` argument first, then the configured `defaultModel`, then
the provider default. Overloads that accept an `AiRequest` use `request.model`.

| Provider | API key setting | Default model |
| --- | --- | --- |
| `OPENAI` | `OPENAI_API_KEY` | `gpt-6-luna` |
| `DEEPSEEK` | `DEEPSEEK_API_KEY` | `deepseek-flash` |
| `XAI` | `XAI_API_KEY` | `grok-4.7` |
| `ZAI` | `ZAI_API_KEY` | `glm-5.3` |
| `KIMI` | `KIMI_API_KEY` | `kimi-k3.1-pro` |
| `PERPLEXITY` | `PERPLEXITY_API_KEY` | `perplexity/sonar` |
| `BFL` | `BFL_API_KEY` | `flux-3-image` (image generation) |

The setting names appear in error messages and are used by live tests.
Applications supply the values through `AiProviderConfig.apiKey`. Configure
keys for the providers your application uses. A missing or blank key raises
`MissingAiApiKeyException` before any network request, when calling
`generate()` or collecting the flow from `stream()`.

### Model catalog

Use the `AiClient` from your dependency container to list models for providers
with a nonblank API key, including BFL. `ai.availableModelsByProvider` keeps
the provider order, model order and model objects from `AiCatalog.modelsByProvider`.
It reads the bundled catalog without contacting providers. A configured key
does not guarantee that the account can use every listed model.

This example selects models for an agent that needs native tool calls and
structured output. The filter excludes `perplexity/sonar` and all BFL models.

```kotlin
import `in`.hrup.aiclient.AiCatalogModel
import `in`.hrup.aiclient.AiClient

fun modelsForAgent(ai: AiClient): List<AiCatalogModel> =
    ai.availableModelsByProvider.values.flatten().filter { model ->
        val caps = ai.capabilities(model.provider, model.modelId)
        caps.nativeToolCalling && caps.structuredOutput
    }
```

With only a DeepSeek key configured, `ai.availableModelsByProvider.toJson()` returns

```json
{"DEEPSEEK":[{"modelId":"deepseek-flash","provider":"DEEPSEEK","key":"deepseek:deepseek-flash"},{"modelId":"deepseek-v4-pro","provider":"DEEPSEEK","key":"deepseek:deepseek-v4-pro"}]}
```

With no configured keys it returns

```json
{}
```

To read the full catalog independently of client configuration, use `AiCatalog`.

```kotlin
import `in`.hrup.aiclient.AiCatalog
import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.toJson

val modelsByProvider = AiCatalog.modelsByProvider
val deepSeekModels = modelsByProvider.getValue(AiProviderId.DEEPSEEK)
val defaultModel = AiCatalog.getDefaultModel(AiProviderId.DEEPSEEK)
val selected = AiCatalog.getModel("deepseek:deepseek-flash")

val catalogJson = modelsByProvider.toJson()
val deepSeekJson = deepSeekModels.toJson()
val selectedJson = selected.toJson()
```

`getDefaultModel(provider)` returns the provider's built-in default as an
`AiCatalogModel`. A client can override its default through
`AiProviderConfig.defaultModel`.

Each model includes a `key`, such as `deepseek:deepseek-flash`, with the
provider name in lowercase. All three `toJson()` formats include it on
each model object. Pass the stored key as-is to `getModel()`, which matches
it exactly. When no key matches, `getModel()` returns `null` and
`toJson()` encodes it as the JSON literal `null`.

Each entry provides a `provider` and a `modelId` to pass as the `provider`
and `model` arguments to `generate()` or `stream()`. For BFL, pass
`modelId` as the `model` argument to `generateImage()`. Model availability
depends on the provider API and your account. See the [catalog usage
example](docs/api-reference.md#model-catalog) in the API reference.

## Application-managed tools

With an agent framework such as Google ADK, the application owns the history
and executes the tools. This example answers a stock question using the
application's inventory. Pass the same history list on subsequent turns.

```kotlin
import `in`.hrup.aiclient.AiClient
import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.infrastructure.structured.parseJsonResponseFormat
import `in`.hrup.aiclient.model.conversation.*
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest
import `in`.hrup.aiclient.model.tool.AiTool
import `in`.hrup.aiclient.model.value.AiValue

suspend fun answerStockQuestion(
    ai: AiClient,
    history: MutableList<AiConversationItem>,
    question: String,
    inventory: Map<String, Int>,
): String {
    val schema = parseJsonResponseFormat(
        "stock_args",
        """{"type":"object","properties":{"sku":{"type":"string"}},
            "required":["sku"],"additionalProperties":false}""",
    ).schema
    val tool = AiTool("stock_count", "Look up the number of units in stock", schema)
    history += AiMessage(AiRole.USER, listOf(AiContentPart.Text(question)))
    repeat(8) {
        val request = AiRequest(
            model = AiModel("gpt-6.1-terra"), input = history.toList(),
            tools = listOf(tool), includeReasoning = true,
        )
        val response = ai.generate(request, AiProviderId.OPENAI)
        history += response.output
        val calls = response.output.filterIsInstance<AiToolCall>()
        if (calls.isEmpty()) return response.content
        for (call in calls) {
            val sku = (call.arguments.fields["sku"] as? AiValue.Text)?.value
            val count = if (call.name == tool.name && sku != null) inventory[sku] else null
            history += AiToolResult(
                callId = call.id,
                content = listOf(AiContentPart.Text(count?.toString() ?: "Unknown tool or SKU")),
                isError = count == null,
            )
        }
    }
    error("Agent exceeded eight model turns")
}

suspend fun checkStock(ai: AiClient): String = answerStockQuestion(
    ai, mutableListOf(), "Use stock_count to check stock for A17 and B24.",
    mapOf("A17" to 4, "B24" to 6),
)
```

Append the **entire output once**, in its original order, including any
reasoning items. One response can contain several calls. Return one result
per call with its original ID before asking the model for the next turn.
For a stream, take the output from `Completed.response`. With
[Local MCP](#local-mcp-and-request-scoped-tools), aiClient calls the selected
tools and sends their results to the model.

### Choosing a fallback model

Choose a model before starting a tool conversation. Here the application
requires native tools and the option to disable parallel calls. It checks
its candidates in order, using the bundled capability data.

```kotlin
import `in`.hrup.aiclient.AiCatalog
import `in`.hrup.aiclient.AiCatalogModel
import `in`.hrup.aiclient.AiClient

fun chooseToolModel(ai: AiClient): AiCatalogModel {
    val candidates = listOf("kimi:kimi-k3", "openai:gpt-6.1-terra", "xai:grok-4.7")
    return candidates.mapNotNull(AiCatalog::getModel).firstOrNull { model ->
        val caps = ai.capabilities(model.provider, model.modelId)
        caps.nativeToolCalling && caps.parallelToolCalls
    } ?: error("No candidate exposes the parallel-call setting")
}
```

Use the selected `provider` and `modelId` for the conversation. aiClient
leaves the choice to the application and never switches models automatically.
The lookup requires no key and does not verify account access.
Reasoning items can be replayed only with the originating provider and model.
If a tool has already changed application state, do not automatically restart
the operation on another model. The same action could run twice.
See the [model capabilities and live results](docs/api-reference.md#model-capabilities).

### Upgrading from 0.1.15

Existing calls keep their request format, responses, stream events and
errors when the new options are omitted. To recompile an exhaustive Kotlin
`when` on `AiConversationItem`, add a branch for `is AiReasoningItem`.
Keep the item in history even if the UI skips it. When `includeReasoning`
is enabled, `AiResponse.toString()` hides the raw HTTP bodies. Direct reads
of `request` and `response` can still contain reasoning.
[Upgrade details](docs/api-reference.md#upgrading-from-0115)

## Four generation modes

Run these examples from a suspend context using the configured `ai` above.

### 1. Request–response without a schema

```kotlin
import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiMessage

val response = ai.generate(
    prompt = "Explain Kotlin Flow in one sentence.",
    provider = AiProviderId.KIMI,
    model = "kimi-k3",
)
val text = response.output.filterIsInstance<AiMessage>()
    .flatMap { it.content }
    .filterIsInstance<AiContentPart.Text>()
    .joinToString("") { it.text }
println(text)
```

### 2. Streaming without a schema

```kotlin
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import kotlinx.coroutines.flow.collect

ai.stream("Give three short examples of using Kotlin Flow.").collect { event ->
    when (event) {
        is AiStreamEvent.TextDelta -> print(event.text)
        is AiStreamEvent.OutputItemCompleted -> Unit
        is AiStreamEvent.Completed -> println("\nTokens: ${event.response.usage?.totalTokens}")
    }
}
```

The flow is cold. Each collection starts a new request, and cancelling the
collecting coroutine cancels the request. A successful flow ends with
`Completed`. Failures propagate through the flow.

### 3. Request–response with JSON Schema

```kotlin
import `in`.hrup.aiclient.infrastructure.structured.parseJsonResponseFormat
import `in`.hrup.aiclient.model.value.AiValue

val resultFormat = parseJsonResponseFormat(
    "extraction_result",
    """
    {
      "type": "object",
      "properties": {
        "title": {"type": "string"},
        "tags": {"type": "array", "items": {"type": "string"}},
        "details": {
          "type": "object",
          "properties": {
            "language": {"type": "string"},
            "confidence": {"type": "number"},
            "reviewed": {"type": "boolean"}
          },
          "required": ["language", "confidence", "reviewed"],
          "additionalProperties": false
        }
      },
      "required": ["title", "tags", "details"],
      "additionalProperties": false
    }
    """.trimIndent(),
)

val extractionPrompt = "Extract a title, tags, and metadata from: An introduction to Kotlin Flow."
val structured = requireNotNull(
    ai.generate(extractionPrompt, responseFormat = resultFormat).structuredOutput,
)
val title = (structured.fields.getValue("title") as AiValue.Text).value
println(title)
```

`structuredOutput` contains a validated `AiValue.Object`. Read `content` for
the validated JSON as text. The
response root must be an object. A failed validation raises
`StructuredOutputException`, whose `violations` field contains the schema
violations when available.

OpenAI, DeepSeek, xAI, Perplexity, and `kimi-k3` receive the schema through
their API's structured output format. Z.ai and the other Kimi models use JSON
mode with the schema in the generation instructions. aiClient validates the
completed result locally in every case. If `kimi-k3` wraps a single object in
an array, the adapter extracts the object and validates it against the original
schema.

### 4. Streaming with JSON Schema

```kotlin
ai.stream(extractionPrompt, responseFormat = resultFormat).collect { event ->
    when (event) {
        is AiStreamEvent.TextDelta -> print(event.text)
        is AiStreamEvent.OutputItemCompleted -> Unit
        is AiStreamEvent.Completed -> {
            val validated = requireNotNull(event.response.structuredOutput)
            println("\nResult fields: ${validated.fields.keys}")
        }
    }
}
```

Deltas may contain partial JSON. Use `Completed.response.structuredOutput`
when application logic depends on validated data. If `kimi-k3` starts a
response with an array wrapper, the adapter collects it before emitting the
normalized object.

## Image analysis

Use a vision-capable model and pass the prompt and image together in a user
message. The separate opt-in vision suite targets the following models.
The 0.1.16 text matrix did not test image analysis.

| Provider | Model | Image sources |
| --- | --- | --- |
| OpenAI | `gpt-6-luna` | Public URL, Base64 |
| DeepSeek | `deepseek-flash` | Public URL, Base64 |
| xAI | `grok-4.7` | Public URL, Base64 |
| Z.ai | `glm-5v-turbo` | Public URL, Base64 |
| Kimi | `kimi-k3.1-pro` | Public URL converted to Base64 by aiClient, or Base64 |
| Perplexity Agent API | `openai/gpt-5.6-luna` | Public HTTPS URL, Base64 |

For inline data, pass the image bytes as plain Base64 with their media type.
Kimi's endpoint accepts inline Base64. When you supply a URL for Kimi,
aiClient downloads the image using the application's HTTP client, validates
the response media type and a 32 MiB per-image limit, and sends a Base64 data
URL to Kimi. Pass trusted image URLs to this client-side download path.

```kotlin
import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiImageSource
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest

val image = AiImageSource.Url("https://example.com/image.jpg")
// For local bytes, use AiImageSource.Base64(encodedImage, "image/jpeg").
val visionRequest = AiRequest(
    model = AiModel("gpt-6-luna"),
    input = listOf(AiMessage(AiRole.USER, listOf(
        AiContentPart.Text("Describe this image."),
        AiContentPart.Image(image),
    ))),
)
val description = ai.generate(visionRequest, provider = AiProviderId.OPENAI).content
```

For streaming, pass the same request to `ai.stream()`. To require a JSON
Schema in either mode, set `responseFormat` in the request. aiClient builds
the data URL for Base64 inputs. The captured request body includes the image
URL or Base64 data, so account for image contents when retaining logs.

Run the opt-in vision tests for each provider and image source across all
four modes.

```sh
./gradlew :infrastructure:openAiVisionIntegrationTest
./gradlew :infrastructure:providerVisionIntegrationTest
```

## Image generation with Black Forest Labs

Add `AiProviderId.BFL to AiProviderConfig(apiKey = bflKey)` to the provider map
in `AiClientConfig`. Call `generateImage()` from a suspend context.

```kotlin
import `in`.hrup.aiclient.model.image.AiImageFormat

val result = ai.generateImage(
    prompt = "A small blue ceramic cup on a plain white background.",
    model = "flux-3-image-klein",
    outputFormat = AiImageFormat.PNG,
    width = 1017,
    height = 775,
)
println(result.imageUrl)
println(result.costCredits)
println(result.request) // The JSON sent to BFL contains width=1024 and height=768.
```

Use `AiImageFormat.PNG` or `AiImageFormat.JPEG` with FLUX 3 Image Klein
and FLUX.2. FLUX 3 Image (`flux-3-image`) uses the provider's output format.
Omit `outputFormat` when using that model.

Set `width` and `height` in pixels for generation or editing. Supply both
together for FLUX 3 Image and FLUX 3 Image Klein. Omit both to let BFL
choose the dimensions. For these two models, the client raises sides below
the minimum, lowers sides above the maximum, and rounds to the nearest
multiple of 16. It also reduces the size as needed to meet the model's
pixel and aspect ratio limits. See the [size limits and examples](docs/api-reference.md#image-dimensions).

Pass `images` to edit or combine existing images. The list preserves input
order and supports public HTTP(S) URLs and raw Base64.

```kotlin
import `in`.hrup.aiclient.model.conversation.AiImageSource

val edited = ai.generateImage(
    prompt = "Change the background to a warm studio setting.",
    images = listOf(AiImageSource.Url("https://example.com/source.jpg")),
    model = "flux-2-pro",
    outputFormat = AiImageFormat.JPEG,
)
println(edited.imageUrl)
```

For local image bytes, use `AiImageSource.Base64(encodedImage, "image/jpeg")`.
Pass the raw Base64 string. FLUX 3 supports up to ten references. FLUX.2
supports up to eight references, or four for FLUX.2 Klein.

aiClient submits the job, polls the URL returned by BFL, and returns an
`AiImageResponse` when the job is ready. Use `imageUrl` to download the result,
`request` and `response` to inspect the submitted JSON and final poll, and
`costCredits` for the reported price in BFL credits. Delivery links expire
after ten minutes. The default model comes from the BFL provider configuration
or falls back to `flux-3-image`. See the [image API reference](docs/api-reference.md#image-generation)
for response fields and polling behavior.

For a custom BFL endpoint, set `AiProviderConfig.endpoint` to the API base
URL, such as `https://api.eu.bfl.ai/v1`. The library appends the model ID.

Set `BFL_API_KEY` in the environment or local `.env` to run the opt-in test.

```sh
./gradlew :infrastructure:bflIntegrationTest
# Image editing only
./gradlew :infrastructure:bflIntegrationTest --tests '*editsImageFrom*'
```

## Final results and provider logging

`generate()` returns an `AiResponse`. A successful `stream()` exposes the same
type in `AiStreamEvent.Completed.response`. Use `content` for the final assistant
text or validated JSON, and use `request` and `response` for diagnostics.

| Field | Value |
| --- | --- |
| `content` | Final assistant text or validated JSON text. |
| `request` | The JSON body actually sent to the AI provider. |
| `response` | The original provider response body, including received SSE frames through completion for streaming calls. |
| `provider`, `model` | Provider ID and the requested model ID. |
| `tokensSent`, `tokensReceived` | Provider-reported input and output tokens across all provider turns. Each count defaults to zero if absent. |
| `structuredOutput` | The validated `AiValue.Object` when a response schema was requested. |

The example uses a logging callback so the application controls where to store
provider payloads and how to redact them.

```kotlin
import `in`.hrup.aiclient.AiClient
import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import kotlinx.coroutines.flow.collect

private fun logExchange(result: AiResponse, log: (String) -> Unit) {
    log("Provider ${result.provider}, model ${result.model}")
    log("Input tokens ${result.tokensSent}, output tokens ${result.tokensReceived}")
    log("Request body: ${result.request}")
    log("Response body: ${result.response}")
}

suspend fun generateAndLog(ai: AiClient, log: (String) -> Unit): String {
    val result = ai.generate("Explain Kotlin Flow in one sentence.")
    logExchange(result, log)
    return result.content
}

suspend fun streamAndLog(ai: AiClient, log: (String) -> Unit) {
    ai.stream("Explain Kotlin Flow in one sentence.").collect { event ->
        when (event) {
            is AiStreamEvent.TextDelta -> print(event.text)
            is AiStreamEvent.OutputItemCompleted -> Unit
            is AiStreamEvent.Completed -> logExchange(event.response, log)
        }
    }
}
```

These fields capture the final provider exchange. With Local MCP, the final
request body includes the tool result when a tool runs. HTTP headers and separate
intermediate model and MCP exchanges are outside these fields. Provider bodies may
contain user and tool data, so redact sensitive content before persisting logs.
See the [API reference](docs/api-reference.md#provider-exchange-capture) for
details about the capture behavior.

## Conversation roles and history

Use the `AiRequest` overload when you need explicit message roles or a multi-turn
conversation. Keep the messages in chronological order and store the history in
your application. The text-only examples below append the assistant messages
from the completed response. For turns with tools or reasoning, keep all output
items as shown in [Application-managed tools](#application-managed-tools).

| Role | Purpose |
| --- | --- |
| `SYSTEM` | Persistent instructions for the conversation. |
| `DEVELOPER` | Application instructions on adapters and models that support this role, such as OpenAI Responses. |
| `USER` | A message from the user. |
| `ASSISTANT` | A previous model response. |
| `TOOL` | Represented by `AiToolResult` in the domain model. Use the original call ID when returning an application-managed result. |

### Request–response with history

```kotlin
import `in`.hrup.aiclient.AiClient
import `in`.hrup.aiclient.AiProviderId
import `in`.hrup.aiclient.model.conversation.AiContentPart
import `in`.hrup.aiclient.model.conversation.AiMessage
import `in`.hrup.aiclient.model.conversation.AiRole
import `in`.hrup.aiclient.model.generation.AiModel
import `in`.hrup.aiclient.model.generation.AiRequest

fun message(role: AiRole, text: String): AiMessage =
    AiMessage(role, listOf(AiContentPart.Text(text)))

suspend fun chatWithHistory(ai: AiClient): MutableList<AiMessage> {
    val model = AiModel("gpt-6-luna")
    val history = mutableListOf(
        message(AiRole.SYSTEM, "You teach Kotlin to beginners."),
        message(AiRole.DEVELOPER, "Keep each answer under 100 words."),
    )

    history += message(AiRole.USER, "What is Kotlin Flow?")
    val first = ai.generate(
        request = AiRequest(model = model, input = history.toList()),
        provider = AiProviderId.OPENAI,
    )
    history += first.output.filterIsInstance<AiMessage>()
        .filter { it.role == AiRole.ASSISTANT }

    history += message(AiRole.USER, "Can you show a small example of that?")
    val second = ai.generate(
        request = AiRequest(model = model, input = history.toList()),
        provider = AiProviderId.OPENAI,
    )
    history += second.output.filterIsInstance<AiMessage>()
        .filter { it.role == AiRole.ASSISTANT }
    return history
}
```

Use `SYSTEM`, `USER`, and `ASSISTANT` for text conversations shared across
providers. Check role support before including `DEVELOPER` with a different
provider or model.

### Streaming with history

Pass the same history snapshot to `stream()`. Display text deltas as they arrive
and append the assistant's message once, from `Completed`.

```kotlin
import `in`.hrup.aiclient.model.generation.AiStreamEvent
import kotlinx.coroutines.flow.collect

suspend fun streamNextTurn(ai: AiClient, history: MutableList<AiMessage>) {
    history += message(AiRole.USER, "How do I cancel collection?")
    val request = AiRequest(model = AiModel("gpt-6-luna"), input = history.toList())

    ai.stream(request, provider = AiProviderId.OPENAI).collect { event ->
        when (event) {
            is AiStreamEvent.TextDelta -> print(event.text)
            is AiStreamEvent.OutputItemCompleted -> Unit
            is AiStreamEvent.Completed -> {
                history += event.response.output.filterIsInstance<AiMessage>()
                    .filter { it.role == AiRole.ASSISTANT }
            }
        }
    }
}
```

Call `streamNextTurn(ai, chatWithHistory(ai))` to stream a third turn.

To use JSON Schema in either mode, set `responseFormat` on the `AiRequest`.
You can also pass `mcpTools` to either overload alongside the history.

## Local MCP and request-scoped tools

Register each MCP server by ID in the DI configuration with its URL and
connection headers. Select the tools separately for each request. In
`mcpTools`, each key is a configured server ID and each value is the set of
tool names the model can use for that request. An empty selection makes no
MCP requests.

```kotlin
val catalogTools = mapOf("catalog" to setOf("get_available_models"))
val prompt = "Use MCP to list models. Return the ID and provider of the first model."

val modelFormat = parseJsonResponseFormat(
    "model",
    """
    {
      "type": "object",
      "properties": {
        "id": {"type": "string"},
        "provider": {"type": "string"}
      },
      "required": ["id", "provider"],
      "additionalProperties": false
    }
    """.trimIndent(),
)

// Request–response with text or JSON Schema.
val answer = ai.generate(prompt, mcpTools = catalogTools)
val jsonAnswer = ai.generate(prompt, responseFormat = modelFormat, mcpTools = catalogTools)

// Streaming with text or JSON Schema. Collect the chosen flow to start the request.
val textEvents = ai.stream(prompt, mcpTools = catalogTools)
val jsonEvents = ai.stream(prompt, responseFormat = modelFormat, mcpTools = catalogTools)
```

aiClient discovers the selected tools with `tools/list`. In the default
`AUTO` strategy, it uses native Function Calling for supported models or
iterative JSON selection through Structured Output. The model receives the
results of each batch before it chooses the next one, so later calls can
use earlier results. Tools with the same name on different servers get
distinct aliases. The caller's schema still applies to the final answer.

Configure strategy, timeouts, and generation limits through
`AiClientConfig.mcpToolOptions`. Streaming delivers the final answer and one
`Completed` event with usage summed across the provider turns. See the
[API reference](docs/api-reference.md#local-mcp) for details.

When using an adapter directly, the `in.hrup.aiclient.infrastructure.mcp`
package provides `StreamableHttpMcpClient`, `generateWithMcpTools()`, and
`streamWithMcpTools()` for model-selected tools. Use `generateWithMcp()`
or `streamWithMcp()` with `McpToolInvocation` for explicit tool calls.
The public `AiClient` uses Local MCP. An opt-in integration test covers
OpenAI Remote MCP.

## Error handling

| Error | When it occurs |
| --- | --- |
| `MissingAiApiKeyException` | The selected provider has no configured API key. The `provider` property identifies the provider. |
| `StructuredOutputException` | Model output or tool arguments failed JSON Schema validation. |
| `McpException` | The MCP protocol or tool call failed, or the model selected an unavailable tool. |
| `OpenAiResponsesException`, `DeepSeekResponsesException`, `ProviderResponseException` | The provider returned an error. These exceptions carry an HTTP status and, when available, a request ID and provider error code. |
| `IllegalArgumentException` | An invalid call parameter was supplied, such as an unknown MCP server ID. |

Network failures can propagate as Ktor exceptions. The calling coroutine
controls cancellation.

## Tests

Regular JVM tests use local test doubles and run without API keys or network
requests.

```sh
./gradlew jvmTest
```

The five-turn OpenAI test exercises `gpt-6.1-terra` and `gpt-6.2-sol`
with `reasoningEffort = LOW`. Each model makes two sequential
application-managed tool calls and returns a final answer in each mode
(`generate` and `stream`). Two follow-up questions use the complete history.
The last question has an empty tool list. Each scenario sends up to five
Responses API requests with `includeReasoning = true` and
`parallelToolCalls = false`. The last request omits both tool parameters.
It reads `OPENAI_API_KEY` from the project-root `.env`.

```sh
./gradlew :infrastructure:openAiSequentialToolsIntegrationTest
```

In a separate live check with `generate` and `reasoningEffort = HIGH`,
Terra and Sol each returned two nonempty reasoning items. OpenAI accepted
the next requests with those items unchanged in their original positions
(HTTP 200). For nonempty replay in `stream` on Terra and Sol, and in either
mode on other models that support replay, coverage comes from offline adapter tests.

For the live matrix, supply the keys from the provider table in the Git-ignored
`.env` file in the repository root.

```sh
# All models in the catalog
./scripts/test-provider-matrix.sh

# All applicable scenarios for one model
./scripts/test-provider-matrix.sh --tests '*[KIMI/kimi-k3]'

# One MCP scenario using a real MCP server
./scripts/test-provider-matrix.sh -PaiMcpUrl=https://mcp.example.com/mcp \
  --tests '*mcp*[KIMI/kimi-k3]'
```

The script requires Python 3. For each text model it checks a plain answer,
a schema-constrained answer, text streaming, one local MCP tool, and one
application-managed tool with a result. It also requests one 768 × 768 PNG
from BFL `flux-3-image-klein`. The report marks unsupported combinations
`не поддерживается` and missing keys `не проверено`. The matrix reads its keys from the project-root `.env`.

The default MCP server is simulated. AI provider calls are billed. Each
scenario limits provider requests, sets an output budget of 512 text tokens,
and requests the minimum supported reasoning effort where available. Sonar's
test requests disable hosted web search to bound costs. Use `-PaiProvider`
and `-PaiModel` to select catalog entries. The script exits with a nonzero
status if a check fails.

See the [live results for each catalog model](docs/api-reference.md#live-verification-in-0116)
and the [0.1.16 verification report](docs/upgrade-0.1.16.md).

You can also run individual integration tasks.

| Provider or scenario | Gradle task |
| --- | --- |
| OpenAI | `:infrastructure:openAiIntegrationTest` |
| BFL image generation | `:infrastructure:bflIntegrationTest` |
| OpenAI image analysis | `:infrastructure:openAiVisionIntegrationTest` |
| Other providers' image analysis | `:infrastructure:providerVisionIntegrationTest` |
| DeepSeek | `:infrastructure:deepSeekIntegrationTest` |
| xAI | `:infrastructure:xaiIntegrationTest` |
| Z.ai | `:infrastructure:zaiIntegrationTest` |
| Kimi | `:infrastructure:kimiIntegrationTest` |
| Perplexity | `:infrastructure:perplexityIntegrationTest` |
| MCP tool discovery | `:infrastructure:mcpToolsIntegrationTest` |
| OpenAI Remote MCP with Structured Output | `:infrastructure:openAiRemoteMcpIntegrationTest` |

For the two standalone MCP tests, set `AI_MCP_URL` and
`AI_MCP_SERVER_LABEL` in the project-root `.env`, or pass
`-PaiMcpUrl` and `-PaiMcpServerLabel` to Gradle. A Gradle property
overrides the corresponding file setting. If either value is missing,
the test reports which setting it needs and skips before making a request.
The OpenAI Remote MCP test expects the configured server to expose
`get_available_models`.

Use `-PaiModel` to select a model in an individual provider integration test.

```sh
./gradlew :infrastructure:kimiIntegrationTest -PaiModel=kimi-k3
```

## Development and publishing

- `:core` contains domain models and contracts. It has no Ktor or
  kotlinx.serialization dependencies.
- `:application` contains the tool execution loop and its policies. It depends
  on `:core` and is published as a transitive dependency of `kmp`.
- `:infrastructure` contains the public client, provider adapters, Ktor
  transport, MCP client, and local JSON Schema validation. It is published as
  `kmp`.

To verify all targets on Apple Silicon, use JDK 21, Android SDK 37, and Xcode.

```sh
./gradlew compileCommonMainKotlinMetadata compileKotlinJvm compileAndroidMain \
  compileKotlinIosArm64 compileKotlinIosSimulatorArm64
./gradlew jvmTest testAndroidHostTest iosSimulatorArm64Test
```

For local publishing, run `./gradlew publishToMavenLocal` and add
`mavenLocal()` to the consumer's repositories.

### Release to Maven Central

Verify a namespace that covers `in.hrup.aiclient` in the Sonatype Central
Portal. Choose the project's distribution license and configure its name and
URL before releasing. See the [namespace verification guide](https://central.sonatype.org/register/namespace/).

Set these GitHub repository secrets and variables.

| Setting | Location | Value |
| --- | --- | --- |
| `CENTRAL_USERNAME` | Actions secret | Central Portal user token username |
| `CENTRAL_PASSWORD` | Actions secret | Central Portal user token password |
| `CENTRAL_SIGNING_KEY` | Actions secret | ASCII-armored PGP private key for release signing |
| `CENTRAL_SIGNING_PASSWORD` | Actions secret | Passphrase for the signing key, if required |
| `CENTRAL_LICENSE_NAME` | Actions variable | Name of the project's distribution license |
| `CENTRAL_LICENSE_URL` | Actions variable | URL of the project's distribution license |

Publish the corresponding public signing key to a [supported keyserver](https://central.sonatype.org/publish/requirements/gpg/).
Set a new release version in `aiClientVersion` in `gradle.properties`, then
select **Actions → Publish aiClient to Maven Central → Run workflow**.
The workflow runs JVM tests, signs the Maven publications, and uploads one
bundle with `core`, `kmp`, and their JVM, Android, iOS arm64, and iOS
Simulator arm64 variants. It reports success when Central Portal reports
`PUBLISHED`. Use the published version in consumer projects once it appears
in Maven Central.

## License

aiClient is licensed under the [Apache License, Version 2.0](LICENSE).
