package com.parkjunuk.eartranslator.live

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.parkjunuk.eartranslator.MainActivity
import com.parkjunuk.eartranslator.R

/**
 * Keeps the interpreter alive while the screen is off.
 *
 * A live session holds a WebSocket and an open microphone; without a foreground service the system
 * would freeze the process as soon as the user pockets the phone — exactly when an interpreter is
 * needed. The service owns nothing itself: [InterpreterController] holds the session, and this only
 * gives the process foreground priority and shows a notification with a way back and a stop.
 */
class InterpreterService : Service() {
    companion object {
        private const val CHANNEL_ID = "interpreting"
        private const val NOTIFICATION_ID = 41
        private const val ACTION_STOP = "com.parkjunuk.eartranslator.STOP"

        fun start(context: Context) {
            runCatching {
                val intent = Intent(context, InterpreterService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, InterpreterService::class.java)) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            InterpreterController.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_interpreting),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "상대 말을 한국어로 통역하는 동안 표시됩니다."
                setShowBadge(false)
            }
            runCatching { manager?.createNotificationChannel(channel) }
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, InterpreterService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("실시간 통역 중")
            .setContentText("이어폰으로 한국어 통역을 듣고 있습니다.")
            .setSmallIcon(R.drawable.ic_stat_live)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "중지", stop).build())
            .build()
    }
}
