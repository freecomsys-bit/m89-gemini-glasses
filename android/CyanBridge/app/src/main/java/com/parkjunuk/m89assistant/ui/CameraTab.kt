package com.parkjunuk.m89assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.parkjunuk.m89assistant.ble.GlassesState

/** Tab 3 — the glasses as a camera: still photo on the glasses, video recording on/off. */
@Composable
fun CameraTab(
    glasses: GlassesState,
    onConnect: () -> Unit,
    onTakePhoto: () -> Unit,
    onToggleRecording: () -> Unit,
) {
    val connected = glasses.connection == GlassesState.Connection.CONNECTED
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(glasses.deviceName, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (connected) {
                            buildString {
                                append("연결됨")
                                glasses.batteryPercent?.let { append(" · 배터리 ").append(it).append('%') }
                                glasses.storageCount?.let { append(" · 사진 ").append(it).append("장") }
                                if (glasses.isRecording) append(" · 녹화 중")
                            }
                        } else {
                            "연결 안 됨"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!connected) Button(onClick = onConnect) { Text("연결") }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("안경 카메라", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Button(
                    onClick = onTakePhoto,
                    enabled = connected,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(60.dp),
                ) {
                    Text("📸  일반 사진 찍기", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                }
                Text(
                    "안경 저장공간에 사진이 저장되고 LED가 깜빡입니다. " +
                        "정밀하게 읽을 사진은 'AI 대화' 탭의 🔍 정밀 사진 분석을 쓰세요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = onToggleRecording,
                    enabled = connected,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(60.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (glasses.isRecording) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.secondary
                        },
                    ),
                ) {
                    Text(
                        if (glasses.isRecording) "⏹  녹화 중지" else "🎥  동영상 녹화 시작",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    "녹화 파일도 안경에 저장됩니다. 안경을 벗을 때는 반드시 녹화를 멈춰 주세요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                glasses.cameraNotice?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                glasses.error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }

        Text(
            "사진·영상은 안경 메모리에 저장됩니다. 폰으로 옮기는 기능(Wi-Fi 전송)은 이 경량 앱에 넣지 않았습니다.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
    }
}
