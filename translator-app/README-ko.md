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
| 버전 | `1.0.2` (versionCode 3) — 1.0.0/1.0.1 위에 그대로 덮어쓰기 설치 |
| applicationId | `com.parkjunuk.eartranslator` |
| 빌드 | `translator-app/` (독립 Gradle 빌드, AGP 9.3.3 / Kotlin 2.4.21) |
| 서명 | `translator-app/debug.keystore` — `M89 비서`와 **같은 고정 debug 키** |
| APK | `earbud-translator-debug.apk` (`apk-latest` 릴리스) |
| minSdk / targetSdk | 29 / 36 |

`M89 비서`(`android/CyanBridge`, `com.parkjunuk.m89assistant`)와 applicationId 가 달라 한 폰에
나란히 설치되고, 서로의 업데이트에 영향을 주지 않습니다.

## 1.0.2 수정 (이어폰 무음 버그 + AI 비서 모드)

### 1) 이어폰에서 통역 소리가 안 들리던 문제

이어폰이 연결돼 다른 소리는 들리는데 통역 소리만 안 들리는 경우가 있었습니다. 원인은 장치 선택
순서였습니다. 폰은 같은 이어폰을 **두 번**(음악용 A2DP, 통화용 SCO) 목록에 올리고, SCO 항목이
A2DP 보다 앞에 오는 폰이 있습니다. 1.0.1 은 "블루투스 타입 중 첫 번째"를 골랐기 때문에 SCO 를
집을 수 있었고, `USAGE_MEDIA` 트랙을 SCO 에 고정하면 통화 채널이 열리지 않아 소리가 0(무음)이
되었습니다.

1.0.2 는 출력 장치를 `AudioOutputPolicy` 에서 **엄격한 우선순위**로 고릅니다:
A2DP → BLE_HEADSET/BLE_SPEAKER → 유선·USB 헤드셋 → 보청기. **SCO 는 미디어 출력 장치로
절대 쓰지 않고**, SCO 만 연결돼 있으면 `device = null` 로 두어 시스템 기본 미디어 라우팅을
타게 합니다(배지는 "이어폰 연결됨"으로 표시하되, 실제 재생은 폰 스피커임을 알려 줍니다).
재생 중 이어폰이 새로 연결되거나 빠지면 `AudioDeviceCallback` 이 즉시 `setPreferredDevice` 를
갱신합니다.

### 2) 🤖 AI 비서 모드

상단 탭으로 **🎧 실시간 통역** ↔ **🤖 AI 비서** 를 바로 바꿉니다.

- 저장된 **같은 Gemini / OpenAI 키, 같은 모델·목소리**를 그대로 쓰고, 지시문만 바꿉니다
  (`InterpreterPrompt.ASSISTANT`).
- AI 비서 모드에서는 한국어로 말해도 침묵하지 않고 자연스럽게 대답하며, 화면에 `내 말` /
  `AI 답변` 으로 대화 내역이 쌓입니다. `CaptionFilter` 의 "한국어 자기소리 숨김" 규칙은 이 모드에서
  적용되지 않습니다.
- **에코 게이트는 그대로** 동작합니다. 스피커로 답변이 나가는 동안 마이크를 막아, AI 가 자기
  목소리를 다시 듣고 대답하는 반복이 생기지 않습니다.
- 아래 입력창에 글자로 질문할 수도 있습니다. 답은 음성과 자막으로 옵니다.

## 1.0.1 수정 (스피커 에코 무한 반복)

1.0.0 에서는 폰 스피커로 재생되는 상태에서 시작하면, AI 가 낸 한국어("대기 중입니다", "기다리는 중")가
폰 마이크로 다시 들어가 또 번역되고 또 재생되는 **무한 반복**이 생겼습니다. 1.0.1 은 세 겹으로 막습니다.

1. **에코 게이트** — 번역 음성이 `AudioTrack` 에 남아 있거나 재생 중인 동안, 그리고 마지막 조각을 쓴
   뒤 잔향 시간(폰 스피커 450 ms / 이어폰 120 ms) 동안에는 마이크 입력을 서버로 보내지 않고 같은 길이의
   묵음을 보냅니다. 스피커 출력에서는 루프가 원천적으로 불가능하고, 이어폰에서는 상대 말을 놓치지 않도록
   대기를 짧게 둡니다. (`EchoGate`, `InterpreterAudioIo`)
2. **한국어 침묵 지시** — 지시문이 "들리는 것이 한국어면(스피커에서 되돌아온 자기 목소리 포함) 번역하지도
   대답하지도 말고 완전히 침묵하라"고 못박고, `대기 중입니다`·`기다리는 중` 같은 안내 문구를 절대 내지
   말라고 명시합니다. 1.0.0 의 "한국어면 그대로 출력" 규칙은 삭제했습니다. (`InterpreterPrompt`)
3. **자막 정리** — 서버가 그래도 안내 문구를 보내거나 한국어를 "원문"으로 올리면 자막 목록에 넣지 않고,
   진행 중인 자막 줄에서도 감춥니다. (`CaptionFilter`)

블루투스 감지는 `registerAudioDeviceCallback` 을 메인 스레드로 받아 연결/해제가 배지에 바로
반영됩니다(1.0.2 부터는 장치 우선순위와 고정 장치 갱신까지 함께 처리).

## 오디오 설계 (이어폰이 핵심)

- **마이크**: 폰 내장 마이크를 `MediaRecorder.AudioSource.VOICE_RECOGNITION` 으로 엽니다.
  `VOICE_COMMUNICATION` 은 플랫폼에 "통화 중"이라고 알려 줘서, 많은 폰이 연결된 이어폰을
  HFP/SCO 로 끌어내립니다. 그러면 마이크 음질이 통화 품질로 떨어지고 이어폰이 미디어 경로를
  잃어 번역 음성을 들을 수 없습니다. `VOICE_RECOGNITION` 은 A2DP 를 그대로 두고 통화용
  에코 캔슬러도 걸지 않아 상대 목소리가 또렷하게 들어옵니다.
- **출력**: 24 kHz PCM16, `USAGE_MEDIA` + `CONTENT_TYPE_SPEECH`, 오디오 모드는 `MODE_NORMAL`.
  이어폰이 연결돼 있으면 `AudioTrack.setPreferredDevice()` 로 그 이어폰의 **미디어(A2DP)** 경로에
  고정해, 재생 도중 다른 장치로 새지 않게 합니다. 통화용 SCO 경로는 고정하지 않습니다(1.0.2).
- **내 말 통역**: `MODE_IN_COMMUNICATION` + 통신 장치를 폰 스피커로 지정하고 TTS 를
  `STREAM_VOICE_CALL` 로 재생해, 앞에 있는 사람이 듣게 합니다. 끝나면 `MODE_NORMAL` 로 되돌립니다.
- 상대 말을 통역하는 동안 `내 말 통역하기` 를 누르면 라이브 세션 마이크는 잠시 음소거되어
  내 한국어가 이어폰으로 통역되는 일이 없습니다.
- 번역이 재생되는 동안과 끝난 직후에는 에코 게이트가 마이크를 막습니다(위 1.0.1 항목 1).

## 동시통역 지시문

두 엔진 모두 같은 문장을 첫 줄로 받습니다 (`InterpreterPrompt.STRICT`).

```
You are a strict simultaneous interpreter. Translate everything you hear into natural Korean
immediately and concisely. NEVER answer questions, NEVER converse, NEVER add greetings or
explanations. Output ONLY the Korean translation. If what you hear is Korean - including your own
voice coming back from the phone speaker - or is not meaningful speech in Japanese, English or
Mandarin Chinese, do not translate, do not reply and stay completely silent: no text, no audio.
NEVER say or write filler such as "대기 중입니다", "기다리는 중", "listening" or "I am waiting".
When there is nothing to translate, silence is the only correct output.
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

- 상단: `🎧 실시간 통역` / `🤖 AI 비서` 탭, 오디오 출력 배지(이어폰 이름 / 폰 스피커)
- (통역 모드) 언어 칩 → 큰 시작/중지 버튼 → 상태 줄 → 자막 카드 → `내 말 통역하기` 카드
- (AI 비서 모드) 시작/중지 버튼 → 상태 줄 → `내 말`/`AI 답변` 대화 카드 → 글자 질문 입력창
- 자막/대화 히스토리는 최근 40개까지
