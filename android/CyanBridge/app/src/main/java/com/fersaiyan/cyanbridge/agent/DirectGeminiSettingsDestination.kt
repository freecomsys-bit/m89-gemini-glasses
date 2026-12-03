package com.fersaiyan.cyanbridge.agent

import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.ai.live.DirectGeminiLiveProbe
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveFailureReport
import com.fersaiyan.cyanbridge.ui.nav.NavScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "My Gemini key" settings: the personal API key (Keystore-encrypted), the Live model, voice and
 * language, and the system prompt. Saving a key here lets Gemini Live and photo questions go
 * straight to Google without a CyanBridge account.
 */
class DirectGeminiSettingsDestination : NavScreen() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val screenContext = this
        setContent {
            var enabled by remember { mutableStateOf(DirectGeminiPrefs.enabled(screenContext)) }
            var apiKey by remember { mutableStateOf(DirectGeminiPrefs.apiKey(screenContext)) }
            var model by remember { mutableStateOf(DirectGeminiPrefs.modelId(screenContext)) }
            var voice by remember { mutableStateOf(DirectGeminiPrefs.voiceName(screenContext)) }
            var language by remember { mutableStateOf(DirectGeminiPrefs.languageCode(screenContext)) }
            var prompt by remember { mutableStateOf(DirectGeminiPrefs.customSystemPrompt(screenContext)) }
            var status by remember { mutableStateOf("") }
            var statusReport by remember { mutableStateOf<GeminiLiveFailureReport?>(null) }
            var testing by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()

            DirectGeminiSettingsContent(
                enabled = enabled,
                apiKey = apiKey,
                model = model,
                voice = voice,
                language = language,
                prompt = prompt,
                status = status,
                statusReport = statusReport,
                testing = testing,
                onEnabledChange = {
                    enabled = it
                    DirectGeminiPrefs.setEnabled(screenContext, it)
                },
                onApiKeyChange = { apiKey = it },
                onModelChange = { model = it },
                onVoiceChange = { voice = it },
                onLanguageChange = { language = it },
                onPromptChange = { prompt = it },
                onSave = {
                    DirectGeminiPrefs.setApiKey(screenContext, apiKey)
                    DirectGeminiPrefs.setModel(screenContext, model)
                    DirectGeminiPrefs.setVoiceName(screenContext, voice)
                    DirectGeminiPrefs.setLanguageCode(screenContext, language)
                    DirectGeminiPrefs.setSystemPrompt(screenContext, prompt)
                    DirectGeminiPrefs.setEnabled(screenContext, enabled)
                    apiKey = DirectGeminiPrefs.apiKey(screenContext)
                    statusReport = null
                    status = if (DirectGeminiPrefs.hasKey(screenContext)) {
                        "저장했습니다. 이제 Gemini Live가 내 키로 Google에 직접 연결됩니다."
                    } else {
                        "키가 비어 있어 직접 연결이 꺼진 상태입니다."
                    }
                },
                onTest = {
                    testing = true
                    status = "Live 세션을 실제로 열어 보는 중… (최대 30초)"
                    statusReport = null
                    scope.launch {
                        // The real test: an actual BidiGenerateContent WebSocket + setup + setupComplete,
                        // not a model lookup that said "확인 완료" for a key Live could not use.
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                DirectGeminiLiveProbe.run(
                                    context = screenContext,
                                    apiKey = apiKey,
                                    modelId = model,
                                    voiceName = voice,
                                    languageCode = language,
                                    systemPrompt = prompt.ifBlank { DirectGeminiPrefs.DEFAULT_SYSTEM_PROMPT },
                                )
                            }.getOrElse { error ->
                                DirectGeminiLiveProbe.Result(
                                    ok = false,
                                    message = "확인 중 오류: ${error.message ?: error::class.java.simpleName}",
                                )
                            }
                        }
                        status = result.message
                        statusReport = result.report
                        testing = false
                    }
                },
            )
        }
    }

    private fun testKey(rawKey: String, rawModel: String): String {
        val key = rawKey.trim()
        if (key.isBlank()) return "먼저 API 키를 입력하세요."
        val model = rawModel.trim().removePrefix("models/").ifBlank { DirectGeminiPrefs.DEFAULT_MODEL }
        return DirectGeminiLiveProbe.run(
            context = this,
            apiKey = key,
            modelId = model,
            voiceName = "",
            languageCode = "",
            systemPrompt = "",
        ).message
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DirectGeminiSettingsContent(
    enabled: Boolean,
    apiKey: String,
    model: String,
    voice: String,
    language: String,
    prompt: String,
    status: String,
    statusReport: GeminiLiveFailureReport?,
    testing: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onApiKeyChange: (String) -> Unit,
    onModelChange: (String) -> Unit,
    onVoiceChange: (String) -> Unit,
    onLanguageChange: (String) -> Unit,
    onPromptChange: (String) -> Unit,
    onSave: () -> Unit,
    onTest: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(title = { Text("내 Gemini 키 (직접 연결)") })
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "직접 연결 사용 (내 API 키)",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = enabled, onCheckedChange = onEnabledChange)
                    }
                    Text(
                        text = "키는 이 폰에만 암호화(Android Keystore)되어 저장되며, " +
                            "Google(generativelanguage.googleapis.com) 외에는 전송되지 않습니다. " +
                            "이 모드에서는 CyanBridge 계정 없이 Live·사진 질문이 동작하고, " +
                            "요금은 내 Google API 키에 청구됩니다.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            OutlinedTextField(
                value = apiKey,
                onValueChange = onApiKeyChange,
                label = { Text("Gemini API 키") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onSave, enabled = !testing) { Text("저장") }
                OutlinedButton(onClick = onTest, enabled = !testing) { Text("키 확인") }
            }
            if (status.isNotBlank()) {
                Text(text = status, style = MaterialTheme.typography.bodyMedium)
            }
            val clipboard = androidx.compose.ui.platform.LocalContext.current
                .getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val report = statusReport
            if (report != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        clipboard.setPrimaryClip(
                            android.content.ClipData.newPlainText("Gemini Live", report.copyText),
                        )
                    }) { Text("오류 내용 복사") }
                }
                Text(text = report.detail, style = MaterialTheme.typography.bodySmall)
            }

            LabeledChips(
                label = "모델",
                options = DirectGeminiPrefs.MODELS,
                selected = model.removePrefix("models/"),
                onSelect = onModelChange,
            )
            LabeledChips(
                label = "음성",
                options = DirectGeminiPrefs.VOICES,
                selected = voice,
                onSelect = onVoiceChange,
            )
            LabeledChips(
                label = "언어",
                options = DirectGeminiPrefs.LANGUAGES.map { it.first },
                labels = DirectGeminiPrefs.LANGUAGES.toMap(),
                selected = language,
                onSelect = onLanguageChange,
            )

            OutlinedTextField(
                value = prompt,
                onValueChange = onPromptChange,
                label = { Text("시스템 프롬프트 (비우면 기본 한국어 비서 프롬프트)") },
                minLines = 5,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = "기본 프롬프트 미리보기:\n${DirectGeminiPrefs.DEFAULT_SYSTEM_PROMPT}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun LabeledChips(
    label: String,
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    labels: Map<String, String> = emptyMap(),
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = label, style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { option ->
                FilterChip(
                    selected = option == selected,
                    onClick = { onSelect(option) },
                    label = { Text(labels[option] ?: option) },
                )
            }
        }
    }
}
