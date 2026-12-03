package com.parkjunuk.m89assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.parkjunuk.m89assistant.ble.GlassesManager
import com.parkjunuk.m89assistant.ble.GlassesState
import com.parkjunuk.m89assistant.live.LiveController
import com.parkjunuk.m89assistant.live.TranslateController
import com.parkjunuk.m89assistant.prefs.AppPrefs
import com.parkjunuk.m89assistant.ui.CameraTab
import com.parkjunuk.m89assistant.ui.ChatTab
import com.parkjunuk.m89assistant.ui.M89Theme
import com.parkjunuk.m89assistant.ui.SettingsTab
import com.parkjunuk.m89assistant.ui.TranslateTab

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            M89Theme {
                AppRoot()
            }
        }
    }
}

private enum class Tab(val label: String, val emoji: String) {
    CHAT("AI 대화", "🎙️"),
    TRANSLATE("통역", "🗣️"),
    CAMERA("카메라", "📷"),
    SETTINGS("연결·설정", "⚙️"),
}

private fun requiredPermissions(): List<String> = buildList {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(Manifest.permission.BLUETOOTH_SCAN)
        add(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    add(Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}

private fun hasAllPermissions(context: Context): Boolean = requiredPermissions().all {
    ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
}

@Composable
private fun AppRoot() {
    val context = LocalContext.current
    val manager = remember { GlassesManager.get(context) }
    val prefs = remember { AppPrefs.get(context) }
    var permissionsOk by remember { mutableStateOf(hasAllPermissions(context)) }
    var tabName by rememberSaveable { mutableStateOf(Tab.CHAT.name) }
    val tab = runCatching { Tab.valueOf(tabName) }.getOrDefault(Tab.CHAT)
    var crashReport by remember { mutableStateOf<String?>(null) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionsOk = hasAllPermissions(context)
        if (permissionsOk) runCatching { manager.autoConnectIfPossible() }
    }

    // Read the last crash off the main thread: it is a small file, but the screen must not wait.
    LaunchedEffect(Unit) {
        runCatching { TranslateController.init(context) }
            .onFailure { Log.w("MainActivity", "translate init failed: ${it.message}") }
        crashReport = runCatching { CrashLog.last(context) }.getOrNull()
        if (!hasAllPermissions(context)) launcher.launch(requiredPermissions().toTypedArray())
    }
    LaunchedEffect(permissionsOk) {
        if (permissionsOk) runCatching { manager.autoConnectIfPossible() }
    }

    val glasses by manager.state.collectAsState()
    val live by LiveController.state.collectAsState()
    val translate by TranslateController.state.collectAsState()

    /** Tab changes go through here, so nothing a controller does can take the screen down. */
    fun selectTab(next: Tab) {
        if (next == tab) return
        runCatching {
            tabName = next.name
            if (next != Tab.TRANSLATE) TranslateController.stopEverything()
        }.onFailure { Log.w("MainActivity", "tab switch to ${next.name} failed: ${it.message}") }
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { item ->
                    NavigationBarItem(
                        selected = tab == item,
                        onClick = { selectTab(item) },
                        icon = { Text(item.emoji, fontSize = 18.sp) },
                        label = { Text(item.label, fontSize = 11.sp) },
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (!permissionsOk) {
                PermissionBanner { launcher.launch(requiredPermissions().toTypedArray()) }
            }
            Box(Modifier.fillMaxSize()) {
                when (tab) {
                    Tab.CHAT -> ChatTab(
                        glasses = glasses,
                        live = live,
                        onConnect = {
                            runCatching {
                                if (glasses.address == null) manager.startScan()
                                else manager.connect(glasses.address, glasses.deviceName)
                            }
                        },
                        onToggleLive = {
                            if (permissionsOk) runCatching { LiveController.toggle() }
                            else launcher.launch(requiredPermissions().toTypedArray())
                        },
                        onAskPhoto = { askPhoto(permissionsOk, glasses, manager) { launcher.launch(it) } },
                        onAnalyzePrecise = { analyzePhoto(permissionsOk, glasses, manager) { launcher.launch(it) } },
                        onRepeatAnalysis = { runCatching { LiveController.repeatAnalysis() } },
                        onDismissAnalysis = { runCatching { LiveController.dismissAnalysis() } },
                        onMode = { mode -> runCatching { LiveController.switchMode(mode) } },
                        onDismissError = { runCatching { LiveController.clearError() } },
                    )

                    Tab.TRANSLATE -> TranslateTab(
                        state = translate,
                        onTarget = { runCatching { TranslateController.setTarget(it) } },
                        onToggle = { direction ->
                            if (permissionsOk) runCatching { TranslateController.toggle(direction) }
                            else launcher.launch(requiredPermissions().toTypedArray())
                        },
                        onReplay = { runCatching { TranslateController.replay(it) } },
                        onClear = { runCatching { TranslateController.clearAll() } },
                        onDismissError = { runCatching { TranslateController.clearError() } },
                    )

                    Tab.CAMERA -> CameraTab(
                        glasses = glasses,
                        onConnect = {
                            runCatching {
                                if (glasses.address == null) manager.startScan()
                                else manager.connect(glasses.address, glasses.deviceName)
                            }
                        },
                        onTakePhoto = { runCatching { manager.takeManualPhoto() } },
                        onToggleRecording = { runCatching { manager.toggleVideoRecording() } },
                    )

                    Tab.SETTINGS -> SettingsTab(
                        glasses = glasses,
                        prefs = prefs,
                        hasPermissions = permissionsOk,
                        onRequestPermissions = { launcher.launch(requiredPermissions().toTypedArray()) },
                        onScan = { runCatching { manager.startScan() } },
                        onConnect = { address, name -> runCatching { manager.connect(address, name) } },
                        onDisconnect = { runCatching { manager.disconnect() } },
                        onPromptChanged = {},
                    )
                }
            }
        }
        crashReport?.let { report ->
            CrashDialog(
                report = report,
                onClose = {
                    runCatching { CrashLog.clear(context) }
                    crashReport = null
                },
            )
        }
    }
}

/** The report of the last crash, with the 복사 button the phone has no other way to give us. */
@Composable
private fun CrashDialog(report: String, onClose: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("앱이 한 번 종료되었습니다") },
        text = {
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                Text(
                    "아래 기록을 '복사'로 복사해 보내 주시면 원인을 바로 찾을 수 있습니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    report,
                    modifier = Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    CrashLog.copy(context, report)
                    Toast.makeText(context, "오류 기록을 복사했습니다", Toast.LENGTH_SHORT).show()
                },
            ) { Text("복사") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("닫기") } },
    )
}

private fun askPhoto(
    permissionsOk: Boolean,
    glasses: GlassesState,
    manager: GlassesManager,
    requestPermissions: (Array<String>) -> Unit,
) {
    runCatching {
        when {
            !permissionsOk -> requestPermissions(requiredPermissions().toTypedArray())
            glasses.connection != GlassesState.Connection.CONNECTED -> {
                LiveController.clearError()
                manager.startScan()
            }
            else -> LiveController.askPhoto()
        }
    }
}

private fun analyzePhoto(
    permissionsOk: Boolean,
    glasses: GlassesState,
    manager: GlassesManager,
    requestPermissions: (Array<String>) -> Unit,
) {
    runCatching {
        when {
            !permissionsOk -> requestPermissions(requiredPermissions().toTypedArray())
            glasses.connection != GlassesState.Connection.CONNECTED -> {
                LiveController.clearError()
                manager.startScan()
            }
            else -> LiveController.analyzePhoto()
        }
    }
}

@Composable
private fun PermissionBanner(onRequest: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("권한이 필요합니다", fontWeight = FontWeight.SemiBold)
            Text(
                "블루투스(안경 검색·연결), 마이크(대화·통역), 알림 권한을 허용해 주세요. " +
                    "마이크는 버튼을 누르거나 대화할 때만 켜집니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            TextButton(onClick = onRequest) { Text("권한 허용") }
        }
    }
}
