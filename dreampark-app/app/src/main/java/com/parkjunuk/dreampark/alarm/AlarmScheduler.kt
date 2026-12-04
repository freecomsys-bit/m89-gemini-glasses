package com.parkjunuk.dreampark.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.parkjunuk.dreampark.core.RunSchedule
import com.parkjunuk.dreampark.data.DreamPrefs
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The weekly alarm: Monday and Tuesday at 10:00. It uses an exact, idle-proof alarm so a phone
 * that has been asleep still wakes for it, and it re-arms itself for the following week from
 * [AlarmReceiver] before anything else happens, so a failed run never costs the next week.
 */
object AlarmScheduler {

    const val ACTION_RUN = "com.parkjunuk.dreampark.ACTION_RUN"
    private const val REQUEST_CODE = 42
    private val FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("M월 d일 (E) HH:mm", Locale.KOREAN)

    fun canExact(context: Context): Boolean {
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
    }

    fun schedule(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val at = RunSchedule.nextRunMillis(ZonedDateTime.now(RunSchedule.ZONE))
        val pi = pending(context)
        try {
            if (canExact(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                // Without the exact-alarm allowance Android batches the alarm; it still fires on the
                // run day, and the app asks for the allowance on its settings line.
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
            DreamPrefs(context).logLine("다음 자동 실행: ${describe(at)}")
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            DreamPrefs(context).logLine("정확한 알람 권한이 없어 일반 알람으로 예약했습니다.")
        }
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        am.cancel(pending(context))
    }

    fun nextRunText(now: ZonedDateTime = ZonedDateTime.now(RunSchedule.ZONE)): String =
        describe(RunSchedule.nextRun(now).toInstant().toEpochMilli())

    private fun describe(epochMillis: Long): String =
        ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(epochMillis), RunSchedule.ZONE).format(FORMAT)

    private fun pending(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE,
        Intent(context, AlarmReceiver::class.java).setAction(ACTION_RUN),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}
