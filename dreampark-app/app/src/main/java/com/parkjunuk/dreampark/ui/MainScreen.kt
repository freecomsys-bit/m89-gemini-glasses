package com.parkjunuk.dreampark.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import android.webkit.WebView

data class UiState(
    val id: String,
    val password: String,
    val phone: String,
    val autoEnabled: Boolean,
    val points: Int,
    val lastResult: String,
    val lastRunAt: String,
    val nextRun: String,
    val log: String,
    val running: Boolean,
    val exactAlarmOk: Boolean,
    val notificationOk: Boolean,
) {
    companion object {
        fun empty() = UiState("", "", "", false, -1, "", "", "", "", false, false, false)
    }
}

@Composable
fun MainScreen(
    state: UiState,
    onSave: (String, String, String) -> Unit,
    onToggleAuto: (Boolean) -> Unit,
    onRefreshPoints: () -> Unit,
    onReserve: () -> Unit,
    onSubmitCode: (String) -> Unit,
    onClearLog: () -> Unit,
    onPermissionSms: () -> Unit,
    onBatterySettings: () -> Unit,
    onFullScreenSettings: () -> Unit,
    onExactAlarmSettings: () -> Unit,
    onOpenReservationPage: () -> Unit,
    webViewFactory: (android.content.Context) -> WebView,
) {
    var id by remember(state.id) { mutableStateOf(state.id) }
    var password by remember(state.password) { mutableStateOf(state.password) }
    var phone by remember(state.phone) { mutableStateOf(state.phone) }
    var code by remember { mutableStateOf("") }
    var showWeb by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("⛳ 드림파크CC 포인트", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(
            "매주 월·화 10시에 자동으로 접속해 포인트 예약을 신청하고, 문자 인증번호까지 입력합니다.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // 대시보드
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (state.points >= 0) "${state.points}P" else "— P",
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text("현재 보유 포인트", style = MaterialTheme.typography.bodySmall)
                        if (state.lastRunAt.isNotBlank()) Text("마지막 확인 ${state.lastRunAt}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (state.lastResult.isNotBlank()) {
                    Text(state.lastResult, style = MaterialTheme.typography.bodyMedium)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onRefreshPoints, enabled = !state.running) { Text("🔄 포인트 새로고침") }
                    Button(onClick = onReserve, enabled = !state.running) { Text(if (state.running) "실행 중…" else "✅ 지금 예약 시도") }
                }
            }
        }

        // 자동 실행
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("월·화 10:00 자동 실행", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (state.autoEnabled) "다음 실행: ${state.nextRun}" else "꺼져 있음",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = state.autoEnabled, onCheckedChange = onToggleAuto)
                }
                if (!state.notificationOk) {
                    Text("⚠️ 알림 권한이 없어 결과 알림을 보낼 수 없습니다.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (!state.exactAlarmOk) {
                    Text("⚠️ '정확한 알람' 권한이 없어 10시 정각 실행이 늦어질 수 있습니다.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onExactAlarmSettings) { Text("⏰ 정확한 알람") }
                    OutlinedButton(onClick = onFullScreenSettings) { Text("🔔 전체화면 알림") }
                    OutlinedButton(onClick = onBatterySettings) { Text("🔋 배터리 제외") }
                }
                OutlinedButton(onClick = onPermissionSms) { Text("💬 SMS 권한 허용") }
            }
        }

        // 계정 설정
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("드림파크CC 계정", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(value = id, onValueChange = { id = it }, label = { Text("아이디") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = password, onValueChange = { password = it }, label = { Text("비밀번호") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = phone, onValueChange = { phone = it }, label = { Text("휴대폰번호 (010-0000-0000)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    modifier = Modifier.fillMaxWidth()
                )
                Button(onClick = { onSave(id, password, phone) }, modifier = Modifier.fillMaxWidth()) { Text("저장") }
                Text(
                    "아이디·비밀번호는 이 휴대폰에만 저장되며 앱 코드에는 들어가지 않습니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 수동 인증번호
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("문자 인증번호 직접 입력", fontWeight = FontWeight.SemiBold)
                Text(
                    "자동 수신이 안 되면 문자로 온 숫자를 넣어 주세요. 실행 중인 신청에 바로 들어갑니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = code,
                        onValueChange = { code = it.filter { c -> c.isDigit() }.take(6) },
                        label = { Text("6자리") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.width(160.dp)
                    )
                    Button(onClick = { onSubmitCode(code); code = "" }, enabled = code.length >= 4) { Text("입력") }
                }
            }
        }

        // 내장 브라우저
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("내장 브라우저", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { showWeb = !showWeb }) { Text(if (showWeb) "접기" else "펼치기") }
                    TextButton(onClick = onOpenReservationPage) { Text("예약화면 열기") }
                }
                Text(
                    "자동 실행은 이 브라우저에서 이루어집니다. 펼치면 진행 상황을 직접 볼 수 있습니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(if (showWeb) 460.dp else 1.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    AndroidView(factory = webViewFactory, modifier = Modifier.fillMaxSize())
                }
            }
        }

        // 로그
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("실행 로그", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    TextButton(onClick = onClearLog) { Text("지우기") }
                }
                Text(
                    state.log.split('\n').takeLast(14).joinToString("\n").ifBlank { "아직 기록이 없습니다." },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        TextButton(onClick = { showGuide = true }) { Text("사용 안내 · 권한 설정") }
        Spacer(Modifier.height(24.dp))
    }

    if (showGuide) {
        AlertDialog(
            onDismissRequest = { showGuide = false },
            confirmButton = { TextButton(onClick = { showGuide = false }) { Text("확인") } },
            title = { Text("처음 한 번만 해 두면 됩니다") },
            text = {
                Text(
                    "1. 위에 아이디·비밀번호·휴대폰번호를 넣고 저장하세요.\n" +
                        "2. 'SMS 권한 허용'을 눌러 문자 읽기를 허용하세요.\n" +
                        "3. '정확한 알람'과 '배터리 제외'를 허용하세요.\n" +
                        "4. '월·화 10:00 자동 실행'을 켜 두세요.\n\n" +
                        "월요일에는 2주 후 평일, 화요일에는 2주 후 주말을 신청하며, 대기팀수가 가장 많은 시간대를 골라 당첨 확률을 낮춥니다(포인트만 적립).\n\n" +
                        "신청 시점에 드림파크CC가 보내는 인증번호 문자를 앱이 읽어 자동으로 입력합니다.",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        )
    }
}


