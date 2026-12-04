package com.parkjunuk.m89assistant.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.parkjunuk.m89assistant.BuildConfig
import com.parkjunuk.m89assistant.CrashLog
import com.parkjunuk.m89assistant.ble.GlassesState
import com.parkjunuk.m89assistant.live.LiveProbe
import com.parkjunuk.m89assistant.live.OpenAiApi
import com.parkjunuk.m89assistant.prefs.AiEngine
import com.parkjunuk.m89assistant.prefs.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Tab 4 — glasses connection, the AI engine choice and that engine's settings. */
@Composable
fun SettingsTab(
    glasses: GlassesState,
    prefs: AppPrefs,
    hasPermissions: Boolean,
    onRequestPermissions: () -> Unit,
    onScan: () -> Unit,
    onConnect: (String?, String?) -> Unit,
    onDisconnect: () -> Unit,
    onPromptChanged: () -> Unit,
) {
    var engine by remember { mutableStateOf(prefs.aiEngine) }

    // Gemini key and models.
    var keyDraft by remember { mutableStateOf("") }
    var keyTouched by remember { mutableStateOf(false) }
    var model by remember { mutableStateOf(prefs.model) }
    var voice by remember { mutableStateOf(prefs.voice) }
    var language by remember { mutableStateOf(prefs.language) }

    // OpenAI key and models.
    var openAiKeyDraft by remember { mutableStateOf("") }
    var openAiKeyTouched by remember { mutableStateOf(false) }
    var openAiLiveModel by remember { mutableStateOf(prefs.openAiLiveModel) }
    var openAiVisionModel by remember { mutableStateOf(prefs.openAiVisionModel) }
    var openAiVoice by remember { mutableStateOf(prefs.openAiVoice) }

    // Shared.
    var autoPhoto by remember { mutableStateOf(prefs.autoPhotoOnSpeech) }
    var customPrompt by remember { mutableStateOf(prefs.customPrompt) }
    var savedNote by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var keyResult by remember { mutableStateOf<String?>(null) }
    var keyResultOk by remember { mutableStateOf(false) }
    var openAiChecking by remember { mutableStateOf(false) }
    var openAiResult by remember { mutableStateOf<String?>(null) }
    var openAiResultOk by remember { mutableStateOf(false) }
    var crashReport by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Keys live behind Android Keystore: read them off the main thread so opening this tab never
    // blocks on (or dies with) the Keystore.
    LaunchedEffect(Unit) {
        runCatching { withContext(Dispatchers.IO) { prefs.apiKey } }
            .onSuccess { stored -> if (!keyTouched) keyDraft = stored }
        runCatching { withContext(Dispatchers.IO) { prefs.openAiApiKey } }
            .onSuccess { stored -> if (!openAiKeyTouched) openAiKeyDraft = stored }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ConnectionCard(glasses, hasPermissions, onRequestPermissions, onScan, onConnect, onDisconnect)

        // ── engine choice ──
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("AI 엔진", fontWeight = FontWeight.SemiBold)
                Text(
                    "실시간 대화·사진 분석·통역에 쓸 엔진입니다. 고른 엔진의 키와 모델만 아래에 나옵니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(AiEngine.GEMINI, AiEngine.OPENAI).forEach { candidate ->
                        if (candidate == engine) {
                            Button(onClick = { }, enabled = false) { Text(candidate.shortLabel, fontSize = 13.sp) }
                        } else {
                            OutlinedButton(onClick = {
                                engine = candidate
                                prefs.aiEngine = candidate
                                savedNote = null
                                keyResult = null
                                openAiResult = null
                            }) { Text(candidate.shortLabel, fontSize = 13.sp) }
                        }
                    }
                }
                Text(
                    engine.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        if (engine == AiEngine.GEMINI) {
            // ── Gemini key ──
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("내 Gemini API 키", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Google AI Studio에서 만든 개인 키를 넣으면 이 앱이 Google과 직접 연결합니다. " +
                            "키는 Android Keystore로 암호화해 이 기기에만 저장합니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = keyDraft,
                        onValueChange = { keyDraft = it; keyTouched = true; savedNote = null },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("API 키 (AIza…)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            prefs.apiKey = keyDraft
                            savedNote = if (prefs.hasKey()) "저장했습니다" else "키를 비웠습니다"
                            keyResult = null
                        }) { Text("저장") }
                        OutlinedButton(
                            onClick = {
                                prefs.apiKey = keyDraft
                                checking = true
                                keyResult = null
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        LiveProbe.run(
                                            apiKey = keyDraft,
                                            modelId = model,
                                            voiceName = voice,
                                            languageCode = language,
                                            systemPrompt = prefs.systemPromptBase,
                                        )
                                    }
                                    keyResult = result.message
                                    keyResultOk = result.ok
                                    checking = false
                                }
                            },
                            enabled = !checking,
                        ) {
                            if (checking) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text("키 확인")
                        }
                    }
                    savedNote?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    keyResult?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (keyResultOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            // ── Gemini Live model / voice / language ──
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("실시간 대화 모델", fontWeight = FontWeight.SemiBold)
                    AppPrefs.MODELS.forEach { candidate ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(
                                selected = model == candidate,
                                onClick = { model = candidate; prefs.model = candidate },
                            )
                            Text(
                                if (candidate == AppPrefs.DEFAULT_MODEL) "$candidate (기본)" else candidate,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text("목소리", fontWeight = FontWeight.SemiBold)
                    VoiceGrid(voices = AppPrefs.VOICES, selected = voice) { chosen ->
                        voice = chosen
                        prefs.voice = chosen
                    }
                    LanguageRow(language) { code -> language = code; prefs.language = code }
                }
            }
        } else {
            // ── OpenAI key ──
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("내 OpenAI (ChatGPT) API 키", fontWeight = FontWeight.SemiBold)
                    Text(
                        "platform.openai.com에서 만든 개인 키를 넣으면 이 앱이 OpenAI와 직접 연결합니다. " +
                            "키는 Android Keystore로 암호화해 이 기기에만 저장합니다. 실시간 대화는 사용한 만큼 " +
                            "요금이 나가므로 키에 소액을 충전해 두세요.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = openAiKeyDraft,
                        onValueChange = { openAiKeyDraft = it; openAiKeyTouched = true; savedNote = null; openAiResult = null },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("API 키 (sk-…)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            prefs.openAiApiKey = openAiKeyDraft
                            savedNote = if (prefs.hasOpenAiKey()) "OpenAI 키를 저장했습니다" else "OpenAI 키를 비웠습니다"
                            openAiResult = null
                        }) { Text("저장") }
                        OutlinedButton(
                            onClick = {
                                prefs.openAiApiKey = openAiKeyDraft
                                openAiChecking = true
                                openAiResult = null
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        OpenAiApi.checkKey(openAiKeyDraft, prefs.openAiLiveModel)
                                    }
                                    openAiResult = result.message
                                    openAiResultOk = result.ok
                                    openAiChecking = false
                                }
                            },
                            enabled = !openAiChecking,
                        ) {
                            if (openAiChecking) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                            }
                            Text("OpenAI 키 확인")
                        }
                    }
                    savedNote?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    openAiResult?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (openAiResultOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            // ── OpenAI models ──
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("실시간 대화 모델", fontWeight = FontWeight.SemiBold)
                    AppPrefs.OPENAI_LIVE_MODELS.forEach { candidate ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(
                                selected = openAiLiveModel == candidate,
                                onClick = {
                                    openAiLiveModel = candidate
                                    prefs.openAiLiveModel = candidate
                                },
                            )
                            Text(
                                if (candidate == AppPrefs.DEFAULT_OPENAI_LIVE_MODEL) "$candidate (기본)" else candidate,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text("사진·번역 모델", fontWeight = FontWeight.SemiBold)
                    AppPrefs.OPENAI_VISION_MODELS.forEach { candidate ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(
                                selected = openAiVisionModel == candidate,
                                onClick = {
                                    openAiVisionModel = candidate
                                    prefs.openAiVisionModel = candidate
                                },
                            )
                            Text(
                                if (candidate == AppPrefs.DEFAULT_OPENAI_VISION_MODEL) "$candidate (기본)" else candidate,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text("목소리", fontWeight = FontWeight.SemiBold)
                    VoiceGrid(voices = AppPrefs.OPENAI_VOICES, selected = openAiVoice) { chosen ->
                        openAiVoice = chosen
                        prefs.openAiVoice = chosen
                    }
                    LanguageRow(language) { code -> language = code; prefs.language = code }
                }
            }
        }

        // ── behaviour ──
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("말할 때마다 새 사진 자동 촬영", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        Text(
                            "기본은 꺼짐입니다. 끄면 AI가 눈앞을 봐야 하는 질문일 때만 안경으로 한 장 찍어 답합니다(셔터 소리 없음). 켜면 말을 시작할 때마다 찍어 함께 보냅니다(8초에 한 번).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = autoPhoto,
                        onCheckedChange = { autoPhoto = it; prefs.autoPhotoOnSpeech = it },
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text("맞춤 프롬프트", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = customPrompt,
                    onValueChange = { customPrompt = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("비워 두면 기본 프롬프트를 씁니다") },
                    minLines = 4,
                    maxLines = 10,
                )
                Button(onClick = {
                    prefs.customPrompt = customPrompt
                    onPromptChanged()
                    savedNote = "프롬프트를 저장했습니다"
                }) { Text("프롬프트 저장") }
                Text(
                    if (engine == AiEngine.OPENAI) {
                        "정밀 분석은 ${prefs.openAiVisionModel}(없으면 gpt-4.1·gpt-4o-mini)를 씁니다. " +
                            "통역은 ${prefs.openAiTranscribeModel}(없으면 whisper-1)로 받아쓴 뒤 번역합니다."
                    } else {
                        "정밀 분석은 gemini-3.8-flash → gemini-2.5-pro → gemini-2.5-flash → gemini-2.5-flash-lite " +
                            "순으로 시도하고, 과부하(503/429)면 잠시 뒤 다시 부릅니다."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Text(
            "M89 비서 ${BuildConfig.VERSION_NAME} · ${BuildConfig.APPLICATION_ID}\n" +
                "안경 m89-s21c5 · ${if (engine == AiEngine.OPENAI) "OpenAI Realtime" else "Gemini Live"} 직접 연결",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                val report = runCatching { CrashLog.last(context) }.getOrNull()
                if (report == null) {
                    Toast.makeText(context, "저장된 오류 기록이 없습니다", Toast.LENGTH_SHORT).show()
                } else {
                    crashReport = report
                }
            }) { Text("마지막 오류 기록 보기", fontSize = 13.sp) }
        }
        Spacer(Modifier.height(16.dp))
    }

    crashReport?.let { report ->
        AlertDialog(
            onDismissRequest = { crashReport = null },
            title = { Text("마지막 오류 기록") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        report,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    CrashLog.copy(context, report)
                    Toast.makeText(context, "오류 기록을 복사했습니다", Toast.LENGTH_SHORT).show()
                }) { Text("복사") }
            },
            dismissButton = { TextButton(onClick = { crashReport = null }) { Text("닫기") } },
        )
    }
}

@Composable
private fun LanguageRow(language: String, onSelect: (String) -> Unit) {
    Spacer(Modifier.height(2.dp))
    Text("언어", fontWeight = FontWeight.SemiBold)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AppPrefs.LANGUAGES.forEach { (code, label) ->
            if (language == code) {
                Button(onClick = { }, enabled = false) { Text(label, fontSize = 13.sp) }
            } else {
                OutlinedButton(onClick = { onSelect(code) }) { Text(label, fontSize = 13.sp) }
            }
        }
    }
}

@Composable
private fun ConnectionCard(
    glasses: GlassesState,
    hasPermissions: Boolean,
    onRequestPermissions: () -> Unit,
    onScan: () -> Unit,
    onConnect: (String?, String?) -> Unit,
    onDisconnect: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("안경 연결", fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                glasses.batteryPercent?.let { Text("배터리 $it%", style = MaterialTheme.typography.labelMedium) }
            }
            Text(
                when (glasses.connection) {
                    GlassesState.Connection.CONNECTED -> "연결됨 · ${glasses.deviceName}"
                    GlassesState.Connection.CONNECTING -> "연결 중…"
                    GlassesState.Connection.ERROR -> glasses.error ?: "연결 오류"
                    GlassesState.Connection.DISCONNECTED -> "연결 안 됨"
                },
                style = MaterialTheme.typography.bodySmall,
                color = when (glasses.connection) {
                    GlassesState.Connection.CONNECTED -> MaterialTheme.colorScheme.primary
                    GlassesState.Connection.ERROR -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (!hasPermissions) {
                Button(onClick = onRequestPermissions) { Text("권한 허용") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onScan, enabled = !glasses.scanning) {
                    Text(if (glasses.scanning) "검색 중…" else "검색")
                }
                Button(
                    onClick = { onConnect(glasses.address, glasses.deviceName) },
                    enabled = glasses.connection != GlassesState.Connection.CONNECTED &&
                        glasses.connection != GlassesState.Connection.CONNECTING,
                ) { Text("연결") }
                OutlinedButton(
                    onClick = onDisconnect,
                    enabled = glasses.connection == GlassesState.Connection.CONNECTED ||
                        glasses.connection == GlassesState.Connection.CONNECTING,
                ) { Text("해제") }
            }
            if (glasses.found.isNotEmpty()) {
                Text("검색된 안경", style = MaterialTheme.typography.labelMedium)
                glasses.found.forEach { device ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onConnect(device.address, device.name) }
                            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.35f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(device.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${device.rssi} dBm", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            glasses.storageCount?.let { Text("안경 저장공간: 사진 $it 장", style = MaterialTheme.typography.bodySmall) }
            glasses.error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun VoiceGrid(voices: List<String>, selected: String, onSelect: (String) -> Unit) {
    val rows = voices.chunked(4)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { voice ->
                    if (voice == selected) {
                        Button(onClick = { }, enabled = false, modifier = Modifier.weight(1f)) {
                            Text(voice, fontSize = 12.sp)
                        }
                    } else {
                        OutlinedButton(onClick = { onSelect(voice) }, modifier = Modifier.weight(1f)) {
                            Text(voice, fontSize = 12.sp)
                        }
                    }
                }
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
