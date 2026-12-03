package com.fersaiyan.cyanbridge.ai.live

import java.net.InetAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Dns

/**
 * A DNS lookup that cannot hang the Live handshake.
 *
 * OkHttp puts no timeout around `Dns.lookup`, and the Live socket is opened with `readTimeout(0)`
 * (required for a long-lived WebSocket), so a resolver that never answers leaves the connection
 * pending for ever — the notification stayed on "Connecting to Google" and nothing else happened.
 * This bounds the lookup and falls back to the system resolver, then to a failure the start
 * watchdog can report.
 */
internal class BoundedDns(
    private val delegate: Dns,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : Dns {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "gemini-live-dns").apply { isDaemon = true }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val future = executor.submit<List<InetAddress>> { delegate.lookup(hostname) }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            future.cancel(true)
            // The bound glasses network has no resolver for Google; the system one may still answer.
            runCatching { Dns.SYSTEM.lookup(hostname) }.getOrElse { emptyList() }
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000L
    }
}
