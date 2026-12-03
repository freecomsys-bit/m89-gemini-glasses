package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The vendor SDK exposes singleton BLE response/listener slots and a singleton P2P controller.
 * Only one workflow may control those resources at a time.
 */
enum class GlassesSession(val label: String) {
    MEDIA_SYNC("media sync"),
    LIVE_PREVIEW("live preview"),
    OTA("firmware update"),
    WIFI_ADB_DEBUG("Wi-Fi ADB debug"),
    META_CAMERA("Meta camera"),
}

class GlassesSessionLease internal constructor(
    val session: GlassesSession,
    internal val id: Long,
    internal val acquiredAt: TimeMark = TimeSource.Monotonic.markNow(),
)

/**
 * One-shot command permit. A command whose vendor reply never arrives would otherwise keep the
 * slot forever, so a permit acquired with a [ttlMs] gives the slot back by itself once it expires.
 */
class BackgroundGlassesCommandPermit internal constructor(
    internal val id: Long,
    val device: DeviceClass,
    internal val reason: String? = null,
    internal val acquiredAt: TimeMark = TimeSource.Monotonic.markNow(),
    internal val expiresAt: TimeMark? = null,
) {
    internal fun hasExpired(): Boolean = expiresAt?.let { it.elapsedNow() >= Duration.ZERO } == true
}

/**
 * Exclusive workflow leases and one-shot command permits for the glasses. There is no
 * preemption: a held lease or an outstanding one-shot permit refuses every other request, and
 * only the exact lease/permit object can release itself. A real Bluetooth disconnect clears
 * everything so a stale lease cannot outlive the link it protected.
 *
 * A one-shot permit may carry a lifetime ([tryAcquireBackgroundCommand] `ttlMs`): the SDK silently
 * drops a command sent while its own link is down, so without a lifetime one unanswered command
 * would block every later capture, media sync and live preview until the app restarts.
 */
object GlassesSessionCoordinator {
    private const val TAG = "GlassesSession"

    private val lock = SynchronizedObject()
    private var activeLease: GlassesSessionLease? = null
    private var nextSessionId = 0L
    private var nextBackgroundCommandId = 0L
    private val activeBackgroundCommands = mutableMapOf<Long, BackgroundGlassesCommandPermit>()

    fun tryAcquire(session: GlassesSession): Boolean {
        return synchronized(lock) {
            tryAcquireLease(session) != null
        }
    }

    fun tryAcquireLease(session: GlassesSession): GlassesSessionLease? {
        return synchronized(lock) {
            purgeExpiredCommandsLocked()
            if (activeLease != null || activeBackgroundCommands.isNotEmpty()) return null
            GlassesSessionLease(session, ++nextSessionId).also { activeLease = it }
        }
    }

    fun release(session: GlassesSession): Boolean {
        return synchronized(lock) {
            val lease = activeLease ?: return false
            if (lease.session != session) return false
            activeLease = null
            true
        }
    }

    fun release(lease: GlassesSessionLease): Boolean {
        return synchronized(lock) {
            if (activeLease !== lease) return false
            activeLease = null
            true
        }
    }

    fun currentSession(): GlassesSession? = synchronized(lock) { activeLease?.session }

    fun isOwnedBy(session: GlassesSession): Boolean = synchronized(lock) { activeLease?.session == session }

    fun isActive(lease: GlassesSessionLease): Boolean = synchronized(lock) { activeLease === lease }

    fun canRunBackgroundCommand(): Boolean = synchronized(lock) {
        purgeExpiredCommandsLocked()
        activeLease == null && activeBackgroundCommands.isEmpty()
    }

    /**
     * Atomically reserves the shared SDK response slot for a short one-shot command.
     * [ttlMs] bounds how long a command that never gets its vendor reply keeps the slot.
     */
    fun tryAcquireBackgroundCommand(
        device: DeviceClass = DeviceClass.HEY_CYAN,
        ttlMs: Long? = null,
        reason: String? = null,
    ): BackgroundGlassesCommandPermit? {
        return synchronized(lock) {
            purgeExpiredCommandsLocked()
            if (activeLease != null || activeBackgroundCommands.isNotEmpty()) return null
            val acquiredAt = TimeSource.Monotonic.markNow()
            val permit = BackgroundGlassesCommandPermit(
                id = ++nextBackgroundCommandId,
                device = device,
                reason = reason,
                acquiredAt = acquiredAt,
                expiresAt = ttlMs?.let { acquiredAt + it.coerceAtLeast(0L).milliseconds },
            )
            activeBackgroundCommands[permit.id] = permit
            permit
        }
    }

    fun releaseBackgroundCommand(permit: BackgroundGlassesCommandPermit) {
        synchronized(lock) {
            activeBackgroundCommands.remove(permit.id)
        }
    }

    fun isBackgroundCommandActive(permit: BackgroundGlassesCommandPermit): Boolean {
        return synchronized(lock) {
            purgeExpiredCommandsLocked()
            permit.id in activeBackgroundCommands
        }
    }

    /** A BLE reconnect discards any vendor callback slot that may have been left pending. */
    fun clearBackgroundCommands(device: DeviceClass? = null) {
        synchronized(lock) {
            if (device == null) {
                activeBackgroundCommands.clear()
            } else {
                val stale = activeBackgroundCommands.values.filter { it.device == device }.map { it.id }
                stale.forEach(activeBackgroundCommands::remove)
            }
        }
    }

    /** A real BLE disconnect invalidates every pending vendor response and P2P workflow. */
    fun clearForDisconnectedDevice(device: DeviceClass? = null) {
        synchronized(lock) {
            activeLease = null
            clearBackgroundCommands(device)
        }
    }

    /**
     * Who holds the glasses right now, with how long they have held it. Carried in the "busy"
     * failure text so a stuck slot names its owner instead of only saying that one exists.
     */
    fun describe(): String = synchronized(lock) {
        val lease = activeLease?.let { held ->
            "${held.session.label}#${held.id} held ${held.acquiredAt.elapsedNow().inWholeMilliseconds}ms"
        } ?: "none"
        val commands = activeBackgroundCommands.values.joinToString(",") { permit ->
            buildString {
                append(permit.device.name).append('#').append(permit.id)
                permit.reason?.let { append(" '").append(it).append('\'') }
                append(' ').append(permit.acquiredAt.elapsedNow().inWholeMilliseconds).append("ms")
                permit.expiresAt?.let { expiry ->
                    append(" ttl-left ").append(-expiry.elapsedNow().inWholeMilliseconds).append("ms")
                }
            }
        }.ifEmpty { "none" }
        "lease=$lease bg=[$commands]"
    }

    /** Drops one-shot permits whose lifetime ran out; caller holds [lock]. */
    private fun purgeExpiredCommandsLocked() {
        if (activeBackgroundCommands.isEmpty()) return
        val expired = activeBackgroundCommands.values.filter { it.hasExpired() }
        if (expired.isEmpty()) return
        expired.forEach { permit ->
            activeBackgroundCommands.remove(permit.id)
            PlatformLogger.w(
                TAG,
                "Released a one-shot glasses command permit that never got its reply: " +
                    "${permit.device} '${permit.reason ?: "command"}' held " +
                    "${permit.acquiredAt.elapsedNow().inWholeMilliseconds}ms",
            )
        }
    }
}
