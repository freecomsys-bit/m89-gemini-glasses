package com.parkjunuk.eartranslator.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The AI 비서's search tool. Before 1.0.3 no tool existed at all, so the model answered
 * "실시간 데이터베이스 접근 권한이 없어 알려줄 수 없다" to weather, news, exchange-rate and price
 * questions. These read the JSON the app sends and the reply it parses; nothing goes on the wire.
 */
class WebSearchToolTest {

    @Test
    fun theFunctionTellsTheModelWhenToCallIt() {
        val tool = WebSearchTool.toolDefinition()
        assertEquals("function", tool.getString("type"))
        assertEquals("web_search", tool.getString("name"))
        val description = tool.getString("description")
        assertTrue(description.contains("weather"))
        assertTrue(description.contains("news"))
        assertTrue(description.contains("exchange rates"))
        assertTrue(description.contains("stock prices"))
        val parameters = tool.getJSONObject("parameters")
        assertEquals("query", parameters.getJSONArray("required").getString(0))
    }

    @Test
    fun theQueryComesOutOfTheArgumentsJson() {
        assertEquals("서울 날씨", WebSearchTool.extractQuery("""{"query":"서울 날씨"}"""))
        assertEquals("도쿄 날씨", WebSearchTool.extractQuery("""{"query":"도쿄 날씨","lang":"ko"}"""))
        // A plain string is still usable rather than being dropped.
        assertEquals("서울 날씨", WebSearchTool.extractQuery("서울 날씨"))
        assertEquals("", WebSearchTool.extractQuery(""))
        assertEquals("", WebSearchTool.extractQuery("{}"))
    }

    @Test
    fun theSearchUsesTheResponsesApiWithTheBuiltInWebSearchTool() {
        val request = WebSearchTool.buildRequest("sk-test", "서울 날씨")
        assertEquals("api.openai.com", request.url.host)
        assertEquals("/v1/responses", request.url.encodedPath)
        assertEquals("Bearer sk-test", request.header("Authorization"))
        assertEquals("POST", request.method)

        val body = requestBodyText()
        assertEquals("gpt-4o-mini", body.getString("model"))
        assertEquals("서울 날씨", body.getString("input"))
        val tools = body.getJSONArray("tools")
        assertEquals(1, tools.length())
        assertEquals("web_search_preview", tools.getJSONObject(0).getString("type"))
    }

    @Test
    fun theAnswerIsReadFromTheConvenienceField() {
        val raw = """{"output_text":"맑음, 최고 7도입니다."}"""
        assertEquals("맑음, 최고 7도입니다.", WebSearchTool.parseAnswer(raw))
    }

    @Test
    fun theAnswerIsReadFromTheOutputItemsWhenThereIsNoConvenienceField() {
        val raw = """
            {"output":[
              {"type":"web_search_call"},
              {"type":"message","content":[
                 {"type":"output_text","text":"맑음,"},
                 {"type":"output_text","text":"최고 7도입니다."}
              ]}
            ]}
        """.trimIndent()
        assertEquals("맑음, 최고 7도입니다.", WebSearchTool.parseAnswer(raw))
    }

    @Test
    fun anEmptyOrBrokenReplyIsEmptyRatherThanAnException() {
        assertEquals("", WebSearchTool.parseAnswer("not json"))
        assertEquals("", WebSearchTool.parseAnswer("""{"output":[]}"""))
    }

    /** OkHttp stores a request body; the unit test reads it back to inspect the JSON. */
    private fun requestBodyText(): JSONObject {
        val request = WebSearchTool.buildRequest("sk-test", "서울 날씨")
        val body = request.body ?: error("request has no body")
        val buffer = okio.Buffer()
        body.writeTo(buffer)
        return JSONObject(buffer.readUtf8())
    }

    @Test
    fun theToolIsNamedOnceSoTheSessionAndTheHandlerCannotDriftApart() {
        assertNotNull(WebSearchTool.FUNCTION_NAME)
        assertEquals(
            WebSearchTool.FUNCTION_NAME,
            OpenAiInterpreterProtocol.assistantTools().getJSONObject(0).getString("name"),
        )
    }
}
