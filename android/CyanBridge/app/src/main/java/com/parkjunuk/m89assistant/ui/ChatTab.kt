package com.parkjunuk.m89assistant.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.parkjunuk.m89assistant.ble.GlassesState
import com.parkjunuk.m89assistant.live.GeminiLiveSession
import com.parkjunuk.m89assistant.live.LiveController
import com.parkjunuk.m89assistant.prefs.AssistantMode
import java.io.File

/** Tab 1 — realtime conversation, precise analysis and the last glasses photo. */
@Composable
fun ChatTab(
    glasses: GlassesState,
    live: LiveController.UiState,
    onConnect: () -> Unit,
    onToggleLive: () -> Unit,
    onAskPhoto: () -> Unit,
    onAnalyzePrecise: () -> Unit,
    onRepeatAnalysis: () -> Unit,
    onDismissAnalysis: () -> Unit,
    onMode: (AssistantMode) -> Unit,
    onDismissError: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        GlassesBadge(glasses, onConnect)
        LiveCard(live, onToggleLive)
        CaptureCard(live, onAskPhoto, onAnalyzePrecise)
        AnalysisCard(live, onRepeatAnalysis, onDismissAnalysis)
        ModeCard(live.mode, onMode)
        RecentPhotoCard(live.lastPhotoPath, onRetake = onAskPhoto)
        TranscriptCard(live.transcript)
        live.error?.let { ErrorCard(it, onDismissError) }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun GlassesBadge(glasses: GlassesState, onConnect: () -> Unit) {
    val connected = glasses.connection == GlassesState.Connection.CONNECTED
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(10.dp)
                    .clip(RoundedCornerShape(50))
                    .background(
                        when (glasses.connection) {
                            GlassesState.Connection.CONNECTED -> MaterialTheme.colorScheme.primary
                            GlassesState.Connection.ERROR -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.outline
                        },
                    ),
            )
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(glasses.deviceName, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(
                    when (glasses.connection) {
                        GlassesState.Connection.CONNECTED -> buildString {
                            append("연결됨")
                            glasses.batteryPercent?.let { append(" · 배터리 ").append(it).append('%') }
                            if (glasses.isCharging) append(" · 충전 중")
                        }
                        GlassesState.Connection.CONNECTING -> "연결 중…"
                        GlassesState.Connection.ERROR -> glasses.error ?: "연결 오류"
                        GlassesState.Connection.DISCONNECTED ->
                            if (glasses.scanning) "안경 검색 중…" else "연결 안 됨"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                )
            }
            if (!connected) {
                Button(onClick = onConnect) { Text("연결") }
            }
        }
    }
}

@Composable
private fun LiveCard(live: LiveController.UiState, onToggle: () -> Unit) {
    val running = live.live == GeminiLiveSession.State.READY ||
        live.live == GeminiLiveSession.State.CONNECTING
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (live.live) {
                        GeminiLiveSession.State.READY -> "🟢 " + live.detail.ifBlank { "듣고 있어요" }
                        GeminiLiveSession.State.CONNECTING -> "🟡 연결 중…"
                        GeminiLiveSession.State.ERROR -> "🔴 오류"
                        GeminiLiveSession.State.IDLE -> "⚪ 대기 중"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Button(
                onClick = onToggle,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (running) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                ),
            ) {
                Text(
                    if (running) "⏹  실시간 AI 비서 종료" else "🎙️  실시간 AI 비서 시작",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (running) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary,
                )
            }
            Text(
                "안경 사진과 음성으로 바로 대화합니다. (기본 모델 gemini-4-live)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CaptureCard(
    live: LiveController.UiState,
    onAskPhoto: () -> Unit,
    onAnalyzePrecise: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onAskPhoto,
                enabled = !live.capturingPhoto && !live.analyzing,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary),
            ) {
                if (live.capturingPhoto && !live.analyzing) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("안경으로 찍는 중…", fontWeight = FontWeight.SemiBold)
                } else {
                    Text("📸  지금 보는 것 물어보기", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            OutlinedButton(
                onClick = onAnalyzePrecise,
                enabled = !live.capturingPhoto && !live.analyzing,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) {
                if (live.analyzing) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("정밀 분석 중…", fontWeight = FontWeight.SemiBold)
                } else {
                    Text("🔍  정밀 사진 분석 (글자·가격 정확히)", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Text(
                "📸는 빠른 대화, 🔍는 고성능 비전 모델이 정확히 읽고 한국어로 읽어 줍니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun AnalysisCard(
    live: LiveController.UiState,
    onRepeat: () -> Unit,
    onDismiss: () -> Unit,
) {
    val error = live.analysisError
    val text = live.analysis
    if (text == null && error == null && !live.analyzing) return
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("🔍 정밀 분석", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Spacer(Modifier.weight(1f))
                live.analysisModel?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
            when {
                live.analyzing -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("사진을 찍어 정확히 분석하는 중…", color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
                error != null -> Text(error, color = MaterialTheme.colorScheme.error)
                text != null -> {
                    Text(
                        text,
                        fontSize = 19.sp,
                        lineHeight = 27.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onRepeat) { Text("🔊 다시 듣기") }
                        OutlinedButton(onClick = onDismiss) { Text("닫기") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeCard(selected: AssistantMode, onMode: (AssistantMode) -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("원터치 모드", fontWeight = FontWeight.SemiBold)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AssistantMode.entries.forEach { mode ->
                    val chip: @Composable () -> Unit = {
                        Text(
                            "${mode.emoji()} ${mode.shortLabel()}",
                            fontSize = 12.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (selected == mode) {
                        Button(
                            onClick = { },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp),
                        ) { chip() }
                    } else {
                        OutlinedButton(
                            onClick = { onMode(mode) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp),
                        ) { chip() }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RecentPhotoCard(path: String?, onRetake: () -> Unit) {
    if (path == null) return
    val bitmap = remember(path) {
        runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }.getOrNull()
    }
    if (bitmap == null || !File(path).exists()) return
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("최근 안경 사진", fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                Text(
                    "${bitmap.width}×${bitmap.height}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Large enough to judge focus and framing: the M89-S photo is only 320×180.
            Image(
                bitmap = bitmap,
                contentDescription = "최근 안경 사진",
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
                    .clip(RoundedCornerShape(12.dp)),
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
            )
            OutlinedButton(onClick = onRetake, modifier = Modifier.fillMaxWidth()) {
                Text("📸 다시 찍기")
            }
        }
    }
}

@Composable
private fun TranscriptCard(lines: List<LiveController.TranscriptLine>) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("최근 대화", fontWeight = FontWeight.SemiBold)
            if (lines.isEmpty()) {
                Text(
                    "대화를 시작하면 여기에 받아쓰기가 표시됩니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                lines.takeLast(6).forEach { line ->
                    Text(
                        (if (line.input) "나 · " else "AI · ") + line.text,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (line.input) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun ErrorCard(message: String, onDismiss: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("오류", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onErrorContainer)
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            TextButton(onClick = onDismiss) { Text("닫기") }
        }
    }
}
