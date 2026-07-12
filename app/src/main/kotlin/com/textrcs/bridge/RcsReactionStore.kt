package com.textrcs.bridge

import android.content.Context
import org.json.JSONObject

/**
 * RcsReactionStore — per-message reaction state for the Fossify bubbles.
 *
 * Fossify's Room `Message` has no reaction concept, so reactions live here in a
 * lightweight persisted side-store keyed by Fossify's own message row id (the
 * same id [RcsIdMap] bridges to Google's messageID). NO Room schema migration.
 *
 * Two maps, both keyed by our Long message id (stored as String in JSON):
 *   - [render] : reactorKey -> emoji. The authoritative set drawn as pills.
 *       Inbound reaction snapshots REPLACE it (Google sends the full reaction
 *       set on every change — see IncomingMessageHandler.handleReactions).
 *       A locally-sent reaction is overlaid under the "me" key for instant
 *       feedback; the next server snapshot replaces it (so it never
 *       double-counts alongside the server's echo of our own reaction).
 *   - [mine]   : emoji. OUR current reaction, tracked separately so it survives
 *       a snapshot replace and drives the ADD / SWITCH / REMOVE decision.
 *
 * Bounded to [CAP] most-recent messages (LRU).
 */
object RcsReactionStore {
    private const val PREFS = "textrcs_reaction_state"
    private const val KEY = "state"
    private const val CAP = 2000
    private const val ME = "me"

    private val lock = Any()
    private val render = LinkedHashMap<Long, MutableMap<String, String>>()
    private val mine = HashMap<Long, String>()
    @Volatile private var loaded = false
    @Volatile private var appCtx: Context? = null

    /** Apply the authoritative inbound reaction snapshot for a message. */
    fun setSnapshot(context: Context, ourMsgId: Long, reactorToEmoji: Map<String, String>) {
        if (ourMsgId <= 0L) return
        synchronized(lock) {
            ensureLoaded(context)
            if (reactorToEmoji.isEmpty()) render.remove(ourMsgId)
            else render[ourMsgId] = LinkedHashMap(reactorToEmoji)
            evictAndPersist()
        }
    }

    /** Optimistically set/clear OUR reaction (before the server echo lands). */
    fun setMine(context: Context, ourMsgId: Long, emoji: String?) {
        if (ourMsgId <= 0L) return
        synchronized(lock) {
            ensureLoaded(context)
            val row = render.getOrPut(ourMsgId) { LinkedHashMap() }
            if (emoji.isNullOrEmpty()) {
                row.remove(ME); mine.remove(ourMsgId)
                if (row.isEmpty()) render.remove(ourMsgId)
            } else {
                row[ME] = emoji; mine[ourMsgId] = emoji
            }
            evictAndPersist()
        }
    }

    /** Emoji -> count, newest-emoji-first, for drawing the pills. */
    fun pills(context: Context, ourMsgId: Long): List<Pair<String, Int>> = synchronized(lock) {
        ensureLoaded(context)
        val row = render[ourMsgId] ?: return emptyList()
        val counts = LinkedHashMap<String, Int>()
        for (emoji in row.values) counts[emoji] = (counts[emoji] ?: 0) + 1
        counts.map { it.key to it.value }
    }

    /** OUR current reaction on this message (for the ADD/SWITCH/REMOVE decision). */
    fun myEmoji(context: Context, ourMsgId: Long): String? = synchronized(lock) {
        ensureLoaded(context)
        mine[ourMsgId]
    }

    private fun evictAndPersist() {
        while (render.size > CAP) {
            val eldest = render.keys.iterator().next()
            render.remove(eldest); mine.remove(eldest)
        }
        persist()
    }

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        appCtx = context.applicationContext
        try {
            val json = appCtx!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, null) ?: return
            val root = JSONObject(json)
            val r = root.optJSONObject("render")
            if (r != null) for (k in r.keys()) {
                val id = k.toLongOrNull() ?: continue
                val inner = r.optJSONObject(k) ?: continue
                val m = LinkedHashMap<String, String>()
                for (rk in inner.keys()) m[rk] = inner.optString(rk, "")
                if (m.isNotEmpty()) render[id] = m
            }
            val mi = root.optJSONObject("mine")
            if (mi != null) for (k in mi.keys()) {
                val id = k.toLongOrNull() ?: continue
                mi.optString(k, "").takeIf { it.isNotEmpty() }?.let { mine[id] = it }
            }
        } catch (_: Throwable) {
        }
    }

    private fun persist() {
        val ctx = appCtx ?: return
        try {
            val r = JSONObject()
            for ((id, m) in render) {
                val inner = JSONObject()
                for ((rk, e) in m) inner.put(rk, e)
                r.put(id.toString(), inner)
            }
            val mi = JSONObject()
            for ((id, e) in mine) mi.put(id.toString(), e)
            val root = JSONObject().put("render", r).put("mine", mi)
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, root.toString()).apply()
        } catch (_: Throwable) {
        }
    }
}
