# M89-S(Eyevue 계열) × CyanBridge 소스 분석

- 대상 저장소: `https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK`
- 분석 기준 커밋: `53977c9dfbf801f87c189e63355d9ac98e70b2dd` (main, 2026-11-30, "Document catalog-based EyeVue firmware acceptance")
- 라이선스: Apache-2.0 (단, 벤더 SDK·GPL-3.0 MoYoung SDK 등 혼합 라이선스)
- 로컬 사본: `/workspace/projects/m89-gemini-app` (44 MB)
- 가져온 방법: 이 작업 환경은 사용자 GitHub 연결이 없어 `git clone`이 차단되어(403/`GitHub is not connected`), `codeload.github.com`의 main 브랜치 tarball로 받아 압축을 풀었다. 따라서 `.git` 이력과 서브모듈(`android/CyanBridge/app/src/main/myvu-upstream`)은 포함되어 있지 않다. 서브모듈은 공개 저장소(`FerSaiyan/Meizu-Myvu-Client`, main, 375 KB)이므로 빌드 전에 받으면 된다(아래 7장).

---

## 0. 결론 요약

1. 사용자의 M89-S(`m89-s21c5`, JL7018F6, 기본 앱 Genimiro `com.genimiro.aiapp`)는 **HeyCyan이 아니라 Eyevue 계열(AA12/AA13/AA14/AA15 GATT + `AB55`/`AC55` 프레임) 프로토콜**로 동작한다. 두 번째 스크린샷의 "Eyevue connected / 배터리 70%"는 `EyevueProtocol.parseBattery()`가 실제 안경 프레임을 해석한 결과이므로, 제어 채널이 살아 있음이 입증되었다.
2. HeyCyan 강제 전환은 답이 아니다. HeyCyan은 전용 GATT 서비스 `de5bf728-…`가 없으면 모든 명령이 무시된다. 같은 저장소 `GattServiceProbe.kt` 주석에 **"M89-S-0395를 HeyCyan으로 수동 지정했더니 HeyCyan 서비스가 없어 모든 명령이 버려졌다(log_mwrbx20e)"**는 실패 기록이 남아 있다.
3. Eyevue 경로에는 이미 필요한 것이 거의 다 있다: BLE 연결·배터리·저장공간, AI 사진(0x22/0x31 → AA15 JPEG 스트림), 안경 마이크(0x57 → 0x46 Opus 40바이트), Wi-Fi 앨범 동기화·라이브 프리뷰, Gemini Live용 사진 공급(`GlassesAiPhotoCapture`).
4. **유일한 큰 구멍은 Gemini Live의 인증 경로**다. 릴리스 빌드에는 개인 API 키로 직접 붙는 코드가 없고, `cyanbridgelabs.com` 릴레이에서 계정 토큰으로 세션 토큰을 받아야 한다. 반면 코드에는 이미 `LiveTokenConfig.apiKey` + `x-goog-api-key` 헤더, 클라이언트가 직접 setup을 만드는 경로, 9분 세션 재연결, 컨텍스트 압축이 있어 **토큰 공급자 한 개만 교체하면** `wss://generativelanguage.googleapis.com/...BidiGenerateContent`로 붙는다.
5. 기존 GitHub Actions 4개는 모두 **self-hosted(homelab) 러너 전용 + 업스트림 저장소에서만 실행**되도록 막혀 있어 포크에서 APK를 자동 빌드하지 못한다. 포크용 워크플로를 새로 만들어야 한다(7장, `ci-draft/android-apk.yml`).

---

## 1. 앱 구조

```
android/CyanBridge/            메인 안드로이드 앱 (Kotlin + Compose)
  app/                         applicationId com.fersaiyan.cyanbridge, versionName 2.5.1 (40)
  shared/                      KMP 공통 모듈(:shared) – prefs, 프로토콜, 화면 상태, Compose UI
  llama-runtime/               llama.cpp JNI (:llama-runtime, CMake)
  app/libs/glasses_sdk_20250723_v01.aar   HeyCyan(Oudmon) BLE SDK
  app/libs/moyoung_glasses_sdk_…aar, libvlc-cyan-3.7.7.aar
heycyan-core/                  HeyCyan 코어(합성 빌드 includeBuild)
ios/                           iOS(KMP 호스트) – 이번 작업 범위 밖
.github/workflows/             CI 4종(모두 self-hosted)
```

- Kotlin 파일 1,334개, 약 124만 줄 규모. `app/src/main/java/com/fersaiyan/cyanbridge/` 아래에 `devices/`(기기별 매니저), `glasses/`(공통 촬영 소유권), `ai/`(Live·질문·라우터), `audio/`, `ui/` 가 있다.
- 빌드 파일: `android/CyanBridge/build.gradle.kts`(plugin alias만), `app/build.gradle`(Groovy, 464줄), `gradle/libs.versions.toml`.

---

## 2. 기기 분류: 왜 `m89-s21c5`가 Eyevue가 되는가

### 2.1 분류 순서 (`devices/DeviceClassifier.kt`, `shared/.../devices/BleDeviceClassifier.kt`)

1. **광고 서비스 UUID를 이름보다 먼저** 검사한다.
   - `0000aa12-…` → `EYEVUE`
   - `0000fdb3-…` → TUNEBUDS, `00000bd3/bd1` → MEIZU_MYVU, `fb349b5f-…` → MEMOMIND, `0000fea8-…` → MOYOUNG
   - HeyCyan 서비스(`de5bf728-d711-4e47-af26-65e3012a5dc7`)가 광고에 있으면 HEY_CYAN
2. 그다음 제조사 ID, 이름 휴리스틱(`w620`, `eyevue`, `heycyan`/`cyan`/`O_`/`Q_`/`M02S_`/`CY nn_`, `ray-ban`, `myvu`, `memomind`, `buds` …) 순.
3. 페어링 화면(`ui/DeviceBindDestination.kt`)은 소비자 프로토콜(HeyCyan/EyeVue/TuneBuds/MoYoung)을 고르면 **GATT 서비스 목록을 짧게 열어 확인**한다(`devices/GattServiceProbe.kt`, 8초 타임아웃). 다른 계열이면 "These glasses use the X protocol"로 바꾸도록 안내하고, 아는 계열이 없으면 "CyanBridge does not recognise these glasses"를 띄운다.

`m89-s21c5`라는 이름에는 Eyevue/HeyCyan 힌트가 없으므로, Eyevue 분류는 **AA12 서비스가 존재한다는 뜻**이다. 이어서 연결·배터리(70%)까지 성공했으므로 AA12/AA13/AA14가 실제로 동작한다.

### 2.2 첫 화면의 "Eyevue error"에 대하여

`EyevueManager.updateError()`가 `connectionLabel = "Eyevue error"`로 바꾸는 지점은 GATT 연결 실패·서비스 탐색 실패·알림 설정 실패·명령 쓰기 실패다(`devices/eyevue/EyevueManager.kt:608`, `EyevueGattClient.connect()`의 `IOException`들). 흔한 원인은 (a) Android GATT 133(일시적), (b) Genimiro/폰 설정이 같은 안경을 잡고 있어 링크 충돌, (c) 연결 직후 서비스 탐색 전에 링크가 끊김. 두 번째 시도에서 붙었으므로 프로토콜 불일치가 아니라 일시적 링크 문제로 보는 것이 타당하다. 재현 시 `adb logcat -s EyevueGatt Eyevue`와 진단 이벤트 `BLE / pairing protocol check`(서비스 목록 포함)를 보면 원인이 남는다.

### 2.3 HeyCyan으로 바꾸면?

- HeyCyan 명령은 모두 `BleOperateManager`(Oudmon SDK) → `LargeDataHandler.glassesControl()`을 타고 **de5bf728 서비스**로 나간다. 이 서비스가 없으면 `connectDirectly()`는 붙어도 명령이 전부 드롭된다(위 주석의 실제 사례).
- 즉 HeyCyan 강제 전환은 "연결은 되는데 아무 동작도 안 하는" 상태가 된다. **하지 말아야 할 선택**이다.

---

## 3. Eyevue 프로토콜 구현부 (요청하신 촬영·이미지·음성·Live 중심)

### 3.1 GATT·프레임

| 항목 | 값 | 코드 |
|---|---|---|
| 서비스 | `0000aa12-0000-1000-8000-00805f9b34fb` | `shared/.../devices/eyevue/EyevueProtocol.kt:36` |
| 명령 쓰기 | AA13 | `COMMAND_WRITE_UUID` |
| 명령 알림 | AA14 | `COMMAND_NOTIFY_UUID` |
| 사진 알림 | AA15 | `PHOTO_NOTIFY_UUID` |
| 펌웨어(JieLi) | AE00 RCSP (있으면 사용) | `EyevueGattClient`의 RCSP 경로 |
| 송신 프레임 | `AB 55 len_hi len_lo cmd payload… crc` | `buildDatagram()` |
| 수신 프레임 | `AC 55 …` (같은 포맷) | `parseDatagram()` |
| CRC | `(cmd + Σpayload) & 0xFF` | `crc()` |
| MTU | 협상 후 `mtu` 사용, 쓰기 분할 | `EyevueGattClient` |

### 3.2 주요 커맨드 (EyevueProtocol)

- 상태: 배터리 23(수신 83), 저장공간 22, 미디어 수 64, 펌웨어/장치정보 85, 고객/프로젝트 100, 음성비서 상태 113/114, 볼륨 105, 시간 89, 착용감지 4
- 촬영: **AI 사진 34(0x22) 값 0x31** (`AB 55 00 03 22 31 53`) / 일반 촬영 0x30(저장+LED), 영상 35/36, 녹음 52
- 사진 수신: 151 시작 → 152 데이터(각 패킷 앞 4바이트 청크 주소, 실제 JPEG는 9번째 바이트부터) → 153 종료 (`EyevuePhotoAssembler`, 최대 4 MB, JPEG 시그니처 검증)
- 음성: **87(0x57)** 로 스트림 열기 → 0x46(70) 알림으로 40바이트 Opus 패킷, 151/153으로 시작/종료, 86(0x56)으로 중지
- Wi-Fi/전송: 57(0x39, AP/P2P), 103(0x67, 라이브 시작), 68(0x44, 전송 완료/삭제)
- 반대 방향: 37(SSID), 66(썸네일 수), 72(상태), 83(배터리), 100(고객), 151~153(사진/음성 데이터), 69(녹화 상태)

### 3.3 사진 촬영 → AI 이미지 수신

```
[안경 터치/버튼 or 앱 버튼]
  → DeviceManagerRegistry (wakeWordEvents) → DeviceConnectionCoordinator.onEyevueWakeWord()
  → ImageQuestionCapture.handleGlassesImageButtonPressed(photo = EyevueQuestionPhoto)
  → EyevueQuestionPhoto.capture() → EyevueManager.capturePhotoForAi(12 s)
       ├ send(AB 55 00 03 22 31 53)   // AI shutter
       ├ AA15 알림: 151(시작) → 152(JPEG 청크) → 153(끝)
       ├ EyevueFrameDecoder → EyevuePhotoAssembler → ByteArray(JPEG)
       └ GlassesPhotoValidation.requireJpeg() (SOI/EOI + BitmapFactory 디코드 확인)
  → QuestionPhotoSource가 파일로 저장(Eyevue_AI_*.jpg) → 질문 흐름(ImageQuestionFlow)으로 전달
```

- 일반 앨범용 고화질은 이 경로가 아니라 **Wi-Fi 전송**이다: `EyevueManager.requestWifiInfo()`(57) → `EyevueWifiTransport` → `http://<안경 IP>/?custom=1&cmd=3001&par=1` XML 인덱스 → 파일 다운로드 → cmd 68로 완료/삭제 통보. 라이브 프리뷰는 cmd 103 + LibVLC(`EyevueLiveForegroundService`).
- 앱 화면의 "사진 찍기"는 `manager.takeManualPhoto()`(0x30, 안경에 저장)이고, **AI 질문용은 반드시 0x31**이다(0x30은 AA15 스트림을 돌려주지 않음 — 프로필 주석).

### 3.4 음성 스트리밍(안경 마이크)

- `EyevueMicCapture`(`customization/GlassesMicCaptures.kt:137`) → `EyevueManager.startMicStream()` → cmd 87 → 0x46 알림(40바이트 Opus 다수) → `GlassesMicFraming.eyevuePackets()` → `MemoMindOpusDecoder`로 16 kHz mono PCM16 → `OpusMicCapture`가 20 ms 패킷 단위로 길이/무음/끊김을 관리.
- 안경 터치로 시작되는 AI 웨이크워드도 같은 151(음성 시작) 프레임으로 감지해 `wakeWordEvents`를 발생시킨다(`EyevueManager.handleFrame`).
- 프로필(`GlassesFamilyProfile.kt`의 `eyevue`)은 `audio = bluetoothHeadsetAudio` → **질문 녹음은 기본적으로 폰의 Bluetooth 헤드셋(SCO/HFP) 입력**, 즉 폰이 안경을 헤드셋으로 잡고 있을 때 안경 마이크를 쓴다. 안경 BLE Opus 스트림은 웨이크워드/특정 기능에서 사용.

### 3.5 Gemini Live 연동 상태

- `GeminiLiveClient`(오디오 PCM 16k 업로드/24k 재생, `GeminiLiveProtocol` setup, `GeminiLiveVisionController`)는 기기 독립적이다.
- Live 중 사진은 `GeminiLiveGlassesImageCapture` → `GlassesAiPhotoCapture`(EYEVUE 소스 = `capturePhotoForAi()`) → Live 소켓의 `realtimeInput`/`clientContent`로 **직접** 전송된다. 릴레이를 거치지 않는다.
- 오디오 입력: `GeminiLiveAudioIo`는 폰 `AudioRecord` + `BluetoothCommunicationRoute`(MODE_IN_COMMUNICATION, `startBluetoothSco`, Android 12+ `setCommunicationDevice`)를 쓴다. 벤더 PCM 입력은 현재 **Mentra 전용**(`startMentraInput`), Eyevue Opus 스트림을 Live 입력으로 넣는 경로는 아직 없다(→ 개선 항목, 5.6).
- 세션 유지: setup에 `contextWindowCompression`(trigger 25,000 / target 8,000)과 `sessionResumption`을 넣고, **9분마다 소켓을 닫아 resumption handle로 재연결**한다(`SESSION_RESUMPTION_RECONNECT_MS = 9분`). 그래서 10분 연결 제한·15분 오디오 세션 제한을 넘겨 계속 대화할 수 있다. `goAway`는 로그만 남긴다.

---

## 4. AI 호출 경로와 릴레이 지점

| 기능 | 현재 경로 | 코드 |
|---|---|---|
| Gemini Live (실시간 대화) | `GeminiLiveClient` → `DefaultGeminiLiveTokenProvider` → `https://cyanbridgelabs.com/api/pro/live/token`(Pro) 또는 `/api/pro/live/free`(무료) → 릴레이가 만든 WebSocket URL·ephemeral 토큰 | `ai/live/GeminiLiveTokenProvider.kt` |
| Live 사용량/진단 | `/api/pro/live/usage`, `/vision`, `/end` (계정 토큰 없으면 no-op) | `ai/live/GeminiLiveRelayReporter.kt` |
| 사진 질문(Pro 선택) | `ImageQuestionFlow` → `CliRelayClient.imageQuery()` → `POST /image-query` | `ai/questions/ImageQuestionFlow.kt:608` |
| 사진 질문(Local 선택) | `LocalModelsProvider` — LiteRT 온디바이스 또는 **OpenAI 호환 원격 서버**(`RemoteOpenAiPrefs`) | `localmodels/provider/LocalModelsProvider.kt` |
| 음성 질문 | Pro+Live 모델이면 Live로, 아니면 릴레이(오디오 지원 모델) 또는 로컬 | `VoiceQuestionFlow.kt` |
| 텍스트 질문 | `AssistantProviderQueries` → 릴레이 `chat` 또는 로컬 | `ai/questions/AssistantProviderQueries.kt:147` |
| 통역 플러그인 | `HandsFreeTranslatorService` → `CliRelayClient.chat` (릴레이 전용) | `plugins/handsfreetranslator/` |

### 4.1 직접 Gemini API 키를 넣을 수 있는 지점 (이미 존재하는 것)

- `LiveTokenConfig.apiKey: String?` 필드 — `buildConnectRequest()`가 있으면 `x-goog-api-key` 헤더로 보낸다(`GeminiLiveProtocol.kt:234`). 주석에 "Direct provider always does."라고 명시되어 있다.
- `apiKey`가 있고 `setupJson`이 없으면 **클라이언트가 setup을 직접 만든다**(systemInstruction, tools, realtimeInputConfig, contextWindowCompression, sessionResumption 포함).
- `freeTier=false`, `economy=false`면 URL을 가공하지 않고 그대로 쓴다. `requiresExplicitRestart()`도 false가 되어 재연결이 막히지 않는다.
- 디버그 빌드에는 `GeminiLiveDebugEndpoint`(파일의 ws 주소로 우회)만 있고, **릴리스 빌드에는 직접 키 공급자가 없다**.

### 4.2 코드 수정 없이 오늘 바로 되는 우회

설정 → Local(로컬) 선택 → Local Models 화면의 Remote 서버에

- Base URL: `https://generativelanguage.googleapis.com/v1beta/openai/`
- 모델: `gemini-3.8-flash`
- API 키: 개인 Gemini 키
- Enabled: 켜기

→ 사진·음성·텍스트 질문이 Gemini로 직접 간다(`MediaInferenceRouting`: LOCAL을 고르면 로컬 모델이 없어도 LOCAL로 유지). Gemini의 OpenAI 호환 API는 `image_url`(base64 data URL)과 `input_audio`를 모두 지원한다(공식 문서 확인).

한계: **실시간 Live 대화와 통역 플러그인은 릴레이 전용**이라 이 우회로는 안 된다. Live까지 개인 키로 쓰려면 아래 설계가 필요하다.

---

## 5. 빌드·CI 분석

### 5.1 버전·툴체인

| 항목 | 값 | 근거 |
|---|---|---|
| Gradle wrapper | 9.6.1 | `gradle/wrapper/gradle-wrapper.properties` |
| AGP | 9.3.3 | `gradle/libs.versions.toml` |
| Kotlin | 2.4.21 (KSP 2.3.14) | 동일 |
| JDK | 17 (`sourceCompatibility/targetCompatibility`, `jvmTarget 17`) | `app/build.gradle` |
| compileSdk | **37.1** (minorApiLevel 1) | `app/build.gradle` |
| targetSdk / minSdk | 36 / 28 (Meta DAT 포함 시 29) | 동일 |
| NDK / CMake | 27.2.12479018 / 3.22.1 | `llama-runtime/build.gradle.kts` |
| ABI | arm64-v8a, x86_64 (`-PtestAbi=`로 하나만) | 동일 |
| versionCode/Name | 40 / 2.5.1 | `app/build.gradle` |
| applicationId | `com.fersaiyan.cyanbridge` | 동일 |

### 5.2 빌드 조건(중요)

1. **Meta DAT SDK**: `META_GITHUB_TOKEN`(read:packages)이 없으면 Meta 지원을 빼고 minSdk 28로 빌드된다. 로그에 경고만 남고 빌드는 계속된다(우리 용도엔 문제 없음).
2. **릴리스 빌드 게이트**: `assembleRelease`/`bundleRelease`는 `-PlocalLiteRtNpuAarPath=<다운로드 모드 NPU AAR>`를 요구하고, 그 AAR에 Qualcomm/MediaTek/Google Tensor/Samsung 디스패치가 모두 있어야 한다. 없으면 `-PreleaseWithoutNpu=true`로만 가능. 이 AAR은 저장소에 없고 `tools/litert-npu/package_npu_aar.py`로 직접 만들어야 한다.
3. **서명**: `keystore.properties`가 있으면 release 키로 서명하고, **debug 빌드도 그 키로 서명**한다(데이터 보존 목적). 없으면 기본 debug 키.
4. **서브모듈**: `android/CyanBridge/app/src/main/myvu-upstream`(FerSaiyan/Meizu-Myvu-Client)의 `com.myvu.*`를 5곳에서 import한다(`MeizuMyvuManager` 등). 없으면 컴파일 실패. `checkout`에 `submodules: recursive` 필요.
5. **의존성 저장소**: google, mavenCentral, jitpack(XXPermissions, LoadingDialog, BaseRecyclerViewAdapterHelper), JetBrains Compose dev, GitHub Packages(Meta). `includeBuild(../../heycyan-core)` 합성 빌드.
6. **NPU/llama 네이티브**: `:llama-runtime`이 CMake로 arm64-v8a + x86_64를 빌드한다. 개인용은 `-PtestAbi=arm64-v8a`로 절반으로 줄일 수 있다.

### 5.3 GitHub Actions 현황

| 워크플로 | 트리거 | 러너 | APK |
|---|---|---|---|
| `android-self-hosted.yml` | push/dispatch (android/**, heycyan-core/**) | `[self-hosted, linux, x64, homelab]` + `if: github.repository == 'FerSaiyan/…'` | debug APK 아티팩트 업로드(7일) |
| `android-tasker-hil.yml` | main 등 push/dispatch | 동일 self-hosted, 업스트림 전용 | HIL(실기기/에뮬레이터) |
| `jev-like-local-agent.yml` | 특정 브랜치 | self-hosted | 테스트만 |
| `ios-kmp-host.yml` | shared/** push | `macos-15` (GitHub 호스팅) | iOS 시뮬레이터 빌드 |

- **`.github/workflows/android-apk.yml`은 존재하지 않는다.**
- Android 3개는 모두 self-hosted + 업스트림 저장소 조건이라 **포크에서는 절대 실행되지 않는다.** 포크용 워크플로를 새로 만들어야 한다(→ `PLAN-ko.md` 6장, `ci-draft/android-apk.yml`).
- 로컬 빌드는 이 작업 환경에 JDK/Android SDK가 없어 시도하지 못했다(`java: not found`). 빌드 검증은 GitHub Actions 또는 사용자 PC(Android Studio/JDK 17)에서 해야 한다.

---

## 6. 실기기 확인 결과(2026-12-03 저녁)와 남은 퍼즐

사용자 스크린샷으로 확인된 것:

| 항목 | 결과 | 의미 |
|---|---|---|
| 연결·배터리 | "Eyevue connected", 70% | AA12/AA13/AA14와 Eyevue 명령 체계가 실제로 동작 |
| 블루투스 오디오 | "소리 잘 들려요" | 안경이 HFP 헤드셋으로 잡혀 Live/질문 음성이 안경 스피커로 나감 |
| 음성 질문 | 동작(중복 요청 안내 "A voice question is already active" 확인) | 질문 녹음·라우팅 정상, 중복 방지 가드도 동작 |
| **AI 사진** | **실패**: "Eyevue did not return a photo. Please try again.", 배터리 `--%`로 복귀 | `0x22 0x31` → AA15 스트림 경로가 M89-S에서 성립하지 않음. 실패 직후 링크/상태가 초기화되어 배터리 표시가 비워짐 |

즉 **제어·오디오는 해결, 남은 것은 카메라 촬영·전송 프로토콜 하나**다. 이어지는 `GENIMIRO-APK-분석.md`가 그 퍼즐을 푸는 절차와 현재까지의 단서를 담는다.

### 6.1 Eyevue 구현의 한계(사진 경로)

- `EyevueManager.capturePhotoForAi(timeoutMs = 12_000)` → `NativeGlassesPhotoCapture.receive()`:
  1. `GlassesPhotoCapture.withCapture(EYEVUE)`로 카메라 소유권 획득
  2. `sendNow(AB 55 00 03 22 31 53)` 한 번
  3. **12초 안에** AA15로 151(시작)→152(데이터)→153(끝)이 와서 JPEG가 완성되기를 기다림
  4. 실패 시 `GlassesPhotoTransferException` → 토스트 문구
- 이 구현은 "명령 한 방 → 안경이 곧바로 이미지를 밀어준다"는 가정이다. M89-S/Genimiro 쪽 단서(`AbAppCamera.openCloseCamera`/`respondCameraOpen`, `AbPhotoLibrary.letDeviceSendPhotoByElementIndex` 등)는 **카메라 열기 핸드셰이크 → 촬영(기기에 저장) → 인덱스로 사진 요청 → 전송 종료 통보**라는 다른 순서를 가리킨다. 0x22 0x31을 받아도 스트림을 시작하지 않는 것이 설명된다.
- 12초는 BLE 전송 시간으로도 빠듯할 수 있다(8MP JPEG가 수백 KB면 10~30초). 두 원인(프로토콜 불일치·타임아웃)을 로그로 구분해야 한다.

## 7. 실기기에서 아직 확인되지 않은 것

| 항목 | 확인 방법 | 판정 기준 |
|---|---|---|
| AI 사진(0x22 0x31 → AA15) | **실패 확인(2026-12-03)** — `GENIMIRO-APK-분석.md`의 HCI 캡처로 실제 시퀀스 확인 필요 | HCI에 카메라 열기/촬영/인덱스 요청이 보이는지 |
| 안경 마이크(0x57 → 0x46) | 안경 터치로 AI 웨이크워드 → 질문 | `Eyevue frame cmd=70` 로그, PCM 디코드 성공 |
| 일반 촬영(0x30)·앨범 동기화 | 사진 1장 찍고 "미디어 동기화" | Wi-Fi SSID 수신, XML 인덱스, 파일 다운로드 |
| 라이브 프리뷰(cmd 103) | 대시보드 라이브 프리뷰 | RTSP/LibVLC 화면 |
| Live 세션 9분 재연결 | Live 10분 이상 대화 | "Reconnecting" 후 대화 지속 |

음성/오디오는 확인됐고, 사진만 남았다. 사진이 해결되면 이번 목표(사진→Gemini Vision, 음성 대화, 통역)의 전제가 모두 충족된다.

---

## 부록: Genimiro APK 분석 결과 요약

상세는 `GENIMIRO-APK-분석.md`. 요지만:

- APK: `com.genimiro.aiapp` 1.0.67-gp(67), 148,714,357 bytes, SHA-256 `7b5f939d87220ec5d8663281b91a38f088ea8ef29db076aee0947523f6c62cec` (2026-12-03 내려받음).
- DEX 8개, 네이티브 `.so` 없음. SDK 구성: `com.watchfun`(번역/AI), `com.sjbt.sdk`·`com.base.sdk`(워치/글래스 SDK), `com.jieli`(OTA·RCSP), 난독화된 `com.sdk.sc`(SCBleSdk), `com.genimiro.aiapp`(앱).
- UUID 상수: **AA12/AA13/AA14/AA15**(Eyevue와 동일), AE00/AE01/AE02(JieLi), 33F3~33F6, 56FF/57FF, DF11~DF14, FEF5/FFE5/FFE9.
- 사진 관련 API: `AbAppCamera.openCloseCamera/respondCameraOpen/startCameraPreview/getObserveCameraTakePhoto`, `AbPhotoLibrary.letDeviceSendPhotoElementCount/Names/ByElementIndex/EndSendPhotoState`, `NewAiService.startPhotoCapture/startPhotoRecognition`.
- 시사점: 카메라를 먼저 열고(핸드셰이크), 촬영은 기기에 저장한 뒤 **인덱스로 사진을 요청해 받는** 구조. CyanBridge의 "촬영→즉시 AA15 푸시" 가정과 다르다.
- 정확한 커맨드 바이트는 HCI 스누프 로그(2단계)로 확정하는 것이 가장 빠르고 확실하다.

---

## 부록 2: 새 계열을 추가해야 할 경우 손대는 곳

HCI 분석 결과 M89-S가 Eyevue와 명령 체계까지 같다면 `EyevueProtocol`에 상수만 추가하면 되고, 정말 다른 계열이면 아래를 새 `DeviceClass`로 추가한다.

- `shared/devices/DeviceClass.kt`, `BleDeviceClassifier`, `DeviceClassifier`, `GlassesFamilyProfile.kt`
- `ui/DeviceBindDestination.kt`(connect 분기), `ui/main/DeviceManagerRegistry.kt`, `ui/main/glasses/*`
- `customization/GlassesMicCaptures.kt`, `glasses/GlassesAiPhotoCapture.kt`, `ai/questions/QuestionPhotoSources.kt`, `ai/live/GeminiLiveImageButtonRouter.kt`

작업량은 Eyevue 재사용 대비 3~5배다. **Eyevue로 제어·오디오가 붙은 지금은 마지막 수단이다.**
