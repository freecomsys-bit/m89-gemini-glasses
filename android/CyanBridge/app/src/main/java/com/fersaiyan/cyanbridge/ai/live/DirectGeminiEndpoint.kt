package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import com.fersaiyan.cyanbridge.agent.DirectGeminiPrefs

/**
 * Single entry point for "is a personal Gemini key configured?". Returning a provider here makes
 * Live bypass the relay everywhere (glasses question, wake word and the Live screen), in release
 * builds too.
 */
object DirectGeminiEndpoint {
    fun tokenProvider(context: Context): GeminiLiveTokenProvider? =
        if (DirectGeminiPrefs.isConfigured(context)) DirectGeminiLiveTokenProvider(context) else null
}
