package com.parkjunuk.dreampark.data

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Everything the app remembers between runs: the 드림파크CC login, the phone number the SMS goes
 * to, the schedule switch, and the last result. The login is typed by 박준욱 님 in the app and
 * stored only on this phone (private SharedPreferences); no account value lives in the code.
 */
class DreamPrefs(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var id: String
        get() = sp.getString(KEY_ID, "").orEmpty()
        set(value) = sp.edit().putString(KEY_ID, value.trim()).apply()

    var password: String
        get() = sp.getString(KEY_PASSWORD, "").orEmpty()
        set(value) = sp.edit().putString(KEY_PASSWORD, value).apply()

    /** 010-0000-0000 style, as typed. */
    var phone: String
        get() = sp.getString(KEY_PHONE, "").orEmpty()
        set(value) = sp.edit().putString(KEY_PHONE, value.trim()).apply()

    var autoEnabled: Boolean
        get() = sp.getBoolean(KEY_AUTO, false)
        set(value) = sp.edit().putBoolean(KEY_AUTO, value).apply()

    var lastPoints: Int
        get() = sp.getInt(KEY_POINTS, -1)
        set(value) = sp.edit().putInt(KEY_POINTS, value).apply()

    var lastResult: String
        get() = sp.getString(KEY_RESULT, "").orEmpty()
        set(value) = sp.edit().putString(KEY_RESULT, value).apply()

    var lastRunAt: String
        get() = sp.getString(KEY_RUN_AT, "").orEmpty()
        set(value) = sp.edit().putString(KEY_RUN_AT, value).apply()

    /** A code the SMS receiver caught while the automation was not running yet. */
    var incomingCode: String
        get() = sp.getString(KEY_CODE, "").orEmpty()
        set(value) = sp.edit().putString(KEY_CODE, value).apply()

    var log: String
        get() = sp.getString(KEY_LOG, "").orEmpty()
        private set(value) = sp.edit().putString(KEY_LOG, value).apply()

    fun logLine(message: String) {
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA).format(Date())
        val lines = (log.split('\n').filter { it.isNotBlank() } + "[$stamp] $message")
        log = lines.takeLast(MAX_LOG_LINES).joinToString("\n")
    }

    fun clearLog() {
        log = ""
    }

    fun hasLogin(): Boolean = id.isNotBlank() && password.isNotBlank()

    private companion object {
        const val NAME = "dreampark"
        const val KEY_ID = "id"
        const val KEY_PASSWORD = "password"
        const val KEY_PHONE = "phone"
        const val KEY_AUTO = "auto_enabled"
        const val KEY_POINTS = "last_points"
        const val KEY_RESULT = "last_result"
        const val KEY_RUN_AT = "last_run_at"
        const val KEY_CODE = "incoming_code"
        const val KEY_LOG = "log"
        const val MAX_LOG_LINES = 200
    }
}
