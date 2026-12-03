package com.fersaiyan.cyanbridge.ui.main

import android.util.Log
import android.widget.Toast
import android.content.Context
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.glasses.BackgroundGlassesCommandPermit
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.glasses.GlassesSessionLease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Main-screen access to [GlassesSessionCoordinator]: exclusive sessions and one-shot commands
 * that share the vendor SDK's BLE/P2P slots, with the user-facing messages for conflicts.
 */
internal class GlassesSessionGuard(
    /** For the conflict toasts. */
    private val context: Context,
    private val selectedProfile: () -> GlassesFamilyProfile,
    /** Must outlive the activity so timeout warnings still fire during teardown. */
    private val glassesTeardownScope: CoroutineScope,
) {
    fun acquireExclusiveGlassesSession(session: GlassesSession): GlassesSessionLease? {
        val lease = GlassesSessionCoordinator.tryAcquireLease(session)
        if (lease != null) {
            Log.i("GlassesSession", "Acquired ${session.label} session")
            return lease
        }

        val activeSession = GlassesSessionCoordinator.currentSession()
        if (activeSession == null) {
            Log.w("GlassesSession", "Could not acquire ${session.label} session; a one-shot glasses command is still active")
            Toast.makeText(
                context,
                "Waiting for the current glasses command to finish.",
                Toast.LENGTH_SHORT,
            ).show()
            return null
        }

        Log.w(
            "GlassesSession",
            "Cannot start ${session.label}; ${activeSession.label} still owns BLE/P2P",
        )
        Toast.makeText(
            context,
            "Stop ${activeSession.label} before starting ${session.label}.",
            Toast.LENGTH_LONG,
        ).show()
        return null
    }

    fun isGlassesCommandBlocked(source: String): Boolean {
        val activeSession = GlassesSessionCoordinator.currentSession() ?: return false
        if (activeSession == GlassesSession.META_CAMERA &&
            selectedProfile().voiceQueriesBypassCameraSession &&
            source == "voice-query command"
        ) {
            // Meta voice queries use Android's audio route and do not contend for the
            // HeyCyan SDK response slot owned by the DAT camera session.
            return false
        }
        Log.w(
            "GlassesSession",
            "Skipping $source; ${activeSession.label} owns the SDK BLE/P2P slots",
        )
        return true
    }

    fun acquireBackgroundGlassesCommand(source: String): BackgroundGlassesCommandPermit? {
        // A one-shot whose vendor reply never comes must not own the slot forever: the SDK drops a
        // command sent while its own link is down, so the reply can simply never arrive.
        val permit = GlassesSessionCoordinator.tryAcquireBackgroundCommand(
            ttlMs = ONE_SHOT_COMMAND_PERMIT_TTL_MS,
            reason = source,
        )
        if (permit == null) {
            Log.w("GlassesSession", "Skipping $source; the glasses are busy: ${GlassesSessionCoordinator.describe()}")
        }
        return permit
    }

    fun warnIfBackgroundGlassesCommandTimesOut(
        permit: BackgroundGlassesCommandPermit,
        timeoutMs: Long = ONE_SHOT_BLE_COMMAND_TIMEOUT_MS,
    ) {
        glassesTeardownScope.launch {
            delay(timeoutMs)
            if (GlassesSessionCoordinator.isBackgroundCommandActive(permit)) {
                Log.w(
                    "GlassesSession",
                    "Glasses command still waiting for its reply; its permit gives the slot back on its own " +
                        "after ${ONE_SHOT_COMMAND_PERMIT_TTL_MS}ms so a lost reply cannot wedge the glasses",
                )
            }
        }
    }

    companion object {
        const val ONE_SHOT_BLE_COMMAND_TIMEOUT_MS = 6_000L

        /**
         * How long a one-shot command permit may hold the SDK slot. Well above the 6 s warning, and
         * above the AI image question's 4 s photo wait plus its BLE thumbnail transfer.
         */
        const val ONE_SHOT_COMMAND_PERMIT_TTL_MS = 18_000L
    }
}
