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
    --notes "Debug APKs, arm64-v8a. m89-1.0.7-m89-debug.apk: applicationId com.parkjunuk.m89assistant (M89 비서 1.0.7-m89, Gemini + OpenAI Realtime GA, AI take_photo tool so the glasses only shoot when the answer needs eyes, fresh-photo-first rule so \"이거 뭐야\" always captures a new picture instead of reusing an older one, session-start photo priming removed). earbud-translator-debug.apk: applicationId com.parkjunuk.eartranslator (실시간 통역 1.0.8, versionCode 9, Bluetooth-earbud simultaneous interpreter plus an AI assistant mode. 1.0.8 fixes the two things reported from his own phone. (1) 최근 사진 was a solid black rectangle and 정밀 분석 answered \"완전히 검은 단색 화면만 보입니다\": the one-shot camera warmed an off-screen SurfaceTexture for a fixed 350 ms and shot before auto-exposure raised the gain, so SmartPhoneCamera now runs the preview on an ImageReader whose frames are read and closed as they arrive (no stalled buffer queue, so AE keeps running for the whole warm-up), waits for at least 4 real preview frames AND CONTROL_AE_STATE CONVERGED/LOCKED — never under 700 ms, never over 1200 ms — then shoots with CONTROL_AE_MODE_ON_AUTO_FLASH (AE_MODE_ON when the phone has no flash) and AF_MODE_CONTINUOUS_PICTURE; a frame that still averages under 5/255 luma is retaken once after 400 ms of extra preview with +2 EV. (2) 원터치 모드 had only 💬 일반 · 🇯🇵 일본어 · 📖 메뉴·가격, so the photo prompts now offer 🇺🇸 영어 · 🇨🇳 중국어 · 🇵🇭 필리핀어 beside them, laid out on the two-line grid asked for (일반·메뉴·가격 at half width, the four languages at a quarter each), and every language mode asks both the live session and the precise vision model to read that language's sign, notice or menu and give the original beside the Korean translation. (3) The 🔍 answer is plain text: markdown ** and * no longer reach the card or the reading voice. 205 JVM unit tests pass (188 + camera warm-up and black-frame 10, markdown 3, six-mode 2, one-touch grid 2). Signed with the same fixed debug key as 1.0.7, so it installs over it. dreampark-points-debug.apk: applicationId com.parkjunuk.dreampark (드림파크CC 포인트 1.0.0, versionCode 1 — the personal weekly 드림파크CC point application: a built-in WebView logs in with the ID/password saved on the phone (never in the code), reads the held points from 포인트조회, and on Monday (2 weeks later weekday, Friday first) / Tuesday (2 weeks later weekend, Saturday first) applies for the time slot with the MOST waiting teams so the draw is likely missed and the +1P is kept; it fills the phone number, presses 인증번호받기, catches the club's SMS with a RECEIVE_SMS receiver, types the 6-digit certification number automatically and submits, then re-reads the points. AlarmManager runs it every Monday/Tuesday 10:00 (exact, idle-proof, re-armed after reboot), the result arrives as a notification (date, slot, waiting teams, points), and a manual 6-digit box plus an expandable WebView are there when the site changes. Built from ${GITHUB_SHA:-local}."
fi
