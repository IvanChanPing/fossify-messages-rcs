package com.textrcs.diag

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * RustLogStreamer — pipes the Rust engine's own logcat (tag "textrcs-libgm",
 * Info+) to the imelog bridge via [ScreenTracer]. The Fossify app has no other
 * logcat capture, so without this the engine's `log::info!` send/receive steps
 * (which reveal exactly where `send_text` hangs) never leave the device.
 *
 * Reads only OUR process's logs (the Rust engine runs in-process), so no
 * READ_LOGS permission is needed. Started once from App.onCreate.
 */
object RustLogStreamer {
    @Volatile private var started = false

    fun start() {
        if (started) return
        started = true
        Thread({
            try {
                // Only our engine tag at Info+, silence everything else (*:S)
                // so we don't flood the bridge with unrelated system logcat.
                val proc = ProcessBuilder("logcat", "-v", "brief", "textrcs-libgm:I", "*:S")
                    .redirectErrorStream(true)
                    .start()
                ScreenTracer.note("RUSTLOG streamer started")
                BufferedReader(InputStreamReader(proc.inputStream)).use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.isNotBlank()) ScreenTracer.note("RUSTLOG $line")
                    }
                }
            } catch (t: Throwable) {
                Log.w("RustLogStreamer", "logcat stream failed: ${t.message}")
                ScreenTracer.note("RUSTLOG streamer FAILED ${t.javaClass.simpleName}: ${t.message}")
            }
        }, "TextRCS-RustLog").apply { isDaemon = true }.start()
    }
}
