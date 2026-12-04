# 🎧 실시간 통역 (EarTranslator)

Bluetooth 이어폰 하나로 쓰는 초경량 **실시간 연속 동시통역** 앱입니다.

- **상대 말 → 한국어**: 버튼을 한 번 누르면 다시 누를 때까지 주변 음성을 계속 듣고, 들리는 대로
  한국어 음성(**이어폰**)과 큰 자막(**원문 + 한국어**)을 냅니다.
- **내 말 통역하기**: 내 한국어를 눌러 말하면 일본어/영어/중국어로 번역해 **폰 스피커**로 들려줍니다.
- 엔진은 **Gemini Live** 와 **OpenAI Realtime(GA)** 둘 다 지원하고, 설정에서 키를 넣고 `키 확인`으로
  바로 검증할 수 있습니다.

| 항목 | 값 |
| --- | --- |
| 앱 이름 | `실시간 통역` |
| applicationId | `com.parkjunuk.eartranslator` |
| 빌드 | `translator-app/` (독립 Gradle 빌드, AGP 9.3.3 / Kotlin 2.4.21) |
| 서명 | `translator-app/debug.keystore` — `M89 비서`와 **같은 고정 debug 키** |
| APK | `earbud-translator-debug.apk` (`apk-latest` 릴리스) |
| minSdk / targetSdk | 29 / 36 |

`M89 비서`(`android/CyanBridge`, `com.parkjunuk.m89assistant`)와 applicationId 가 달라 한 폰에
나란히 설치되고, 서로의 업데이트에 영향을 주지 않습니다.

## 오디오 설계 (이어폰이 핵심)

- **마이크**: 폰 내장 마이크를 `MediaRecorder.AudioSource.VOICE_RECOGNITION` 으로 엽니다.
  `VOICE_COMMUNICATION` 은 플랫폼에 "통화 중"이라고 알려 줘서, 많은 폰이 연결된 이어폰을
  HFP/SCO 로 끌어내립니다. 그러면 마이크 음질이 통화 품질로 떨어지고 이어폰이 미디어 경로를
  잃어 번역 음성을 들을 수 없습니다. `VOICE_RECOGNITION` 은 A2DP 를 그대로 두고 통화용
  에코 캔슬러도 걸지 않아 상대 목소리가 또렷하게 들어옵니다.
- **출력**: 24 kHz PCM16, `USAGE_MEDIA` + `CONTENT_TYPE_SPEECH`, 오디오 모드는 `MODE_NORMAL`.
  이어폰이 연결돼 있으면 `AudioTrack.setPreferredDevice()` 로 그 이어폰에 고정해, 재생 도중
  다른 장치로 새지 않게 합니다.
- **내 말 통역**: `MODE_IN_COMMUNICATION` + 통신 장치를 폰 스피커로 지정하고 TTS 를
  `STREAM_VOICE_CALL` 로 재생해, 앞에 있는 사람이 듣게 합니다. 끝나면 `MODE_NORMAL` 로 되돌립니다.
- 상대 말을 통역하는 동안 `내 말 통역하기` 를 누르면 라이브 세션 마이크는 잠시 음소거되어
  내 한국어가 이어폰으로 통역되는 일이 없습니다.

## 동시통역 지시문

두 엔진 모두 같은 문장을 첫 줄로 받습니다 (`InterpreterPrompt.STRICT`).

```
You are a strict simultaneous interpreter. Translate everything you hear into natural Korean
immediately and concisely. NEVER answer questions, NEVER converse, NEVER add greetings or
explanations. Output ONLY the Korean translation.
```

언어 칩(`자동(일/영/중)`, `일본어`, `영어`, `중국어`)을 고르면 그 언어를 알려 주는 한 줄이 뒤에
붙고, 출력 언어는 항상 한국어(`ko-KR`)입니다.

## 세션

- Gemini: `BidiGenerateContent`, VAD `START_SENSITIVITY_HIGH` / `END_SENSITIVITY_LOW`,
  `silenceDurationMs 400`, 입력·출력 전사(자막), context window compression, session resumption.
  전체 설정이 거부되면 전사만 남긴 최소 설정으로 한 번 더 시도합니다.
- OpenAI: GA `/v1/realtime` (`OpenAI-Beta` 헤더 없음), `server_vad` 350 ms 뒤 응답,
  `audio.input.transcription` 으로 원문 자막.
- `goAway`/소켓 종료 시 새 소켓으로 다시 연결(최대 6회)하고, 마이크는 계속 살아 있어 대화가
  끊기지 않습니다. 화면이 꺼져도 돌도록 foreground service(`InterpreterService`)로 실행합니다.

## 빌드 · 설치

```bash
cd translator-app
echo "sdk.dir=$ANDROID_SDK_ROOT" > local.properties
../android/CyanBridge/gradlew -p . -PtestAbi=arm64-v8a :app:testDebugUnitTest :app:assembleDebug
# 결과: app/build/outputs/apk/debug/app-debug.apk
```

CI(`.github/workflows/android-apk.yml` → `scripts/ci/build_apk.sh`)는 `main` 푸시마다
`M89 비서`와 이 앱을 함께 빌드해 `apk-latest` 릴리스에 `m89-x.y.z-m89-debug.apk` 와
`earbud-translator-debug.apk` 를 같이 올립니다.

## 설정

- 엔진: Gemini(무료 등급 가능) / OpenAI(유료 키)
- `키 확인`: Gemini 는 실제 Live 소켓을 열어 `setupComplete` 를 받는지, OpenAI 는 `/v1/models`
  로 확인합니다.
- 모델·목소리·언어 선택. API 키는 Android Keystore AES-GCM 으로 암호화해 저장합니다.

## 화면

- 상단: 연결된 오디오 출력 배지(이어폰 이름 / 폰 스피커)
- 언어 칩 → 큰 시작/중지 버튼 → 상태 줄
- 자막 카드: 원문(작게) + 한국어(크게), 최근 40개까지 히스토리
- `내 말 통역하기` 카드: 녹음 레벨, 번역문, `다시 듣기`
