package com.textrcs.control

/**
 * Hooks — inert remote-control shim for the Fossify Messages RCS integration.
 *
 * WHAT IT IS: a drop-in replacement for TextRCS's `com.textrcs.control.Hooks`
 * object. In the original TextRCS (Textra) build, Hooks let a remote config
 * server toggle/skip/override behaviour at runtime for debugging. In the
 * SHIPPING build that machinery is INERT — every `shouldSkip` returns false
 * and every `overrideX` returns the caller's default. This stub keeps the
 * exact public API the copied glue (`RustBridge`, `IncomingMessageHandler`,
 * `SendManager`, `ReceiveService`, `PairingActivity`) calls, so those files
 * compile unchanged, while being functionally identical to the inert shipping
 * behaviour — no remote-control server, no dependency on the control/ package.
 *
 * WHY a stub instead of the original: the original Hooks pulled in the whole
 * `control/ package` remote-config/RemoteControlProvider stack (a debug server
 * channel we deliberately do NOT ship in Fossify). Replacing it with this
 * behaviour-preserving stub keeps the integration in scope.
 *
 * STATUS: compile-only shim; no runtime behaviour to verify (it is a no-op).
 */
object Hooks {

    /** Diagnostic: hooks that have been consulted (name → last-seen millis). Always empty here. */
    fun seenHooks(): Map<String, Long> = emptyMap()

    /** No-op in the shipping build. */
    fun mark(name: String) {}

    /** Inert: never skip. */
    fun shouldSkip(name: String, ctx: Map<String, Any?> = emptyMap()): Boolean = false

    fun overrideInt(name: String, default: Int, ctx: Map<String, Any?> = emptyMap()): Int = default
    fun overrideLong(name: String, default: Long, ctx: Map<String, Any?> = emptyMap()): Long = default
    fun overrideDouble(name: String, default: Double, ctx: Map<String, Any?> = emptyMap()): Double = default
    fun overrideBool(name: String, default: Boolean, ctx: Map<String, Any?> = emptyMap()): Boolean = default
    fun overrideString(name: String, default: String, ctx: Map<String, Any?> = emptyMap()): String = default
    fun overrideBytes(name: String, default: ByteArray, ctx: Map<String, Any?> = emptyMap()): ByteArray = default
}
