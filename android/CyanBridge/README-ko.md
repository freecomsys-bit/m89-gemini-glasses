# M89 비서 (com.parkjunuk.m89assistant)

M89-S 안경 + 개인 Gemini API 키만으로 도는 초경량 전용 앱입니다.
기존 CyanBridge 빌드(2.5.6-m89g-live, `com.parkjunuk.m89gemini`, 166 MB)와 **나란히 설치**되도록
applicationId와 서명이 분리되어 있습니다. 같은 안경에 두 앱이 동시에 붙지는 않으니, 비교할 때는
한 앱에서 연결을 해제한 뒤 다른 앱에서 연결하세요.

## 구성 (단일 `:app` 모듈)

| 탭 | 내용 |
|---|---|
| 🎙️ AI 대화 | 안경 연결 배지 · 실시간 AI 비서(기본 `gemini-4-live`) · 🔍 정밀 사진 분석(`gemini-3.8-flash` → `gemini-2.5-flash` 폴백, 한국어 TTS) · 최근 안경 사진 크게 보기/다시 찍기 |
| 🗣️ 통역 | 일본어/영어/중국어 · 내가 말하기(폰 스피커 출력) · 상대 말 듣기(블루투스/이어피스로 나만 듣기) |
| 📷 카메라 | 일반 사진 촬영(`0x22 30`) · 동영상 녹화 시작/중지(`0x23`/`0x24`) |
| ⚙️ 연결·설정 | 안경 검색/연결/해제 · API 키(Keystore 암호화) · 키 확인(Live probe) · 모델/목소리/언어 · 자동 촬영 · 맞춤 프롬프트 |

## 실기기에서 검증해 온 코드 (그대로 이식)

- `EyevueProtocol` (AB55/AC55 프레임, `0x57 00`→`0x22 31` 촬영, `EyevueRxFrameDecoder`, `EyevuePhotoAssembler`)
- `EyevueGattClient` (AA12/AA13/AA14/AA15, MTU 512/2M PHY, 셔터 후 진단 카운터)
- `GlassesPhotoValidation` / `GlassesPhotoTransfer` (JPEG/PNG 컨테이너 보정, 청크 갭 6초)
- `GeminiLiveProtocol` (`generationConfig.speechConfig`, `TURN_INCLUDES_ALL_INPUT`, FULL→MINIMAL 폴백)
- `LiveAudioIo` (16k VOICE_COMMUNICATION 캡처, 24k 재생)

## 빌드

CI(`.github/workflows/android-apk.yml` → `scripts/ci/build_apk.sh`)가 그대로 빌드합니다.

```
./gradlew :app:assembleDebug -PtestAbi=arm64-v8a
```

APK: `android/CyanBridge/app/build/outputs/apk/debug/app-debug.apk`
