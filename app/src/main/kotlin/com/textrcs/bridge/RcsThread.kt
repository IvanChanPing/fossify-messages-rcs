package com.textrcs.bridge

import java.util.concurrent.atomic.AtomicLong

/**
 * RcsThread — synthetic thread/message ids for RCS messages stored in Fossify's
 * ROOM db (this app need NOT be the default SMS app, so it cannot write the
 * Telephony provider). Ids live in a high range that real Telephony ids never
 * reach, so [isRcsThread] can flag them — Fossify's Telephony reconcile
 * (getNewConversations) is taught to skip deleting these, and getMessages is
 * taught to merge Room rows for them.
 *
 * [threadId] is keyed by the MEMBER SET (normalized to last-10 digits, sorted)
 * so a 1:1's inbound + outbound thread together, and a group is one thread per
 * unique member set.
 */
object RcsThread {
    /** Above any plausible Telephony thread id. */
    const val BASE = 0x4000_0000_0000L
    private val msgSeq = AtomicLong(System.currentTimeMillis())

    fun isRcsThread(threadId: Long): Boolean = threadId >= BASE

    fun threadId(members: Collection<String>): Long {
        val key = members.map { normalize(it) }.filter { it.isNotEmpty() }.toSortedSet().joinToString(",")
        var h = 1125899906842597L
        for (c in key) h = 31 * h + c.code
        return BASE + (kotlin.math.abs(h) % 0x3FFF_FFFF_FFFFL)
    }

    fun nextMessageId(): Long = BASE + msgSeq.incrementAndGet()

    private fun normalize(n: String): String = n.filter { it.isDigit() }.takeLast(10)
}
