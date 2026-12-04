package com.parkjunuk.dreampark.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.parkjunuk.dreampark.data.DreamPrefs

/** Android forgets every alarm across a reboot, so the weekly Monday/Tuesday alarms are re-armed. */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED
        ) return
        val prefs = DreamPrefs(context)
        if (prefs.autoEnabled) {
            AlarmScheduler.schedule(context)
            prefs.logLine("재부팅/시간 변경 후 자동 실행을 다시 예약했습니다.")
        }
    }
}
