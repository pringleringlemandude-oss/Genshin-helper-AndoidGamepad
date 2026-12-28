package com.genshinhelper.odin.overlay

import android.content.Context
import com.genshinhelper.odin.cloud.AccountProfile
import com.genshinhelper.odin.cloud.AccountProfileStore
import java.util.concurrent.ConcurrentHashMap

/**
 * Local persistent cache of collected pin IDs on your Odin 2 Pro, scoped per active account
 * profile (`Main` vs `Alt`). Stays in sync with HoYoLAB Cloud when signed in and works offline.
 */
class CollectedPinsStore(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val collected: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        reloadFromDisk()
    }

    private fun activeKey(): String {
        return if (AccountProfileStore.active(context) == AccountProfile.ALT) {
            KEY_COLLECTED_ALT
        } else {
            KEY_COLLECTED
        }
    }

    fun reloadFromDisk() {
        val saved = prefs.getStringSet(activeKey(), emptySet()) ?: emptySet()
        collected.clear()
        collected.addAll(saved)
    }

    fun isCollected(pinId: String): Boolean = collected.contains(pinId)

    fun markCollected(pinId: String) {
        if (collected.add(pinId)) {
            persist()
        }
    }

    fun unmark(pinId: String) {
        if (collected.remove(pinId)) {
            persist()
        }
    }

    fun mergeAll(pinIds: Collection<String>) {
        if (pinIds.isEmpty()) return
        if (collected.addAll(pinIds)) {
            persist()
        }
    }

    fun replaceAll(pinIds: Collection<String>) {
        collected.clear()
        collected.addAll(pinIds)
        persist()
    }

    fun clearAll() {
        collected.clear()
        persist()
    }

    fun count(): Int = collected.size

    fun allIdsCsv(): String = collected.joinToString(",")

    private fun persist() {
        prefs.edit().putStringSet(activeKey(), HashSet(collected)).apply()
    }

    companion object {
        private const val PREFS_NAME = "genshin_helper_odin_pins"
        private const val KEY_COLLECTED = "collected_pin_ids"
        private const val KEY_COLLECTED_ALT = "collected_pin_ids_alt"
    }
}
