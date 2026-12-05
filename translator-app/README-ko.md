# 🎧 실시간 통역 (EarTranslator)

Bluetooth 이어폰 하나로 쓰는 초경량 **실시간 연속 동시통역** 앱입니다.

- **상대 말 → 한국어**: 버튼을 한 번 누르면 다시 누를 때까지 주변 음성을 계속 듣고, 들리는 대로
  한국어 음성(**이어폰**)과 큰 자막(**원문 + 한국어**)을 냅니다.
- **내 말 통역하기**: 내 한국어를 눌러 말하면 일본어/영어/중국어로 번역해 **폰 스피커**로 들려줍니다.
- **👥 동시대화통역**: 이어폰을 두 사람이 한쪽씩(L/R) 끼고 번갈아 말하면, 상대 언어로 번역해
  **상대방 귀에만** 들려줍니다 (1.0.4).
- 엔진은 **Gemini Live** 와 **OpenAI Realtime(GA)** 둘 다 지원하고, 설정에서 키를 넣고 `키 확인`으로
  바로 검증할 수 있습니다.

| 항목 | 값 |
| --- | --- |
| 앱 이름 | `실시간 통역` |
| 버전 | `1.0.15` (versionCode 16) — 1.0.0~1.0.14 위에 그대로 덮어쓰기 설치 |
| applicationId | `com.parkjunuk.eartranslator` |
| 빌드 | `translator-app/` (독립 Gradle 빌드, AGP 9.3.3 / Kotlin 2.4.21) |
| 서명 | `translator-app/debug.keystore` — `M89 비서`와 **같은 고정 debug 키** |
| APK | `earbud-translator-debug.apk` (`apk-latest` 릴리스) |
| minSdk / targetSdk | 29 / 36 |

`M89 비서`(`android/CyanBridge`, `com.parkjunuk.m89assistant`)와 applicationId 가 달라 한 폰에
나란히 설치되고, 서로의 업데이트에 영향을 주지 않습니다.

## 1.0.15 변경 (검은 화면 · 촬영 실패 수정)

실기기에서 1.0.14 뷰파인더를 열면 **화면이 검은 채로 남고**, 촬영을 누르면
**"사진을 찍지 못했습니다. 카메라 권한과 다른 앱의 사용 여부를 확인해 주세요."** 가 뜨던 문제를
고쳤습니다. 버튼은 `ready=true` 로 활성화되어 있었으니 권한도, 다른 앱도 원인이 아니었습니다.

**1) 원인 — 카메라를 열자마자 스스로 닫고 있었다 (`live/PhotoPreviewSession.kt`)**
- `openLocked()` 가 카메라를 bind 하고 `onStarted(hasFlash)` 로 "준비됐다"고 알린 뒤 **바로 return**
  했습니다. 세션을 붙잡아 두는 대기가 없었던 것입니다.
- 그래서 `open()` 의 `finally` 가 **곧바로 `release()`(`ProcessCameraProvider.unbindAll()`)를 실행**해,
  카메라가 열린 지 몇 밀리초 만에 닫혔습니다. 프리뷰는 검은 화면, 셔터를 누르면 이미 unbound 라
  촬영 실패.
- 이제 `onStarted` 뒤에 **`while (!closed) delay(100ms)`** 로 `close()` 까지 세션을 살려 둡니다
  (`live/PreviewLifetime.kt` — 순수 Kotlin 이라 JVM 테스트로 고정). `release()` 는 `close()` 나 예외
  때 **딱 한 번**(`releaseOnce()`)만 실행되고, `imageCapture`·`camera`·`provider` 를 비우며
  `SmartPhoneCamera.viewfinderActive` 를 항상 `false` 로 되돌립니다.

**2) `Dialog` 를 없애고 활동 창 위 전체 화면 오버레이로 (`ui/PhotoPreviewScreen.kt` · `MainActivity`)**
- 1.0.14 는 `Dialog` 라는 **별도 윈도우** 안에 `PreviewView` 를 띄웠고, CameraX 에 넘길
  `LifecycleOwner` 를 뷰의 컨텍스트에서 거슬러 찾았습니다. 윈도우·수명주기가 어긋날 수 있는 구조였습니다.
- 이제 뷰파인더는 활동의 창 위에 그리는 **전체 화면 오버레이**이고(뒤로 가기 = 닫기, `BackHandler`),
  `LocalLifecycleOwner.current` 를 `PhotoPreviewSession.open(view, owner)` 에 **직접** 넘깁니다.
  `ImplementationMode.COMPATIBLE` 은 그대로입니다.
- 셔터가 `takeJpeg()` 실패·타임아웃·unbound 상태를 만나면 **원인을 로그에 남깁니다**
  (`still capture failed (code=…)`, `no still: 12000 ms passed without a frame` 로그).

**3) 검증**
- `PreviewLifetimeTest` 4건 추가: 열려 있는 동안 카메라가 풀리지 않는지, 닫히면 즉시 풀리는지,
  `close()` 와 `finally` 가 겹쳐도 unbound 가 한 번인지, close 후 한 폴 이내에 끝나는지.
- `./gradlew testDebugUnitTest` **262건 전부 통과**(1.0.14 의 258 + 4). APK `versionCode 16 /
  1.0.15`, 기존 고정 debug 키(`387d7164…6025f2`)로 서명 — 1.0.14 위에 덮어쓰기 설치됩니다.

## 1.0.14 변경 (프리뷰 회전 · 화질 · 초점 · 조명)

실기기(삼성 갤럭시)에서 1.0.13 뷰파인더를 써 보고 주신 두 가지 — **"카메라가 세로로 옆으로 해서
세로로 보인다"**, **"화질이 별로 좋지 않다"** — 를 고쳤습니다.

**1) 프리뷰를 CameraX `PreviewView` 로 (새 `live/PhotoPreviewSession.kt`)**
- 1.0.13 은 Camera2 가 준 버퍼를 `TextureView` 에 직접 그리고 `Modifier.rotate` 로 돌렸습니다. 센서의
  90° 를 뷰가 모르는 채로 돌린 것이라, 기기에 따라 화면이 **옆으로 누워** 나왔습니다.
- 이제 Jetpack **CameraX**(`camera-core` · `camera-camera2` · `camera-lifecycle` · `camera-view` 1.6.2)
  의 **`PreviewView`**(`ScaleType.FILL_CENTER`)가 그립니다. 센서 방향과 화면 회전을 CameraX 가 자기
  서피스에 직접 적용하므로, 세로로 들든 옆으로 눕히든 **어떤 기기에서도 돌아가거나 늘어나지 않습니다**.
  앱 쪽 회전 계산(`PreviewGeometry`)은 통째로 사라졌습니다.
- 프리뷰 스트림은 **4:3 · 1440×1080** 을 요청합니다(1.0.13 은 화면 비율에 맞춘 720p). 사진도 같은 4:3
  이라 화면에서 구도 잡은 그대로가 사진에 담깁니다.
- 카메라 독점은 그대로입니다. 프리뷰가 열려 있는 동안 `SmartPhoneCamera.viewfinderActive` 와 카메라
  뮤텍스가 잠겨 AI 의 `take_photo` 는 기다리지 않고 "못 찍었다"로 답하며, 닫힐 때는
  `ProcessCameraProvider.unbindAll()` 로 **확실히** 반납합니다(취소·촬영·오류 어느 쪽이든 한 번만).

**2) 화질: 1920 px · 품질 92, 4 MP 센서 프레임**
- 뷰파인더 촬영은 CameraX **`ImageCapture`**(`CAPTURE_MODE_MAXIMIZE_QUALITY`)로 **센서 전체 해상도**를
  받아, 세워서 긴 쪽 **1920 px / JPEG 품질 92** 로 저장합니다(1.0.13 은 1024 px / 88). 약병 라벨,
  메뉴판 가격, 간판의 작은 글씨가 이제 획으로 남습니다. 숫자는 새 `live/PhotoQuality.kt` 에 모았고
  `PhotoQualityTest` 가 고정합니다.
- AI 가 스스로 찍는 `take_photo`(화면 없는 촬영)도 센서 프레임을 2 MP → **4 MP** 까지 받고 같은
  1920 px / 92 로 줄입니다.
- `📸` 로 라이브 세션에 보낼 때 사진이 **900 KB 를 넘으면** 그때만 1280 px / 85 사본을 만들어 보냅니다
  (느린 회선에서 답이 늦어지지 않게). `최근 사진` 과 `🔍 정밀 사진 분석` 은 늘 1920 px 원본을 씁니다.

**3) 초점과 조명**
- **탭 초점**: 뷰파인더 화면을 탭하면 그 지점에 초점을 맞추고(흰 원 표시, 1.1초 뒤 사라짐),
  `PreviewView` 의 미터링 팩토리가 화면 좌표를 센서 좌표로 바꿔 주므로 잘린 화면에서도 정확합니다.
- **AF 잠금**: 화면 없는 촬영은 셔터 전에 `AF_TRIGGER_START` 로 한 번 초점을 잡고
  `FOCUSED_LOCKED`(최대 700 ms)를 기다린 뒤 찍습니다. 연속 AF 가 헤매는 순간의 흐린 사진을 줄입니다.
- **🔦 조명 토글**: 상단에 조명 버튼(플래시가 있는 기기에서만 보임). 어두운 방에서 약병을 가까이
  들고 찍을 때 켜면 라벨이 읽힙니다. 뷰파인더를 닫으면 자동으로 꺼집니다.
- 메인 액티비티에 `configChanges="orientation|screenSize|..."` 를 넣어, 조준 중 폰을 돌려도 화면이
  재생성되며 프리뷰가 끊기지 않습니다.

- 유닛테스트 **258개** 통과 (1.0.13 의 258개에서 `PreviewGeometryTest` 10개를 걷어내고,
  `PhotoQualityTest` 7개 · `PhotoFocusTest` 3개를 더했습니다).
- `versionCode 15` / `versionName 1.0.14`, 같은 debug 키로 서명해 1.0.13 위에 덮어쓰기 설치됩니다.

## 1.0.13 변경 (카메라 프리뷰 — 보면서 찍기)

`📸 지금 보는 것 물어보기` 와 `🔍 정밀 사진 분석 (글자·가격 정확히)` 가 **보지 않고 찍던** 문제를
고쳤습니다. 1.0.5~1.0.12 는 버튼을 누르는 순간 카메라를 화면 없이 열어 자동노출만 기다렸다가 찍었기
때문에, 들고 있는 각도에 따라 약병 끝이나 흐린 모서리가 사진이 되고 그 사진을 AI 가 설명했습니다.

**1) 전체 화면 뷰파인더 (새 `live/PhotoPreviewSession.kt`, `ui/PhotoPreviewScreen.kt`)**
- 두 버튼 모두 **바로 찍지 않고**, 먼저 카메라의 **실시간 화면**을 전체 화면으로 띄웁니다.
- 위쪽에 지금 무엇을 하는지가 보입니다: `📸 지금 보는 것 물어보기` / `🔍 정밀 사진 분석`, 그 아래
  `원터치 모드` 칩(`💬 일반` · `📖 메뉴·가격` · `🇺🇸 영어` …)과 *찍고 싶은 것을 화면 가운데에 두세요*.
- 아래에 **`촬영해서 설명 듣기`**(📸) / **`촬영해서 정밀 분석`**(🔍) 큰 버튼과 **`취소`**, 위쪽에 **`✕`**.
- 사용자가 구도와 초점을 눈으로 확인한 뒤 누르면, **그 순간의 프레임**을 그 카메라 세션에서 바로
  스틸로 찍어(자동노출이 이미 수렴해 있어 사실상 즉시) 프리뷰를 닫고, 기존 흐름을 그대로 이어 갑니다.
  - 📸 → 실행 중인 AI 비서 세션에 사진과 질문을 보내 **음성으로 답변** (세션이 없으면 프리뷰를 여는
    순간 미리 연결해 두어 셔터 뒤 1초 안에 답이 시작됩니다).
  - 🔍 → 정밀 비전 모델(REST)이 읽고 **한국어로 읽어 줍니다**. 읽는 동안 마이크는 닫힙니다.
  - 두 경우 모두 `최근 사진` 카드가 새 사진으로 바뀌고, 사진은 1024 px 로 줄여 올립니다.
- 화면 비율: 카메라 스트림은 원래 가로(1920×1080)인데 폰 화면은 세로입니다. 새 `live/PreviewGeometry.kt`
  가 (센서 방향, 화면 회전)으로 **90° 회전**과 **회전 전 뷰 크기**를 계산해, 사진을 늘리지 않고
  화면을 꽉 채웁니다(남는 쪽은 잘림). 스트림은 화면 비율에 가장 가까운 것(보통 1280×720)을 고릅니다.
- 카메라 수명주기: 프리뷰가 열려 있는 동안 폰 카메라는 **프리뷰가 독점**합니다. 그 사이 AI 가 스스로
  `take_photo` 를 부르면 기다리지 않고 "못 찍었다"로 답합니다. 취소·촬영·오류 어느 쪽으로 끝나도
  `CameraDevice`·`CameraCaptureSession`·`ImageReader`·`Surface` 를 **한 번만** 닫고, 카메라가 열리지
  않으면 프리뷰 안에 이유와 **`다시 시도`** 버튼을 보여 줍니다.
- 카메라 권한이 없으면 기존처럼 권한을 요청하고, **허용되는 즉시** 눌렀던 버튼의 프리뷰가 열립니다.
- 검은 사진 방지(프레임 최소 4장 + AE 수렴 대기, 검은 프레임이면 +2 EV 로 1회 재촬영)는 그대로입니다.

- 유닛테스트 **258개** 통과 (1.0.12 의 248개 + `PreviewGeometryTest` 10개: 회전 각도, 회전 후 크기,
  화면을 채우는 배율, 스트림 선택).
- `versionCode 14` / `versionName 1.0.13`, 같은 debug 키로 서명해 1.0.12 위에 덮어쓰기 설치됩니다.

## 1.0.12 변경 (잡음 필터 · "불확실하면 침묵" · 상황 힌트)

실시간 통역 중 가끔 **아무도 하지 않은 말**이 나오던 문제를 세 갈래로 줄였습니다.

**1) 온디바이스 잡음·묵음 필터 (새 `live/AudioNoiseGate.kt`)**
- 마이크 100 ms 프레임(PCM16 16 kHz)의 RMS가 **250**(약 -42 dBFS, 방 소음 20~120 과 조용한 말소리
  400+ 사이) 보다 낮으면, 서버로 보내기 직전에 **같은 길이의 완전 무음**으로 바꿉니다. 소음 대신
  무음을 보내므로 서버는 100 ms 흐름을 그대로 보면서 조용한 구간을 조용하게 읽습니다.
- **500 ms 행오버**: 말이 끝난 뒤 500 ms 동안은 게이트를 열어 두어 `...입니다` / `...です` 같은
  조용한 어미가 잘리지 않습니다. 말이 시작되면 첫 프레임에서 바로 열려 지연이 없습니다.
- 위치: `InterpreterAudioIo` 캡처 루프에서 **에코 게이트를 통과한 뒤** 전송 직전. 앱이 내는 한국어
  번역음은 에코 게이트가 먼저 막으므로 게이트를 다시 열지 않습니다.

**2) "불확실하면 침묵" 강화**
- `InterpreterPrompt.NOISE_RULE` — *배경 잡음·숨소리·기침·짧은 군말·알아들을 수 없는 조각이면
  단어를 추측하거나 지어내지 말고 완전히 침묵(텍스트·오디오 모두)*, *환각 문장 금지* — 를 엄격
  규칙(`STRICT`)에 넣어 **실시간 통역 · 동시대화통역 · 짧은 지시문** 모두에 전달합니다. AI 비서
  지시문은 그대로입니다.
- OpenAI Realtime `server_vad` **threshold 0.5 → 0.6**: 컵 부딪히는 소리·숨소리·지나가는 차가
  "번역해야 할 한 턴"으로 잡히지 않게. `prefix_padding_ms` 250, `silence_duration_ms` 350 은 유지해
  응답 속도는 그대로입니다.

**3) 여행/상황 힌트 프리셋 (새 `prefs/SituationPreset.kt`)**
- **💬 일반**(기본, 힌트 없음) · **✈️ 여행·공항** · **🍽️ 식당·카페** · **🛍️ 쇼핑·면세** — 한 번
  누르면 그 상황의 문맥 문장이 지시문에 붙고 `EarPrefs` 에 저장되어 앱을 다시 켜도 유지됩니다.
- 예: *Context: a restaurant or cafe - ordering, the menu, paying, allergies and seating. Prefer
  natural restaurant vocabulary, and still translate only what was said: never guess a dish, a price
  or a request that was not heard.*
- 적용: Gemini `buildSetup`, OpenAI `buildSessionUpdate`, 그리고 **내 말 통역하기**(`Translator`)의
  한국어 프롬프트 한 줄(`상황: 식당·카페(주문·메뉴·계산·알레르기·좌석)...`).
- 화면: 실시간 통역·동시대화통역 탭의 언어 선택 **바로 아래 30 dp 한 줄 칩 4개**(320 dp 폰에서도
  한 줄: `💬 일반` `✈️ 여행` `🍽️ 식당` `🛍️ 쇼핑`), 설정 시트에는 전체 이름의 **`상황 힌트`** 섹션.
  세션 중에 바꾸면 언어를 바꿀 때처럼 세션을 다시 엽니다.

- 유닛테스트 **248개** 통과 (1.0.11 의 218개 + 30개: `AudioNoiseGateTest` 14, `InterpreterPromptTest` 9,
  `OpenAiInterpreterProtocolTest` 2, `GeminiInterpreterProtocolTest` 2, `TranslatorFastPathTest` 3).
- `versionCode 13` / `versionName 1.0.12`, 같은 debug 키로 서명해 1.0.11 위에 덮어쓰기 설치됩니다.

## 1.0.11 변경 (Gemini 용량 소진 안내)

Gemini 무료 할당량(일일 한도)이나 유료 키의 쿼터를 다 썼을 때, 화면마다 흩어져 있던
`HTTP 429` · `요청 한도를 넘었습니다` · 소켓 코드 대신 **같은 한국어 문장 하나**를 보여 줍니다.

- 문장: **`Gemini 사용 한도를 모두 썼거나 무료 용량이 소진되었습니다.`** / **`무료 키는 오후 5시
  (태평양 자정)에 초기화됩니다. 바로 쓰시려면 설정에서 유료 키로 바꾸거나 OpenAI로 전환해 주세요.`**
  - 무료 키만 있다고 단정하지 않습니다. 유료 키도 결제 한도를 다 쓰면 429 가 오기 때문에
    "사용 한도를 모두 썼거나 무료 용량이 소진" 으로 적어 두 쪽 모두 어색하지 않게 했습니다.
- 1분 속도 제한(`per minute` / `RPM` / `TPM`)이 문구에 분명하면 **`요청이 너무 빠릅니다. 잠시
  (10~30초) 뒤에 다시 시도해 주세요.`** 로 구분합니다.
- 판단은 새 `live/GeminiErrorFormatter.kt` 한 곳에서 합니다: HTTP **429**, Live `error` 프레임의
  `code: 429` / `RESOURCE_EXHAUSTED`, 그리고 **1008/1011** 종료 중 사유에 quota·rate limit 이 있는
  경우. 반대로 사유 없는 1008/1011(설정 거부·서버 오류)이나 400(`exceeds the limit`)은 용량 소진으로
  보지 않아, 잘못된 설정은 그대로 재연결하고 거부된 요청은 자기 문구를 유지합니다.
- 적용 경로: 한 문장 번역(`Translator`)과 정밀 사진 분석(`VisionAnalyzer`)은 용량 소진이면 5개
  모델 체인을 끝까지 돌지 않고 바로 안내하며, 실시간 통역(`GeminiInterpreterSession`)은 설정 6단계를
  재시도하거나 6번 재연결하지 않고 한 번에 안내하고 멈춥니다. `키 확인`(`KeyCheck`)도 첫 거부에서
  바로 알려 줍니다.
- 화면: 하단 오류 배너(`MainScreen` `ErrorCard`)가 안내 문구에 카드 전체 폭을 주고, 길면 카드 안에서
  스크롤되도록 해 두 줄 문장이 잘리지 않고 그대로 읽힙니다.
- **AI Studio 한도 확인 바로가기는 넣지 않았습니다** (요청대로). 1.0.10 의 공식 잔액 확인 버튼
  2개(`🌐 Gemini 잔액 확인` · `🌐 OpenAI 잔액 확인`)는 그대로입니다.
- 유닛테스트 **218개** 통과 (1.0.10 의 205개 + `GeminiErrorFormatterTest` 13개).
- `versionCode 12` / `versionName 1.0.11`, 같은 debug 키로 서명해 1.0.10 위에 덮어쓰기 설치됩니다.

## 1.0.10 변경 (설정 — 공식 잔액 바로가기 버튼만)

1.0.9 에서 넣었던 **`💳 예상 잔액 · 사용량` 카드를 모두 걷어내고**, 설정 화면에 **각사 공식 잔액
확인 페이지로 가는 버튼 2개만** 남겼습니다. 잔액은 앱의 추정치가 아니라 각사 공식 페이지에서 보는
것이 맞다는 판단입니다.

- 위치: API 키 입력칸과 `키 확인`/`닫기` 줄 **바로 아래**, 1.0.6 톤의 작은 화이트 카드(1dp 보더)
  안에 버튼 두 개를 한 줄로.
  - **`🌐 Gemini 잔액 확인`** → `https://aistudio.google.com/spend`
  - **`🌐 OpenAI 잔액 확인`** → `https://platform.openai.com/settings/organization/billing/overview`
- 두 버튼은 폰의 기본 브라우저로 해당 페이지를 엽니다. 화면이 좁으면 다음 줄로 자연스럽게 내려갑니다.
- 함께 걷어낸 코드: `live/UsageTracker.kt` 와 그 테스트, 실시간 세션의 초 단위 사용량 계량과 30초
  저장(`GeminiInterpreterSession`·`OpenAiInterpreterSession`), 프로토콜의 `usageMetadata` /
  `response.done` 사용량 파싱, `Translator`·`VisionAnalyzer` 의 호출당 비용 계산, `EarPrefs` 의
  충전액·사용액 저장. 백그라운드에서 아무것도 세지 않습니다.
- 1.0.8 까지의 기능(검은 사진 수정 · 원터치 6종 · 마크다운 제거 · L/R 동시대화통역 · AI 비서)은
  그대로입니다.
- 유닛테스트 **205개** 통과 — 1.0.8 과 같은 수입니다(1.0.9 의 잔액·사용량 테스트 31개가 코드와 함께
  빠졌습니다).
- `versionCode 11` / `versionName 1.0.10`, 같은 debug 키로 서명해 1.0.9 위에 덮어쓰기 설치됩니다.

## 1.0.8 수정 (검은 사진 · 원터치 4개 언어 · 마크다운 제거)

### 1) 검은 사진 — 노출이 오르기 전에 찍히던 문제 (`SmartPhoneCamera`)
- **원인**: 오프스크린 `SurfaceTexture` 프리뷰를 **고정 350 ms** 만 돌린 뒤 바로 스틸 촬영했습니다.
  삼성 갤럭시 등에서는 AE(자동노출)가 센서 게인을 올리기 전이라 JPEG 이 새까맣게 찍혔고,
  `gemini-3.8-flash` 가 "완전히 검은 단색 화면만 보입니다"라고 답했습니다.
- **수정**: 프리뷰를 `ImageReader`(YUV_420_888)로 받아 **프레임마다 즉시 close** 합니다. 버퍼 큐가
  차서 스트림이 멈추면 AE 도 멈추기 때문에, 버퍼를 계속 비워 AE 가 워밍업 내내 돌게 하는 것이 핵심입니다.
  촬영 조건은 **실제 프리뷰 프레임 4장 이상 + `CONTROL_AE_STATE` CONVERGED/LOCKED**, 하한
  **700 ms**, 상한 **1200 ms**(AE 가 끝내 수렴하지 않는 어두운 방에서도 사진은 나와야 하므로).
  스틸 요청에는 `CONTROL_AE_MODE_ON_AUTO_FLASH`(플래시 없는 폰은 `ON`)와
  `CONTROL_AF_MODE_CONTINUOUS_PICTURE` 를 명시합니다. 프리뷰 타깃을 거부하는 기기에서는 프리뷰 없이
  세션을 한 번 더 열어 사진만이라도 건집니다.
- **안전장치**: 캡처 JPEG 의 평균 휘도(Rec. 601)가 **5/255 미만**이면 검은 프레임으로 보고, 프리뷰를
  **400 ms** 더 돌린 뒤 **1회만** 재촬영합니다(노출 보정 범위가 허용하면 +2 EV). 판별 로직은
  Android 를 모르는 순수 함수 `PhotoBrightness` 로 분리해 유닛테스트로 고정했습니다.
- 촬영에 걸리는 시간은 0.35초에서 **0.7~1.2초**로 늘고, 검은 프레임이면 0.4초가 더 붙습니다.
  밝은 사진 한 장을 위해 지불하는 값입니다.

### 2) 원터치 모드 6종 (`OneTouchMode` · `OneTouchCard`)
- `💬 일반` · `📖 메뉴·가격` 에 **`🇺🇸 영어` · `🇯🇵 일본어` · `🇨🇳 중국어` · `🇵🇭 필리핀어`** 를 더했습니다.
- 배치는 **2줄 균등 그리드**입니다. 윗줄은 `일반`·`메뉴·가격` 이 반씩, 아랫줄은 네 언어가 1/4씩 —
  360 dp 폰에서도 잘리지 않고, 스크롤도 없습니다.
- 선택한 언어는 `📸 지금 보는 것 물어보기`(라이브 세션)와 `🔍 정밀 사진 분석`(REST 비전 모델) 양쪽
  프롬프트에 반영됩니다. 간판·안내문·메뉴를 읽어 **원문과 한국어 번역을 함께** 적고, 글자가 없는
  사진이면 보이는 사물과 상황을 설명합니다.

### 3) 정밀 분석 결과의 마크다운 제거 (`VisionAnalyzer.cleanMarkdown`)
- 스크린샷에 `* **요약:**` 처럼 별표가 그대로 보이던 것을 **`• 요약:`** 으로 정리합니다. `**`, `__`,
  `#` 제목, 백틱, 남은 `*` 를 지우고 연속 빈 줄은 한 줄로 줄입니다. 카드에 보이는 글자와 TTS 가 읽는
  글자가 같은 문자열이라, 읽어 줄 때도 기호가 섞이지 않습니다. 프롬프트에도 마크다운 금지 문장을 넣어
  두 겹으로 막습니다.

### 4) 검증
- 유닛테스트 **205개** 통과(1.0.7 의 188 + 워밍업·검은 프레임 10, 마크다운 3, 6종 모드 2, 원터치
  그리드 2). 실기기 촬영 밝기는 사용자 폰에서 최종 확인이 필요합니다.
- `versionCode 9` / `versionName 1.0.8`, 같은 debug 키로 서명해 1.0.7 위에 덮어쓰기 설치됩니다.

## 1.0.6 디자인 개편 (전체 UI · 언어 칩 정렬)

기능은 하나도 건드리지 않고 화면 전체를 다시 그렸습니다. 카메라·정밀분석·웹검색·L/R 채널·에코게이트·
마이크 분리는 1.0.5 그대로이고, 바뀐 것은 색·간격·정렬뿐입니다.

### 1) 언어 칩이 더 이상 잘리지 않습니다
- **실시간 통역**: `자동(일/영/중/필)` 을 폭 전체 칩으로 올리고, `일본어·영어·중국어·필리핀어` 네 개를
  한 줄에 `weight(1f)` 로 4등분했습니다. 1.0.5 처럼 옆으로 밀어야 보이는 칩은 없습니다.
- **내 말 통역하기**: `영어·일본어·중국어·필리핀어` 네 칩을 `weight(1f)` 로 4등분해 좌우 여백이
  카드 테두리와 칼같이 맞습니다.
- **동시대화통역**: `L(왼쪽 귀)` / `R(오른쪽 귀)` 를 작은 카드 두 개로 묶고, 카드 머리에 L/R 배지·
  귀 이름·선택된 언어 배지를 두었습니다. 다섯 언어는 `3 + 2` 균등 그리드(`gridRows`)로 놓아
  `필리핀어` 만 둘째 줄로 떨어지던 모양을 없앴습니다. 둘째 줄은 반 칸 여백으로 가운데 정렬해
  위 줄과 칩 폭이 같습니다.

### 2) 모던한 라이트 테마 (`ui/Theme.kt`)
- 배경 `#F7F8FA`, 카드 순백 `#FFFFFF` + 1 dp 보더 `#E5E8EB` + 16 dp 라운드(그림자 대신 선).
- 포인트 컬러 딥 인디고 `#1D4ED8`, 보조 에메랄드-틸 `#0D9488`, 글자는 `#111827` / `#4B5563` /
  `#98A2B3` 세 단계로만 씁니다. 기본 Material 연보라(`surfaceVariant`)와 짙은 청록은 없앴습니다.
- 상단 세 탭은 `#F0F2F5` 트랙 안에서 선택된 탭만 흰 카드로 떠 있는 **필 세그먼트**입니다. 폰 폭이
  좁으면 이모지를 빼고 이름만 써서 `동시대화통역` 이 잘리지 않게 합니다.
- 시작 버튼은 인디고 그라데이션 62 dp, 동작 중에는 레드 그라데이션. 상태 줄은 작은 점(초록=동작 중)과
  `⚙️ 설정` 캡슐. 출력 배지·자막 카드·`AI 비서` 카드·설정 시트까지 같은 카드/칩 규칙을 씁니다.
- 라이트 전용 테마입니다(시스템 다크 모드여도 같은 화면). 상태바·내비게이션 바도 `#F7F8FA`.

### 3) 검증
- 유닛테스트 **183개**(기존 175 + 칩 그리드 8) 통과. 새 테스트는 다섯 언어가 3+2 로 나뉘는지,
  빠지거나 중복되거나 순서가 바뀌지 않는지, 네 칩이 한 줄에 들어가는지를 확인합니다.
- `versionCode 7` / `versionName 1.0.6`, 같은 debug 키로 서명해 1.0.5 위에 덮어쓰기 설치됩니다.

## 1.0.5 추가 (🤖 AI 비서에 스마트폰 카메라 · 정밀 사진 분석)

`M89 비서` 의 `AI 대화` 화면에 있던 사진 기능을, 안경 카메라 대신 **스마트폰 후면 카메라**로
`🤖 AI 비서` 탭에 그대로 넣었습니다. 안경(320×180)보다 훨씬 선명한 **1024 px JPEG** 이라 메뉴판·가격표
글자가 잘 읽힙니다.

### 1) 카메라 권한과 촬영기 (`SmartPhoneCamera`)

- `AndroidManifest.xml` 에 `android.permission.CAMERA` 를 추가하고, 첫 실행 때 마이크 권한과 함께
  요청합니다. **거부해도 통역·AI 대화는 그대로** 되고, 사진 카드에만 `권한 허용` 줄이 나타납니다.
- 촬영은 Camera2 한 장 캡처입니다. 미리보기 화면으로 넘어가지 않고, 후면 카메라를 열어 한 장 찍은 뒤
  센서 방향만큼 돌려 세우고, 긴 쪽을 1024 px 로 줄여 JPEG(품질 88)로 압축합니다. 갤러리에는 저장하지
  않습니다. 열기·세션·촬영마다 타임아웃이 있고, 실패하면 `null` 을 돌려줘 AI가 "사진을 못 찍었다"고
  말하게 합니다(대화가 멈추지 않도록). 📸·🔍·AI의 자율 촬영이 겹치지 않도록 촬영은 한 번에 하나씩입니다.
- AI 비서가 대화 중 스스로 찍는 `take_photo` 도구는 `M89 비서 1.0.7` 에서 검증된 그대로입니다.
  Gemini 는 `googleSearch` 와 `functionDeclarations` 를 함께 선언하고, 거부당하면
  "둘 다 → 카메라만 → 검색만 → 도구 없음" 순서로 안전하게 내려갑니다(카메라를 마지막까지 지킴).
  OpenAI 는 `web_search` 옆에 `take_photo` 함수를 등록하고, 같은 순서로 내려갑니다.

### 2) `🤖 AI 비서` 탭의 세 카드

- **카드 1** `📸 지금 보는 것 물어보기`(초록 강조): 한 장 찍어 실행 중인 라이브 세션(Gemini Live /
  OpenAI Realtime)에 사진과 질문을 **한 턴**으로 보내고 음성으로 답을 듣습니다. 세션이 꺼져 있으면
  자동으로 시작해 연결을 기다렸다가 보냅니다. `🔍 정밀 사진 분석 (글자·가격 정확히)` 는 라이브 세션과
  별도로 고성능 비전 모델(Gemini `gemini-3.8-flash` → `gemini-3.5-flash-lite` → `gemini-3.6-flash` →
  `gemini-3-flash-preview` → `gemini-2.5-flash-lite`, OpenAI
  `gpt-4o-mini` → `gpt-4o`)에 사진을 보내 정확히 읽고, 한국어 텍스트로 보여 주며 이어폰/스피커로
  한국어 음성으로 읽어 줍니다(`TtsSpeaker`). 읽는 동안에는 라이브 세션 마이크를 잠시 닫아, 폰이 자기
  소리를 다시 듣고 번역하지 않게 했습니다.
- **카드 2** `원터치 모드`: `💬 일반` · `🇯🇵 일본어` · `📖 메뉴·가격` 칩. 고른 모드는 📸 질문과 🔍 분석
  프롬프트에 그대로 들어가고(`OneTouchMode`), 앱을 껐다 켜도 유지됩니다(`EarPrefs.oneTouchMode`).
- **카드 3** `최근 사진`: 방금 찍은 사진 미리보기(`ImageBitmap`)와 해상도(예: `1024 × 768`),
  찍은 지 얼마나 됐는지, `🔍 다시 분석` 버튼.
- `🔍 정밀 분석` 결과는 별도 카드에 큰 글씨로 남고 `🔊 다시 듣기`·`닫기` 가 있습니다.

### 3) 기존 기능 보존

- `🎧 실시간 통역` · `👥 동시대화통역` · `🤖 AI 비서` 세 탭과 1.0.1~1.0.4 기능(에코 차단, 필리핀어,
  마이크 분리, L/R 채널 분리, 웹 검색)은 그대로입니다. 새 도구(`take_photo`)는 `🤖 AI 비서` 에서만
  선언되고, 통역 모드는 예전처럼 도구가 없습니다.
- 유닛테스트 **175개**(기존 144 + 신규 31) 전부 통과. 기존 테스트 중 "AI 비서 도구 1개"를 확인하던
  부분만 새 구성(검색 + 카메라)에 맞게 고쳤습니다.

## 1.0.4 추가 (👥 동시대화통역 — 이어폰 L/R 한쪽씩)

이어폰을 **두 사람이 한쪽씩** 끼고 마주 앉아 번갈아 말하는 모드입니다. 상단 탭이
`🎧 실시간 통역` · `👥 동시대화통역` · `🤖 AI 비서` 세 개가 됩니다.

### 1) L / R 언어 고르기

- `👥` 화면 맨 위에 `👂 L` 줄과 `👂 R` 줄이 있고, 각 줄에 **한국어 · 영어 · 일본어 · 중국어 ·
  필리핀어** 다섯 칩이 그대로 있습니다(기본값 L = 한국어, R = 영어).
- 고른 두 언어는 `EarPrefs.leftLanguage` / `EarPrefs.rightLanguage` 에 저장되고, 앱을 껐다 켜도 유지됩니다.
  언어를 바꾸면 라이브 세션이 그 자리에서 다시 연결됩니다(두 언어가 지시문의 일부이기 때문).
- 화면 아래 카드에 "블루투스 규격상 마이크는 스마트폰 마이크(1개)로 함께 듣고, AI가 언어를 구분해
  왼쪽(L)과 오른쪽(R) 귀로 각각 번역해 들려줍니다. 번갈아 말씀하세요." 안내가 늘 보입니다.

### 2) L/R 스테레오 분리 재생

- `DUAL_EAR` 모드에서만 `AudioTrack` 을 **24 kHz 스테레오**(`CHANNEL_OUT_STEREO`)로 열고, 모노
  PCM16 을 `L, R, L, R` 인터리브로 바꿉니다(`StereoPcm`). **왼쪽 전용**은 `(sample, 0)`,
  **오른쪽 전용**은 `(0, sample)` 입니다. `🎧 실시간 통역`·`🤖 AI 비서` 는 1.0.3 그대로 모노(양쪽 귀).
- 번역이 어느 귀로 갈지는 **번역문의 문자**로 정합니다(`DualEarRouter`). 한글이면 한국어 쪽 귀,
  가나가 있으면 일본어 쪽 귀, 한자만 있으면 중국어(짝에 중국어가 없으면 일본어) 쪽 귀, 라틴 문자면
  영어/필리핀어 쪽 귀입니다. `[TO_L]` 같은 태그를 지시하지 않는 이유는 **음성 모델이 태그를 소리 내
  읽을 수 있기 때문**입니다.
- 첫 음절이 엉뚱한 귀로 새지 않도록, 전사(자막)가 도착하기 전의 오디오 청크는 `DualEarPlayback` 이
  최대 **350 ms** 모아 두었다가 귀가 정해지는 즉시 그 귀 하나로만 한 번에 씁니다. 350 ms 가 지나도
  판별되지 않으면(영어/필리핀어처럼 같은 문자를 쓰는 짝, 또는 방금 말한 사람 기준) **안전하게**
  재생합니다. 발화가 끝나면(`turnComplete` / `response.done`) 남은 오디오를 흘려보내고 다음 줄은
  다시 판별합니다.

### 3) 양방향 지시문 (`InterpreterPrompt.dualEarInstruction`)

- "L 은 한국어, R 은 일본어" 처럼 두 언어를 이름으로 못박고, `leftLang` 이 들리면 **즉시
  `rightLang` 으로만** 번역해 R 귀로, `rightLang` 이 들리면 **즉시 `leftLang` 으로만** 번역해 L 귀로
  보내라고 지시합니다.
- 질문에 답하지도, 잡담하지도, 방향을 말로 알리지도 말고 **오직 번역문만** 출력하라고 못박습니다.
  자기 목소리가 되돌아온 것은 번역하지 말 것, `대기 중입니다`·`기다리는 중` 같은 안내 문구 금지도
  그대로 유지됩니다.
- 1.0.0~1.0.3 의 `STRICT` 문구(한국어는 늘 자기 소리이므로 침묵)는 이 모드에 쓰지 않습니다. 여기서는
  **한국어도 두 사람 중 한 명의 실제 말**이기 때문입니다.
- Gemini: 이 모드에서는 `speechConfig.languageCode` 를 `ko-KR` 로 못박지 않습니다(두 언어를 번갈아
  말해야 하므로). OpenAI: 입력 전사 언어도 고정하지 않습니다(말하는 사람이 매번 바뀌므로).

## 1.0.3 수정 (필리핀어 · 빠른 번역 · 이어폰 마이크 · AI 실시간 검색)

### 1) 필리핀어(타갈로그어) 추가

- `내 말 통역하기` 영역 안에 `🇺🇸 영어` `🇯🇵 일본어` `🇨🇳 중국어` `🇵🇭 필리핀어` 칩이 들어가, 설정
  화면을 열지 않고 한 번 눌러 바꿉니다(`PartnerLanguage.PTT_CHIPS`).
- 실시간 동시통역 칩은 `자동(일/영/중/필)` · `일본어` · `영어` · `중국어` · `필리핀어` 다섯 개이고,
  `InterpreterPrompt` 의 지시문(STRICT 문구 포함)과 자동 인식 안내에도 Filipino/Tagalog 가 들어갑니다.
- 폰 음성 엔진이 `fil-PH` 를 모르면 `tl-PH`, 둘 다 없으면 영어 음성(`en-US`)으로 필리핀어 문장을
  읽어 줍니다. 그래도 없으면 글자로만 보여 줍니다(`TtsSpeaker`, `PartnerLanguage.ttsTags`).

### 2) "내 말 통역하기" 번역 속도

- **없는 모델을 먼저 부르던 낭비 제거**: `gemini-3.8-flash` 는 실제로 없는 이름이라 매번 404 왕복을
  기다린 뒤에야 실제 모델로 갔습니다. 이제 `gemini-2.5-flash-lite` → `gemini-2.5-flash` 순서로 바로
  부릅니다. (`Translator.geminiModelChain()`)
- **thinking 지연 제거**: Gemini 요청 `generationConfig` 에
  `thinkingConfig: {"thinkingBudget": 0}` 을 넣어 첫 토큰까지의 "생각" 시간을 없앴습니다.
- **타임아웃·재시도 최적화**: 연결 5초 / 읽기 20초 / 전체 25초, 한도(429)·과부하(5xx)는 0.4초 뒤 한 번
  더, 키 오류(401/403)와 잘못된 요청(400)은 즉시 실패. 네트워크 실패는 다음 모델로 넘어갑니다.
- **OpenAI 경로**: 전사에 `language=ko` 를 못박아 언어 추정을 생략하고, `gpt-4o-mini` 답변 길이를
  제한해 왕복을 줄였습니다.
- **TTS 준비**: 화면이 열릴 때와 녹음 시작 때 음성 엔진을 미리 띄워(`TtsSpeaker.prepare`) 첫 문장이
  엔진 초기화를 기다리지 않게 했고, 말 속도도 1.0 배로 올렸습니다.

### 3) 이어폰 마이크 / 스마트폰 마이크 분리

- **내 말 통역하기**: 블루투스 이어폰이 연결돼 있으면 **이어폰 마이크**로 녹음합니다. 우선순위는
  BLE(LE Audio) → 블루투스 SCO → 유선 → USB 이고(`MicInputPolicy`), SCO 는 통화 채널을 잠시 열었다가
  (최대 0.6초 대기) 녹음이 끝나는 즉시 `clearCommunicationDevice` / `stopBluetoothSco` /
  `MODE_NORMAL` 로 되돌립니다(`AudioRouting.openEarbudMic` / `closeEarbudMic`). 이어폰이 없거나
  경로를 열지 못하면 스마트폰 마이크로 자동 폴백합니다.
- 버튼 아래에 `🎙 이어폰 마이크` / `🎙 스마트폰 마이크` 를 표시하고, 녹음 중에는 그 마이크 이름을
  그대로 보여 줍니다.
- **실시간 동시 통역 시작**은 그대로 스마트폰 마이크(`VOICE_RECOGNITION`) + `MODE_NORMAL` + A2DP
  출력입니다. 이어폰이 HFP 로 끌려가 통역 소리가 끊기는 일이 없습니다.

### 4) AI 비서 — "실시간 접근 권한이 없다" 해결

- Gemini Live: `AssistantMode.ASSISTANT` 일 때 `setup.tools = [{"googleSearch": {}}]` 를 실어 Google
  검색 그라운딩을 켭니다. 통역 모드는 도구가 없습니다(번역 대신 행동하지 못하게).
- OpenAI Realtime: 같은 모드에서 `session.tools` 에 `web_search` 함수를 등록하고,
  `response.function_call_arguments.done` 이 오면 앱이 Responses API(`POST /v1/responses`,
  `gpt-4o-mini`, `tools:[{"type":"web_search_preview"}]`)로 검색한 뒤
  `conversation.item.create(function_call_output)` + `response.create` 로 결과를 돌려줍니다
  (`WebSearchTool`, `OpenAiInterpreterSession.runToolCall`).
- `InterpreterPrompt.ASSISTANT` 에 날씨·날짜/시간·뉴스·환율·주가·가격은 반드시 검색 도구를 불러
  최신 결과로 답하고 "실시간 데이터에 접근할 수 없다"고 말하지 말라는 규칙을 넣었습니다.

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
  에코 캔슬러도 걸지 않아 상대 목소리가 또렷하게 들어옵니다. 이 규칙은 **실시간 동시 통역**에만
  적용되고, **내 말 통역하기**는 1.0.3 부터 연결된 이어폰 마이크를 씁니다(녹음 동안만 SCO/통신
  장치를 열고 끝나면 즉시 원복).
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
voice coming back from the phone speaker - or is not meaningful speech in Japanese, English,
Mandarin Chinese or Filipino, do not translate, do not reply and stay completely silent: no text,
no audio. NEVER say or write filler such as "대기 중입니다", "기다리는 중", "listening" or
"I am waiting". When there is nothing to translate, silence is the only correct output.
```

언어 칩(`자동(일/영/중/필)`, `일본어`, `영어`, `중국어`, `필리핀어`)을 고르면 그 언어를 알려 주는 한 줄이
뒤에 붙고, 출력 언어는 항상 한국어(`ko-KR`)입니다.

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

## 화면 (1.0.6)

- 상단: 필 세그먼트 탭 `실시간 통역` / `동시대화통역` / `AI 비서`, 오디오 출력 배지(이어폰 이름 / 폰 스피커)
- (통역 모드) `자동` 전체 폭 칩 + 4개 언어 한 줄 → 시작/중지 버튼 → 상태 줄 → 자막 카드 → `내 말 통역하기` 카드
- (동시대화통역 모드) L/R 카드(머리: 배지·귀 이름·선택 언어, 아래: 3+2 언어 그리드) → 시작/중지 버튼
  → 상태 줄 → 자막 카드 → L/R 안내 카드
- (AI 비서 모드) 시작/중지 버튼 → 상태 줄 → `내 말`/`AI 답변` 대화 카드 → 글자 질문 입력창
- 자막/대화 히스토리는 최근 40개까지
