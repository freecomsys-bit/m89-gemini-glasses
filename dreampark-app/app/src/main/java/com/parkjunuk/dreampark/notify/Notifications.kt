package com.parkjunuk.dreampark.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.parkjunuk.dreampark.MainActivity
import com.parkjunuk.dreampark.R

/** One place for the app's Android notifications (schedule prompt, SMS wait, result). */
object Notifications {

    const val CHANNEL_RUN = "dreampark_run"
    const val CHANNEL_RESULT = "dreampark_result"
    private const val ID_RUN = 1001
    private const val ID_RESULT = 1002
    private const val ID_WAIT = 1003

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_RUN) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_RUN, "월·화 자동 실행", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "매주 월·화 10시에 드림파크CC 신청을 시작합니다."
                    setBypassDnd(false)
                }
            )
        }
        if (nm.getNotificationChannel(CHANNEL_RESULT) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_RESULT, "신청 결과", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "자동 신청의 결과와 현재 포인트를 알려 줍니다."
                }
            )
        }
    }

    fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /**
     * The 10:00 prompt. It is a full-screen-intent notification (category ALARM) so the phone wakes
     * and opens the app even when it is locked — which is what lets the WebView run unattended.
     */
    fun showRunPrompt(context: Context) {
        ensureChannels(context)
        if (!canPost(context)) return
        val full = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(MainActivity.EXTRA_AUTO_RUN, true)
        }
        val pi = PendingIntent.getActivity(context, 0, full, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(context, CHANNEL_RUN)
            .setSmallIcon(R.drawable.ic_stat_dreampark)
            .setContentTitle("⛳ 드림파크CC 자동 신청 시간")
            .setContentText("10시입니다. 앱을 열어 신청을 시작합니다.")
            .setCategory(Notification.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setFullScreenIntent(pi, true)
        context.getSystemService(NotificationManager::class.java)?.notify(ID_RUN, builder.build())
    }

    fun showWaiting(context: Context, text: String) {
        ensureChannels(context)
        if (!canPost(context)) return
        val builder = Notification.Builder(context, CHANNEL_RUN)
            .setSmallIcon(R.drawable.ic_stat_dreampark)
            .setContentTitle("인증번호 문자 대기 중")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openApp(context))
        context.getSystemService(NotificationManager::class.java)?.notify(ID_WAIT, builder.build())
    }

    fun clearWaiting(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ID_WAIT)
    }

    fun showResult(context: Context, title: String, text: String) {
        ensureChannels(context)
        if (!canPost(context)) return
        val builder = Notification.Builder(context, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_stat_dreampark)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp(context))
        context.getSystemService(NotificationManager::class.java)?.notify(ID_RESULT, builder.build())
    }

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 1,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}
