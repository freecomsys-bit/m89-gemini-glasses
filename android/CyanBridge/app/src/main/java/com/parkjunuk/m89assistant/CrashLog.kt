package com.parkjunuk.m89assistant

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Last-resort safety net for the phone.
 *
 * This app runs on one M89-S with a personal key and there is no adb cable to it, so a crash used
 * to leave nothing behind but "화면이 사라짐". Any uncaught exception is written to the app's
 * preferences and to `files/last_crash.txt` before the process dies; the next launch shows the
 * report with a 복사 button.
 */
object CrashLog {
    private const val TAG = "CrashLog"
    private const val PREFS = "m89_crash"
    private const val KEY_LAST = "last_crash"
    private const val KEY_COUNT = "crash_count"
    private const val FILE_NAME = "last_crash.txt"
    private const val MAX_CHARS = 16_000

    fun install(app: Application) {
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current is Handler) return
        Thread.setDefaultUncaughtExceptionHandler(Handler(app.applicationContext, current))
    }

    private class Handler(
        private val context: Context,
        private val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            save(context, thread, throwable)
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun save(context: Context, thread: Thread, throwable: Throwable) {
        runCatching {
            val report = buildString {
                append("M89 비서 ").append(versionName(context)).append(" · ")
                append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date()))
                append('\n')
                append("기기: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                append(" · Android ").append(Build.VERSION.RELEASE)
                append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
                append("스레드: ").append(thread.name).append("\n\n")
                append(Log.getStackTraceString(throwable))
            }.take(MAX_CHARS)
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_LAST, report)
                .putInt(KEY_COUNT, prefs.getInt(KEY_COUNT, 0) + 1)
                .commit()
            runCatching { File(context.filesDir, FILE_NAME).writeText(report) }
            Log.e(TAG, report)
        }
    }

    /** The last recorded crash, or null when the app has not crashed since it was dismissed. */
    fun last(context: Context): String? {
        val saved = runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LAST, null)
        }.getOrNull()
        if (!saved.isNullOrBlank()) return saved
        return runCatching { File(context.filesDir, FILE_NAME).takeIf { it.exists() }?.readText() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    fun clear(context: Context) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_LAST)
                .commit()
        }
        runCatching { File(context.filesDir, FILE_NAME).delete() }
    }

    fun copy(context: Context, text: String) {
        runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("M89 비서 오류 기록", text))
        }
    }

    private fun versionName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull().orEmpty()
}
