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
        if (hasAttachments || addresses.size != 1 || text.isBlank()) return false
        if (!SessionStore(context.applicationContext).hasSession()) return false
        return try {
            val holdToken = com.textrcs.wake.ConnectionManager.newToken("send")
            com.textrcs.wake.ConnectionManager.acquire(context.applicationContext, holdToken)
            SendManager.get(context.applicationContext).sendText(addresses.first(), text)
            com.textrcs.wake.ConnectionManager.releaseAfter(holdToken, 7_000L)
            true
        } catch (e: Throwable) {
            false
        }
    }
}
