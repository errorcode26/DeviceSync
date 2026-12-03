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
        private const val KEY_HISTORY_TIMES = "known_history_times"
        private const val KEY_BOOKMARK_TIMES = "known_bookmark_times"
        private const val KEY_RAW_HISTORY_TIMES = "raw_history_times"
        private const val KEY_RAW_BOOKMARK_TIMES = "raw_bookmark_times"
        private const val KEY_WATCHED_TIMES = "known_watched_times"
        private const val KEY_HISTORY_TOMBSTONES = "history_tombstones"
        private const val KEY_BOOKMARK_TOMBSTONES = "bookmark_tombstones"
        private const val KEY_WATCHED_TOMBSTONES = "watched_tombstones"
        private const val KEY_APPLY_IN_PROGRESS = "apply_in_progress"
        private const val KEY_PLUGINS_INIT = "global_plugins_initialized"
        private const val KEY_REPOS_INIT = "global_repos_initialized"
        private const val KEY_PLUGIN_TIMES = "global_known_plugins"
        private const val KEY_REPO_TIMES = "global_known_repos"
        private const val KEY_PLUGIN_TOMBSTONES = "global_plugin_tombstones"
        private const val KEY_REPO_TOMBSTONES = "global_repo_tombstones"
        private const val KEY_SETTINGS_INIT = "global_settings_initialized"
        private const val KEY_SETTING_TIMES = "global_known_setting_times"
        private const val KEY_SETTING_HASHES = "global_known_setting_hashes"
        private const val KEY_SETTING_TOMBSTONES = "global_setting_tombstones"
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

    fun historyTimes(): Map<Int, Long> = readIdTimeMap(key(KEY_HISTORY_TIMES), minTime = 0L)

    fun bookmarkTimes(): Map<Int, Long> = readIdTimeMap(key(KEY_BOOKMARK_TIMES), minTime = 0L)

    fun rawHistoryTimes(): Map<Int, Long> = readIdTimeMap(key(KEY_RAW_HISTORY_TIMES), minTime = 0L)

    fun rawBookmarkTimes(): Map<Int, Long> = readIdTimeMap(key(KEY_RAW_BOOKMARK_TIMES), minTime = 0L)

    fun setHistoryTimes(times: Map<Int, Long>) {
        writeIdTimeMap(key(KEY_HISTORY_TIMES), times)
    }

    fun setBookmarkTimes(times: Map<Int, Long>) {
        writeIdTimeMap(key(KEY_BOOKMARK_TIMES), times)
    }

    fun setRawHistoryTimes(times: Map<Int, Long>) {
        writeIdTimeMap(key(KEY_RAW_HISTORY_TIMES), times)
    }

    fun setRawBookmarkTimes(times: Map<Int, Long>) {
        writeIdTimeMap(key(KEY_RAW_BOOKMARK_TIMES), times)
    }

    fun markApplyInProgress() {
        prefs.edit().putBoolean(key(KEY_APPLY_IN_PROGRESS), true).apply()
    }

    fun clearApplyInProgress() {
        prefs.edit().remove(key(KEY_APPLY_IN_PROGRESS)).apply()
    }

    fun wasApplyInterrupted(): Boolean = prefs.getBoolean(key(KEY_APPLY_IN_PROGRESS), false)

    fun watchedTimes(): Map<Int, Long> = readIdTimeMap(key(KEY_WATCHED_TIMES), minTime = 0L)

    fun watchedTombstones(): List<Tombstone> = readTombstones(key(KEY_WATCHED_TOMBSTONES))

    fun setWatchedTimes(times: Map<Int, Long>) {
        writeIdTimeMap(key(KEY_WATCHED_TIMES), times)
    }

    fun recordWatched(entries: Collection<WatchedEpisodeRecord>) {
        if (entries.isEmpty()) return
        val merged = watchedTimes().toMutableMap()
        entries.forEach { merged[it.id] = maxOf(merged[it.id] ?: 0L, it.updatedAt) }
        setWatchedTimes(merged)
        removeWatchedTombstones(entries.map { it.id })
    }

    fun forgetWatched(ids: Collection<Int>) {
        if (ids.isEmpty()) return
        val updated = watchedTimes().toMutableMap()
        var changed = false
        ids.forEach { if (updated.remove(it) != null) changed = true }
        if (changed) setWatchedTimes(updated)
    }

    fun storeHistoryTombstones(tombstones: Collection<Tombstone>) {
        storeTombstones(key(KEY_HISTORY_TOMBSTONES), tombstones)
    }

    fun storeBookmarkTombstones(tombstones: Collection<Tombstone>) {
        storeTombstones(key(KEY_BOOKMARK_TOMBSTONES), tombstones)
    }

    fun storeWatchedTombstones(tombstones: Collection<Tombstone>) {
        storeTombstones(key(KEY_WATCHED_TOMBSTONES), tombstones)
    }

    fun removeHistoryTombstones(ids: Collection<Int>) {
        removeTombstones(key(KEY_HISTORY_TOMBSTONES), ids)
    }

    fun removeBookmarkTombstones(ids: Collection<Int>) {
        removeTombstones(key(KEY_BOOKMARK_TOMBSTONES), ids)
    }

    fun removeWatchedTombstones(ids: Collection<Int>) {
        removeTombstones(key(KEY_WATCHED_TOMBSTONES), ids)
    }

    private fun removeTombstones(prefKey: String, ids: Collection<Int>) {
        if (ids.isEmpty()) return
        val toRemove = ids.toSet()
        val remaining = readIdTimeMap(prefKey, minTime = SyncClock.nowUtcMs() - TOMBSTONE_TTL_MS)
            .filterKeys { it !in toRemove }
        writeIdTimeMap(prefKey, remaining)
    }

    fun commit(historyIds: Set<Int>, bookmarkIds: Set<Int>) {
        prefs.edit()
            .putStringSet(key(KEY_HISTORY), historyIds.map { it.toString() }.toSet())
            .putStringSet(key(KEY_BOOKMARKS), bookmarkIds.map { it.toString() }.toSet())
            .apply()
    }

    fun commitWithTimes(
        historyTimes: Map<Int, Long>,
        bookmarkTimes: Map<Int, Long>,
        rawHistoryTimes: Map<Int, Long> = historyTimes,
        rawBookmarkTimes: Map<Int, Long> = bookmarkTimes,
    ) {
        commit(historyTimes.keys, bookmarkTimes.keys)
        setHistoryTimes(historyTimes)
        setBookmarkTimes(bookmarkTimes)
        setRawHistoryTimes(rawHistoryTimes)
        setRawBookmarkTimes(rawBookmarkTimes)
    }

    // Plugins and repositories belong to the CloudStream install globally, not to one profile.
    fun hasPluginBaseline(): Boolean = prefs.getBoolean(KEY_PLUGINS_INIT, false)

    fun markPluginBaseline() {
        prefs.edit().putBoolean(KEY_PLUGINS_INIT, true).apply()
    }

    fun hasRepoBaseline(): Boolean = prefs.getBoolean(KEY_REPOS_INIT, false)

    fun markRepoBaseline() {
        prefs.edit().putBoolean(KEY_REPOS_INIT, true).apply()
    }

    fun pluginTimes(): Map<String, Long> = readStringTimeMap(KEY_PLUGIN_TIMES, minTime = 0L)

    fun setPluginTimes(times: Map<String, Long>) {
        writeStringTimeMap(KEY_PLUGIN_TIMES, times)
    }

    fun repoTimes(): Map<String, Long> = readStringTimeMap(KEY_REPO_TIMES, minTime = 0L)

    fun setRepoTimes(times: Map<String, Long>) {
        writeStringTimeMap(KEY_REPO_TIMES, times)
    }

    fun pluginTombstones(): List<KeyTombstone> = readKeyTombstones(KEY_PLUGIN_TOMBSTONES)

    fun storePluginTombstones(tombstones: Collection<KeyTombstone>) {
        storeKeyTombstones(KEY_PLUGIN_TOMBSTONES, tombstones)
    }

    fun removePluginTombstones(keys: Collection<String>) {
        removeKeyTombstones(KEY_PLUGIN_TOMBSTONES, keys)
    }

    fun repoTombstones(): List<KeyTombstone> = readKeyTombstones(KEY_REPO_TOMBSTONES)

    fun storeRepoTombstones(tombstones: Collection<KeyTombstone>) {
        storeKeyTombstones(KEY_REPO_TOMBSTONES, tombstones)
    }

    fun removeRepoTombstones(keys: Collection<String>) {
        removeKeyTombstones(KEY_REPO_TOMBSTONES, keys)
    }

    fun hasPluginSettingBaseline(): Boolean = prefs.getBoolean(KEY_SETTINGS_INIT, false)

    fun markPluginSettingBaseline() {
        prefs.edit().putBoolean(KEY_SETTINGS_INIT, true).apply()
    }

    fun pluginSettingTimes(): Map<String, Long> = readStringTimeMap(KEY_SETTING_TIMES, minTime = 0L)

    fun setPluginSettingTimes(times: Map<String, Long>) {
        writeStringTimeMap(KEY_SETTING_TIMES, times)
    }

    fun pluginSettingHashes(): Map<String, String> = readStringPairMap(KEY_SETTING_HASHES)

    fun setPluginSettingHashes(hashes: Map<String, String>) {
        writeStringPairMap(KEY_SETTING_HASHES, hashes)
    }

    fun pluginSettingTombstones(): List<KeyTombstone> = readKeyTombstones(KEY_SETTING_TOMBSTONES)

    fun storePluginSettingTombstones(tombstones: Collection<KeyTombstone>) {
        storeKeyTombstones(KEY_SETTING_TOMBSTONES, tombstones)
    }

    fun removePluginSettingTombstones(keys: Collection<String>) {
        removeKeyTombstones(KEY_SETTING_TOMBSTONES, keys)
    }

    /** Sweeps tombstones past the 180-day TTL from disk even when no new tombstones arrive. */
    fun pruneExpiredTombstones(now: Long = SyncClock.nowUtcMs()) {
        val cutoff = now - TOMBSTONE_TTL_MS
        listOf(key(KEY_HISTORY_TOMBSTONES), key(KEY_BOOKMARK_TOMBSTONES), key(KEY_WATCHED_TOMBSTONES)).forEach { prefKey ->
            val raw = prefs.getString(prefKey, "") ?: return@forEach
            if (raw.isBlank()) return@forEach
            val kept = readIdTimeMap(prefKey, cutoff)
            if (kept.size < raw.split(';').count { it.isNotBlank() }) {
                writeIdTimeMap(prefKey, kept)
            }
        }
        listOf(KEY_PLUGIN_TOMBSTONES, KEY_REPO_TOMBSTONES, KEY_SETTING_TOMBSTONES).forEach { prefKey ->
            val raw = prefs.getString(prefKey, "") ?: return@forEach
            if (raw.isBlank()) return@forEach
            val kept = readStringTimeMap(prefKey, cutoff)
            if (kept.size < raw.lineSequence().count { it.isNotBlank() }) {
                writeStringTimeMap(prefKey, kept)
            }
        }
    }

    /** Clears only this account's ledger, never the other profiles. */
    fun reset() {
        prefs.edit()
            .remove(key(KEY_HISTORY))
            .remove(key(KEY_BOOKMARKS))
            .remove(key(KEY_HISTORY_TIMES))
            .remove(key(KEY_BOOKMARK_TIMES))
            .remove(key(KEY_RAW_HISTORY_TIMES))
            .remove(key(KEY_RAW_BOOKMARK_TIMES))
            .remove(key(KEY_WATCHED_TIMES))
            .remove(key(KEY_HISTORY_TOMBSTONES))
            .remove(key(KEY_BOOKMARK_TOMBSTONES))
            .remove(key(KEY_WATCHED_TOMBSTONES))
            .remove(key(KEY_APPLY_IN_PROGRESS))
            .apply()
    }

    /** Wipes every profile's ledger and global plugin/repo baselines (e.g. after Cloud DB reset). */
    fun clearAll() {
        prefs.edit().clear().apply()
    }

    private fun readTombstones(prefKey: String): List<Tombstone> {
        val cutoff = SyncClock.nowUtcMs() - TOMBSTONE_TTL_MS
        return readIdTimeMap(prefKey, cutoff).entries.map { Tombstone(it.key, it.value) }
    }

    private fun storeTombstones(prefKey: String, incoming: Collection<Tombstone>) {
        if (incoming.isEmpty()) return

        val cutoff = SyncClock.nowUtcMs() - TOMBSTONE_TTL_MS
        val merged = readIdTimeMap(prefKey, cutoff).toMutableMap()
        incoming.forEach { tomb ->
            merged[tomb.id] = maxOf(merged[tomb.id] ?: 0L, tomb.time)
        }
        writeIdTimeMap(prefKey, merged)
    }

    private fun readIdTimeMap(prefKey: String, minTime: Long): Map<Int, Long> {
        val raw = prefs.getString(prefKey, "") ?: return emptyMap()
        if (raw.isBlank()) return emptyMap()
        val result = linkedMapOf<Int, Long>()
        raw.split(';').forEach { entry ->
            val id = entry.substringBefore(':', "").toIntOrNull() ?: return@forEach
            val time = entry.substringAfter(':', "").toLongOrNull() ?: return@forEach
            if (time >= minTime) result[id] = time
        }
        return result
    }

    private fun writeIdTimeMap(prefKey: String, map: Map<Int, Long>) {
        val encoded = map.entries.joinToString(";") { "${it.key}:${it.value}" }
        prefs.edit().putString(prefKey, encoded).apply()
    }

    private fun readKeyTombstones(prefKey: String): List<KeyTombstone> {
        val cutoff = SyncClock.nowUtcMs() - TOMBSTONE_TTL_MS
        return readStringTimeMap(prefKey, cutoff).entries.map { KeyTombstone(it.key, it.value) }
    }

    private fun storeKeyTombstones(prefKey: String, incoming: Collection<KeyTombstone>) {
        if (incoming.isEmpty()) return
        val cutoff = SyncClock.nowUtcMs() - TOMBSTONE_TTL_MS
        val merged = readStringTimeMap(prefKey, cutoff).toMutableMap()
        incoming.forEach { tomb ->
            if (tomb.key.isNotBlank()) {
                merged[tomb.key] = maxOf(merged[tomb.key] ?: 0L, tomb.time)
            }
        }
        writeStringTimeMap(prefKey, merged)
    }

    private fun removeKeyTombstones(prefKey: String, keys: Collection<String>) {
        if (keys.isEmpty()) return
        val toRemove = keys.toSet()
        val remaining = readStringTimeMap(prefKey, minTime = SyncClock.nowUtcMs() - TOMBSTONE_TTL_MS)
            .filterKeys { it !in toRemove }
        writeStringTimeMap(prefKey, remaining)
    }

    private fun readStringTimeMap(prefKey: String, minTime: Long): Map<String, Long> {
        val raw = prefs.getString(prefKey, "") ?: return emptyMap()
        if (raw.isBlank()) return emptyMap()
        val result = linkedMapOf<String, Long>()
        raw.lineSequence().forEach { entry ->
            val sep = entry.indexOf('|')
            if (sep <= 0) return@forEach
            val k = SyncWire.unescape(entry.substring(0, sep))
            val time = entry.substring(sep + 1).toLongOrNull() ?: return@forEach
            if (k.isNotBlank() && time >= minTime) result[k] = time
        }
        return result
    }

    private fun writeStringTimeMap(prefKey: String, map: Map<String, Long>) {
        val encoded = map.entries.joinToString("\n") { "${SyncWire.escape(it.key)}|${it.value}" }
        prefs.edit().putString(prefKey, encoded).apply()
    }

    private fun readStringPairMap(prefKey: String): Map<String, String> {
        val raw = prefs.getString(prefKey, "") ?: return emptyMap()
        if (raw.isBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        raw.lineSequence().forEach { entry ->
            val sep = entry.indexOf('|')
            if (sep <= 0) return@forEach
            val k = SyncWire.unescape(entry.substring(0, sep))
            val v = SyncWire.unescape(entry.substring(sep + 1))
            if (k.isNotBlank()) result[k] = v
        }
        return result
    }

    private fun writeStringPairMap(prefKey: String, map: Map<String, String>) {
        val encoded = map.entries.joinToString("\n") { "${SyncWire.escape(it.key)}|${SyncWire.escape(it.value)}" }
        prefs.edit().putString(prefKey, encoded).apply()
    }
}
