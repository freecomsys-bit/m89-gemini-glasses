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

### 1.0.1-m89 변경

- 서명 키를 프로젝트에 고정했습니다(`android/CyanBridge/debug.keystore`, 공개 디버그 키).
  GitHub 러너는 빌드할 때마다 새 디버그 키를 만들어서, 그전에는 새 APK를 이전 APK 위에
  설치할 수 없었습니다(설정·API 키를 매번 잃음).
- 배포용 debug APK는 **R8 축소를 끄고** 빌드합니다(arm64 단일 ABI). 1.0.0-m89은 debug에서도
  R8 축소·난독화·최적화를 켠 채 배포했고, 실기기에서 탭을 열면 앱이 닫혔습니다. 케이블 없이
  확인할 수 없는 기기라 축소가 만드는 위험을 남기지 않습니다. 대신 파일은 8.9MB → 약 34MB입니다.
  release 빌드는 축소만 하고 이름 변경·최적화는 하지 않습니다(`-dontobfuscate -dontoptimize`).
- 예기치 않게 앱이 닫히면 `CrashLog`가 스택을 기기에 저장하고, 다음 실행 때 복사할 수 있는
  대화상자로 보여 줍니다(‘연결·설정’ 맨 아래 ‘마지막 오류 기록 보기’).
- TTS·오디오 라우팅·블루투스·Keystore·환경설정 호출을 `runCatching`으로 감쌌습니다.
- `원터치 모드`/`상대 언어` 칩 라벨을 짧게(일반·일본어·메뉴·가격) 바꾸고 한 줄로 고정했습니다.
