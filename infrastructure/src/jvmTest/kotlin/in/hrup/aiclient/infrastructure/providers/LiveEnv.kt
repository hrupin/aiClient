package `in`.hrup.aiclient.infrastructure.providers

import java.io.File
import org.junit.Assume.assumeTrue

internal fun readLiveEnv(): Map<String, String> =
    File(".env").takeIf { it.isFile }?.readLines().orEmpty()
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("#") && '=' in it }
        .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }

internal fun liveSetting(vararg values: String?): String? =
    values.firstNotNullOfOrNull { it?.trim()?.removeSurrounding("\"")?.removeSurrounding("'")?.takeIf(String::isNotBlank) }

internal class McpLiveSettings(val endpoint: String, val serverLabel: String)

internal fun loadMcpLiveSettings(): McpLiveSettings {
    val env = readLiveEnv()
    val endpoint = liveSetting(System.getProperty("aiMcpUrl"), env["AI_MCP_URL"])
    val label = liveSetting(System.getProperty("aiMcpServerLabel"), env["AI_MCP_SERVER_LABEL"])
    val missing = listOfNotNull(
        "-PaiMcpUrl or AI_MCP_URL".takeIf { endpoint == null },
        "-PaiMcpServerLabel or AI_MCP_SERVER_LABEL".takeIf { label == null },
    )
    if (missing.isNotEmpty()) {
        val message = "Skipping live MCP test. Missing settings: ${missing.joinToString()}. Set Gradle properties or use the project-root .env."
        println(message)
        assumeTrue(message, false)
    }
    return McpLiveSettings(checkNotNull(endpoint), checkNotNull(label))
}
