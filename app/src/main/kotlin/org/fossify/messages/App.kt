package org.fossify.messages

import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import org.fossify.commons.FossifyApp
import org.fossify.commons.extensions.hasPermission
import org.fossify.commons.helpers.PERMISSION_READ_CONTACTS
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.extensions.rescheduleAllScheduledMessages
import org.fossify.messages.helpers.MessagingCache

class App : FossifyApp() {
    override val isAppLockFeatureAvailable = true

    override fun onCreate() {
        super.onCreate()
        com.textrcs.bridge.AppRef.init(this)
        com.textrcs.bridge.RcsSpam.init(this)
        com.textrcs.diag.RustLogStreamer.start()
        com.textrcs.diag.DbCapabilityProbe.run(this)
        com.textrcs.wake.ConnectionManager.installForegroundTracking(this)
        // RECEIVE MODEL — ALWAYS-ON foreground long-poll (the model the working
        // textrcs standalone used). The on-demand connect/disconnect model that
        // replaced it BROKE receiving: SetActiveSession re-ran on every
        // wake-reconnect and 404'd ("Requested entity was not found") because
        // the session was constantly torn down, so Google never bound the
        // long-poll as the live receiver → no incoming messages, no
        // notifications. We keep ONE persistent connection instead:
        //   - ReceiveService (foreground + ongoing notification) keeps the
        //     process alive and holds the long-poll open across backgrounding;
        //   - a permanent "receive" hold means ConnectionManager never fires
        //     its idle disconnect (which would call RustBridge.stop() and kill
        //     the connection ReceiveService is maintaining).
        // Tradeoff (why it was retired): a persistent notification + steady
        // battery use. That is the cost of reliable receive.
        if (com.textrcs.protocol.SessionStore(this).hasSession()) {
            com.textrcs.wake.ConnectionManager.acquire(this, "receive-always-on")
            try {
                androidx.core.content.ContextCompat.startForegroundService(
                    this,
                    android.content.Intent(this, com.textrcs.receive.ReceiveService::class.java),
                )
            } catch (e: Throwable) {
                android.util.Log.w("TextRCSApp", "ReceiveService start failed: ${e.message}")
            }
        }
        if (hasPermission(org.fossify.commons.helpers.PERMISSION_READ_SMS)) {
            com.textrcs.bridge.SmsRoomSync.syncAll(this)
        }
        if (hasPermission(PERMISSION_READ_CONTACTS)) {
            listOf(
                ContactsContract.Contacts.CONTENT_URI,
                ContactsContract.Data.CONTENT_URI,
                ContactsContract.DisplayPhoto.CONTENT_URI
            ).forEach {
                try {
                    contentResolver.registerContentObserver(it, true, contactsObserver)
                } catch (_: Exception) {
                }
            }
        }

        ensureBackgroundThread {
            rescheduleAllScheduledMessages()
        }
    }

    private val contactsObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            MessagingCache.namePhoto.evictAll()
            MessagingCache.participantsCache.evictAll()
        }
    }
}
