#!/usr/bin/env bash
# Builds the M89 Gemini debug APK (arm64) on a GitHub-hosted Ubuntu runner.
#
# Kept as a script so the repository's workflow file stays a few lines: the GitHub App used by
# Pickle cannot write `.github/workflows/*`, so that one file is pasted by the user once and this
# script (a normal file) carries the build logic from then on.
#
# Inputs (env, all optional):
#   ANDROID_SDK_ROOT / ANDROID_HOME  runner SDK location (default /usr/local/lib/android/sdk)
#   GH_TOKEN                         when set, publishes the APK to the rolling "apk-latest" release
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

echo "== repository =="
pwd
git log --oneline -1 || true

echo "== java =="
if ! command -v java >/dev/null 2>&1; then
  for candidate in /usr/lib/jvm/temurin-17-jdk-amd64 /usr/lib/jvm/java-17-openjdk-amd64; do
    if [ -x "$candidate/bin/java" ]; then export JAVA_HOME="$candidate"; export PATH="$JAVA_HOME/bin:$PATH"; break; fi
  done
fi
java -version

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/usr/local/lib/android/sdk}}"
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$SDKMANAGER" ]; then
  echo "::error::sdkmanager not found at $SDKMANAGER"
  ls "$SDK" || true
  exit 1
fi

echo "== android sdk packages =="
yes | "$SDKMANAGER" --licenses >/dev/null 2>&1 || true
install_pkg() {
  "$SDKMANAGER" --install "$1" >/dev/null 2>&1 || echo "::warning::SDK package $1 is not available on this runner"
}
install_pkg "platform-tools"
# compileSdk is 37.1 (minor API level): the 37.1 platform is the one that must exist.
install_pkg "platforms;android-37.1"
install_pkg "platforms;android-37"
install_pkg "build-tools;37.1.0"
install_pkg "build-tools;37.0.0"
install_pkg "ndk;27.2.12479018"
install_pkg "cmake;3.22.1"
"$SDKMANAGER" --list_installed | sed -n '1,60p'

echo "== gradle setup =="
echo "sdk.dir=$SDK" > android/CyanBridge/local.properties
cd android/CyanBridge
# The repository defaults assume a 24-thread workstation; a hosted runner has 4 cores and 16 GB.
sed -i 's|^org.gradle.jvmargs=.*|org.gradle.jvmargs=-Xmx5g -XX:+UseParallelGC -Dfile.encoding=UTF-8|' gradle.properties
sed -i 's|^kotlin.daemon.jvmargs=.*|kotlin.daemon.jvmargs=-Xmx3g -XX:+UseParallelGC|' gradle.properties
sed -i 's|^org.gradle.workers.max=.*|org.gradle.workers.max=4|' gradle.properties
sed -n '1,12p' gradle.properties

chmod +x gradlew
./gradlew --no-daemon --stacktrace --max-workers=4 -PtestAbi=arm64-v8a :app:assembleDebug

echo "== apk =="
ls -l app/build/outputs/apk/debug/

# ── 실시간 통역 (translator-app) ───────────────────────────────────────────────
# A separate Gradle build in this repository (its own settings.gradle), so nothing here shares a
# module or a task with M89 비서. It is built with the same wrapper and the same fixed debug key,
# and its APK is published beside the assistant APK under its own file name.
echo "== 실시간 통역 app =="
cd "$ROOT/translator-app"
echo "sdk.dir=$SDK" > local.properties
"$ROOT/android/CyanBridge/gradlew" -p "$ROOT/translator-app" --no-daemon --stacktrace \
  --max-workers=4 -PtestAbi=arm64-v8a :app:testDebugUnitTest :app:assembleDebug
ls -l app/build/outputs/apk/debug/

# ── 드림파크CC 포인트 (dreampark-app) ──────────────────────────────────────────
# Another build of its own (its own settings.gradle), so it shares no module or task with the
# other two. The JVM unit tests run right before assembleDebug so a red test stops the release.
echo "== 드림파크CC 포인트 app =="
cd "$ROOT/dreampark-app"
echo "sdk.dir=$SDK" > local.properties
"$ROOT/android/CyanBridge/gradlew" -p "$ROOT/dreampark-app" --no-daemon --stacktrace \
  --max-workers=4 -PtestAbi=arm64-v8a :app:testDebugUnitTest :app:assembleDebug
ls -l app/build/outputs/apk/debug/

if [ -n "${GH_TOKEN:-}" ]; then
  cd "$ROOT"
  apk="$(ls android/CyanBridge/app/build/outputs/apk/debug/*.apk | head -n 1)"
  cp "$apk" m89-1.0.7-m89-debug.apk
  translator_apk="$(ls translator-app/app/build/outputs/apk/debug/*.apk | head -n 1)"
  cp "$translator_apk" earbud-translator-debug.apk
  dreampark_apk="$(ls dreampark-app/app/build/outputs/apk/debug/*.apk | head -n 1)"
  cp "$dreampark_apk" dreampark-points-debug.apk
  gh release delete apk-latest --yes --cleanup-tag || true
  gh release create apk-latest m89-1.0.7-m89-debug.apk earbud-translator-debug.apk dreampark-points-debug.apk \
    --title "M89 비서 · 실시간 통역 · 드림파크CC 포인트 APK (latest)" \
    --notes "Debug APKs, arm64-v8a. m89-1.0.7-m89-debug.apk: applicationId com.parkjunuk.m89assistant (M89 비서 1.0.7-m89, Gemini + OpenAI Realtime GA, AI take_photo tool so the glasses only shoot when the answer needs eyes, fresh-photo-first rule so \"이거 뭐야\" always captures a new picture instead of reusing an older one, session-start photo priming removed). earbud-translator-debug.apk: applicationId com.parkjunuk.eartranslator (실시간 통역 1.0.14, versionCode 15, Bluetooth-earbud simultaneous interpreter plus an AI assistant mode. 1.0.14 answers the two things the user saw on his Galaxy with 1.0.13 - the camera picture came out lying on its side, and the photos were soft. (1) The viewfinder is drawn by Jetpack CameraX now: PreviewView with ScaleType.FILL_CENTER applies the sensor orientation and the display rotation to its own surface, so the picture stands upright on every device in portrait or sideways, with no Modifier.rotate and no PreviewGeometry of ours in the path (live/PhotoPreviewSession.kt is rewritten around camera-core, camera-camera2, camera-lifecycle and camera-view 1.6.2). The preview asks for a sharp 4:3 1440x1080 stream, the same shape as the still, so the framing on screen is the framing in the photo. The camera is still owned exclusively by the viewfinder: SmartPhoneCamera.viewfinderActive plus the camera mutex make a background take_photo return null at once, and ProcessCameraProvider.unbindAll() runs exactly once however the dialog ends. (2) Quality: the shutter is an ImageCapture in CAPTURE_MODE_MAXIMIZE_QUALITY - the full sensor frame, turned upright and reduced to 1920 px at JPEG quality 92 (was 1024 px / 88), so a 약병 label or a menu price keeps its strokes - and the blind take_photo path picks a 4 MP sensor frame (was 2 MP) and locks focus with AF_TRIGGER_START before the shutter. The numbers live in new live/PhotoQuality.kt; a 📸 photo over 900 KB travels to the live socket as a 1280 px / 85 copy while 최근 사진 and 🔍 정밀 사진 분석 keep the sharp original. (3) Aiming: tapping the picture focuses that spot (PreviewView metering point, white ring for a second), a 🔦 torch button lights a dark label and goes out with the viewfinder, and the activity handles orientation changes itself so turning the phone no longer tears the preview down. 258 JVM unit tests pass (PreviewGeometryTest's 10 went with the geometry they pinned; PhotoQualityTest 7 and PhotoFocusTest 3 are new). Signed with the same fixed debug key, so it installs over 1.0.13. Earlier, 1.0.12 answered the one question asked after 1.0.11 — the model sometimes says something odd, a sentence nobody said — with three changes that each stop one source of it. (1) Room noise never leaves the phone. A new pure-Kotlin AudioNoiseGate (live/AudioNoiseGate.kt) sits in the microphone path of live/InterpreterAudioIo.kt, after the echo gate and before the frame goes to Gemini or OpenAI: a 100 ms frame whose RMS is below 250 (about -42 dBFS, between room tone at 20-120 and quiet speech at 400+) is sent as digital silence of the same length instead of the noise itself, so the server keeps seeing a live stream at real-time pace and its VAD reads quiet as quiet. A 500 ms hangover keeps the gate open after the last speech frame so the quiet end of a sentence (입니다, です) is never cut, and a new utterance opens a closed gate on its first frame, with no attack delay. (2) The instruction now names what is not a word. InterpreterPrompt.NOISE_RULE — if the audio is background noise, breathing, coughing, short filler sounds or unclear fragments, do not guess or invent words, stay completely silent, never hallucinate phrases — is part of the strict rule, so it reaches 실시간 통역, 동시대화통역 and the short form alike, and the AI 비서 instruction stays as it was. On the OpenAI side server_vad now triggers at threshold 0.6 instead of 0.5, so a clink, a breath or a passing car is not a turn that has to be translated; prefix_padding stays 250 ms and silence_duration 350 ms, so the reply is as quick as before. (3) A situation the user taps once. New prefs/SituationPreset.kt adds 💬 일반 (default, adds nothing at all), ✈️ 여행·공항, 🍽️ 식당·카페 and 🛍️ 쇼핑·면세, saved in EarPrefs so it survives a restart. Each one appends a single context sentence to the instruction (live/GeminiInterpreterProtocol, live/OpenAiInterpreterProtocol) asking for the vocabulary that place actually uses while still translating only what was heard, and the same hint goes into the 내 말 통역하기 prompt in live/Translator.kt as one Korean line. The chips are one 30 dp row of four under the language picker on the 실시간 통역 and 동시대화통역 tabs (short names so a 320 dp phone keeps them on one line) and a fuller 상황 힌트 section in 설정; tapping one while a session runs replaces the session, like a language change. 248 JVM unit tests pass (the 218 of 1.0.11 plus 30: AudioNoiseGateTest 14, InterpreterPromptTest 9, OpenAiInterpreterProtocolTest 2, GeminiInterpreterProtocolTest 2, TranslatorFastPathTest 3). . dreampark-points-debug.apk: applicationId com.parkjunuk.dreampark (드림파크CC 포인트 1.0.0, versionCode 1 — the personal weekly 드림파크CC point application: a built-in WebView logs in with the ID/password saved on the phone (never in the code), reads the held points from 포인트조회, and on Monday (2 weeks later weekday, Friday first) / Tuesday (2 weeks later weekend, Saturday first) applies for the time slot with the MOST waiting teams so the draw is likely missed and the +1P is kept; it fills the phone number, presses 인증번호받기, catches the club's SMS with a RECEIVE_SMS receiver, types the 6-digit certification number automatically and submits, then re-reads the points. AlarmManager runs it every Monday/Tuesday 10:00 (exact, idle-proof, re-armed after reboot), the result arrives as a notification (date, slot, waiting teams, points), and a manual 6-digit box plus an expandable WebView are there when the site changes. Built from ${GITHUB_SHA:-local}."
fi
