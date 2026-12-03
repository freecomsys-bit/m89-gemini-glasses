package com.parkjunuk.m89assistant

import android.app.Application
import android.util.Log
import com.parkjunuk.m89assistant.ble.GlassesManager
import com.parkjunuk.m89assistant.live.LiveController
import com.parkjunuk.m89assistant.prefs.AppPrefs

class M89App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Installed first, so even a failure below leaves a readable trace on the phone.
        CrashLog.install(this)
        // A corrupted preference file or a Keystore reset must never stop the app from opening:
        // each singleton is created here so the screen never pays for it, but a throw is only
        // logged. The screens retry through AppPrefs.get()/GlassesManager.get() themselves.
        runCatching { AppPrefs.get(this) }
            .onFailure { Log.w("M89App", "prefs init failed: ${it.message}") }
        runCatching { GlassesManager.get(this) }
            .onFailure { Log.w("M89App", "glasses init failed: ${it.message}") }
        runCatching { LiveController.init(this) }
            .onFailure { Log.w("M89App", "live init failed: ${it.message}") }
    }
}
