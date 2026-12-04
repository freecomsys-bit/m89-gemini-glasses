package com.parkjunuk.dreampark.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.parkjunuk.dreampark.core.SmsCodeParser
import com.parkjunuk.dreampark.data.DreamPrefs
import com.parkjunuk.dreampark.notify.Notifications

/**
 * Watches incoming SMS while a 드림파크CC application is waiting for its certification number.
 * The code is picked out with [SmsCodeParser] (드림파크/인증번호 keyword + a standalone 6-digit
 * number), published on [DreamBus] for the WebView step, and kept in DreamPrefs as a fallback for
 * a code that arrives a little early. The broadcast is never aborted, so the phone's own messaging
 * app still gets the message.
 *
 * A message that does not name 드림파크 is accepted only while the app is actually waiting for its
 * code ([DreamBus.awaiting]), so another service's login code cannot be typed into the club's form
 * at some random time.
 */
class SmsCodeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (e: Exception) {
            null
        } ?: return

        val body = messages.joinToString(" ") { it.displayMessageBody ?: "" }.trim()
        val sender = messages.firstOrNull()?.displayOriginatingAddress
        if (body.isEmpty()) return

        val fromClub = SmsCodeParser.isClubMessage(body, sender)
        if (!fromClub && !DreamBus.awaiting) return
        val code = SmsCodeParser.extract(body, sender) ?: SmsCodeParser.extractLoose(body, sender) ?: return

        val prefs = DreamPrefs(context)
        prefs.incomingCode = code
        prefs.logLine("문자 인증번호 수신 (${sender ?: "발신번호 없음"})")
        DreamBus.postCode(code)
        Notifications.showResult(context, "인증번호 도착", "드림파크CC 인증번호 $code 를 자동으로 입력합니다.")
    }
}
