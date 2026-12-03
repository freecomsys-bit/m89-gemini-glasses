package com.parkjunuk.m89assistant

import android.app.Application
import com.parkjunuk.m89assistant.ble.GlassesManager
import com.parkjunuk.m89assistant.live.LiveController
import com.parkjunuk.m89assistant.prefs.AppPrefs

class M89App : Application() {
    override fun onCreate() {
        super.onCreate()
        AppPrefs.get(this)
        GlassesManager.get(this)
        LiveController.init(this)
    }
}
