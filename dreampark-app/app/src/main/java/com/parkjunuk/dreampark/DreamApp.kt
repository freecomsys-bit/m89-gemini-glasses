package com.parkjunuk.dreampark

import android.app.Application
import com.parkjunuk.dreampark.notify.Notifications

class DreamApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannels(this)
    }
}
