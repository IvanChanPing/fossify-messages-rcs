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
 * Every `note(...)` goes to Logcat (tag `TextRCS`), a bounded in-memory ring
 * buffer (`snapshot()`), AND is POSTed fire-and-forget to the box-readable
 * imelog collector at `/imelog/fossify-rcs` (header `X-Device`), so the
 * developer can read pairing/receive/send/spam traces off-device with
 * `curl -s https://204-168-163-118.sslip.io/imelog/` — the user is never the
 * courier. Upload queue is bounded (drop when >MAX_QUEUE in flight) and each
 * line is length-capped, so a burst can't OOM the app.
 *
 * STATUS: compile-target; on-device upload not yet exercised.
 */
object ScreenTracer {
    private const val TAG = "TextRCS"
    private const val MAX_LINES = 400
    private const val ENDPOINT = "https://204-168-163-118.sslip.io/imelog/fossify-rcs"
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
        if (pending.get() > MAX_QUEUE) return
        pending.incrementAndGet()
        try {
            exec.execute {
                try {
                    val body = (line.take(2000) + "\n").toByteArray(Charsets.UTF_8)
                    val c = URL(ENDPOINT).openConnection() as HttpURLConnection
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
