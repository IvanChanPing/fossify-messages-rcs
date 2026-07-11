# Fossify Messages + RCS engine — on-device test

APK: https://204-168-163-118.sslip.io/trackers/static/fossify-messages-foss-debug.apk

## Model (read first)
This build makes Fossify a **companion** to Google Messages (same idea as
messages.google.com/web): it pairs to the phone's Google Messages over the
web protocol and sends/receives through that relay. So:
- **Google Messages must stay the phone's DEFAULT SMS app** (Android Settings →
  Apps → Default apps → SMS app = Google Messages), with RCS / chat features ON.
- Do **not** set Fossify as the default SMS app for this test.

## Observability (developer reads it — you don't courier anything)
The app POSTs traces to `https://204-168-163-118.sslip.io/imelog/fossify-rcs`.
Developer reads them with `curl -s https://204-168-163-118.sslip.io/imelog/`.
Just use the app normally; the log comes to the box.

## Steps
1. Install the APK. Open Fossify Messages (grant SMS/contacts/notifications
   prompts). Leave Google Messages as the default SMS app.
2. Fossify → **Settings → "Connect Google Messages"**.
3. Tap **"Connect to Google Messages"** → sign into your Google account in the
   web view that appears.
4. After sign-in completes, tap **Connect a SECOND time** — THIS tap starts the
   pairing handshake (easy to miss). A confirmation **emoji** appears.
5. On the phone's **Google Messages** app, tap the **matching emoji** to finish
   pairing.
5b. **Enable background wake-up (grant ONCE):** Fossify → Settings → **"Enable
   background message wake-up"** → grant Fossify **Notification access** in the
   system screen that opens → back. Keep **Google Messages notifications ON**
   (silent is fine). This is what lets Fossify receive in the background with
   NO always-running service / polling: the OS wakes it only when Google
   Messages posts a notification, it pulls the message, then disconnects (zero
   idle battery). The grant persists across reboots (auto-rebinds on boot). For
   reliable delivery, also allow Fossify unrestricted battery usage.
6. **Send (1:1 text):** open/compose a conversation to one number, type a
   message, send. Expect it to appear as sent (routed via RCS relay).
7. **Receive (1:1 text):** from another phone, text this phone. Expect it to
   appear in Fossify.
8. **Group receive:** have a group message arrive; expect it threaded to the
   group.
9. **Picture receive:** an incoming image shows a caption/marker (full-image
   rendering is a known follow-up — "M-MMS").
10. **Spam:** an incoming message the classifier flags SPAM/SCAM is NOT dropped
    silently — the sender is added to the native **block list** BEFORE any
    notification, and the message is recorded. It does not appear in your
    conversations and does not notify. View what was caught (and **Unblock** a
    false positive) in **Settings → "Blocked spam messages"**; blocked *numbers*
    are also in **Settings → Manage blocked numbers**.

## What's proven vs not
- Proven here: the app builds (`assembleFossDebug`) and installs.
- NOT yet verified (needs this device test): Google pairing handshake,
  relay send, relay receive, spam classification on real messages.

## Known follow-ups (not in this build)
- Group SEND over RCS (receive works; send is 1:1 only → group send falls back
  to normal SMS/MMS).
- Media SEND over RCS + proper incoming-MMS store (Telephony MMS provider).
- Reactions / tapbacks (send + receive + a new Fossify reaction UI).
