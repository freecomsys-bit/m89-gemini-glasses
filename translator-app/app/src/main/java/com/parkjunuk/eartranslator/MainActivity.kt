package com.parkjunuk.eartranslator

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.parkjunuk.eartranslator.live.InterpreterController
import com.parkjunuk.eartranslator.live.SmartPhoneCamera
import com.parkjunuk.eartranslator.prefs.EarPrefs
import com.parkjunuk.eartranslator.ui.EarTheme
import com.parkjunuk.eartranslator.ui.LensOverlay
import com.parkjunuk.eartranslator.ui.MainScreen
import com.parkjunuk.eartranslator.ui.PhotoPreviewOverlay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // An interpreter is watched continuously: the screen must not sleep in the middle of a
        // conversation, and the foreground service keeps the audio and socket alive.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 1.0.6 is a light-only design: the system bars stay transparent over the off-white page
        // with dark icons, whatever the phone's own dark-mode setting is.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT,
            ),
            navigationBarStyle = SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT,
            ),
        )
        setContent {
            EarTheme {
                AppRoot()
            }
        }
    }
}

private fun sessionPermissions(): List<String> = buildList {
    add(Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}

/**
 * Everything asked for on first launch. The camera is not part of [sessionPermissions]: a user who
 * refuses it can still translate and talk to the AI, and the photo card then offers its own
 * "권한 허용" button.
 */
private fun requestedPermissions(): List<String> = sessionPermissions() + Manifest.permission.CAMERA

private fun hasAllPermissions(context: Context): Boolean = sessionPermissions().all {
    ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
}

@Composable
private fun AppRoot() {
    val context = LocalContext.current
    val prefs = remember { EarPrefs.get(context) }
    var permissionsOk by remember { mutableStateOf(hasAllPermissions(context)) }
    var cameraOk by remember { mutableStateOf(SmartPhoneCamera.hasPermission(context)) }
    var crashReport by remember { mutableStateOf<String?>(null) }
    // A 📸/🔍 that is waiting for the camera permission the user just granted.
    var pendingPhoto by remember { mutableStateOf<InterpreterController.PhotoAction?>(null) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionsOk = hasAllPermissions(context)
        cameraOk = SmartPhoneCamera.hasPermission(context)
        // 1.0.13: the viewfinder needs a surface, so a 📸/🔍 pressed without the camera permission
        // opens the viewfinder itself as soon as the user grants it — no second tap.
        if (cameraOk) {
            val pending = pendingPhoto
            pendingPhoto = null
            when (pending) {
                InterpreterController.PhotoAction.ASK ->
                    runCatching { InterpreterController.openLens() }
                InterpreterController.PhotoAction.ANALYZE ->
                    runCatching { InterpreterController.analyzePhoto() }
                null -> Unit
            }
        }
    }

    LaunchedEffect(Unit) {
        runCatching { InterpreterController.init(context) }
            .onFailure { Log.w("MainActivity", "controller init failed: ${it.message}") }
        crashReport = runCatching { CrashLog.last(context) }.getOrNull()
        if (!hasAllPermissions(context) || !SmartPhoneCamera.hasPermission(context)) {
            launcher.launch(requestedPermissions().toTypedArray())
        }
    }

    val state by InterpreterController.state.collectAsState()

    // One full-window Box: the screen inside the Scaffold, and the viewfinder drawn last so it
    // covers everything — system bars included — while it is open.
    Box(Modifier.fillMaxSize()) {
        Scaffold { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                if (!permissionsOk) {
                    PermissionBanner { launcher.launch(sessionPermissions().toTypedArray()) }
                }
                Box(Modifier.fillMaxSize()) {
                    MainScreen(
                        state = state,
                        prefs = prefs,
                        onToggle = {
                            if (permissionsOk) {
                                runCatching { InterpreterController.toggle() }
                            } else {
                                launcher.launch(sessionPermissions().toTypedArray())
                            }
                        },
                        onListen = { runCatching { InterpreterController.setListen(it) } },
                        onPtt = {
                            if (permissionsOk) {
                                runCatching { InterpreterController.togglePtt() }
                            } else {
                                launcher.launch(sessionPermissions().toTypedArray())
                            }
                        },
                        onReplayPtt = { runCatching { InterpreterController.replayPtt() } },
                        // 1.0.18: a swipe (or a tap) moves to another page. Whatever camera the
                        // page being left had open is closed here first — the lens and the
                        // viewfinder are full-window overlays bound to this activity, so leaving
                        // the page must not leave either one running behind the next page.
                        onMode = { mode ->
                            runCatching { InterpreterController.closeLens() }
                            runCatching { InterpreterController.cancelPhotoPreview() }
                            runCatching { InterpreterController.setMode(mode) }
                        },
                        onAsk = { runCatching { InterpreterController.askText(it) } },
                        onMyTarget = { runCatching { InterpreterController.setMyTarget(it) } },
                        onLeftLanguage = { runCatching { InterpreterController.setLeftLanguage(it) } },
                        onRightLanguage = { runCatching { InterpreterController.setRightLanguage(it) } },
                        onPipeline = { runCatching { InterpreterController.setPipeline(it) } },
                        onSituation = { runCatching { InterpreterController.setSituation(it) } },
                        onDismissError = { runCatching { InterpreterController.clearError() } },
                        onSettingsSaved = { runCatching { InterpreterController.reloadSettings() } },
                        onAskPhoto = {
                            if (cameraOk) {
                                runCatching { InterpreterController.openLens() }
                            } else {
                                pendingPhoto = InterpreterController.PhotoAction.ASK
                                launcher.launch(arrayOf(Manifest.permission.CAMERA))
                            }
                        },
                        onAnalyzePhoto = {
                            if (cameraOk) {
                                runCatching { InterpreterController.analyzePhoto() }
                            } else {
                                pendingPhoto = InterpreterController.PhotoAction.ANALYZE
                                launcher.launch(arrayOf(Manifest.permission.CAMERA))
                            }
                        },
                        onRepeatAnalysis = { runCatching { InterpreterController.repeatAnalysis() } },
                        onDismissAnalysis = { runCatching { InterpreterController.dismissAnalysis() } },
                        onOneTouch = { runCatching { InterpreterController.setOneTouch(it) } },
                        cameraGranted = cameraOk,
                        onRequestCamera = { launcher.launch(arrayOf(Manifest.permission.CAMERA)) },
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

        // 1.0.17: 🔤 렌즈 모드 — the camera picture with the Korean translation drawn over the words.
        // Same window, same lifecycle rule as the viewfinder below: the overlay is composed over the
        // activity's own window, CameraX binds to that owner, and leaving the composition closes the
        // camera exactly once.
        if (state.lens) {
            LensOverlay(
                ready = state.lensReady,
                error = state.lensError,
                hasFlash = state.lensHasFlash,
                torchOn = state.lensTorch,
                paused = state.lensPaused,
                source = state.lensSource,
                engine = state.lensEngine,
                detected = state.lensDetected,
                showOriginal = state.lensShowOriginal,
                status = state.lensStatus,
                model = state.lensModel,
                notice = state.lensNotice,
                wifiOnly = state.lensWifiOnly,
                googleKeyPresent = state.lensGoogleKeyPresent,
                frame = state.lensFrame,
                shooting = state.lensShooting,
                token = state.lensToken,
                onAttach = { view, owner ->
                    if (cameraOk) {
                        runCatching { InterpreterController.attachLens(view, owner) }
                    }
                },
                onFocus = { x, y -> runCatching { InterpreterController.focusLens(x, y) } },
                onTorch = { runCatching { InterpreterController.toggleLensTorch() } },
                onPause = { runCatching { InterpreterController.toggleLensPause() } },
                onSource = { source -> runCatching { InterpreterController.setLensSource(source) } },
                onEngine = { kind -> runCatching { InterpreterController.setLensEngine(kind) } },
                onToggleText = { runCatching { InterpreterController.toggleLensText() } },
                onAskScene = { runCatching { InterpreterController.askLensScene() } },
                onClose = { runCatching { InterpreterController.closeLens() } },
                onRetry = { runCatching { InterpreterController.retryLens() } },
                onRetryModel = { runCatching { InterpreterController.retryLensModel() } },
                onWifiOnly = { value -> runCatching { InterpreterController.setLensWifiOnly(value) } },
                onSaveGoogleKey = { value -> runCatching { InterpreterController.saveGoogleTranslateKey(value) } },
                onRotate = { runCatching { InterpreterController.updateLensRotation() } },
            )
            DisposableEffect(Unit) {
                onDispose { runCatching { InterpreterController.closeLens() } }
            }
        }

        // 1.0.15: the viewfinder, over the activity's own window instead of a Dialog's. CameraX
        // binds the camera to the lifecycle owner this overlay hands it (the activity's), and the
        // overlay's BackHandler closes it like 취소. Nothing here can leave a bound camera behind:
        // the session is closed when the overlay leaves the composition.
        state.photoPreview?.let { action ->
            PhotoPreviewOverlay(
                action = action,
                oneTouch = state.oneTouch,
                ready = state.photoPreviewReady,
                shooting = state.photoPreviewShooting,
                error = state.photoPreviewError,
                hasFlash = state.photoPreviewHasFlash,
                torchOn = state.photoPreviewTorch,
                token = state.photoPreviewToken,
                onAttach = { view, owner ->
                    if (cameraOk) {
                        runCatching { InterpreterController.attachPhotoPreview(view, owner) }
                    }
                },
                onFocus = { x, y ->
                    runCatching { InterpreterController.focusPhotoPreview(x, y) }
                },
                onTorch = { runCatching { InterpreterController.togglePhotoTorch() } },
                onShoot = { runCatching { InterpreterController.shootPhotoPreview() } },
                onClose = { runCatching { InterpreterController.cancelPhotoPreview() } },
                onRetry = { runCatching { InterpreterController.retryPhotoPreview() } },
            )
            DisposableEffect(Unit) {
                onDispose { runCatching { InterpreterController.cancelPhotoPreview() } }
            }
        }
    }
}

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

@Composable
private fun PermissionBanner(onRequest: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text("권한이 필요합니다", fontWeight = FontWeight.SemiBold)
            Text(
                "마이크(상대 말 듣기), 블루투스 이어폰 상태, 알림 권한을 허용해 주세요. " +
                    "마이크는 통역 버튼을 누른 동안에만 켜집니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                fontSize = 12.sp,
            )
            TextButton(onClick = onRequest) { Text("권한 허용") }
        }
    }
}
