package org.fossify.messages.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.extensions.rescheduleAllScheduledMessages

/**
 * Reschedules alarms after boot/package updates.
 */
class RescheduleAlarmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        ensureBackgroundThread {
            context.rescheduleAllScheduledMessages()
            if (com.textrcs.protocol.SessionStore(context).hasSession()) {
                try { androidx.core.content.ContextCompat.startForegroundService(context, Intent(context, com.textrcs.receive.ReceiveService::class.java)) } catch (_: Exception) {}
            }
            pendingResult.finish()
        }
    }
}
