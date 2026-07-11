package com.textrcs.bridge

import android.content.Context

/**
 * AppRef — holds the application Context for the RCS store adapter.
 *
 * TextraDbBridge's 1:1/group/outgoing text writers take no Context argument
 * (their signatures are fixed by the reusable glue), so they read the app
 * Context from here. Initialised once at process start (App.onCreate /
 * an early ContentProvider) via [init]. Null until then → those writers no-op.
 */
object AppRef {
    @Volatile
    @JvmStatic
    var context: Context? = null

    @JvmStatic
    fun init(ctx: Context) { context = ctx.applicationContext }
}
