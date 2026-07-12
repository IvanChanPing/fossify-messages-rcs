package com.textrcs.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import com.textrcs.bridge.RcsIdMap
import com.textrcs.bridge.RcsReactionStore
import com.textrcs.diag.ScreenTracer
import com.textrcs.send.SendManager
import org.fossify.messages.helpers.refreshMessages

/**
 * Reactions — the bubble reaction UI, mirroring Signal's pattern: a row of
 * reaction "pills" under the bubble ([renderPills]) and a long-press quick-emoji
 * picker ([onBubbleLongPressed]). Sends via [SendManager.sendReaction]; the
 * target Google messageID is resolved from our row id through [RcsIdMap].
 */
object Reactions {
    private val QUICK = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")
    // SendReactionRequest.Action: ADD=1, REMOVE=2, SWITCH=3.
    private const val ADD = 1
    private const val REMOVE = 2
    private const val SWITCH = 3

    /** Draw the reaction pills for [messageId] into [row] (hidden if none). */
    fun renderPills(row: LinearLayout, messageId: Long) {
        val ctx = row.context
        val pills = RcsReactionStore.pills(ctx, messageId)
        row.removeAllViews()
        if (pills.isEmpty()) {
            row.visibility = View.GONE
            return
        }
        row.visibility = View.VISIBLE
        val d = ctx.resources.displayMetrics.density
        for ((emoji, count) in pills) row.addView(makePill(ctx, emoji, count, d))
    }

    private fun makePill(ctx: Context, emoji: String, count: Int, d: Float): TextView =
        TextView(ctx).apply {
            text = if (count > 1) "$emoji $count" else emoji
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            val padH = (7 * d).toInt()
            val padV = (3 * d).toInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                cornerRadius = 13 * d
                setColor(0x33888888)
                setStroke((1 * d).toInt(), 0x55888888)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = (3 * d).toInt() }
        }

    /**
     * Long-press: show the quick-emoji picker above [anchor]. [onMore] is
     * invoked if the user picks the "⋮" item — kept so the existing
     * select / copy / delete action mode is still reachable.
     */
    fun onBubbleLongPressed(anchor: View, messageId: Long, onMore: () -> Unit) {
        val ctx = anchor.context
        val d = ctx.resources.displayMetrics.density
        val rowPad = (6 * d).toInt()
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(rowPad, rowPad, rowPad, rowPad)
            background = GradientDrawable().apply {
                cornerRadius = 24 * d
                setColor(0xF0303030.toInt())
            }
        }
        val popup = PopupWindow(
            row,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            isOutsideTouchable = true
            elevation = 12 * d
        }
        fun item(label: String, onClick: () -> Unit) {
            row.addView(TextView(ctx).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTextColor(Color.WHITE)
                val p = (6 * d).toInt()
                setPadding(p, p, p, p)
                setOnClickListener { onClick(); popup.dismiss() }
            })
        }
        for (e in QUICK) item(e) { react(ctx, messageId, e) }
        item("⋮") { onMore() }
        row.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val yOff = -(anchor.height + row.measuredHeight + (8 * d).toInt())
        popup.showAsDropDown(anchor, 0, yOff)
    }

    private fun react(context: Context, messageId: Long, picked: String) {
        val ctx = context.applicationContext
        val googleId = RcsIdMap.googleIdFor(ctx, messageId)
        if (googleId == null) {
            Toast.makeText(context, "Can't react to this message yet", Toast.LENGTH_SHORT).show()
            ScreenTracer.note("REACT no googleId for msg=$messageId")
            return
        }
        val current = RcsReactionStore.myEmoji(ctx, messageId)
        val action = when {
            current == picked -> REMOVE // tapping the same emoji again un-reacts
            current != null -> SWITCH   // already reacted with a different emoji
            else -> ADD
        }
        SendManager.get(ctx).sendReaction(googleId, picked, action)
        RcsReactionStore.setMine(ctx, messageId, if (action == REMOVE) null else picked)
        refreshMessages()
    }
}
