package com.genshinhelper.odin.cloud

import android.content.Context

enum class AccountProfile(val id: String, val label: String) {
    MAIN("main", "Main"),
    ALT("alt", "Alt"),
}

/**
 * Persists the active Genshin account profile (`Main` vs `Alt`).
 *
 * Each profile stores its own independent HoYoLAB Cloud session cookie and its own local
 * collected-pins cache, so switching between Main and Alt takes 1 tap without losing marks
 * or having to re-sign in.
 */
object AccountProfileStore {
    private const val PREFS_NAME = "genshin_helper_odin_profile"
    private const val KEY_ACTIVE = "active_profile"

    fun active(context: Context): AccountProfile {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE, AccountProfile.MAIN.id)
        return if (raw == AccountProfile.ALT.id) AccountProfile.ALT else AccountProfile.MAIN
    }

    fun setActive(context: Context, profile: AccountProfile) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE, profile.id)
            .apply()
    }
}
