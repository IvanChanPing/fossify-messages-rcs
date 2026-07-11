package com.textrcs.spam

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * SpamLog — a persistent, recoverable record of the messages the spam filter
 * blocked, so the user can SEE what was caught and UNDO a false positive
 * (Textra had the same idea via its SpamLogActivity + blocked conversation).
 *
 * On a SPAM/SCAM verdict RcsSpam (a) adds the sender to Fossify's NATIVE block
 * list and (b) appends the message here — the message is NOT stored in the
 * normal conversation and does NOT notify. `SpamLogActivity` renders this list
 * and its "Unblock" action removes the sender from the block list + this log.
 *
 * Backed by SharedPreferences (JSON array), capped at [CAP] newest entries.
 */
object SpamLog {
    private const val PREFS = "textrcs_spam_log"
    private const val KEY = "entries"
    private const val CAP = 500

    data class Entry(
        val sender: String,
        val body: String,
        val timestampMs: Long,
        val level: String,
        val reason: String,
    )

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun add(context: Context, sender: String, body: String, timestampMs: Long, level: String, reason: String) {
        try {
            val arr = JSONArray(prefs(context).getString(KEY, "[]"))
            arr.put(
                JSONObject()
                    .put("s", sender).put("b", body.take(1000))
                    .put("t", timestampMs).put("l", level).put("r", reason)
            )
            val start = maxOf(0, arr.length() - CAP)
            val trimmed = JSONArray()
            for (i in start until arr.length()) trimmed.put(arr.get(i))
            prefs(context).edit().putString(KEY, trimmed.toString()).apply()
        } catch (_: Throwable) {}
    }

    /** Newest first. */
    fun all(context: Context): List<Entry> = try {
        val arr = JSONArray(prefs(context).getString(KEY, "[]"))
        (0 until arr.length()).map { arr.getJSONObject(it) }.map {
            Entry(it.optString("s"), it.optString("b"), it.optLong("t"), it.optString("l"), it.optString("r"))
        }.reversed()
    } catch (_: Throwable) { emptyList() }

    @Synchronized
    fun removeSender(context: Context, sender: String) {
        try {
            val arr = JSONArray(prefs(context).getString(KEY, "[]"))
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.optString("s") != sender) out.put(o)
            }
            prefs(context).edit().putString(KEY, out.toString()).apply()
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun clear(context: Context) { prefs(context).edit().remove(KEY).apply() }
}
