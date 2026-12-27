package com.genshinhelper.odin.overlay

import android.content.Context

/**
 * Persists the user's selected HoYoLAB pin filter mode and custom chosen pin label IDs
 * (e.g. specific Oculi, Chests, Seelies, Time Trials, Local Specialties, etc.).
 */
object PinFilterStore {
    private const val PREFS_NAME = "genshin_helper_odin_pin_filter"
    private const val KEY_MODE = "filter_mode"
    private const val KEY_CUSTOM_IDS = "custom_label_ids"

    const val MODE_CUSTOM = "custom"
    const val MODE_ALL = "all"
    const val MODE_OCULUS = "oculus"
    const val MODE_CHESTS = "chests"
    const val MODE_PUZZLES = "puzzles"
    const val MODE_WAYPOINTS = "waypoints"

    fun getMode(context: Context): String {
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MODE, MODE_ALL)
            .orEmpty()
        return if (saved.isBlank()) MODE_ALL else saved
    }

    fun setMode(context: Context, mode: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode)
            .apply()
    }

    fun getCustomIds(context: Context): Set<Int> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_CUSTOM_IDS, emptySet())
            ?: emptySet()
        return raw.mapNotNull { it.toIntOrNull() }.toSet()
    }

    fun setCustomIds(context: Context, ids: Set<Int>, activateCustom: Boolean = true) {
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_CUSTOM_IDS, ids.map { it.toString() }.toSet())
        if (activateCustom && ids.isNotEmpty()) {
            editor.putString(KEY_MODE, MODE_CUSTOM)
        }
        editor.apply()
    }

    /** Returns the filter string understood by Rust `nativeQueryNearbyPins`. */
    fun activeRustFilter(context: Context): String {
        val mode = getMode(context)
        if (mode == MODE_CUSTOM) {
            val ids = getCustomIds(context)
            if (ids.isNotEmpty()) {
                return "ids:${ids.sorted().joinToString(",")}"
            }
            return MODE_ALL
        }
        return mode
    }

    /** Short badge label shown on the Small Map header button. */
    fun activeShortLabel(context: Context): String {
        return when (getMode(context)) {
            MODE_CUSTOM -> {
                val n = getCustomIds(context).size
                if (n > 0) "Pick($n)" else "All"
            }

            MODE_OCULUS -> "Oculi"
            MODE_CHESTS -> "Chest"
            MODE_PUZZLES -> "Puz"
            MODE_WAYPOINTS -> "TP"
            else -> "All"
        }
    }

    /** Cycles through the quick modes (including Custom when the user has picked pins). */
    fun cycleNextMode(context: Context): String {
        val hasCustom = getCustomIds(context).isNotEmpty()
        val modes = buildList {
            if (hasCustom) add(MODE_CUSTOM)
            add(MODE_ALL)
            add(MODE_OCULUS)
            add(MODE_CHESTS)
            add(MODE_PUZZLES)
            add(MODE_WAYPOINTS)
        }
        val cur = getMode(context)
        val idx = modes.indexOf(cur)
        val next = modes[(idx + 1) % modes.size]
        setMode(context, next)
        return next
    }
}
