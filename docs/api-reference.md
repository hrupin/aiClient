# aiClient API reference

For installation, dependency injection, and runnable examples, see the
[README](../README.md). This reference describes the current Kotlin API and
the behavior of its provider and MCP adapters.

## Contents

- [Client and configuration](#client-and-configuration) and [model catalog](#model-catalog)
- [Generation](#generation), [reasoning effort](#reasoning-effort), and [conversation input](#conversation-input)
- [Application-managed tools](#application-managed-tools), [response storage](#response-storage), and [model capabilities](#model-capabilities)
- [Output and events](#output-and-events) and [provider exchange capture](#provider-exchange-capture)
- [Structured Output](#structured-output), [Local MCP](#local-mcp), and [image generation](#image-generation)
- [Errors and diagnostics](#errors-and-diagnostics) and [upgrading from 0.1.15](#upgrading-from-0115)

## Client and configuration

| Type | Contract |
| --- | --- |
| `AiClient(httpClient, config)` | Public entry point for text generation and Local MCP. The application owns and closes the supplied Ktor `HttpClient`. |
| `AiClientConfig` | Holds the default provider, provider settings keyed by `AiProviderId`, and MCP connection settings keyed by application-defined server IDs. |
| `AiProviderConfig` | Holds the API key, optional default model, endpoint, output token budget, default reasoning effort, and optional response storage setting. |
| `McpServerConfig` | Holds the endpoint and connection headers for one MCP server. |
| `AiProviderId` | Identifies OpenAI, DeepSeek, xAI, Z.ai, Kimi, Perplexity, or BFL. Its `apiKeySetting` property gives the key setting name used in diagnostics. |
| `AiCatalog` | Exposes the bundled catalog as `modelsByProvider`, a `Map<AiProviderId, List<AiCatalogModel>>`. Each entry has a `modelId`, a `provider`, and a `key`. |

These types are in the `in.hrup.aiclient` package. Kotlin imports escape the
first segment as `` `in` ``.

The application injects keys. Creating an `AiClient` does not require keys
for every provider. A missing or blank key fails when the selected provider
is used, before the provider or a configured MCP server receives a request.

The optional [HTTP client factory](../infrastructure/src/commonMain/kotlin/in/hrup/aiclient/infrastructure/http/HttpClientFactory.kt)
uses platform Ktor engines, disables redirects, and sets connection and socket
timeouts of 10 and 60 seconds. Pass a Ktor client from the application's DI
container when it already owns transport configuration.

### Model catalog

`AiCatalog.modelsByProvider` contains the bundled models grouped by
`AiProviderId`. The catalog is available without creating an `AiClient`,
supplying API keys, or making network requests. Access to a listed model
depends on the provider and your account.

`AiClient.availableModelsByProvider: Map<AiProviderId, List<AiCatalogModel>>`
contains each provider whose `AiClientConfig.providers` entry has a nonblank
`apiKey`. An absent entry, a null key, an empty key or a whitespace-only key
omits that provider from the map. BFL follows the same rule. The result uses
the catalog's provider order and each provider's original list of model
objects. A configured `defaultModel` or `endpoint` does not change this list.
The lookup is local. The presence of a key gives no guarantee of account
access to individual models.

Use the same injected client for both the configured catalog and the
capability lookup. Here an agent requests JSON for the models that support
native function calls and structured output. This excludes `perplexity/sonar`
and all BFL image models.

```kotlin
import `in`.hrup.aiclient.AiClient
import `in`.hrup.aiclient.toJson

fun agentModelsJson(ai: AiClient): String {
    val models = ai.availableModelsByProvider.values.flatten().filter { model ->
        val caps = ai.capabilities(model.provider, model.modelId)
        caps.nativeToolCalling && caps.structuredOutput
    }
    return models.toJson()
}
```

The existing map and list `toJson()` extensions preserve the catalog format.
With only DeepSeek configured, `ai.availableModelsByProvider.toJson()` returns

```json
{"DEEPSEEK":[{"modelId":"deepseek-flash","provider":"DEEPSEEK","key":"deepseek:deepseek-flash"},{"modelId":"deepseek-v4-pro","provider":"DEEPSEEK","key":"deepseek:deepseek-v4-pro"}]}
```

With no nonblank keys it returns

```json
{}
```

Each `AiCatalogModel` carries both the `provider` and `modelId`, so the
selected entry has everything needed to specify the provider and model.

```kotlin
import `in`.hrup.aiclient.AiCatalog
import `in`.hrup.aiclient.AiProviderId

val modelsByProvider = AiCatalog.modelsByProvider
val selected = modelsByProvider.getValue(AiProviderId.DEEPSEEK).first()

val response = ai.generate(
    prompt = "Explain Kotlin Flow in one sentence.",
    provider = selected.provider,
    model = selected.modelId,
)
```

For a model from the `AiProviderId.BFL` group, pass its `modelId` to
`ai.generateImage(prompt = prompt, model = selected.modelId)`.

Each model's `key` is in `provider:modelId` format, such as
`openai:gpt-6-luna`. The provider name in the key is lowercase.
Use `AiCatalog.getModel(key)` to resolve a stored selection. The argument
must exactly match an `AiCatalogModel.key`, including the lowercase
provider name and the model ID's original casing. The method returns
`AiCatalogModel?`, with `null` when no key matches.

`AiCatalog.getDefaultModel(provider)` returns the built-in default as an
`AiCatalogModel`. For example, `AiCatalog.getDefaultModel(AiProviderId.OPENAI)`
returns the entry with key `openai:gpt-6-luna`. This lookup uses the
provider's built-in default. A configured `AiProviderConfig.defaultModel`
takes precedence for generation calls that omit the `model` argument.

Import `` `in`.hrup.aiclient.toJson `` to encode catalog results as JSON strings.
Every model object includes `modelId`, `provider`, and `key`.

| Call | JSON shape |
| --- | --- |
| `AiCatalog.modelsByProvider.toJson()` | Object keyed by `AiProviderId` names, with an array of models per provider. |
| `AiCatalog.modelsByProvider.getValue(AiProviderId.OPENAI).toJson()` | Array of model objects for OpenAI. |
| `AiCatalog.getModel("openai:gpt-6-luna").toJson()` | `{"modelId":"gpt-6-luna","provider":"OPENAI","key":"openai:gpt-6-luna"}`. An unresolved key is encoded as the JSON literal `null`. |

## Generation

| Call | Result | When work starts |
| --- | --- | --- |
| `generate(prompt, provider, model, responseFormat, mcpTools)` | `AiResponse` | On the suspend call |
| `generate(request, provider, mcpTools)` | `AiResponse` | On the suspend call |
| `stream(prompt, provider, model, responseFormat, mcpTools)` | `Flow<AiStreamEvent>` | On collection |
| `stream(request, provider, mcpTools)` | `Flow<AiStreamEvent>` | On collection |

All four overloads use the configured default provider when `provider` is
omitted. Prompt overloads build a single `USER` message and resolve the model
from the explicit model ID, the configured provider default, or the built-in
provider default, in that order. Request overloads take the model, input, and
response format from `AiRequest`.

Each collection starts a new request. If MCP tools are selected for that
request, collecting again can cause a tool to run again. Cancel the collecting
coroutine when the caller no longer needs the result.

### Reasoning effort

Set `AiProviderConfig.reasoningEffort` to a `ReasoningEffort` level for OpenAI,
DeepSeek, xAI, Z.ai, or Kimi. A non-null `AiRequest.reasoningEffort` takes
precedence. The resolved setting applies to ordinary generation, streaming,
and each model request in a Local MCP conversation. If both fields are null,
the provider uses its default. aiClient rejects levels it cannot validate
for the selected model before sending the request.

`reasoningEffort` controls how much effort the model spends on a turn.
`AiRequest.includeReasoning` controls whether aiClient exposes available
continuation data in the output and replays it on the next turn. The two
options are independent. Requesting more effort does not guarantee that
the provider will return a reasoning item.

### Conversation input

`AiRequest.input` is an ordered list of conversation items. Provider adapters
accept text in `AiMessage` items. Use `SYSTEM` for durable
instructions, `USER` for user turns, and `ASSISTANT` for previous assistant
turns. `DEVELOPER` is adapter- and model-dependent. The built-in chat request
mapping for Kimi, Z.ai, xAI, and Perplexity rejects that role, as does
DeepSeek when using `deepseek-v4-pro`.

The application stores conversation history and supplies it on each turn.
Append the complete output from each model turn once. For a streamed turn,
use `Completed.response.output` to update the history.

Image input support varies by model. The adapters accept
`AiContentPart.Image` alongside text for image-capable models. Use
`AiImageSource.Url` for a publicly reachable image on endpoints that accept
URLs, or `AiImageSource.Base64` for raw Base64 and a media type. For Kimi,
aiClient downloads URL inputs and sends the image inline as Base64. The
download accepts supported image media types up to 32 MiB per image.
DeepSeek images require `deepseek-flash` and are accepted in
user, system, and developer messages. For models and sources covered by
the tests, see the [image analysis examples](../README.md#image-analysis).
The image input works for buffered and streamed responses, with or without
JSON Schema.

### Application-managed tools

`AiRequest.tools` holds the functions the application can execute. Each
`AiToolCall` in the returned output carries an ID, name and arguments. Append
the entire output list, execute each requested function once and append its
`AiToolResult` with the original ID. Repeat until the model returns a final
answer. For a stream, commit history from the terminal `Completed` event.
With a supported `responseFormat`, intermediate tool turns can have a null
`structuredOutput`. The adapter validates the final object after the tool calls.

With application-managed tools, the caller (for example an ADK agent)
owns the history and executes the functions. Keep the original order of
messages, reasoning items, and calls. If a turn requests several calls,
append one result for each call ID before the next request. The library
executes the selected tools itself in a [Local MCP](#local-mcp) conversation.
[Complete tool loop in the README](../README.md#application-managed-tools)

| Request option | Default | When set |
| --- | --- | --- |
| `includeReasoning: Boolean` | `false` | Set to `true` on each turn to retain and replay available opaque continuation items. All six text adapters accept it, with or without tools, in `generate` and `stream`. A message or tool call is valid without reasoning. A response containing only reasoning is an error. |
| `parallelToolCalls: Boolean?` | `null` | On catalog OpenAI and xAI models, `false` asks for at most one tool call per turn and `true` permits multiple. The adapter sends the flag only when the current request declares tools. An empty tool list omits it even if the history includes calls. Either explicit value on an unsupported provider/model raises `IllegalArgumentException` before sending. |

`AiReasoningItem` exposes the originating `provider` and `model`. Keep the
item as returned. The adapter filters it out if reasoning is disabled or
either identifier differs on a later turn.

| Adapter | Continuation sent on the next request |
| --- | --- |
| OpenAI, xAI, DeepSeek | The original reasoning object at its original position in `input`. OpenAI and xAI request encrypted reasoning content. |
| Kimi, Z.ai | `reasoning_content` on the originating assistant message. For a tool turn the adapter matches the original ordered call IDs. |
| Perplexity | A returned `thought_signature` on its matching function call. Standalone reasoning is omitted from input. Catalog Sonar has no application-managed functions. |

[OpenAI reasoning](https://developers.openai.com/api/docs/guides/reasoning) ·
[DeepSeek Responses](https://api-docs.deepseek.com/guides/responses_api/) ·
[Kimi thinking](https://platform.kimi.ai/docs/guide/use-thinking-models) ·
[Z.ai thinking](https://docs.z.ai/guides/capabilities/thinking-mode) ·
[Perplexity custom functions](https://docs.perplexity.ai/docs/agent-api/tools/custom-functions)

`AiResponse.content` contains assistant text. For a request with reasoning
enabled, `AiResponse.toString()` hides the raw HTTP bodies and opaque
items print only their provider and model. Direct reads of `request` and
`response` still return the captured exchange, which can contain reasoning.

### Response storage

`AiProviderConfig.store: Boolean? = null` controls the provider's response
storage option on OpenAI, xAI, and Perplexity. An explicit `true` or
`false` sends that value on buffered and streamed requests, including
tool turns. On DeepSeek, Kimi, Z.ai, or BFL, either value raises
`IllegalArgumentException` when the application uses that provider.

With `null`, ordinary text requests omit `store`. OpenAI, xAI, and
Perplexity send `store: false` on function-tool turns, including turns
with earlier calls or results in the input. An ordinary xAI request with
images also sends `store: false`. These are the 0.1.15 wire defaults.
The application still supplies its own conversation history. Provider
retention policies govern any data kept for processing, logging, or other
purposes, including when the application sets `store = false`.

### Model capabilities

`AiClient.capabilities(provider, model)` returns `AiToolCapabilities` from
the bundled catalog without a network request or an API key. Omitting the
provider uses `AiClientConfig.defaultProvider`. Omitting the model uses the
configured model for that provider, then its built-in default. An unknown,
nonblank model ID or a BFL model returns all false. A blank ID raises
`IllegalArgumentException`. The lookup does not change direct generation.

| Property | What the application can check |
| --- | --- |
| `nativeToolCalling` | The model can request application-managed functions. |
| `streamingToolCalling` | The adapter supports these calls in a stream. |
| `structuredOutput` | The adapter supports a final result validated against the requested schema. |
| `toolsWithStructuredOutput` | The adapter advertises tool calling together with structured output for this model. |
| `parallelToolCalls` | The caller can explicitly enable or disable parallel calls. A model may return several calls even when it lacks the explicit setting. |

Choose a fallback from the application's ordered list before starting a
turn with side effects. aiClient uses the requested model and never switches
it automatically. If a tool has already changed application state, keep its
result and reconcile the operation before resuming. Automatically starting
over on another model can execute the change twice. Reasoning items belong
to the original provider and model. [Model selection example](../README.md#choosing-a-fallback-model)

The table covers the bundled text models. **Tools** means application-managed
functions. **Stream** means streamed text. **Reasoning in history** describes
what the adapter can send back when a model returns it. **Live checks** names
the scenarios run for this release. The results for each model follow below.
Image input, response storage and reasoning replay are documented adapter
features. They have no corresponding property on `AiToolCapabilities`.

| Provider | Catalog model IDs | Tools | Structured output | Stream | `parallelToolCalls` | `store` | Reasoning in history | Image input | Live checks in 0.1.16 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| OpenAI | `gpt-6.1-terra`, `gpt-6.2-sol` | Yes | Yes | Yes | Yes | Yes | Original item | Yes | Text matrix, five-turn tools, nonempty replay in `generate` at HIGH |
| OpenAI | `gpt-6.2-astra`, `gpt-6-luna`, `gpt-5.4`, `gpt-5.4-mini` | Yes | Yes | Yes | Yes | Yes | Original item | Yes | Text matrix |
| DeepSeek | `deepseek-flash` | Yes | Yes | Yes | No | No | Original item | Yes | Text matrix |
| DeepSeek | `deepseek-v4-pro` | Yes | Yes | Yes | No | No | Original item | No | Text matrix |
| xAI | `grok-4.7`, `grok-4.6` | Yes | Yes | Yes | Yes | Yes | Original item | Yes | Text matrix |
| Z.ai | `glm-5.3-flash`, `glm-5.3-flashx` | Yes | Yes | Yes | No | No | Assistant field | Yes | Text matrix |
| Z.ai | `glm-5.3`, `glm-5.2`, `glm-5.1`, `glm-5`, `glm-4.7`, `glm-4.6` | Yes | Yes | Yes | No | No | Assistant field | No | Text matrix |
| Z.ai | `glm-5v-turbo` | Yes | No | Yes | No | No | Assistant field | Yes | Text matrix |
| Kimi | `kimi-k3.1-pro`, `kimi-k3.1-pro-highspeed`, `kimi-k3` | Yes | Yes | Yes | No | No | Assistant field | Yes | Text matrix |
| Perplexity | `perplexity/sonar` | No | Yes | Yes | No | Yes | No standalone replay | Unconfirmed | Text matrix |

“Original item” preserves the provider's reasoning object at its position
in the input. “Assistant field” restores `reasoning_content` on its
assistant message. Sonar can expose a returned reasoning item in output.
The Perplexity adapter replays only signatures attached to function calls.
Sonar has no application-managed functions in the catalog.

Image input refers to analysis of an image supplied in a message. Support
depends on the selected model even where the adapter can encode an image
for any model ID. The Perplexity adapter can encode an image, but its Agent
API attachment guide does not establish support for the catalog's Sonar ID.
[OpenAI models](https://developers.openai.com/api/docs/models) ·
[Grok 4.7](https://docs.grok.com/developers/models/grok-4.7) ·
[Grok 4.6](https://docs.grok.com/developers/models/grok-4.6) ·
[GLM-5.3](https://docs.z.ai/guides/llm/glm-5.3) ·
[GLM-5.3-Flash and FlashX](https://docs.z.ai/guides/vlm/glm-5.3-flash) ·
[Kimi models](https://platform.kimi.ai/docs/models) ·
[Perplexity image attachments](https://docs.perplexity.ai/docs/agent-api/image-attachments)

#### Live verification in 0.1.16

The text matrix ran each supported scenario once on December 30, 2026. The
MCP check used a local tool with a live model. The external tool check
verified the answer after the model received the tool result. “Unsupported”
marks a skipped combination. Image analysis, an explicit `store` value,
and replay of a nonempty reasoning item were outside the matrix assertions.
[Matrix results and failure details](upgrade-0.1.16.md#результаты-полной-матрицы)

| Provider | Model | Generate | Structured output | Stream | MCP | External tool |
| --- | --- | --- | --- | --- | --- | --- |
| OpenAI | `gpt-6.2-astra` | PASS | PASS | PASS | PASS | PASS |
| OpenAI | `gpt-6.2-sol` | PASS | PASS | PASS | PASS | PASS |
| OpenAI | `gpt-6.1-terra` | PASS | PASS | PASS | PASS | PASS |
| OpenAI | `gpt-6-luna` | PASS | PASS | PASS | PASS | PASS |
| OpenAI | `gpt-5.4` | PASS | PASS | PASS | PASS | PASS |
| OpenAI | `gpt-5.4-mini` | PASS | PASS | PASS | PASS | PASS |
| DeepSeek | `deepseek-flash` | PASS | PASS | PASS | PASS | PASS |
| DeepSeek | `deepseek-v4-pro` | PASS | PASS | PASS | PASS | PASS |
| xAI | `grok-4.7` | PASS | PASS | PASS | PASS | PASS |
| xAI | `grok-4.6` | PASS | PASS | PASS | PASS | PASS |
| Z.ai | `glm-5.3` | PASS | FAIL | PASS | PASS | PASS |
| Z.ai | `glm-5.3-flash` | PASS | PASS | PASS | PASS | PASS |
| Z.ai | `glm-5.3-flashx` | PASS | PASS | PASS | PASS | PASS |
| Z.ai | `glm-5.2` | PASS | PASS | PASS | PASS | PASS |
| Z.ai | `glm-5.1` | PASS | PASS | PASS | PASS | PASS |
| Z.ai | `glm-5` | PASS | FAIL | PASS | PASS | PASS |
| Z.ai | `glm-5v-turbo` | PASS | Unsupported | PASS | Unsupported | PASS |
| Z.ai | `glm-4.7` | PASS | PASS | PASS | PASS | PASS |
| Z.ai | `glm-4.6` | PASS | PASS | PASS | PASS | PASS |
| Kimi | `kimi-k3.1-pro` | PASS | PASS | PASS | PASS | PASS |
| Kimi | `kimi-k3.1-pro-highspeed` | PASS | PASS | PASS | PASS | PASS |
| Kimi | `kimi-k3` | PASS | PASS | PASS | PASS | PASS |
| Perplexity | `perplexity/sonar` | PASS | PASS | PASS | FAIL | Unsupported |

The five-turn OpenAI test passed with `reasoningEffort=LOW` in both
`generate` and `stream` on Terra and Sol. Each model made two dependent
tool calls and answered two follow-up questions. The last request had an
empty tool list. With `includeReasoning=true`, neither model returned a
reasoning item in this test. [Five-turn results](upgrade-0.1.16.md#результат-проверки-openai)

A separate live check used `generate`, `reasoningEffort=HIGH`,
`includeReasoning=true`, `parallelToolCalls=false`, `store=false` and a
4096-token output limit. Both `gpt-6.1-terra` and `gpt-6.2-sol` returned
two nonempty reasoning items each. The subsequent requests contained the
same items, with their values and positions preserved, and OpenAI accepted
them with HTTP 200. Nonempty replay in `stream` on Terra and Sol has
offline coverage only. For other catalog models that support replay,
coverage in both modes comes from offline adapter tests. Catalog Sonar has no standalone
replay, and BFL exposes image generation only.
[Nonempty replay results](upgrade-0.1.16.md#повторная-передача-непустого-reasoning-в-openai)

For Sonar the library provides hosted search and the JSON planner for local
MCP. For GLM-5V-Turbo use application-managed tools. Its automatic MCP
adapter retains the 0.1.15 strategy selection. Kimi and Z.ai can use JSON
object mode with local schema validation. See the provider request schemas.
[OpenAI](https://developers.openai.com/api/reference/resources/responses/methods/create) ·
[xAI](https://docs.grok.com/developers/rest-api-reference/inference/responses) ·
[Kimi](https://platform.kimi.ai/docs/api/chat) ·
[Z.ai](https://docs.z.ai/api-reference/llm/chat-completion) ·
[GLM-5V-Turbo](https://docs.z.ai/guides/vlm/glm-5v-turbo) ·
[Perplexity](https://docs.perplexity.ai/api-reference/agent-post)

#### BFL image models

BFL provides image generation through `generateImage`. Its optional reference
images guide the generated picture. The text capabilities above do not
apply. The live check downloaded one 768 × 768 PNG and verified its signature.
[Image generation API](#image-generation)

| Catalog model IDs | Reference images per request | Live checks in 0.1.16 |
| --- | ---: | --- |
| `flux-3-image-klein` | Up to 10 | Verified, text to image |
| `flux-3-image` | Up to 10 | Not tested |
| `flux-2-max`, `flux-2-pro`, `flux-2-flex`, `flux-2-pro-preview` | Up to 8 | Not tested |
| `flux-2-klein-9b`, `flux-2-klein-9b-preview` | Up to 4 | Not tested |

### Output and events

| Value | Meaning |
| --- | --- |
| `AiResponse.content` | Final assistant text, including the validated JSON text in Structured Output mode. |
| `AiResponse.request` | The JSON body sent to the provider for the final generation through `AiClient`. |
| `AiResponse.response` | The provider's response body. Streamed responses retain the SSE body received through completion. |
| `AiResponse.provider`, `AiResponse.model` | Provider ID and requested model ID for calls through `AiClient`. |
| `AiResponse.tokensSent`, `AiResponse.tokensReceived` | Reported input and output token counts across all provider turns. Missing counts default to zero here and remain null in `usage`. |
| `AiResponse.output` | Provider output mapped to conversation items. Text is in the `AiContentPart.Text` parts of assistant messages. |
| `AiResponse.usage` | Provider-reported counts when available. The usage object and its individual counters may be null. |
| `AiResponse.structuredOutput` | The validated JSON object as an `AiValue.Object` when a response format was requested. |
| `TextDelta` | An incremental text fragment. Output and content indices are zero based. |
| `OutputItemCompleted` | The mapped item at its output index. |
| `Completed` | The final response. A successful stream emits it once as the last event. |

A collection can emit text before a subsequent error. Wait for `Completed`
before treating a streamed structured result as valid.

For Z.ai, a stream that reaches `finish_reason = "length"` raises
`ZaiStreamLengthException` after reading the remaining usage and `[DONE]`
when available. The exception reports the model, requested token limit and
reasoning effort, and the one-based model request number for automatic MCP.
Read `partialText` and `partialToolCalls` for the received output. These fields
can contain incomplete JSON and are kept out of the exception message.

### Provider exchange capture

The capture fields are populated for successful calls through `AiClient`.
`request` contains the provider-specific JSON body, including fields such as
messages, model ID, schema configuration, and streaming options when sent.
`response` retains fields in the provider body even when the adapter does not
map them into `output` or `usage`. For streaming, it retains the received SSE
body through completion, including the event framing. Use `content` for the
assembled assistant result and `structuredOutput` for a typed JSON object.

For Local MCP, the final generation body includes the tool results when
tools ran. The capture fields contain the final provider exchange. Token
counters sum the usage reported for all provider turns in that generation,
including tool selection and any separate structured finalization. Inspect
`usage` to distinguish a reported zero from an absent counter.

An errored or cancelled stream has no successful `Completed` response to log
through this API. The capture retains the response body in memory, including
received SSE frames. Apply your application's retention and redaction rules
before persisting bodies that may contain prompt, completion, or tool data.

## Structured Output

Supply a `JsonResponseFormat` through either prompt overload or through
`AiRequest.responseFormat`. Use `parseJsonResponseFormat(name, definition)`
in the `in.hrup.aiclient.infrastructure.structured` package to construct it
from JSON Schema text. The response root must be a JSON object. Object
properties can contain nested objects, arrays, strings, numbers, booleans,
and nulls when the schema permits them.

OpenAI, DeepSeek, xAI, Perplexity, and `kimi-k3` receive a schema through the
provider API. Z.ai and the other Kimi models use JSON mode with the schema
in the model instructions. Provider restrictions may vary by model and
schema. aiClient validates successful structured responses locally in every
mode.

For `kimi-k3`, the adapter can unwrap an array containing exactly one
object and validates that object against the original schema. During SSE
streaming the adapter waits to emit the normalized object when it encounters
an array wrapper. Validation still rejects objects that violate the schema
and arrays that do not match the wrapper pattern.

`AiValue` is a Kotlin representation of JSON values. Object members are
available in `fields`, array elements in `values`, and JSON numbers in
`AiValue.Number.literal`, which preserves the numeric spelling without a
floating-point conversion. The structured value is available in the
returned `AiResponse` or in `Completed.response`.

## Local MCP

At the facade, `mcpTools` is a map of server IDs to tool-name sets. Each call
chooses its own tool exposure. Empty sets are ignored. When all sets are empty,
no MCP requests are made. An unknown server ID with a nonempty tool set
fails before discovery.

```kotlin
val tools = mapOf(
    "catalog" to setOf("get_available_models"),
    "support" to setOf("lookup_ticket"),
)
val response = ai.generate(
    prompt = "Look up the requested information.",
    mcpTools = tools,
)
```

Both server IDs must exist in `AiClientConfig.mcpServers`. Discovery fails if a
server omits a requested tool. Tools that share a name across servers receive
distinct model-visible aliases for the conversation. Each call is routed to
the original server and checked against its allowlist.

`AiClientConfig(mcpToolOptions = McpToolOptions(...))` configures strategy and
limits. The options are also accepted by the direct model-selected MCP
extensions. `McpToolOptions` and `McpToolStrategy` are available from the MCP
package.

| Strategy | Behavior |
| --- | --- |
| `AUTO` | Uses native calling when the adapter supports it for the model and generation mode. Otherwise uses Structured Output for tool selection. |
| `NATIVE_TOOL_CALLING` | Sends tools in the provider's function declarations. Each model turn can request a batch of calls or produce the final answer. |
| `ITERATIVE_JSON` | Requests the next batch using the library's Structured Output support. An empty batch starts final generation with the caller's response format. |

Every round receives the complete allowed catalog and previous tool results.
Calls in a batch run in model order after every call is validated. Dependent
calls use subsequent rounds. Providers that need separate structured
finalization get a final request with the caller's schema after tool use.

The defaults allow eight batches and 32 calls. The request timeout is 120
seconds per provider turn or MCP operation. The default tool response limit
is 256 KiB, including the MCP body. The default context budget is 2 MiB.
Reaching a limit or receiving `isError` fails the generation. A timed-out
tool call is attempted once. Successful models may explicitly request the
same tool again with a new call ID.

Streaming exposes final text and one terminal `Completed` event. Native
rounds that could request tools are buffered until the library can identify
the final answer. The final request in JSON mode or separate structured
finalization streams as it arrives. Each collection starts a new generation
and can execute tools. Cancellation cancels in-flight operations and any
server-assigned MCP session gets a bounded cleanup attempt.

### Direct MCP API

| Entry point | Behavior |
| --- | --- |
| `StreamableHttpMcpClient.listTools()` | Returns allowlisted definitions and follows pagination cursors. |
| `StreamableHttpMcpClient.callTool(name, arguments)` | Calls an allowlisted tool, returning the MCP result as an `AiValue.Object`. |
| `generateWithMcpTools()`, `streamWithMcpTools()` | Let the model choose from explicit `McpAvailableTool` definitions backed by MCP clients. |
| `generateWithMcp()`, `streamWithMcp()` | Execute explicit `McpToolInvocation` entries in supplied order before final generation. |

The Streamable HTTP implementation opens a session per operation. It
negotiates a protocol revision, sends `notifications/initialized`, accepts
JSON or SSE replies, and attempts to terminate server-assigned sessions.
The application owns the underlying HTTP client.

The public facade uses Local MCP. The opt-in OpenAI Remote MCP integration
test covers provider-managed MCP separately.

## Image generation

`AiClient.generateImage(prompt, model, outputFormat, width, height)` uses Black Forest Labs.
The overload with `images` accepts ordered
`AiImageSource.Url` or `AiImageSource.Base64` references for editing.
FLUX 3 receives the references in `images` and accepts up to ten.
FLUX.2 uses `input_image`, `input_image_2`, and subsequent fields, with
a limit of eight references or four for FLUX.2 Klein. Base64 data is sent
as a plain string. An empty list generates an image from the prompt.
Set `outputFormat` to `AiImageFormat.PNG` or `AiImageFormat.JPEG` for
generation or editing with FLUX 3 Image Klein and FLUX.2. An explicit format
with `flux-3-image` raises `IllegalArgumentException` before submission.
Omit the argument to use the provider default.

The client checks the `BFL_API_KEY` configuration before submitting a request. The
model argument overrides `AiProviderConfig.defaultModel`, which defaults to
`flux-3-image`. The endpoint setting is a base URL ending in `/v1`, with
the model ID appended by the adapter.

The call submits a job and polls the returned URL until BFL reports
`Ready`. The overall timeout is 120 seconds. Cancelling the coroutine stops
local polling. A provider HTTP error, terminal task error, or invalid API
response raises `BflImageException` with the HTTP status and response body.

### Image dimensions

Both overloads accept optional integer `width` and `height` in pixels for
generation and editing. Omit both to let BFL choose the dimensions. For
FLUX 3, supplying only one dimension raises `IllegalArgumentException`.

For FLUX 3 Image and FLUX 3 Image Klein, the client clamps each side to the
model's range and rounds to the nearest multiple of 16, rounding ties up.
If the area exceeds the limit, it scales both sides down proportionally
and rounds them down to multiples of 16. For FLUX 3 Image, it then shortens
the longer side if needed to meet the 8:1 aspect ratio limit. Read
`AiImageResponse.request` to see the dimensions sent to BFL.

| Model | Pixels per side | Output limits |
| --- | --- | --- |
| `flux-3-image` | 256–6256 | Up to 16,822,272 pixels, or 4,194,304 with references. The longer side can be at most 8 times the shorter side. [BFL size guide](https://docs.bfl.ml/guides/prompting_unified_technical.md#resolution), [API reference](https://docs.bfl.ml/api-reference/utility/generate-an-image-with-flux-3.md) |
| `flux-3-image-klein` | 64–6256 | Up to 16,822,272 pixels. [BFL Klein API reference](https://docs.bfl.ml/api-reference/utility/generate-an-image-with-flux-3-klein.md) |
| FLUX.2 | At least 64 | BFL advertises up to 4 MP output. The client checks the per-side minimum and forwards each supplied dimension as given. [BFL model overview](https://docs.bfl.ml/flux_2/flux2_overview.md), [OpenAPI schema](https://api.bfl.ai/openapi.json) |

| Request | Dimensions sent to BFL |
| --- | --- |
| `flux-3-image`, 1017 × 775 | 1024 × 768 |
| `flux-3-image-klein`, 7000 × 896 | 6256 × 896 |
| `flux-3-image-klein`, 512 × 32 | 512 × 64 |
| `flux-3-image`, 20 × 3000 | 256 × 2048 |
| `flux-3-image`, 4096 × 4096 with a reference image | 2048 × 2048 |

### Image response fields

| Field | Value |
| --- | --- |
| `provider`, `model` | Provider ID `bfl` and the requested FLUX model. |
| `requestId` | BFL task ID. |
| `imageUrl` | Temporary delivery URL for the generated or edited image. |
| `request` | The submission JSON, including any reference images, output format, and dimensions. |
| `response` | The original JSON body of the final polling response. |
| `costCredits` | Settled cost in BFL credits if reported, otherwise the price quoted at submission. Returns `null` if neither response includes a cost. |

The application downloads the result from `imageUrl` if it needs the bytes.

## Errors and diagnostics

| Symptom | Where to look |
| --- | --- |
| `MissingAiApiKeyException` | Inspect `provider` and its `apiKeySetting`. Supply the key through the application's configuration. |
| `StructuredOutputException` | Inspect `violations` for schema validation details. Invalid JSON or an incorrect root type can produce an empty list. In an MCP request this can also refer to tool selection or arguments. |
| `McpException` | Discovery, strategy selection, tool execution or an MCP limit failed. MCP error messages omit raw server payloads. |
| `BflImageException` | Inspect `httpStatus` and `responseBody` for BFL submission or polling failures. |
| Provider response exception | Inspect the HTTP status, request ID, and provider code when available. |
| Flow fails before `Completed` | Handle the error in the collecting coroutine. The generation has no successful final result. |

See the [test matrix instructions](../README.md#tests) for selecting one model
or running all catalog models. The default matrix uses a simulated MCP server
and live provider APIs. A test using a real MCP endpoint is selected with
`-PaiMcpUrl`.

## Upgrading from 0.1.15

Existing constructors and generation overloads remain available. With
`includeReasoning = false`, `parallelToolCalls = null`, and `store = null`,
existing calls keep their request JSON, output mapping, stream events,
errors, and `AiResponse.toString()` format. The new arguments are trailing
and optional. The capability lookup is opt-in.

`AiConversationItem` has a new subtype. When recompiling an exhaustive
Kotlin `when` over this sealed interface, add an `is AiReasoningItem`
branch. A display can skip that item. A history builder should append
the whole `response.output`, including the item in its original position.

One edge case matters when enabling the new mode. On OpenAI, an ordinary
request without tools or a schema could produce an empty `AiResponse` in
0.1.15 if the provider returned only reasoning. The default still has
that behavior. With `includeReasoning = true`, the same reply raises an
error in both `generate` and `stream`. [Compatibility results](upgrade-0.1.16.md#совместимость-с-0115)
