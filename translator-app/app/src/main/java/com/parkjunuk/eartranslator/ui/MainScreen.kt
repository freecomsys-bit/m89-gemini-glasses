package com.parkjunuk.eartranslator.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.parkjunuk.eartranslator.live.InterpreterController
import com.parkjunuk.eartranslator.live.KeyCheck
import com.parkjunuk.eartranslator.prefs.AiEngine
import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.EarPrefs
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import com.parkjunuk.eartranslator.prefs.OneTouchMode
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
    onMode: (AssistantMode) -> Unit,
    onAsk: (String) -> Unit,
    onMyTarget: (PartnerLanguage) -> Unit,
    onLeftLanguage: (ConversationLanguage) -> Unit,
    onRightLanguage: (ConversationLanguage) -> Unit,
    onDismissError: () -> Unit,
    onSettingsSaved: () -> Unit,
    onAskPhoto: () -> Unit = {},
    onAnalyzePhoto: () -> Unit = {},
    onRepeatAnalysis: () -> Unit = {},
    onDismissAnalysis: () -> Unit = {},
    onOneTouch: (OneTouchMode) -> Unit = {},
    cameraGranted: Boolean = true,
    onRequestCamera: () -> Unit = {},
) {
    var settingsOpen by remember { mutableStateOf(false) }
    val assistant = state.mode == AssistantMode.ASSISTANT

    Column(
        modifier = Modifier
            .fillMaxSize()
            // The AI 비서 now carries the photo cards, a preview and the read-aloud answer as well
            // as the transcript: on a small phone that is more than one screen, so that one mode
            // scrolls instead of squeezing the subtitle area to nothing.
            .then(
                if (assistant) Modifier.verticalScroll(rememberScrollState())
                else Modifier,
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ModeTabs(
            selected = state.mode,
            onMode = onMode,
            modifier = Modifier.fillMaxWidth(),
        )

        OutputBadge(state.outputLabel, state.outputBluetooth, state.outputHeadset)

        when (state.mode) {
            AssistantMode.INTERPRET -> LanguageChips(state.listen, onListen)
            AssistantMode.DUAL_EAR -> DualEarLanguageChips(
                left = state.leftLanguage,
                right = state.rightLanguage,
                onLeft = onLeftLanguage,
                onRight = onRightLanguage,
            )
            AssistantMode.ASSISTANT -> Unit
        }

        BigButton(
            mode = state.mode,
            running = state.running,
            busy = state.running || state.phase == InterpreterController.Phase.CONNECTING,
            onToggle = onToggle,
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = state.status + engineSuffix(state),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { settingsOpen = true }) { Text("⚙️ 설정", fontSize = 13.sp) }
        }

        if (assistant) {
            // The three cards of the AI 대화 screen, with the phone's camera in place of the glasses.
            PhotoCard(
                state = state,
                cameraGranted = cameraGranted,
                onRequestCamera = onRequestCamera,
                onAskPhoto = onAskPhoto,
                onAnalyzePhoto = onAnalyzePhoto,
            )
            OneTouchCard(state.oneTouch, onOneTouch)
            if (state.photoJpeg != null) RecentPhotoCard(state, onAnalyzePhoto)
            AnalysisCard(state.analysis, state.analysisModel, state.analysisError, state.analyzing, onRepeatAnalysis, onDismissAnalysis)
        }

        CaptionList(
            state = state,
            modifier = if (assistant) Modifier.height(200.dp) else Modifier.weight(1f),
        )

        if (state.mode == AssistantMode.ASSISTANT) {
            AskCard(state, onAsk)
        } else if (state.mode == AssistantMode.DUAL_EAR) {
            DualEarGuideCard(state)
        } else {
            PttCard(state, onPtt, onReplayPtt, onMyTarget)
        }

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

/** The three ways the one live session is used, side by side in the header. */
@Composable
private fun ModeTabs(
    selected: AssistantMode,
    onMode: (AssistantMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        AssistantMode.entries.forEach { candidate ->
            val active = selected == candidate
            Button(
                onClick = { onMode(candidate) },
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp),
                shape = RoundedCornerShape(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 2.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (active) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (active) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                Text(
                    text = "${candidate.emoji} ${candidate.label}",
                    // Three tabs on one row: 13 sp is the size at which "👥 동시대화통역" still fits
                    // a 360 dp phone without being cut.
                    fontSize = 13.sp,
                    maxLines = 1,
                    softWrap = false,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun engineSuffix(state: InterpreterController.UiState): String = when (state.phase) {
    InterpreterController.Phase.IDLE -> ""
    InterpreterController.Phase.CONNECTING -> " · ${state.engine.label}"
    InterpreterController.Phase.LISTENING -> " · ${state.engine.label}"
    InterpreterController.Phase.ERROR -> " · ${state.engine.label}"
}

@Composable
private fun OutputBadge(label: String, bluetooth: Boolean, headset: Boolean) {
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
                text = if (headset) "이어폰 연결됨" else "폰 스피커로 재생",
                fontSize = 12.sp,
                color = foreground,
            )
            Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = foreground)
        }
        Spacer(Modifier.weight(1f))
        Text(
            text = when {
                headset -> "번역이 이어폰으로"
                // Only the earbud's call route is up: media cannot go there yet.
                bluetooth -> "이어폰 재생 불가 — 폰 스피커"
                else -> "이어폰을 연결하세요"
            },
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

/**
 * 👥 동시대화통역: the language of each earbud's wearer, one row per ear.
 *
 * Both rows carry the same five languages in the same order, so the second person can be chosen
 * as easily as the first, and the L/R label sits at the left edge of its own row.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DualEarLanguageChips(
    left: ConversationLanguage,
    right: ConversationLanguage,
    onLeft: (ConversationLanguage) -> Unit,
    onRight: (ConversationLanguage) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        EarLanguageRow("👂 L", left, onLeft)
        EarLanguageRow("👂 R", right, onRight)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EarLanguageRow(
    tag: String,
    selected: ConversationLanguage,
    onSelect: (ConversationLanguage) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = tag,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(34.dp),
        )
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            ConversationLanguage.entries.forEach { language ->
                FilterChip(
                    selected = selected == language,
                    onClick = { onSelect(language) },
                    label = { Text(language.chip, fontSize = 11.sp) },
                    colors = FilterChipDefaults.filterChipColors(),
                )
            }
        }
    }
}

/** The one sentence that explains why both people share a microphone, in the dual-ear mode. */
@Composable
private fun DualEarGuideCard(state: InterpreterController.UiState) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "L ${state.leftLanguage.label}  ↔  R ${state.rightLanguage.label}",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = "블루투스 규격상 마이크는 스마트폰 마이크(1개)로 함께 듣고, " +
                    "AI가 언어를 구분해 왼쪽(L)과 오른쪽(R) 귀로 각각 번역해 들려줍니다. " +
                    "번갈아 말씀하세요.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BigButton(mode: AssistantMode, running: Boolean, busy: Boolean, onToggle: () -> Unit) {
    Button(
        onClick = onToggle,
        modifier = Modifier
            .fillMaxWidth()
            .height(80.dp),
        shape = RoundedCornerShape(20.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (running) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary,
            contentColor = if (running) Color(0xFF2A0000) else MaterialTheme.colorScheme.onPrimary,
        ),
    ) {
        Text(
            text = when {
                running && mode == AssistantMode.ASSISTANT -> "⏹  AI 비서 중지"
                running && mode == AssistantMode.DUAL_EAR -> "⏹  동시대화통역 중지"
                running -> "⏹  실시간 동시통역 중지"
                busy -> "연결 중…"
                mode == AssistantMode.ASSISTANT -> "🤖  AI 비서 시작"
                mode == AssistantMode.DUAL_EAR -> "👥  동시대화통역 시작"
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
                    text = when (state.mode) {
                        AssistantMode.ASSISTANT ->
                            "시작을 누르고 말을 걸면 AI가 한국어로 대답합니다.\n" +
                                "아래 칸에 글자로 물어봐도 됩니다."
                        AssistantMode.DUAL_EAR ->
                            "시작을 누르면 두 사람의 말을 번갈아 듣습니다.\n" +
                                "번역은 각자 자기 귀(왼쪽 L / 오른쪽 R)로만 들립니다."
                        AssistantMode.INTERPRET ->
                            "시작을 누르면 상대 말을 계속 듣습니다.\n" +
                                "번역은 이어폰으로, 원문과 한국어는 여기에 큼직하게 나옵니다."
                    },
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
                    CaptionRow(caption.original, caption.translation, live = false, mode = state.mode)
                }
                if (live) {
                    item {
                        CaptionRow(
                            original = state.original,
                            translation = state.translation,
                            live = true,
                            mode = state.mode,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CaptionRow(
    original: String,
    translation: String,
    live: Boolean,
    mode: AssistantMode,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (original.isNotBlank()) {
            if (mode == AssistantMode.ASSISTANT) {
                Text(
                    text = "내 말",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = original,
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (translation.isNotBlank()) {
            if (mode == AssistantMode.ASSISTANT) {
                Text(
                    text = "AI 답변",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = translation,
                fontSize = if (live) 26.sp else 22.sp,
                lineHeight = if (live) 34.sp else 30.sp,
                fontWeight = FontWeight.Bold,
                color = if (live) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
        } else if (live) {
            Text(
                text = if (mode == AssistantMode.ASSISTANT) "답변 준비 중…" else "통역 중…",
                fontSize = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The typed question box: an alternative to speaking in the AI 비서 mode. */
@Composable
private fun AskCard(state: InterpreterController.UiState, onAsk: (String) -> Unit) {
    var question by remember { mutableStateOf("") }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp),
                    placeholder = { Text("AI에게 글자로 물어보기", fontSize = 13.sp) },
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        val text = question.trim()
                        if (text.isNotBlank()) {
                            onAsk(text)
                            question = ""
                        }
                    },
                    enabled = question.isNotBlank() && !state.pttBusy,
                    shape = RoundedCornerShape(12.dp),
                ) { Text("보내기", fontSize = 14.sp) }
            }
            Text(
                text = if (state.running) {
                    "말로 물어봐도 됩니다. 답은 이어폰으로 들립니다."
                } else {
                    "보내면 AI 비서가 켜지고, 답은 이어폰으로 들립니다."
                },
                fontSize = 11.sp,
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
    onMyTarget: (PartnerLanguage) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // The four partner languages inside the button area: one tap changes what my Korean
            // becomes, without opening the settings sheet.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PartnerLanguage.PTT_CHIPS.forEach { language ->
                    FilterChip(
                        selected = state.myTarget == language,
                        onClick = { onMyTarget(language) },
                        label = { Text("${language.flag} ${language.label}", fontSize = 12.sp) },
                    )
                }
            }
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
            Text(
                text = if (state.pttRecording) {
                    "🎙 ${state.pttMicLabel}로 녹음 중"
                } else {
                    "🎙 ${state.pttMicLabel} 사용 — 이어폰이 연결되면 이어폰 마이크로 녹음합니다"
                },
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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

/**
 * Card 1 of the AI 대화 screen: 📸 asks the running AI 비서 about one fresh phone photo, 🔍 sends
 * it to the precise vision model and reads the Korean answer out loud.
 */
@Composable
private fun PhotoCard(
    state: InterpreterController.UiState,
    cameraGranted: Boolean,
    onRequestCamera: () -> Unit,
    onAskPhoto: () -> Unit,
    onAnalyzePhoto: () -> Unit,
) {
    val busy = state.capturingPhoto || state.analyzing
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Button(
                onClick = onAskPhoto,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary,
                ),
            ) {
                if (state.capturingPhoto && !state.analyzing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onSecondary,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("스마트폰으로 찍는 중…", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                } else {
                    Text("📸  지금 보는 것 물어보기", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
            OutlinedButton(
                onClick = onAnalyzePhoto,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                if (state.analyzing) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("정밀 분석 중…", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                } else {
                    Text("🔍  정밀 사진 분석 (글자·가격 정확히)", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Text(
                "📸는 빠른 대화, 🔍는 고성능 비전 모델이 정확히 읽고 한국어로 읽어 줍니다.",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!cameraGranted) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "📷 카메라 권한이 필요합니다",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onRequestCamera) { Text("권한 허용", fontSize = 12.sp) }
                }
            }
        }
    }
}

/** Card 2: the three one-touch modes the photo prompts follow. */
@Composable
private fun OneTouchCard(selected: OneTouchMode, onMode: (OneTouchMode) -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("원터치 모드", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OneTouchMode.entries.forEach { mode ->
                    val label: @Composable () -> Unit = {
                        Text(
                            mode.chip,
                            fontSize = 12.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val padding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)
                    if (selected == mode) {
                        Button(
                            onClick = {},
                            modifier = Modifier.weight(1f),
                            contentPadding = padding,
                            shape = RoundedCornerShape(12.dp),
                        ) { label() }
                    } else {
                        OutlinedButton(
                            onClick = { onMode(mode) },
                            modifier = Modifier.weight(1f),
                            contentPadding = padding,
                            shape = RoundedCornerShape(12.dp),
                        ) { label() }
                    }
                }
            }
        }
    }
}

/** Card 3: the last phone photo, how large it is, and a way to read it again. */
@Composable
private fun RecentPhotoCard(
    state: InterpreterController.UiState,
    onAnalyze: () -> Unit,
) {
    val bitmap = remember(state.photoJpeg) {
        state.photoJpeg?.let { bytes ->
            runCatching {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val longSide = maxOf(bounds.outWidth, bounds.outHeight)
                val options = android.graphics.BitmapFactory.Options().apply {
                    inSampleSize = if (longSide > 640) 2 else 1
                }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    ?.asImageBitmap()
            }.getOrNull()
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("최근 사진", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                bitmap?.let { image ->
                    Image(
                        bitmap = image,
                        contentDescription = "스마트폰 카메라로 찍은 최근 사진",
                        modifier = Modifier
                            .width(96.dp)
                            .height(72.dp)
                            .clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.Crop,
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "${state.photoWidth} × ${state.photoHeight}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        photoAge(state.photoAt),
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick = onAnalyze, enabled = !state.capturingPhoto && !state.analyzing) {
                    Text("🔍 다시 분석", fontSize = 12.sp)
                }
            }
        }
    }
}

private fun photoAge(at: Long): String {
    if (at <= 0L) return ""
    val seconds = ((System.currentTimeMillis() - at) / 1000L).coerceAtLeast(0L)
    return when {
        seconds < 60 -> "방금 찍음"
        seconds < 3_600 -> "${seconds / 60}분 전"
        else -> "${seconds / 3_600}시간 전"
    }
}

/** The 🔍 answer as text, with a way to hear it again or close it. */
@Composable
private fun AnalysisCard(
    text: String?,
    model: String?,
    error: String?,
    analyzing: Boolean,
    onRepeat: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (text == null && error == null && !analyzing) return
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "🔍 정밀 분석",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Spacer(Modifier.weight(1f))
                model?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        it,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            when {
                analyzing -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "사진을 찍어 정확히 분석하는 중…",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                error != null -> Text(
                    error,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.error,
                )
                text != null -> {
                    Text(
                        text,
                        fontSize = 17.sp,
                        lineHeight = 24.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onRepeat, shape = RoundedCornerShape(12.dp)) {
                            Text("🔊 다시 듣기", fontSize = 13.sp)
                        }
                        OutlinedButton(onClick = onDismiss, shape = RoundedCornerShape(12.dp)) {
                            Text("닫기", fontSize = 13.sp)
                        }
                    }
                }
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
