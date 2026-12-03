package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import com.fersaiyan.cyanbridge.agent.DirectGeminiPrefs
import java.net.URLEncoder

/**
 * Opens Gemini Live straight at Google with the user's own API key: no CyanBridge account, no
 * relay, no reservation. `setup` is left to [GeminiLiveProtocol], which builds the system prompt,
 * tools, Korean voice and context compression for a key-only session.
 *
 * The key travels as the documented `?key=` query parameter of the WebSocket upgrade (the
 * x-goog-api-key header is not used, because Google's BidiGenerateContent endpoint authenticates
 * WebSockets through the query parameter). Nothing logs the full URL.
 */
class DirectGeminiLiveTokenProvider(private val context: Context) : GeminiLiveTokenProvider {
    override suspend fun requestToken(language: String, imagePrompt: String, tools: List<String>): LiveTokenConfig {
        val key = DirectGeminiPrefs.apiKey(context)
        check(key.isNotBlank()) {
            "Gemini API 키가 설정되지 않았습니다. 설정 → 내 Gemini 키(직접 연결)에서 키를 입력해 주세요."
        }
        return LiveTokenConfig(
            token = "",
            model = DirectGeminiPrefs.model(context),
            websocketUrl = ENDPOINT + "?key=" + URLEncoder.encode(key, "UTF-8"),
            // A personal key does not expire; this is only the app's own session ceiling.
            expiresAtMs = System.currentTimeMillis() + 12 * 60 * 60 * 1000L,
            reservationId = "direct",
            authorizationHeader = null,
            apiKey = null,
            setupJson = null,
            economy = false,
            freeTier = false,
            languageCode = DirectGeminiPrefs.languageCode(context),
            voiceName = DirectGeminiPrefs.voiceName(context),
            systemPromptOverride = DirectGeminiPrefs.systemPrompt(context),
        )
    }

    companion object {
        /** The v1beta bidiGenerateContent WebSocket of the Generative Language API. */
        const val ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/" +
                "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    }
}
