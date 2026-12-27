package com.genshinhelper.odin.input

import android.content.Context
import android.view.KeyEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class KeyBinding(
    val keyCode: Int = KeyEvent.KEYCODE_UNKNOWN,
    val scanCode: Int = 0,
) {
    val isBound: Boolean
        get() = keyCode != KeyEvent.KEYCODE_UNKNOWN || scanCode > 0

    fun matches(event: KeyEvent): Boolean {
        if (!isBound) return false
        return if (keyCode != KeyEvent.KEYCODE_UNKNOWN) {
            event.keyCode == keyCode && (scanCode <= 0 || event.scanCode == 0 || event.scanCode == scanCode)
        } else {
            scanCode > 0 && event.scanCode == scanCode
        }
    }

    fun formatLabel(): String {
        if (!isBound) return "Not set"
        return if (keyCode != KeyEvent.KEYCODE_UNKNOWN) {
            val name = KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
            if (scanCode > 0) "$name (sc:$scanCode)" else name
        } else {
            "ScanCode #$scanCode"
        }
    }
}

enum class LearnTarget {
    NONE,
    MARK_DONE_M1,
    NEXT_PIN_M2,
}

/**
 * Persists user-recorded Odin 2 Pro M1 (Mark Done) and M2 (Next Pin) hardware key bindings.
 * Supports matching by both Android `keyCode` and raw Linux `scanCode` so firmware-custom
 * back paddles work reliably even when Android reports `KEYCODE_UNKNOWN`.
 */
object HotkeyConfig {
    private const val PREFS_NAME = "genshin_helper_odin_hotkeys"
    private const val KEY_M1_CODE = "m1_key_code"
    private const val KEY_M1_SCAN = "m1_scan_code"
    private const val KEY_M2_CODE = "m2_key_code"
    private const val KEY_M2_SCAN = "m2_scan_code"
    private const val KEY_UPSTREAM_CHORDS = "upstream_chords_enabled"

    val m1MarkDone = AtomicReference(KeyBinding())
    val m2NextPin = AtomicReference(KeyBinding())
    val upstreamChordsEnabled = AtomicBoolean(true)
    val learningTarget = AtomicReference(LearnTarget.NONE)

    @Volatile
    var onLearnCompleted: ((LearnTarget, KeyBinding) -> Unit)? = null

    fun load(context: Context) {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Defaults verified on AYN Odin 2 Pro: M1 = BUTTON_C (98, sc:306), M2 = BUTTON_Z (101, sc:309)
        m1MarkDone.set(
            KeyBinding(
                keyCode = p.getInt(KEY_M1_CODE, KeyEvent.KEYCODE_BUTTON_C),
                scanCode = p.getInt(KEY_M1_SCAN, 306),
            ),
        )
        m2NextPin.set(
            KeyBinding(
                keyCode = p.getInt(KEY_M2_CODE, KeyEvent.KEYCODE_BUTTON_Z),
                scanCode = p.getInt(KEY_M2_SCAN, 309),
            ),
        )
        upstreamChordsEnabled.set(p.getBoolean(KEY_UPSTREAM_CHORDS, true))
    }

    fun setUpstreamChordsEnabled(context: Context, enabled: Boolean) {
        upstreamChordsEnabled.set(enabled)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_UPSTREAM_CHORDS, enabled)
            .apply()
    }

    fun saveM1(context: Context, binding: KeyBinding) {
        m1MarkDone.set(binding)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_M1_CODE, binding.keyCode)
            .putInt(KEY_M1_SCAN, binding.scanCode)
            .apply()
    }

    fun saveM2(context: Context, binding: KeyBinding) {
        m2NextPin.set(binding)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_M2_CODE, binding.keyCode)
            .putInt(KEY_M2_SCAN, binding.scanCode)
            .apply()
    }

    fun clearAll(context: Context) {
        saveM1(context, KeyBinding())
        saveM2(context, KeyBinding())
    }

    fun tryCaptureForLearning(context: Context, event: KeyEvent): Boolean {
        val target = learningTarget.get()
        if (target == LearnTarget.NONE) return false
        if (event.action != KeyEvent.ACTION_DOWN) return true
        // Never accidentally bind Power or Home
        if (event.keyCode == KeyEvent.KEYCODE_POWER || event.keyCode == KeyEvent.KEYCODE_HOME) {
            return false
        }
        val binding = KeyBinding(keyCode = event.keyCode, scanCode = event.scanCode)
        if (!binding.isBound) return false

        learningTarget.set(LearnTarget.NONE)
        when (target) {
            LearnTarget.MARK_DONE_M1 -> saveM1(context, binding)
            LearnTarget.NEXT_PIN_M2 -> saveM2(context, binding)
            LearnTarget.NONE -> {}
        }
        onLearnCompleted?.invoke(target, binding)
        return true
    }
}
