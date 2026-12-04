package com.parkjunuk.eartranslator.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.parkjunuk.eartranslator.live.InterpreterController
import com.parkjunuk.eartranslator.live.KeyCheck
import com.parkjunuk.eartranslator.prefs.AiEngine
import com.parkjunuk.eartranslator.prefs.EarPrefs
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import com.parkjunuk.eartranslator.prefs.PartnerLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The one screen: what the earbuds are hearing, what came out in Korean, and the two buttons. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    state: InterpreterController.UiState,
    prefs: EarPrefs,
    onToggle: () -> Unit,
    onListen: (ListenLanguage) -> Unit,
    onPtt: () -> Unit,
    onReplayPtt: () -> Unit,
    onMyTarget: (PartnerLanguage) -> Unit,
    onDismissError: () -> Unit,
    onSettingsSaved: () -> Unit,
) {
    var settingsOpen by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("🎧 실시간 통역", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(8.dp))
            Text(
                text = if (state.running) "켜짐" else "꺼짐",
                fontSize = 12.sp,
                color = if (state.running) MaterialTheme.colorScheme.secondary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { settingsOpen = true }) { Text("⚙️ 설정", fontSize = 14.sp) }
        }

        OutputBadge(state.outputLabel, state.outputBluetooth)
        LanguageChips(state.listen, onListen)
        BigButton(state.running, state.running || state.phase == InterpreterController.Phase.CONNECTING, onToggle)

        Text(
            text = state.status + engineSuffix(state),
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        CaptionList(state, Modifier.weight(1f))

        PttCard(state, onPtt, onReplayPtt)

        state.error?.let { message -> ErrorCard(message, onDismissError) }
    }

    if (settingsOpen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = {
                settingsOpen = false
                onSettingsSaved()
            },
            sheetState = sheetState,
        ) {
            SettingsSheet(
                prefs = prefs,
                listen = state.listen,
                myTarget = state.myTarget,
                onListen = onListen,
                onMyTarget = onMyTarget,
                onClose = {
                    settingsOpen = false
                    onSettingsSaved()
                },
            )
        }
    }
}

private fun engineSuffix(state: InterpreterController.UiState): String = when (state.phase) {
    InterpreterController.Phase.IDLE -> ""
    InterpreterController.Phase.CONNECTING -> " · ${state.engine.label}"
    InterpreterController.Phase.LISTENING -> " · ${state.engine.label}"
    InterpreterController.Phase.ERROR -> " · ${state.engine.label}"
}

@Composable
private fun OutputBadge(label: String, bluetooth: Boolean) {
    val background = if (bluetooth) MaterialTheme.colorScheme.secondaryContainer
    else MaterialTheme.colorScheme.surfaceVariant
    val foreground = if (bluetooth) MaterialTheme.colorScheme.onSecondaryContainer
    else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(background, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(if (bluetooth) "🎧" else "🔈", fontSize = 16.sp)
        Spacer(Modifier.width(8.dp))
        Column {
            Text(
                text = if (bluetooth) "이어폰 연결됨" else "폰 스피커로 재생",
                fontSize = 12.sp,
                color = foreground,
            )
            Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = foreground)
        }
        Spacer(Modifier.weight(1f))
        Text(
            text = if (bluetooth) "번역이 이어폰으로" else "이어폰을 연결하세요",
            fontSize = 11.sp,
            color = foreground,
        )
    }
}

@Composable
private fun LanguageChips(selected: ListenLanguage, onListen: (ListenLanguage) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("상대 말 → 한국어", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ListenLanguage.entries.forEach { language ->
                FilterChip(
                    selected = selected == language,
                    onClick = { onListen(language) },
                    label = { Text(language.chip, fontSize = 13.sp) },
                    colors = FilterChipDefaults.filterChipColors(),
                )
            }
        }
    }
}

@Composable
private fun BigButton(running: Boolean, busy: Boolean, onToggle: () -> Unit) {
    Button(
        onClick = onToggle,
        modifier = Modifier
            .fillMaxWidth()
            .height(88.dp),
        shape = RoundedCornerShape(20.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (running) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary,
            contentColor = if (running) Color(0xFF2A0000) else MaterialTheme.colorScheme.onPrimary,
        ),
    ) {
        Text(
            text = when {
                running -> "⏹  실시간 동시통역 중지"
                busy -> "연결 중…"
                else -> "🎧  실시간 동시통역 시작"
            },
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun CaptionList(state: InterpreterController.UiState, modifier: Modifier) {
    val listState = rememberLazyListState()
    val live = state.original.isNotBlank() || state.translation.isNotBlank()
    val rows = state.history.size + if (live) 1 else 0

    LaunchedEffect(rows) {
        if (rows > 0) runCatching { listState.animateScrollToItem(rows - 1) }
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        if (rows == 0) {
            Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
                Text(
                    text = "시작을 누르면 상대 말을 계속 듣습니다.\n" +
                        "번역은 이어폰으로, 원문과 한국어는 여기에 큼직하게 나옵니다.",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(state.history) { caption ->
                    CaptionRow(caption.original, caption.translation, live = false)
                }
                if (live) {
                    item {
                        CaptionRow(
                            original = state.original,
                            translation = state.translation,
                            live = true,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CaptionRow(original: String, translation: String, live: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (original.isNotBlank()) {
            Text(
                text = original,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (translation.isNotBlank()) {
            Text(
                text = translation,
                fontSize = if (live) 26.sp else 22.sp,
                lineHeight = if (live) 34.sp else 30.sp,
                fontWeight = FontWeight.Bold,
                color = if (live) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        } else if (live) {
            Text(
                text = "통역 중…",
                fontSize = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PttCard(
    state: InterpreterController.UiState,
    onPtt: () -> Unit,
    onReplayPtt: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onPtt,
                modifier = Modifier.fillMaxWidth().height(56.dp),
                enabled = !state.pttBusy,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
            ) {
                Text(
                    text = when {
                        state.pttRecording -> "🔴 녹음 중… 다시 누르면 번역"
                        state.pttBusy -> "번역하는 중…"
                        else -> "🗣️ 내 말 통역하기 (한국어 → ${state.myTarget.label})"
                    },
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (state.pttRecording) {
                LinearProgressIndicator(
                    progress = { (state.micLevel * 3f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp),
                )
            }
            val translation = state.pttTranslation
            if (translation != null) {
                Text(
                    text = translation,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.secondary,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    state.pttOriginal?.let {
                        Text(
                            text = "내 말: $it",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    TextButton(onClick = onReplayPtt) { Text("다시 듣기", fontSize = 13.sp) }
                }
                Text(
                    text = "상대에게 들려주려면 폰 스피커로 재생됩니다.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ErrorCard(message: String, onDismiss: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onDismiss) { Text("닫기", fontSize = 12.sp) }
        }
    }
}

/** Settings: engine, keys and their check, model, voice, and the language of my own speech. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsSheet(
    prefs: EarPrefs,
    listen: ListenLanguage,
    myTarget: PartnerLanguage,
    onListen: (ListenLanguage) -> Unit,
    onMyTarget: (PartnerLanguage) -> Unit,
    onClose: () -> Unit,
) {
    var engine by remember { mutableStateOf(prefs.engine) }
    var geminiKey by remember { mutableStateOf(prefs.geminiKey) }
    var openAiKey by remember { mutableStateOf(prefs.openAiKey) }
    var geminiModel by remember { mutableStateOf(prefs.geminiModel) }
    var geminiVoice by remember { mutableStateOf(prefs.geminiVoice) }
    var openAiModel by remember { mutableStateOf(prefs.openAiModel) }
    var openAiVoice by remember { mutableStateOf(prefs.openAiVoice) }
    var checkMessage by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 620.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("설정", fontSize = 20.sp, fontWeight = FontWeight.Bold)

        Text("AI 엔진", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AiEngine.entries.forEach { candidate ->
                FilterChip(
                    selected = engine == candidate,
                    onClick = {
                        engine = candidate
                        prefs.engine = candidate
                        checkMessage = null
                    },
                    label = { Text(candidate.label, fontSize = 13.sp) },
                )
            }
        }

        if (engine == AiEngine.GEMINI) {
            KeyField(
                title = "Gemini API 키",
                value = geminiKey,
                onChange = { geminiKey = it },
                onSave = { prefs.geminiKey = it },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        checking = true
                        checkMessage = null
                        val key = geminiKey.trim()
                        val model = geminiModel
                        val voice = geminiVoice
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                KeyCheck.gemini(key, model, voice, listen)
                            }
                            checkMessage = (if (result.ok) "✅ " else "❌ ") + result.message
                            checking = false
                        }
                    },
                    enabled = !checking,
                ) { Text(if (checking) "확인 중…" else "키 확인") }
                TextButton(onClick = onClose) { Text("닫기") }
            }
            SectionLabel("실시간 모델")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                EarPrefs.GEMINI_MODELS.forEach { candidate ->
                    FilterChip(
                        selected = geminiModel == candidate,
                        onClick = {
                            geminiModel = candidate
                            prefs.geminiModel = candidate
                        },
                        label = { Text(candidate, fontSize = 12.sp) },
                    )
                }
            }
            SectionLabel("목소리 (한국어)")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                EarPrefs.GEMINI_VOICES.forEach { candidate ->
                    FilterChip(
                        selected = geminiVoice == candidate,
                        onClick = {
                            geminiVoice = candidate
                            prefs.geminiVoice = candidate
                        },
                        label = { Text(candidate, fontSize = 12.sp) },
                    )
                }
            }
            Text(
                "Gemini 무료 등급으로도 실시간 통역을 쓸 수 있습니다.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            KeyField(
                title = "OpenAI API 키",
                value = openAiKey,
                onChange = { openAiKey = it },
                onSave = { prefs.openAiKey = it },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        checking = true
                        checkMessage = null
                        val key = openAiKey.trim()
                        scope.launch {
                            val result = withContext(Dispatchers.IO) { KeyCheck.openAi(key) }
                            checkMessage = (if (result.ok) "✅ " else "❌ ") + result.message
                            checking = false
                        }
                    },
                    enabled = !checking,
                ) { Text(if (checking) "확인 중…" else "키 확인") }
                TextButton(onClick = onClose) { Text("닫기") }
            }
            SectionLabel("실시간 모델")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                EarPrefs.OPENAI_MODELS.forEach { candidate ->
                    FilterChip(
                        selected = openAiModel == candidate,
                        onClick = {
                            openAiModel = candidate
                            prefs.openAiModel = candidate
                        },
                        label = { Text(candidate, fontSize = 12.sp) },
                    )
                }
            }
            SectionLabel("목소리 (한국어)")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                EarPrefs.OPENAI_VOICES.forEach { candidate ->
                    FilterChip(
                        selected = openAiVoice == candidate,
                        onClick = {
                            openAiVoice = candidate
                            prefs.openAiVoice = candidate
                        },
                        label = { Text(candidate, fontSize = 12.sp) },
                    )
                }
            }
            Text(
                "OpenAI 실시간 모델은 유료 키에 소액 충전이 필요합니다.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        checkMessage?.let { message ->
            Text(message, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        HorizontalDivider(Modifier.padding(vertical = 4.dp))

        SectionLabel("상대 말 → 한국어")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ListenLanguage.entries.forEach { candidate ->
                FilterChip(
                    selected = listen == candidate,
                    onClick = { onListen(candidate) },
                    label = { Text(candidate.chip, fontSize = 12.sp) },
                )
            }
        }

        SectionLabel("내 말 → 상대 언어")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PartnerLanguage.entries.forEach { candidate ->
                FilterChip(
                    selected = myTarget == candidate,
                    onClick = { onMyTarget(candidate) },
                    label = { Text(candidate.flag + " " + candidate.label, fontSize = 12.sp) },
                )
            }
        }

        Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("닫기") }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun KeyField(
    title: String,
    value: String,
    onChange: (String) -> Unit,
    onSave: (String) -> Unit,
) {
    var saved by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = {
            onChange(it)
            saved = false
        },
        label = { Text(title, fontSize = 13.sp) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
        trailingIcon = {
            TextButton(onClick = {
                onSave(value)
                saved = true
            }) { Text(if (saved) "저장됨" else "저장", fontSize = 12.sp) }
        },
    )
}
