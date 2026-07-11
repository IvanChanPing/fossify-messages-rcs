package com.textrcs.bridge

import android.content.Context
import android.provider.Telephony.Sms
import com.textrcs.diag.ScreenTracer
import org.fossify.commons.models.PhoneNumber
import org.fossify.commons.models.SimpleContact
import org.fossify.messages.extensions.conversationsDB
import org.fossify.messages.extensions.getConversations
import org.fossify.messages.extensions.getNameAndPhotoFromPhoneNumber
import org.fossify.messages.extensions.messagesDB
import org.fossify.messages.models.Message

/**
 * SmsRoomSync — the "hidden db syncs INTO the main db" half of the
 * single-main-db architecture. Room is main (see [RcsMergeHelper] header for
 * why); Fossify can READ `content://sms` (READ_SMS) but never WRITE it (not
 * the default SMS app — Google Messages is, companion model). On startup
 * this mirrors every Telephony SMS row into Room (watermarked by the
 * highest `_ID` synced, so re-runs are cheap/incremental) and, for every
 * thread touched, runs [RcsMergeHelper] so a pre-existing synthetic RCS
 * conversation for the same number collapses into the real one. New
 * messages after startup are covered by `SmsReceiver` calling
 * [RcsMergeHelper] + writing into Room directly.
 */
object SmsRoomSync {
    private const val PREFS = "textrcs_sms_sync"
    private const val KEY_LAST_ID = "last_synced_sms_id"

    fun syncAll(context: Context) {
        Thread({
            try {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val lastId = prefs.getLong(KEY_LAST_ID, 0L)
                var maxId = lastId
                var mirrored = 0
                val touchedThreads = HashSet<Long>()

                val projection = arrayOf(
                    Sms._ID, Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.TYPE,
                    Sms.READ, Sms.THREAD_ID, Sms.STATUS, Sms.SUBSCRIPTION_ID,
                )
                context.contentResolver.query(
                    Sms.CONTENT_URI, projection, "${Sms._ID} > ?", arrayOf(lastId.toString()), "${Sms._ID} ASC",
                )?.use { c ->
                    val idIdx = c.getColumnIndexOrThrow(Sms._ID)
                    val addrIdx = c.getColumnIndexOrThrow(Sms.ADDRESS)
                    val bodyIdx = c.getColumnIndexOrThrow(Sms.BODY)
                    val dateIdx = c.getColumnIndexOrThrow(Sms.DATE)
                    val typeIdx = c.getColumnIndexOrThrow(Sms.TYPE)
                    val readIdx = c.getColumnIndexOrThrow(Sms.READ)
                    val threadIdx = c.getColumnIndexOrThrow(Sms.THREAD_ID)
                    val statusIdx = c.getColumnIndexOrThrow(Sms.STATUS)
                    val subIdx = c.getColumnIndexOrThrow(Sms.SUBSCRIPTION_ID)
                    while (c.moveToNext()) {
                        val id = c.getLong(idIdx)
                        val address = c.getString(addrIdx) ?: continue
                        val body = c.getString(bodyIdx) ?: ""
                        val date = c.getLong(dateIdx)
                        val type = c.getInt(typeIdx)
                        val read = c.getInt(readIdx) == 1
                        val threadId = c.getLong(threadIdx)
                        val status = c.getInt(statusIdx)
                        val subId = c.getInt(subIdx)
                        val namePhoto = try { context.getNameAndPhotoFromPhoneNumber(address) } catch (_: Throwable) { null }
                        val participant = SimpleContact(
                            0, 0, namePhoto?.name ?: address, namePhoto?.photoUri ?: "",
                            arrayListOf(PhoneNumber(address, 0, "", address)), ArrayList(), ArrayList(),
                        )
                        val message = Message(
                            id = id, body = body, type = type, status = status,
                            participants = arrayListOf(participant), date = (date / 1000).toInt(),
                            read = read, threadId = threadId, isMMS = false, attachment = null,
                            senderPhoneNumber = address, senderName = namePhoto?.name ?: address,
                            senderPhotoUri = namePhoto?.photoUri ?: "", subscriptionId = subId,
                        )
                        context.messagesDB.insertOrUpdate(message)
                        mirrored++
                        touchedThreads.add(threadId)
                        if (id > maxId) maxId = id
                    }
                }
                if (maxId > lastId) prefs.edit().putLong(KEY_LAST_ID, maxId).apply()

                var merged = 0
                val conversations = try { context.getConversations() } catch (_: Throwable) { ArrayList() }
                conversations.filter { it.threadId in touchedThreads }.forEach { conv ->
                    runCatching { context.conversationsDB.insertOrUpdate(conv) }
                    val phones = conv.phoneNumber.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    if (RcsMergeHelper.mergeSyntheticIntoReal(context, phones, conv.threadId)) merged++
                }
                ScreenTracer.note(
                    "SYNC SmsRoomSync mirrored=$mirrored threads=${touchedThreads.size} merged=$merged lastId=$lastId->$maxId",
                )
            } catch (e: Throwable) {
                ScreenTracer.note("SYNC SmsRoomSync FAIL ${e.javaClass.simpleName}: ${e.message}")
            }
        }, "SmsRoomSync").apply { isDaemon = true }.start()
    }
}
