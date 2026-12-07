package com.parkjunuk.eartranslator.ui

import androidx.activity.compose.BackHandler
import androidx.camera.view.PreviewView
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.parkjunuk.eartranslator.lens.LensBubble
import com.parkjunuk.eartranslator.lens.LensEngineKind
import com.parkjunuk.eartranslator.lens.LensFrame
import com.parkjunuk.eartranslator.lens.LensGeometry
import com.parkjunuk.eartranslator.lens.LensModelState
import com.parkjunuk.eartranslator.lens.LensPane
import com.parkjunuk.eartranslator.lens.LensSource
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * 🔤 렌즈 모드: the phone camera's live picture with the Korean translation of every sign, menu and
 * label laid over the words themselves — the way Google Translate's camera reads a menu abroad.
 *
 * 1.0.16 opened the viewfinder only to take a picture and wait for the AI's answer. Here the
 * picture is the result: CameraX's [PreviewView] fills the window, an [com.parkjunuk.eartranslator.lens.LensSession]
 * analyzes about three frames a second on the phone (ML Kit, no API key, no Gemini call), and this
 * composable draws each translated block over its own place in the picture.
 *
 * The alignment is arithmetic, not luck: the session publishes each block in the *upright picture's*
 * coordinates, and [LensGeometry.toView] applies the same `FILL_CENTER` crop the [PreviewView] below
 * applies to the same 4:3 field of view. That is why the overlay must stay a plain picture + canvas:
 * anything that reshapes or re-crops the preview (a fixed aspect box, a zoom, a rotation of its own)
 * would move the text away from the words it translates.
 *
 * The controls are the lens's own, kept minimal over a bright street:
 *  - top: ✕ 닫기, the source language and its detected badge, ⏸ 정지 / ▶ 재개, 🔦 조명;
 *  - bottom: the four source chips (🇯🇵 일본어 · 🇺🇸 영어 · 🇵🇭 필리핀어 · 🌐 언어 감지), the
 *    원문/번역 switch, and `📷 이 장면 물어보기` — the old photo question, kept as a button inside
 *    the lens instead of replacing it;
 *  - a tap anywhere on the picture focuses that spot.
 */
@Composable
internal fun LensOverlay(
    ready: Boolean,
    error: String?,
    hasFlash: Boolean,
    torchOn: Boolean,
    paused: Boolean,
    source: LensSource,
    engine: LensEngineKind,
    detected: String?,
    showOriginal: Boolean,
    status: String?,
    model: LensModelState,
    notice: String?,
    wifiOnly: Boolean,
    googleKeyPresent: Boolean,
    frame: LensFrame?,
    shooting: Boolean,
    token: Long,
    onAttach: (PreviewView, LifecycleOwner) -> Unit,
    onFocus: (Float, Float) -> Unit,
    onTorch: () -> Unit,
    onPause: () -> Unit,
    onSource: (LensSource) -> Unit,
    onEngine: (LensEngineKind) -> Unit,
    onToggleText: () -> Unit,
    onAskScene: () -> Unit,
    onClose: () -> Unit,
    onRetry: () -> Unit,
    onRetryModel: () -> Unit,
    onWifiOnly: (Boolean) -> Unit,
    onSaveGoogleKey: (String) -> Unit,
    onRotate: () -> Unit,
) {
    val attach by rememberUpdatedState(onAttach)
    val focus by rememberUpdatedState(onFocus)
    val density = LocalDensity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showSettings by remember { mutableStateOf(false) }

    // A turn of the phone re-aims the analyzer: the analyzed frames must follow the display's
    // rotation, or every box slides off the words after the phone is turned.
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    LaunchedEffect(configuration.orientation, configuration.screenWidthDp, configuration.screenHeightDp) {
        onRotate()
    }

    // Back closes the lens like ✕, but never while the still for 📷 is being taken.
    BackHandler(enabled = true) {
        if (!shooting) onClose()
    }

    if (showSettings) {
        LensSettingsDialog(
            engine = engine,
            model = model,
            wifiOnly = wifiOnly,
            googleKeyPresent = googleKeyPresent,
            onEngine = onEngine,
            onWifiOnly = onWifiOnly,
            onRetryModel = onRetryModel,
            onSaveGoogleKey = onSaveGoogleKey,
            onClose = { showSettings = false },
        )
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clipToBounds(),
    ) {
        // The picture. FILL_CENTER, the same crop rule the boxes are mapped with.
        key(token) {
            AndroidView(
                factory = { viewContext ->
                    PreviewView(viewContext).apply {
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        awaitAttach { attach(this, lifecycleOwner) }
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Where the user tapped to focus: a short white ring, as in the viewfinder.
        var focusPoint by remember { mutableStateOf<Offset?>(null) }
        var focusTick by remember { mutableIntStateOf(0) }
        LaunchedEffect(focusTick) {
            if (focusPoint != null) {
                delay(1_100)
                focusPoint = null
            }
        }

        // The aiming surface: swallows touches so the screen under the lens never sees one, and
        // turns every tap into a focus point.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(ready, token) {
                    detectTapGestures { point ->
                        if (ready && size.width > 0 && size.height > 0 && !paused) {
                            focusPoint = point
                            focusTick++
                            focus(point.x / size.width, point.y / size.height)
                        }
                    }
                },
        )

        // The translations, drawn over the words they belong to.
        val viewWidth = constraints.maxWidth.toFloat()
        val viewHeight = constraints.maxHeight.toFloat()
        LensTextLayer(
            frame = frame,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            showOriginal = showOriginal,
            enabled = ready && error == null,
        )

        focusPoint?.let { point ->
            val ring = 34.dp
            val ringPx = with(density) { ring.toPx() }
            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (point.x - ringPx / 2f).roundToInt(),
                            (point.y - ringPx / 2f).roundToInt(),
                        )
                    }
                    .size(ring)
                    .border(2.dp, Color.White.copy(alpha = 0.85f), CircleShape),
            )
        }

        // Dark scrims so white text and controls stay readable over a sunlit street.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(150.dp)
                .align(Alignment.TopCenter)
                .background(Color.Black.copy(alpha = 0.42f)),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(250.dp)
                .align(Alignment.BottomCenter)
                .background(Color.Black.copy(alpha = 0.60f)),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            // ── top ───────────────────────────────────────────────────────────────────────
            Row(verticalAlignment = Alignment.CenterVertically) {
                RoundLightButton(text = "✕", description = "렌즈 닫기") {
                    if (!shooting) onClose()
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "🔤 렌즈 번역",
                        color = Color.White,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = if (paused) {
                            "일시 정지 · ▶ 를 누르면 다시 읽습니다"
                        } else {
                            "${source.chip} → 🇰🇷 한국어 · ${engine.short}"
                        },
                        color = Color(0xFFCBD5E1),
                        fontSize = 11.5.sp,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                if (detected != null && source == LensSource.AUTO) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFF0D9488))
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = detected,
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                }
                RoundLightButton(text = "⚙", description = "렌즈 번역 설정") { showSettings = true }
                Spacer(Modifier.width(8.dp))
                RoundLightButton(
                    text = if (paused) "▶" else "⏸",
                    description = if (paused) "다시 읽기" else "일시 정지",
                ) { onPause() }
                if (hasFlash) {
                    Spacer(Modifier.width(8.dp))
                    RoundLightButton(
                        text = "🔦",
                        description = if (torchOn) "조명 끄기" else "조명 켜기",
                        active = torchOn,
                    ) { onTorch() }
                }
            }

            Spacer(Modifier.weight(1f))

            // ── what the lens is doing ────────────────────────────────────────────────────
            if (error != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xCC101828))
                        .padding(18.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(error, color = Color.White, fontSize = 13.5.sp, textAlign = TextAlign.Center)
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedLightButton("다시 시도", onRetry)
                            OutlinedLightButton("닫기", onClose)
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            } else if (!ready) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xCC101828))
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(17.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text("카메라 여는 중…", color = Color.White, fontSize = 13.5.sp)
                }
                Spacer(Modifier.height(12.dp))
            } else {
                // ── the translation model of ⚡ 빠른 번역 ─────────────────────────────────
                if (model.phase != LensModelState.Phase.IDLE) {
                    ModelCard(
                        model = model,
                        wifiOnly = wifiOnly,
                        onRetry = onRetryModel,
                        onWifiOnly = onWifiOnly,
                    )
                    Spacer(Modifier.height(10.dp))
                }
                // ── one line about the cloud engine, when it is not answering as asked ────
                notice?.let { line ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xCC101828))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("⚠️", fontSize = 11.sp)
                        Spacer(Modifier.width(8.dp))
                        Text(line, color = Color(0xFFFDE68A), fontSize = 11.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                }
                if (status != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xCC101828))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (paused) {
                            Text("⏸", color = Color.White, fontSize = 12.sp)
                        } else {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                                color = Color.White,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(status, color = Color.White, fontSize = 11.5.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                }
            }

            // ── 원문 / 번역 ───────────────────────────────────────────────────────────────
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(11.dp))
                        .background(Color.White.copy(alpha = 0.12f))
                        .padding(3.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        TextModeCell("번역", !showOriginal) { if (showOriginal) onToggleText() }
                        TextModeCell("원문", showOriginal) { if (!showOriginal) onToggleText() }
                    }
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    text = if (showOriginal) "읽은 글자 그대로 보기" else "읽은 글자를 한국어로",
                    color = Color(0xFFCBD5E1),
                    fontSize = 11.sp,
                )
            }
            Spacer(Modifier.height(8.dp))

            // ── how the frame is translated ──────────────────────────────────────────────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(13.dp))
                    .background(Color.White.copy(alpha = 0.10f))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                LensEngineKind.CHIPS.forEach { chip ->
                    val selected = chip == engine
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(32.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) Color.White else Color.Transparent)
                            .clickable {
                                if (chip.selectable) onEngine(chip) else showSettings = true
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = chip.label,
                            fontSize = 10.5.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            color = when {
                                selected -> EarPalette.Primary
                                chip.selectable -> Color(0xFFE2E8F0)
                                else -> Color(0xFF94A3B8)
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(7.dp))

            // ── the four source languages ────────────────────────────────────────────────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(13.dp))
                    .background(Color.White.copy(alpha = 0.10f))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                LensSource.CHIPS.forEach { chip ->
                    val selected = chip == source
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(34.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) Color.White else Color.Transparent)
                            .clickable { onSource(chip) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = when (chip) {
                                LensSource.FILIPINO -> "🇵🇭 필리핀어"
                                LensSource.AUTO -> "🌐 언어감지"
                                else -> chip.chip
                            },
                            fontSize = if (chip == LensSource.AUTO) 10.sp else 10.5.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            color = if (selected) EarPalette.Primary else Color(0xFFE2E8F0),
                        )
                    }
                }
            }
            Spacer(Modifier.height(9.dp))

            Button(
                onClick = onAskScene,
                enabled = ready && !shooting && error == null,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(15.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = EarPalette.Primary,
                    contentColor = Color.White,
                    disabledContainerColor = Color(0xFF334155),
                    disabledContentColor = Color(0xFFCBD5E1),
                ),
            ) {
                if (shooting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(17.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("사진 찍는 중…", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                } else {
                    Text("📷 이 장면 물어보기", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }
            Text(
                text = "비추는 동안 글자 위에 한국어가 겹쳐 나옵니다 · 화면을 탭하면 초점",
                color = Color(0xFFE2E8F0),
                fontSize = 10.5.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 7.dp),
            )
        }
    }
}

/**
 * Draws every block of [frame] over its own place in the picture.
 *
 * Measuring text is done here in the composition and remembered per frame, so the canvas — which
 * Compose redraws at the display's own rate — only draws what was already measured. Text that grew
 * out of its box (Korean is usually wider than Japanese) may use up to three lines and its own
 * background, but never leaves the screen.
 */
@Composable
private fun LensTextLayer(
    frame: LensFrame?,
    viewWidth: Float,
    viewHeight: Float,
    showOriginal: Boolean,
    enabled: Boolean,
) {
    if (!enabled || frame == null || frame.items.isEmpty() ||
        viewWidth <= 0f || viewHeight <= 0f
    ) {
        return
    }
    val measurer: TextMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val pane = remember(frame.width, frame.height) { LensPane(frame.width, frame.height) }

    data class Painted(
        val background: androidx.compose.ui.geometry.Rect,
        val layout: androidx.compose.ui.text.TextLayoutResult,
        val dim: Boolean,
    )

    val painted = remember(frame, viewWidth, viewHeight, showOriginal, pane) {
        frame.items.mapNotNull { item ->
            val box = LensGeometry.toView(item.box, pane, viewWidth, viewHeight).ordered()
            if (box.isEmpty) return@mapNotNull null
            // A box the crop pushed mostly off screen has no words to point at.
            if (LensGeometry.visibleFraction(box, viewWidth, viewHeight) < 0.35f) return@mapNotNull null
            val text = if (showOriginal) item.original else item.translated
            val fallback = item.translated == null
            val shown = (text ?: item.original).trim()
            if (shown.isEmpty()) return@mapNotNull null
            // Type follows the height of the words it replaces, within what a phone screen can read.
            val rawSp = with(density) { (box.height * 0.62f).toSp().value }
            val fontSize = rawSp.coerceIn(9f, 20f).sp
            // 1.0.19: no more `…`. A Korean sentence is longer than the Japanese word it replaces,
            // so it may take the width of the screen and up to four lines; LensBubble then puts it
            // inside the box when it fits and in a bubble under the box when it does not.
            val bubbleMaxWidth = (viewWidth - with(density) { 10.dp.toPx() })
                .toInt()
                .coerceAtLeast(60)
            val layout = measurer.measure(
                text = shown,
                style = TextStyle(
                    color = if (fallback) Color(0xFFE2E8F0) else Color.White,
                    fontSize = fontSize,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = fontSize * 1.15f,
                ),
                overflow = TextOverflow.Clip,
                maxLines = 4,
                constraints = Constraints(maxWidth = bubbleMaxWidth),
            )
            val pad = with(density) { 4.dp.toPx() }
            val placed = LensBubble.place(
                box = box,
                textWidth = layout.size.width.toFloat(),
                textHeight = layout.size.height.toFloat(),
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                padding = pad,
            )
            Painted(
                background = androidx.compose.ui.geometry.Rect(
                    offset = Offset(placed.left, placed.top),
                    size = Size(placed.width, placed.height),
                ),
                layout = layout,
                dim = fallback,
            )
        }
    }

    Canvas(Modifier.fillMaxSize()) {
        val corner = CornerRadius(5.dp.toPx(), 5.dp.toPx())
        painted.forEach { entry ->
            drawRoundRect(
                color = if (entry.dim) Color(0xCC0B1220) else Color(0xE60B1220),
                topLeft = entry.background.topLeft,
                size = entry.background.size,
                cornerRadius = corner,
            )
            drawText(
                textLayoutResult = entry.layout,
                topLeft = Offset(
                    entry.background.left + 3.dp.toPx(),
                    entry.background.top + 3.dp.toPx(),
                ),
            )
        }
    }
}

/** One segment of the 원문/번역 switch. */
@Composable
private fun TextModeCell(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) Color.White else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) EarPalette.Primary else Color(0xFFE2E8F0),
        )
    }
}

/** A small round control for the dark lens (✕ · ⏸ · 🔦). */
@Composable
private fun RoundLightButton(
    text: String,
    description: String,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(if (active) Color(0xFFFBBF24) else Color.White.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            color = if (active) Color(0xFF111827) else Color.White,
        )
    }
}

/** Runs [onAttached] once the view is in the window (now, if it already is). */
private fun View.awaitAttach(onAttached: () -> Unit) {
    if (isAttachedToWindow) {
        onAttached()
        return
    }
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            view.removeOnAttachStateChangeListener(this)
            onAttached()
        }

        override fun onViewDetachedFromWindow(view: View) = Unit
    })
}

/**
 * The ⚡ 빠른 번역 model's state: a spinner while checking/downloading, the exception's reason and
 * 다시 시도 when it failed, and a switch for "Wi-Fi에서만 받기" — the 1.0.17 endless "내려받는 중"
 * is now a card that says what happened.
 */
@Composable
private fun ModelCard(
    model: LensModelState,
    wifiOnly: Boolean,
    onRetry: () -> Unit,
    onWifiOnly: (Boolean) -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xCC101828))
            .padding(horizontal = 14.dp, vertical = 11.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (model.busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = Color.White,
                    )
                } else {
                    Text(if (model.failed) "⚠️" else "✅", fontSize = 12.sp)
                }
                Spacer(Modifier.width(9.dp))
                Text(
                    text = model.message,
                    color = Color.White,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                )
            }
            if (model.failed) {
                model.detail?.let { detail ->
                    Text(
                        text = detail,
                        color = Color(0xFF94A3B8),
                        fontSize = 10.sp,
                        lineHeight = 14.sp,
                        modifier = Modifier.padding(start = 23.dp, top = 4.dp),
                    )
                }
                Row(
                    modifier = Modifier.padding(start = 23.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (model.canRetry) {
                        OutlinedLightButton("다시 시도", onRetry)
                    }
                    OutlinedLightButton(
                        if (wifiOnly) "Wi-Fi에서만: 켬" else "Wi-Fi에서만: 끔",
                    ) { onWifiOnly(!wifiOnly) }
                }
                Text(
                    text = "Wi-Fi에서만 받기를 끄면 지금 쓰는 데이터로 바로 내려받습니다.",
                    color = Color(0xFFCBD5E1),
                    fontSize = 10.sp,
                    modifier = Modifier.padding(start = 23.dp, top = 6.dp),
                )
            }
        }
    }
}

/**
 * ⚙ 렌즈 번역 설정: which engine translates the frame, the Google key kept for the next step, and
 * the model's Wi-Fi rule. Kept in a dialog so the camera screen stays uncluttered.
 */
@Composable
private fun LensSettingsDialog(
    engine: LensEngineKind,
    model: LensModelState,
    wifiOnly: Boolean,
    googleKeyPresent: Boolean,
    onEngine: (LensEngineKind) -> Unit,
    onWifiOnly: (Boolean) -> Unit,
    onRetryModel: () -> Unit,
    onSaveGoogleKey: (String) -> Unit,
    onClose: () -> Unit,
) {
    var googleKey by remember { mutableStateOf("") }
    var keyMessage by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("🔤 렌즈 번역 설정", fontSize = 17.sp, fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("번역 엔진", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                LensEngineKind.entries.forEach { candidate ->
                    val selected = candidate == engine
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (selected) EarPalette.Primary.copy(alpha = 0.10f)
                                else Color(0xFFF1F5F9),
                            )
                            .clickable {
                                if (candidate.selectable) onEngine(candidate) else keyMessage =
                                    "🌐 구글 번역은 결제 계정 연결이 필요해 다음 단계로 미뤄 두었습니다."
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (selected) "●" else "○",
                                color = if (selected) EarPalette.Primary else Color(0xFF94A3B8),
                                fontSize = 12.sp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = candidate.label,
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (candidate.selectable) EarPalette.TextPrimary else Color(0xFF94A3B8),
                            )
                        }
                        Text(
                            text = candidate.description,
                            fontSize = 10.5.sp,
                            lineHeight = 15.sp,
                            color = EarPalette.TextTertiary,
                            modifier = Modifier.padding(start = 20.dp, top = 2.dp),
                        )
                    }
                }

                Text("🌐 구글 번역 API 키 (다음 단계용)", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    text = if (googleKeyPresent) {
                        "키가 저장되어 있습니다. 지금은 호출하지 않고 Gemini·빠른 번역만 씁니다."
                    } else {
                        "아직 키가 없습니다. 아래 순서로 발급해 붙여넣으면 다음 단계에서 바로 씁니다."
                    },
                    fontSize = 10.5.sp,
                    lineHeight = 15.sp,
                    color = EarPalette.TextTertiary,
                )
                Text(
                    text = "1) console.cloud.google.com 에서 프로젝트 만들기\n" +
                        "2) 결제 계정 연결 (월 50만 자까지 무료)\n" +
                        "3) Cloud Translation API 사용 설정\n" +
                        "4) API 키 만들어 아래에 붙여넣기",
                    fontSize = 10.5.sp,
                    lineHeight = 15.sp,
                    color = EarPalette.TextSecondary,
                )
                OutlinedTextField(
                    value = googleKey,
                    onValueChange = { googleKey = it },
                    label = { Text("구글 번역 API 키", fontSize = 11.sp) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            onSaveGoogleKey(googleKey)
                            keyMessage = if (googleKey.isBlank()) "키를 지웠습니다." else "키를 저장했습니다."
                        },
                        shape = RoundedCornerShape(11.dp),
                    ) { Text("키 저장", fontSize = 12.5.sp) }
                }

                Text("번역 모델", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    text = when (model.phase) {
                        LensModelState.Phase.IDLE -> "⚡ 빠른 번역 모델: 필요할 때 확인합니다."
                        LensModelState.Phase.READY -> "✅ ${model.message}"
                        else -> model.message + (model.detail?.let { " ($it)" } ?: "")
                    },
                    fontSize = 10.5.sp,
                    lineHeight = 15.sp,
                    color = EarPalette.TextSecondary,
                )
                if (model.failed && model.canRetry) {
                    OutlinedButton(onClick = onRetryModel, shape = RoundedCornerShape(11.dp)) {
                        Text("모델 다시 시도", fontSize = 12.5.sp)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Wi-Fi에서만 받기", fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                        Text(
                            "켜면 약 30~60MB 모델을 Wi-Fi에서만 받습니다. 해외 데이터 절약용.",
                            fontSize = 10.sp,
                            color = EarPalette.TextTertiary,
                        )
                    }
                    Switch(checked = wifiOnly, onCheckedChange = onWifiOnly)
                }
                keyMessage?.let { message ->
                    Text(message, fontSize = 11.sp, color = EarPalette.TextSecondary)
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("닫기") } },
    )
}
