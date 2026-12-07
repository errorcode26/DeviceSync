package com.devicesync

import java.security.MessageDigest

/**
 * Builds the payload that is pushed to the cloud: scope-aware merge of the
 * local snapshot with whatever the remote already holds, plus the tombstone
 * guards that stop deleted rows from resurrecting.
 */
object CloudPayload {

/**
 * Preserves un-tombstoned remote plugins/repos if a download failed (or ran without an Activity),
 * and preserves unchecked scopes when running partial background AutoSync (`plugins = false`).
 */
internal fun buildOutgoingPayload(
    mergedLocal: SyncPayload,
    remotePayload: SyncPayload?,
    scope: SyncScope,
): SyncPayload {
    if (remotePayload == null) return mergedLocal

    val activePluginTombs = LinkedHashMap<String, Long>()
    (mergedLocal.pluginTombstones + remotePayload.pluginTombstones).forEach { t ->
        val canon = MergePlanner.canonicalPluginKey(t.key)
        if (canon.isNotBlank()) activePluginTombs[canon] = maxOf(activePluginTombs[canon] ?: 0L, t.time)
    }
    val activeRepoTombs = LinkedHashMap<String, Long>()
    (mergedLocal.repoTombstones + remotePayload.repoTombstones).forEach { t ->
        val canon = MergePlanner.canonicalRepoUrl(t.key)
        if (canon.isNotBlank()) activeRepoTombs[canon] = maxOf(activeRepoTombs[canon] ?: 0L, t.time)
    }
    val activeSettingTombs = (mergedLocal.pluginSettingTombstones + remotePayload.pluginSettingTombstones)
        .groupBy { it.key }
        .mapValues { (_, list) -> list.maxOf { it.time } }

    val mergedPlugins = if (scope.plugins) {
        val byName = linkedMapOf<String, PluginRecord>()
        mergedLocal.plugins.forEach { lp ->
            val canon = MergePlanner.canonicalPluginKey(lp.internalName)
            if (canon.isNotBlank()) byName[canon] = lp
        }
        remotePayload.plugins.forEach { rp ->
            val canon = MergePlanner.canonicalPluginKey(rp.internalName)
            if (canon.isBlank()) return@forEach
            val tombTime = activePluginTombs[canon]
            if (tombTime != null && tombTime >= rp.updatedAt) return@forEach
            val mine = byName[canon]
            if (mine == null || rp.version > mine.version) {
                byName[canon] = rp
            }
        }
        byName.values.toList()
    } else {
        remotePayload.plugins
    }

    val mergedRepos: List<String>
    val mergedRepoTimes: Map<String, Long>
    if (scope.plugins) {
        val repoByCanon = linkedMapOf<String, String>()
        mergedLocal.repos.forEach { r ->
            val canon = MergePlanner.canonicalRepoUrl(r)
            if (canon.isNotBlank()) repoByCanon.putIfAbsent(canon, r)
        }
        val repoTimes = mergedLocal.repoUpdatedAt.toMutableMap()
        val remoteTimeByCanon = buildMap {
            remotePayload.repoUpdatedAt.forEach { (k, t) ->
                val canon = MergePlanner.canonicalRepoUrl(k)
                if (canon.isNotBlank()) put(canon, maxOf(get(canon) ?: 0L, t))
            }
        }
        remotePayload.repos.forEach { rr ->
            val canon = MergePlanner.canonicalRepoUrl(rr)
            if (canon.isBlank()) return@forEach
            val remoteTime = remoteTimeByCanon[canon] ?: 0L
            val tombTime = activeRepoTombs[canon]
            if (tombTime != null && tombTime >= remoteTime) return@forEach
            if (canon !in repoByCanon) {
                repoByCanon[canon] = rr
                if (remoteTime > 0L) repoTimes[rr] = maxOf(repoTimes[rr] ?: 0L, remoteTime)
            }
        }
        mergedRepos = repoByCanon.values.toList()
        mergedRepoTimes = repoTimes
    } else {
        mergedRepos = remotePayload.repos
        mergedRepoTimes = remotePayload.repoUpdatedAt
    }

    val mergedSettings = if (scope.pluginSettings) {
        val byKey = mergedLocal.pluginSettings.associateByTo(linkedMapOf()) { it.key }
        remotePayload.pluginSettings.forEach { rs ->
            val tombTime = activeSettingTombs[rs.key]
            if (tombTime != null && tombTime >= rs.updatedAt) return@forEach
            val mine = byKey[rs.key]
            if (mine == null || rs.updatedAt > mine.updatedAt) {
                byKey[rs.key] = rs
            }
        }
        byKey.values.toList()
    } else {
        remotePayload.pluginSettings
    }

    if (scope == SyncScope.ALL) {
        return mergedLocal.copy(
            plugins = mergedPlugins,
            repos = mergedRepos,
            repoUpdatedAt = mergedRepoTimes,
            pluginSettings = mergedSettings,
        )
    }

    val history = if (scope.history) mergedLocal.history else remotePayload.history
    val bookmarks = if (scope.bookmarks) mergedLocal.bookmarks else remotePayload.bookmarks
    val watchedEpisodes = if (scope.history) mergedLocal.watchedEpisodes else remotePayload.watchedEpisodes
    val episodeProgress = if (scope.history) mergedLocal.episodeProgress else remotePayload.episodeProgress

    return mergedLocal.copy(
        isNewDevice = history.isEmpty() && bookmarks.isEmpty() && mergedPlugins.isEmpty() &&
            watchedEpisodes.isEmpty() && episodeProgress.isEmpty() && mergedSettings.isEmpty(),
        historyCount = if (scope.history) mergedLocal.historyCount else remotePayload.historyCount,
        newestHistoryTime = if (scope.history) mergedLocal.newestHistoryTime else remotePayload.newestHistoryTime,
        history = history,
        historyTombstones = if (scope.history) mergedLocal.historyTombstones else remotePayload.historyTombstones,
        watchedCount = if (scope.history) mergedLocal.watchedCount else remotePayload.watchedCount,
        watchedEpisodes = watchedEpisodes,
        episodeProgress = episodeProgress,
        watchedTombstones = if (scope.history) mergedLocal.watchedTombstones else remotePayload.watchedTombstones,
        bookmarkCount = if (scope.bookmarks) mergedLocal.bookmarkCount else remotePayload.bookmarkCount,
        newestBookmarkTime = if (scope.bookmarks) mergedLocal.newestBookmarkTime else remotePayload.newestBookmarkTime,
        bookmarks = bookmarks,
        bookmarkTombstones = if (scope.bookmarks) mergedLocal.bookmarkTombstones else remotePayload.bookmarkTombstones,
        plugins = mergedPlugins,
        repos = mergedRepos,
        pluginTombstones = if (scope.plugins) mergedLocal.pluginTombstones else remotePayload.pluginTombstones,
        repoTombstones = if (scope.plugins) mergedLocal.repoTombstones else remotePayload.repoTombstones,
        repoUpdatedAt = mergedRepoTimes,
        pluginSettings = mergedSettings,
        pluginSettingTombstones = if (scope.pluginSettings) {
            mergedLocal.pluginSettingTombstones
        } else {
            remotePayload.pluginSettingTombstones
        },
    )
}

internal fun hasNoDeltaData(p: SyncPayload): Boolean =
    p.history.isEmpty() && p.bookmarks.isEmpty() && p.plugins.isEmpty() && p.repos.isEmpty() &&
        p.watchedEpisodes.isEmpty() && p.episodeProgress.isEmpty() && p.pluginSettings.isEmpty() &&
        p.historyTombstones.isEmpty() && p.bookmarkTombstones.isEmpty() &&
        p.watchedTombstones.isEmpty() && p.pluginTombstones.isEmpty() &&
        p.repoTombstones.isEmpty() && p.pluginSettingTombstones.isEmpty()

internal fun dataRowCount(p: SyncPayload): Int =
    p.history.size + p.bookmarks.size + p.plugins.size + p.repos.size +
        p.watchedEpisodes.size + p.episodeProgress.size + p.pluginSettings.size +
        p.historyTombstones.size + p.bookmarkTombstones.size +
        p.watchedTombstones.size + p.pluginTombstones.size + p.repoTombstones.size +
        p.pluginSettingTombstones.size

/**
 * Retires pre-offline relics when a device reconnects after longer than the 180-day tombstone GC
 * window so deleted shows/bookmarks don't resurrect, while preserving anything updated offline.
 */
internal fun injectZombieRelicTombstones(
    local: SyncPayload,
    remote: SyncPayload,
    knownHistoryIds: Set<Int>,
    knownBookmarkIds: Set<Int>,
    calHistoryTimes: Map<Int, Long>,
    calBookmarkTimes: Map<Int, Long>,
    lastSyncAt: Long,
    trustedNow: Long = SyncClock.nowUtcMs(),
): SyncPayload {
    if (lastSyncAt < SyncClock.MIN_SANE_EPOCH_MS ||
        (trustedNow - lastSyncAt) <= SyncClock.ZOMBIE_OFFLINE_THRESHOLD_MS
    ) {
        return remote
    }
    val remoteHistIds = remote.history.mapTo(HashSet()) { it.parentId }
    val remoteBmkIds = remote.bookmarks.mapTo(HashSet()) { it.id }

    val extraHistTombs = local.history.mapNotNull { row ->
        if (row.parentId in knownHistoryIds &&
            row.parentId !in remoteHistIds &&
            row.updateTime <= lastSyncAt &&
            (calHistoryTimes[row.parentId] ?: 0L) in 1L..lastSyncAt
        ) {
            Tombstone(row.parentId, trustedNow)
        } else {
            null
        }
    }
    val extraBmkTombs = local.bookmarks.mapNotNull { row ->
        if (row.id in knownBookmarkIds &&
            row.id !in remoteBmkIds &&
            row.bookmarkedTime <= lastSyncAt &&
            (calBookmarkTimes[row.id] ?: 0L) in 1L..lastSyncAt
        ) {
            Tombstone(row.id, trustedNow)
        } else {
            null
        }
    }
    if (extraHistTombs.isEmpty() && extraBmkTombs.isEmpty()) return remote
    return remote.copy(
        historyTombstones = remote.historyTombstones + extraHistTombs,
        bookmarkTombstones = remote.bookmarkTombstones + extraBmkTombs,
    )
}

/** Normalized content hash so device name, HLC counter, or heartbeat timestamps don't trigger redundant pushes. */
fun contentDigest(payload: SyncPayload): String {
    val canonical = SyncWire.encode(
        payload.copy(
            device = "",
            isNewDevice = false,
            warnings = emptyList(),
            hlcTime = 0L,
            hlcLogical = 0,
            knownDevices = payload.knownDevices
                .sortedBy { it.deviceId }
                .map { it.copy(lastSeenAt = 0L) },
        )
    )
    val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}
}
