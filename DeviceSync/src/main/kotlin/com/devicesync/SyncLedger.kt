package com.devicesync

import android.content.Context
import com.lagradost.cloudstream3.utils.DataStoreHelper

/**
 * Remembers which ids this device knew about at the end of the last sync.
 * Anything that disappeared since then is a local deletion and gets a
 * tombstone, otherwise the next sync would resurrect it from the other device.
 *
 * Everything is scoped to the active CloudStream account. Without that prefix,
 * switching accounts would look like a mass deletion and the next sync would
 * wipe the other device's data.
 */
class SyncLedger(
    context: Context,
    account: String = DataStoreHelper.currentAccount,
) {

    companion object {
        private const val PREFS = "devicesync_ledger"
        private const val KEY_HISTORY = "known_history"
        private const val KEY_BOOKMARKS = "known_bookmarks"
        private const val KEY_HISTORY_TOMBSTONES = "history_tombstones"
        private const val KEY_BOOKMARK_TOMBSTONES = "bookmark_tombstones"
        private const val TOMBSTONE_TTL_MS = 180L * 24 * 60 * 60 * 1000
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val prefix = account.ifBlank { "0" }

    private fun key(name: String): String = "$prefix/$name"

    fun knownHistory(): Set<Int> = prefs.getStringSet(key(KEY_HISTORY), emptySet())
        .orEmpty()
        .mapNotNull { it.toIntOrNull() }
        .toSet()

    fun knownBookmarks(): Set<Int> = prefs.getStringSet(key(KEY_BOOKMARKS), emptySet())
        .orEmpty()
        .mapNotNull { it.toIntOrNull() }
        .toSet()

    fun historyTombstones(): List<Tombstone> = readTombstones(key(KEY_HISTORY_TOMBSTONES))

    fun bookmarkTombstones(): List<Tombstone> = readTombstones(key(KEY_BOOKMARK_TOMBSTONES))

    fun addHistoryTombstones(ids: Collection<Int>, time: Long) {
        if (ids.isEmpty()) return
        storeTombstones(key(KEY_HISTORY_TOMBSTONES), ids.map { Tombstone(it, time) })
    }

    fun addBookmarkTombstones(ids: Collection<Int>, time: Long) {
        if (ids.isEmpty()) return
        storeTombstones(key(KEY_BOOKMARK_TOMBSTONES), ids.map { Tombstone(it, time) })
    }

    fun storeHistoryTombstones(tombstones: Collection<Tombstone>) {
        storeTombstones(key(KEY_HISTORY_TOMBSTONES), tombstones)
    }

    fun storeBookmarkTombstones(tombstones: Collection<Tombstone>) {
        storeTombstones(key(KEY_BOOKMARK_TOMBSTONES), tombstones)
    }

    fun commit(historyIds: Set<Int>, bookmarkIds: Set<Int>) {
        prefs.edit()
            .putStringSet(key(KEY_HISTORY), historyIds.map { it.toString() }.toSet())
            .putStringSet(key(KEY_BOOKMARKS), bookmarkIds.map { it.toString() }.toSet())
            .apply()
    }

    /** Clears only this account's ledger, never the other profiles. */
    fun reset() {
        prefs.edit()
            .remove(key(KEY_HISTORY))
            .remove(key(KEY_BOOKMARKS))
            .remove(key(KEY_HISTORY_TOMBSTONES))
            .remove(key(KEY_BOOKMARK_TOMBSTONES))
            .apply()
    }

    private fun readTombstones(key: String): List<Tombstone> {
        val raw = prefs.getString(key, "") ?: return emptyList()
        if (raw.isBlank()) return emptyList()

        val cutoff = System.currentTimeMillis() - TOMBSTONE_TTL_MS
        return raw.split(';').mapNotNull { entry ->
            val id = entry.substringBefore(':', "").toIntOrNull() ?: return@mapNotNull null
            val time = entry.substringAfter(':', "").toLongOrNull() ?: return@mapNotNull null
            if (time < cutoff) null else Tombstone(id, time)
        }
    }

    private fun storeTombstones(key: String, incoming: Collection<Tombstone>) {
        if (incoming.isEmpty()) return

        val merged = readTombstones(key).associate { it.id to it.time }.toMutableMap()
        incoming.forEach { tomb ->
            merged[tomb.id] = maxOf(merged[tomb.id] ?: 0L, tomb.time)
        }

        val encoded = merged.entries.joinToString(";") { "${it.key}:${it.value}" }
        prefs.edit().putString(key, encoded).apply()
    }
}
