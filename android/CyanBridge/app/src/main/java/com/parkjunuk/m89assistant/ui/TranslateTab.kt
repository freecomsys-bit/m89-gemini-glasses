package com.parkjunuk.m89assistant.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.parkjunuk.m89assistant.live.TranslateController
import com.parkjunuk.m89assistant.live.TranslateLanguage

/** Tab 2 — the two-way interpreter for the Fukuoka trip. */
@Composable
fun TranslateTab(
    state: TranslateController.UiState,
    onTarget: (TranslateLanguage) -> Unit,
    onToggle: (TranslateController.Direction) -> Unit,
    onReplay: (TranslateController.Direction) -> Unit,
    onClear: () -> Unit,
    onDismissError: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LanguagePicker(state.target, onTarget)
        DirectionCard(
            title = "🗣️ 내가 말하기",
            hint = "한국어로 말하면 ${state.target.label}로 번역해 폰 스피커로 들려줍니다",
            bigText = state.myTranslation,
            original = state.myTranscript,
            recording = state.recording == TranslateController.Direction.MINE,
            busy = state.busy,
            micLevel = if (state.recording == TranslateController.Direction.MINE) state.micLevel else 0f,
            buttonColor = MaterialTheme.colorScheme.primary,
            onToggle = { onToggle(TranslateController.Direction.MINE) },
            onReplay = if (state.myTranslation != null) ({ onReplay(TranslateController.Direction.MINE) }) else null,
            model = state.myModel,
        )
        DirectionCard(
            title = "👂 상대 말 듣기",
            hint = "상대가 ${state.target.label}로 말하면 한국어로 번역해 안경(블루투스)으로 나만 듣습니다",
            bigText = state.partnerTranslation,
            original = state.partnerTranscript,
            recording = state.recording == TranslateController.Direction.PARTNER,
            busy = state.busy,
            micLevel = if (state.recording == TranslateController.Direction.PARTNER) state.micLevel else 0f,
            buttonColor = MaterialTheme.colorScheme.secondary,
            onToggle = { onToggle(TranslateController.Direction.PARTNER) },
            onReplay = if (state.partnerTranslation != null) ({ onReplay(TranslateController.Direction.PARTNER) }) else null,
            model = state.partnerModel,
        )
        state.error?.let { ErrorCard(it, onDismissError) }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (state.privateRoute) "🔒 안경/블루투스로 재생 중" else "상대 말 번역은 안경·이어폰으로 나갑니다",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onClear) { Text("전체 지우기") }
        }
        Text(
            "버튼을 누르고 말한 뒤 다시 누르면 번역합니다. 최대 15초, 가까운 곳에서 또렷하게 말해 주세요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun LanguagePicker(selected: TranslateLanguage, onTarget: (TranslateLanguage) -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("상대 언어", fontWeight = FontWeight.SemiBold)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TranslateLanguage.entries.forEach { language ->
                    val chip: @Composable () -> Unit = {
                        Text(
                            "${language.flag} ${language.label}",
                            fontSize = 12.sp,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (language == selected) {
                        Button(
                            onClick = { },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp),
                        ) { chip() }
                    } else {
                        OutlinedButton(
                            onClick = { onTarget(language) },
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
private fun DirectionCard(
    title: String,
    hint: String,
    bigText: String?,
    original: String?,
    recording: Boolean,
    busy: Boolean,
    micLevel: Float,
    buttonColor: androidx.compose.ui.graphics.Color,
    onToggle: () -> Unit,
    onReplay: (() -> Unit)?,
    model: String?,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Spacer(Modifier.weight(1f))
                model?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Text(
                hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onToggle,
                enabled = !busy || recording,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (recording) MaterialTheme.colorScheme.error else buttonColor,
                ),
            ) {
                when {
                    recording -> {
                        Text("⏹  녹음 중… 눌러서 번역", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    }
                    busy -> {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("번역 중…", fontWeight = FontWeight.SemiBold)
                    }
                    else -> Text("🎤  누르고 말하기", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                }
            }
            if (recording) {
                LevelBar(micLevel)
            }
            original?.takeIf { it.isNotBlank() }?.let {
                Text(
                    "원문 · $it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            bigText?.let {
                Text(
                    it,
                    fontSize = 26.sp,
                    lineHeight = 34.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                onReplay?.let { replay ->
                    OutlinedButton(onClick = replay) { Text("🔊 다시 듣기") }
                }
            }
        }
    }
}

@Composable
private fun LevelBar(level: Float) {
    val fraction = (level * 12f).coerceIn(0.02f, 1f)
    Box(
        Modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.background),
    ) {
        Box(
            Modifier
                .fillMaxWidth(fraction)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.primary),
        )
    }
}
