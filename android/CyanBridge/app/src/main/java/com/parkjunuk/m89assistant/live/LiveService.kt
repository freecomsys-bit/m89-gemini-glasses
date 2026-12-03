package com.parkjunuk.m89assistant.live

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
import android.os.PowerManager
import android.util.Log
import com.parkjunuk.m89assistant.MainActivity
import com.parkjunuk.m89assistant.R

/**
 * Keeps the Live audio session alive while the screen is off.
 *
 * The session itself lives in [LiveController]; this service only owns the foreground state (mic
 * service type), the notification and a partial wake lock.
 */
class LiveService : Service() {
    companion object {
        private const val CHANNEL_ID = "m89_live"
        private const val NOTIFICATION_ID = 89
        const val ACTION_START = "com.parkjunuk.m89assistant.live.START"
        const val ACTION_STOP = "com.parkjunuk.m89assistant.live.STOP"

        fun start(context: Context) {
            // Android 12+ throws when a foreground service may not start; the screen reports the
            // failure instead of the process dying.
            runCatching {
                val intent = Intent(context, LiveService::class.java).setAction(ACTION_START)
                context.startForegroundService(intent)
            }.onFailure { Log.w("LiveService", "start failed: ${it.message}") }
        }

        fun stop(context: Context) {
            val intent = Intent(context, LiveService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching {
            when (intent?.action) {
                ACTION_STOP -> {
                    LiveController.endSession()
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                else -> {
                    startInForeground()
                    LiveController.init(applicationContext)
                    LiveController.beginSession()
                    acquireWakeLock()
                }
            }
        }.onFailure {
            Log.w("LiveService", "start command failed: ${it.message}")
            runCatching {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        LiveController.endSession()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startInForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, LiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("M89 비서")
            .setContentText(
                when (com.parkjunuk.m89assistant.prefs.AppPrefs.get(this).aiEngine) {
                    com.parkjunuk.m89assistant.prefs.AiEngine.OPENAI -> "OpenAI로 듣고 있어요"
                    com.parkjunuk.m89assistant.prefs.AiEngine.GEMINI -> "Gemini Live로 듣고 있어요"
                },
            )
            .setSmallIcon(R.drawable.ic_stat_live)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "종료", stop).build())
        return builder.build()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "M89 비서 실행 중", NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        manager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "M89Assistant:Live").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }
}
