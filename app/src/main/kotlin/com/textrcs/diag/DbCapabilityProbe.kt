package com.textrcs.diag

import android.content.ContentValues
import android.content.Context
import android.provider.Telephony.Sms
import org.fossify.messages.extensions.conversationsDB
import org.fossify.messages.extensions.getConversationIds

/**
 * DbCapabilityProbe — decides, EMPIRICALLY (not by guessing), which store can be
 * the single "main" DB for the conversation UI:
 *   - Telephony/SMS (content://sms) can only be WRITTEN by the default SMS app.
 *   - Room (RCS) is fully ours to read/write regardless.
 *
 * It logs whether we are the default SMS app and whether a real
 * insert-then-delete against content://sms actually succeeds, plus a count of
 * each store. Read on the bridge: `curl … | grep DBPROBE`.
 */
object DbCapabilityProbe {
    @Volatile private var done = false

    fun run(context: Context) {
        if (done) return
        done = true
        val c = context.applicationContext
        Thread({
            try {
                val defaultPkg = try { Sms.getDefaultSmsPackage(c) ?: "null" } catch (e: Throwable) { "err:${e.message}" }
                val isUsDefault = defaultPkg == c.packageName
                val smsWrite = testSmsWrite(c)
                val smsThreads = try { c.getConversationIds().size } catch (e: Throwable) { -1 }
                val roomConvos = try { c.conversationsDB.getNonArchived().size } catch (e: Throwable) { -1 }
                ScreenTracer.note(
                    "DBPROBE defaultSmsPkg=$defaultPkg isUsDefault=$isUsDefault " +
                        "smsWriteable=$smsWrite smsThreads=$smsThreads roomConvos=$roomConvos",
                )
            } catch (e: Throwable) {
                ScreenTracer.note("DBPROBE FAIL ${e.javaClass.simpleName}: ${e.message}")
            }
        }, "DBProbe").apply { isDaemon = true }.start()
    }

    /** Real write test: insert a throwaway row, RE-QUERY content://sms for that
     *  exact body (the definitive check — a non-default app's insert can return
     *  a URI like content://sms/0 while never actually creating a row), then
     *  delete whatever was found by id so no probe row leaks either way. */
    private fun testSmsWrite(c: Context): String = try {
        val marker = "DBPROBE_DELETE_ME_${System.nanoTime()}"
        val cv = ContentValues().apply {
            put(Sms.ADDRESS, "+10000000000")
            put(Sms.BODY, marker)
            put(Sms.DATE, System.currentTimeMillis())
            put(Sms.TYPE, Sms.MESSAGE_TYPE_SENT)
            put(Sms.READ, 1)
        }
        val uri = c.contentResolver.insert(Sms.CONTENT_URI, cv)
        val found = c.contentResolver.query(
            Sms.CONTENT_URI, arrayOf(Sms._ID), "${Sms.BODY} = ?", arrayOf(marker), null,
        )?.use { cur ->
            val ids = ArrayList<Long>()
            while (cur.moveToNext()) ids.add(cur.getLong(0))
            ids
        }.orEmpty()
        found.forEach { id -> c.contentResolver.delete(Sms.CONTENT_URI, "${Sms._ID} = ?", arrayOf(id.toString())) }
        if (found.isNotEmpty()) {
            "YES(insertUri=$uri,requeryFoundRows=${found.size},deleted)"
        } else {
            "NO(insertUri=$uri,requeryFoundRows=0-write-did-not-persist)"
        }
    } catch (e: Throwable) {
        "NO(${e.javaClass.simpleName}:${e.message})"
    }
}
