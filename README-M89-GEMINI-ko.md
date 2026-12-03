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
| `ai/live/GeminiLiveProtocol.kt` | `speechConfig`(ko-KR/Kore) 추가, 직결 프롬프트 반영 |
| `ai/live/GeminiLiveRelayReporter.kt` | `reservationId == "direct"`면 릴레이 호출 전부 차단 |
| `shared/.../prefs/AssistantPrefs.kt` | `DirectGemini`, `DirectGeminiSecrets`(Keystore) 추가 |
| `shared/.../ui/settings/SettingsScreen.kt`, `agent/DirectGeminiSettingsDestination.kt`, `ui/nav/AppRoute.kt` | 설정 화면 카드와 키 입력 UI |
| `app/build.gradle` | `applicationId` 분리, `versionName 2.5.3-m89g-diag` |
| `.github/workflows/android-apk.yml` | ubuntu-latest에서 arm64 debug APK 빌드 → artifact + `apk-latest` 릴리스 |

## 요금·한도

- Gemini Live 오디오: 입력 $0.005/분, 출력 $0.018/분 (10분 ≈ $0.23). 무료 등급은 rate limit이 있습니다.
- 키에 예산 알림을 걸어 두는 것을 권합니다(Google Cloud → 결제 → 예산 및 알림).

## 아직 안 되는 것

- **AI 사진(0x22/0x31 → AA15)**: 3차 진단 패치(2.5.3-m89g-diag)는 실패 화면에서 **실제 채널 상태**를 보여 줍니다. 고정 문구 대신 `photo=AA15 n=… b=… first=… cmds=AA14[…] notify=… afterShutter[0x22 0x31]=… gatt=AA12[AA13W,AA14N,AA15N] … err=…` 요약이 토스트에 뜨고, 같은 내용 + 전체 GATT UUID 목록이 **복사 가능한 다이얼로그**로 남습니다(이전 문구는 `AA15 notifies=0`처럼 원인을 구분하지 못했습니다). 연결할 때 안경이 실제로 노출한 **모든 서비스/특성**이 logcat(`EyevueGatt`)에 남고, AA14/AA15 외에 알림(NOTIFY/INDICATE)이 가능한 특성(33xx·56FF·AE0x 등)은 전부 구독해 **촬영 명령 직후 6초 안에 어느 특성이 응답했는지** 채널별로 셉니다. `Gemini Live`가 켜진 상태에서 테스트를 누르면 Live를 잠시 끄고(안내 토스트) 촬영합니다. 실기기 검증은 아직입니다.
- 릴레이 전용 기능(채팅 텍스트, 통역 플러그인 일부)은 직결 빌드에서 동작하지 않습니다.
- 안경 마이크를 Live 입력으로 쓰는 2단계 패치는 아직 넣지 않았습니다(현재는 폰 마이크/SCO).
