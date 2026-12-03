# Genimiro APK 역분석 — M89-S 사진 프로토콜 추출 계획과 현재 결과

작성: 2026-12-03. 목적: CyanBridge(Eyevue 경로)에서 실패한 **AI 사진 촬영·전송**을 M89-S 실제 프로토콜로 교정하기 위한 근거 확보.

---

## 0. 요약

- APK를 내려받아 DEX를 파싱했다(1단계 완료). **제어·오디오에 쓰는 AA12/AA13/AA14/AA15 UUID는 Genimiro에도 그대로 있다.** 즉 서비스는 같고 **명령(커맨드 ID·페이로드·순서)** 이 다르다.
- Genimiro의 사진 관련 API는 "촬영 한 방 → 즉시 푸시"가 아니라 **카메라 열기 핸드셰이크 → 촬영(기기 저장) → 인덱스로 사진 요청 → 전송 종료 통보** 구조다(`AbAppCamera`, `AbPhotoLibrary`, `NewAiService`). CyanBridge의 `0x22 0x31 → AA15` 가정과 어긋난다.
- 정확한 바이트는 **HCI 스누프 로그**(2-A)로 확정하는 것이 가장 빠르고 확실하다. 정적 분석(2-B)은 보조 수단으로 병행한다.
- APK 출처/무결성: `com.genimiro.aiapp` v1.0.67-gp(67), 148,714,357 bytes, SHA-256 `7b5f939d87220ec5d8663281b91a38f088ea8ef29db076aee0947523f6c62cec`, minSdk 26 / targetSdk 36. APKPure 미러에서 2026-12-03 내려받음. 로컬 경로: `/workspace/work/m89/genimiro.apk`.
- 용도 제한: 사용자가 보유한 기기와의 **상호운용** 분석에만 사용하고, APK·추출물을 재배포하지 않는다(저작권·이용약관).

---

## 1. 1단계(완료): APK 구조와 단서

### 1.1 구성

| 항목 | 내용 |
|---|---|
| DEX | `classes.dex` ~ `classes8.dex` (총 8개, 311,148개 문자열·55,276개 클래스) |
| 네이티브 | `.so` 없음 → BLE 프로토콜은 전부 Kotlin/Java |
| assets | `JySDK.xml`(JieLi OTA vid/appid/secret), `offline_sdk_resource.json`(오프라인 음성/번역 리소스, `offline.watchfun.cn`), `guid_data.json`(페어링 안내), TFLite 모델, 언어 JSON |
| 주요 패키지 | `com.genimiro.aiapp`(앱, 586 클래스), `com.watchfun.*`(번역·AI·웹소켓, 1,174), `com.base.sdk`(165), `com.sjbt.sdk`(130), `com.sxr.sdk.ble.keepfit`(87, KeepFit BLE 서비스), `com.jieli.jl_bt_ota`(39), 난독화된 `com.sdk.sc`(SCBleSdk) |

주의: 한 앱에 **여러 밴더 SDK**가 들어 있다(KeepFit/SXR, SJBT, base, watchfun, SC). 여러 브랜드 글래스·워치를 한 앱으로 지원하기 때문이다. 우리가 볼 것은 그중 **AA12 계열을 쓰는 글래스 경로**(M89-S)이고, HCI 캡처가 어느 SDK·특성이 실제로 쓰이는지 확정해 준다. `SampleBleService`가 `com.sxr...BluetoothLeService`를 상속하는 것은 그중 KeepFit(시계 계열) 스택이 섞여 있다는 뜻이다.

### 1.2 BLE UUID 상수 (DEX 문자열에서 추출)

```
0000aa12-0000-1000-8000-00805F9B34FB   ← Eyevue와 동일 (서비스)
0000aa13-…  AA13  (쓰기)
0000aa14-…  AA14  (알림)
0000aa15-…  AA15  (사진 알림)
0000ae00-… / ae01 / ae02   ← JieLi RCSP (펌웨어 업데이트)
000033f3 / 33f4 / 33f5 / 33f6
000056ff / 57ff
0000df11 / df12 / df13 / df14
0000fef5 / ffe5 / ffe9
0000180a, 180d, 2a23~2a2a, 2902   ← 표준 DIS/배터리/CCCD
```

해석:
- AA12 계열은 CyanBridge가 이미 쓰는 것과 같다. **M89-S의 제어·상태·(일부) 오디오는 같은 계열**이라는 관찰(배터리 70%, 소리 정상)과 일치.
- 56FF/57FF는 투명 전송(serial-over-BLE) 계열, DF11~14·FEF5/FFE5/FFE9는 다른 밴더의 OTA/투명 전송 잔재일 가능성이 크다(전부 쓰인다는 증거는 아직 없음).

### 1.3 사진 관련 API 표면 (메서드 이름에서 확인)

`com/base/sdk/port/app/`

| 클래스 | 메서드 | 의미 |
|---|---|---|
| `AbAppCamera` | `openCloseCamera`, `respondCameraOpen`, `startCameraPreview`, `updateCameraPreview`, `cameraFlashSwitch`, `cameraBackSwitch`, `getObserveCameraOpenState`, `getObserveCameraTakePhoto` | 카메라 **열기/닫기 핸드셰이크**, 프리뷰, 촬영 이벤트 관찰 |
| `AbPhotoLibrary` | `letDeviceSendPhotoElementCount`, `letDeviceSendPhotoNames`, `letDeviceSendPhotoByElementIndex`, `letDeviceEndSendPhotoState`, `letDeviceDelPhoto`, `getObserveDeviceTakePhotoElementCount` | 기기 사진함의 **개수/이름/인덱스 단위 전송**과 종료 통보 |
| `AbAIAssistant` | `takePhotoAndSend` | AI용 촬영+전송 묶음 |
| `NewAiService` (앱) | `startPhotoCapture`, `startPhotoRecognition`, `onDevicePhotoRecognition` | AI 사진 촬영→인식 흐름 |
| `HomeFragment` / `PhotoSearchActivity` | `takePhoto`, `onCameraImageReady`, `captureSearchQaPhoto` | UI에서의 촬영 트리거와 이미지 도착 콜백 |

추가 단서(문자열):
- `onGetRawData 图片数据` — 이미지 데이터가 **raw data 콜백**으로 들어온다.
- `BluetoothGattCharacteristic RAW_DATA_TX null` / `BluetoothGattService RAW_DATA_TX null` — TX/RX 이름의 특성(투명 전송) 사용.
- `onCharacteristicChanged: 指令数`(명령 수) — 알림 패킷을 명령 단위로 파싱.
- `回应相机1029 A` — 카메라 관련 응답 코드/로그("1029").
- `ai过程中拍照识图` — AI 중 촬영·인식.

### 1.4 지금 시점의 결론

M89-S/Genimiro의 사진 흐름은 다음 중 하나로 보인다(둘 다 HCI로 구분 가능):

- (가) **Eyevue와 같은 AA12 커맨드지만 순서가 다르다**: 카메라 열기(핸드셰이크) → 촬영 → AA15 또는 AA14/raw-data로 전송.
- (나) **AA12는 상태/제어만** 하고, 사진은 **다른 특성(56FF/57FF 또는 DF11~14)의 raw-data 채널**로 받는다.

CyanBridge가 실패한 이유는 두 경우 모두 "촬영 명령만 보내고 기다렸기" 때문이다. 사진이 실패한 직후 배터리가 `--%`로 돌아간 것은 링크가 끊겼다가 자동 재연결되며 상태가 초기화된 것으로 보인다(명령 거부·GATT 오류·전송 폭주 중 하나 — HCI로 확인).

---

## 2. 2단계: 정확한 프로토콜 확정

### 2-A. HCI 스누프 로그 (권장, 30~60분, 루팅 불필요)

실제 안경↔폰 트래픽을 그대로 본다. Genimiro가 사진을 어떻게 찍고 받는지 100% 확실히 나온다.

1. 폰 설정 → 개발자 옵션 → **Enable Bluetooth HCI snoop log** 켜기.
2. CyanBridge를 **강제 종료**(두 앱이 동시에 GATT를 잡으면 안 됨). 블루투스 끄고 켜기(로그 초기화).
3. Genimiro 실행 → M89-S 연결 → **AI 사진 촬영**(사진 검색/번역 메뉴) 1회 → 사진이 화면에 뜰 때까지 대기.
4. 로그 회수(둘 중 하나):
   - `adb bugreport bugreport.zip` → 압축 안 `FS/data/misc/bluetooth/logs/btsnoop_hci.log` (Android 12+는 bugreport 경로)
   - 구형/일부 기기: `adb pull /sdcard/btsnoop_hci.log`
   - 또는 개발자 옵션의 "Take bug report" 후 파일 추출
5. Wireshark로 열기:
   - 필터: `btatt` → `btatt.opcode == 0x52 || btatt.opcode == 0x12`(Write Command/Request), `btatt.opcode == 0x1b`(Notification)
   - UUID 필터 예: `btatt.uuid16 == 0xaa13` (쓰기), `0xaa14`, `0xaa15`, `0x56ff`, `0x57ff`, `0xdf11`
   - 각 Write의 **value 바이트**를 시간순으로 기록(아래 표에 채운다).
6. 같은 조작을 2회 반복해 **변하는 바이트(인덱스/카운터)와 고정 바이트(커맨드)** 를 구분한다.
7. (선택) 안경이 Wi-Fi로 전환하면 `btatt`에 SSID/IP 관련 쓰기가, 폰 Wi-Fi에는 HTTP 요청이 보인다. `adb shell dumpsys wifi`로 동시 확인.

기록 표(캡처 후 채울 것):

| 시각 | 방향 | UUID/특성 | 바이트 | 추정 의미 |
|---|---|---|---|---|
| t0 | 폰→안경 | AA13 | `AB 55 .. .. .. .. ..` | 연결 직후 초기화 |
| t1 | 폰→안경 | ? | ? | 카메라 열기 요청 |
| t2 | 안경→폰 | AA14 | ? | 카메라 열림 응답 |
| t3 | 폰→안경 | ? | ? | 촬영 |
| t4 | 안경→폰 | ? | ? | 촬영 완료/인덱스 |
| t5 | 폰→안경 | ? | ? | 사진 전송 요청(인덱스) |
| t6 | 안경→폰 | ? | 다수 | JPEG 청크 |
| t7 | 폰→안경 | ? | ? | 전송 종료 통보 |

이 표가 나오면 CyanBridge의 `EyevueProtocol`/`EyevueManager.capturePhotoForAi()`를 그 순서로 고치면 끝난다.

### 2-B. 정적 분석 (보조)

이 환경에는 JDK가 없어 jadx를 못 쓰지만, androguard(설치됨)와 DEX 파서로 아래를 확인할 수 있다.

1. **핵심 클래스 디컴파일**: `com.genimiro.aiapp.sdkmanager.SampleBleService`, `com.genimiro.aiapp.ui.ai.AIGlassesAiActivity`, `com.base.sdk.port.app.AbAppCamera`, `AbPhotoLibrary`, `NewAiService`.
2. **난독화된 `com.sdk.sc`**: 문자열 `onGetRawData 图片数据`, `RAW_DATA_TX`, `onCharacteristicChanged: 指令数`를 참조하는 메서드를 찾아 그 클래스의 `const` 값/`invoke`를 덤프한다(문자열 xref → 클래스 → 바이트코드).
3. **커맨드 테이블 탐색**: `const/16`/`const` 값이 연속된 배열(예: 0x22, 0x30/0x31, 0x39, 0x67 …)과 `ByteArray` 초기화 패턴을 찾는다. `fill-array-data` 페이로드는 DEX에서 바로 읽을 수 있다.
4. **리소스**: `assets/*.json`에 프로젝트별 기능 플래그(`ProjectInfoBean.isSupportPhotoSearch`, `isSupportPhotoTranslation`)가 있다. M89 프로젝트 문자열(4글자 project/customer)을 확인하면 같은 펌웨어 계열의 다른 브랜드 문서를 찾는 데 도움이 된다.

정적 분석만으로 커맨드 바이트를 100% 확정하기는 어렵다(난독화·동적 조립). **HCI가 정답, 정적은 검증**으로 쓰는 것이 효율적이다.

### 2-C. 프로브 앱(교차 검증)

HCI로 가설을 세운 뒤, 커스텀 앱에 "프로토콜 프로브" 화면을 만들어 후보 시퀀스를 직접 보내고 AA14/AA15/기타 특성의 모든 프레임을 로그로 남긴다.

- 후보 1: `0x22 0x30`(수동) → AA15 대기
- 후보 2: 카메라 열기(추정 커맨드) → `0x22 0x31` → AA15 대기
- 후보 3: `0x22 0x31` → `0x40/0x41/0x42`(인덱스 요청 추정) → 청크 수신
- 타임아웃 30초, MTU 247 요청, Write Without Response/With Response 둘 다 시도

각 후보의 결과(응답 커맨드, 데이터 유무)를 기록하면 HCI 없이도 좁힐 수 있다.

---

## 3. 확정 후 CyanBridge 수정 범위(예상)

HCI 결과가 (가) Eyevue 확장이면:

| 파일 | 변경 |
|---|---|
| `shared/.../devices/eyevue/EyevueProtocol.kt` | 카메라 열기/닫기, 사진 인덱스 요청, 종료 통보 커맨드 추가. 프로젝트별 분기(project 문자열) 필요 시 `buildPhotoSequence(project)` |
| `devices/eyevue/EyevueManager.kt` | `capturePhotoForAi()`를 시퀀스 실행으로 교체. AA15 외 채널(AA14/raw) 수신 처리. 타임아웃 30초 |
| `devices/eyevue/EyevueGattClient.kt` | 추가 특성 구독(56FF/57FF/DF11 등)과 MTU/Write 타입 조정 |
| `glasses/NativeGlassesPhotoCapture.kt` | "촬영 후 인덱스 요청"처럼 **여러 단계**를 가진 캡처를 지원(현재는 트리거 1회 가정) |
| `glasses/GlassesAiPhotoCapture.kt` | 변경 없음(어댑터 유지) |

(나) 다른 채널이면 `EyevueGattClient`에 채널 추가 + `EyevuePhotoAssembler` 재사용.

---

## 4. 그때까지의 임시 대안(오늘 쓸 수 있는 것)

1. **Genimiro로 촬영 → 폰 앨범 저장 → 커스텀 앱/자동화가 새 사진을 Gemini로 전송**: 안경 사진은 Genimiro에서 정상 동작하므로, "앨범에 새 이미지가 생기면 Gemini Vision 설명" 경로는 프로토콜 없이 가능하다. (사용자가 처음 구상한 우회와 같다.)
2. **CyanBridge의 일반 촬영(0x30) + Wi-Fi 앨범 동기화**: 0x30이 기기에 저장만 하고, Wi-Fi 동기화가 된다면 파일을 받아 Vision에 보낼 수 있다. 먼저 "사진 1장 찍기 → 미디어 동기화"로 확인.
3. **타임아웃 30초 + 전체 프레임 로그**로 12초 초과 전송인지 즉시 판별(코드 1줄 + 로그).
4. Live의 **사진 없이 음성만** 쓰는 모드는 이미 정상(소리 확인). 사진이 풀릴 때까지 통역·대화는 그대로 사용 가능.

---

## 5. 다음 액션(누가 무엇을)

| # | 담당 | 할 일 | 산출물 |
|---|---|---|---|
| 1 | 사용자 | 폰 개발자 옵션에서 HCI snoop 켜고, Genimiro로 AI 사진 1회 촬영 | `btsnoop_hci.log`(또는 bugreport.zip) |
| 2 | 나 | 로그를 Wireshark/스크립트로 파싱해 커맨드 시퀀스 표 완성 | 2-A 표, `EyevueProtocol` 패치안 |
| 3 | 나 | 프로브 후보 3종으로 교차 검증(앱 패치) | 동작하는 캡처 시퀀스 |
| 4 | 나 | CyanBridge 패치 + APK 빌드(직결 Gemini 포함) | APK, 검증 체크리스트 결과 |

> HCI 로그는 개인 통신이 아니라 **안경과 폰 사이의 BLE 패킷**이며, 분석 목적은 사용자 본인 기기의 상호운용이다. 로그에 다른 기기 트래픽이 섞이지 않도록 촬영 동안 다른 블루투스 기기 연결을 잠시 끄는 것을 권한다.
