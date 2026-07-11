package com.textrcs.bridge

import android.content.Context
import com.textrcs.diag.ScreenTracer
import kotlinx.coroutines.runBlocking
import uniffi.textrcs_libgm.SpamConfig
import uniffi.textrcs_libgm.SpamLevel
import uniffi.textrcs_libgm.spamClassify
import uniffi.textrcs_libgm.spamConfigure
import org.fossify.commons.extensions.addBlockedNumber
import java.io.File

/**
 * RcsSpam — on-device spam filter for incoming messages, backed by the Rust
 * engine's offline classifier (`spam_classify`).
 *
 * [init] configures the classifier once (enabled, offline-only, JSON indicator
 * cache in filesDir) — called from App.onCreate. [isSpam] classifies one
 * message; callers DROP the message when it returns true.
 *
 * Wired into BOTH receive paths: cellular SMS (`SmsReceiver`, after the
 * blocked-keyword/blocked-number checks) and RCS
 * (`TextraDbBridge.writeIncoming`). A SPAM or SCAM verdict is blocked;
 * SUSPICIOUS/CLEAN pass through. spamClassify is suspend → wrapped in
 * runBlocking on the already-background receive thread.
 *
 * STATUS: compile-target; on-device classification NOT yet exercised.
 */
object RcsSpam {
    @Volatile private var configured = false

    fun init(context: Context) {
        if (configured) return
        try {
            val cache = File(context.filesDir, "spam_indicators.json").absolutePath
            spamConfigure(
                SpamConfig(
                    enabled = true,
                    onlineEnabled = false,
                    cachePath = cache,
                    feeds = emptyList(),
                    safebrowsingApiKey = "",
                    numberReputationUrlTemplate = "",
                    numberReputationFlagSubstring = "",
                    // Online number-reputation lookup stays disabled here
                    // (onlineEnabled=false, empty URL template), so the new
                    // request-header name/value the engine added are empty.
                    numberReputationHeaderName = "",
                    numberReputationHeaderValue = "",
                )
            )
            configured = true
        } catch (e: Throwable) {
            ScreenTracer.note("SPAM configure FAIL ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun isSpam(context: Context, text: String, sender: String): Boolean {
        if (text.isBlank()) return false
        if (!configured) init(context)
        return try {
            val v = runBlocking { spamClassify(text, sender) }
            val blocked = v.level == SpamLevel.SPAM || v.level == SpamLevel.SCAM
            if (blocked) {
                // Add to Fossify's NATIVE block list BEFORE the caller stores/notifies,
                // and keep a recoverable copy in the spam log (viewable + unblockable).
                try { context.applicationContext.addBlockedNumber(sender) } catch (_: Throwable) {}
                com.textrcs.spam.SpamLog.add(context, sender, text, System.currentTimeMillis(), v.level.name, v.reasons.firstOrNull() ?: v.level.name)
                ScreenTracer.note("SPAM blocked+listed level=${v.level} sender.tail=${sender.takeLast(4)} reasons=${v.reasons.take(2)}")
            }
            blocked
        } catch (e: Throwable) {
            false
        }
    }
}
