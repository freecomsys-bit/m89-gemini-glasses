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
    --notes "Debug APKs, arm64-v8a. m89-1.0.7-m89-debug.apk: applicationId com.parkjunuk.m89assistant (M89 비서 1.0.7-m89, Gemini + OpenAI Realtime GA, AI take_photo tool so the glasses only shoot when the answer needs eyes, fresh-photo-first rule so \"이거 뭐야\" always captures a new picture instead of reusing an older one, session-start photo priming removed). earbud-translator-debug.apk: applicationId com.parkjunuk.eartranslator (실시간 통역 1.0.23, versionCode 24, Bluetooth-earbud simultaneous interpreter plus an AI assistant mode. 1.0.23: 👥 동시대화통역 has a new 3-step mode (인식 → 번역 → 읽기) and it is now the DEFAULT - the microphone stream is cut into single utterances on the phone (UtteranceSegmenter: 0.7 s of silence ends a sentence, 300 ms minimum, 15 s maximum, 300 ms pre-roll, the 1.0.12/1.0.17 noise and small-voice gates still in front), each utterance goes out as ONE REST request that returns {source_language, transcript, translation} (Translator.translateDialogue, same fastest-first model chain, one retry when the JSON is broken), and the phone's speech engine says the translation into the earbud of the person who needs it only (TextToSpeech.synthesizeToFile -> WAV -> PCM -> the existing stereo track's L/R channel; an engine that cannot synthesize falls back to both ears with a one-line notice). No Gemini Live session is opened at all in this mode, so the model has no turn to answer and the 'suddenly a woman's voice talking' failure cannot happen; the subtitle keeps 내 말/번역 per sentence and a failed sentence leaves one short line (번역 실패: 사유) with a notice after three failures in a row. The old live path stays under the 👥 실시간 toggle on the same page, so it can be brought back without a new build. 406 JVM unit tests pass. 1.0.21: in 👥 simultaneous mode the same sentence repeated three to five times no longer comes back untranslated - the app now reads the finished turn itself (DirectionGuard: the model's own output, not the instruction, decides; the same writing system coming out as went in means the model echoed instead of translating) and the echo never reaches the subtitle, not even while it streams; the turn is re-translated once through the existing one-shot text request and the right line goes on the screen and into the earbuds, and every second violation in a session gets one short correction text turn naming both languages of the pair. English/Filipino, Japanese/Chinese and a same-language pair are never judged, so no good translation is dropped. The dual-ear instruction also names the repetition habit without moving the 1.0.16 LANGUAGE LOCK. 365 JVM unit tests pass. 1.0.20: the lens now always finds Korean - boxes are translated in chunks of 16 with per-chunk partial results, answers are read back by their own i index and accepted one box at a time (a short answer no longer reverts the whole frame), only answers that actually carry Hangul are drawn and cached (Latin/kana/number-only answers are dropped and that box keeps the phone translation or the original), and a Gemini failure (quota, key, refused body, empty or mismatched answer) switches the frame to the on-device ML Kit translator instead of leaving Japanese only. Around an honest bug report: the 1.0.19 \"more than 16 boxes\" path cannot happen because the lens keeps at most 14 boxes per frame (LensBlocks.MAX_BLOCKS); the real cause was the all-or-nothing frame plus no fallback when Gemini failed. HTTP 400 is retried with a plainer body before the next model, 401/403 is the only fatal kind, 404 models are skipped for the session, and the model chain has an 11 s budget. The screen says why a frame is only partly translated and keeps that line until a later frame succeeds. 345 JVM unit tests pass. 1.0.19: lens translation engine choice - Gemini (default, uses the saved Gemini key; OCR boxes sent as an indexed JSON array, Korean array returned in the same order, count mismatch keeps the original, 1 request/s with cache, automatic fallback to on-device ML Kit on 429/quota/failure with one-line notice, two-stage display: ML Kit Korean first then replaced by Gemini) and ⚡ 빠른 번역 (on-device ML Kit); 🌐 Google Cloud Translation is shown but not selectable yet and its key field only saves the key. The endless \"내려받는 중\" is fixed: explicit RemoteModelManager.download with success/failure/cancel listeners, codes and human reasons, 다시 시도, Wi-Fi-only toggle (off by default) and a 150 s watchdog. Box grouping: merge only same-size lines of one paragraph, no space between joined Japanese lines, numeric/symbol-heavy fragments dropped, vertical Japanese read right-to-left, and translations that do not fit are drawn in a bubble under the box instead of being cut with an ellipsis; the top tab pill now follows the finger continuously during a swipe (currentPage + currentPageOffsetFraction, lerped label colours) while the heavy mode switch still waits for the settled page. 324 JVM unit tests pass. 1.0.18: the three tabs (내 말 통역 · 동시대화통역 · AI 비서) slide left/right - the body is a Compose HorizontalPager, the pill above follows the settled page and a tap animates to that page, so swipe and tap stay in sync; all three pages are kept composed so a running session, the earbud connection and text being typed survive a swipe, and a mode change closes the lens/viewfinder first. 1.0.17: (1) lens mode - 📸 지금 보는 것 물어보기 opens a full-screen camera that draws the Korean translation of every sign, menu and label over the words (ML Kit on the device: text-recognition, text-recognition-japanese, language-id, translate; no Gemini call and no API key per frame; source 일본어 · 영어 · 필리핀어 · 🌐 언어 감지 with the selection persisted; box placement computed in lens/LensGeometry.kt with the 90° rotation and FILL_CENTER crop, analysis stream 4:3 like the preview; ~3 fps with KEEP_ONLY_LATEST and a translation cache; ✕, 🔦, ⏸, 원문/번역, tap-to-focus, four language chips and 📷 이 장면 물어보기 that runs the old AI photo question; the first use of a language pair downloads a ~30 MB model with an on-screen message). (2) 🔉 작은 목소리도 잡기 (default on, settings toggle, persisted): live/SmallVoice.kt replaces the fixed 250 RMS gate of 1.0.12 with a gate that follows the room (15th percentile of the last 4 s, open max(80, floor x 2.5), close max(55, floor x 1.6), a 5 s uninterrupted-sound rule), a 400 ms pre-roll, an 800 ms hangover, a leveler (up to +18 dB, instant attack, limiter, silence never gained), per-ear gain in 동시대화통역 and OpenAI server VAD 0.6 -> 0.4 while it is on; off restores 1.0.12. 303 JVM unit tests pass. Signed with the same fixed debug key, so it installs over 1.0.17 (the APK grew to ~80 MB from ML Kit native libraries).. dreampark-points-debug.apk: applicationId com.parkjunuk.dreampark (드림파크CC 포인트 1.0.0, versionCode 1 — the personal weekly 드림파크CC point application: a built-in WebView logs in with the ID/password saved on the phone (never in the code), reads the held points from 포인트조회, and on Monday (2 weeks later weekday, Friday first) / Tuesday (2 weeks later weekend, Saturday first) applies for the time slot with the MOST waiting teams so the draw is likely missed and the +1P is kept; it fills the phone number, presses 인증번호받기, catches the club's SMS with a RECEIVE_SMS receiver, types the 6-digit certification number automatically and submits, then re-reads the points. AlarmManager runs it every Monday/Tuesday 10:00 (exact, idle-proof, re-armed after reboot), the result arrives as a notification (date, slot, waiting teams, points), and a manual 6-digit box plus an expandable WebView are there when the site changes. Built from ${GITHUB_SHA:-local}."
fi
