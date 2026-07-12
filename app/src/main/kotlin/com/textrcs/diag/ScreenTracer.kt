package com.textrcs.diag

import android.app.Application
import android.os.Build
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * ScreenTracer — diagnostic trace sink for the RCS engine glue.
 *
 * Every `note(...)` goes to Logcat (tag `TextRCS`) and a bounded in-memory
 * ring buffer (`snapshot()`). It can ALSO be POSTed fire-and-forget to a
 * collector for off-device debugging — but only when an upload endpoint is
 * configured via the `imelog_endpoint` runtime hook (empty by default, so no
 * collector URL ships in source). The upload queue is bounded (drop when
 * >MAX_QUEUE in flight) and each line is length-capped, so a burst can't OOM.
 *
 * STATUS: compile-target; on-device upload not yet exercised.
 */
object ScreenTracer {
    private const val TAG = "TextRCS"
    private const val MAX_LINES = 400
    // Diagnostics upload endpoint. EMPTY by default (no upload) so no private
    // collector URL is committed; set the "imelog_endpoint" runtime hook to
    // enable uploads for local debugging.
    private val endpoint: String get() = com.textrcs.control.Hooks.overrideString("imelog_endpoint", "")
    private const val MAX_QUEUE = 200
    private val buf = ArrayDeque<String>()
    private val pending = AtomicInteger(0)
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "TextRCS-imelog").apply { isDaemon = true } }
    private val device = "${Build.MANUFACTURER}/${Build.MODEL}/A${Build.VERSION.SDK_INT}"

    @JvmStatic
    fun note(line: String) {
        Log.i(TAG, line)
        synchronized(buf) { buf.addLast(line); while (buf.size > MAX_LINES) buf.removeFirst() }
        upload(line)
    }

    @JvmStatic
    fun noteWithStack(line: String) { Log.i(TAG, line, Throwable("trace")); note(line) }

    @JvmStatic
    fun snapshot(limit: Int = 200): List<String> = synchronized(buf) {
        if (buf.size <= limit) buf.toList() else buf.toList().takeLast(limit)
    }

    @JvmStatic
    fun install(app: Application) {}

    private fun upload(line: String) {
        val ep = endpoint
        if (ep.isEmpty()) return
        if (pending.get() > MAX_QUEUE) return
        pending.incrementAndGet()
        try {
            exec.execute {
                try {
                    val body = (line.take(2000) + "\n").toByteArray(Charsets.UTF_8)
                    val c = URL(ep).openConnection() as HttpURLConnection
                    c.requestMethod = "POST"; c.connectTimeout = 5000; c.readTimeout = 8000; c.doOutput = true
                    c.setRequestProperty("X-Device", device)
                    c.outputStream.use { it.write(body) }
                    c.responseCode
                    c.disconnect()
                } catch (_: Throwable) {} finally { pending.decrementAndGet() }
            }
        } catch (_: Throwable) { pending.decrementAndGet() }
    }
}
