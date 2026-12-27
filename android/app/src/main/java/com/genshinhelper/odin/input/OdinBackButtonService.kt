package com.genshinhelper.odin.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.genshinhelper.odin.capture.CaptureState
import com.genshinhelper.odin.capture.ScreenCaptureService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Passive, key-only AccessibilityService for AYN Odin 2 Pro M1 / M2 back paddles.
 *
 * Strict safety invariants:
 * - `canRetrieveWindowContent = false` (never reads game UI hierarchy)
 * - `canPerformGestures = false` (never injects taps or swipes)
 * - Only intercepts the two user-bound keys while the Genshin Helper overlay is active;
 *   every other controller button returns `false` immediately so Genshin receives it untouched.
 */
class OdinBackButtonService : AccessibilityService() {

    private var lastTriggerMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo?.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
        HotkeyConfig.load(this)
        isServiceConnected.set(true)
        Log.i(TAG, "OdinBackButtonService connected (M1=${HotkeyConfig.m1MarkDone.get().formatLabel()}, M2=${HotkeyConfig.m2NextPin.get().formatLabel()})")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally unused: this service only listens for M1/M2 hardware keys.
    }

    override fun onInterrupt() {
        // Nothing to interrupt.
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        // 1. If MainActivity is currently recording M1 or M2, capture the pressed hardware button.
        if (HotkeyConfig.learningTarget.get() != LearnTarget.NONE) {
            return HotkeyConfig.tryCaptureForLearning(this, event)
        }

        // 2. When our overlay isn't running, let every key pass through untouched to Android/other games.
        if (!CaptureState.isRunning.get()) {
            return false
        }

        val m1 = HotkeyConfig.m1MarkDone.get()
        val m2 = HotkeyConfig.m2NextPin.get()
        val isM1 = m1.matches(event)
        val isM2 = !isM1 && m2.matches(event)
        if (!isM1 && !isM2) {
            return false
        }

        // Consume both ACTION_DOWN and ACTION_UP so Genshin doesn't see a stray press;
        // fire the action once on initial ACTION_DOWN (ignoring key repeat).
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val now = System.currentTimeMillis()
            if (now - lastTriggerMs >= DEBOUNCE_MS) {
                lastTriggerMs = now
                val action = if (isM1) {
                    Log.i(TAG, "M1 pressed -> Mark current pin done")
                    ScreenCaptureService.ACTION_MARK_CURRENT_PIN
                } else {
                    Log.i(TAG, "M2 pressed -> Next pin")
                    ScreenCaptureService.ACTION_NEXT_PIN
                }
                try {
                    startService(Intent(this, ScreenCaptureService::class.java).setAction(action))
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to dispatch hotkey action $action: ${t.message}")
                }
            }
        }
        return true
    }

    override fun onDestroy() {
        isServiceConnected.set(false)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GenshinHotkeys"
        private const val DEBOUNCE_MS = 180L

        val isServiceConnected = AtomicBoolean(false)

        fun isEnabledInSettings(context: Context): Boolean {
            if (isServiceConnected.get()) return true
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            return enabled.contains("${context.packageName}/${OdinBackButtonService::class.java.name}") ||
                enabled.contains("${context.packageName}/.input.OdinBackButtonService")
        }
    }
}
