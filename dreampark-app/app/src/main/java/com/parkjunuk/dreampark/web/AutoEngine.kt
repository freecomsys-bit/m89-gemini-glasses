package com.parkjunuk.dreampark.web

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebView
import com.parkjunuk.dreampark.core.PhoneNumber
import com.parkjunuk.dreampark.core.PointText
import com.parkjunuk.dreampark.core.ReservationDatePlanner
import com.parkjunuk.dreampark.core.RunKind
import com.parkjunuk.dreampark.core.RunSchedule
import com.parkjunuk.dreampark.core.SlotPicker
import com.parkjunuk.dreampark.core.SlotRate
import com.parkjunuk.dreampark.data.DreamPrefs
import com.parkjunuk.dreampark.notify.Notifications
import com.parkjunuk.dreampark.sms.DreamBus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.resume

enum class RunMode { POINTS, RESERVE }

/**
 * Drives the 드림파크CC pages inside the app's WebView: login → read points → open the 인터넷예약
 * panel → pick the two-weeks-later date → pick the slot with the most waiting teams → fill the
 * phone number → press 인증번호받기 → wait for the SMS code → submit → read the result and the new
 * point balance.
 *
 * Each step reads the page first ([DreamScripts.PROBE]) and then acts on what it actually found;
 * every step is written to the app's log so a changed page can be diagnosed from the phone. When a
 * step cannot find what it expects, the run stops with a notice instead of clicking something
 * arbitrary — the WebView is on screen and can be finished by hand.
 */
class AutoEngine(
    private val context: Context,
    private val prefs: DreamPrefs,
    private val scope: CoroutineScope,
    private val onLog: (String) -> Unit,
) {

    private var webView: WebView? = null
    private var pageWaiter: CompletableDeferred<Unit>? = null
    private var job: Job? = null
    private var lastSummary: String = ""

    val isRunning: Boolean get() = job?.isActive == true
    val summary: String get() = lastSummary

    fun attach(view: WebView) {
        webView = view
    }

    fun detach() {
        job?.cancel()
        webView = null
        pageWaiter = null
        DreamBus.awaiting = false
    }

    /** Called by the WebViewClient; releases whichever step is waiting for a page load. */
    fun onPageFinished() {
        val waiter = pageWaiter ?: return
        if (!waiter.isCompleted) waiter.complete(Unit)
    }

    fun onPageStarted() {
        // A new page begins: the next onPageFinished belongs to this navigation.
    }

    fun start(mode: RunMode) {
        if (isRunning) {
            log("이미 실행 중입니다.")
            return
        }
        prefs.incomingCode = ""
        job = scope.launch {
            try {
                runFlow(mode)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                fail("오류: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** A code typed into the app's manual box (used when the SMS broadcast never arrives). */
    fun submitManualCode(code: String) {
        val clean = code.filter { it.isDigit() }
        if (clean.length !in 4..6) {
            log("인증번호는 숫자 4~6자리입니다.")
            return
        }
        DreamBus.postCode(clean)
        log("인증번호를 직접 입력했습니다.")
    }

    // ── flow ──────────────────────────────────────────────────────────────────────────────────

    private suspend fun runFlow(mode: RunMode) {
        Notifications.ensureChannels(context)
        if (!prefs.hasLogin()) {
            fail("아이디/비밀번호가 저장되어 있지 않습니다. 앱에서 먼저 입력해 주세요.")
            return
        }
        log(if (mode == RunMode.POINTS) "포인트 확인을 시작합니다." else "예약 신청을 시작합니다.")

        if (!login()) return

        val before = readPoints()
        if (before != null) {
            prefs.lastPoints = before
            log("보유 포인트: ${before}P")
        } else {
            log("포인트를 읽지 못했습니다.")
        }
        prefs.lastRunAt = now()
        if (mode == RunMode.POINTS) {
            finish(if (before != null) "현재 보유 포인트 ${before}P" else "포인트를 읽지 못했습니다.")
            return
        }

        val today = LocalDate.now(RunSchedule.ZONE)
        val kind = ReservationDatePlanner.runKind(today)
        if (kind == RunKind.NONE) {
            fail("오늘은 신청일(월·화)이 아닙니다. 정기예약 신청은 월·화 09~17시에만 열립니다.")
            return
        }
        log("${kind.label} — ${today.format(DateTimeFormatter.ofPattern("M월 d일 (E)", Locale.KOREAN))}")

        if (!openReservationPanel()) {
            fail("인터넷예약 화면을 열지 못했습니다.")
            return
        }

        val dates = readOpenDates()
        val choice = ReservationDatePlanner.choose(today, dates)
        if (choice == null) {
            fail("2주 후 ${if (kind == RunKind.WEEKDAY) "평일" else "주말"} 신청 가능한 날짜가 없습니다. (달력에 열린 날짜: ${dates.joinToString { it.format(DateTimeFormatter.ofPattern("M/d", Locale.KOREAN)) }.ifEmpty { "없음" }})")
            return
        }
        log("신청 날짜: ${choice.date.format(DateTimeFormatter.ofPattern("M월 d일 (E)", Locale.KOREAN))}${if (choice.isPreferred) " (우선순위)" else ""}")

        val clicked = evaluate(DreamScripts.clickDate(choice.date.format(DateTimeFormatter.BASIC_ISO_DATE)))
        log("날짜 선택: $clicked")
        if (clicked == null || clicked.startsWith("not-") || clicked == "no-calendar" || clicked == "no-panel") {
            fail("달력에서 날짜를 선택하지 못했습니다 ($clicked)")
            return
        }
        delay(1500)
        if (probe()?.optBoolean("agree") == true) {
            log("포인트 차감 안내 동의")
            evaluate(DreamScripts.AGREE)
            delay(1200)
        }

        val slots = readSlots()
        if (slots.isEmpty()) {
            fail("시간대(대기팀수) 표를 읽지 못했습니다. 화면에서 직접 선택해 주세요.")
            return
        }
        val best = SlotPicker.pickHighestWaiting(slots)
        if (best == null) {
            fail("시간대를 고르지 못했습니다.")
            return
        }
        log("시간대 선택: ${best.time} (대기 ${best.waitingTeams}팀 — 가장 높은 경쟁률)")
        slots.sortedByDescending { it.waitingTeams }.take(4).forEach { log("  · ${it.time} 대기 ${it.waitingTeams}팀") }

        val pageWait = newPageWaiter()
        val slotClick = evaluate(DreamScripts.clickSlot(best.time))
        log("시간대 클릭: $slotClick")
        if (slotClick == null || slotClick.startsWith("not-") || slotClick == "no-table") {
            fail("시간대를 선택하지 못했습니다 ($slotClick)")
            return
        }
        awaitPage(pageWait, 25_000)
        delay(1500)

        var state = probe()
        if (state != null && state.optString("waitDate").isEmpty() && !state.optBoolean("panel")) {
            log("선택 후 화면을 다시 엽니다.")
            openReservationPanel()
            state = probe()
        }
        val selectedDate = state?.optString("waitDate").orEmpty()
        val selectedTime = state?.optString("waitTime").orEmpty()
        if (selectedDate.isNotEmpty()) {
            log("선택 확인: $selectedDate / $selectedTime")
        } else {
            log("선택한 날짜/시간이 화면에 남아 있지 않습니다. 계속 진행합니다.")
        }

        val phone = PhoneNumber.parts(prefs.phone)
        if (phone == null) {
            fail("휴대폰번호가 없습니다. 앱에서 010-0000-0000 형식으로 입력해 주세요.")
            return
        }
        if (state == null || state.optString("phone") != phone.dashed) {
            val filled = evaluate(DreamScripts.fillPhone(phone))
            log("휴대폰번호 입력: $filled")
            delay(500)
        }

        if (!requestSms()) return

        Notifications.showWaiting(
            context,
            "${choice.date.format(DateTimeFormatter.ofPattern("M월 d일", Locale.KOREAN))} ${best.time} — 문자 인증번호를 기다립니다."
        )
        log("인증번호 문자를 기다립니다 (최대 4분)")
        val code = awaitSmsCode(240_000L)
        DreamBus.awaiting = false
        Notifications.clearWaiting(context)
        if (code == null) {
            fail("인증번호를 받지 못했습니다. 문자함에서 6자리를 확인해 앱의 수동 입력칸에 넣어 주세요.")
            return
        }
        log("인증번호 수신: ${mask(code)}")

        val filled = evaluate(DreamScripts.fillCode(code))
        log("인증번호 입력: $filled")
        delay(500)

        val submitWait = newPageWaiter()
        val submitted = evaluate(DreamScripts.SUBMIT)
        log("예약신청 제출: $submitted")
        if (submitted == null || submitted.startsWith("no-") || submitted.startsWith("error")) {
            fail("예약신청을 제출하지 못했습니다 ($submitted)")
            return
        }
        awaitPage(submitWait, 25_000)
        delay(1500)

        val result = probe()
        val pageText = evaluate(DreamScripts.PAGE_TEXT)?.trim().orEmpty()
        val accepted = pageText.contains("완료") || result?.optString("result") == "ok"
        val summary = buildString {
            append("드림파크CC ")
            append(choice.date.format(DateTimeFormatter.ofPattern("M월 d일 (E)", Locale.KOREAN)))
            append(" ").append(best.time)
            append(" (대기 ").append(best.waitingTeams).append("팀)")
            append(if (accepted) " — 신청 접수 완료" else " — 결과 확인 필요")
        }
        prefs.lastResult = summary
        log(summary)

        val after = readPoints()
        if (after != null) {
            prefs.lastPoints = after
            log("현재 보유 포인트: ${after}P${if (before != null) " (신청 전 ${before}P)" else ""}")
        }
        finish(summary + if (after != null) " / 포인트 ${after}P" else "")
    }

    private suspend fun login(): Boolean {
        log("드림파크CC에 접속합니다.")
        load(DreamSite.LOGIN, 30_000)
        delay(800)
        var state = probeRetry()
        if (state != null && !state.optBoolean("login") && !state.optBoolean("loggedIn")) {
            // The login page lost its form (a redirect or a layout change): the home page carries
            // the same #ms_id / #ms_password form, so try it before giving up.
            load(DreamSite.HOME, 30_000)
            delay(800)
            state = probeRetry()
        }
        if (state == null) {
            fail("로그인 페이지를 읽지 못했습니다. 네트워크를 확인해 주세요.")
            return false
        }
        if (!state.optBoolean("login") && state.optBoolean("loggedIn")) {
            log("이미 로그인되어 있습니다.")
            return true
        }
        log("아이디 ${prefs.id.take(3)}*** 로 로그인합니다.")
        val waiter = newPageWaiter()
        val result = evaluate(DreamScripts.login(prefs.id, prefs.password))
        log("로그인 요청: $result")
        if (result == null || result.startsWith("no-") || result.startsWith("error")) {
            fail("로그인 양식을 찾지 못했습니다 ($result)")
            return false
        }
        awaitPage(waiter, 20_000)
        delay(1000)
        state = probeRetry()
        if (state == null || !state.optBoolean("loggedIn") || state.optBoolean("login")) {
            fail("로그인하지 못했습니다. 아이디/비밀번호를 확인해 주세요.")
            return false
        }
        log("로그인 완료")
        return true
    }

    private suspend fun readPoints(): Int? {
        load(DreamSite.POINTS, 30_000)
        delay(1000)
        val state = probeRetry() ?: return null
        if (state.optBoolean("login")) return null
        if (!state.isNull("points")) return state.optInt("points")
        return PointText.parse(evaluate(DreamScripts.PAGE_TEXT).orEmpty())
    }

    private suspend fun openReservationPanel(): Boolean {
        var state = probe()
        if (state != null && state.optBoolean("panel")) return true
        if (state != null && state.optString("waitDate").isNotEmpty()) return true
        val opened = evaluate(DreamScripts.OPEN_PANEL)
        log("인터넷예약 열기: $opened")
        for (i in 0 until 8) {
            delay(1200)
            state = probe()
            if (state != null && (state.optBoolean("panel") || state.optString("waitDate").isNotEmpty())) return true
        }
        return false
    }

    private suspend fun readOpenDates(): List<LocalDate> {
        val state = probeRetry() ?: return emptyList()
        val arr = state.optJSONArray("dates") ?: return emptyList()
        val out = ArrayList<LocalDate>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (!o.optBoolean("clickable")) continue
            val ymd = o.optString("ymd")
            if (ymd.length != 8) continue
            runCatching {
                LocalDate.of(ymd.substring(0, 4).toInt(), ymd.substring(4, 6).toInt(), ymd.substring(6, 8).toInt())
            }.getOrNull()?.let { out.add(it) }
        }
        return out
    }

    private suspend fun readSlots(): List<SlotRate> {
        for (attempt in 0 until 6) {
            val arr = probe()?.optJSONArray("slots")
            if (arr != null && arr.length() > 0) {
                val out = ArrayList<SlotRate>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(SlotRate(o.optString("time"), o.optInt("waiting"), 0))
                }
                return out
            }
            delay(1200)
        }
        return emptyList()
    }

    private suspend fun requestSms(): Boolean {
        DreamBus.awaiting = true
        var result = evaluate(DreamScripts.REQUEST_SMS)
        log("인증번호받기: $result")
        delay(1800)
        var state = probe()
        if (state?.optBoolean("agree") == true) {
            log("포인트 차감 안내에 동의합니다.")
            evaluate(DreamScripts.AGREE)
            delay(2000)
            state = probe()
        }
        if (state?.optBoolean("smsVisible") != true) {
            result = evaluate(DreamScripts.REQUEST_SMS)
            log("인증번호받기 다시 시도: $result")
            delay(2200)
            state = probe()
        }
        if (state?.optBoolean("smsVisible") != true) {
            DreamBus.awaiting = false
            fail("인증번호 발송 화면으로 넘어가지 못했습니다. 앱 화면에서 '인증번호받기'를 눌러 주세요.")
            return false
        }
        return true
    }

    private suspend fun awaitSmsCode(timeoutMs: Long): String? {
        val stored = prefs.incomingCode
        if (stored.isNotBlank()) {
            prefs.incomingCode = ""
            return stored
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            DreamBus.consume()?.let {
                prefs.incomingCode = ""
                return it
            }
            val typed = probe()?.optString("code").orEmpty()
            if (typed.length in 4..6) return typed
            delay(1500)
        }
        return null
    }

    // ── WebView plumbing ─────────────────────────────────────────────────────────────────────

    private suspend fun load(url: String, timeoutMs: Long): Boolean {
        if (webView == null) return false
        val waiter = newPageWaiter()
        withContext(Dispatchers.Main) { webView?.loadUrl(url) }
        return awaitPage(waiter, timeoutMs)
    }

    private fun newPageWaiter(): CompletableDeferred<Unit> =
        CompletableDeferred<Unit>().also { pageWaiter = it }

    private suspend fun awaitPage(waiter: CompletableDeferred<Unit>, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { waiter.await() } != null

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun evaluate(js: String): String? = withContext(Dispatchers.Main) {
        val view = webView ?: return@withContext null
        suspendCancellableCoroutine { continuation ->
            try {
                view.evaluateJavascript(js) { raw -> continuation.resume(raw) }
            } catch (e: Exception) {
                continuation.resume(null)
            }
        }
    }

    /** The probe result, retried a few times because a page may still be settling. */
    private suspend fun probe(): JSONObject? {
        val raw = evaluate(DreamScripts.PROBE) ?: return null
        val decoded = runCatching { JSONTokener(raw).nextValue() }.getOrNull() as? String ?: return null
        return runCatching { JSONObject(decoded) }.getOrNull()
    }

    private suspend fun probeRetry(): JSONObject? {
        for (attempt in 0 until 3) {
            probe()?.let { if (!it.has("error")) return it }
            delay(800)
        }
        return probe()
    }

    // ── reporting ─────────────────────────────────────────────────────────────────────────────

    private fun log(message: String) {
        prefs.logLine(message)
        onLog(message)
    }

    private fun finish(summary: String) {
        lastSummary = summary
        prefs.lastResult = summary
        log("완료: $summary")
        Notifications.showResult(context, "⛳ 드림파크CC", summary)
    }

    private fun fail(reason: String) {
        lastSummary = reason
        prefs.lastResult = reason
        log("중단: $reason")
        Notifications.showResult(context, "⛳ 드림파크CC — 확인 필요", reason)
    }

    private fun mask(code: String): String =
        if (code.length <= 2) "**" else code.take(2) + "*".repeat(code.length - 2)

    private fun now(): String {
        val fmt = DateTimeFormatter.ofPattern("M월 d일 HH:mm", Locale.KOREAN)
        return java.time.ZonedDateTime.now(RunSchedule.ZONE).format(fmt)
    }
}
