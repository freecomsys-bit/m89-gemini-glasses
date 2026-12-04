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
    --notes "Debug APKs, arm64-v8a. m89-1.0.7-m89-debug.apk: applicationId com.parkjunuk.m89assistant (M89 비서 1.0.7-m89, Gemini + OpenAI Realtime GA, AI take_photo tool so the glasses only shoot when the answer needs eyes, fresh-photo-first rule so \"이거 뭐야\" always captures a new picture instead of reusing an older one, session-start photo priming removed). earbud-translator-debug.apk: applicationId com.parkjunuk.eartranslator (실시간 통역 1.0.9, versionCode 10, Bluetooth-earbud simultaneous interpreter plus an AI assistant mode. 1.0.9 adds the balance card he asked for in 설정. Neither provider exposes the remaining credit over an ordinary API key, so the app keeps its own estimate. (1) A 💳 예상 잔액 · 사용량 card sits under the API key and its 키 확인 row, with both providers at once and the one in use marked: the top-up amount he types in (10, 5.50, 10.00 USD), what the app estimates it spent (0.14 USD, about 196원 at 1,400원 per dollar), what is left of the charge (4.86 USD; 충전액 미입력 before he enters one; 초과 0.05 USD when the estimate passed it), 초기화 to start over after topping up, and 공식 잔액 확인 ↗ opening aistudio.google.com/spend or platform.openai.com/settings/organization/billing/overview in the phone browser. (2) The estimate is a pure Kotlin UsageTracker pinned by JVM tests. A live session is billed per second of measured microphone audio in and measured model speech out (Gemini Live 0.0014 USD per minute in and 0.0058 out; OpenAI Realtime 0.06 and 0.24) unless the server reports token usage, which is then priced per modality (usageMetadata on Gemini Live, the response.done usage object on OpenAI Realtime); a one-shot translation and 정밀 사진 분석 use the answer token metadata at the model list price, and a conservative per-call figure when the answer carries none. The running total is written every 30 s while listening and once at stop, so an app that is killed mid-session still shows what it spent. (3) Everything 1.0.8 shipped stays: the camera warm-up that ended the black 사진, the six one-touch modes, markdown-free 🔍 answers and L/R 동시대화통역. 236 JVM unit tests pass (205 + balance/usage 24, protocol usage 7). Signed with the same fixed debug key, so it installs over 1.0.8. dreampark-points-debug.apk: applicationId com.parkjunuk.dreampark (드림파크CC 포인트 1.0.0, versionCode 1 — the personal weekly 드림파크CC point application: a built-in WebView logs in with the ID/password saved on the phone (never in the code), reads the held points from 포인트조회, and on Monday (2 weeks later weekday, Friday first) / Tuesday (2 weeks later weekend, Saturday first) applies for the time slot with the MOST waiting teams so the draw is likely missed and the +1P is kept; it fills the phone number, presses 인증번호받기, catches the club's SMS with a RECEIVE_SMS receiver, types the 6-digit certification number automatically and submits, then re-reads the points. AlarmManager runs it every Monday/Tuesday 10:00 (exact, idle-proof, re-armed after reboot), the result arrives as a notification (date, slot, waiting teams, points), and a manual 6-digit box plus an expandable WebView are there when the site changes. Built from ${GITHUB_SHA:-local}."
fi
