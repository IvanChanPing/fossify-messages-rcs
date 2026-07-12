# Fossify Messages — Google Messages RCS engine integration (journal)

## 2026-07-11 — Single-main-db fix for the "same contact shows as two conversations" bug
**DECISION: Room is the main db** (Telephony/SMS syncs INTO it, then is hidden from the UI).
Evidence: (1) journal's own 2026-07-11 GATE-REMOVED note already established the companion
model — Google Messages holds default-SMS permanently, Fossify never will; (2) `insertNewSMS`
(`extensions/Context.kt:860-865`) returns `newUri?.lastPathSegment?.toLong() ?: 0L` — the prior
DBPROBE run showed `uri=content://sms/0,deleted=0`, i.e. Android handed back a fake id-0 URI and
the row was never really there; (3) `SmsReceiver` was ALREADY using that 0 as the Room message
`id` on every incoming SMS — since Room `insertOrUpdate` is `REPLACE`, every new SMS was silently
OVERWRITING the same id-0 row. Fixed as part of this change. Read-only Telephony calls
(`getThreadId`→`Threads.getOrCreateThreadId`, `getConversations`, `getMessages`'s Sms query) all
keep working fine without default-SMS — only `content://sms` INSERTS are gated. Improved
`DbCapabilityProbe.testSmsWrite` (`diag/DbCapabilityProbe.kt`) to insert then RE-QUERY
`content://sms` by the exact body marker (the previous version only checked `delete()`'s return
count, which can't distinguish "never inserted" from "inserted then immediately not found") —
next device run's `DBPROBE` line will read `NO(insertUri=...,requeryFoundRows=0-write-did-not-persist)`
if confirmed, or `YES(...)` if Fossify is ever made the default SMS app later.

**Root cause of the duplicate-conversation bug** (already partially fixed 2026-07-10 by
`TextraDbBridge.resolveThreadId` trying `getThreadId` first): when an RCS message for a contact
arrived BEFORE any Telephony thread existed for them, it landed in a synthetic
`RcsThread.threadId(members)` id. If a real Telephony thread for that same number appeared later
(new SMS, or the contact already had SMS history under a different id), `MainActivity.
getNewConversations` only ever compared by raw `threadId` equality (line ~306) — it had no way to
recognize "this Telephony thread and that synthetic Room thread are the same human" — so both
stayed as permanent separate conversations.

**Fix (new files + 4 call sites):**
- `com/textrcs/bridge/RcsMergeHelper.kt` — `mergeSyntheticIntoReal(context, phoneNumbers,
  realThreadId)`: recomputes the synthetic id `RcsThread.threadId(phoneNumbers)` would have used,
  and if a Room conversation exists there, moves all its messages to `realThreadId`
  (`messagesDB.insertOrUpdate(m.copy(threadId=...))`, same pattern MainActivity already used for
  scheduled-message thread migration) and deletes the synthetic conversation row.
- `com/textrcs/bridge/SmsRoomSync.kt` — `syncAll(context)`: on startup, mirrors every
  `content://sms` row (watermarked by highest `_ID` synced, in `SharedPreferences
  "textrcs_sms_sync"`) into Room, then runs the merge helper for every touched thread's phone
  number(s). Runs off a daemon thread; guarded by READ_SMS.
- Hooked into: `App.onCreate` (if READ_SMS already granted), `MainActivity.askPermissions` (right
  after READ_SMS is granted, for first run), `MainActivity.getNewConversations`'s reconcile loop
  (merge before the "is this thread new" check — this is the "on startup" sync per the ordered
  spec, since `loadMessages()`/`getNewConversations` run every time MainActivity opens), and
  `SmsReceiver.handleMessageSync` (merge before writing each new incoming SMS — the "on each new
  message" sync).
- `getMessages` (`extensions/Context.kt:114`) was left AS-IS — it already merges Telephony rows +
  Room rows per-thread, de-duped by id (verified working in the MERGE log line for thread 3304:
  `telephonyRows=60 roomRows=51 roomAdded=1`), and once conversations are merged onto one threadId
  by RcsMergeHelper, that per-thread view is automatically complete/correct.

**Existing synthetic threads**: `SmsRoomSync.syncAll`'s startup sweep IS the migration path for
them — it walks every real Telephony thread and merges any synthetic duplicate it finds for the
same phone number(s), so old duplicates collapse the first time the fixed APK runs with READ_SMS
granted (no separate one-off migration script needed).

Build: `:app:assembleFossDebug` BUILD SUCCESSFUL. APK `fossify-messages-foss-debug.apk`
(md5 `a45c73b77d326db9c3a5a30f06073a00`) served at
https://204-168-163-118.sslip.io/trackers/static/fossify-messages-foss-debug.apk
**On-device UNVERIFIED** — no device here to drive; user must install and reproduce, then I read
`SYNC SmsRoomSync ...`, `MERGE synthetic=... → real=...`, and the improved `DBPROBE ...` lines from
`curl -s https://204-168-163-118.sslip.io/imelog/`.

## CURRENT STATE / NEXT STEP
**Goal:** Drop the TextRCS Rust engine (`textrcs_libgm`, a mautrix-gmessages
Google-Messages-for-web RCS relay client) into **Fossify Messages** (genuine
Kotlin source, `github.com/FossifyOrg/Messages`, cloned at
`/root/agent-work/projects/fossify-messages`), fully wire it (send/receive),
ADD a Google login/pairing page (Fossify has none), and ADD the on-device
spam block into Fossify's receive filter. Contrast: the *other* session is
smali-injecting the same engine into the closed Google Messages APK — we do
the clean SOURCE-CODE integration instead, per the TextRCS Integration Kit.

**DONE (this session, 2026-07-10):**
- M0 kit doc: appended `SECTION 3.8` (login-page-required instruction) to
  `…/TextRCS Integration Kit/Instructions for the AI.md`. VERIFIED present.
- M1 engine drop-in (VERIFIED):
  - 4 ABI `libtextrcs_libgm.so` → `app/src/main/jniLibs/<abi>/` (arm64-v8a
    confirmed ELF aarch64).
  - UniFFI binding → `app/src/main/kotlin/uniffi/textrcs_libgm/textrcs_libgm.kt`
    (`package uniffi.textrcs_libgm`, `class RustClient` present).
  - gradle deps added to `app/build.gradle.kts` (JNA 5.13.0@aar +
    kotlinx-coroutines core/android 1.7.3).

**NEXT STEP (on-device, user):** caps 1–3 (1:1 text send/recv, group recv,
picture-caption recv) + SPAM block + Google pairing are all BUILT; APK
`fossify-messages-foss-debug.apk` served at
https://204-168-163-118.sslip.io/trackers/static/fossify-messages-foss-debug.apk
Run the ordered test in `docs/ONDEVICE_TEST.md`. COMPANION MODEL: Google
Messages stays the phone's DEFAULT SMS app; Fossify pairs to it (Settings →
Connect Google Messages, TWO taps). I read results MYSELF via imelog:
`curl -s https://204-168-163-118.sslip.io/imelog/` (ScreenTracer POSTs
RUST/RCV/SEND/SPAM/pairing traces to /imelog/fossify-rcs). Status: full app
`assembleFossDebug` BUILD SUCCESSFUL; on-device pair/send/receive UNVERIFIED
(no paired device here). REMAINING CODE: group-SEND over RCS (SendManager is
1:1), media-MMS proper Telephony-MMS-provider store (M-MMS, currently
caption+file), reactions (cap 4, deferred).

**2026-07-11 GATE REMOVED + STORAGE RISK:** MainActivity.loadMessages() no
longer requires/forces default-SMS role (removed the ROLE_SMS request +
finish()-on-decline auto-close; now just askPermissions()). **BUT** only the
DEFAULT SMS app may WRITE `content://sms`. TextraDbBridge.storeText uses
`insertNewSMS` (Telephony write) and returns 0 on failure → writeIncoming
returns false → in companion mode (not default) RCS receive likely WON'T
persist. DECISION NEEDED (companion vs default): if companion (GM default),
switch storeText to ROOM-ONLY (messagesDB with a synthetic id + a real
`getThreadId` that works read-only, or a self-managed thread map) so receive
works without default. NEXT likely = Room-only storage fallback.

VERIFIED GOTCHA (2026-07-10): Kotlin block comments NEST — a literal `/*` inside
a KDoc (e.g. writing `control/*`) opens an unclosed nested comment and breaks the
file. Don't put `/*` in comments.

**Repo real path:** `/mnt/HC_Volume_105518598/agent-work/projects/fossify-messages`
(`/root/agent-work/projects/fossify-messages` is a symlink to it).

## MILESTONES
- [x] M0  Kit: add login-page instruction (Instructions for the AI.md §3.8)
- [x] M1  Engine drop-in: .so + binding + gradle deps  (compile pending)
- [x] M1v Build green — `:app:compileFossDebugKotlin` BUILD SUCCESSFUL (EXIT 0) 2026-07-10
- [x] M2  Glue copied (protocol/**, gmproto/**, RustBridge, receive/*, SendManager,
          PairingActivity, PairingTrace, LogUploader) + stubs (Hooks, ScreenTracer,
          TypingIndicator) + Fossify STORE ADAPTER `TextraDbBridge` + `AppRef` —
          `:app:compileFossDebugKotlin` BUILD SUCCESSFUL 2026-07-10. Caps 1–3 text
          paths implemented; media-MMS = caption+file (proper MMS store = M-MMS TODO);
          reactions deferred (cap 4, user chose later).
- [x] M3  Login/pairing DONE (compiles): `res/layout/activity_textrcs_pairing.xml`
          (ids textrcs_intro_panel/intro_status/connect_button/webview/emoji_panel/
          emoji_view/result_panel/result_text), manifest perms
          (INTERNET/FOREGROUND_SERVICE/_DATA_SYNC) + PairingActivity + ReceiveService
          (foregroundServiceType=dataSync), App.onCreate → AppRef.init + startForeground
          ReceiveService if SessionStore.hasSession(), Settings row
          "Connect Google Messages" (settings_connect_google_messages_holder) →
          launches PairingActivity. All `:app:compileFossDebugKotlin` green.
- [x] M3.5 ReceiveService in manifest + App start-if-paired — DONE (in M3).
- [x] M4  SEND wired (compiles): `com/textrcs/bridge/RcsSend.trySend(ctx,addresses,
          text,hasAttachments)` → `SendManager.get(ctx).sendText(phone,text)` when
          single-recipient + text-only + paired; else returns false. Hooked into
          `ThreadActivity.sendNormalMessage` (line ~1595, wraps sendMessageCompat).
          SendManager is a singleton CLASS (private ctor) → `SendManager.get(context)`.
          1:1 text only; group-send + media-send fall through to SMS/MMS (RCS
          group/media send = TODO).
- [x] M7  WAKE-ON-NOTIFICATION (2026-07-11) — SUPERSEDES the always-on
          ReceiveService/M4.5. Ported textrcs `wake/ConnectionManager.kt` +
          `wake/GmNotificationListener.kt` (NotificationListenerService). No
          service/polling: OS wakes the listener on a `com.google.android.apps.messaging`
          notification → `triggerWake` → one-shot connect (PARTIAL_WAKE_LOCK) →
          receive → quiet(3.5s)+ack(7s) → disconnect (zero idle battery). Refcount
          holds: wake/send/fg/mms. Added `RustBridge.hasSession()` +
          `Sink.onDataEvent`→`ConnectionManager.onActivity`. App.onCreate →
          `installForegroundTracking` (replaced the ReceiveService start; boot start
          removed from RescheduleAlarmsReceiver — listener auto-rebinds on boot).
          Manifest: GmNotificationListener (BIND_NOTIFICATION_LISTENER_SERVICE) +
          REQUEST_IGNORE_BATTERY_OPTIMIZATIONS. Settings row "Enable background
          message wake-up" → Notification-access grant (one-time). RcsSend wraps
          sends in a wake hold. ReceiveService class kept but UNUSED. assembleFossDebug
          BUILD SUCCESSFUL. On-device UNVERIFIED.
- [ ] M8  (user sequence) Emoji REACTIONS (send+receive+new Fossify reaction UI),
          THEN a typing indicator — both "the same way" as textrcs. Not started.
- [x] M5  Spam block (DONE, 2026-07-11 revised to Textra-style): engine
          `spamClassify(text,sender)` (suspend; binding has no *Offline) in the
          receive filter — runs FIRST in both SmsReceiver (cellular) and
          TextraDbBridge.writeIncoming (RCS wake path) BEFORE store/notify. On
          SPAM/SCAM: `RcsSpam` calls `addBlockedNumber(sender)` (Fossify NATIVE
          block list) + records the message to `com.textrcs.spam.SpamLog`
          (prefs, capped 500) and returns true → NOT stored, NOT notified (no
          drop-without-trace). Viewer `com.textrcs.spam.SpamLogActivity`
          ("Blocked spam messages" Settings row) lists caught messages with a
          per-sender Unblock (`deleteBlockedNumber` + remove from log) + Clear.
          Blocked NUMBERS are also manageable in Fossify's existing
          Manage-blocked-numbers screen. `SpamConfig(enabled,onlineEnabled=false,
          cachePath,...)`.
- [ ] M6  Full `assembleFossDebug` (validates manifest merge + resources, not caught
          by compileKotlin) → APK to repo root + serve via Caddy + device test script.
- [ ] M5  Spam block: call engine `spamClassifyOffline(text,sender)` inside
          Fossify receive filter (ReceiverUtils/SmsReceiver) + Settings toggle;
          auto-log-upload diag.
- [ ] M6  Build signed APK → repo root + serve via Caddy; device test script.

## VERIFIED CONTRACTS (read this session — do not re-derive)
### Engine FFI (uniffi.textrcs_libgm)
- `RustClient(session: RustSession)`; `suspend connect(sink: RustEventSink)`
  starts long-poll; `sendText(phone,body)`, `markRead`, `fetchMessages`,
  `listConversations`, `isConnected`, `disconnect`, `downloadMedia`.
- `RustEventSink` (host IMPLEMENTS): `onDataEvent(action:Int,
  decryptedData:ByteArray?, unencryptedData:ByteArray?, isOld:Boolean)`,
  `onPhoneNotResponding()`, `onPhoneRespondingAgain()`, `onPairEvent(route:Int)`.
- `RustSession` = record (tachyon token, session keys, device protobytes,
  cookies, PKCS#8 refresh key, dest reg id). Built at pairing time.
- Spam FFI (pull-style): `spamConfigure`, `spamRefreshFeeds`,
  `spamClassify(text,sender)`, `spamClassifyOffline(text,sender)` [SYNC — use
  on receive thread before storing], `spamStatus`, `version`.

### Kit glue (`…/App Integration Source/com/textrcs/`)
Reuse as-is: `bridge/RustBridge.kt` (owns RustClient, implements RustEventSink;
`sendText`, `downloadMedia`), `receive/IncomingMessageHandler.kt` (parses
UpdateEvents; calls the 6 `TextraDbBridge.write*`), `receive/ReceiveService.kt`
(foreground service, `SessionStore(this).hasSession()`, NOTIF_ID 4201, channel
`textrcs_receive`), `send/SendManager.kt` (`sendText(...)` off-thread),
`ui/pairing/PairingActivity.kt`, `ui/TypingIndicator.kt`, `control/Hooks.kt`
(inert; `shouldSkip` calls no-op), `gmproto/` (protobuf).
REPLACE `bridge/TextraDbBridge.kt` — keep the 6 signatures, rewrite bodies to
write into Fossify's store:
  writeIncoming(senderPhone,body,timestampMs):Boolean
  writeIncomingMms(context,senderPhone,text?,mediaBytes,mediaMime,timestampMs)
  writeIncomingGroup(senderPhone,memberPhones:List,text,timestampMs)
  writeIncomingGroupMms(context,senderPhone,toAddresses:List,text?,mediaBytes?,mediaMime?,timestampMs)
  writeOutgoing(recipientPhones:List,body,timestampMs)
  writeSystemMessage(context,memberPhones:List,text,timestampMs)
Gotchas: group convo keyed by MEMBER SET only (no per-libgm thread); status
notice (MessageStatusType>=200) written ONLY if convo already exists; incoming
carries libgm participantID not phone → IncomingMessageHandler resolves+HOLDS;
libgm timestamps are MICROSECONDS → /1000 to ms.

### Fossify store/send (the app-specific side — VERIFIED by reading)
- Incoming write model = `SmsReceiver.handleMessageSync`
  (`receivers/SmsReceiver.kt`): `context.insertNewSMS(address,subject,body,date,
  read,threadId,type,subscriptionId):Long` → `context.messagesDB.insertOrUpdate(
  Message(...))` → `refreshMessages()` + `refreshConversations()` +
  `context.showReceivedMessageNotification(...)`. threadId via
  `context.getThreadId(address)`. All are extensions in
  `org.fossify.messages.extensions`. Message model in `models/Message.kt`
  (date is SECONDS: `(date/1000).toInt()`).
- Send = `MessagingUtils(context).sendSmsMessage(text, addresses:Set, subId,
  requireDeliveryReport, messageId?)` in `messaging/MessagingUtils.kt`
  (inserts Sms provider row + `context.smsSender.sendMessage(...)`).
- Receive FILTER (where spam-block plugs in) =
  `helpers/ReceiverUtils.isMessageFilteredOut(context,body)` (blocked keywords)
  + `context.isNumberBlocked(address)` + `baseConfig.blockUnknownNumbers`, all
  called at top of `SmsReceiver.onReceive`.
- Settings pattern: `activities/SettingsActivity.kt` `setupX()` methods +
  `binding.apply { settingsXHolder... }`; each toggle reads/writes `config.x`.
  Existing block UI: ManageBlockedKeywordsActivity, setupManageBlockedNumbers.
- DAOs: `MessagesDao.insertOrUpdate(Message)` / `insertOrIgnore(Message):Long`;
  `ConversationsDao.insertOrUpdate(Conversation):Long`.
- App class = `.App` (manifest android:name=".App"). Permissions already
  present: POST_NOTIFICATIONS, WAKE_LOCK, RECEIVE_BOOT_COMPLETED, INTERNET(check).
  NEED to add: FOREGROUND_SERVICE(+_DATA_SYNC) for ReceiveService.

## PRECONDITIONS surfaced to user (must document in onboarding)
- Google Messages must be the phone's DEFAULT SMS app (companion/relay model,
  like messages.google.com/web) or the relay is unreliable.
- Two-tap login (tap Connect → Google sign-in → tap Connect AGAIN to start the
  pairing handshake → match emoji on phone).
- Background delivery needs the foreground ReceiveService + battery-optimization
  exemption on aggressive OEMs.

## RISKS / UNKNOWNS
- Can Fossify build on-box? Needs `libs.fossify.commons` (jitpack) → network.
  Verify at M1v; if commons fails to resolve, that's an env/network issue, not
  our code.
- JNA @aar vs Fossify's existing transitive coroutines version — watch for a
  version clash in M1v log.
- Real send/receive + pairing are DEVICE-verifiable only (no paired phone here)
  → M6 hands the user an ordered on-device test script; do NOT claim e2e.

---
## 2026-07-11 — RECEIVE bug PARKED by user ("come back when I have time, move on")
VERIFIED (device imelog, this session), supersedes the earlier "isOld suppression is the bug" hypothesis:
- Receive model CONFIRMED: on-demand wake. `GmNotificationListener` (NotificationListenerService)
  sees a stock Google-Messages notification → `ConnectionManager.triggerWake` → long-poll connects,
  receives, acks, disconnects. No FCM/push, no always-on service.
- `is_old` CONFIRMED from engine source (client.rs:623-673): set true ONLY for the first
  `skip_count` replayed data events, where `skip_count = ack.count` from the long-poll STARTUP ACK
  frame (readLongPoll, longpoll.go:487-493). Genuinely-new events arrive is_old=false → NOT suppressed.
- REAL failure seen in imelog: wake connects, then
    `RUST onDataEvent — GAIA LOGGED OUT (re-pair required)` (dec.len=0 frame), and
    `RUSTLOG E textrcs_libgm::client: post_connect: failed to set active session:
     HTTP 404 from Google Messages: Requested entity was not found.`
  i.e. the paired session is being INVALIDATED server-side (404 on set-active-session), so the
  long-poll never becomes a valid receiving session → no message → no notification. This — NOT the
  isOld suppression — is the receive/notification root cause to chase when we resume.
- NEXT (when resumed): confirm whether the 404 set-active-session is (a) session expiry needing
  re-pair, (b) a stale session id, or (c) a competing active session (stock GM app) stealing it;
  read post_connect set-active-session flow in client.rs + the imelog around each 404.
PARKED here per user; pivoting to single-pass sign-in.

## 2026-07-11 — Incoming spam now archived (item #3)
DONE: `TextraDbBridge.writeIncoming` — spam/scam no longer `return false` (drop); it now stores
the message with `notify=false` then `updateConversationArchivedStatus(threadId, true)` → lands in
Archive ("spam folder"), reviewable, no notification. Block-list + SpamLog still happen in
`RcsSpam.isSpam`. NOT built yet (user: commit each item, batch builds).
STALE PARALLEL PATH (left as block+drop, note for later): `SmsReceiver.kt:50` still
`if (isSpam) return` — but that native-SMS path is INACTIVE (app is non-default SMS, DBPROBE
isUsDefault=false, so SmsReceiver never fires). Also the group/MMS writers
(writeIncomingGroup/writeIncomingMms/writeIncomingGroupMms) don't run isSpam at all — spam
archiving is 1:1-text only for now.

## 2026-07-11 — Engine FFI expansion: group send / media send / reactions / typing
VERIFIED this session:
- Engine `.so` already exported `send_reaction` but the app's Kotlin binding was STALE (missing it).
- Added 3 FFI methods to `messaging-engine-rust/src/ffi.rs` (host `cargo check` GREEN, NDK arm64 build GREEN):
  `send_text_group(Vec<String>, body)`, `send_media(Vec<String>, caption, file_name, mime, Vec<u8>)`,
  `set_typing(conversation_id)` + shared `get_or_create_conv` helper. Mirrors the verified `send_text`
  pattern; media uses `upload_media()` → `MessageInfoData::MediaContent` (oneof mediaContent=3, verified
  in conversations.proto:141). set_typing takes a known convId (no GetOrCreate per keystroke).
- Rebuilt arm64 `.so` (md5 17eee761…) + regenerated uniffi Kotlin binding via `build.sh`'s uniffi-bindgen;
  copied both into the app. Binding now exposes sendTextGroup/sendMedia/sendReaction/setTyping.
- Kotlin wrappers added: `RustBridge.{sendTextGroup,sendMedia,sendReaction,setTyping}` +
  `SendManager.{sendTextGroup,sendMedia}` (on sendExecutor) + `TextraDbBridge.writeOutgoingGroupToThread`.
- GROUP TEXT SEND wired END-TO-END: `RcsSend.trySend` now routes addresses.size>1 (no attachments) →
  sendTextGroup; `ThreadActivity` writes the group sent-bubble via writeOutgoingGroupToThread.
REMAINING (engine-ready, UI/plumbing not yet wired):
- MEDIA SEND: FFI + RustBridge/SendManager ready; needs ThreadActivity to read the selected attachment's
  bytes+mime+filename and call SendManager.sendMedia (RcsSend still declines hasAttachments → falls to MMS).
- REACTIONS: sendReaction FFI+wrapper ready; needs UI (long-press → emoji picker) + verify the
  SendReactionRequest.Action enum value for add/remove (currently passed through as raw Int, unguessed).
- TYPING: setTyping ready; needs a cached convId + keystroke hook + incoming TypingEvent → indicator UI.
On-device: NOT yet tested (parked receive bug still blocks receive-side verification).

## 2026-07-11 — RECEIVE BUG ROOT CAUSE FOUND + FIXED (by comparing to working textrcs)
User pointed out: the standalone **textrcs** app RECEIVED fine — "compare the two."
DECISIVE DIFF (both use the SAME Rust engine + SAME Gaia pairing — so not protocol):
- textrcs (WORKED): `com.textrcs.receive.ReceiveService : Service()` — `startForeground()` +
  `RustBridge.start()` ONCE, `START_STICKY`, stays connected forever. One connect → one
  SetActiveSession → session stays bound → Google live-pushes → receive works.
- fossify (BROKEN): `com.textrcs.wake.ConnectionManager` "Replaces the old always-on foreground
  ReceiveService long-poll (which drained battery)" with ON-DEMAND connect/disconnect on each
  GM-notification wake. SetActiveSession re-ran every reconnect against a constantly-torn-down
  session → HTTP 404 "Requested entity was not found" (0/26 succeeded in logs) → Google never
  bound the long-poll as live receiver → ZERO genuine incoming ever processed (all handleMessage
  were ownSend echoes). fossify's ReceiveService.kt still existed byte-identical, just switched off.
FIX (App.onCreate): when paired, start ReceiveService (foreground) + take a PERMANENT
`ConnectionManager.acquire(this,"receive-always-on")` hold so its idle-disconnect never fires
(never calls RustBridge.stop()). Restores the one-persistent-connection model. Tradeoff = the
persistent notification + battery that motivated the on-demand refactor.
STATUS: compiles (build in progress); RECEIVE-WORKS is DEVICE-UNVERIFIED (user closed the test
window). Also note the 404 seen in the last logs is partly confounded — user had disabled stock
Google Messages by then — but user confirms receive was already failing BEFORE that.

## 2026-07-12 — REVERTED always-on (user forbade it); fixed the ON-DEMAND wake model instead
User: always-on foreground service is FORBIDDEN. Keep the on-demand model — GM notification wakes
the app → it connects briefly, pulls the new message, then stops.
REVERTED the App.onCreate always-on ReceiveService + permanent hold.
ON-DEMAND FIX (the message the app woke to download was being dropped):
1. `RustBridge.onDataEvent` NO LONGER suppresses `isOld` frames. In the on-demand model a message
   that arrived while disconnected is replayed as an IsOld frame on the next wake-reconnect — that
   replay IS the message. Suppressing it dropped exactly what we woke for. Now delivered.
2. `IncomingMessageHandler.seenMessageIds` is now PERSISTED (SharedPreferences "textrcs_seen",
   load in loadPersistedConvInfo, save in trimSeen) so the dedup survives the process restarts the
   wake model causes (process killed between wakes) — prevents re-write/re-notify of the replay.
3. `TextraDbBridge.writeIncoming` notifies only if the message ts is within 12h — so the FIRST wake
   after install (replays the whole backlog) writes silently instead of notification-spam; later
   wakes dedup via the persistent seen-set.
Build GREEN. DEVICE-UNVERIFIED (user's test window closed; needs Google Messages re-enabled to test).
OPEN: whether the buffered message actually arrives on the wake-reconnect long-poll when
SetActiveSession 404s — if the server withholds delivery without an active session, isOld-delivery
alone won't surface it and the SetActiveSession/session-binding issue must also be solved. Confirm on device.

## 2026-07-12 — Notify from the GM notification directly (fire regardless of download)
User: fire OUR notification regardless of whether the download succeeded, copying the content from
the Google Messages notification (that's the trigger anyway).
DONE: `GmNotificationListener.onNotificationPosted` now copies EXTRA_TITLE(sender)+EXTRA_TEXT(body)
from the GM notification, spam-checks (RcsSpam.isSpam), and fires our notification immediately via
`showReceivedMessageNotification` (best-effort threadId only when the title is a phone number) —
independent of the RCS download, on a background thread. The download (triggerWake) still runs to
populate the thread but `TextraDbBridge.writeIncoming` now writes SILENTLY (notify=false) so there's
no double notification. Build GREEN, device-unverified.
Known considerations: (a) if stock GM notifications are enabled the user sees GM's + ours (didn't
cancel GM's — could add cancelNotification(sbn.key) to replace it); (b) notification tap opens the
right thread only when the sender resolves to a phone.

## 2026-07-12 — ID TRANSLATOR built (Google messageID <-> Fossify row id) — prereq for reactions
User direction: "translate the IDs" — build a translator between Google's Rust-engine messageIDs and
Fossify's own message IDs (fallback = rebase onto a proven app if it can't be made to work).
DONE: `com/textrcs/bridge/RcsIdMap.kt` — bounded (2000, LRU), persisted (SharedPreferences JSON, one
blob, survives process restarts), bidirectional map ourMsgId(Long)<->googleMessageId(String).
Wired: `TextraDbBridge.store()` gained `googleMessageId` param → records to RcsIdMap after insert;
`writeIncoming` threads it; `IncomingMessageHandler` passes `data.messageID`. So 1:1 incoming rows now
carry their Google messageID. Reactions can then: googleIdFor(bubble.id) to SEND, ourIdForGoogle(target)
to ATTACH inbound. Build GREEN, device-unverified.
NEXT for reactions: extend the same param to writeIncomingGroup/Mms/GroupMms (identical pattern); then
render (Signal reactions_pill.xml pattern) + long-press picker + receive-parse. Rebase-onto-better-app
remains the fallback if this proves unworkable.

## 2026-07-12 — EMOJI REACTIONS (all 4 steps) built on the ID translator
Referenced Signal (reactions_pill + long-press quick-row). All compile GREEN, device-unverified.
1. ID mapping extended to group/MMS incoming writers (writeIncomingGroup/Mms/GroupMms + callers pass data.messageID).
2. RENDER: `res/layout/item_message.xml` gained `reactions_row` (pills under the bubble, message side);
   `ThreadAdapter.setupView` → `com.textrcs.ui.Reactions.renderPills`. Pills = rounded emoji+count chips.
3. PICKER+SEND: long-press bubble → `Reactions.onBubbleLongPressed` shows a PopupWindow quick-emoji row
   (👍❤️😂😮😢🙏 + "⋮" that still opens the old select/copy/delete action mode). Pick →
   toggle logic (ADD=1/SWITCH=3/REMOVE=2 by RcsReactionStore.myEmoji) → `SendManager.sendReaction`
   (hold + executor) → `RustBridge.sendReaction(context,...)` (now blocking+ensureClient) → engine send_reaction.
4. RECEIVE: `IncomingMessageHandler.handleReactions` (runs BEFORE own-send/dedup) reads the reactions
   snapshot (field 19, ReactionEntry.data.unicode + participantIDs), maps googleId→our row via RcsIdMap,
   `RcsReactionStore.setSnapshot` (authoritative replace) → refreshMessages() re-renders pills.
STORE: `RcsReactionStore` (persisted, bounded) — render map (pills) + separate `mine` (toggle), optimistic
"me" overlay replaced by the next server snapshot (no double-count).
NEXT/UNVERIFIED on device: does the picker position/tap work; do inbound reactions render; does the
self-participant show once (not double). Own-SENT-message reactions not yet mapped (we only map incoming).
