package com.textrcs.bridge

import android.content.Context
import org.json.JSONObject

/**
 * RcsIdMap — the translator between Google Messages' engine IDs and Fossify's
 * own row IDs.
 *
 * WHY THIS EXISTS
 * ---------------
 * The Rust engine speaks in Google's opaque string `messageID`s. Fossify's Room
 * DB stores every message under its OWN synthetic `Message.id` (a Long from
 * [RcsThread.nextMessageId]). Nothing linked the two, so given a bubble the user
 * tapped we had no way to name the Google message it stands for — which blocks
 * anything that must target a specific server-side message: **reactions /
 * tapbacks**, read receipts on a single message, deletes, edits.
 *
 * This is a lightweight, self-contained side-store (NO Room schema migration):
 * a bounded, persisted, bidirectional map
 *     Fossify Message.id (Long)  <->  Google messageID (String).
 * Populated as messages are written; queried when we need to cross the boundary.
 *
 * Bounded to [CAP] most-recent entries (LRU) — reactions target recent messages,
 * and an unbounded map would grow without limit. Persisted as one JSON blob in
 * SharedPreferences so it survives the process restarts the on-demand wake model
 * causes.
 */
object RcsIdMap {
    private const val PREFS = "textrcs_idmap"
    private const val KEY = "map"
    private const val CAP = 2000

    private val lock = Any()
    /** Insertion-ordered so the eldest entry is the LRU eviction target. */
    private val ourToGoogle = LinkedHashMap<Long, String>()
    private val googleToOur = HashMap<String, Long>()
    @Volatile private var loaded = false
    @Volatile private var appCtx: Context? = null

    /** Record the link between a stored Fossify row and its Google messageID. */
    fun record(context: Context, ourMsgId: Long, googleMsgId: String) {
        if (googleMsgId.isBlank() || ourMsgId <= 0L) return
        synchronized(lock) {
            ensureLoaded(context)
            // Re-insert at the tail so it counts as most-recently-used.
            ourToGoogle.remove(ourMsgId)?.let { googleToOur.remove(it) }
            ourToGoogle[ourMsgId] = googleMsgId
            googleToOur[googleMsgId] = ourMsgId
            while (ourToGoogle.size > CAP) {
                val eldest = ourToGoogle.keys.iterator().next()
                ourToGoogle.remove(eldest)?.let { googleToOur.remove(it) }
            }
            persist()
        }
    }

    /** Google messageID for a Fossify row (e.g. to react to that message), or null. */
    fun googleIdFor(context: Context, ourMsgId: Long): String? = synchronized(lock) {
        ensureLoaded(context)
        ourToGoogle[ourMsgId]
    }

    /** Fossify row id for a Google messageID (e.g. to attach an inbound reaction), or null. */
    fun ourIdForGoogle(context: Context, googleMsgId: String): Long? = synchronized(lock) {
        ensureLoaded(context)
        googleToOur[googleMsgId]
    }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        appCtx = context.applicationContext
        try {
            val json = appCtx!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, null) ?: return
            val obj = JSONObject(json)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val ourId = k.toLongOrNull() ?: continue
                val g = obj.optString(k, "")
                if (g.isNotEmpty()) {
                    ourToGoogle[ourId] = g
                    googleToOur[g] = ourId
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun persist() {
        val ctx = appCtx ?: return
        try {
            val obj = JSONObject()
            for ((k, v) in ourToGoogle) obj.put(k.toString(), v)
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, obj.toString()).apply()
        } catch (_: Throwable) {
        }
    }
}
