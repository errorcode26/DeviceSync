package com.devicesync

/**
 * Diff and merge plan computed before mutating CloudStream's DataStore or files on disk.
 */
data class MergePlan(
    val historyWrites: List<HistoryRecord>,
    val historyDeletes: List<Int>,
    val bookmarkWrites: List<BookmarkRecord>,
    val bookmarkDeletes: List<Int>,
    val pluginsToInstall: List<PluginRecord>,
    val reposToAdd: List<String>,
    val historyTombstonesToStore: List<Tombstone>,
    val bookmarkTombstonesToStore: List<Tombstone>,
    val historyAdded: Int,
    val historyUpdated: Int,
    val bookmarksAdded: Int,
    val bookmarksUpdated: Int,
    val watchedWrites: List<WatchedEpisodeRecord> = emptyList(),
    val watchedDeletes: List<Int> = emptyList(),
    val episodeProgressWrites: List<EpisodeProgressRecord> = emptyList(),
    val watchedTombstonesToStore: List<Tombstone> = emptyList(),
    val watchedAdded: Int = 0,
    val progressUpdated: Int = 0,
    val episodeProgressDeletes: List<Int> = emptyList(),
    val pluginsToDelete: List<String> = emptyList(),
    val reposToDelete: List<String> = emptyList(),
    val pluginTombstonesToStore: List<KeyTombstone> = emptyList(),
    val repoTombstonesToStore: List<KeyTombstone> = emptyList(),
    val repoWriteTimes: Map<String, Long> = emptyMap(),
    val pluginSettingsToWrite: List<PluginSettingRecord> = emptyList(),
    val pluginSettingsToDelete: List<String> = emptyList(),
    val pluginSettingTombstonesToStore: List<KeyTombstone> = emptyList(),
    val clockSkewClampedCount: Int = 0,
) {
    val isEmpty: Boolean
        get() = historyWrites.isEmpty() && historyDeletes.isEmpty() &&
            bookmarkWrites.isEmpty() && bookmarkDeletes.isEmpty() &&
            pluginsToInstall.isEmpty() && pluginsToDelete.isEmpty() &&
            reposToAdd.isEmpty() && reposToDelete.isEmpty() &&
            watchedWrites.isEmpty() && watchedDeletes.isEmpty() &&
            episodeProgressWrites.isEmpty() && episodeProgressDeletes.isEmpty() &&
            pluginSettingsToWrite.isEmpty() && pluginSettingsToDelete.isEmpty()
}

/**
 * Merges local and remote snapshots using last-write-wins + tombstones so deletions stick.
 */
object MergePlanner {

    /**
     * Normalizes repo URL wrappers (`cloudstreamrepo://`, `https://cs.repo/?`) and trailing slashes
     * so equivalent URLs from different clients match cleanly instead of causing fake delete loops.
     */
    fun canonicalRepoUrl(raw: String): String {
        var url = raw.trim()
        if (url.isEmpty()) return ""
        val schemePrefix = when {
            url.startsWith("cloudstreamrepo://", ignoreCase = true) -> "cloudstreamrepo://"
            url.startsWith("https://cs.repo/?", ignoreCase = true) -> "https://cs.repo/?"
            url.startsWith("https://cs.repo/", ignoreCase = true) -> "https://cs.repo/"
            else -> null
        }
        if (schemePrefix != null) {
            url = url.substring(schemePrefix.length)
            if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
                url = "https://$url"
            }
        }
        val schemeEnd = url.indexOf("://")
        if (url.endsWith('/') && schemeEnd >= 0 && url.length > schemeEnd + 4) {
            url = url.trimEnd('/')
        }
        return url
    }

    fun plan(
        local: SyncPayload,
        remote: SyncPayload,
        maxAllowedTimeMs: Long? = null,
        localOriginId: String = local.device,
        remoteOriginId: String = remote.device,
    ): MergePlan {
        val (safeRemote, clampedCount) = sanitizePayload(remote, maxAllowedTimeMs)
        val hist = planHistory(local, safeRemote, localOriginId, remoteOriginId)
        val bmk = planBookmarks(local, safeRemote, localOriginId, remoteOriginId)
        val plug = planPlugins(local, safeRemote)
        val repo = planRepos(local, safeRemote)
        val wat = planWatched(local, safeRemote, localOriginId, remoteOriginId)
        val prog = planEpisodeProgress(local, safeRemote, hist)
        val settings = planPluginSettings(local, safeRemote, localOriginId, remoteOriginId)

        return MergePlan(
            historyWrites = hist.writes,
            historyDeletes = hist.deletes,
            bookmarkWrites = bmk.writes,
            bookmarkDeletes = bmk.deletes,
            pluginsToInstall = plug.toInstall,
            reposToAdd = repo.toAdd,
            historyTombstonesToStore = hist.tombstonesToStore,
            bookmarkTombstonesToStore = bmk.tombstonesToStore,
            historyAdded = hist.added,
            historyUpdated = hist.updated,
            bookmarksAdded = bmk.added,
            bookmarksUpdated = bmk.updated,
            watchedWrites = wat.writes,
            watchedDeletes = wat.deletes,
            episodeProgressWrites = prog.first,
            watchedTombstonesToStore = wat.tombstonesToStore,
            watchedAdded = wat.added,
            progressUpdated = prog.second,
            episodeProgressDeletes = prog.third,
            pluginsToDelete = plug.toDelete,
            reposToDelete = repo.toDelete,
            pluginTombstonesToStore = plug.tombstonesToStore,
            repoTombstonesToStore = repo.tombstonesToStore,
            repoWriteTimes = repo.writeTimes,
            pluginSettingsToWrite = settings.writes,
            pluginSettingsToDelete = settings.deletes,
            pluginSettingTombstonesToStore = settings.tombstonesToStore,
            clockSkewClampedCount = clampedCount,
        )
    }

    internal fun winsLww(
        candTs: Long,
        curTs: Long,
        candOrigin: String,
        curOrigin: String,
    ): Boolean {
        if (candTs != curTs) return candTs > curTs
        return candOrigin.isNotBlank() && curOrigin.isNotBlank() && candOrigin != curOrigin && candOrigin > curOrigin
    }

    internal fun sanitizePayload(
        payload: SyncPayload,
        maxAllowedTimeMs: Long?,
    ): Pair<SyncPayload, Int> {
        val ceiling = maxAllowedTimeMs ?: return payload to 0
        var clamped = 0
        fun clamp(t: Long): Long = if (t > ceiling) {
            clamped++
            ceiling
        } else {
            t
        }

        val safeHistory = payload.history.map { r ->
            val t = clamp(r.updateTime)
            if (t != r.updateTime) r.copy(updateTime = t) else r
        }
        val safeBookmarks = payload.bookmarks.map { b ->
            val bt = clamp(b.bookmarkedTime)
            val lt = clamp(b.latestUpdatedTime)
            if (bt != b.bookmarkedTime || lt != b.latestUpdatedTime) b.copy(bookmarkedTime = bt, latestUpdatedTime = lt) else b
        }
        val safePlugins = payload.plugins.map { p ->
            val t = clamp(p.updatedAt)
            if (t != p.updatedAt) p.copy(updatedAt = t) else p
        }
        val safeWatched = payload.watchedEpisodes.map { w ->
            val t = clamp(w.updatedAt)
            if (t != w.updatedAt) w.copy(updatedAt = t) else w
        }
        val safeRepoTimes = payload.repoUpdatedAt.mapValues { (_, t) -> clamp(t) }
        val safePluginSettings = payload.pluginSettings.map { s ->
            val t = clamp(s.updatedAt)
            if (t != s.updatedAt) s.copy(updatedAt = t) else s
        }
        fun clampTombs(list: List<Tombstone>) = list.map { t ->
            val ct = clamp(t.time)
            if (ct != t.time) t.copy(time = ct) else t
        }
        fun clampKeyTombs(list: List<KeyTombstone>) = list.map { t ->
            val ct = clamp(t.time)
            if (ct != t.time) t.copy(time = ct) else t
        }

        val safePayload = if (clamped == 0 && payload.newestHistoryTime <= ceiling && payload.newestBookmarkTime <= ceiling) {
            payload
        } else {
            payload.copy(
                newestHistoryTime = clamp(payload.newestHistoryTime),
                newestBookmarkTime = clamp(payload.newestBookmarkTime),
                history = safeHistory,
                bookmarks = safeBookmarks,
                plugins = safePlugins,
                watchedEpisodes = safeWatched,
                repoUpdatedAt = safeRepoTimes,
                pluginSettings = safePluginSettings,
                historyTombstones = clampTombs(payload.historyTombstones),
                bookmarkTombstones = clampTombs(payload.bookmarkTombstones),
                watchedTombstones = clampTombs(payload.watchedTombstones),
                pluginTombstones = clampKeyTombs(payload.pluginTombstones),
                repoTombstones = clampKeyTombs(payload.repoTombstones),
                pluginSettingTombstones = clampKeyTombs(payload.pluginSettingTombstones),
            )
        }
        return safePayload to clamped
    }

    private class HistoryPlan(
        val writes: List<HistoryRecord>,
        val deletes: List<Int>,
        val tombstonesToStore: List<Tombstone>,
        val added: Int,
        val updated: Int,
        val suppressed: Set<Int>,
        val localMap: Map<Int, HistoryRecord>,
        val incomingMap: Map<Int, HistoryRecord>,
    )

    private class BookmarkPlan(
        val writes: List<BookmarkRecord>,
        val deletes: List<Int>,
        val tombstonesToStore: List<Tombstone>,
        val added: Int,
        val updated: Int,
    )

    private class PluginPlan(
        val toInstall: List<PluginRecord>,
        val toDelete: List<String>,
        val tombstonesToStore: List<KeyTombstone>,
    )

    private class RepoPlan(
        val toAdd: List<String>,
        val toDelete: List<String>,
        val tombstonesToStore: List<KeyTombstone>,
        val writeTimes: Map<String, Long>,
    )

    private class WatchedPlan(
        val writes: List<WatchedEpisodeRecord>,
        val deletes: List<Int>,
        val tombstonesToStore: List<Tombstone>,
        val added: Int,
    )

    private class PluginSettingsPlan(
        val writes: List<PluginSettingRecord>,
        val deletes: List<String>,
        val tombstonesToStore: List<KeyTombstone>,
    )

    private fun planHistory(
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
                winsLww(record.updateTime, mine.updateTime, remoteOriginId, localOriginId) -> {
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

    private fun planBookmarks(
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
                winsLww(record.bookmarkedTime, mine.bookmarkedTime, remoteOriginId, localOriginId) -> {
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

    internal fun canonicalPluginKey(internalName: String): String = internalName.trim().lowercase()

    private fun planPlugins(local: SyncPayload, remote: SyncPayload): PluginPlan {
        // Note to self from v23: yes, making plugins add-only turned uninstall into an infinite zombie loop.
        // Now plugins AND user repos get proper tombstones too so deleted actually stays dead.
        val localPlugins = local.plugins.associateBy { canonicalPluginKey(it.internalName) }
        val localTombs = maxKeyMap(local.pluginTombstones, ::canonicalPluginKey)
        val remoteTombs = maxKeyMap(remote.pluginTombstones, ::canonicalPluginKey)
        val dedupedRemote = linkedMapOf<String, PluginRecord>()
        remote.plugins.forEach { cand ->
            val key = canonicalPluginKey(cand.internalName)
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
            val key = canonicalPluginKey(candidate.internalName)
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
            val key = canonicalPluginKey(tomb.key)
            if (key.isEmpty() || key == "devicesync" || key in written) return@mapNotNull null
            val mine = localPlugins[key] ?: return@mapNotNull null
            if (mine.updatedAt <= tomb.time) mine.internalName else null
        }.distinct()

        val deletedKeys = toDelete.mapTo(mutableSetOf(), ::canonicalPluginKey)
        val live = (localPlugins.keys - deletedKeys) + written
        val tombstonesToStore = remote.pluginTombstones.filter { canonicalPluginKey(it.key) !in live }

        return PluginPlan(toInstall, toDelete, tombstonesToStore)
    }

    private fun maxKeyMap(source: List<KeyTombstone>, canon: (String) -> String): Map<String, Long> {
        if (source.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, Long>()
        source.forEach { t ->
            val k = canon(t.key)
            if (k.isNotBlank()) out[k] = maxOf(out[k] ?: 0L, t.time)
        }
        return out
    }

    private fun planPluginSettings(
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
                (winsLww(record.updatedAt, mine.updatedAt, remoteOriginId, localOriginId) &&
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

    private fun planRepos(local: SyncPayload, remote: SyncPayload): RepoPlan {
        val localByCanon = linkedMapOf<String, String>()
        local.repos.forEach { url ->
            val canon = canonicalRepoUrl(url)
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
            val canon = canonicalRepoUrl(url)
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
            val canon = canonicalRepoUrl(tomb.key)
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
        val tombstonesToStore = remote.repoTombstones.filter { canonicalRepoUrl(it.key) !in liveCanons }

        return RepoPlan(toAdd, toDelete, tombstonesToStore, writeTimes)
    }

    private fun canonicalTimeMap(source: Map<String, Long>): Map<String, Long> {
        if (source.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, Long>()
        source.forEach { (key, time) ->
            val canon = canonicalRepoUrl(key)
            if (canon.isNotBlank()) out[canon] = maxOf(out[canon] ?: 0L, time)
        }
        return out
    }

    private fun canonicalTombstoneMap(source: List<KeyTombstone>): Map<String, Long> {
        if (source.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, Long>()
        source.forEach { tomb ->
            val canon = canonicalRepoUrl(tomb.key)
            if (canon.isNotBlank()) out[canon] = maxOf(out[canon] ?: 0L, tomb.time)
        }
        return out
    }

    private fun planWatched(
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
            } else if (winsLww(record.updatedAt, mine.updatedAt, remoteOriginId, localOriginId)) {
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

    private fun planEpisodeProgress(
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

    /**
     * Commutative N-way CRDT join across `base` + any number of `dev_*.ds1` delta payloads.
     * Applies the exact same last-write-wins + tombstone + progress-fraction rules as [plan].
     */
    fun foldSnapshots(
        docs: List<SyncPayload>,
        maxAllowedTimeMs: Long? = null,
    ): SyncPayload {
        if (docs.isEmpty()) return SyncPayload()
        val safeDocs = if (maxAllowedTimeMs != null) {
            docs.map { sanitizePayload(it, maxAllowedTimeMs).first }
        } else {
            docs
        }
        if (safeDocs.size == 1) return safeDocs.first().reconciledCounts()

        val histTombs = maxTombstones(safeDocs) { it.historyTombstones }
        val (histById, liveHist) = foldRecords(
            docs = safeDocs,
            items = { it.history },
            key = { it.parentId },
            time = { it.updateTime },
            tombTime = { histTombs[it.parentId]?.time },
            isNewer = { cand, candOrig, cur, curOrig ->
                winsLww(cand.updateTime, cur.updateTime, candOrig, curOrig)
            },
        )
        val liveHistIds = liveHist.mapTo(HashSet()) { it.parentId }
        val liveHistEpIds = liveHist.mapNotNullTo(HashSet()) { it.episodeId }
        val deletedHistEpIds = histById.filterKeys { it !in liveHistIds }
            .values.mapNotNullTo(HashSet()) { it.episodeId } - liveHistEpIds

        val bmkTombs = maxTombstones(safeDocs) { it.bookmarkTombstones }
        val (_, liveBmk) = foldRecords(
            docs = safeDocs,
            items = { it.bookmarks },
            key = { it.id },
            time = { it.bookmarkedTime },
            tombTime = { bmkTombs[it.id]?.time },
            isNewer = { cand, candOrig, cur, curOrig ->
                winsLww(cand.bookmarkedTime, cur.bookmarkedTime, candOrig, curOrig)
            },
        )
        val liveBmkIds = liveBmk.mapTo(HashSet()) { it.id }

        val watTombs = maxTombstones(safeDocs) { it.watchedTombstones }
        val (_, liveWat) = foldRecords(
            docs = safeDocs,
            items = { it.watchedEpisodes },
            key = { it.id },
            time = { it.updatedAt },
            tombTime = { watTombs[it.id]?.time },
            isNewer = { cand, candOrig, cur, curOrig ->
                winsLww(cand.updatedAt, cur.updatedAt, candOrig, curOrig)
            },
        )
        val liveWatIds = liveWat.mapTo(HashSet()) { it.id }

        val epById = LinkedHashMap<Int, EpisodeProgressRecord>()
        safeDocs.forEach { doc ->
            doc.episodeProgress.forEach { row ->
                if (row.episodeId in deletedHistEpIds || row.duration < 30_000L || row.position < 0L) return@forEach
                val cur = epById[row.episodeId]
                if (cur == null || progressFrac(row) > progressFrac(cur)) epById[row.episodeId] = row
            }
        }

        val plugTombs = maxKeyTombstones(safeDocs, { it.pluginTombstones }, ::canonicalPluginKey)
        val (_, livePlug) = foldRecords(
            docs = safeDocs,
            items = { it.plugins },
            key = { canonicalPluginKey(it.internalName) },
            time = { it.updatedAt },
            tombTime = { plugTombs[canonicalPluginKey(it.internalName)]?.time },
            isNewer = { cand, candOrig, cur, curOrig ->
                cand.version > cur.version ||
                    (cand.version == cur.version && winsLww(cand.updatedAt, cur.updatedAt, candOrig, curOrig))
            },
        )
        val livePlugNames = livePlug.mapTo(HashSet()) { canonicalPluginKey(it.internalName) }

        val settingTombs = maxKeyTombstones(safeDocs, { it.pluginSettingTombstones }) { it }
        val (_, liveSettings) = foldRecords(
            docs = safeDocs,
            items = { it.pluginSettings },
            key = { it.key },
            time = { it.updatedAt },
            tombTime = { settingTombs[it.key]?.time },
            isNewer = { cand, candOrig, cur, curOrig ->
                winsLww(cand.updatedAt, cur.updatedAt, candOrig, curOrig)
            },
        )
        val liveSettingKeys = liveSettings.mapTo(HashSet()) { it.key }

        val repoTombsByCanon = maxKeyTombstones(safeDocs, { it.repoTombstones }, ::canonicalRepoUrl)
        val repoByCanon = LinkedHashMap<String, Pair<String, Long>>()
        safeDocs.forEach { doc ->
            val timeByCanon = canonicalTimeMap(doc.repoUpdatedAt)
            doc.repos.forEach { url ->
                val canon = canonicalRepoUrl(url)
                if (canon.isBlank()) return@forEach
                val t = timeByCanon[canon] ?: 0L
                val cur = repoByCanon[canon]
                if (cur == null || t > cur.second) repoByCanon[canon] = url to t
            }
        }
        val liveRepoPairs = repoByCanon.filter { (canon, entry) ->
            (repoTombsByCanon[canon]?.time ?: Long.MIN_VALUE) < entry.second
        }
        val liveRepoUpdatedAt = LinkedHashMap<String, Long>()
        liveRepoPairs.values.forEach { (url, time) -> if (time > 0L) liveRepoUpdatedAt[url] = time }
        val liveRepoCanons = liveRepoPairs.keys

        val mergedDevices = linkedMapOf<String, DeviceRecord>()
        safeDocs.forEach { doc ->
            doc.knownDevices.forEach { dev ->
                val cur = mergedDevices[dev.deviceId]
                if (cur == null || dev.lastSeenAt > cur.lastSeenAt) mergedDevices[dev.deviceId] = dev
            }
        }
        val primaryDoc = safeDocs.firstOrNull { it.account.isNotBlank() } ?: safeDocs.first()

        return SyncPayload(
            device = primaryDoc.device,
            isNewDevice = false,
            account = primaryDoc.account,
            accountIndex = safeDocs.firstOrNull { it.accountIndex >= 0 }?.accountIndex ?: 0,
            history = liveHist.sortedBy { it.parentId },
            bookmarks = liveBmk.sortedBy { it.id },
            plugins = livePlug.sortedBy { it.internalName },
            repos = liveRepoPairs.values.map { it.first }.sorted(),
            historyTombstones = histTombs.values.filter { it.id !in liveHistIds },
            bookmarkTombstones = bmkTombs.values.filter { it.id !in liveBmkIds },
            watchedEpisodes = liveWat.sortedBy { it.id },
            episodeProgress = epById.values.sortedBy { it.episodeId },
            watchedTombstones = watTombs.values.filter { it.id !in liveWatIds },
            pluginTombstones = plugTombs.values.filter { canonicalPluginKey(it.key) !in livePlugNames },
            repoTombstones = repoTombsByCanon.filterKeys { it !in liveRepoCanons }.values.toList(),
            repoUpdatedAt = liveRepoUpdatedAt,
            pluginSettings = liveSettings.sortedBy { it.key },
            pluginSettingTombstones = settingTombs.values.filter { it.key !in liveSettingKeys },
            knownDevices = mergedDevices.values.toList(),
            dbEpoch = safeDocs.maxOf { it.dbEpoch },
            hlcTime = safeDocs.maxOf { it.hlcTime },
            hlcLogical = safeDocs.maxByOrNull { it.hlcTime }?.hlcLogical ?: 0,
        ).reconciledCounts()
    }

    /**
     * Extracts ONLY this device's changes & new tombstones relative to [baseSnapshot], omitting rows
     * already present at the same or newer version in [peerDeltas] so `dev_<id>.ds1` stays small.
     */
    fun computeDeviceDelta(
        mergedLocal: SyncPayload,
        baseSnapshot: SyncPayload?,
        peerDeltas: List<SyncPayload>,
        localDevice: DeviceRecord,
        scope: SyncScope,
        existingSelfDelta: SyncPayload? = null,
        activeDbEpoch: Long = 0L,
    ): SyncPayload {
        val base = baseSnapshot ?: SyncPayload()
        val peer = foldSnapshots(peerDeltas)

        val deltaHist = deltaEntries(
            merged = mergedLocal.history,
            base = base.history,
            peer = peer.history,
            enabled = scope.history,
            fallback = { existingSelfDelta?.history.orEmpty() },
            key = { it.parentId },
            aheadOfBase = { h, b -> h != b },
            aheadOfPeer = { h, p ->
                h.updateTime > p.updateTime ||
                    (h.updateTime == p.updateTime && (h.position != p.position || h.episodeId != p.episodeId))
            },
        )
        val deltaBmk = deltaEntries(
            merged = mergedLocal.bookmarks,
            base = base.bookmarks,
            peer = peer.bookmarks,
            enabled = scope.bookmarks,
            fallback = { existingSelfDelta?.bookmarks.orEmpty() },
            key = { it.id },
            aheadOfBase = { b, baseRow -> b != baseRow },
            aheadOfPeer = { b, p -> b.bookmarkedTime > p.bookmarkedTime },
        )
        val deltaWat = deltaEntries(
            merged = mergedLocal.watchedEpisodes,
            base = base.watchedEpisodes,
            peer = peer.watchedEpisodes,
            enabled = scope.history,
            fallback = { existingSelfDelta?.watchedEpisodes.orEmpty() },
            key = { it.id },
            aheadOfBase = { w, baseRow -> w.updatedAt > baseRow.updatedAt },
            aheadOfPeer = { w, p -> w.updatedAt > p.updatedAt },
        )
        val deltaEp = deltaEntries(
            merged = mergedLocal.episodeProgress,
            base = base.episodeProgress,
            peer = peer.episodeProgress,
            enabled = scope.history,
            fallback = { existingSelfDelta?.episodeProgress.orEmpty() },
            key = { it.episodeId },
            aheadOfBase = { ep, b -> progressFrac(ep) > progressFrac(b) + 0.005 },
            aheadOfPeer = { ep, p -> progressFrac(ep) > progressFrac(p) + 0.005 },
        )
        val deltaPlug = deltaEntries(
            merged = mergedLocal.plugins,
            base = base.plugins,
            peer = peer.plugins,
            enabled = scope.plugins,
            fallback = { existingSelfDelta?.plugins.orEmpty() },
            key = { canonicalPluginKey(it.internalName) },
            aheadOfBase = { pl, b -> pl.version > b.version || pl.updatedAt > b.updatedAt },
            aheadOfPeer = { pl, pr -> pl.version > pr.version || pl.updatedAt > pr.updatedAt },
        )
        val deltaSettings = deltaEntries(
            merged = mergedLocal.pluginSettings,
            base = base.pluginSettings,
            peer = peer.pluginSettings,
            enabled = scope.pluginSettings,
            fallback = { existingSelfDelta?.pluginSettings.orEmpty() },
            key = { it.key },
            aheadOfBase = { ps, b ->
                ps.updatedAt > b.updatedAt || (ps.updatedAt == b.updatedAt && (ps.valueType != b.valueType || ps.value != b.value))
            },
            aheadOfPeer = { ps, p ->
                ps.updatedAt > p.updatedAt || (ps.updatedAt == p.updatedAt && (ps.valueType != p.valueType || ps.value != p.value))
            },
        )

        val deltaRepos: List<String>
        val deltaRepoTimes: Map<String, Long>
        if (scope.plugins) {
            val baseRepoTimes = canonicalTimeMap(base.repoUpdatedAt)
            val peerRepoTimes = canonicalTimeMap(peer.repoUpdatedAt)
            val localRepoTimes = canonicalTimeMap(mergedLocal.repoUpdatedAt)
            val baseCanons = base.repos.mapTo(HashSet(), ::canonicalRepoUrl)
            val peerCanons = peer.repos.mapTo(HashSet(), ::canonicalRepoUrl)
            val selectedRepos = mutableListOf<String>()
            val selectedTimes = LinkedHashMap<String, Long>()
            mergedLocal.repos.forEach { url ->
                val canon = canonicalRepoUrl(url)
                if (canon.isBlank()) return@forEach
                val t = localRepoTimes[canon] ?: 0L
                val aheadOfBase = canon !in baseCanons || t > (baseRepoTimes[canon] ?: 0L)
                val aheadOfPeer = canon !in peerCanons || t > (peerRepoTimes[canon] ?: 0L)
                if (aheadOfBase && aheadOfPeer) {
                    selectedRepos += url
                    if (t > 0L) selectedTimes[url] = t
                }
            }
            deltaRepos = selectedRepos
            deltaRepoTimes = selectedTimes
        } else {
            deltaRepos = existingSelfDelta?.repos.orEmpty()
            deltaRepoTimes = existingSelfDelta?.repoUpdatedAt.orEmpty()
        }

        return SyncPayload(
            device = localDevice.deviceName,
            isNewDevice = false,
            account = mergedLocal.account,
            accountIndex = mergedLocal.accountIndex,
            history = deltaHist,
            bookmarks = deltaBmk,
            plugins = deltaPlug,
            repos = deltaRepos,
            historyTombstones = deltaTombstones(
                mergedLocal.historyTombstones, base.historyTombstones, peer.historyTombstones,
                scope.history, { existingSelfDelta?.historyTombstones.orEmpty() }, { it.id }, { it.time },
            ),
            bookmarkTombstones = deltaTombstones(
                mergedLocal.bookmarkTombstones, base.bookmarkTombstones, peer.bookmarkTombstones,
                scope.bookmarks, { existingSelfDelta?.bookmarkTombstones.orEmpty() }, { it.id }, { it.time },
            ),
            watchedEpisodes = deltaWat,
            episodeProgress = deltaEp,
            watchedTombstones = deltaTombstones(
                mergedLocal.watchedTombstones, base.watchedTombstones, peer.watchedTombstones,
                scope.history, { existingSelfDelta?.watchedTombstones.orEmpty() }, { it.id }, { it.time },
            ),
            pluginTombstones = deltaTombstones(
                mergedLocal.pluginTombstones, base.pluginTombstones, peer.pluginTombstones,
                scope.plugins, { existingSelfDelta?.pluginTombstones.orEmpty() }, { canonicalPluginKey(it.key) }, { it.time },
            ),
            repoTombstones = deltaTombstones(
                mergedLocal.repoTombstones, base.repoTombstones, peer.repoTombstones,
                scope.plugins, { existingSelfDelta?.repoTombstones.orEmpty() }, { canonicalRepoUrl(it.key) }, { it.time },
            ).filter { canonicalRepoUrl(it.key).isNotBlank() },
            repoUpdatedAt = deltaRepoTimes,
            pluginSettings = deltaSettings,
            pluginSettingTombstones = deltaTombstones(
                mergedLocal.pluginSettingTombstones, base.pluginSettingTombstones, peer.pluginSettingTombstones,
                scope.pluginSettings, { existingSelfDelta?.pluginSettingTombstones.orEmpty() }, { it.key }, { it.time },
            ),
            knownDevices = listOf(localDevice),
            dbEpoch = activeDbEpoch,
        ).reconciledCounts()
    }

    private fun progressFrac(row: EpisodeProgressRecord): Double =
        row.position.toDouble() / row.duration.coerceAtLeast(1L)

    private class FoldSlot<T>(val row: T, val origin: String)

    private inline fun <T, K> foldRecords(
        docs: List<SyncPayload>,
        items: (SyncPayload) -> List<T>,
        key: (T) -> K,
        time: (T) -> Long,
        tombTime: (T) -> Long?,
        isNewer: (T, String, T, String) -> Boolean,
    ): Pair<Map<K, T>, List<T>> {
        val byKey = LinkedHashMap<K, FoldSlot<T>>()
        docs.forEach { doc ->
            items(doc).forEach { row ->
                val k = key(row)
                val cur = byKey[k]
                if (cur == null || isNewer(row, doc.device, cur.row, cur.origin)) {
                    byKey[k] = FoldSlot(row, doc.device)
                }
            }
        }
        val unwrapped = byKey.mapValues { it.value.row }
        val live = unwrapped.values.filter { row -> (tombTime(row) ?: Long.MIN_VALUE) < time(row) }
        return unwrapped to live
    }

    private inline fun <T, K> deltaEntries(
        merged: List<T>,
        base: List<T>,
        peer: List<T>,
        enabled: Boolean,
        fallback: () -> List<T>,
        key: (T) -> K,
        aheadOfBase: (T, T) -> Boolean,
        aheadOfPeer: (T, T) -> Boolean,
    ): List<T> {
        if (!enabled) return fallback()
        val baseMap = base.associateBy(key)
        val peerMap = peer.associateBy(key)
        return merged.filter { item ->
            val k = key(item)
            val b = baseMap[k]
            if (b != null && !aheadOfBase(item, b)) return@filter false
            val p = peerMap[k]
            p == null || aheadOfPeer(item, p)
        }
    }

    private inline fun <T, K> deltaTombstones(
        merged: List<T>,
        base: List<T>,
        peer: List<T>,
        enabled: Boolean,
        fallback: () -> List<T>,
        key: (T) -> K,
        time: (T) -> Long,
    ): List<T> {
        if (!enabled) return fallback()
        val baseMap = base.associateBy(key)
        val peerMap = peer.associateBy(key)
        return merged.filter { tomb ->
            val k = key(tomb)
            val t = time(tomb)
            t > (baseMap[k]?.let(time) ?: -1L) && t > (peerMap[k]?.let(time) ?: -1L)
        }
    }

    private inline fun maxTombstones(
        docs: List<SyncPayload>,
        selector: (SyncPayload) -> List<Tombstone>,
    ): Map<Int, Tombstone> {
        val map = LinkedHashMap<Int, Tombstone>()
        docs.forEach { doc ->
            selector(doc).forEach { t ->
                val cur = map[t.id]
                if (cur == null || t.time > cur.time) map[t.id] = t
            }
        }
        return map
    }

    private inline fun maxKeyTombstones(
        docs: List<SyncPayload>,
        selector: (SyncPayload) -> List<KeyTombstone>,
        canonicalize: (String) -> String,
    ): Map<String, KeyTombstone> {
        val map = LinkedHashMap<String, KeyTombstone>()
        docs.forEach { doc ->
            selector(doc).forEach { t ->
                val k = canonicalize(t.key)
                if (k.isBlank()) return@forEach
                val cur = map[k]
                if (cur == null || t.time > cur.time) map[k] = t
            }
        }
        return map
    }
}
