package com.parkjunuk.m89assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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
import androidx.compose.foundation.layout.padding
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

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionsOk = hasAllPermissions(context)
        if (permissionsOk) manager.autoConnectIfPossible()
    }

    LaunchedEffect(Unit) {
        TranslateController.init(context)
        if (!hasAllPermissions(context)) launcher.launch(requiredPermissions().toTypedArray())
    }
    LaunchedEffect(permissionsOk) {
        if (permissionsOk) manager.autoConnectIfPossible()
    }
    LaunchedEffect(tab) {
        if (tab != Tab.TRANSLATE) TranslateController.stopEverything()
    }

    val glasses by manager.state.collectAsState()
    val live by LiveController.state.collectAsState()
    val translate by TranslateController.state.collectAsState()

    Scaffold(
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { item ->
                    NavigationBarItem(
                        selected = tab == item,
                        onClick = { tabName = item.name },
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
                            if (glasses.address == null) manager.startScan()
                            else manager.connect(glasses.address, glasses.deviceName)
                        },
                        onToggleLive = {
                            if (permissionsOk) LiveController.toggle()
                            else launcher.launch(requiredPermissions().toTypedArray())
                        },
                        onAskPhoto = { askPhoto(permissionsOk, glasses, manager) { launcher.launch(it) } },
                        onAnalyzePrecise = { analyzePhoto(permissionsOk, glasses, manager) { launcher.launch(it) } },
                        onRepeatAnalysis = { LiveController.repeatAnalysis() },
                        onDismissAnalysis = { LiveController.dismissAnalysis() },
                        onMode = { mode -> LiveController.switchMode(mode) },
                        onDismissError = { LiveController.clearError() },
                    )

                    Tab.TRANSLATE -> TranslateTab(
                        state = translate,
                        onTarget = { TranslateController.setTarget(it) },
                        onToggle = { direction ->
                            if (permissionsOk) TranslateController.toggle(direction)
                            else launcher.launch(requiredPermissions().toTypedArray())
                        },
                        onReplay = { TranslateController.replay(it) },
                        onClear = { TranslateController.clearAll() },
                        onDismissError = { TranslateController.clearError() },
                    )

                    Tab.CAMERA -> CameraTab(
                        glasses = glasses,
                        onConnect = {
                            if (glasses.address == null) manager.startScan()
                            else manager.connect(glasses.address, glasses.deviceName)
                        },
                        onTakePhoto = { manager.takeManualPhoto() },
                        onToggleRecording = { manager.toggleVideoRecording() },
                    )

                    Tab.SETTINGS -> SettingsTab(
                        glasses = glasses,
                        prefs = prefs,
                        hasPermissions = permissionsOk,
                        onRequestPermissions = { launcher.launch(requiredPermissions().toTypedArray()) },
                        onScan = { manager.startScan() },
                        onConnect = { address, name -> manager.connect(address, name) },
                        onDisconnect = { manager.disconnect() },
                        onPromptChanged = {},
                    )
                }
            }
        }
    }
}

private fun askPhoto(
    permissionsOk: Boolean,
    glasses: GlassesState,
    manager: GlassesManager,
    requestPermissions: (Array<String>) -> Unit,
) {
    when {
        !permissionsOk -> requestPermissions(requiredPermissions().toTypedArray())
        glasses.connection != GlassesState.Connection.CONNECTED -> {
            LiveController.clearError()
            manager.startScan()
        }
        else -> LiveController.askPhoto()
    }
}

private fun analyzePhoto(
    permissionsOk: Boolean,
    glasses: GlassesState,
    manager: GlassesManager,
    requestPermissions: (Array<String>) -> Unit,
) {
    when {
        !permissionsOk -> requestPermissions(requiredPermissions().toTypedArray())
        glasses.connection != GlassesState.Connection.CONNECTED -> {
            LiveController.clearError()
            manager.startScan()
        }
        else -> LiveController.analyzePhoto()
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
