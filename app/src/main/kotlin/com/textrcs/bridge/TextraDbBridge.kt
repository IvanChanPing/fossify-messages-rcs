package com.textrcs.bridge

import android.content.Context
import android.provider.Telephony.Sms
import android.util.Log
import com.textrcs.diag.ScreenTracer
import org.fossify.commons.extensions.getMyContactsCursor
import org.fossify.commons.helpers.SimpleContactsHelper
import org.fossify.commons.models.PhoneNumber
import org.fossify.commons.models.SimpleContact
import org.fossify.messages.extensions.getConversations
import org.fossify.messages.extensions.getNameFromAddress
import org.fossify.messages.extensions.getNotificationBitmap
import org.fossify.messages.extensions.getThreadId
import org.fossify.messages.extensions.insertNewSMS
import org.fossify.messages.extensions.insertOrUpdateConversation
import org.fossify.messages.extensions.messagesDB
import org.fossify.messages.extensions.showReceivedMessageNotification
import org.fossify.messages.helpers.refreshConversations
import org.fossify.messages.helpers.refreshMessages
import org.fossify.messages.models.Message
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * TextraDbBridge — the Fossify Messages STORE ADAPTER for the Google Messages
 * RCS engine.
 *
 * WHAT IT IS: the app-specific "write into my message store" layer of the
 * TextRCS integration. `IncomingMessageHandler` (which parses the relay's
 * `UpdateEvents` frames) and `SendManager` call these six `write*` methods; the
 * object name and the six signatures are kept EXACTLY as the reusable glue
 * expects, so `IncomingMessageHandler`/`SendManager` compile unchanged. In the
 * original TextRCS this class reflected into Textra's private DB; here every
 * method writes into Fossify's own store instead.
 *
 * HOW IT WRITES (verified against Fossify's own SmsReceiver flow):
 *   - `insertNewSMS(address, subject, body, dateMs, read, threadId, type, subId)`
 *     inserts into the Telephony SMS provider (content://sms) and returns the
 *     new _id. This is telephony-backed, so it SURVIVES Fossify's telephony
 *     sync (a plain Room-only insert would be wiped).
 *   - then a `Message` row (Room, `messagesDB.insertOrUpdate`) so it shows in
 *     the UI immediately; `Message.date` is SECONDS (relay ts is ms → /1000).
 *   - `getConversations(threadId)` + `insertOrUpdateConversation`, then
 *     `refreshMessages()`/`refreshConversations()`, and for incoming a
 *     `showReceivedMessageNotification(...)`.
 *
 * GROUPS: a group conversation is keyed by its MEMBER SET via
 * `getThreadId(members.toSet())` — one thread per unique set (never a
 * per-libgm-conversation thread; that would duplicate).
 *
 * MEDIA MMS (writeIncomingMms / writeIncomingGroupMms): correct binary-MMS
 * injection into Fossify requires writing the Telephony MMS provider
 * (content://mms + /part) the way the platform does — Fossify populates MMS by
 * reading that provider back (getLatestMMS), NOT by a direct Room insert. That
 * provider write is the tracked follow-up "M-MMS" (see the integration
 * journal). Until then these two methods deliver the message's CAPTION text
 * (telephony-backed, sync-safe, no text lost) and PERSIST the media bytes to
 * `filesDir/rcs_mms/` so nothing is discarded, and return true.
 *
 * STATUS: compile-target for M2; on-device receive/notify NOT yet exercised.
 */
object TextraDbBridge {

    private const val TAG = "TextRCSStore"
    private const val DEFAULT_SUB_ID = -1
    private val mediaCounter = AtomicInteger(0)

    // ── public API (called by IncomingMessageHandler / SendManager) ─────────

    /** 1:1 inbound text. */
    fun writeIncoming(senderPhone: String, body: String, timestampMs: Long): Boolean {
        val ctx = AppRef.context ?: return false
        if (RcsSpam.isSpam(ctx, body, senderPhone)) { ScreenTracer.note("RCV writeIncoming BLOCKED as spam sender.tail=${senderPhone.takeLast(4)}"); return false }
        return try {
            val threadId = ctx.getThreadId(senderPhone)
            val id = ctx.storeText(senderPhone, threadId, body, timestampMs, incoming = true, participants = listOf(senderPhone), notify = true)
            ScreenTracer.note("RCV writeIncoming sender.tail=${senderPhone.takeLast(4)} id=$id len=${body.length}")
            id > 0L
        } catch (e: Throwable) { fail("writeIncoming", e) }
    }

    /** Inbound GROUP text — threaded by the member set. */
    fun writeIncomingGroup(senderPhone: String, memberPhones: List<String>, text: String, timestampMs: Long): Boolean {
        val ctx = AppRef.context ?: return false
        if (memberPhones.size < 2 || text.isEmpty()) return false
        return try {
            val threadId = ctx.getThreadId(memberPhones.toSet())
            val id = ctx.storeText(senderPhone, threadId, text, timestampMs, incoming = true, participants = memberPhones, notify = true)
            ScreenTracer.note("RCV-GROUP writeIncomingGroup members=${memberPhones.size} id=$id")
            id > 0L
        } catch (e: Throwable) { fail("writeIncomingGroup", e) }
    }

    /** Outbound text we already sent through the relay — shown as a SENT bubble. */
    fun writeOutgoing(recipientPhones: List<String>, body: String, timestampMs: Long): Boolean {
        val ctx = AppRef.context ?: return false
        if (recipientPhones.isEmpty()) return false
        return try {
            val threadId = if (recipientPhones.size == 1) ctx.getThreadId(recipientPhones[0]) else ctx.getThreadId(recipientPhones.toSet())
            val id = ctx.storeText(recipientPhones.first(), threadId, body, timestampMs, incoming = false, participants = recipientPhones, notify = false)
            ScreenTracer.note("SEND writeOutgoing to.n=${recipientPhones.size} id=$id")
            id > 0L
        } catch (e: Throwable) { fail("writeOutgoing", e) }
    }

    /**
     * A relay status notice (group created / "now end-to-end encrypted" / a
     * participant joined). Written ONLY if the conversation already has
     * messages — never create a thread just to hold a notice.
     */
    fun writeSystemMessage(context: Context, memberPhones: List<String>, text: String, timestampMs: Long): Boolean {
        val ctx = AppRef.context ?: context
        if (memberPhones.isEmpty() || text.isEmpty()) return false
        return try {
            val threadId = if (memberPhones.size == 1) ctx.getThreadId(memberPhones[0]) else ctx.getThreadId(memberPhones.toSet())
            if (ctx.messagesDB.getThreadMessages(threadId).isEmpty()) {
                ScreenTracer.note("SYS writeSystemMessage dropped — no existing convo")
                return false
            }
            val id = ctx.storeText(memberPhones.first(), threadId, text, timestampMs, incoming = true, participants = memberPhones, notify = false)
            id > 0L
        } catch (e: Throwable) { fail("writeSystemMessage", e) }
    }

    /** Inbound 1:1 MMS (media + optional caption). See MEDIA MMS note in the header. */
    fun writeIncomingMms(context: Context, senderPhone: String, text: String?, mediaBytes: ByteArray, mediaMime: String, timestampMs: Long): Boolean {
        val ctx = AppRef.context ?: context
        return try {
            val path = saveMedia(ctx, mediaBytes, mediaMime)
            val threadId = ctx.getThreadId(senderPhone)
            val body = captionWithMediaMarker(text, mediaMime)
            val id = ctx.storeText(senderPhone, threadId, body, timestampMs, incoming = true, participants = listOf(senderPhone), notify = true)
            ScreenTracer.note("RCV-MMS writeIncomingMms sender.tail=${senderPhone.takeLast(4)} media=${mediaBytes.size}b path=${path != null} id=$id")
            id > 0L
        } catch (e: Throwable) { fail("writeIncomingMms", e) }
    }

    /** Inbound GROUP MMS (optional media + optional caption). See MEDIA MMS note. */
    fun writeIncomingGroupMms(context: Context, senderPhone: String, toAddresses: List<String>, text: String?, mediaBytes: ByteArray?, mediaMime: String?, timestampMs: Long): Boolean {
        val ctx = AppRef.context ?: context
        return try {
            val members = (listOf(senderPhone) + toAddresses).distinct()
            if (mediaBytes != null && mediaMime != null) saveMedia(ctx, mediaBytes, mediaMime)
            val threadId = if (members.size >= 2) ctx.getThreadId(members.toSet()) else ctx.getThreadId(senderPhone)
            val body = captionWithMediaMarker(text, mediaMime)
            val id = ctx.storeText(senderPhone, threadId, body, timestampMs, incoming = true, participants = members, notify = true)
            ScreenTracer.note("RCV-GROUP-MMS writeIncomingGroupMms members=${members.size} media=${mediaBytes?.size ?: -1} id=$id")
            id > 0L
        } catch (e: Throwable) { fail("writeIncomingGroupMms", e) }
    }

    // ── internals ───────────────────────────────────────────────────────────

    /**
     * Insert one telephony-backed text message (SMS provider) + its Room row,
     * refresh the UI, and optionally post a received-message notification.
     * Returns the new message id, or 0 on failure.
     */
    private fun Context.storeText(
        address: String,
        threadId: Long,
        body: String,
        tsMs: Long,
        incoming: Boolean,
        participants: List<String>,
        notify: Boolean,
    ): Long {
        val type = if (incoming) Sms.MESSAGE_TYPE_INBOX else Sms.MESSAGE_TYPE_SENT
        val readInt = if (incoming) 0 else 1
        val newId = insertNewSMS(address, "", body, tsMs, readInt, threadId, type, DEFAULT_SUB_ID)
        if (newId <= 0L) return 0L

        val photoUri = try { SimpleContactsHelper(this).getPhotoUriFromPhoneNumber(address) } catch (_: Throwable) { "" }
        val senderName = try {
            getMyContactsCursor(favoritesOnly = false, withPhoneNumbersOnly = true).use { getNameFromAddress(address, it) }
        } catch (_: Throwable) { address }

        val contacts = ArrayList(participants.ifEmpty { listOf(address) }.map { phone ->
            val isSender = phone == address
            buildContact(phone, if (isSender) senderName else phone, if (isSender) photoUri else "")
        })

        val message = Message(
            id = newId,
            body = body,
            type = type,
            status = Sms.STATUS_NONE,
            participants = contacts,
            date = (tsMs / 1000L).toInt(),
            read = !incoming,
            threadId = threadId,
            isMMS = false,
            attachment = null,
            senderPhoneNumber = address,
            senderName = senderName,
            senderPhotoUri = photoUri,
            subscriptionId = DEFAULT_SUB_ID,
        )
        messagesDB.insertOrUpdate(message)
        getConversations(threadId).firstOrNull()?.let { runCatching { insertOrUpdateConversation(it) } }
        refreshMessages()
        refreshConversations()
        if (notify && incoming) {
            val bmp = try { getNotificationBitmap(photoUri) } catch (_: Throwable) { null }
            showReceivedMessageNotification(newId, address, senderName, body, threadId, bmp)
        }
        return newId
    }

    private fun buildContact(phone: String, name: String, photoUri: String): SimpleContact =
        SimpleContact(
            rawId = 0,
            contactId = 0,
            name = name,
            photoUri = photoUri,
            phoneNumbers = arrayListOf(PhoneNumber(value = phone, type = 0, label = "", normalizedNumber = phone)),
            birthdays = ArrayList(),
            anniversaries = ArrayList(),
        )

    /** Persist relay media bytes so they are not discarded (M-MMS: wire to MMS provider). */
    private fun saveMedia(context: Context, bytes: ByteArray, mime: String): String? = try {
        val dir = File(context.filesDir, "rcs_mms").apply { mkdirs() }
        val ext = when {
            mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
            mime.contains("png") -> "png"
            mime.contains("gif") -> "gif"
            mime.contains("mp4") || mime.contains("video") -> "mp4"
            mime.contains("audio") -> "amr"
            else -> "bin"
        }
        val f = File(dir, "${tsTag()}_${mediaCounter.incrementAndGet()}.$ext")
        f.writeBytes(bytes)
        f.absolutePath
    } catch (e: Throwable) {
        Log.w(TAG, "saveMedia failed: ${e.message}")
        null
    }

    private fun captionWithMediaMarker(text: String?, mime: String?): String {
        val caption = text?.trim().orEmpty()
        val marker = when {
            mime == null -> ""
            mime.startsWith("image") -> "📷 photo"
            mime.startsWith("video") -> "🎥 video"
            mime.startsWith("audio") -> "🎤 audio"
            else -> "📎 attachment"
        }
        return when {
            caption.isNotEmpty() && marker.isNotEmpty() -> "$caption\n$marker"
            caption.isNotEmpty() -> caption
            else -> marker.ifEmpty { "📎 attachment" }
        }
    }

    private fun tsTag(): Long = System.currentTimeMillis()

    private fun fail(where: String, e: Throwable): Boolean {
        Log.w(TAG, "$where failed: ${e.javaClass.simpleName}: ${e.message}")
        ScreenTracer.note("STORE $where FAIL ${e.javaClass.simpleName}: ${e.message}")
        return false
    }
}
