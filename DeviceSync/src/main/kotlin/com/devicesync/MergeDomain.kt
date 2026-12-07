package com.devicesync

/**
 * Per-domain merge planners: history, bookmarks, plugins, repositories,
 * watched episodes, playback progress and plugin settings. Each one is a
 * pure function over two snapshots, so the rules stay unit-testable.
 */
internal class HistoryPlan(
    val writes: List<HistoryRecord>,
    val deletes: List<Int>,
    val tombstonesToStore: List<Tombstone>,
    val added: Int,
    val updated: Int,
    val suppressed: Set<Int>,
    val localMap: Map<Int, HistoryRecord>,
    val incomingMap: Map<Int, HistoryRecord>,
)

internal class BookmarkPlan(
    val writes: List<BookmarkRecord>,
    val deletes: List<Int>,
    val tombstonesToStore: List<Tombstone>,
    val added: Int,
    val updated: Int,
)

internal class PluginPlan(
    val toInstall: List<PluginRecord>,
    val toDelete: List<String>,
    val tombstonesToStore: List<KeyTombstone>,
)

internal class RepoPlan(
    val toAdd: List<String>,
    val toDelete: List<String>,
    val tombstonesToStore: List<KeyTombstone>,
    val writeTimes: Map<String, Long>,
)

internal class WatchedPlan(
    val writes: List<WatchedEpisodeRecord>,
    val deletes: List<Int>,
    val tombstonesToStore: List<Tombstone>,
    val added: Int,
)

internal class PluginSettingsPlan(
    val writes: List<PluginSettingRecord>,
    val deletes: List<String>,
    val tombstonesToStore: List<KeyTombstone>,
)

internal fun planHistory(
    local: SyncPayload,
    remote: SyncPayload,
    localOriginId: String,
    remoteOriginId: String,
): HistoryPlan {
    val localHistory = local.history.associateBy { it.parentId }
    val localTombs = local.historyTombstones.associateBy { it.id }
    val remoteTombs = remote.historyTombstones.associateBy { it.id }
    val incoming = remote.history
        .groupBy { it.parentId }
        .mapValues { (_, rows) -> rows.maxByOrNull { it.updateTime }!! }

    val writes = mutableListOf<HistoryRecord>()
    var added = 0
    var updated = 0
    val written = mutableSetOf<Int>()
    val suppressed = mutableSetOf<Int>()

    incoming.forEach { (id, record) ->
        val rTomb = remoteTombs[id]
        val lTomb = localTombs[id]
        if ((rTomb != null && rTomb.time >= record.updateTime) ||
            (lTomb != null && lTomb.time >= record.updateTime)
        ) {
            // Local or remote deleted this show after the remote timestamp — don't resurrect it.
            suppressed += id
            return@forEach
        }

        val mine = localHistory[id]
        when {
            mine == null -> {
                writes += record
                added++
                written += id
            }
            MergePlanner.winsLww(record.updateTime, mine.updateTime, remoteOriginId, localOriginId) -> {
                writes += record
                updated++
                written += id
            }
        }
    }

    val deletes = remote.historyTombstones.mapNotNull { tomb ->
        if (tomb.id in written) return@mapNotNull null
        val mine = localHistory[tomb.id] ?: return@mapNotNull null
        if (mine.updateTime <= tomb.time) tomb.id else null
    }.distinct()

    val live = (localHistory.keys - deletes.toSet()) + written
    val tombstonesToStore = remote.historyTombstones.filter { it.id !in live }

    return HistoryPlan(writes, deletes, tombstonesToStore, added, updated, suppressed, localHistory, incoming)
}

internal fun planBookmarks(
    local: SyncPayload,
    remote: SyncPayload,
    localOriginId: String,
    remoteOriginId: String,
): BookmarkPlan {
    val localBookmarks = local.bookmarks.associateBy { it.id }
    val localTombs = local.bookmarkTombstones.associateBy { it.id }
    val remoteTombs = remote.bookmarkTombstones.associateBy { it.id }
    val incoming = remote.bookmarks
        .groupBy { it.id }
        .mapValues { (_, rows) -> rows.maxByOrNull { it.bookmarkedTime }!! }

    val writes = mutableListOf<BookmarkRecord>()
    var added = 0
    var updated = 0
    val written = mutableSetOf<Int>()

    incoming.forEach { (id, record) ->
        val rTomb = remoteTombs[id]
        val lTomb = localTombs[id]
        if ((rTomb != null && rTomb.time >= record.bookmarkedTime) ||
            (lTomb != null && lTomb.time >= record.bookmarkedTime)
        ) {
            return@forEach
        }

        val mine = localBookmarks[id]
        when {
            mine == null -> {
                writes += record
                added++
                written += id
            }
            MergePlanner.winsLww(record.bookmarkedTime, mine.bookmarkedTime, remoteOriginId, localOriginId) -> {
                writes += record
                updated++
                written += id
            }
        }
    }

    val deletes = remote.bookmarkTombstones.mapNotNull { tomb ->
        if (tomb.id in written) return@mapNotNull null
        val mine = localBookmarks[tomb.id] ?: return@mapNotNull null
        if (mine.bookmarkedTime <= tomb.time) tomb.id else null
    }.distinct()

    val live = (localBookmarks.keys - deletes.toSet()) + written
    val tombstonesToStore = remote.bookmarkTombstones.filter { it.id !in live }

    return BookmarkPlan(writes, deletes, tombstonesToStore, added, updated)
}


internal fun planPlugins(local: SyncPayload, remote: SyncPayload): PluginPlan {
    // Note to self from v23: yes, making plugins add-only turned uninstall into an infinite zombie loop.
    // Now plugins AND user repos get proper tombstones too so deleted actually stays dead.
    val localPlugins = local.plugins.associateBy { MergePlanner.canonicalPluginKey(it.internalName) }
    val localTombs = maxKeyMap(local.pluginTombstones, MergePlanner::canonicalPluginKey)
    val remoteTombs = maxKeyMap(remote.pluginTombstones, MergePlanner::canonicalPluginKey)
    val dedupedRemote = linkedMapOf<String, PluginRecord>()
    remote.plugins.forEach { cand ->
        val key = MergePlanner.canonicalPluginKey(cand.internalName)
        if (key.isEmpty()) return@forEach
        val cur = dedupedRemote[key]
        if (cur == null || cand.version > cur.version ||
            (cand.version == cur.version && cand.updatedAt > cur.updatedAt)
        ) {
            dedupedRemote[key] = cand
        }
    }
    val written = mutableSetOf<String>()

    val toInstall = dedupedRemote.values.filter { candidate ->
        if (candidate.internalName.equals("DeviceSync", ignoreCase = true)) return@filter false
        val key = MergePlanner.canonicalPluginKey(candidate.internalName)
        val rTomb = remoteTombs[key]
        if (rTomb != null && rTomb >= candidate.updatedAt) return@filter false
        val lTomb = localTombs[key]
        if (lTomb != null && lTomb >= candidate.updatedAt) return@filter false

        val mine = localPlugins[key]
        val install = mine == null || candidate.version > mine.version
        if (install) written += key
        install
    }

    val toDelete = remote.pluginTombstones.mapNotNull { tomb ->
        val key = MergePlanner.canonicalPluginKey(tomb.key)
        if (key.isEmpty() || key == "devicesync" || key in written) return@mapNotNull null
        val mine = localPlugins[key] ?: return@mapNotNull null
        if (mine.updatedAt <= tomb.time) mine.internalName else null
    }.distinct()

    val deletedKeys = toDelete.mapTo(mutableSetOf(), MergePlanner::canonicalPluginKey)
    val live = (localPlugins.keys - deletedKeys) + written
    val tombstonesToStore = remote.pluginTombstones.filter { MergePlanner.canonicalPluginKey(it.key) !in live }

    return PluginPlan(toInstall, toDelete, tombstonesToStore)
}

internal fun maxKeyMap(source: List<KeyTombstone>, canon: (String) -> String): Map<String, Long> {
    if (source.isEmpty()) return emptyMap()
    val out = linkedMapOf<String, Long>()
    source.forEach { t ->
        val k = canon(t.key)
        if (k.isNotBlank()) out[k] = maxOf(out[k] ?: 0L, t.time)
    }
    return out
}

internal fun planPluginSettings(
    local: SyncPayload,
    remote: SyncPayload,
    localOriginId: String,
    remoteOriginId: String,
): PluginSettingsPlan {
    val localSettings = local.pluginSettings.associateBy { it.key }
    val localTombs = local.pluginSettingTombstones.associateBy { it.key }
    val remoteTombs = remote.pluginSettingTombstones.associateBy { it.key }
    val incoming = remote.pluginSettings
        .groupBy { it.key }
        .mapValues { (_, rows) -> rows.maxByOrNull { it.updatedAt }!! }

    val writes = mutableListOf<PluginSettingRecord>()
    val written = mutableSetOf<String>()

    incoming.forEach { (key, record) ->
        val rTomb = remoteTombs[key]
        val lTomb = localTombs[key]
        if ((rTomb != null && rTomb.time >= record.updatedAt) ||
            (lTomb != null && lTomb.time >= record.updatedAt)
        ) {
            return@forEach
        }
        val mine = localSettings[key]
        val shouldWrite = mine == null ||
            (MergePlanner.winsLww(record.updatedAt, mine.updatedAt, remoteOriginId, localOriginId) &&
                (record.valueType != mine.valueType || record.value != mine.value))
        if (shouldWrite) {
            writes += record
            written += key
        }
    }

    val deletes = remote.pluginSettingTombstones.mapNotNull { tomb ->
        if (tomb.key in written) return@mapNotNull null
        val mine = localSettings[tomb.key] ?: return@mapNotNull null
        if (mine.updatedAt <= tomb.time) tomb.key else null
    }.distinct()

    val live = (localSettings.keys - deletes.toSet()) + written
    val tombstonesToStore = remote.pluginSettingTombstones.filter { it.key !in live }

    return PluginSettingsPlan(writes, deletes, tombstonesToStore)
}

internal fun planRepos(local: SyncPayload, remote: SyncPayload): RepoPlan {
    val localByCanon = linkedMapOf<String, String>()
    local.repos.forEach { url ->
        val canon = MergePlanner.canonicalRepoUrl(url)
        if (canon.isNotBlank()) localByCanon.putIfAbsent(canon, url)
    }

    val localTimes = canonicalTimeMap(local.repoUpdatedAt)
    val remoteTimes = canonicalTimeMap(remote.repoUpdatedAt)
    val localTombs = canonicalTombstoneMap(local.repoTombstones)
    val remoteTombs = canonicalTombstoneMap(remote.repoTombstones)

    val writtenCanons = mutableSetOf<String>()
    val toAdd = mutableListOf<String>()
    val writeTimes = linkedMapOf<String, Long>()
    val seenAddCanons = mutableSetOf<String>()

    remote.repos.forEach { url ->
        val canon = MergePlanner.canonicalRepoUrl(url)
        if (canon.isBlank() || canon in localByCanon || !seenAddCanons.add(canon)) return@forEach
        val remoteTime = remoteTimes[canon] ?: 0L
        val rTomb = remoteTombs[canon]
        val lTomb = localTombs[canon]
        if ((rTomb != null && rTomb >= remoteTime) || (lTomb != null && lTomb >= remoteTime)) {
            return@forEach
        }
        val cleaned = url.trim()
        toAdd += cleaned
        writtenCanons += canon
        writeTimes[cleaned] = remoteTime
    }

    val deletedCanons = mutableSetOf<String>()
    val toDelete = remote.repoTombstones.mapNotNull { tomb ->
        val canon = MergePlanner.canonicalRepoUrl(tomb.key)
        if (canon.isBlank() || canon in writtenCanons) return@mapNotNull null
        val localUrl = localByCanon[canon] ?: return@mapNotNull null
        val localTime = localTimes[canon] ?: 0L
        if (localTime <= tomb.time) {
            deletedCanons += canon
            localUrl
        } else {
            null
        }
    }.distinct()

    val liveCanons = (localByCanon.keys - deletedCanons) + writtenCanons
    val tombstonesToStore = remote.repoTombstones.filter { MergePlanner.canonicalRepoUrl(it.key) !in liveCanons }

    return RepoPlan(toAdd, toDelete, tombstonesToStore, writeTimes)
}

internal fun canonicalTimeMap(source: Map<String, Long>): Map<String, Long> {
    if (source.isEmpty()) return emptyMap()
    val out = linkedMapOf<String, Long>()
    source.forEach { (key, time) ->
        val canon = MergePlanner.canonicalRepoUrl(key)
        if (canon.isNotBlank()) out[canon] = maxOf(out[canon] ?: 0L, time)
    }
    return out
}

internal fun canonicalTombstoneMap(source: List<KeyTombstone>): Map<String, Long> {
    if (source.isEmpty()) return emptyMap()
    val out = linkedMapOf<String, Long>()
    source.forEach { tomb ->
        val canon = MergePlanner.canonicalRepoUrl(tomb.key)
        if (canon.isNotBlank()) out[canon] = maxOf(out[canon] ?: 0L, tomb.time)
    }
    return out
}

internal fun planWatched(
    local: SyncPayload,
    remote: SyncPayload,
    localOriginId: String,
    remoteOriginId: String,
): WatchedPlan {
    val localWatched = local.watchedEpisodes.associateBy { it.id }
    val localTombs = local.watchedTombstones.associateBy { it.id }
    val remoteTombs = remote.watchedTombstones.associateBy { it.id }
    val incoming = remote.watchedEpisodes
        .groupBy { it.id }
        .mapValues { (_, rows) -> rows.maxByOrNull { it.updatedAt }!! }

    val writes = mutableListOf<WatchedEpisodeRecord>()
    var added = 0
    val written = mutableSetOf<Int>()

    incoming.forEach { (id, record) ->
        val rTomb = remoteTombs[id]
        val lTomb = localTombs[id]
        if ((rTomb != null && rTomb.time >= record.updatedAt) ||
            (lTomb != null && lTomb.time >= record.updatedAt)
        ) {
            return@forEach
        }

        val mine = localWatched[id]
        if (mine == null) {
            writes += record
            added++
            written += id
        } else if (MergePlanner.winsLww(record.updatedAt, mine.updatedAt, remoteOriginId, localOriginId)) {
            // Local is already marked Watched; store the newer timestamp without inflating counts.
            writes += record
            written += id
        }
    }

    val deletes = remote.watchedTombstones.mapNotNull { tomb ->
        if (tomb.id in written) return@mapNotNull null
        val mine = localWatched[tomb.id] ?: return@mapNotNull null
        if (mine.updatedAt <= tomb.time) tomb.id else null
    }.distinct()

    val live = (localWatched.keys - deletes.toSet()) + written
    val tombstonesToStore = remote.watchedTombstones.filter { it.id !in live }

    return WatchedPlan(writes, deletes, tombstonesToStore, added)
}

internal fun planEpisodeProgress(
    local: SyncPayload,
    remote: SyncPayload,
    hist: HistoryPlan,
): Triple<List<EpisodeProgressRecord>, Int, List<Int>> {
    // If a show was removed from Continue Watching (here or on the peer), don't let its episode
    // resume progress leak back in and make the show look half-watched when opened.
    val activeHistoryEpisodes = buildSet {
        (hist.localMap.keys - hist.deletes.toSet()).forEach { id ->
            hist.localMap[id]?.episodeId?.let { add(it) }
        }
        hist.writes.forEach { it.episodeId?.let { ep -> add(ep) } }
    }
    val deletedHistoryEpisodes = buildSet {
        hist.deletes.forEach { id -> hist.localMap[id]?.episodeId?.let { add(it) } }
        (hist.suppressed + hist.deletes).forEach { id ->
            hist.incomingMap[id]?.episodeId?.let { add(it) }
        }
    } - activeHistoryEpisodes

    val localProgress = local.episodeProgress.associateBy { it.episodeId }
    val incomingProgress = remote.episodeProgress
        .filter { it.episodeId !in deletedHistoryEpisodes && it.duration >= 30_000L && it.position >= 0L }
        .groupBy { it.episodeId }
        .mapValues { (_, rows) ->
            rows.maxByOrNull { it.position.toDouble() / it.duration.coerceAtLeast(1L) }!!
        }

    val writes = mutableListOf<EpisodeProgressRecord>()
    var updated = 0
    incomingProgress.forEach { (epId, record) ->
        val mine = localProgress[epId]
        if (mine == null) {
            writes += record
            updated++
        } else {
            val remoteFrac = record.position.toDouble() / record.duration.coerceAtLeast(1L)
            val localFrac = mine.position.toDouble() / mine.duration.coerceAtLeast(1L)
            if (remoteFrac > localFrac + 0.005) {
                writes += record
                updated++
            }
        }
    }
    val deletes = (localProgress.keys intersect deletedHistoryEpisodes).toList()

    return Triple(writes, updated, deletes)
}

internal fun progressFrac(row: EpisodeProgressRecord): Double =
    row.position.toDouble() / row.duration.coerceAtLeast(1L)
