package com.textrcs.spam

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.fossify.commons.extensions.deleteBlockedNumber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SpamLogActivity — "Blocked spam messages" screen.
 *
 * Lists the messages the spam filter caught (from [SpamLog], newest first):
 * sender, verdict level, body, time, reason. Each row has an **Unblock**
 * button that removes the sender from Fossify's native block list
 * (`deleteBlockedNumber`) and from the spam log, so future messages from them
 * deliver normally — this is the recover-a-false-positive path. A top
 * **Clear spam log** button empties the log (does not unblock).
 *
 * Reached from Settings → "Blocked spam messages". Plain programmatic UI (no
 * binding) — a utility screen, kept simple. STATUS: compile-target;
 * on-device UNVERIFIED.
 */
class SpamLogActivity : Activity() {

    private lateinit var col: LinearLayout
    private val dp get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this)
        col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * dp).toInt(); setPadding(p, p, p, p)
        }
        scroll.addView(col, LinearLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(scroll)
        render()
    }

    private fun render() {
        col.removeAllViews()
        addTitle("Blocked spam messages")
        val clear = Button(this).apply {
            text = "Clear spam log"
            setOnClickListener { SpamLog.clear(this@SpamLogActivity); render() }
        }
        col.addView(clear)

        val entries = SpamLog.all(this)
        if (entries.isEmpty()) {
            col.addView(TextView(this).apply {
                text = "No blocked spam messages."
                val p = (12 * dp).toInt(); setPadding(0, p, 0, 0)
            })
            return
        }
        val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
        for (e in entries) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val p = (10 * dp).toInt(); setPadding(0, p, 0, p)
            }
            row.addView(TextView(this).apply {
                text = "${e.sender}   •   ${e.level}\n${e.body}\n${fmt.format(Date(e.timestampMs))}   —   ${e.reason}"
            })
            row.addView(Button(this).apply {
                text = "Unblock ${e.sender}"
                setOnClickListener {
                    try { applicationContext.deleteBlockedNumber(e.sender) } catch (_: Throwable) {}
                    SpamLog.removeSender(this@SpamLogActivity, e.sender)
                    render()
                }
            })
            col.addView(row)
        }
    }

    private fun addTitle(t: String) {
        col.addView(TextView(this).apply {
            text = t; textSize = 20f; gravity = Gravity.START
            val p = (8 * dp).toInt(); setPadding(0, 0, 0, p)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
}
