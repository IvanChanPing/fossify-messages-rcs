package com.textrcs.bridge

import android.content.Context
import android.provider.Telephony.Sms
import android.util.Log
import com.textrcs.diag.ScreenTracer
import org.fossify.commons.extensions.getMyContactsCursor
import org.fossify.commons.helpers.SimpleContactsHelper
import org.fossify.commons.models.PhoneNumber
import org.fossify.commons.models.SimpleContact
import org.fossify.messages.extensions.conversationsDB
import org.fossify.messages.extensions.getNameFromAddress
import org.fossify.messages.extensions.getNotificationBitmap
import org.fossify.messages.extensions.getThreadId
import org.fossify.messages.extensions.insertOrUpdateConversation
import org.fossify.messages.extensions.messagesDB
import org.fossify.messages.extensions.showReceivedMessageNotification
import org.fossify.messages.extensions.updateConversationArchivedStatus
import org.fossify.messages.helpers.refreshConversations
import org.fossify.messages.helpers.refreshMessages
import org.fossify.messages.models.Conversation
import org.fossify.messages.models.Message
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * TextraDbBridge — the Fossify STORE ADAPTER for the Google Messages RCS engine.
 *
 * Writes received/sent RCS messages DIRECTLY into Fossify's ROOM db
 * (`messagesDB` + `conversationsDB`), NOT the Telephony SMS provider — so it
 * works even when this app is NOT the default SMS app (companion model; Google
 * Messages stays default). Thread/message ids come from [RcsThread] (a high id
 * range flagged as RCS). Two Fossify read-paths are taught to honour these Room
 * rows: `getMessages` merges Room messages into the thread view, and
 * `getNewConversations` skips deleting RCS threads during the Telephony
 * reconcile.
 *
 * `IncomingMessageHandler` (RCS receive) + `SendManager`/writeOutgoing call the
 * six `write*` methods; the names/signatures match the reusable glue. Spam runs
 * FIRST in writeIncoming (block-list + log, no store/notify).
 *
 * MEDIA MMS: media bytes are persisted to `filesDir/rcs_mms/`; the caption text
 * is stored now. Rich in-thread image rendering is the tracked "M-MMS" follow-up.
 * STATUS: compile-target; on-device UNVERIFIED.
 */
object TextraDbBridge {

    private const val TAG = "TextRCSStore"
    private const val DEFAULT_SUB_ID = -1
    private val mediaCounter = AtomicInteger(0)

    /**
     * Resolve the thread id for [members]: prefer the contact's REAL Telephony
     * thread id so RCS messages merge into the SAME conversation as their SMS
     * history (fixes the "same number shows as two conversations" split). Fall
     * back to a synthetic [RcsThread] id only if Telephony can't resolve one
     * (lookup throws, or a pure-RCS contact with no Telephony thread).
     */
    private fun Context.resolveThreadId(members: Collection<String>): Long = try {
        val list = members.filter { it.isNotBlank() }
        val tid = when {
            list.isEmpty() -> 0L
            list.size == 1 -> getThreadId(list.first())
            else -> getThreadId(list.toSet())
        }
        val resolved = if (tid > 0L) tid else RcsThread.threadId(members)
        ScreenTracer.note("THREADID resolve members=${list.size} telephony=$tid → used=$resolved isRcs=${resolved >= RcsThread.BASE}")
        resolved
    } catch (e: Throwable) {
        ScreenTracer.note("THREADID resolve FAIL ${e.javaClass.simpleName} → synthetic")
        RcsThread.threadId(members)
    }

    fun writeIncoming(senderPhone: String, body: String, timestampMs: Long, googleMessageId: String = ""): Boolean {
        val ctx = AppRef.context ?: return false
        val spam = RcsSpam.isSpam(ctx, body, senderPhone)
        return try {
            val threadId = ctx.resolveThreadId(listOf(senderPhone))
            // Spam/scam is no longer silently dropped: the message is still
            // stored, but its conversation is moved to the Archive (the "spam
            // folder") and no notification is posted — so it stays reviewable
            // instead of vanishing. (RcsSpam.isSpam already block-listed the
            // sender and recorded it in the SpamLog viewer.)
            // Notification is fired by GmNotificationListener directly from the
            // Google Messages notification (immediate, and independent of this
            // download), so the download writes the thread row SILENTLY to
            // avoid a double notification.
            val id = ctx.store(senderPhone, threadId, body, timestampMs, incoming = true, members = listOf(senderPhone), notify = false, googleMessageId = googleMessageId)
            if (spam) {
                try { ctx.updateConversationArchivedStatus(threadId, true) } catch (_: Throwable) {}
                ScreenTracer.note("RCV writeIncoming SPAM archived sender.tail=${senderPhone.takeLast(4)} threadId=$threadId id=$id")
            } else {
                ScreenTracer.note("RCV writeIncoming sender.tail=${senderPhone.takeLast(4)} id=$id len=${body.length}")
            }
            id > 0L
        } catch (e: Throwable) { fail("writeIncoming", e) }
    }

    fun writeIncomingGroup(senderPhone: String, memberPhones: List<String>, text: String, timestampMs: Long, googleMessageId: String = ""): Boolean {
        AppRef.context ?: return false
        if (memberPhones.size < 2 || text.isEmpty()) return false
        return try {
            val ctx = AppRef.context!!
            val id = ctx.store(senderPhone, ctx.resolveThreadId(memberPhones), text, timestampMs, incoming = true, members = memberPhones, notify = true, googleMessageId = googleMessageId)
            ScreenTracer.note("RCV-GROUP writeIncomingGroup members=${memberPhones.size} id=$id")
            id > 0L
        } catch (e: Throwable) { fail("writeIncomingGroup", e) }
    }

    fun writeOutgoing(recipientPhones: List<String>, body: String, timestampMs: Long): Boolean {
        val ctx = AppRef.context ?: return false
        if (recipientPhones.isEmpty()) return false
        return try {
            val id = ctx.store(recipientPhones.first(), ctx.resolveThreadId(recipientPhones), body, timestampMs, incoming = false, members = recipientPhones, notify = false)
            ScreenTracer.note("SEND writeOutgoing to.n=${recipientPhones.size} id=$id")
            id > 0L
        } catch (e: Throwable) { fail("writeOutgoing", e) }
    }

    /**
     * Persist an outgoing RCS message into a SPECIFIC (already-open) thread so it
     * shows as a sent bubble in the conversation the user sent from. The RCS
     * transmit path (RcsSend/SendManager) never writes a local row and Google's
     * own-send echo is skipped (it carries our tmpID), so without this the sent
     * message never appears. Uses the caller's threadId (not the synthetic one)
     * so ThreadActivity's getMessages(threadId) refresh picks it up.
     */
    fun writeOutgoingToThread(threadId: Long, recipient: String, body: String, timestampMs: Long): Boolean {
        val ctx = AppRef.context ?: return false
        if (body.isEmpty()) return false
        return try {
            val id = ctx.store(recipient, threadId, body, timestampMs, incoming = false, members = listOf(recipient), notify = false, refresh = false)
            ScreenTracer.note("SEND writeOutgoingToThread threadId=$threadId to.tail=${recipient.takeLast(4)} id=$id refresh=skipped")
            id > 0L
        } catch (e: Throwable) { fail("writeOutgoingToThread", e) }
    }

    /**
     * Group variant of [writeOutgoingToThread]: persist an outgoing group RCS
     * text into a SPECIFIC (already-open) group thread so it shows as a sent
     * bubble. Same rationale as the 1:1 version — the RCS transmit writes no
     * local row and the own-send echo is skipped — but keyed by the full
     * member set so it lands in the group conversation.
     */
    fun writeOutgoingGroupToThread(threadId: Long, members: List<String>, body: String, timestampMs: Long): Boolean {
        val ctx = AppRef.context ?: return false
        if (body.isEmpty() || members.isEmpty()) return false
        return try {
            val id = ctx.store(members.first(), threadId, body, timestampMs, incoming = false, members = members, notify = false, refresh = false)
            ScreenTracer.note("SEND writeOutgoingGroupToThread threadId=$threadId n=${members.size} id=$id refresh=skipped")
            id > 0L
        } catch (e: Throwable) { fail("writeOutgoingGroupToThread", e) }
    }

    fun writeSystemMessage(context: Context, memberPhones: List<String>, text: String, timestampMs: Long): Boolean {
        val ctx = AppRef.context ?: context
        if (memberPhones.isEmpty() || text.isEmpty()) return false
        return try {
            val threadId = ctx.resolveThreadId(memberPhones)
            if (ctx.messagesDB.getThreadMessages(threadId).isEmpty()) {
                ScreenTracer.note("SYS writeSystemMessage dropped — no existing convo")
                return false
            }
            val id = ctx.store(memberPhones.first(), threadId, text, timestampMs, incoming = true, members = memberPhones, notify = false)
            id > 0L
        } catch (e: Throwable) { fail("writeSystemMessage", e) }
    }

    fun writeIncomingMms(context: Context, senderPhone: String, text: String?, mediaBytes: ByteArray, mediaMime: String, timestampMs: Long, googleMessageId: String = ""): Boolean {
        val ctx = AppRef.context ?: context
        return try {
            val path = saveMedia(ctx, mediaBytes, mediaMime)
            val id = ctx.store(senderPhone, ctx.resolveThreadId(listOf(senderPhone)), captionWithMediaMarker(text, mediaMime), timestampMs, incoming = true, members = listOf(senderPhone), notify = true, googleMessageId = googleMessageId)
            ScreenTracer.note("RCV-MMS writeIncomingMms sender.tail=${senderPhone.takeLast(4)} media=${mediaBytes.size}b path=${path != null} id=$id")
            id > 0L
        } catch (e: Throwable) { fail("writeIncomingMms", e) }
    }

    fun writeIncomingGroupMms(context: Context, senderPhone: String, toAddresses: List<String>, text: String?, mediaBytes: ByteArray?, mediaMime: String?, timestampMs: Long, googleMessageId: String = ""): Boolean {
        val ctx = AppRef.context ?: context
        return try {
            val members = (listOf(senderPhone) + toAddresses).distinct()
            if (mediaBytes != null && mediaMime != null) saveMedia(ctx, mediaBytes, mediaMime)
            val id = ctx.store(senderPhone, ctx.resolveThreadId(members), captionWithMediaMarker(text, mediaMime), timestampMs, incoming = true, members = members, notify = true, googleMessageId = googleMessageId)
            ScreenTracer.note("RCV-GROUP-MMS writeIncomingGroupMms members=${members.size} media=${mediaBytes?.size ?: -1} id=$id")
            id > 0L
        } catch (e: Throwable) { fail("writeIncomingGroupMms", e) }
    }

    /** Insert one RCS message + upsert its conversation, all in Fossify's Room db. */
    private fun Context.store(
        address: String, threadId: Long, body: String, tsMs: Long,
        incoming: Boolean, members: List<String>, notify: Boolean,
        refresh: Boolean = true, googleMessageId: String = "",
    ): Long {
        val type = if (incoming) Sms.MESSAGE_TYPE_INBOX else Sms.MESSAGE_TYPE_SENT
        val id = RcsThread.nextMessageId()
        val dateSec = (tsMs / 1000L).toInt()
        val photoUri = try { SimpleContactsHelper(this).getPhotoUriFromPhoneNumber(address) } catch (_: Throwable) { "" }
        val senderName = try { getMyContactsCursor(favoritesOnly = false, withPhoneNumbersOnly = true).use { getNameFromAddress(address, it) } } catch (_: Throwable) { address }
        val mem = members.ifEmpty { listOf(address) }
        val isGroup = mem.size > 1
        val contacts = ArrayList(mem.map { phone ->
            val isSender = phone == address
            buildContact(phone, if (isSender) senderName else phone, if (isSender) photoUri else "")
        })
        val message = Message(
            id = id, body = body, type = type, status = Sms.STATUS_NONE,
            participants = contacts, date = dateSec, read = !incoming,
            threadId = threadId, isMMS = false, attachment = null,
            senderPhoneNumber = address, senderName = senderName, senderPhotoUri = photoUri,
            subscriptionId = DEFAULT_SUB_ID,
        )
        messagesDB.insertOrUpdate(message)
        // Link this row to its Google messageID so reactions / per-message
        // receipts can target it later across the ID boundary (see RcsIdMap).
        if (googleMessageId.isNotEmpty()) RcsIdMap.record(this, id, googleMessageId)

        val existing = try { conversationsDB.getConversationWithThreadId(threadId) } catch (_: Throwable) { null }
        val unread = if (incoming) ((existing?.unreadCount ?: 0) + 1) else 0
        val title = if (isGroup) mem.joinToString(", ") else senderName.ifBlank { address }
        val conv = Conversation(
            threadId = threadId, snippet = body, date = dateSec, read = !incoming,
            title = title, photoUri = photoUri, isGroupConversation = isGroup,
            phoneNumber = mem.joinToString(", "), unreadCount = unread,
        )
        runCatching { insertOrUpdateConversation(conv) }
        // For an outgoing message written into an already-open thread, the
        // ThreadActivity send flow updates the UI itself (getMessages +
        // insertOrUpdateMessage). Posting the global refresh here too triggers a
        // competing full reload that races the initial history-load, making the
        // just-sent bubble + history flicker/disappear. Skip it in that case.
        if (refresh) { refreshMessages(); refreshConversations() }
        if (notify && incoming) {
            val bmp = try { getNotificationBitmap(photoUri) } catch (_: Throwable) { null }
            showReceivedMessageNotification(id, address, senderName, body, threadId, bmp)
        }
        return id
    }

    private fun buildContact(phone: String, name: String, photoUri: String): SimpleContact =
        SimpleContact(0, 0, name, photoUri, arrayListOf(PhoneNumber(phone, 0, "", phone)), ArrayList(), ArrayList())

    private fun saveMedia(context: Context, bytes: ByteArray, mime: String): String? = try {
        val dir = File(context.filesDir, "rcs_mms").apply { mkdirs() }
        val ext = when {
            mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
            mime.contains("png") -> "png"; mime.contains("gif") -> "gif"
            mime.contains("mp4") || mime.contains("video") -> "mp4"
            mime.contains("audio") -> "amr"; else -> "bin"
        }
        val f = File(dir, "${System.currentTimeMillis()}_${mediaCounter.incrementAndGet()}.$ext")
        f.writeBytes(bytes); f.absolutePath
    } catch (e: Throwable) { Log.w(TAG, "saveMedia failed: ${e.message}"); null }

    private fun captionWithMediaMarker(text: String?, mime: String?): String {
        val caption = text?.trim().orEmpty()
        val marker = when {
            mime == null -> ""; mime.startsWith("image") -> "📷 photo"
            mime.startsWith("video") -> "🎥 video"; mime.startsWith("audio") -> "🎤 audio"
            else -> "📎 attachment"
        }
        return when {
            caption.isNotEmpty() && marker.isNotEmpty() -> "$caption\n$marker"
            caption.isNotEmpty() -> caption
            else -> marker.ifEmpty { "📎 attachment" }
        }
    }

    private fun fail(where: String, e: Throwable): Boolean {
        Log.w(TAG, "$where failed: ${e.javaClass.simpleName}: ${e.message}")
        ScreenTracer.note("STORE $where FAIL ${e.javaClass.simpleName}: ${e.message}")
        return false
    }
}
