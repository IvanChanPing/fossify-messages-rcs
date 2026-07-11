package com.textrcs.ui

import android.app.Activity
import android.util.Log

/**
 * TypingIndicator — no-op shim for the Fossify RCS integration.
 *
 * WHAT IT IS: `IncomingMessageHandler` calls
 * `com.textrcs.ui.TypingIndicator.onTypingEvent(...)` (by fully-qualified name)
 * when the relay pushes a `TypingEvent`. The original TextRCS version reflected
 * into Textra's ConvoActivity view tree to show a "typing…" toast scoped to the
 * open conversation. That reflection is Textra-specific and does not apply to
 * Fossify, so this stub keeps the exact @JvmStatic API the handler calls and
 * does nothing (logs at debug only). A real Fossify typing indicator (reading
 * the open ThreadActivity's recipients) is an optional later enhancement — it is
 * NOT one of the four required capabilities (SMS/RCS, media, group, reactions).
 *
 * STATUS: compile shim; no runtime behaviour.
 */
object TypingIndicator {

    private const val TAG = "TextRCSTyping"

    @JvmStatic
    fun onConvoFocus(activity: Activity?, hasFocus: Boolean) {}

    @JvmStatic
    fun onTypingEvent(conversationID: String?, userNumber: String?, started: Boolean) {
        Log.d(TAG, "typing event (no-op) started=$started")
    }

    @JvmStatic
    fun onMessageDelivered(senderNumber: String?) {}
}
