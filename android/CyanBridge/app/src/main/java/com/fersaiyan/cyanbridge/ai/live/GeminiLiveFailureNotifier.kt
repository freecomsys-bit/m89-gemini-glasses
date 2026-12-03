package com.fersaiyan.cyanbridge.ai.live

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.fersaiyan.cyanbridge.R

/**
 * Keeps a failed Live start visible after the session's own notification is removed: the same text
 * as the failure screen, as a high-priority notification that opens that screen when tapped.
 * The session notification disappears when the service stops, which is why a start that failed used
 * to leave nothing on the phone at all.
 */
internal object GeminiLiveFailureNotifier {
    private const val CHANNEL_ID = "gemini_live_failures"
    private const val NOTIFICATION_ID = 7045

    fun show(context: Context, report: GeminiLiveFailureReport) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Gemini Live 오류", NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "Gemini Live 세션을 시작하지 못했을 때의 오류 내용"
                        setShowBadge(true)
                    },
                )
            }
        }
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            GeminiLiveFailureActivity.intent(context, report),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = report.copyText.take(MAX_NOTIFICATION_CHARS)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Gemini Live 오류")
            .setContentText(report.short)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    fun clear(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { manager.cancel(NOTIFICATION_ID) }
    }

    private const val MAX_NOTIFICATION_CHARS = 1_200
}
