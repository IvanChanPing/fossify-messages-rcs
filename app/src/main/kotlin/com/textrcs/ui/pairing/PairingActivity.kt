package com.textrcs.ui.pairing

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.content.Intent
import com.textrcs.control.Hooks
import com.textrcs.protocol.GMessagesConstants
import com.textrcs.protocol.GMessagesSession
import com.textrcs.protocol.SessionStore
import com.textrcs.protocol.SignInGaiaClient
import com.textrcs.protocol.http.GMessagesHttpClient
import com.textrcs.protocol.pairing.GaiaPairingOrchestrator
import com.textrcs.protocol.pairing.PairingException
import com.textrcs.receive.ReceiveService

/**
 * One-screen Gaia pairing flow.
 *
 * State machine, all transitions driven by real events (no fake/stub states):
 *
 *   INTRO ── tap [Connect to Google Messages] ──▶ WEBVIEW
 *   WEBVIEW ── SAPISID cookie observed ──▶ SIGNIN_IN_PROGRESS
 *   SIGNIN_IN_PROGRESS ── SignInGaia HTTP success ──▶ RESULT
 *   any ── exception ──▶ RESULT (with error text)
 *
 * Future commits will replace the RESULT state with EMOJI_CONFIRM by
 * continuing into the UKEY2 long-poll handshake.
 */
class PairingActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = GMessagesHttpClient()
    private val signInClient = SignInGaiaClient(httpClient)
    private var orchestrator: GaiaPairingOrchestrator? = null
    private var emojiView: TextView? = null
    private lateinit var sessionStore: SessionStore

    // Layout-resource IDs are resolved at runtime via getIdentifier so we
    // don't depend on the host APK's generated R class.
    private lateinit var introPanel: LinearLayout
    private lateinit var introStatus: TextView
    private lateinit var connectButton: Button
    private lateinit var webView: WebView
    private lateinit var emojiPanel: LinearLayout
    private lateinit var resultPanel: ScrollView
    private lateinit var resultText: TextView

    @Volatile private var signInTriggered: Boolean = false

    /** Bounded re-poll of the cookie store for the *APISID auth cookie. The
     *  cookie is written a few hundred ms AFTER onPageFinished fires on
     *  /web/config, and onPageFinished won't fire again — so without this
     *  re-poll the flow stalls on the config page until the user re-taps
     *  Connect. Re-polling makes sign-in auto-continue in a single pass. */
    @Volatile private var harvestRetries: Int = 0
    private val harvestMaxRetries = 8
    private val harvestRetryMs = 700L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(resId("layout", "activity_textrcs_pairing"))

        introPanel = findViewById(resId("id", "textrcs_intro_panel"))
        introStatus = findViewById(resId("id", "textrcs_intro_status"))
        connectButton = findViewById(resId("id", "textrcs_connect_button"))
        webView = findViewById(resId("id", "textrcs_webview"))
        emojiPanel = findViewById(resId("id", "textrcs_emoji_panel"))
        emojiView = findViewById(resId("id", "textrcs_emoji_view"))
        resultPanel = findViewById(resId("id", "textrcs_result_panel"))
        resultText = findViewById(resId("id", "textrcs_result_text"))

        sessionStore = SessionStore(this)
        // If we're already paired, show that to the user instead of forcing
        // a re-pair, and ensure the receive service is running.
        sessionStore.load()?.let { existing ->
            com.textrcs.wake.ConnectionManager.triggerWake(applicationContext)
            showResult(buildString {
                append("Already paired to Google Messages.\n\n")
                append("Browser UUID: ${existing.browserUuid}\n")
                append("Phone: ${existing.mobileDevice.sourceID}\n")
                append("AES key length: ${existing.aesKey.size}\n")
                append("HMAC key length: ${existing.hmacKey.size}\n\n")
                append("Tap back to re-pair (this will overwrite the saved session).\n")
            })
        }

        connectButton.setOnClickListener {
            // Lock the button immediately so a second tap can't fire a second
            // pairing attempt (which spun up a second SignInGaia token + long-poll
            // and made pairing flaky). Re-enabled only if we bounce back to an
            // error result. Also hide it + show progress so the tap is obviously
            // registered.
            if (!connectButton.isEnabled) return@setOnClickListener
            connectButton.isEnabled = false
            introStatus.visibility = View.VISIBLE
            introStatus.text = "Connecting to Google…"
            // Serialize attempts: tear down any prior attempt's long-poll before
            // starting a new one. Concurrent ReceiveMessages long-polls on the same
            // tachyon token make Google abort the older connection ("Software caused
            // connection abort"), so the phone's SERVER_INIT lands on a dead/racing
            // socket and beginPairing times out. One receiver at a time.
            orchestrator?.stop()
            orchestrator = null
            signInTriggered = false
            harvestRetries = 0
            com.textrcs.diag.PairingTrace.start()
            com.textrcs.diag.PairingTrace.log("UI", "connect-tapped")
            // Tap feedback: quick scale-down + fade (tween easing, NO bounce
            // physics), then remove the button + hand off to the Google WebView so
            // the tap is obviously registered and the flow continues on its own.
            connectButton.animate()
                .scaleX(0.9f).scaleY(0.9f).alpha(0f)
                .setDuration(160)
                .setInterpolator(android.view.animation.AccelerateInterpolator())
                .withEndAction {
                    connectButton.visibility = View.GONE
                    startGoogleLogin()
                }
                .start()
        }
    }

    override fun onDestroy() {
        // Don't leak the pairing long-poll past this screen — a lingering receiver
        // would collide with the next attempt's (see connect-tapped comment).
        orchestrator?.stop()
        orchestrator = null
        super.onDestroy()
    }

    // ─────────────────────────────────────────────────────────────────────
    // Step 1 — Google account login in WebView
    // ─────────────────────────────────────────────────────────────────────

    private fun startGoogleLogin() {
        introPanel.visibility = View.GONE
        webView.visibility = View.VISIBLE

        // WebSettings mirrored byte-exact from Beeper's BridgeAuthWebView
        // (decompiled at /tmp/beeper_c3/sources/com/beeper/chat/booper/connect/webview/BridgeAuthWebView.java
        // lines 54-89) for bridgeType="gmessages". Each line is verbatim from
        // the working reference — do not change without a new reference read.
        val s = webView.settings
        s.javaScriptEnabled = true
        s.javaScriptCanOpenWindowsAutomatically = true
        s.domStorageEnabled = true
        s.databaseEnabled = false
        s.allowContentAccess = true
        @Suppress("DEPRECATION")
        s.allowFileAccess = true
        s.useWideViewPort = true
        s.loadWithOverviewMode = false
        // [REMOTE_HOOK v0.58] webview_user_agent — override the WebView UA
        // (default mirrors Beeper's gmessages bridge UA).
        s.userAgentString = Hooks.overrideString(
            "webview_user_agent",
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/123.0.0.0 Mobile Safari/537.36",
        )

        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                com.textrcs.diag.PairingTrace.log("WEBVIEW", "started", "url=${url?.take(180)}")
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                com.textrcs.diag.PairingTrace.log("WEBVIEW", "finished", "url=${url?.take(180)}", "cookies=[${cookieNames()}]")
                tryHarvestSapisid(url)
            }
            override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean {
                com.textrcs.diag.PairingTrace.log("WEBVIEW", "nav", "m=${request?.method}", "url=${request?.url?.toString()?.take(180)}")
                return false
            }
            override fun onReceivedError(view: WebView?, request: android.webkit.WebResourceRequest?, error: android.webkit.WebResourceError?) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) com.textrcs.diag.PairingTrace.log("WEBVIEW", "ERR", "code=${error?.errorCode}", "desc=${error?.description}", "url=${request.url?.toString()?.take(180)}")
            }
            override fun onReceivedHttpError(view: WebView?, request: android.webkit.WebResourceRequest?, errorResponse: android.webkit.WebResourceResponse?) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame == true) com.textrcs.diag.PairingTrace.log("WEBVIEW", "HTTP", "code=${errorResponse?.statusCode}", "url=${request.url?.toString()?.take(180)}")
            }
        }
        com.textrcs.diag.PairingTrace.log("WEBVIEW", "loadUrl", "url=${GMessagesConstants.GAIA_LOGIN_URL.take(80)}")
        webView.loadUrl(GMessagesConstants.GAIA_LOGIN_URL)
    }

    /**
     * After every page finishes, check the system cookie store for
     * SAPISID / __Secure-3PAPISID. Once present, copy cookies into our
     * GMessagesHttpClient jar and proceed to SignInGaia.
     */
    /** Cookie NAMES (not values) present for the pairing domains — safe to log. */
    private fun cookieNames(): String = try {
        val cm = CookieManager.getInstance()
        listOf("https://messages.google.com", "https://accounts.google.com").joinToString(" | ") { d ->
            val names = (cm.getCookie(d) ?: "").split("; ").mapNotNull { val e = it.indexOf('='); if (e > 0) it.substring(0, e) else null }
            d.removePrefix("https://").substringBefore('.') + ":" + names.joinToString(",")
        }
    } catch (_: Throwable) { "?" }

    private fun tryHarvestSapisid(url: String?) {
        // Cookie lookup URL mirrors Beeper's exact call.
        //   WebUtils.java:25  -> CookieManager.getInstance().getCookie(domain)
        //   NetworkArgsFactory.smali:568 -> domain = "https://messages.google.com"
        //                                   (the only CookieDomain in the set
        //                                    returned by androidCustomCookieDomain("gmessages"))
        // We pass a full URL, NOT a bare domain like ".google.com".
        // [REMOTE_HOOK v0.58] webview_cookie_lookup_url — switch the cookie
        // jar lookup URL if Google rotates the domain.
        if (signInTriggered) return
        // Union the cookies visible for BOTH pairing domains. The auth cookie
        // (SAPISID / __Secure-3PAPISID / __Secure-1PAPISID) lives on
        // .google.com and is normally visible from messages.google.com, but
        // some session/partition states only expose it via accounts.google.com,
        // so we merge both to be safe.
        val cm = CookieManager.getInstance()
        val merged = StringBuilder()
        for (d in listOf(
            Hooks.overrideString("webview_cookie_lookup_url", "https://messages.google.com"),
            "https://accounts.google.com",
        )) {
            val c = cm.getCookie(d)
            if (!c.isNullOrEmpty()) {
                if (merged.isNotEmpty()) merged.append("; ")
                merged.append(c)
            }
        }
        val rawCookie = merged.toString()
        if (rawCookie.isEmpty()) {
            com.textrcs.diag.PairingTrace.log("COOKIE", "absent", "url=${url?.take(120)}")
            return
        }

        // Populate the jar first, THEN gate on the HTTP client's OWN accept
        // logic (SAPISID or __Secure-3PAPISID or __Secure-1PAPISID). The old
        // gate was `rawCookie.contains("SAPISID")`, which silently stalled on
        // modern sessions that only expose __Secure-3PAPISID (that name does
        // NOT contain the "SAPISID" substring), leaving the raw /web/config
        // page showing forever — the exact bug seen on-device.
        httpClient.ingestCookieHeader(rawCookie)
        val names = rawCookie.split("; ").mapNotNull {
            val eq = it.indexOf('=')
            if (eq > 0) it.substring(0, eq) else null
        }.joinToString(",")
        if (httpClient.sapisid == null) {
            com.textrcs.diag.PairingTrace.log("COOKIE", "no-apisid", "url=${url?.take(120)}", "names=$names")
            // The user IS logged in (we're on /web/config) but the *APISID auth
            // cookie has not been written to the CookieManager store yet — it
            // lands a few hundred ms after onPageFinished, which won't fire
            // again. Re-poll the cookie store a few times so sign-in
            // auto-continues in a single pass instead of stalling on the raw
            // config page until the user re-taps Connect.
            if (url?.contains("/web/config") == true && !signInTriggered) {
                if (harvestRetries < harvestMaxRetries) {
                    harvestRetries++
                    com.textrcs.diag.PairingTrace.log("COOKIE", "retry", "attempt=$harvestRetries")
                    mainHandler.postDelayed(
                        { if (!signInTriggered) tryHarvestSapisid(url) },
                        harvestRetryMs,
                    )
                } else {
                    // Exhausted the re-poll window — surface the trace so this
                    // stops being a silent stall on the raw config dump.
                    uploadTraceOnError("cookie-no-apisid")
                }
            }
            return
        }
        com.textrcs.diag.PairingTrace.log("COOKIE", "apisid-captured",
            "which=" + when {
                httpClient.cookies.containsKey("SAPISID") -> "SAPISID"
                httpClient.cookies.containsKey("__Secure-3PAPISID") -> "__Secure-3PAPISID"
                else -> "__Secure-1PAPISID"
            },
            "rawLen=${rawCookie.length}", "names=$names")

        signInTriggered = true
        runOnUiThread {
            webView.visibility = View.GONE
            introPanel.visibility = View.VISIBLE
            introStatus.visibility = View.VISIBLE
            introStatus.text = "Signed in. Talking to Google Messages…"
        }
        Thread { runSignInGaiaOffMainThread() }.start()
    }

    // ─────────────────────────────────────────────────────────────────────
    // Step 2 — SignInGaia HTTP request
    // ─────────────────────────────────────────────────────────────────────

    private fun runSignInGaiaOffMainThread() {
        com.textrcs.diag.PairingTrace.log("SIGNIN", "start")
        val signInResult = try {
            signInClient.signIn()
        } catch (e: Throwable) {
            com.textrcs.diag.PairingTrace.log("SIGNIN", "FAILED",
                "ex=${e.javaClass.simpleName}", "msg=${e.message}")
            uploadTraceOnError("signin-fail")
            mainHandler.post { showResult("SignInGaia failed:\n${e.javaClass.simpleName}: ${e.message}\n\n${com.textrcs.diag.PairingTrace.snapshot()}") }
            return
        }
        com.textrcs.diag.PairingTrace.log("SIGNIN", "ok",
            "tokenLen=${signInResult.tachyonAuthToken.size}",
            "ttl=${signInResult.tokenTtlSeconds}",
            "browserUUID=${signInResult.browserUuid}",
            "deviceCount=${signInResult.devices.size}",
            "destRegId=${signInResult.destRegistrationId ?: "<null>"}")

        val orch = GaiaPairingOrchestrator(httpClient, signInResult)
        orchestrator = orch
        com.textrcs.diag.PairingTrace.log("PAIR", "beginPairing-call")
        val emoji = try {
            orch.beginPairing()
        } catch (e: Throwable) {
            com.textrcs.diag.PairingTrace.log("PAIR", "begin-FAILED",
                "ex=${e.javaClass.simpleName}", "msg=${e.message}")
            uploadTraceOnError("begin-fail")
            orch.stop()
            mainHandler.post {
                showResult("Pairing beginPairing failed:\n${e.javaClass.simpleName}: ${e.message}\n\n${com.textrcs.diag.PairingTrace.snapshot()}")
            }
            return
        }
        com.textrcs.diag.PairingTrace.log("PAIR", "emoji-derived", "emoji=$emoji")

        mainHandler.post {
            introPanel.visibility = View.GONE
            webView.visibility = View.GONE
            resultPanel.visibility = View.GONE
            emojiPanel.visibility = View.VISIBLE
            emojiView?.text = emoji
        }
        Thread { runFinishOffMainThread(orch, signInResult) }.start()
    }

    private fun uploadTraceOnError(tag: String) {
        com.textrcs.diag.LogUploader.upload(
            "pairing-$tag",
            com.textrcs.diag.PairingTrace.snapshot(),
        )
    }

    private fun runFinishOffMainThread(
        orch: GaiaPairingOrchestrator,
        signInResult: SignInGaiaClient.SignInResult,
    ) {
        com.textrcs.diag.PairingTrace.log("PAIR", "finishPairing-call")
        val session: GMessagesSession = try {
            orch.finishPairing()
        } catch (e: PairingException) {
            com.textrcs.diag.PairingTrace.log("PAIR", "finish-FAILED", "msg=${e.message}")
            uploadTraceOnError("finish-fail")
            mainHandler.post { showResult("Pairing failed:\n${e.message}\n\n${com.textrcs.diag.PairingTrace.snapshot()}") }
            return
        } catch (e: Throwable) {
            com.textrcs.diag.PairingTrace.log("PAIR", "finish-EXCEPTION",
                "ex=${e.javaClass.simpleName}", "msg=${e.message}")
            uploadTraceOnError("finish-exception")
            mainHandler.post {
                showResult("Pairing finish failed:\n${e.javaClass.simpleName}: ${e.message}\n\n${com.textrcs.diag.PairingTrace.snapshot()}")
            }
            return
        } finally {
            orch.stop()
        }

        // Persist before showing the success screen — so a crash on the
        // confirmation screen doesn't lose the just-completed pairing.
        sessionStore.save(session)
        com.textrcs.diag.PairingTrace.log("PAIR", "session-saved",
            "browserUUID=${session.browserUuid}",
            "aesKeyLen=${session.aesKey.size}",
            "hmacKeyLen=${session.hmacKey.size}",
            "phone=${session.mobileDevice.sourceID}")
        // Upload the successful trace so we have a known-good baseline.
        com.textrcs.diag.LogUploader.upload(
            "pairing-success",
            com.textrcs.diag.PairingTrace.snapshot(),
        )
        // Start the receive long-poll service.
        com.textrcs.wake.ConnectionManager.triggerWake(applicationContext)

        mainHandler.post {
            showResult(buildString {
                append("Paired to Google Messages.\n\n")
                append("Browser UUID: ${session.browserUuid}\n")
                append("Tachyon token: ${session.tachyonAuthToken.size} bytes ")
                append("(TTL ${session.tokenTtlSeconds}s)\n")
                append("AES session key: ${session.aesKey.size} bytes\n")
                append("HMAC session key: ${session.hmacKey.size} bytes\n")
                append("Phone: sourceID=${session.mobileDevice.sourceID}\n\n")
                append("Session saved. Outgoing SMS will route to Google Messages.\n")
            })
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // UI helpers
    // ─────────────────────────────────────────────────────────────────────

    private fun showResult(text: String) {
        // Re-arm the connect button so a failed attempt can be retried cleanly
        // (it's hidden under the result panel now, but visible/enabled again if
        // the user navigates back to the intro).
        connectButton.isEnabled = true
        connectButton.visibility = View.VISIBLE
        connectButton.scaleX = 1f
        connectButton.scaleY = 1f
        connectButton.alpha = 1f
        introPanel.visibility = View.GONE
        webView.visibility = View.GONE
        emojiPanel.visibility = View.GONE
        resultPanel.visibility = View.VISIBLE
        resultText.text = text
    }

    private fun resId(type: String, name: String): Int =
        resources.getIdentifier(name, type, packageName)

    private fun startReceiveServiceCompat() {
        val intent = Intent(this, ReceiveService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}
