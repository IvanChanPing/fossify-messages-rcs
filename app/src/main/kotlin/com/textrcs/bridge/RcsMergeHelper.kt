package com.textrcs.bridge

import android.content.Context
import com.textrcs.diag.ScreenTracer
import org.fossify.messages.extensions.conversationsDB
import org.fossify.messages.extensions.messagesDB

/**
 * RcsMergeHelper — the "single main DB" merge step.
 *
 * Room is the MAIN db for the conversation list + thread view (Fossify is
 * NOT the phone's default SMS app in the companion model — Google Messages
 * is — so it can never WRITE `content://sms`; DbCapabilityProbe confirms the
 * insert-then-requery returns nothing). Telephony/SMS is synced INTO Room
 * (see [SmsRoomSync] for startup + [SmsReceiver]-side new-message sync).
 *
 * Before this sync existed, a contact could get an RCS message BEFORE any
 * Telephony thread existed for them, so `TextraDbBridge.resolveThreadId`
 * fell back to a synthetic [RcsThread] id. Once a real Telephony thread for
 * that same number later appears, the two would sit in Room as two separate
 * conversations for the same person. This function collapses that: given a
 * real thread's phone number(s), it recomputes the synthetic id that would
 * have been used for the same numbers, and — if such a synthetic
 * conversation exists — moves its messages into the real thread and deletes
 * the synthetic conversation row.
 */
object RcsMergeHelper {
    fun mergeSyntheticIntoReal(context: Context, phoneNumbers: Collection<String>, realThreadId: Long): Boolean {
        if (phoneNumbers.isEmpty() || RcsThread.isRcsThread(realThreadId)) return false
        val syntheticId = RcsThread.threadId(phoneNumbers)
        if (syntheticId == realThreadId) return false
        val existing = try {
            context.conversationsDB.getConversationWithThreadId(syntheticId)
        } catch (_: Throwable) { null } ?: return false

        val messages = try { context.messagesDB.getThreadMessages(syntheticId) } catch (_: Throwable) { emptyList() }
        messages.forEach { m -> context.messagesDB.insertOrUpdate(m.copy(threadId = realThreadId)) }
        context.messagesDB.deleteAllThreadMessages(syntheticId)
        context.conversationsDB.deleteThreadId(syntheticId)
        ScreenTracer.note(
            "MERGE synthetic=$syntheticId → real=$realThreadId movedMessages=${messages.size} title=${existing.title}",
        )
        return true
    }
}
