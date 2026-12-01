package dev.hyperears.runtime

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.hyperears.hook.ModuleLog
import dev.hyperears.hook.maskBluetoothAddress
import dev.hyperears.settings.MAX_STATUS_ICON_DELAY_MS
import dev.hyperears.settings.MIN_STATUS_ICON_DELAY_MS
import java.lang.reflect.Method

/**
 * Lights the platform `wireless_headset` status-bar slot for an accepted third-party headset.
 *
 * This class does not inject or hook SystemUI. It calls the public platform StatusBarManager
 * service from the already-injected Bluetooth process, exactly as the native headset owner does.
 * The `com.android.bluetooth` scope is already required by the module.
 *
 * MIUI recomputes status-bar icon visibility during the first seconds of an A2DP connection. A
 * show issued in that window is immediately overwritten, so each accepted session arms exactly
 * one bounded, cancellable deadline at a user-configurable delay (default 3 s) and nothing is
 * re-armed afterwards. Every lifecycle end (disconnect, pause, disable, process destroy) cancels
 * the pending deadline at once, keeping this outside the project's timed-polling rule.
 *
 * Acceptance by [EarbudConnectionManager.registerDevice] is the headset proof, so no device-name
 * or colour special-casing is performed here.
 */
internal class StatusBarHeadsetIcon(
    context: Context,
) {
    private val appContext: Context = context.applicationContext ?: context
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var enabled: Boolean = false

    @Volatile
    private var revealDelayMs: Long = DEFAULT_REVEAL_DELAY_MS

    /** Address whose slot we own, whether still pending or already lit. */
    private var pendingAddress: String? = null

    /** Whether the deadline already fired and the slot was lit, so hide must extinguish it. */
    private var revealed: Boolean = false

    /** Last accepted device address, retained so a mid-session enable can re-arm. */
    private var connectedAddress: String? = null

    private val statusBar: Any? by lazy {
        runCatching { appContext.getSystemService(STATUS_BAR_SERVICE) }.getOrNull()
    }

    private val showMethod: Method? by lazy { resolveShowMethod() }

    private val threeArgument: Boolean by lazy {
        showMethod?.parameterTypes?.size == 3
    }

    private val reveal = Runnable {
        if (!shouldShow()) return@Runnable
        apply(true)
        revealed = true
        ModuleLog.debug(COMPONENT) {
            "icon revealed after ${revealDelayMs}ms address=${maskBluetoothAddress(pendingAddress)}"
        }
    }

    /** Enables or disables the feature; disabling also extinguishes a slot we own. */
    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        if (!value) {
            cancelAndHide()
        } else {
            connectedAddress?.let(::scheduleShow)
        }
    }

    /**
     * Updates the user-configured delay. If a show is still pending (not yet lit), re-arm it with
     * the new delay so the change takes effect without waiting for the next connection. Once the
     * icon is lit, a delay change never re-triggers a show.
     */
    fun setDelayMs(value: Int) {
        val next = value.coerceIn(MIN_STATUS_ICON_DELAY_MS, MAX_STATUS_ICON_DELAY_MS).toLong()
        if (revealDelayMs == next) return
        revealDelayMs = next
        if (pendingAddress != null && !revealed) {
            handler.removeCallbacks(reveal)
            handler.postDelayed(reveal, revealDelayMs)
        }
        ModuleLog.debug(COMPONENT) { "icon delay set to ${revealDelayMs}ms" }
    }

    /**
     * Arms a single deferred show for a device the Adapter registry accepted.
     * [address] is only used to scope ownership; the slot itself is process-wide.
     */
    fun scheduleShow(address: String?) {
        if (address.isNullOrBlank()) return
        connectedAddress = address
        if (!enabled) return
        handler.removeCallbacks(reveal)
        pendingAddress = address
        revealed = false
        handler.postDelayed(reveal, revealDelayMs)
        ModuleLog.debug(COMPONENT) {
            "icon scheduled in ${revealDelayMs}ms address=${maskBluetoothAddress(address)}"
        }
    }

    /**
     * Cancels any pending deadline and extinguishes the slot we own, but keeps the accepted
     * address so re-enabling mid-session can re-arm. Used for pause/disable and process destroy.
     */
    fun cancelAndHide() {
        hideNow()
    }

    /**
     * Real profile teardown: cancels and also forgets the device, so no later enable can re-arm
     * for a headset that is no longer connected.
     */
    fun onDeviceDisconnected() {
        hideNow()
        connectedAddress = null
    }

    private fun hideNow() {
        handler.removeCallbacks(reveal)
        if (pendingAddress != null) {
            if (revealed) apply(false)
            pendingAddress = null
            revealed = false
        }
    }

    private fun shouldShow(): Boolean = enabled && !pendingAddress.isNullOrBlank()

    @SuppressLint("MissingPermission")
    private fun apply(visible: Boolean) {
        val bar = statusBar ?: return
        val method = showMethod ?: return
        runCatching {
            if (threeArgument) method.invoke(bar, *arrayOf<Any?>(SLOT, null, visible))
            else method.invoke(bar, SLOT, visible)
            ModuleLog.debug(COMPONENT) { "setIconVisibility($SLOT, $visible) done" }
        }.onFailure { error ->
            ModuleLog.warn(COMPONENT, "setIconVisibility unavailable", error)
        }
    }

    /**
     * Resolves the stable AOSP StatusBarManager entry by exact signature, with a fixed fallback
     * for the three-argument (with description) variant. This is neither an obfuscated-ROM name
     * guess nor a signature scan: both candidates are hard-coded public framework signatures,
     * searched up the class hierarchy just like the project's own [getObjectField] helper.
     */
    private fun resolveShowMethod(): Method? {
        val bar = statusBar ?: return null
        return findExact(bar, SLOT_TYPE, BOOL_TYPE)
            ?: findExact(bar, SLOT_TYPE, DESC_TYPE, BOOL_TYPE)
    }

    private fun findExact(receiver: Any, vararg types: Class<*>): Method? {
        var type: Class<*>? = receiver.javaClass
        while (type != null) {
            val method = runCatching { type.getDeclaredMethod("setIconVisibility", *types) }
                .getOrNull()
            if (method != null) return method.apply { isAccessible = true }
            type = type.superclass
        }
        return null
    }

    private companion object {
        const val COMPONENT = "StatusBarHeadsetIcon"
        const val STATUS_BAR_SERVICE = "statusbar"
        const val SLOT = "wireless_headset"

        // Default measured on HyperOS 4 / Android 17; users can tune it from the settings UI.
        const val DEFAULT_REVEAL_DELAY_MS = 3_000L

        val SLOT_TYPE: Class<*> = String::class.java
        val DESC_TYPE: Class<*> = String::class.java
        val BOOL_TYPE: Class<*> = java.lang.Boolean.TYPE
    }
}
