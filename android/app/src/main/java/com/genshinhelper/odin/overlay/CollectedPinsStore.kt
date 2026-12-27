package com.genshinhelper.odin.overlay

import android.content.Context
import java.util.concurrent.ConcurrentHashMap

/**
 * Local persistent cache of collected pin IDs on your Odin 2 Pro.
 * Automatically stays in sync with HoYoLAB Cloud when signed in, and continues working offline.
 */
class CollectedPinsStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val collected: MutableSet<String> = ConcurrentHashMap.newKeySet()

    init {
        reloadFromDisk()
    }

    fun reloadFromDisk() {
        val saved = prefs.getStringSet(KEY_COLLECTED, emptySet()) ?: emptySet()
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

    private fun persist() {
        prefs.edit().putStringSet(KEY_COLLECTED, HashSet(collected)).apply()
    }

    companion object {
        private const val PREFS_NAME = "genshin_helper_odin_pins"
        private const val KEY_COLLECTED = "collected_pin_ids"
    }
}
