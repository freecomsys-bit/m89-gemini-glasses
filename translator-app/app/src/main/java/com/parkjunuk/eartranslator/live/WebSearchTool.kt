package com.parkjunuk.eartranslator.live

import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * The `web_search` tool the AI 비서 asks for when it needs something that is true today.
 *
 * The Realtime session cannot search by itself, so the model calls this function; the app then asks
 * the OpenAI Responses API with the built-in `web_search_preview` tool, hands the answer back as
 * `function_call_output`, and the model speaks it. Before 1.0.3 there was no tool at all, so the
 * model answered "실시간 데이터베이스 접근 권한이 없어 알려줄 수 없다" to every weather, news,
 * exchange-rate or price question.
 *
 * The request body, the function definition and the answer parser are plain JSON so they can be
 * unit-tested without a network.
 */
object WebSearchTool {
    const val FUNCTION_NAME = "web_search"
    const val ENDPOINT = "https://api.openai.com/v1/responses"
    const val MODEL = "gpt-4o-mini"

    /** What the search is for when nothing readable came back from the model. */
    private const val EMPTY_ANSWER = "검색 결과를 받지 못했습니다."

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    /** The function the Realtime session declares so the model can ask for a search. */
    fun toolDefinition(): JSONObject = JSONObject()
        .put("type", "function")
        .put("name", FUNCTION_NAME)
        .put(
            "description",
            "Search the live web for current information: weather, date and time, news, " +
                "exchange rates, stock prices, prices, opening hours. Call this for anything " +
                "that changes with time instead of answering from memory.",
        )
        .put(
            "parameters",
            JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "query",
                        JSONObject()
                            .put("type", "string")
                            .put("description", "The search query, in the language of the answer."),
                    ),
                )
                .put("required", JSONArray().put("query")),
        )

    /** The query out of `{"query":"..."}`; an argument string without JSON is used as-is. */
    fun extractQuery(arguments: String): String {
        val trimmed = arguments.trim()
        if (trimmed.isEmpty()) return ""
        runCatching { JSONObject(trimmed) }.getOrNull()?.let { json ->
            val query = json.optString("query").trim()
            if (query.isNotBlank()) return query
        }
        return if (trimmed.startsWith("{")) "" else trimmed
    }

    /** The Responses API call that performs the search. */
    fun buildRequest(apiKey: String, query: String): Request {
        val body = JSONObject()
            .put("model", MODEL)
            .put("input", query.trim())
            .put(
                "tools",
                JSONArray().put(JSONObject().put("type", "web_search_preview")),
            )
            .put("tool_choice", "auto")
            .toString()
        return Request.Builder()
            .url(ENDPOINT)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
    }

    /** Runs the search; returns the answer text, or a short Korean failure note. */
    fun search(apiKey: String, query: String): String {
        if (apiKey.isBlank() || query.isBlank()) return EMPTY_ANSWER
        val request = runCatching { buildRequest(apiKey, query) }.getOrNull() ?: return EMPTY_ANSWER
        val response = runCatching { http.newCall(request).execute() }.getOrElse {
            return "검색에 실패했습니다: ${it.message}"
        }
        response.use { result ->
            val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
            if (!result.isSuccessful) {
                return "검색에 실패했습니다 (HTTP ${result.code})."
            }
            return parseAnswer(raw).ifBlank { EMPTY_ANSWER }
        }
    }

    /**
     * Reads the answer out of a Responses API reply: the `output_text` convenience field when it is
     * there, otherwise the `output_text` parts of the message items.
     */
    fun parseAnswer(raw: String): String {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        root.optString("output_text").trim().takeIf { it.isNotBlank() }?.let { return it }
        val output = root.optJSONArray("output") ?: return ""
        val builder = StringBuilder()
        for (index in 0 until output.length()) {
            val item = output.optJSONObject(index) ?: continue
            val content = item.optJSONArray("content") ?: continue
            for (partIndex in 0 until content.length()) {
                val part = content.optJSONObject(partIndex) ?: continue
                val type = part.optString("type")
                if (type == "output_text" || type == "text") {
                    val text = part.optString("text")
                    if (text.isNotBlank()) {
                        if (builder.isNotEmpty()) builder.append(' ')
                        builder.append(text.trim())
                    }
                }
            }
        }
        return builder.toString().trim()
    }
}
