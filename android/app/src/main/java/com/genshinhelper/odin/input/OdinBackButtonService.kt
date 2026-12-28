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
import com.genshinhelper.odin.capture.SessionLogger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Passive, key-only AccessibilityService for Android gamepads & AYN Odin 2 Pro rear paddles.
 *
 * Supports TWO non-conflicting input styles side by side:
 * 1. Dedicated single-button paddles (Odin 2 defaults: M1 `BUTTON_C` = Mark Done, M2 `BUTTON_Z` = Next Pin)
 * 2. Upstream `gh-core::gamepad` hold-chords (works on ANY Xbox/PlayStation/GameSir/Backbone controller):
 *    - `R3 + X`  -> Mark pin done (`nav_mark`)
 *    - `R3 + B`  -> Undo last mark (`nav_undo`)
 *    - `R3 + RB` -> Next pin (`nav_next`)
 *    - `R3 + Y`  -> Collapse / expand Mini Guide (`nav_guide`)
 *    - `L3 + RB` -> Toggle Small Map (`radar_toggle`)
 *    - `L3 + LB` -> Toggle all overlays (`nav_toggle`)
 *
 * Strict safety invariants:
 * - `canRetrieveWindowContent = false` (never reads game UI hierarchy)
 * - `canPerformGestures = false` (never injects touches or game inputs)
 * - All normal gameplay buttons return `false` immediately so Genshin receives them untouched.
 */
class OdinBackButtonService : AccessibilityService() {

    private var lastTriggerMs: Long = 0L
    private val heldKeys = HashSet<Int>()
    private val consumedChordTriggers = HashSet<Int>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo?.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
        HotkeyConfig.load(this)
        isServiceConnected.set(true)
        Log.i(
            TAG,
            "OdinBackButtonService connected (M1=${HotkeyConfig.m1MarkDone.get().formatLabel()}, " +
                "M2=${HotkeyConfig.m2NextPin.get().formatLabel()}, chords=${HotkeyConfig.upstreamChordsEnabled.get()})",
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally unused: this service only listens for controller key events.
    }

    override fun onInterrupt() {
        heldKeys.clear()
        consumedChordTriggers.clear()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        // 1. Key-learning mode in MainActivity
        if (HotkeyConfig.learningTarget.get() != LearnTarget.NONE) {
            return HotkeyConfig.tryCaptureForLearning(this, event)
        }

        // 2. When our overlay isn't running, clear held state and pass every key untouched.
        if (!CaptureState.isRunning.get()) {
            if (heldKeys.isNotEmpty()) heldKeys.clear()
            if (consumedChordTriggers.isNotEmpty()) consumedChordTriggers.clear()
            return false
        }

        // 3. Dedicated single-button Odin 2 M1 / M2 paddles
        val m1 = HotkeyConfig.m1MarkDone.get()
        val m2 = HotkeyConfig.m2NextPin.get()
        val isM1 = m1.matches(event)
        val isM2 = !isM1 && m2.matches(event)
        if (isM1 || isM2) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val action = if (isM1) {
                    Log.i(TAG, "M1 pressed -> Mark current pin done")
                    SessionLogger.log(this, "KEY", "M1 -> MARK_CURRENT_PIN")
                    ScreenCaptureService.ACTION_MARK_CURRENT_PIN
                } else {
                    Log.i(TAG, "M2 pressed -> Next pin")
                    SessionLogger.log(this, "KEY", "M2 -> NEXT_PIN")
                    ScreenCaptureService.ACTION_NEXT_PIN
                }
                dispatchThrottledAction(action)
            }
            return true
        }

        // 4. Optional Upstream Gamepad Chords (R3 / L3 modifier holds)
        if (!HotkeyConfig.upstreamChordsEnabled.get()) {
            return false
        }

        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_UP) {
            heldKeys.remove(code)
            if (consumedChordTriggers.remove(code)) {
                return true
            }
            return false
        }

        if (event.action != KeyEvent.ACTION_DOWN) {
            return false
        }

        // Track modifier state (R3 / L3 still return false so normal camera/stick behavior is untouched)
        if (code == KeyEvent.KEYCODE_BUTTON_THUMBR || code == KeyEvent.KEYCODE_BUTTON_THUMBL) {
            heldKeys.add(code)
            return false
        }

        val r3Held = heldKeys.contains(KeyEvent.KEYCODE_BUTTON_THUMBR)
        val l3Held = heldKeys.contains(KeyEvent.KEYCODE_BUTTON_THUMBL)
        if (!r3Held && !l3Held) {
            return false
        }

        val chordAction = resolveUpstreamChord(r3Held, l3Held, code) ?: return false
        if (event.repeatCount == 0) {
            val msg = "Chord -> ${chordAction.substringAfterLast('.')} (key=$code, r3=$r3Held, l3=$l3Held)"
            Log.i(TAG, msg)
            SessionLogger.log(this, "KEY", msg)
            dispatchThrottledAction(chordAction)
        }
        consumedChordTriggers.add(code)
        return true
    }

    private fun resolveUpstreamChord(r3Held: Boolean, l3Held: Boolean, triggerCode: Int): String? {
        // Avoid `Y` (Elemental Burst) on all chords so a mistimed release never wastes Burst!
        if (r3Held) {
            return when (triggerCode) {
                KeyEvent.KEYCODE_BUTTON_X -> ScreenCaptureService.ACTION_MARK_CURRENT_PIN
                KeyEvent.KEYCODE_BUTTON_B -> ScreenCaptureService.ACTION_UNDO_LAST_MARK
                KeyEvent.KEYCODE_BUTTON_R1 -> ScreenCaptureService.ACTION_NEXT_PIN
                KeyEvent.KEYCODE_BUTTON_L1 -> ScreenCaptureService.ACTION_LOCK_TARGET
                KeyEvent.KEYCODE_BUTTON_A -> ScreenCaptureService.ACTION_NEXT_TIP
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN -> ScreenCaptureService.ACTION_CYCLE_FLOOR
                else -> null
            }
        }
        if (l3Held) {
            return when (triggerCode) {
                KeyEvent.KEYCODE_BUTTON_R1 -> ScreenCaptureService.ACTION_TOGGLE_SMALL_MAP
                KeyEvent.KEYCODE_BUTTON_L1 -> ScreenCaptureService.ACTION_TOGGLE_OVERLAYS
                KeyEvent.KEYCODE_BUTTON_A -> ScreenCaptureService.ACTION_CYCLE_FLOOR
                KeyEvent.KEYCODE_BUTTON_B -> ScreenCaptureService.ACTION_TOGGLE_GUIDE
                KeyEvent.KEYCODE_BUTTON_X -> ScreenCaptureService.ACTION_DETOUR_OR_CLEAR_LOCK
                else -> null
            }
        }
        return null
    }

    private fun dispatchThrottledAction(action: String) {
        val now = System.currentTimeMillis()
        if (now - lastTriggerMs < DEBOUNCE_MS) return
        lastTriggerMs = now
        try {
            startService(Intent(this, ScreenCaptureService::class.java).setAction(action))
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to dispatch hotkey action $action: ${t.message}")
        }
    }

    override fun onDestroy() {
        isServiceConnected.set(false)
        heldKeys.clear()
        consumedChordTriggers.clear()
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
