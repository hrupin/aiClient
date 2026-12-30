package `in`.hrup.aiclient

import `in`.hrup.aiclient.model.generation.AiResponse
import `in`.hrup.aiclient.model.generation.AiSearchSource
import kotlin.test.Test
import kotlin.test.assertEquals

class Response015BaselineTest {
    @Test
    fun defaultResponseStringIncludesTheOriginalHttpExchange() {
        val response = AiResponse(
            output = emptyList(),
            provider = "xai",
            model = "grok-4.7",
            request = """{"input":"hi"}""",
            response = """{"type":"reasoning","content":"fixture"}""",
            searchSources = listOf(AiSearchSource(1, "https://example.org")),
        )
        assertEquals(
            """AiResponse(output=[], usage=null, structuredOutput=null, provider=xai, model=grok-4.7, """ +
                """request={"input":"hi"}, response={"type":"reasoning","content":"fixture"}, """ +
                """searchSources=[AiSearchSource(id=1, url=https://example.org, title=null, snippet=null)])""",
            response.toString(),
        )
    }
}
