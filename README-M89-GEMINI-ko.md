# M89 Gemini — 개인 Gemini API 키 직결 안경 앱

CyanBridge(안경 제어 앱)에 **개인 Gemini API 키로 Google에 직접 붙는** 기능을 넣은 개인용 빌드입니다.
CyanBridge 계정·릴레이 서버 없이 Gemini Live(실시간 음성 대화)와 안경 사진 질문을 씁니다.

- 앱 이름: **M89 Gemini**
- 패키지(applicationId): `com.parkjunuk.m89gemini` — 정식 CyanBridge 앱(`com.fersaiyan.cyanbridge`)과 함께 설치할 수 있습니다. 같은 안경을 두 앱이 동시에 잡으면 충돌하므로 한 번에 하나만 연결하세요.
- 기준 소스: `FerSaiyan/Alternative-HeyCyan-App-and-SDK` (Apache-2.0, 커밋 `53977c9`) + 이 저장소의 패치

## 설치

1. GitHub → **Releases** → `apk-latest` → `m89-gemini-debug.apk` 내려받기 (로그인 필요)
   또는 **Actions → Android APK → 최근 실행 → Artifacts → m89-gemini-debug-apk**
2. 폰에서 APK 설치(출처를 알 수 없는 앱 허용)
3. 안경(M89-S)을 앱 **기기 연결**에서 Eyevue로 연결

## 내 Gemini 키 넣기

1. https://aistudio.google.com/apikey 에서 API 키 발급
2. 앱 **설정 → 내 Gemini 키 (직접 연결)**
3. 키 붙여넣기 → **저장** → **키 확인**(모델을 쓸 수 있는지 Google에 조회)
4. 모델·음성·언어(기본 `gemini-4-live` / `Kore` / `ko-KR`) 선택, 시스템 프롬프트는 비우면 기본 한국어 비서 프롬프트 사용

키는 Android Keystore로 암호화된 저장소(`direct_gemini_secrets`)에만 저장되고, `generativelanguage.googleapis.com` 외에는 전송되지 않습니다. 코드·커밋에는 키가 들어가지 않습니다.

## 동작 방식(패치 내용)

| 파일 | 역할 |
|---|---|
| `agent/DirectGeminiPrefs.kt` | 키·모델·음성·언어·프롬프트 저장/읽기 |
| `ai/live/DirectGeminiTokenProvider.kt` | 개인 키로 Live 세션 설정 생성(릴레이 대체), `?key=` 인증 |
| `ai/live/DirectGeminiEndpoint.kt` | "직접 연결이 설정돼 있으면 공급자 반환" 단일 진입점 |
| `ai/live/GeminiLiveForegroundService.kt`, `GeminiLiveDestination.kt` | 두 Live 진입점(안경 질문·앱 화면)에 직결 공급자 연결 |
| `ai/live/GeminiLiveProtocol.kt` | setup 생성: `speechConfig`를 `generationConfig` 안에 넣고(6차), `turnCoverage`를 유효한 enum으로 고침, 전체/최소 두 가지 setup |
| `ai/live/GeminiLiveClient.kt` | 시작 감시(핸드셰이크 20초·setup 25초), setup 거부 시 최소 setup 1회 재시도, 네트워크 경로 1회 재시도, 실패 보고 |
| `ai/live/GeminiLiveFailureReport.kt`, `GeminiLiveFailureActivity.kt`, `GeminiLiveFailureNotifier.kt` | 실패 원인(종료 코드·서버 error JSON·보낸 setup)을 화면·알림으로 보여 주고 복사 |
| `ai/live/DirectGeminiLiveProbe.kt` | `키 확인`이 실제 Live WebSocket + setup + `setupComplete`까지 시험 |
| `ai/live/BoundedDns.kt` | DNS 조회 5초 제한(응답 없는 리졸버가 핸드셰이크를 영원히 붙잡던 문제) |
| `ai/live/GeminiLiveRelayReporter.kt` | `reservationId == "direct"`면 릴레이 호출 전부 차단 |
| `shared/.../prefs/AssistantPrefs.kt` | `DirectGemini`, `DirectGeminiSecrets`(Keystore) 추가 |
| `shared/.../ui/settings/SettingsScreen.kt`, `agent/DirectGeminiSettingsDestination.kt`, `ui/nav/AppRoute.kt` | 설정 화면 카드와 키 입력 UI |
| `app/build.gradle` | `applicationId` 분리, `versionName 2.5.6-m89g-live` |
| `.github/workflows/android-apk.yml` | ubuntu-latest에서 arm64 debug APK 빌드 → artifact + `apk-latest` 릴리스 |

## 요금·한도

- Gemini Live 오디오: 입력 $0.005/분, 출력 $0.018/분 (10분 ≈ $0.23). 무료 등급은 rate limit이 있습니다.
- 키에 예산 알림을 걸어 두는 것을 권합니다(Google Cloud → 결제 → 예산 및 알림).

## 아직 안 되는 것

- **AI 사진(0x22/0x31 → AA15)**: 5차 패치(2.5.5-m89g-rx)에서 안경이 실제 사진 13,762바이트(30패킷)를 AA15로 보내는 것까지 확인했고, 그 바이트의 프레임 형식을 Genimiro APK의 `v05` 수신 파서로 확정했습니다. AA15 프레임은 `52 58 | len(빅엔디안, payload+2) | cmd | payload | crc8 | crc16(2)`이고 **프레임 길이는 len+6**, `crc8 = (cmd + Σpayload) & 0xFF`입니다(실측 첫 패킷 `52 58 00 07 97 00 00 34 5C 02 29 58 52`에서 0x29가 정확히 그 CRC). 맨 끝 `58 52`는 "XR" 구분자가 아니라 CRC16입니다. 이제 (1) AA15를 이 길이 기준으로 잘라 여러 프레임이 한 notify에 붙거나 한 프레임이 여러 notify로 쪼개져도 조립하고, (2) 0x98 청크의 4바이트 청크 주소를 건너뛴 뒤 JPEG/PNG 시그니처가 실제로 나오는 조립을 고르며(프리픽스 0/2/8도 시도), (3) 앞뒤 잡음은 컨테이너 경계로 잘라내고 BitmapFactory 디코드까지 통과한 것만 씁니다. 실패하면 진단에 `rx[frames=.. crc=../.. chunks=.. payloadBytes=.. declared=.. prefix=.. size=.. container=.. head=.. tail=.. unwrappedFirst=..]`가 찍힙니다. 4차 패치(2.5.4-m89g-fix)의 세션 락 수정은 그대로 유지됩니다.
- 릴레이 전용 기능(채팅 텍스트, 통역 플러그인 일부)은 직결 빌드에서 동작하지 않습니다.
- 안경 마이크를 Live 입력으로 쓰는 2단계 패치는 아직 넣지 않았습니다(현재는 폰 마이크/SCO).

## 6차 패치 (2.5.6-m89g-live) — Live가 "Initializing Live" 뒤 조용히 멈추던 문제

증상: 사진 질문 뒤 **"라이브를 초기화 중입니다"** 만 나오고 응답이 없고, 알림은 `Connecting to Google` 에서 멈춘 채 `Microphone: off`, `STOP LIVE` 배너도 없었습니다(세션이 시작 직후 끝나 서비스 알림이 사라짐).

원인은 두 가지가 겹친 것입니다.

1. **setup(세션 설정) JSON이 현행 `BidiGenerateContent` 스펙과 달랐습니다.** `speechConfig`(ko-KR/Kore)를 `setup` 바로 아래에 넣었는데, 이 필드는 `setup.generationConfig` 안에 있어야 합니다. 최상위 `speechConfig`는 알 수 없는 필드라 서버가 `1007 Invalid JSON payload received`로 setup 전체를 거부하고 `setupComplete`를 보내지 않습니다. 함께 `realtimeInputConfig.turnCoverage`에 `TURN_INCLUDES_AUDIO_ACTIVITY_AND_ALL_VIDEO`(없어진 enum)를 쓰고 있어 역시 거부 사유가 됩니다. 직결 경로 setup은 이 저장소에서 한 번도 실제 세션으로 검증된 적이 없어(릴레이 경로는 서버가 만든 setup을 그대로 되돌려 씀) 두 오류가 그대로 남아 있었습니다. 이제 `generationConfig.speechConfig`로 옮기고 `turnCoverage`를 `TURN_INCLUDES_ALL_INPUT`으로 고쳤습니다.
2. **연결 단계에 시간 제한이 없었습니다.** 핸드셰이크가 열리지 않으면 알림이 `Connecting to Google`에 영원히 머물렀습니다(OkHttp는 DNS 조회에 제한이 없고, Live 소켓은 `readTimeout(0)`이라 TLS/응답 대기도 무한).

패치 내용:

- **setup 수정**: `speechConfig`를 `generationConfig` 안으로, `turnCoverage`를 유효 enum으로. setup은 이제 `전체`(VAD·압축·재개·전사)와 `최소`(model·generationConfig·systemInstruction) 두 종류이고, 서버가 `전체`를 거부하면(1007/1008/error 프레임) **최소 setup으로 한 번 자동 재시도**합니다.
- **시작 감시**: 핸드셰이크 20초, `setupComplete` 25초. 넘으면 소켓을 끊고 다른 네트워크 경로(인터넷 경로 ↔ 기본 경로)로 한 번 재시도한 뒤, 그래도 안 되면 실패로 확정합니다. `Connecting to Google`에 영원히 멈추는 상태는 없어졌습니다.
- **DNS 5초 제한**(`BoundedDns`)과 **검증된(validated) 인터넷 네트워크 우선** 선택: 안경 Wi-Fi Direct에 프로세스가 묶여 있을 때 응답 없는 리졸버/경로가 핸드셰이크를 붙잡지 못하게 합니다.
- **무음 실패 제거**: 실패하면 ①화면에 `Gemini Live 오류` 다이얼로그(종료 코드·서버 error JSON·보낸 setup, **복사** 버튼), ②알림(세션 알림이 사라져도 남는 별도 오류 알림, 탭하면 같은 화면), ③한국어 음성 안내가 나옵니다. 세션 정지 후 TTS가 잘리지 않도록 서비스를 6초 더 유지합니다.
- **`키 확인`이 진짜 검사**: 예전에는 `GET /v1beta/models/{model}`만 조회해 "키 확인 완료"를 띄웠지만(그래서 Live가 안 되는 키도 통과), 이제 같은 WebSocket에 같은 setup을 보내 `setupComplete`를 기다립니다. 결과와 실패 세부(복사 가능)를 설정 화면에 그대로 보여 줍니다.
