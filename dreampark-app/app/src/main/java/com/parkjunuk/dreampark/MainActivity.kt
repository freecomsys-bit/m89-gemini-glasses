package com.parkjunuk.dreampark

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.parkjunuk.dreampark.alarm.AlarmScheduler
import com.parkjunuk.dreampark.core.PhoneNumber
import com.parkjunuk.dreampark.data.DreamPrefs
import com.parkjunuk.dreampark.notify.Notifications
import com.parkjunuk.dreampark.ui.DreamTheme
import com.parkjunuk.dreampark.ui.MainScreen
import com.parkjunuk.dreampark.ui.UiState
import com.parkjunuk.dreampark.web.AutoEngine
import com.parkjunuk.dreampark.web.DreamSite
import com.parkjunuk.dreampark.web.RunMode

/**
 * The app's only screen. It also owns the WebView the automation runs in — the weekly 10:00 alarm
 * opens this activity with [EXTRA_AUTO_RUN] and the run starts here, because a WebView needs a
 * window on Android.
 */
class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_AUTO_RUN = "auto_run"
        private const val WAKE_TIMEOUT_MS = 15 * 60 * 1000L
    }

    private lateinit var prefs: DreamPrefs
    private lateinit var engine: AutoEngine
    private var webView: WebView? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var pendingAutoRun = false
    private var uiTick by mutableStateOf(0)
    private var smsPermissionAsked = false

    private val smsPermissions = arrayOf(
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.READ_SMS,
    )

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        uiTick++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        prefs = DreamPrefs(this)
        Notifications.ensureChannels(this)
        engine = AutoEngine(
            context = this,
            prefs = prefs,
            scope = lifecycleScope,
            onLog = { uiTick++ },
        )
        if (prefs.autoEnabled && AlarmScheduler.nextRunText().isNotEmpty()) {
            // Keep the alarm armed across app updates and reboots even if the boot receiver missed it.
            AlarmScheduler.schedule(this)
        }
        handleIntent(intent)

        setContent {
            DreamTheme {
                val running = engine.isRunning
                val state = remember(uiTick, running) { snapshot(running) }
                MainScreen(
                    state = state,
                    onSave = { id, password, phone ->
                        prefs.id = id
                        prefs.password = password
                        prefs.phone = PhoneNumber.dashed(phone)
                        prefs.logLine("계정 정보를 저장했습니다.")
                        uiTick++
                    },
                    onToggleAuto = { enabled -> toggleAuto(enabled) },
                    onRefreshPoints = { engine.start(RunMode.POINTS) },
                    onReserve = { engine.start(RunMode.RESERVE) },
                    onSubmitCode = { code -> engine.submitManualCode(code) },
                    onClearLog = { prefs.clearLog(); uiTick++ },
                    onPermissionSms = { askSmsPermissions() },
                    onBatterySettings = { openBatterySettings() },
                    onFullScreenSettings = { openFullScreenIntentSettings() },
                    onExactAlarmSettings = { openExactAlarmSettings() },
                    onOpenReservationPage = { webView?.loadUrl(DreamSite.HOME) },
                    webViewFactory = { context -> buildWebView(context) },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        releaseWakeLock()
        engine.detach()
        webView = null
        super.onDestroy()
    }

    // ── alarm / auto run ─────────────────────────────────────────────────────────────────────

    private fun handleIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTO_RUN, false) != true) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        acquireWakeLock()
        pendingAutoRun = true
        if (webView != null) startPendingAutoRun()
    }

    private fun startPendingAutoRun() {
        if (!pendingAutoRun) return
        pendingAutoRun = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val view = webView ?: return
        view.postDelayed({
            if (!engine.isRunning) engine.start(RunMode.RESERVE)
        }, 1500)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dreampark:autorun").apply {
            setReferenceCounted(false)
            acquire(WAKE_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    // ── WebView ──────────────────────────────────────────────────────────────────────────────

    private fun buildWebView(context: Context): WebView {
        val view = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadsImagesAutomatically = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.setSupportMultipleWindows(false)
            settings.userAgentString = settings.userAgentString + " DreamParkPoints/1.0.0"
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    engine.onPageFinished()
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    engine.onPageFinished()
                }
            }
            webChromeClient = object : WebChromeClient() {
                // The site talks to the user with alert()/confirm(); a dialog would freeze the run,
                // so it is answered and written to the log instead.
                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    if (!message.isNullOrBlank()) prefs.logLine("사이트 알림: $message")
                    result?.confirm()
                    return true
                }

                override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    if (!message.isNullOrBlank()) prefs.logLine("사이트 확인: $message")
                    result?.confirm()
                    return true
                }
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        webView = view
        engine.attach(view)
        if (prefs.hasLogin()) {
            view.loadUrl(DreamSite.HOME)
        } else {
            view.loadUrl(DreamSite.LOGIN)
        }
        if (pendingAutoRun) startPendingAutoRun()
        return view
    }

    // ── settings and permissions ─────────────────────────────────────────────────────────────

    private fun snapshot(running: Boolean): UiState = UiState(
        id = prefs.id,
        password = prefs.password,
        phone = prefs.phone,
        autoEnabled = prefs.autoEnabled,
        points = prefs.lastPoints,
        lastResult = prefs.lastResult,
        lastRunAt = prefs.lastRunAt,
        nextRun = AlarmScheduler.nextRunText(),
        log = prefs.log,
        running = running,
        exactAlarmOk = AlarmScheduler.canExact(this),
        notificationOk = Notifications.canPost(this),
    )

    private fun toggleAuto(enabled: Boolean) {
        prefs.autoEnabled = enabled
        if (enabled) {
            if (!Notifications.canPost(this)) requestNotificationPermission()
            if (!hasSmsPermission()) askSmsPermissions()
            AlarmScheduler.schedule(this)
            prefs.logLine("자동 실행을 켰습니다. ${AlarmScheduler.nextRunText()}")
        } else {
            AlarmScheduler.cancel(this)
            prefs.logLine("자동 실행을 껐습니다.")
        }
        uiTick++
    }

    private fun hasSmsPermission(): Boolean = smsPermissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun askSmsPermissions() {
        permissionLauncher.launch(smsPermissions)
        smsPermissionAsked = true
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    private fun openBatterySettings() {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (!startSafely(intent)) toast("배터리 설정 화면을 열 수 없습니다.")
    }

    private fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            toast("이 안드로이드 버전은 별도 설정이 필요 없습니다.")
            return
        }
        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName"))
        if (!startSafely(intent)) toast("정확한 알람 설정 화면을 열 수 없습니다.")
    }

    private fun openFullScreenIntentSettings() {
        if (Build.VERSION.SDK_INT < 34) {
            toast("이 안드로이드 버전은 전체화면 알림이 기본 허용입니다.")
            return
        }
        val intent = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName"))
        if (!startSafely(intent)) toast("전체화면 알림 설정 화면을 열 수 없습니다.")
    }

    private fun startSafely(intent: Intent): Boolean = runCatching {
        startActivity(intent)
        true
    }.getOrDefault(false)

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        prefs.logLine(text)
    }
}
