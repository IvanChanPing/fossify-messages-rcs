package com.textrcs.bridge

import android.content.Context
import com.textrcs.protocol.SessionStore
import com.textrcs.send.SendManager

/**
 * RcsSend — outgoing SEND gate that routes a text through the Google Messages
 * RCS relay (SendManager) instead of the cellular SMS path, when paired.
 *
 * Called from `ThreadActivity.sendNormalMessage` BEFORE the normal
 * `sendMessageCompat`. Returns true if it handled the send over RCS (caller
 * then SKIPS the SMS send; the relay echoes the message back and
 * TextraDbBridge.writeOutgoing renders the sent bubble). Returns false to fall
 * through to Fossify's existing SMS/MMS send.
 *
 * SCOPE (caps 1–3, first pass): 1:1 TEXT only — single recipient, no
 * attachments, paired session present. Group send and media send deliberately
 * fall through to Fossify's normal path (RCS group-send needs a multi-number
 * GetOrCreateConversation; RCS media-send needs an upload path — both TODO).
 * SendManager.sendText is non-blocking (own executor) so this is UI-thread safe.
 *
 * STATUS: compile-target; on-device send NOT yet exercised.
 */
object RcsSend {
    fun trySend(context: Context, addresses: Collection<String>, text: String, hasAttachments: Boolean): Boolean {
        // Media/attachment sends still fall through to Fossify's MMS path
        // (RCS media-send needs the attachment bytes, wired at the call site —
        // TODO). 1:1 AND group TEXT now route over RCS.
        if (hasAttachments || addresses.isEmpty() || text.isBlank()) {
            com.textrcs.diag.ScreenTracer.note("RCSSEND trySend DECLINE→SMS hasAtt=$hasAttachments nAddr=${addresses.size} blank=${text.isBlank()}")
            return false
        }
        if (!SessionStore(context.applicationContext).hasSession()) {
            com.textrcs.diag.ScreenTracer.note("RCSSEND trySend DECLINE→SMS no-session")
            return false
        }
        return try {
            val holdToken = com.textrcs.wake.ConnectionManager.newToken("send")
            com.textrcs.wake.ConnectionManager.acquire(context.applicationContext, holdToken)
            val mgr = SendManager.get(context.applicationContext)
            if (addresses.size == 1) {
                com.textrcs.diag.ScreenTracer.note("RCSSEND trySend → SendManager.sendText to.tail=${addresses.first().takeLast(4)} len=${text.length} (NOTE: no local bubble written here)")
                mgr.sendText(addresses.first(), text)
            } else {
                com.textrcs.diag.ScreenTracer.note("RCSSEND trySend → SendManager.sendTextGroup n=${addresses.size} len=${text.length}")
                mgr.sendTextGroup(addresses.toList(), text)
            }
            com.textrcs.diag.ScreenTracer.note("RCSSEND trySend enqueued-async; release hold in 7s")
            com.textrcs.wake.ConnectionManager.releaseAfter(holdToken, 7_000L)
            true
        } catch (e: Throwable) {
            com.textrcs.diag.ScreenTracer.note("RCSSEND trySend THREW ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }
}
