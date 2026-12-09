package com.parkjunuk.eartranslator.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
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
import com.parkjunuk.eartranslator.prefs.SituationPreset
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The one screen: what the earbuds are hearing, what came out in Korean, and the two buttons.
 *
 * 1.0.6 is a design pass only — every mode, callback and piece of state below is the one 1.0.5 had.
 * What changed is the frame around it: one light palette ([EarPalette]), white cards on a soft
 * off-white page, a single pill for the three tabs, and language chips laid out on an even grid so
 * that no chip is ever cut off at the edge of the screen.
 */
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
    onPipeline: (Boolean) -> Unit = {},
    onSituation: (SituationPreset) -> Unit = {},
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

    // 1.0.18: the three tabs are three pages of one horizontal pager, so a left/right swipe moves
    // between 내 말 통역 · 동시대화통역 · AI 비서, and the pill above follows the page (and vice versa).
    // Every piece of state these pages show lives in InterpreterController, not in the page, so a
    // swipe disposes nothing that matters: a running session, the earbud connection and a typed
    // question all survive. All three pages are kept composed (beyondViewportPageCount) so even
    // text being typed into the AI question box is still there after a round trip.
    val modes = remember { AssistantMode.entries.toList() }
    val pagerState = rememberPagerState(initialPage = state.mode.ordinal.coerceIn(0, modes.lastIndex)) {
        modes.size
    }

    // Swipe → pill. Reacting to the *settled* page (not currentPage) keeps a drag from fighting the
    // animation the tap path starts.
    LaunchedEffect(pagerState.settledPage) {
        val target = modes.getOrNull(pagerState.settledPage) ?: return@LaunchedEffect
        if (state.mode != target) onMode(target)
    }
    // Pill → page, and any other change of mode (a restored session, the app's own restart): glide
    // to that page instead of jumping.
    LaunchedEffect(state.mode) {
        val target = modes.indexOf(state.mode)
        if (target >= 0 && pagerState.currentPage != target) {
            pagerState.animateScrollToPage(target)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(EarPalette.Background)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ModeTabs(
            selected = state.mode,
            pagerState = pagerState,
            onMode = onMode,
            modifier = Modifier.fillMaxWidth(),
        )

        OutputBadgeCard(state.outputLabel, state.outputBluetooth, state.outputHeadset)

        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            beyondViewportPageCount = modes.size,
            key = { page -> modes[page].name },
        ) { page ->
            when (modes[page]) {
                AssistantMode.INTERPRET, AssistantMode.DUAL_EAR -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (modes[page] == AssistantMode.INTERPRET) {
                            InterpretLanguagePicker(state.listen, onListen)
                        } else {
                            PipelineModeRow(pipeline = state.pipeline, onPipeline = onPipeline)
                            DualEarLanguageCards(
                                left = state.leftLanguage,
                                right = state.rightLanguage,
                                onLeft = onLeftLanguage,
                                onRight = onRightLanguage,
                            )
                        }

                        // 1.0.12: one line of situation chips above the transcript.
                        SituationChips(selected = state.situation, onSelect = onSituation)

                        StartButton(
                            mode = modes[page],
                            running = state.running,
                            busy = state.running || state.phase == InterpreterController.Phase.CONNECTING,
                            pipeline = state.pipeline,
                            onToggle = onToggle,
                        )

                        StatusRow(
                            status = state.status + engineSuffix(state),
                            running = state.running,
                            onSettings = { settingsOpen = true },
                        )

                        CaptionList(state = state, modifier = Modifier.weight(1f))

                        if (modes[page] == AssistantMode.DUAL_EAR) {
                            DualEarGuideCard(state)
                        } else {
                            PttCard(state, onPtt, onReplayPtt, onMyTarget)
                        }

                        state.error?.let { message -> ErrorCard(message, onDismissError) }
                    }
                }

                AssistantMode.ASSISTANT -> {
                    // The AI 비서 page carries more than one screen on a small phone, so this page —
                    // and only this one — scrolls vertically inside the pager.
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        StartButton(
                            mode = AssistantMode.ASSISTANT,
                            running = state.running,
                            busy = state.running || state.phase == InterpreterController.Phase.CONNECTING,
                            onToggle = onToggle,
                        )

                        StatusRow(
                            status = state.status + engineSuffix(state),
                            running = state.running,
                            onSettings = { settingsOpen = true },
                        )

                        // The three cards of the AI 대화 screen, with the phone's camera in place of
                        // the glasses.
                        PhotoCard(
                            state = state,
                            cameraGranted = cameraGranted,
                            onRequestCamera = onRequestCamera,
                            onAskPhoto = onAskPhoto,
                            onAnalyzePhoto = onAnalyzePhoto,
                        )
                        OneTouchCard(state.oneTouch, onOneTouch)
                        if (state.photoJpeg != null) RecentPhotoCard(state, onAnalyzePhoto)
                        AnalysisCard(
                            state.analysis,
                            state.analysisModel,
                            state.analysisError,
                            state.analyzing,
                            onRepeatAnalysis,
                            onDismissAnalysis,
                        )

                        CaptionList(state = state, modifier = Modifier.height(200.dp))

                        AskCard(state, onAsk)

                        state.error?.let { message -> ErrorCard(message, onDismissError) }
                    }
                }
            }
        }
    }

    if (settingsOpen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = {
                settingsOpen = false
                onSettingsSaved()
            },
            sheetState = sheetState,
            containerColor = EarPalette.Surface,
            scrimColor = Color(0x66101828),
        ) {
            SettingsSheet(
                prefs = prefs,
                listen = state.listen,
                myTarget = state.myTarget,
                onListen = onListen,
                onMyTarget = onMyTarget,
                situation = state.situation,
                onSituation = onSituation,
                onClose = {
                    settingsOpen = false
                    onSettingsSaved()
                },
            )
        }
    }

    // 1.0.15: the viewfinder is no longer a dialog opened from here. It is drawn by the activity
    // over this whole screen (see PhotoPreviewOverlay), so the camera is bound to the activity's own
    // window and lifecycle — the same reason it is no longer a Dialog with a window of its own.
}

// ── cards and controls shared by every tab ────────────────────────────────────────────────────

/** The white card of 1.0.6: a hairline border and a 16 dp radius, no drop shadow. */
@Composable
private fun SurfaceCard(
    modifier: Modifier = Modifier,
    color: Color = EarPalette.Surface,
    borderColor: Color = EarPalette.Border,
    radius: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(color)
            .border(1.dp, borderColor, shape),
        content = content,
    )
}

/** A small capsule: state ("연결됨") and the selected language of an ear. */
@Composable
private fun Pill(
    text: String,
    background: Color,
    foreground: Color,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 10.5.sp,
    fontWeight: FontWeight = FontWeight.SemiBold,
) {
    Box(
        modifier = modifier
            .clip(CircleShape)
            .background(background)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = fontSize,
            fontWeight = fontWeight,
            color = foreground,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** The one chip every language grid is built from: white outline, tinted when chosen. */
@Composable
private fun ChoiceChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 38.dp,
    fontSize: TextUnit = 12.sp,
    accent: Color = EarPalette.Primary,
    accentSoft: Color = EarPalette.PrimarySoft,
    horizontalPadding: Dp = 10.dp,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .height(height)
            .clip(shape)
            .background(if (selected) accentSoft else EarPalette.Surface)
            .border(1.dp, if (selected) accent.copy(alpha = 0.45f) else EarPalette.Border, shape)
            .clickable(role = Role.RadioButton) { onClick() }
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = fontSize,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) accent else EarPalette.TextSecondary,
        )
    }
}

/** A quiet line of text above a group of controls. */
@Composable
private fun Caption(text: String) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        color = EarPalette.TextTertiary,
        letterSpacing = 0.3.sp,
    )
}

// ── header ────────────────────────────────────────────────────────────────────────────────────

/**
 * The three ways the one live session is used, in one pill.
 *
 * The selected tab is the only white, slightly raised cell of the track — the look of a segmented
 * control rather than three loose buttons. On a narrow phone (most Korean phones are 320–360 dp
 * wide) the emoji is dropped so "👥 동시대화통역" can never be cut; the label alone always fits.
 */
@Composable
private fun ModeTabs(
    selected: AssistantMode,
    pagerState: PagerState,
    onMode: (AssistantMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(EarPalette.SurfaceMuted)
            .padding(4.dp),
    ) {
        val withEmoji = maxWidth >= 336.dp
        val gap = 4.dp
        val cellWidth = (maxWidth - gap * 2) / 3
        val density = LocalDensity.current
        // 1.0.19: the thumb follows the finger. Reading the pager's fractional position here (and
        // inside `offset`, which runs at layout time) moves the white capsule every frame of the
        // drag instead of waiting for settledPage, which is what felt like a delay in 1.0.18.
        val position = { (pagerState.currentPage + pagerState.currentPageOffsetFraction).coerceIn(0f, 2f) }
        // The capsule itself reads the raw position at layout time, so it moves every frame while
        // the finger does. The label colours only need ~20 steps across a page: deriving a quantised
        // value keeps a drag from recomposing the three texts on every single frame.
        val labelPosition by remember(pagerState) {
            derivedStateOf { ((position() * 20f).roundToInt() / 20f) }
        }
        Box {
            Box(
                modifier = Modifier
                    .offset {
                        val step = with(density) { (cellWidth + gap).toPx() }
                        IntOffset((position() * step).roundToInt(), 0)
                    }
                    .width(cellWidth)
                    .height(38.dp)
                    .shadow(2.dp, RoundedCornerShape(12.dp))
                    .clip(RoundedCornerShape(12.dp))
                    .background(EarPalette.Surface),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                AssistantMode.entries.forEachIndexed { index, candidate ->
                    val distance = abs(labelPosition - index).coerceIn(0f, 1f)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(role = Role.Tab) { onMode(candidate) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (withEmoji) "${candidate.emoji} ${candidate.label}" else candidate.label,
                            fontSize = 13.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Clip,
                            fontWeight = if (distance < 0.5f) FontWeight.Bold else FontWeight.Medium,
                            color = lerp(EarPalette.TextSecondary, EarPalette.Primary, 1f - distance),
                        )
                    }
                }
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

/** Where the translation comes out: the phone speaker, or the connected earbuds. */
@Composable
private fun OutputBadgeCard(label: String, bluetooth: Boolean, headset: Boolean) {
    val headline = when {
        headset -> "이어폰으로 재생"
        bluetooth -> "이어폰 재생 불가"
        else -> "폰 스피커로 재생"
    }
    val pill = when {
        headset -> "연결됨" to (EarPalette.TealSoft to EarPalette.TealInk)
        bluetooth -> "재생 불가" to (EarPalette.AmberSoft to EarPalette.Amber)
        else -> "연결 필요" to (EarPalette.SurfaceMuted to EarPalette.TextSecondary)
    }
    val iconBackground = when {
        headset -> EarPalette.TealSoft
        bluetooth -> EarPalette.AmberSoft
        else -> EarPalette.PrimarySoft
    }
    SurfaceCard(modifier = Modifier.fillMaxWidth(), radius = 16.dp) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(38.dp).clip(CircleShape).background(iconBackground),
                contentAlignment = Alignment.Center,
            ) {
                Text(if (bluetooth || headset) "🎧" else "🔈", fontSize = 17.sp)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = label,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = EarPalette.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = headline,
                    fontSize = 11.sp,
                    color = EarPalette.TextTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            Pill(text = pill.first, background = pill.second.first, foreground = pill.second.second)
        }
    }
}

// ── language pickers ──────────────────────────────────────────────────────────────────────────

/**
 * 1.0.12: the situation, as one row of four equal chips under the language picker.
 *
 * One tap changes it for every sentence after it, and EarPrefs saves it, so the restaurant chosen
 * at lunch is still the restaurant at dinner. The chips use the short name (여행, not 여행·공항) so
 * four of them fit one 30 dp row on a 320 dp phone without a second line; the settings sheet
 * spells the whole name out.
 */
@Composable
private fun SituationChips(selected: SituationPreset, onSelect: (SituationPreset) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SituationPreset.entries.forEach { preset ->
            ChoiceChip(
                text = preset.chip,
                selected = selected == preset,
                onClick = { onSelect(preset) },
                modifier = Modifier.weight(1f),
                height = 30.dp,
                fontSize = 10.5.sp,
                accent = EarPalette.Teal,
                accentSoft = EarPalette.TealSoft,
                horizontalPadding = 2.dp,
            )
        }
    }
}

/**
 * 실시간 통역: what the other person speaks.
 *
 * 1.0.5 put all five chips in one horizontally scrolling row, so "필리핀어" sat off the right edge
 * and was never seen. The five now occupy a fixed block: the automatic choice across the full
 * width, then the four languages on one row of four equal cells. Nothing scrolls, nothing is cut.
 */
@Composable
private fun InterpretLanguagePicker(
    selected: ListenLanguage,
    onListen: (ListenLanguage) -> Unit,
) {
    val auto = ListenLanguage.AUTO
    val others = ListenLanguage.entries.filter { it != auto }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Caption("상대 말 → 한국어")
        ChoiceChip(
            text = auto.chip,
            selected = selected == auto,
            onClick = { onListen(auto) },
            modifier = Modifier.fillMaxWidth(),
            height = 36.dp,
            fontSize = 12.5.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            others.forEach { language ->
                ChoiceChip(
                    text = language.chip,
                    selected = selected == language,
                    onClick = { onListen(language) },
                    modifier = Modifier.weight(1f),
                    height = 36.dp,
                    fontSize = 12.sp,
                    horizontalPadding = 2.dp,
                )
            }
        }
    }
}

/**
 * 1.0.23: how 👥 동시대화통역 translates — 🧱 3단 (인식 → 번역 → 읽기) or the live session.
 *
 * Two chips in one row, the 3단 one selected by default because that is the mode the user chose. It
 * sits above the language cards, where the choice reads as part of the setup rather than as a
 * setting buried in the sheet.
 */
@Composable
private fun PipelineModeRow(pipeline: Boolean, onPipeline: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ChoiceChip(
            text = "🧱 3단 인식→번역→읽기",
            selected = pipeline,
            onClick = { onPipeline(true) },
            modifier = Modifier.weight(1f),
            height = 36.dp,
            fontSize = 11.sp,
            horizontalPadding = 4.dp,
        )
        ChoiceChip(
            text = "👥 실시간",
            selected = !pipeline,
            onClick = { onPipeline(false) },
            modifier = Modifier.weight(1f),
            height = 36.dp,
            fontSize = 11.sp,
            horizontalPadding = 4.dp,
        )
    }
}

/**
 * 👥 동시대화통역: the language of each earbud's wearer.
 *
 * 1.0.5 let the fifth chip wrap onto a row of its own under each ear, which read as a mistake. Each
 * ear is now a compact card: the ear and its chosen language on one header line, and the five
 * languages on a 3 + 2 grid of equal cells.
 */
@Composable
private fun DualEarLanguageCards(
    left: ConversationLanguage,
    right: ConversationLanguage,
    onLeft: (ConversationLanguage) -> Unit,
    onRight: (ConversationLanguage) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        EarLanguageCard(
            tag = "L",
            ear = "왼쪽 귀",
            selected = left,
            onSelect = onLeft,
            accent = EarPalette.Primary,
            accentSoft = EarPalette.PrimarySoft,
        )
        EarLanguageCard(
            tag = "R",
            ear = "오른쪽 귀",
            selected = right,
            onSelect = onRight,
            accent = EarPalette.Teal,
            accentSoft = EarPalette.TealSoft,
        )
    }
}

@Composable
private fun EarLanguageCard(
    tag: String,
    ear: String,
    selected: ConversationLanguage,
    onSelect: (ConversationLanguage) -> Unit,
    accent: Color,
    accentSoft: Color,
) {
    val languages = ConversationLanguage.entries
    val rows = gridRows(languages, columns = 3)
    SurfaceCard(modifier = Modifier.fillMaxWidth(), radius = 14.dp) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(22.dp).clip(CircleShape).background(accent),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = tag,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = ear,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = EarPalette.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            Pill(
                text = selected.chip,
                background = accentSoft,
                foreground = accent,
                fontSize = 11.sp,
            )
        }
        EvenChipGrid(rows = rows, columns = 3) { language, cellModifier ->
            ChoiceChip(
                text = language.chip,
                selected = selected == language,
                onClick = { onSelect(language) },
                modifier = cellModifier,
                height = 34.dp,
                fontSize = 11.sp,
                accent = accent,
                accentSoft = accentSoft,
                horizontalPadding = 2.dp,
            )
        }
        Spacer(Modifier.height(10.dp))
    }
}

// ── the big button and the status line ───────────────────────────────────────────────────────

/** The one action of the screen, 62 dp tall with the depth of a physical key. */
@Composable
private fun StartButton(
    mode: AssistantMode,
    running: Boolean,
    busy: Boolean,
    pipeline: Boolean = true,
    onToggle: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    val brush = when {
        running -> Brush.horizontalGradient(listOf(Color(0xFFDC2626), Color(0xFFF26B5E)))
        else -> Brush.horizontalGradient(listOf(EarPalette.Primary, Color(0xFF3E6DF3)))
    }
    val label = when {
        running && mode == AssistantMode.ASSISTANT -> "⏹  AI 비서 중지"
        running && mode == AssistantMode.DUAL_EAR && pipeline -> "⏹  3단 통역 중지"
        running && mode == AssistantMode.DUAL_EAR -> "⏹  동시대화통역 중지"
        running -> "⏹  실시간 동시통역 중지"
        busy -> "연결 중…"
        mode == AssistantMode.ASSISTANT -> "🤖  AI 비서 시작"
        mode == AssistantMode.DUAL_EAR && pipeline -> "🧱  3단 통역 시작"
        mode == AssistantMode.DUAL_EAR -> "👥  동시대화통역 시작"
        else -> "🎧  실시간 동시통역 시작"
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(62.dp)
            .shadow(
                elevation = 8.dp,
                shape = shape,
                ambientColor = Color(0x33204ED8),
                spotColor = Color(0x40204ED8),
            )
            .clip(shape)
            .background(brush)
            .clickable(role = Role.Button) { onToggle() },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** "꺼짐 · Gemini" on the left, the settings entry on the right. */
@Composable
private fun StatusRow(status: String, running: Boolean, onSettings: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(if (running) EarPalette.Live else EarPalette.BorderStrong),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = status,
            fontSize = 12.sp,
            color = EarPalette.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .background(EarPalette.Surface)
                .border(1.dp, EarPalette.Border, CircleShape)
                .clickable(role = Role.Button) { onSettings() }
                .padding(horizontal = 11.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("⚙️  설정", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = EarPalette.TextSecondary)
        }
    }
}

// ── transcript ───────────────────────────────────────────────────────────────────────────────

@Composable
private fun CaptionList(state: InterpreterController.UiState, modifier: Modifier) {
    val listState = rememberLazyListState()
    val live = state.original.isNotBlank() || state.translation.isNotBlank()
    val rows = state.history.size + if (live) 1 else 0
    val shape = RoundedCornerShape(18.dp)

    LaunchedEffect(rows) {
        if (rows > 0) runCatching { listState.animateScrollToItem(rows - 1) }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(EarPalette.Surface)
            .border(1.dp, EarPalette.Border, shape),
    ) {
        if (rows == 0) {
            EmptyTranscript(state.mode)
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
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

/** The empty transcript: a soft icon and the one sentence that explains the mode. */
@Composable
private fun EmptyTranscript(mode: AssistantMode) {
    Box(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier.size(52.dp).clip(CircleShape).background(EarPalette.PrimarySoft),
                contentAlignment = Alignment.Center,
            ) {
                Text(mode.emoji, fontSize = 22.sp)
            }
            Text(
                text = when (mode) {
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
                fontSize = 13.sp,
                lineHeight = 20.sp,
                color = EarPalette.TextTertiary,
                textAlign = TextAlign.Center,
            )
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
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (original.isNotBlank()) {
            if (mode == AssistantMode.ASSISTANT) {
                Pill(
                    text = "내 말",
                    background = EarPalette.SurfaceMuted,
                    foreground = EarPalette.TextTertiary,
                    fontSize = 10.sp,
                )
            }
            Text(
                text = original,
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = EarPalette.TextSecondary,
            )
        }
        if (translation.isNotBlank()) {
            if (mode == AssistantMode.ASSISTANT) {
                Pill(
                    text = "AI 답변",
                    background = EarPalette.TealSoft,
                    foreground = EarPalette.TealInk,
                    fontSize = 10.sp,
                )
            }
            Text(
                text = translation,
                fontSize = if (live) 23.sp else 20.sp,
                lineHeight = if (live) 32.sp else 29.sp,
                fontWeight = FontWeight.Bold,
                color = if (live) EarPalette.Primary else EarPalette.TextPrimary,
            )
        } else if (live) {
            Text(
                text = if (mode == AssistantMode.ASSISTANT) "답변 준비 중…" else "통역 중…",
                fontSize = 17.sp,
                color = EarPalette.TextTertiary,
            )
        }
    }
}

// ── 내 말 통역하기 ────────────────────────────────────────────────────────────────────────────

/**
 * The four partner languages and the push-to-talk button.
 *
 * 1.0.5 scrolled this row horizontally, so "필리핀어" was half outside the card. The four chips now
 * share the row equally with `weight(1f)`, which also lines their left and right edges up with the
 * card and with the button under them.
 */
@Composable
private fun PttCard(
    state: InterpreterController.UiState,
    onPtt: () -> Unit,
    onReplayPtt: () -> Unit,
    onMyTarget: (PartnerLanguage) -> Unit,
) {
    SurfaceCard(modifier = Modifier.fillMaxWidth(), radius = 16.dp) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PartnerLanguage.PTT_CHIPS.forEach { language ->
                    ChoiceChip(
                        text = "${language.flag} ${language.label}",
                        selected = state.myTarget == language,
                        onClick = { onMyTarget(language) },
                        modifier = Modifier.weight(1f),
                        height = 36.dp,
                        fontSize = 12.sp,
                        horizontalPadding = 2.dp,
                    )
                }
            }
            val shape = RoundedCornerShape(14.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .clip(shape)
                    .background(EarPalette.PrimarySoft)
                    .border(1.dp, EarPalette.Primary.copy(alpha = 0.35f), shape)
                    .clickable(enabled = !state.pttBusy, role = Role.Button) { onPtt() },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = when {
                        state.pttRecording -> "🔴 녹음 중… 다시 누르면 번역"
                        state.pttBusy -> "번역하는 중…"
                        else -> "🗣️ 내 말 통역하기 (한국어 → ${state.myTarget.label})"
                    },
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (state.pttBusy && !state.pttRecording) EarPalette.TextTertiary else EarPalette.Primary,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = if (state.pttRecording) {
                    "🎙 ${state.pttMicLabel}로 녹음 중"
                } else {
                    "🎙 ${state.pttMicLabel} 사용 — 이어폰이 연결되면 이어폰 마이크로 녹음합니다"
                },
                fontSize = 10.5.sp,
                lineHeight = 15.sp,
                color = EarPalette.TextTertiary,
            )
            if (state.pttRecording) {
                LinearProgressIndicator(
                    progress = { (state.micLevel * 3f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
                    color = EarPalette.Primary,
                    trackColor = EarPalette.PrimarySoft,
                )
            }
            val translation = state.pttTranslation
            if (translation != null) {
                HorizontalDivider(color = EarPalette.Border)
                Text(
                    text = translation,
                    fontSize = 20.sp,
                    lineHeight = 28.sp,
                    fontWeight = FontWeight.Bold,
                    color = EarPalette.TealInk,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    state.pttOriginal?.let {
                        Text(
                            text = "내 말: $it",
                            fontSize = 11.5.sp,
                            color = EarPalette.TextTertiary,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    TextButton(onClick = onReplayPtt) {
                        Text("다시 듣기", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Text(
                    text = "상대에게 들려주려면 폰 스피커로 재생됩니다.",
                    fontSize = 10.5.sp,
                    color = EarPalette.TextTertiary,
                )
            }
        }
    }
}

// ── AI 비서 ──────────────────────────────────────────────────────────────────────────────────

/** The typed question box: an alternative to speaking in the AI 비서 mode. */
@Composable
private fun AskCard(state: InterpreterController.UiState, onAsk: (String) -> Unit) {
    var question by remember { mutableStateOf("") }
    SurfaceCard(modifier = Modifier.fillMaxWidth(), radius = 16.dp) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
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
                    modifier = Modifier.height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                ) { Text("보내기", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold) }
            }
            Text(
                text = if (state.running) {
                    "말로 물어봐도 됩니다. 답은 이어폰으로 들립니다."
                } else {
                    "보내면 AI 비서가 켜지고, 답은 이어폰으로 들립니다."
                },
                fontSize = 10.5.sp,
                color = EarPalette.TextTertiary,
            )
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
    val busy = state.capturingPhoto || state.analyzing || state.photoPreview != null || state.lens
    SurfaceCard(modifier = Modifier.fillMaxWidth(), radius = 16.dp) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onAskPhoto,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = EarPalette.Primary,
                    contentColor = Color.White,
                ),
            ) {
                if (state.capturingPhoto && !state.analyzing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(17.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("스마트폰으로 찍는 중…", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                } else {
                    Text("📸  지금 보는 것 (렌즈 번역)", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
            val outlineShape = RoundedCornerShape(14.dp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(outlineShape)
                    .background(EarPalette.TealSoft)
                    .border(1.dp, EarPalette.Teal.copy(alpha = 0.35f), outlineShape)
                    .clickable(enabled = !busy, role = Role.Button) { onAnalyzePhoto() },
                contentAlignment = Alignment.Center,
            ) {
                if (state.analyzing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = EarPalette.Teal,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("정밀 분석 중…", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = EarPalette.TealInk)
                } else {
                    Text(
                        "🔍  정밀 사진 분석 (글자·가격 정확히)",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EarPalette.TealInk,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                "📸는 카메라에 비친 글자 위에 한국어를 바로 겹쳐 보여 주고, 그 화면의 📷으로 AI에게 물을 수 있습니다. 🔍는 고성능 비전 모델이 정확히 읽어 줍니다.",
                fontSize = 10.5.sp,
                lineHeight = 15.sp,
                color = EarPalette.TextTertiary,
            )
            if (!cameraGranted) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "📷 카메라 권한이 필요합니다",
                        fontSize = 11.sp,
                        color = EarPalette.Danger,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onRequestCamera) { Text("권한 허용", fontSize = 12.sp) }
                }
            }
        }
    }
}

/**
 * Card 2: the six one-touch modes the photo prompts follow, on the two-line grid of 1.0.8.
 *
 * The two question styles keep the half-width cell they had in 1.0.6; the four languages share a
 * quarter each under them, so 영어·일본어·중국어·필리핀어 all fit without a scroll and without a
 * truncated chip on a 360 dp phone. A 320 dp phone halves that quarter cell, so there the four
 * languages lose the flag and keep the name — the same rule the top tab pill already follows.
 */
@Composable
private fun OneTouchCard(selected: OneTouchMode, onMode: (OneTouchMode) -> Unit) {
    SurfaceCard(modifier = Modifier.fillMaxWidth(), radius = 16.dp) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Caption("원터치 모드")
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(13.dp))
                    .background(EarPalette.SurfaceMuted)
                    .padding(3.dp),
            ) {
                // 300 dp of card content is where "🇵🇭 필리핀어" at 11 sp stops fitting a quarter.
                val withEmoji = maxWidth >= 300.dp
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    oneTouchRows().forEachIndexed { index, row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            row.forEach { mode ->
                                OneTouchCell(
                                    text = if (index == 0 || withEmoji) mode.chip else mode.label,
                                    selected = selected == mode,
                                    onClick = { onMode(mode) },
                                    modifier = Modifier.weight(1f),
                                    // The four-language line has half the width of the two-chip line.
                                    fontSize = if (index == 0) 12.sp else 11.sp,
                                    horizontalPadding = if (index == 0) 4.dp else 2.dp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** One cell of the 원터치 모드 grid: the selected one is the white, slightly raised segment. */
@Composable
private fun OneTouchCell(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 12.sp,
    horizontalPadding: Dp = 4.dp,
) {
    Box(
        modifier = modifier
            .height(34.dp)
            .then(
                if (selected) Modifier.shadow(1.dp, RoundedCornerShape(10.dp)) else Modifier,
            )
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) EarPalette.Surface else Color.Transparent)
            .clickable(role = Role.RadioButton) { onClick() }
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = fontSize,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) EarPalette.Primary else EarPalette.TextSecondary,
        )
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
    SurfaceCard(modifier = Modifier.fillMaxWidth(), radius = 16.dp) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Caption("최근 사진")
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                bitmap?.let { image ->
                    Image(
                        bitmap = image,
                        contentDescription = "스마트폰 카메라로 찍은 최근 사진",
                        modifier = Modifier
                            .width(86.dp)
                            .height(64.dp)
                            .clip(RoundedCornerShape(10.dp)),
                        contentScale = ContentScale.Crop,
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "${state.photoWidth} × ${state.photoHeight}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EarPalette.TextPrimary,
                    )
                    Text(
                        photoAge(state.photoAt),
                        fontSize = 11.sp,
                        color = EarPalette.TextTertiary,
                    )
                }
                val shape = CircleShape
                Box(
                    modifier = Modifier
                        .clip(shape)
                        .background(EarPalette.TealSoft)
                        .clickable(enabled = !state.capturingPhoto && !state.analyzing, role = Role.Button) { onAnalyze() }
                        .padding(horizontal = 11.dp, vertical = 6.dp),
                ) {
                    Text("🔍 다시 분석", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = EarPalette.TealInk)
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
    SurfaceCard(
        modifier = Modifier.fillMaxWidth(),
        color = EarPalette.TealSoft,
        borderColor = EarPalette.Teal.copy(alpha = 0.25f),
        radius = 16.dp,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "🔍 정밀 분석",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = EarPalette.TealInk,
                )
                Spacer(Modifier.weight(1f))
                model?.takeIf { it.isNotBlank() }?.let {
                    Text(it, fontSize = 10.sp, color = EarPalette.Teal.copy(alpha = 0.8f))
                }
            }
            when {
                analyzing -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = EarPalette.Teal,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("사진을 찍어 정확히 분석하는 중…", fontSize = 12.5.sp, color = EarPalette.TealInk)
                }
                error != null -> Text(error, fontSize = 12.5.sp, color = EarPalette.Danger)
                text != null -> {
                    Text(
                        text,
                        fontSize = 15.5.sp,
                        lineHeight = 23.sp,
                        fontWeight = FontWeight.Medium,
                        color = EarPalette.TextPrimary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onRepeat,
                            modifier = Modifier.height(42.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = EarPalette.Teal,
                                contentColor = Color.White,
                            ),
                        ) { Text("🔊 다시 듣기", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold) }
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier.height(42.dp),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, EarPalette.Teal.copy(alpha = 0.4f)),
                        ) { Text("닫기", fontSize = 12.5.sp, color = EarPalette.TealInk) }
                    }
                }
            }
        }
    }
}

/** The one sentence that explains why both people share a microphone, in the dual-ear mode. */
@Composable
private fun DualEarGuideCard(state: InterpreterController.UiState) {
    SurfaceCard(
        modifier = Modifier.fillMaxWidth(),
        color = EarPalette.PrimarySoft,
        borderColor = EarPalette.Primary.copy(alpha = 0.18f),
        radius = 16.dp,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "L ${state.leftLanguage.label}  ↔  R ${state.rightLanguage.label}",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = EarPalette.Primary,
            )
            Text(
                text = if (state.pipeline) {
                    "블루투스 규격상 마이크는 스마트폰 마이크(1개)로 함께 듣고, " +
                        "문장이 끝나면 AI가 언어를 판단해 번역한 뒤 상대방 귀에만 읽어 줍니다. " +
                        "문장마다 1초쯤 늦지만 AI가 딴말을 섞지 않습니다. 번갈아 말씀하세요."
                } else {
                    "블루투스 규격상 마이크는 스마트폰 마이크(1개)로 함께 듣고, " +
                        "AI가 언어를 구분해 왼쪽(L)과 오른쪽(R) 귀로 각각 번역해 들려줍니다. " +
                        "번갈아 말씀하세요."
                },
                fontSize = 10.5.sp,
                lineHeight = 15.sp,
                color = EarPalette.TextSecondary,
            )
        }
    }
}

@Composable
private fun ErrorCard(message: String, onDismiss: () -> Unit) {
    SurfaceCard(
        modifier = Modifier.fillMaxWidth(),
        color = EarPalette.DangerSoft,
        borderColor = EarPalette.Danger.copy(alpha = 0.2f),
        radius = 14.dp,
    ) {
        // 1.0.11: the quota sentence is two lines long, so the message gets the full card width
        // (the 닫기 button no longer squeezes it) and scrolls inside the card if a very long error
        // ever comes in, instead of running off the bottom of a screen that cannot scroll.
        Column(modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 2.dp)) {
            Text(
                text = message,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = Color(0xFF7F1D1D),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
                    .verticalScroll(rememberScrollState()),
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    onClick = onDismiss,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                ) {
                    Text("닫기", fontSize = 12.sp)
                }
            }
        }
    }
}

// ── settings ─────────────────────────────────────────────────────────────────────────────────

/** Settings: engine, keys and their check, model, voice, and the language of my own speech. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsSheet(
    prefs: EarPrefs,
    listen: ListenLanguage,
    myTarget: PartnerLanguage,
    onListen: (ListenLanguage) -> Unit,
    onMyTarget: (PartnerLanguage) -> Unit,
    situation: SituationPreset,
    onSituation: (SituationPreset) -> Unit,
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
        Text("설정", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = EarPalette.TextPrimary)

        // 1.0.17: how sensitive the microphone is. On (the default) the gate follows the room and
        // lifts soft speech, so a partner answering quietly is still translated. Off restores the
        // fixed 1.0.12 threshold exactly.
        var smallVoice by remember { mutableStateOf(prefs.smallVoice) }
        SurfaceCard(radius = 14.dp) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "🔉 작은 목소리도 잡기",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EarPalette.TextPrimary,
                    )
                    Text(
                        "켜면 조용한 방이나 작게 말하는 상대의 소리까지 잡아 통역합니다. " +
                            "끄면 예전(1.0.12)의 고정 음량 기준으로 돌아갑니다.",
                        fontSize = 10.5.sp,
                        lineHeight = 15.sp,
                        color = EarPalette.TextTertiary,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                Spacer(Modifier.width(10.dp))
                Switch(
                    checked = smallVoice,
                    onCheckedChange = { checked ->
                        smallVoice = checked
                        prefs.smallVoice = checked
                    },
                )
            }
        }

        FlowRowLabel("AI 엔진")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AiEngine.entries.forEach { candidate ->
                ChoiceChip(
                    text = candidate.label,
                    selected = engine == candidate,
                    onClick = {
                        engine = candidate
                        prefs.engine = candidate
                        checkMessage = null
                    },
                    height = 36.dp,
                    fontSize = 12.5.sp,
                    horizontalPadding = 14.dp,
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
                    shape = RoundedCornerShape(12.dp),
                ) { Text(if (checking) "확인 중…" else "키 확인", fontSize = 13.sp) }
                TextButton(onClick = onClose) { Text("닫기", fontSize = 13.sp) }
            }

            checkMessage?.let { message ->
                Text(message, fontSize = 12.sp, color = EarPalette.TextSecondary)
            }

            // 1.0.10: the way to the real number, right under the key and its 확인/닫기 row.
            BalanceLinksCard()

            FlowRowLabel("실시간 모델")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                EarPrefs.GEMINI_MODELS.forEach { candidate ->
                    ChoiceChip(
                        text = candidate,
                        selected = geminiModel == candidate,
                        onClick = {
                            geminiModel = candidate
                            prefs.geminiModel = candidate
                        },
                        height = 34.dp,
                        fontSize = 11.5.sp,
                        horizontalPadding = 12.dp,
                    )
                }
            }
            FlowRowLabel("목소리 (한국어)")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                EarPrefs.GEMINI_VOICES.forEach { candidate ->
                    ChoiceChip(
                        text = candidate,
                        selected = geminiVoice == candidate,
                        onClick = {
                            geminiVoice = candidate
                            prefs.geminiVoice = candidate
                        },
                        height = 34.dp,
                        fontSize = 11.5.sp,
                        horizontalPadding = 12.dp,
                    )
                }
            }
            Text(
                "Gemini 무료 등급으로도 실시간 통역을 쓸 수 있습니다.",
                fontSize = 10.5.sp,
                color = EarPalette.TextTertiary,
            )
        } else {
            KeyField(
                title = "OpenAI (ChatGPT) API 키",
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
                    shape = RoundedCornerShape(12.dp),
                ) { Text(if (checking) "확인 중…" else "키 확인", fontSize = 13.sp) }
                TextButton(onClick = onClose) { Text("닫기", fontSize = 13.sp) }
            }

            checkMessage?.let { message ->
                Text(message, fontSize = 12.sp, color = EarPalette.TextSecondary)
            }

            BalanceLinksCard()

            FlowRowLabel("실시간 모델")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                EarPrefs.OPENAI_MODELS.forEach { candidate ->
                    ChoiceChip(
                        text = candidate,
                        selected = openAiModel == candidate,
                        onClick = {
                            openAiModel = candidate
                            prefs.openAiModel = candidate
                        },
                        height = 34.dp,
                        fontSize = 11.5.sp,
                        horizontalPadding = 12.dp,
                    )
                }
            }
            FlowRowLabel("목소리 (한국어)")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                EarPrefs.OPENAI_VOICES.forEach { candidate ->
                    ChoiceChip(
                        text = candidate,
                        selected = openAiVoice == candidate,
                        onClick = {
                            openAiVoice = candidate
                            prefs.openAiVoice = candidate
                        },
                        height = 34.dp,
                        fontSize = 11.5.sp,
                        horizontalPadding = 12.dp,
                    )
                }
            }
            Text(
                "OpenAI 실시간 모델은 유료 키에 소액 충전이 필요합니다.",
                fontSize = 10.5.sp,
                color = EarPalette.TextTertiary,
            )
        }

        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = EarPalette.Border)

        FlowRowLabel("상대 말 → 한국어")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ListenLanguage.entries.forEach { candidate ->
                ChoiceChip(
                    text = candidate.chip,
                    selected = listen == candidate,
                    onClick = { onListen(candidate) },
                    height = 34.dp,
                    fontSize = 11.5.sp,
                    horizontalPadding = 12.dp,
                )
            }
        }

        FlowRowLabel("내 말 → 상대 언어")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PartnerLanguage.entries.forEach { candidate ->
                ChoiceChip(
                    text = "${candidate.flag} ${candidate.label}",
                    selected = myTarget == candidate,
                    onClick = { onMyTarget(candidate) },
                    height = 34.dp,
                    fontSize = 11.5.sp,
                    horizontalPadding = 12.dp,
                )
            }
        }

        FlowRowLabel("상황 힌트")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SituationPreset.entries.forEach { candidate ->
                ChoiceChip(
                    text = candidate.fullChip,
                    selected = situation == candidate,
                    onClick = { onSituation(candidate) },
                    height = 34.dp,
                    fontSize = 11.5.sp,
                    horizontalPadding = 12.dp,
                )
            }
        }
        Text(
            "고른 상황에 맞는 단어로 통역합니다. 들리지 않은 말은 지어내지 않습니다.",
            fontSize = 10.5.sp,
            color = EarPalette.TextTertiary,
        )

        Button(
            onClick = onClose,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(14.dp),
        ) { Text("닫기", fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
    }
}

@Composable
private fun FlowRowLabel(text: String) {
    Text(
        text = text,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        color = EarPalette.TextTertiary,
        letterSpacing = 0.3.sp,
        modifier = Modifier.padding(top = 4.dp),
    )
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
        shape = RoundedCornerShape(12.dp),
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

// ── 🌐 공식 잔액 확인 (1.0.10) ──────────────────────────────────────────────────

/** Where each provider's own billing page lives: the only place the real number is. */
private const val GEMINI_BILLING_URL = "https://aistudio.google.com/spend"
private const val OPENAI_BILLING_URL =
    "https://platform.openai.com/settings/organization/billing/overview"

/** The balance page opens in whatever the phone uses for links, like any other link. */
private fun openBillingPage(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }
}

/**
 * The two official balance pages, and nothing else. Neither provider hands the remaining credit
 * to an ordinary API key, so instead of guessing it the app opens the page where the real number
 * is: Gemini's AI Studio spend page and OpenAI's billing overview.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BalanceLinksCard() {
    val context = LocalContext.current
    SurfaceCard(radius = 16.dp) {
        FlowRow(
            modifier = Modifier.padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BalanceLinkButton(text = "🌐 Gemini 잔액 확인") {
                openBillingPage(context, GEMINI_BILLING_URL)
            }
            BalanceLinkButton(text = "🌐 OpenAI 잔액 확인") {
                openBillingPage(context, OPENAI_BILLING_URL)
            }
        }
    }
}

/** One button of the balance row: white, 1dp border, the quiet outline of the 1.0.6 settings. */
@Composable
private fun BalanceLinkButton(
    text: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(38.dp),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, EarPalette.Border),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = EarPalette.TextPrimary),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
    ) {
        Text(
            text = text,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}
