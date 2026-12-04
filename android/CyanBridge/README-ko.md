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
| ⚙️ 연결·설정 | 안경 검색/연결/해제 · API 키(Keystore 암호화) · 키 확인(Live probe) · 모델/목소리/언어 · 말할 때마다 자동 촬영(기본 OFF) · 맞춤 프롬프트 |

## 실기기에서 검증해 온 코드 (그대로 이식)

- `EyevueProtocol` (AB55/AC55 프레임, `0x57 00`→`0x22 31` 촬영, `EyevueRxFrameDecoder`, `EyevuePhotoAssembler`)
- `EyevueGattClient` (AA12/AA13/AA14/AA15, MTU 512/2M PHY, 셔터 후 진단 카운터)
- `GlassesPhotoValidation` / `GlassesPhotoTransfer` (JPEG/PNG 컨테이너 보정, 청크 갭 6초)
- `GeminiLiveProtocol` (`generationConfig.speechConfig`, `TURN_INCLUDES_ALL_INPUT`, FULL→MINIMAL→BARE 폴백, `take_photo` 도구)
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

### 1.0.5-m89 변경 — 사진과 음성의 타이밍

OpenAI 실시간 대화에서 **“전송되는 사진이 없다”**고 답하던 문제를 고쳤습니다.

- 원인: 말을 시작할 때 안경에 사진을 요청하면 약 4.2초 걸리는데, 서버 VAD는 말이 끝나고
  0.5초 만에(`silence_duration_ms=500`, `create_response=true`) 먼저 답을 만들어 버렸습니다.
  사진이 오기 전에 답한 것이라 모델은 사진을 본 적이 없습니다.
- 이제 서버 VAD는 말의 끝만 찾고(`create_response=false`, `silence_duration_ms=700`),
  답은 앱이 `input_audio_buffer.speech_stopped`에서 만듭니다. 그 턴에 안경 사진이 촬영 중이면
  사진이 도착한 뒤 사진과 질문을 함께 넣고 답합니다(`OpenAiTurnGate`).
  사용자가 말하는 중에 사진이 먼저 도착하면 말이 끝난 뒤에 넣고, 9초 안에 사진이 오지 않으면
  사진 없이 답하되 모델에게 사진을 못 받았다고 말하도록 알립니다.
- 혹시 서버가 먼저 답을 만들면(`response.created`) 그 응답을 `response.cancel`로 취소하고
  사진과 함께 다시 답합니다. 최소 세션 설정(MINIMAL)에서도 `create_response=false`를 유지합니다.
- `AI 대화`를 시작할 때 2분 안에 찍은 안경 사진이 있으면 답을 요구하지 않는 컨텍스트로 먼저
  넣습니다(`primePhoto`). 📸로 찍은 사진을 이어서 바로 물어볼 수 있습니다.
  (1.0.7-m89에서 **제거**: 이 문맥 사진 때문에 "이게 뭐야?"에 새로 찍지 않고 옛 사진을 설명하는
  문제가 생겼습니다. 아래 1.0.7 변경 절을 보세요.)
- 안내 문구: 사진이 아직 없으면 “사진이 없다”고 단정하지 말고 📸를 눌러 달라고 말합니다.
- 확인: GA 스펙(`input_image` + `data:image/jpeg;base64,…` + `detail: auto|low|high`)을 공식
  문서로 재확인했고, `gpt-realtime`·`gpt-realtime-2`·`gpt-realtime-mini` 모두 이미지 입력을
  지원합니다. JVM 유닛 테스트 17건(타이밍 규칙 6건 포함) 통과.

### 1.0.6-m89 변경 — AI가 필요할 때만 사진을 찍는다

"말할 때마다 찍히고 셔터 소리가 나는" 불편을 없앴습니다. 이제 평소 대화는 사진 없이 바로
답하고, **눈앞을 봐야 답할 수 있는 질문일 때만 AI가 스스로 안경 사진을 한 장 찍어** 보고
대답합니다. Gemini Live와 OpenAI Realtime 양쪽에 같은 방식으로 들어갔습니다.

- **카메라 도구 `take_photo`** (양쪽 공통): "이거 뭐야", "앞에 뭐 있어", "메뉴판 읽어줘",
  "번역해줘", "얼마야" 처럼 시각 정보가 필요한 질문에서만 모델이 도구를 호출합니다. 날씨·잡담·
  지식·통역 연습처럼 눈앞을 볼 필요가 없는 질문에는 호출하지 않습니다(프롬프트에 명시).
  촬영은 화면의 📸과 같은 경로(`LiveController.captureAndSave`)라 **최근 안경 사진 미리보기와
  촬영 중 표시가 그대로 갱신**됩니다. 안경은 한 번에 한 장만 찍으므로 뮤텍스로 줄을 세웁니다.
- **Gemini Live**: `setup.tools[].functionDeclarations`에 `take_photo`를 선언하고
  (`behavior: BLOCKING`, 빈 `OBJECT` 파라미터), 최상위 `toolCall`을 받으면 사진을 찍어
  `toolResponse.functionResponses[]`로 답합니다. 사진은 `response`가 아니라
  **`parts[].inlineData`**(멀티모달 함수 응답, v1beta 스키마에 존재)로 넣습니다 — `response`는
  JSON만 담을 수 있습니다. 서버가 인라인 이미지를 거절하면 같은 사진을 `realtimeInput.video`
  프레임으로 먼저 보내고 이미지 없는 응답을 보내는 식으로 한 단계 물러섭니다.
  `toolCallCancellation`이 오면 그 호출에는 응답하지 않습니다.
- **Gemini 사진 전송 자체를 수정**: 📸(`askAboutPhoto`)는 `realtimeInput.video` + 1.5초 대기 +
  텍스트 턴 대신 **사진과 질문을 한 `clientContent` 턴**으로 보냅니다(순서 보장). `primePhoto`도
  구현해, AI 대화를 시작할 때 2분 안에 찍은 사진을 `turnComplete=false`로 조용히 문맥에 넣습니다.
  즉 "전송된 사진이 없다"고 답할 경로가 없습니다.
- **설정 사다리**: `FULL`(Live Search + 카메라 도구 + VAD/압축/전사) → `MINIMAL`(카메라 도구만)
  → `BARE`(도구 없음, 대화는 계속). 서버가 어느 단계를 거절해도 카메라 도구는 마지막까지 남기고,
  모델이 함수 호출 자체를 못 받을 때만 도구 없이 대화합니다.
- **OpenAI Realtime GA**: `session.tools`에 GA 평면 형태(`type/name/description/parameters`)로
  `take_photo`를 넣고 `tool_choice: auto`. `response.function_call_arguments.done`에서
  촬영 → `conversation.item.create`로 `function_call_output`(상태 JSON) + `input_image`(JPEG) →
  `response.create`. 이미지를 못 받는 모델이면 정밀 비전 분석 결과를 도구 출력으로 넣습니다.
- **대화 속도 복구**: 이제 평소 말에는 사진이 없으므로 서버 VAD가 다시 말이 끝나고 0.5초 뒤
  답합니다(`create_response=true`, `silence_duration_ms=500`). "말할 때마다 새 사진 자동 촬영"
  옵션을 켠 경우에만 예전처럼 `create_response=false` + `OpenAiTurnGate`로 사진을 기다립니다
  (기본값 OFF 유지).
- 확인: Gemini v1beta Discovery 스키마로 `FunctionDeclaration`/`FunctionResponse.parts`/
  `FunctionResponsePart.inlineData`를, OpenAI GA 문서로 `session.tools`·`function_call_output`·
  `input_image`를 대조했습니다. JVM 유닛 테스트 35건(도구 직렬화·`toolCall` 파싱·함수 호출
  이벤트 포함) 통과, 로컬 debug APK 빌드 성공.
  (1.0.7-m89에서 이 절의 문맥 사진 `primePhoto`는 제거했습니다.)

### 1.0.7-m89 변경 — "이게 뭐야?"는 항상 새로 찍는다

"이게 뭐야?"라고 물으면 안경이 **새 사진을 찍지 않고 이미 찍혀 있던 사진만 설명하는** 문제를
고쳤습니다. 1.0.6에서 넣은 "AI 대화를 켜면 최근 사진을 조용히 문맥에 넣는" 동작이 원인이었습니다.

- **원인**: `LiveController.onSetupComplete()`가 `primeRecentPhoto()`로 최근 2분 안에 찍은 사진
  (`lastPhotoPath`)을 세션 문맥에 먼저 넣었습니다. `📸` 테스트를 하고 `AI 대화`를 켜면 대화에
  이미 사진이 있었고, 모델은 "사진이 이미 있다"고 판단해 `take_photo`를 부르지 않고 그 옛
  사진을 설명했습니다.
- **자동 문맥 주입 제거**: 세션 시작 시 옛 사진을 넣던 `primeRecentPhoto()`(그리고 `primePhoto`
  통로)를 **코드에서 완전히 삭제**했습니다. 📸 버튼은 사진과 질문을 한 턴으로 보내므로
  (`askAboutPhoto`) 미리 넣어 둘 이유가 없습니다. 이제 대화 중 사진은 모델이 `take_photo`로
  찍은 것, 또는 📸로 방금 찍어 질문과 함께 보낸 것뿐입니다.
- **새 사진 우선 규칙을 문구로 강제**: `CAMERA_TOOL_POLICY`, `take_photo` 도구 설명
  (`GeminiLiveProtocol.takePhotoDeclaration`, `OpenAiRealtimeProtocol.toolsDeclaration`),
  `OpenAiRealtimeSession.instructions` 네 곳 모두에 같은 규칙을 넣었습니다 — "이거 뭐야·이게
  뭐야·봐봐·앞에 뭐 있어·읽어줘·번역해줘·얼마야처럼 눈앞을 묻는 질문은, 대화 앞부분에 이전
  사진이 있더라도 **반드시 `take_photo`를 새로 호출해 지금 찍은 사진만 보고 답한다**. 사용자가
  '아까 그 사진'처럼 명시하지 않는 한 이전 사진을 재사용하지 않는다."
- 확인: JVM 유닛 테스트 35건 통과(`GeminiLiveProtocolTest` 13건에 새 사진 우선 규칙 검사 추가),
  로컬 debug APK 빌드 성공(`versionCode 8`, `1.0.7-m89`, APK dex에 `1.0.6-m89` 0회·`1.0.7-m89` 3회).
