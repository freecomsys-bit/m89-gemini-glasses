package com.fersaiyan.cyanbridge.ai.live

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.fersaiyan.cyanbridge.R

/**
 * Shows why a Gemini Live session could not start: the headline in plain words and, under it, the
 * close code, Google's own error JSON and the setup that was sent — all copyable, so a failure can
 * be reported with its evidence instead of ending in silence.
 *
 * It is opened from the Live foreground service (best effort: Android may refuse a background
 * activity start, in which case the failure notification keeps the same text and opens this screen
 * when tapped) and from the \"키 확인\" probe in the Gemini key settings.
 */
class GeminiLiveFailureActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.dialog_gemini_live_failure)

        val report = report()
        findViewById<TextView>(R.id.gemini_live_failure_headline).text = report.headline
        findViewById<TextView>(R.id.gemini_live_failure_detail).text = report.detail
        findViewById<Button>(R.id.gemini_live_failure_copy).setOnClickListener {
            copy(report.copyText)
            Toast.makeText(this, R.string.gemini_live_failure_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.gemini_live_failure_close).setOnClickListener { finish() }
    }

    private fun report(): GeminiLiveFailureReport {
        val headline = intent.getStringExtra(EXTRA_HEADLINE).orEmpty()
        val detail = intent.getStringExtra(EXTRA_DETAIL).orEmpty()
        return if (headline.isBlank() && detail.isBlank()) {
            GeminiLiveFailureReports.last ?: GeminiLiveFailureReport.UNKNOWN
        } else {
            GeminiLiveFailureReport(headline.ifBlank { GeminiLiveFailureReport.UNKNOWN.headline }, detail)
        }
    }

    private fun copy(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.gemini_live_failure_title), text))
    }

    companion object {
        private const val EXTRA_HEADLINE = "failure_headline"
        private const val EXTRA_DETAIL = "failure_detail"

        /** Longest text carried in the intent; the full report is in [GeminiLiveFailureReports.last]. */
        private const val MAX_INTENT_CHARS = 4_000

        fun intent(context: Context, report: GeminiLiveFailureReport): Intent =
            Intent(context, GeminiLiveFailureActivity::class.java).apply {
                putExtra(EXTRA_HEADLINE, report.headline.take(MAX_INTENT_CHARS))
                putExtra(EXTRA_DETAIL, report.detail.take(MAX_INTENT_CHARS))
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }

        /** Best effort: a background service may not be allowed to open a screen. */
        fun show(context: Context, report: GeminiLiveFailureReport) {
            GeminiLiveFailureReports.last = report
            runCatching { context.startActivity(intent(context, report)) }
        }
    }
}
