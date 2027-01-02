package `in`.hrup.aiclient

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame

class AvailableModelsByProviderTest {
    private val key = "catalog-test-credential"

    private fun withClient(providers: Map<AiProviderId, AiProviderConfig>, check: (AiClient) -> Unit) {
        var requests = 0
        HttpClient(MockEngine {
            requests++
            error("Unexpected HTTP request during catalog lookup")
        }).use { http ->
            check(AiClient(http, AiClientConfig(providers = providers)))
        }
        assertEquals(0, requests)
    }

    @Test
    fun listsOnlyOpenAiRegardlessOfDefaultModelAndEndpoint() {
        val settings = AiProviderConfig(apiKey = key, defaultModel = "unlisted", endpoint = "https://example.invalid")
        withClient(mapOf(AiProviderId.OPENAI to settings)) { client ->
            val available = client.availableModelsByProvider
            val expected = AiCatalog.modelsByProvider.getValue(AiProviderId.OPENAI)
            assertEquals(listOf(AiProviderId.OPENAI), available.keys.toList())
            assertEquals(expected.toJson(), available.getValue(AiProviderId.OPENAI).toJson())
            assertFalse(key in available.toJson())
        }
    }

    @Test
    fun returnsProvidersInCatalogOrderWithTheOriginalModelObjects() {
        val selected = setOf(AiProviderId.OPENAI, AiProviderId.DEEPSEEK, AiProviderId.KIMI)
        val catalogOrder = AiCatalog.modelsByProvider.keys.filter { it in selected }
        val reversed = catalogOrder.reversed().associateWith { AiProviderConfig(apiKey = key) }
        withClient(reversed) { client ->
            val available = client.availableModelsByProvider
            assertEquals(catalogOrder, available.keys.toList())
            for (provider in catalogOrder) {
                val expected = AiCatalog.modelsByProvider.getValue(provider)
                val actual = available.getValue(provider)
                assertEquals(expected, actual)
                expected.forEachIndexed { index, model -> assertSame(model, actual[index]) }
            }
        }
    }

    @Test
    fun includesBflWithItsKey() {
        withClient(mapOf(AiProviderId.BFL to AiProviderConfig(apiKey = key))) { client ->
            val expected = AiCatalog.modelsByProvider.getValue(AiProviderId.BFL)
            assertEquals(mapOf(AiProviderId.BFL to expected), client.availableModelsByProvider)
        }
    }

    @Test
    fun omitsProvidersWithNullEmptyOrWhitespaceKeys() {
        val providers = mapOf(
            AiProviderId.OPENAI to AiProviderConfig(apiKey = null, defaultModel = "gpt-6.1-terra"),
            AiProviderId.XAI to AiProviderConfig(apiKey = ""),
            AiProviderId.BFL to AiProviderConfig(apiKey = " "),
            AiProviderId.KIMI to AiProviderConfig(apiKey = key),
        )
        withClient(providers) { client ->
            assertEquals(setOf(AiProviderId.KIMI), client.availableModelsByProvider.keys)
        }
    }

    @Test
    fun emptyConfigurationGivesAnEmptyJsonObject() {
        withClient(emptyMap()) { client ->
            assertEquals(emptyMap(), client.availableModelsByProvider)
            assertEquals("{}", client.availableModelsByProvider.toJson())
        }
    }

    @Test
    fun allProvidersGiveTheExactCatalogAndItsJson() {
        val providers = AiProviderId.entries.reversed().associateWith { AiProviderConfig(apiKey = key) }
        withClient(providers) { client ->
            val available = client.availableModelsByProvider
            assertEquals(AiCatalog.modelsByProvider, available)
            assertEquals(AiCatalog.modelsByProvider.toJson(), available.toJson())
            for ((provider, models) in AiCatalog.modelsByProvider) {
                assertEquals(models.toJson(), available.getValue(provider).toJson())
            }
        }
    }

    @Test
    fun deepSeekMatchesTheDocumentedJsonExactly() {
        withClient(mapOf(AiProviderId.DEEPSEEK to AiProviderConfig(apiKey = key))) { client ->
            val expected = """{"DEEPSEEK":[{"modelId":"deepseek-flash","provider":"DEEPSEEK","key":"deepseek:deepseek-flash"},{"modelId":"deepseek-v4-pro","provider":"DEEPSEEK","key":"deepseek:deepseek-v4-pro"}]}"""
            assertEquals(expected, client.availableModelsByProvider.toJson())
        }
    }

    @Test
    fun selectsAgentModelsFromConnectedProvidersUsingBothCapabilities() {
        val providers = listOf(AiProviderId.OPENAI, AiProviderId.ZAI, AiProviderId.PERPLEXITY, AiProviderId.BFL)
            .associateWith { AiProviderConfig(apiKey = key) }
        withClient(providers) { client ->
            val agentModels = client.availableModelsByProvider.values.flatten().filter { model ->
                val capabilities = client.capabilities(model.provider, model.modelId)
                capabilities.nativeToolCalling && capabilities.structuredOutput
            }
            val expected = AiCatalog.modelsByProvider.getValue(AiProviderId.OPENAI) +
                AiCatalog.modelsByProvider.getValue(AiProviderId.ZAI).filter { it.modelId != "glm-5v-turbo" }
            assertEquals(expected, agentModels)
        }
    }
}
