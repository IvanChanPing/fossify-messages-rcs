package com.textrcs.spam

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.textrcs.bridge.RcsSpam
import com.textrcs.diag.ScreenTracer
import org.fossify.messages.extensions.conversationsDB
import org.fossify.messages.extensions.updateConversationArchivedStatus

/**
 * SpamScanner — the Textra-style "scan existing messages for spam" action.
 *
 * Runs the on-device classifier ([RcsSpam.isSpam], backed by the Rust engine's
 * offline `spam_classify`) over every non-archived conversation's latest text.
 * A SPAM/SCAM verdict:
 *   - blocks the sender on Fossify's native block list  (done inside isSpam),
 *   - records the message in [SpamLog] (viewer / unblock) (done inside isSpam),
 *   - ARCHIVES the conversation so it leaves the inbox but stays reviewable.
 * SPAM + SCAM only — SUSPICIOUS/CLEAN are left untouched (the user's choice).
 */
object SpamScanner {
    @Volatile private var running = false

    /** Scan on a background thread; [onDone] is posted to the main thread. */
    fun scan(context: Context, onDone: (scanned: Int, flagged: Int) -> Unit) {
        if (running) {
            onDone(-1, -1)
            return
        }
        running = true
        val ctx = context.applicationContext
        Thread({
            var scanned = 0
            var flagged = 0
            try {
                val convos = ctx.conversationsDB.getNonArchived()
                ScreenTracer.note("SPAMSCAN start convos=${convos.size}")
                for (conv in convos) {
                    val text = conv.snippet
                    val sender = conv.phoneNumber.substringBefore(',').trim()
                    if (text.isBlank() || sender.isBlank() || conv.isGroupConversation) continue
                    scanned++
                    if (RcsSpam.isSpam(ctx, text, sender)) {
                        flagged++
                        try { ctx.updateConversationArchivedStatus(conv.threadId, true) } catch (_: Throwable) {}
                    }
                }
                ScreenTracer.note("SPAMSCAN done scanned=$scanned flagged=$flagged")
            } catch (e: Throwable) {
                ScreenTracer.note("SPAMSCAN FAIL ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                running = false
                Handler(Looper.getMainLooper()).post { onDone(scanned, flagged) }
            }
        }, "SpamScan").apply { isDaemon = true }.start()
    }
}
