package com.parkjunuk.eartranslator

import android.app.Application

class EarApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }
}
