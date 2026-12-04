package com.parkjunuk.dreampark.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.parkjunuk.dreampark.MainActivity
import com.parkjunuk.dreampark.data.DreamPrefs
import com.parkjunuk.dreampark.notify.Notifications

/**
 * Fires at Monday/Tuesday 10:00. It first re-arms next week's alarm, then wakes the phone with a
 * full-screen-intent notification and, where Android allows it, opens the app directly — the
 * WebView step needs a window, so an activity (not a silent service) is what actually runs the
 * application.
 */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AlarmScheduler.ACTION_RUN) return
        val prefs = DreamPrefs(context)
        prefs.logLine("10시 자동 실행 알람")
        if (!prefs.autoEnabled) {
            prefs.logLine("자동 실행이 꺼져 있어 건너뜁니다.")
            return
        }
        AlarmScheduler.schedule(context)
        Notifications.showRunPrompt(context)
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(MainActivity.EXTRA_AUTO_RUN, true)
            )
        }
    }
}
