# M89-S(Eyevue) × 개인 Gemini API 키 직결 앱 — 구현 계획

작성 기준: 커밋 `53977c9` 소스 분석(`ANALYSIS-ko.md`) + 사용자 스크린샷 2장(Eyevue connected, 배터리 70%).
이 문서는 **코드를 수정하기 전 설계**다. 아래 코드는 스케치이며, 실제 적용은 승인 후 진행한다.

---

## 1. 목표

1. M89-S를 CyanBridge(Eyevue 경로)로 제어: 촬영, AI 사진, 안경 마이크, (가능하면) 앨범 동기화.
2. **CyanBridge 계정 없이** 개인 Gemini API 키만으로:
   - 실시간 음성 대화(Gemini Live), 시간 제한 없이(9분 자동 재연결 + 컨텍스트 압축)
   - 안경 사진 → Gemini Vision 분석(사진을 Live 세션에 직접 전송)
   - 일본 여행 통역(한↔일) 및 한국어 비서
3. GitHub Actions로 APK를 자동 빌드(포크에서도 동작하는 새 워크플로).

비목표(이번 단계): 앱 전체 한국어화, 플러그인 전부의 직결화, iOS.

---

## 2. 현재 상태 vs 필요한 것

| 기능 | 현재 | 개인 키 직결에 필요한 것 |
|---|---|---|
| 안경 연결·배터리 | Eyevue로 동작(70% 확인) | 없음 |
| 블루투스 오디오·음성 질문 | **정상("소리 잘 들려요", 음성 질문 동작)** | 없음 |
| AI 사진(0x22/0x31 → AA15) | **실패** — M89-S는 다른 순서/채널로 보임 | Genimiro 분석(HCI)으로 시퀀스 확정 후 `EyevueProtocol`/`EyevueManager` 교정 |
| 안경 마이크(0x57 → 0x46) | 코드 있음(웨이크워드/질문) | Live 입력으로 쓰려면 추가(5.11) |
| Gemini Live 실시간 대화 | 릴레이 + CyanBridge 계정 필수 | **직접 토큰 공급자 + API 키 저장/UI** |
| 사진 질문 | Pro면 릴레이, Local이면 로컬/원격 | Live로 통일하면 자동 해결 |
| 텍스트 질문·통역 플러그인 | 릴레이 전용 | (선택) 직결 텍스트 클라이언트 |
| 시간 제한 | 9분 재연결 + 컨텍스트 압축 구현됨 | 없음(직결에서도 동일 동작) |
| APK 자동 빌드 | 포크에서 불가(self-hosted, 업스트림 한정) | 새 워크플로 |

---

## 3. 단계

### 0단계 — 확인된 것(2026-12-03 완료)
- Eyevue 연결·배터리(70%) 확인 — 제어 채널 정상.
- 블루투스 오디오·음성 질문 정상("소리 잘 들려요").
- AI 사진은 실패("Eyevue did not return a photo"). → 사진 프로토콜 교정이 선행 과제(0.5단계).

### 0.5단계 — 사진 프로토콜 교정(HCI 캡처)
Genimiro로 AI 사진을 찍을 때의 BLE 쓰기/알림을 캡처해 커맨드 시퀀스를 확정하고 `EyevueProtocol`/`EyevueManager`를 그에 맞게 고친다. 상세: `GENIMIRO-APK-분석.md`. 이 단계와 1단계(Live 직결)는 병행 가능.

### 1단계 — 최소 패치(핵심)
목표: 계정 없이 Live 시작. 변경 6개 파일 내외.

### 2단계 — 사용성
한국어 프롬프트/음성, 모델·음성 선택 UI, 안경 마이크를 Live 입력으로, 앱 이름/아이콘.

### 3단계 — 선택 확장
텍스트/통역 직결(generateContent), 고화질 Wi-Fi 사진을 Live 사진으로 승격, 세션 통계.

---

## 4. 변경 파일 목록

### 신규

| 파일 | 역할 |
|---|---|
| `app/src/main/java/com/fersaiyan/cyanbridge/ai/live/DirectGeminiTokenProvider.kt` | 개인 키로 Live 세션 설정 생성(릴레이 대체) |
| `app/src/main/java/com/fersaiyan/cyanbridge/ai/live/DirectGeminiEndpoint.kt` | "직결이 설정돼 있으면 공급자 반환" 단일 진입점(릴리스에서도 동작) |
| `app/src/main/java/com/fersaiyan/cyanbridge/agent/DirectGeminiPrefs.kt` | 키/모델/음성/언어/프롬프트 읽기·쓰기(키는 secure prefs) |
| `shared/src/commonMain/.../shared/ui/pro/DirectGeminiSettingsCard.kt` | Compose 설정 카드(키 입력·모델·음성·프롬프트·테스트) |
| (선택) `app/src/main/java/com/fersaiyan/cyanbridge/ai/live/DirectGeminiTextClient.kt` | 3단계: 텍스트/통역용 generateContent 직결 |

### 수정

| 파일 | 변경 |
|---|---|
| `shared/src/commonMain/.../shared/prefs/AssistantPrefs.kt` | `DirectGemini` + `DirectGeminiSecrets(secure=true)` 추가, `files`에 등록 |
| `app/src/main/java/com/fersaiyan/cyanbridge/ai/live/GeminiLiveForegroundService.kt:97` | `tokenProvider = DirectGeminiEndpoint.tokenProvider(this) ?: GeminiLiveDebugEndpoint.tokenProvider(this)` |
| `app/src/main/java/com/fersaiyan/cyanbridge/ai/live/GeminiLiveDestination.kt` (AndroidGeminiLiveSession) | `GeminiLiveClient(context, this, DirectGeminiEndpoint.tokenProvider(context))` |
| `app/.../ai/live/GeminiLiveTokenProvider.kt` | `LiveTokenConfig`에 `languageCode`, `voiceName` 선택 필드 추가(기본 null → 기존 동작 불변) |
| `app/.../ai/live/GeminiLiveProtocol.kt` | 클라이언트가 setup을 만들 때 `speechConfig` 추가(값이 있을 때만) |
| `app/.../ai/live/GeminiLiveRelayReporter.kt` | `reservationId == "direct"`면 모든 릴레이 호출 즉시 반환(오청구·불필요 전송 방지) |
| `shared/.../ui/pro/ProSubscriptionSettingsScreen.kt` + `app/.../agent/ProSubscriptionSettingsDestination.kt` | "내 Gemini 키" 섹션/버튼 연결 |
| `shared/.../live/GeminiLiveViewModel.kt` | 시작 동의 문구에 "직접 연결(내 API 키)" 분기 추가(현재 문구는 Free=릴레이 전제) |
| `app/build.gradle` | (커스텀 배포용) `applicationId` 변경, 필요 시 `versionName` 접미사 |
| `.github/workflows/android-apk.yml` | 신규 CI(초안 `ci-draft/android-apk.yml`) |

---

## 5. 코드 스케치

### 5.1 저장소(키는 Keystore로 암호화되는 secure prefs)

`shared/src/commonMain/kotlin/com/fersaiyan/cyanbridge/shared/prefs/AssistantPrefs.kt`

```kotlin
/** 개인 Gemini API 키 직결(Gemini Live·Vision). 키는 secure prefs(Android Keystore). */
object DirectGemini : PrefsFile("direct_gemini") {
    val enabled = boolean("enabled", false)
    /** "gemini-4-live", "gemini-3.8-live", "gemini-3.1-flash-live-preview" … */
    val model = string("model", "gemini-4-live")
    val voiceName = string("voice_name", "Kore")
    val languageCode = string("language_code", "ko-KR")
    val systemPrompt = string("system_prompt", "")
}

object DirectGeminiSecrets : PrefsFile("direct_gemini_secrets", secure = true) {
    val apiKey = string("api_key", "")
}
// files 목록에 DirectGemini, DirectGeminiSecrets 추가
```

`agent/DirectGeminiPrefs.kt` (RemoteOpenAiPrefs와 같은 패턴)

```kotlin
object DirectGeminiPrefs {
    fun apiKey(c: Context) = DirectGeminiSecrets.apiKey[c].trim()
    fun isConfigured(c: Context) = DirectGemini.enabled[c] && apiKey(c).isNotBlank()
    fun model(c: Context) = DirectGemini.model[c].trim().ifBlank { "gemini-4-live" }.let {
        if (it.startsWith("models/")) it else "models/$it"
    }
    fun setApiKey(c: Context, key: String) { DirectGeminiSecrets.apiKey[c] = key.trim() }
    // enabled/model/voice/languageCode/systemPrompt getter·setter
}
```

### 5.2 직접 토큰 공급자

`ai/live/DirectGeminiTokenProvider.kt`

```kotlin
package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import com.fersaiyan.cyanbridge.agent.DirectGeminiPrefs

/**
 * 개인 Gemini API 키로 Live에 직접 연결한다. 릴레이·계정이 필요 없다.
 * setup은 비워 두어 GeminiLiveProtocol이 시스템 프롬프트/도구/압축을 담아 직접 만든다.
 */
class DirectGeminiLiveTokenProvider(private val context: Context) : GeminiLiveTokenProvider {
    override suspend fun requestToken(language: String, imagePrompt: String, tools: List<String>): LiveTokenConfig {
        val key = DirectGeminiPrefs.apiKey(context)
        check(key.isNotBlank()) { "Gemini API 키가 설정되지 않았습니다." }
        return LiveTokenConfig(
            token = "",
            model = DirectGeminiPrefs.model(context),                 // models/gemini-4-live
            websocketUrl = "wss://generativelanguage.googleapis.com/ws/" +
                "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent",
            expiresAtMs = System.currentTimeMillis() + 12 * 60 * 60 * 1000L, // 키는 만료 없음(앱 내부 상한)
            reservationId = "direct",
            authorizationHeader = null,
            apiKey = key,          // buildConnectRequest가 x-goog-api-key 헤더로 전송
            setupJson = null,      // 클라이언트가 setup 생성
            economy = false,
            freeTier = false,      // 재연결 정책·URL 가공 없음
            languageCode = DirectGeminiPrefs.languageCode(context),
            voiceName = DirectGeminiPrefs.voiceName(context),
        )
    }
}
```

> 인증 방식 확인 포인트: Google 공식 예제는 `…/BidiGenerateContent?key=API_KEY` 쿼리 파라미터를 쓴다. 이 앱은 `apiKey`가 있으면 `x-goog-api-key` **헤더**로 보내는데, WebSocket 업그레이드에서 헤더가 거부되면(401/403) `websocketUrl`에 `?key=`를 붙이는 것으로 바꾸면 된다(키가 URL·로그에 남을 수 있으므로 기기 밖으로 나가지 않게 주의). 둘 다 같은 키를 쓰므로 코드 한 줄 차이다.

`ai/live/DirectGeminiEndpoint.kt` (디버그 엔드포인트와 같은 모양, main 소스셋)

```kotlin
object DirectGeminiEndpoint {
    fun tokenProvider(context: Context): GeminiLiveTokenProvider? =
        if (DirectGeminiPrefs.isConfigured(context)) DirectGeminiLiveTokenProvider(context) else null
}
```

### 5.3 훅 2곳

```kotlin
// GeminiLiveForegroundService.onCreate()
client = GeminiLiveClient(this, this,
    tokenProvider = DirectGeminiEndpoint.tokenProvider(this)
        ?: GeminiLiveDebugEndpoint.tokenProvider(this))

// GeminiLiveDestination.AndroidGeminiLiveSession
private val client = GeminiLiveClient(context, this, DirectGeminiEndpoint.tokenProvider(context))
```

이 두 곳이면 ① 안경 질문/웨이크워드로 시작하는 Live ② 앱의 "Gemini Live" 화면이 모두 직결로 바뀐다. 계정이 없어도 `DefaultGeminiLiveTokenProvider`(계정 요구)에 도달하지 않는다.

### 5.4 릴레이 보고 차단

`GeminiLiveRelayReporter`의 `releaseReservation`, `reportVisionDiagnostics`, `reportUsage` 첫 줄에:

```kotlin
if (config.reservationId == "direct") return
```
(현재도 계정 토큰이 없으면 no-op이지만, 사용자가 나중에 CyanBridge에 로그인하면 직결 세션 사용량이 릴레이에 청구될 수 있으므로 명시적으로 막는다.)

### 5.5 한국어 음성·언어

`LiveTokenConfig`에 `languageCode: String? = null`, `voiceName: String? = null` 추가 후, `GeminiLiveProtocol.buildSetup()`의 **클라이언트 생성 분기**에만:

```kotlin
.put("speechConfig", JSONObject()
    .put("languageCode", config.languageCode ?: "ko-KR")
    .put("voiceConfig", JSONObject()
        .put("prebuiltVoiceConfig", JSONObject().put("voiceName", config.voiceName ?: "Kore"))))
```
- `gemini-4-live`/`gemini-3.8-live`는 `languageCode`를 지원한다(ko-KR). 미지원 모델이면 시스템 프롬프트의 "한국어로만 답하라"로 대체된다.
- 음성 후보: Kore(단단함/여성), Puck(밝음/남성), Charon(정보형/남성), Sulafat(따뜻함/여성) 등 30종.

### 5.10 (필수 선행) 사진 프로토콜 교정 — Genimiro 대조

현재 `EyevueManager.capturePhotoForAi()`는 **명령 1회(0x22 0x31) → 12초 안 AA15 푸시**를 가정한다. 실기기에서 실패했고, Genimiro는 `카메라 열기 핸드셰이크 → 촬영(기기 저장) → 인덱스로 사진 요청 → 전송 종료 통보` 구조다(`GENIMIRO-APK-분석.md`).

작업 순서:
1. HCI 스누프 로그로 실제 쓰기/알림 바이트 시퀀스를 표로 만든다.
2. `EyevueProtocol`에 해당 커맨드(카메라 열기/인덱스 요청/종료)를 추가한다.
3. `EyevueManager.capturePhotoForAi()`를 **다단계 시퀀스**로 바꾸고, `NativeGlassesPhotoCapture`에 "여러 단계 트리거"를 지원하는 경로를 둔다(현재는 트리거 1회 가정).
4. 타임아웃을 12초 → 30초로 늘리고, AA14/AA15/추가 채널의 모든 프레임을 진단 로그에 남긴다.
5. 그래도 안 되면 **임시 우회**로 Genimiro 촬영 → 폰 앨범 → 새 사진 감지 → Gemini Vision 전송 경로를 둔다.

사진이 풀리기 전에도 Live 음성 대화·통역은 이미 가능하므로, 직결 Live 패치와 사진 교정은 **병행**할 수 있다.

### 5.11 (2단계) 안경 마이크를 Live 입력으로

현재 `GeminiLiveAudioIo`는 폰 마이크 + SCO만, 벤더 PCM은 Mentra 전용이다. Eyevue는 이미 `EyevueMicCapture`(0x57 → Opus 40B → 16 kHz PCM)가 있으므로:

1. `VendorPcmMicrophone` 구현 추가: `EyevueMicrophone`(open → `EyevueManager.startMicStream`, close → `stopMicStream`).
2. `GeminiLiveAudioIo`의 `startMentraInput/stopMentraInput`을 `startVendorInput(source)/stopVendorInput()`로 일반화(멘트라 분기 유지).
3. 설정 스위치: "Live에서 안경 마이크 사용(폰은 주머니에)" — 켜면 SCO 라우트를 열지 않는다(중복 입력·출력 라우트 이동 방지).
- 주의: 안경 Opus 스트림과 폰 SCO를 동시에 열면 오디오가 중복되거나 출력이 바뀔 수 있다. 스위치는 배타적으로.

### 5.11.1 안경 스피커로 듣기(페어링)

- Eyevue 경로에는 HeyCyan의 `HeyCyanClassicBond` 같은 **자동 BR/EDR 본드 코드가 없다**. Live 오디오 출력은 `bluetoothHeadsetAudio` 프로필을 따르므로, 안경 스피커로 듣려면 폰 설정에서 `M89-S`를 미디어/통화 기기로 한 번 페어링해 두어야 한다(설명서도 같은 방식).
- 페어링이 없으면 Live 소리는 폰 스피커로 나가고, 마이크는 폰 마이크가 된다(동작은 함). 2단계에서 Eyevue용 자동 본드(HeyCyanClassicBond 재사용) 또는 "폰 설정에서 페어링" 안내 문구를 추가한다.

### 5.12 한국어 시스템 프롬프트 초안

`DirectGeminiPrefs.systemPrompt` 기본값(편집 가능):

```
너는 박준욱 님의 AI 안경 비서다. 항상 한국어로, 또렷하고 짧게(보통 1~3문장) 말한다.
안경 사진이 함께 오면 가장 중요한 것부터 말하고, 필요하면 가격·메뉴·간판·표지판의 글자를 읽어 준다.
일본 여행 중에는 상대가 일본어로 말하면 자연스러운 일본어로 통역해 주고, 이어서 한국어로 한 줄 요약을 덧붙인다.
내가 "통역"이라고 하면 이후 대화를 한↔일 통역 모드로 진행한다.
모르면 추측하지 말고 "확실하지 않습니다"라고 말한다. 의료·법률·금융은 단정하지 않는다.
```

### 5.13 설정 UI

`ProSubscriptionSettingsScreen`의 시스템 프롬프트 카드 아래에 "내 Gemini 키(직접 연결)" 카드를 추가한다.

- 스위치: 직접 연결 사용
- API 키 입력(마스킹, 저장 시 secure prefs), "키 확인" 버튼 → `GET https://generativelanguage.googleapis.com/v1beta/models?key=…`로 200 확인
- 모델 드롭다운: `gemini-4-live`(기본), `gemini-3.8-live`, `gemini-3.1-flash-live-preview`
- 음성: Kore/Puck/Charon/Sulafat…
- 언어: ko-KR(기본), ja-JP, en-US
- 안내문: "키는 이 폰에 암호화되어 저장되며 Google(generativelanguage.googleapis.com) 외에는 전송되지 않습니다. 이 빌드에서는 CyanBridge 서버로 어떤 요청도 보내지 않습니다."

### 5.14 Live 시작 동의 문구

`GeminiLiveViewModel.requestStart()`의 3분기:

```kotlin
val direct = DirectGeminiPrefs.isConfigured(context)
val message = when {
    direct -> "Gemini Live(내 API 키)는 마이크·사진이 Google로 직접 전송됩니다. 요금은 내 Google API 키에 청구됩니다."
    isPro -> /* 기존 Pro 문구 */
    else -> /* 기존 Free(릴레이) 문구 */
}
```

---

## 6. APK 빌드

### 6.1 선택지

| 방법 | 장점 | 단점 |
|---|---|---|
| A. 사용자 PC(Android Studio) | 실기기 즉시 설치, 디버그 쉬움 | JDK17·SDK37·NDK27 설치, 첫 빌드 오래 걸림 |
| B. GitHub Actions(권장) | 폰에서 링크로 설치, 재현 가능 | 첫 네이티브 빌드 20~40분, 릴리스는 NPU AAR 문제 |

### 6.2 공통 준비

1. 서브모듈: `git submodule update --init --recursive` (myvu-upstream 필수).
2. `local.properties`: `sdk.dir=…` (CI는 자동).
3. 개인용 ABI 축소: `-PtestAbi=arm64-v8a` (M89 사용 폰은 arm64).
4. Meta SDK 생략: `META_GITHUB_TOKEN` 없이 빌드(경고만, minSdk 28).
5. applicationId 변경(중요): 정식 앱(`com.fersaiyan.cyanbridge`)과 공존·업데이트 충돌을 피하려면 `com.parkjunuk.m89gemini`로 바꾼다. 서명이 다르면 기존 앱을 덮어쓸 수 없고, 같은 ID면 스토어 업데이트와 충돌한다.

### 6.3 debug APK(가장 빠른 길)

```bash
cd android/CyanBridge
JAVA_HOME=/path/to/jdk17 ./gradlew -PtestAbi=arm64-v8a :app:assembleDebug
# 산출: app/build/outputs/apk/debug/app-debug.apk
```
debug는 기본 debug 키로 서명되어 바로 설치된다(keystore.properties가 있으면 release 키로 서명).

### 6.4 release APK

- `keystore.properties`(storeFile/storePassword/keyAlias/keyPassword) 준비 → 서명.
- NPU: `-PreleaseWithoutNpu=true`로 NPU 없이 빌드(개인 사용엔 충분, 온디바이스 모델 기능만 제한) 또는 `tools/litert-npu/package_npu_aar.py --skel-delivery download`로 AAR 생성 후 `-PlocalLiteRtNpuAarPath=…`.
- ABI 분할: `-PabiSplits` (arm64만 받으려면 6.2의 testAbi 사용이 더 단순).

### 6.5 GitHub Actions 초안

`ci-draft/android-apk.yml` 참고. 요지:

```yaml
on:
  workflow_dispatch:
  push:
    branches: [main]
    paths: ['android/**', 'heycyan-core/**', '.github/workflows/android-apk.yml']
jobs:
  apk:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
        with: { submodules: recursive }
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: '17' }
      - uses: android-actions/setup-android@v3
      - run: sdkmanager "platforms;android-37" "build-tools;37.0.0" "ndk;27.2.12479018" "cmake;3.22.1"
      - run: echo "sdk.dir=$ANDROID_SDK_ROOT" > android/CyanBridge/local.properties
      - run: ./gradlew -PtestAbi=arm64-v8a :app:assembleDebug
        working-directory: android/CyanBridge
      - uses: actions/upload-artifact@v4
        with: { name: m89-gemini-debug-apk, path: android/CyanBridge/app/build/outputs/apk/debug/*.apk }
```

- `platforms;android-37`의 정확한 패키지명은 러너의 `sdkmanager --list`로 확인 후 고정한다(37.1 마이너 API).
- 캐시: `~/.gradle/caches`, `~/.gradle/wrapper`, `android/CyanBridge/**/build`는 캐시하지 말고(네이티브 산출 큼) `~/.gradle`만.
- 릴리스 워크플로는 secrets(`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`)로 keystore를 만들고 `-PreleaseWithoutNpu=true`로 `assembleRelease`.

---

## 7. 실기기 검증 체크리스트

| # | 확인 | 기대 결과 | 실패 시 볼 것 |
|---|---|---|---|
| 1 | Eyevue 연결 유지 | "Eyevue connected", 배터리 표시 | `adb logcat -s EyevueGatt Eyevue` |
| 2 | 앱 "사진 찍기" | 안경 LED, 앨범 저장 | cmd 34(0x22) 응답 |
| 3 | AI 사진 질문(터치/버튼) | 프로토콜 교정 후: 3~30초 내 JPEG, Live/질문 답변 | 현재 실패 — HCI 표와 대조(`GENIMIRO-APK-분석.md`) |
| 4 | 안경 터치 → 음성 질문 | **확인됨(2026-12-03)** — 음성 질문 동작, 소리 정상 | cmd 70 로그, PCM 디코드 |
| 5 | 직결 Live 시작 | 계정 없이 "LISTENING" | `x-goog-api-key` 401이면 키/모델 확인 |
| 6 | 10분 이상 대화 | 9분 경고 후 자동 재연결, 대화 지속 | resumption handle 로그 |
| 7 | 일본어 통역 | 일본어 발화 → 일본어 응답 + 한국어 요약 | 프롬프트/모델 |
| 8 | 요금 확인 | Google AI Studio 사용량에 세션 기록 | 프로젝트/키 일치 |
| 9 | 앨범 동기화 | Wi-Fi로 사진 다운로드 | cmd 57/68, SSID |

---

## 8. 비용·한도(2026-12-03 기준 공개 정보)

- Live(오디오): 입력 $0.005/분, 출력 $0.018/분 → 10분 대화 ≈ $0.23. 무료 등급은 토큰 무료이나 rate limit 적용.
- `gemini-3.8-flash`(사진/텍스트): 입력 $0.75/100만, 출력 $3.75/100만(2026-12-31까지, 이후 2배).
- 세션: 압축 없으면 오디오 15분·영상 2분, 연결 약 10분. 앱이 압축+9분 재연결을 이미 넣어 실사용상 무제한.
- 무료 등급은 Google이 데이터를 제품 개선에 사용할 수 있다(유료는 미사용).

---

## 9. 리스크·한계

1. **사진 프로토콜 미해결**: AI 사진이 실기기에서 실패했다(2026-12-03). HCI 캡처로 시퀀스를 확정하기 전까지는 "사진 → Gemini Vision"이 완성되지 않는다. 음성·Live는 영향 없음.
2. **Eyevue = 같은 OEM 프로토콜일 가능성**: 제어·배터리·오디오는 확인됐지만 사진 커맨드가 펌웨어에서 다른 의미일 수 있다. 실패 시 Genimiro APK/HCI 대조(GENIMIRO-APK-분석.md).
3. **키 보안**: 키가 폰에 저장된다(Keystore 암호화). 기기 분실·루팅·백업에 노출될 수 있고, 키에 사용 한도(quota)가 없으면 요금 폭주 위험이 있다. Google Cloud에서 키 제한(HTTP referrer 불가, API 제한=Generative Language)과 예산 알림을 설정할 것을 권한다.
4. **릴레이 기능 상실**: 직결 빌드에서는 채팅 텍스트, 통역 플러그인, 일부 Pro 플러그인이 동작하지 않는다(3단계에서 보완).
5. **업스트림 변경**: 이 저장소는 빠르게 바뀐다(최근 커밋 2026-11-30). 패치를 별도 브랜치/포크로 유지하고, 업스트림 병합 시 충돌 가능.
6. **Play 스토어 버전과 공존**: applicationId·서명을 바꿔야 하며, 같은 안경을 두 앱이 동시에 잡으면 GATT 충돌(첫 "Eyevue error"의 흔한 원인)이 난다. 한 번에 하나만 연결.
7. **법적**: Apache-2.0이나 벤더 SDK·GPL-3.0 구성요소가 섞여 있어 재배포 시 고지 의무가 있다. 개인 사용은 문제 없음.

---

## 10. 작업 순서(승인 후)

1. **HCI 캡처**(사용자 10분): 개발자 옵션에서 snoop 켜고 Genimiro로 AI 사진 1회 → 로그 전달.
2. **사진 시퀀스 확정**(나): 캡처 파싱 → `EyevueProtocol` 패치안 → 프로브로 교차 검증.
3. 1단계 패치(5.1~5.5, 5.14) + 유닛 테스트(`GeminiLiveProtocolTest`에 direct setup 케이스 추가).
4. debug APK 빌드(로컬 또는 CI) → 설치 → 사진·Live·통역 검증.
5. 2단계(프롬프트/음성 UI, 안경 마이크) → 재빌드.
6. 필요 시 3단계(텍스트/통역 직결)와 앱 이름/아이콘.
