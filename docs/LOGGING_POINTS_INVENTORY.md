# Logging-Points Inventory — every instrumentable point in the RCS path
_generated Sat Jul 11 08:06:32 PM UTC 2026_  — use with the extreme-diagnostics skill (stream to imelog).

## ⛔ A. Rust engine INTERNALS — OPAQUE (the send hang lives here)
- `rustclient_send_text` hangs; the UniFFI binding exposes NO log/trace init and the engine emits nothing to logcat.
- **To see inside the hang we must rebuild libtextrcs_libgm.so with tracing→android_logger** (Rust source in the textrcs project). Until then send internals are unobservable.
- UniFFI methods we CAN boundary-log (entry/args/result/exception/elapsed):
    - client_await_gaia_confirm
    - client_connect
    - client_disconnect
    - client_is_paired
    - client_save_auth_data_json
    - client_start_gaia_pair
    - rustclient_connect
    - rustclient_disconnect
    - rustclient_download_media
    - rustclient_fetch_messages
    - rustclient_is_connected
    - rustclient_list_conversations
    - rustclient_mark_read
    - rustclient_new
    - rustclient_request_full_size_image
    - rustclient_send_text

## B. UniFFI boundary — RustBridge.kt (wrap every rc.* call)
16:import kotlinx.coroutines.runBlocking
82:        override fun onDataEvent(
123:        override fun onPhoneNotResponding() {
128:        override fun onPhoneRespondingAgain() {
133:        override fun onPairEvent(route: Int) {
140:    private fun toRustSession(s: GMessagesSession): RustSession {
160:    fun start(context: Context): Boolean {
186:            runBlocking { rc.connect(Sink(appContext)) }
211:    private fun syncConversations(context: Context) {
214:        scope.launch {
216:                val bytes = rc.listConversations(200L, true)
230:    fun stop() {
233:            runBlocking { rc.disconnect() }
241:    fun isConnected(): Boolean = connected
244:    fun hasSession(context: Context): Boolean = try { com.textrcs.protocol.SessionStore(context.applicationContext).hasSession() } catch (_: Throwable) { false }
255:    fun sendText(context: Context, recipientPhone: String, body: String) {
275:        val watchdog = scope.launch {
284:            runBlocking { rc.sendText(recipientPhone, body) }
295:    fun markRead(conversationId: String, messageId: String) {
297:        scope.launch {
299:                rc.markRead(conversationId, messageId)
311:    fun downloadMedia(context: Context, mediaId: String, decryptionKey: ByteArray): ByteArray {
319:        val bytes = runBlocking { rc.downloadMedia(mediaId, decryptionKey) }

## C. SEND path (Kotlin) — every fn + branch
### com/textrcs/send/SendManager.kt
68:    // getOrCreate await blocks that single thread for up to 60s, starving
107:    fun sendText(
117:            return
120:        // Google Messages already transmitted it — TextraDbBridge.writeOutgoing
133:            return
146:            } catch (t: Throwable) {
152:            } catch (t: Throwable) {
157:        sendExecutor.execute {
163:            } catch (e: Throwable) {
177:    private fun redact(phone: String): String {
181:        return if (phone.length <= tail) phone else "***${phone.takeLast(tail)}"
198:    fun setActiveSession() {
206:        pingExecutor.execute {
210:                    return@execute
222:                // Build the outer RPCMessage manually since sendRpc encrypts.
271:            } catch (e: Throwable) {
287:    fun notifyDittoActivity() {
289:        if (Hooks.shouldSkip("sendmgr_ditto_ping_skip")) return
291:        pingExecutor.execute {
295:                    return@execute
301:                sendRpc(http, session, crypto, UUID.randomUUID().toString(),
303:            } catch (e: Throwable) {
309:    private fun fireSentIntents(sentIntents: List<PendingIntent>, ok: Boolean) {
316:            } catch (e: PendingIntent.CanceledException) {
319:            } catch (e: Throwable) {
330:     * The hand-written Kotlin two-step send (getOrCreateConversation +
331:     * sendRpc, below — kept for reference / A/B fallback only) carried an
347:    private fun sendTextBlocking(recipientPhone: String, body: String) {
351:            return
364:    private fun sendTextBlockingKotlinLegacy(recipientPhone: String, body: String) {
369:            throw IllegalStateException("not paired")
376:        ScreenTracer.note("SEND sendTextBlocking sessionId=${sessionId.take(8)} step=getOrCreateConv")
379:        val (conversationID, outgoingID) = getOrCreateConversation(http, session, crypto, sessionId, recipientPhone)
409:        ScreenTracer.note("SEND sendTextBlocking step=sendRpc tmpId=${tmpId.take(12)}")
410:        sendRpc(http, session, crypto, sessionId, ActionType.SEND_MESSAGE, sendReq.toByteArray())
### com/textrcs/bridge/RcsSend.kt
14: * TextraDbBridge.writeOutgoing renders the sent bubble). Returns false to fall
26:    fun trySend(context: Context, addresses: Collection<String>, text: String, hasAttachments: Boolean): Boolean {
27:        if (hasAttachments || addresses.size != 1 || text.isBlank()) return false
28:        if (!SessionStore(context.applicationContext).hasSession()) return false
29:        return try {
35:        } catch (e: Throwable) {
### com/textrcs/bridge/TextraDbBridge.kt
14:import org.fossify.messages.extensions.insertOrUpdateConversation
36: * `IncomingMessageHandler` (RCS receive) + `SendManager`/writeOutgoing call the
38: * FIRST in writeIncoming (block-list + log, no store/notify).
50:    fun writeIncoming(senderPhone: String, body: String, timestampMs: Long): Boolean {
51:        val ctx = AppRef.context ?: return false
52:        if (RcsSpam.isSpam(ctx, body, senderPhone)) { ScreenTracer.note("RCV writeIncoming BLOCKED as spam sender.tail=${senderPhone.takeLast(4)}"); return false }
53:        return try {
55:            ScreenTracer.note("RCV writeIncoming sender.tail=${senderPhone.takeLast(4)} id=$id len=${body.length}")
57:        } catch (e: Throwable) { fail("writeIncoming", e) }
60:    fun writeIncomingGroup(senderPhone: String, memberPhones: List<String>, text: String, timestampMs: Long): Boolean {
61:        AppRef.context ?: return false
62:        if (memberPhones.size < 2 || text.isEmpty()) return false
63:        return try {
66:            ScreenTracer.note("RCV-GROUP writeIncomingGroup members=${memberPhones.size} id=$id")
68:        } catch (e: Throwable) { fail("writeIncomingGroup", e) }
71:    fun writeOutgoing(recipientPhones: List<String>, body: String, timestampMs: Long): Boolean {
72:        val ctx = AppRef.context ?: return false
73:        if (recipientPhones.isEmpty()) return false
74:        return try {
76:            ScreenTracer.note("SEND writeOutgoing to.n=${recipientPhones.size} id=$id")
78:        } catch (e: Throwable) { fail("writeOutgoing", e) }
81:    fun writeSystemMessage(context: Context, memberPhones: List<String>, text: String, timestampMs: Long): Boolean {
83:        if (memberPhones.isEmpty() || text.isEmpty()) return false
84:        return try {
88:                return false
92:        } catch (e: Throwable) { fail("writeSystemMessage", e) }
95:    fun writeIncomingMms(context: Context, senderPhone: String, text: String?, mediaBytes: ByteArray, mediaMime: String, timestampMs: Long): Boolean {
97:        return try {
100:            ScreenTracer.note("RCV-MMS writeIncomingMms sender.tail=${senderPhone.takeLast(4)} media=${mediaBytes.size}b path=${path != null} id=$id")
102:        } catch (e: Throwable) { fail("writeIncomingMms", e) }
105:    fun writeIncomingGroupMms(context: Context, senderPhone: String, toAddresses: List<String>, text: String?, mediaBytes: ByteArray?, mediaMime: String?, timestampMs: Long): Boolean {
107:        return try {
111:            ScreenTracer.note("RCV-GROUP-MMS writeIncomingGroupMms members=${members.size} media=${mediaBytes?.size ?: -1} id=$id")
113:        } catch (e: Throwable) { fail("writeIncomingGroupMms", e) }
117:    private fun Context.store(

## D. RECEIVE path — Sink + handler + DB writes (the 'no bubble' path)
### com/textrcs/receive/IncomingMessageHandler.kt
21: * contact thread. The real E.164 phone is resolved, in order, from:
23: *   2. a [participantPhone] cache built from `ConversationEvent`s,
34:    /** libgm participantID -> resolved E.164/dialable phone. */
42:    private val convInfo = HashMap<String, ConvInfo>()
45:     * An own-send held because its conversation's participant set was not
46:     * yet known (the `MessageEvent` raced ahead of the `ConversationEvent`).
61:    /** App context — captured on the first [onUpdateEvents] for persistence. */
63:    /** True once the persisted [convInfo] has been loaded from disk. */
68:     * Load the persisted [convInfo]. The in-memory cache is otherwise empty
70:     * re-sends its `ConversationEvent` could never resolve its recipients —
74:    private fun loadPersistedConvInfo(ctx: Context) {
88:                if (phones.isNotEmpty()) convInfo[convID] = ConvInfo(isGroup, phones)
90:            Log.i(TAG, "loaded ${convInfo.size} persisted conversation(s)")
97:    private fun persistConvEntry(convID: String, info: ConvInfo) {
122:     * RPC result, via [com.textrcs.bridge.RustBridge]). Populates `convInfo`
124:     * server-pushed `ConversationEvent`. `@Synchronized` — serialised against
125:     * [onUpdateEvents] since both mutate the shared caches.
128:    fun cacheConversations(
134:        Log.i(TAG, "cacheConversations — caching ${convs.size} conversation(s)")
139:    fun onUpdateEvents(context: Context, events: UpdateEvents) {
145:            ScreenTracer.note("RCV onUpdateEvents DROPPED by hook incoming_drop_all")
149:            "RCV onUpdateEvents msg=${events.hasMessageEvent()} " +
150:                "conv=${events.hasConversationEvent()} typing=${events.hasTypingEvent()}"
154:        if (events.hasConversationEvent()) {
155:            for (conv in events.conversationEvent.dataList) {
179:    private fun cacheConversation(conv: com.textrcs.gmproto.conversations.Conversation) {
218:        convInfo[conv.conversationID] = info
220:        Log.i(TAG, "  convInfo[${conv.conversationID}] isGroup=$isGroup members=${nonMePhones.size}")
225:     * Warm [convInfo] from a delivered INCOMING message when no
226:     * `ConversationEvent` has been seen for that conversation yet. Records a
### com/textrcs/receive/ReceiveService.kt
76:    /** Exercise [com.textrcs.bridge.TextraDbBridge.writeIncomingGroupMms]. */
77:    private fun runGroupMmsSelfTest() {
78:        Log.i(TAG, "SELFTEST groupmms — invoking writeIncomingGroupMms")
81:            val ok = com.textrcs.bridge.TextraDbBridge.writeIncomingGroupMms(
110:    private fun buildOngoingNotification(): Notification {
136:    private fun hasSession(): Boolean = SessionStore(this).hasSession()

## E. Connection lifecycle — ConnectionManager + notif listener
27: * It is driven by "holds" (a refcount of reasons to stay connected):
32: *                   before we disconnect — otherwise the next wake re-delivers
42: * When the hold set becomes empty, a disconnect is scheduled after a short
44: * wakelock is released. Connection bring-up/tear-down always runs on a single
53: *   - [acquire]/[releaseAfter] — SendManager (send) + IncomingMessageHandler
61: * shows exactly when it connects, receives, acks, and disconnects.
79:    /** Debounce between "holds went empty" and the actual disconnect. */
90:    /** Timer / control thread: holds, epochs, settle/ack/disconnect timers.
91:     *  Must stay responsive — so it NEVER runs the blocking connect/disconnect. */
98:     *  runBlocking connect/disconnect, bounded by the Rust client's 30s RPC
100:     *  (releases, disconnect, retries) — the standard "don't block the control
106:    /** Active holds (reasons to stay connected). Thread-safe. */
107:    private val holds = ConcurrentHashMap.newKeySet<String>()
110:     * Per-tag epoch, bumped on every [acquire]. A delayed [releaseAfter]
112:     * hasn't been re-acquired since — so e.g. a pending "fg" release from
113:     * backgrounding cannot disconnect after the user reopens the app (which
114:     * re-acquired "fg"), and a repeat "wake" cannot be dropped by a stale
115:     * earlier release. Without this the connection could drop mid-foreground
121:     *  reset to 0 on a successful connect and on every external [acquire]. */
128:    /** Pending scheduled disconnect, cancelled if a hold re-appears. */
129:    @Volatile private var disconnectFuture: ScheduledFuture<*>? = null
134:    private fun ctx(context: Context): Context {
143:    fun installForegroundTracking(app: Application) {
150:                    ScreenTracer.note("CONN fg-enter")
151:                    acquire(app, "fg")
157:                    ScreenTracer.note("CONN fg-exit")
158:                    releaseAfter("fg", FG_RELEASE_MS)
171:     * pull the backlog, and arm the settle/ack-window release. Idempotent —
174:    fun triggerWake(context: Context) {
186:            acquire(c, "wake")

## F. Fossify integration points (display / thread / list)
186:import org.fossify.messages.messaging.sendMessageCompat
244:        refreshMenuItems()
294:                    setupThreadTitle()
352:    private fun refreshMenuItems() {
463:                setupThreadTitle()
471:    private fun setupThread(callback: () -> Unit) {
560:                setupThreadTitle()
589:    private fun setupAdapter() {
593:            refreshMenuItems()
804:                    setupThread {
1007:    private fun setupThreadTitle() {
1266:                    setupThreadTitle()
1526:    private fun sendMessage() {
1589:    private fun sendNormalMessage(text: String, subscriptionId: Int) {
1595:            if (!com.textrcs.bridge.RcsSend.trySend(this, addresses, text, attachments.isNotEmpty())) {
86:fun Context.getMessagesDB() = MessagesDatabase.getInstance(this)
114:fun Context.getMessages(
361:fun Context.getConversations(
407:                snippet = getThreadSnippet(id)
424:            val phoneNumbers = getThreadPhoneNumbers(recipientIds)
583:fun Context.getThreadSnippet(threadId: Long): String {
691:fun Context.getThreadPhoneNumbers(recipientIds: List<Int>): ArrayList<String> {

## G. Coverage — logged vs total
- ScreenTracer.note calls in com/textrcs: 129
- PairingTrace.log calls in com/textrcs:  42
- total fun in com/textrcs:               257
- total catch/return/throw branches:      346
