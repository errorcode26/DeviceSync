package com.devicesync

data class SyncPayload(
    val device: String = "device",
    val isNewDevice: Boolean = false,
    val account: String = "",
    val accountIndex: Int = -1,
    val historyCount: Int = 0,
    val bookmarkCount: Int = 0,
    val newestHistoryTime: Long = 0L,
    val newestBookmarkTime: Long = 0L,
    val history: List<HistoryRecord> = emptyList(),
    val bookmarks: List<BookmarkRecord> = emptyList(),
    val plugins: List<PluginRecord> = emptyList(),
    val repos: List<String> = emptyList(),
    val historyTombstones: List<Tombstone> = emptyList(),
    val bookmarkTombstones: List<Tombstone> = emptyList(),
    val warnings: List<String> = emptyList(),
    val watchedCount: Int = 0,
    val watchedEpisodes: List<WatchedEpisodeRecord> = emptyList(),
    val episodeProgress: List<EpisodeProgressRecord> = emptyList(),
    val watchedTombstones: List<Tombstone> = emptyList(),
    val knownDevices: List<DeviceRecord> = emptyList(),
    val pluginTombstones: List<KeyTombstone> = emptyList(),
    val repoTombstones: List<KeyTombstone> = emptyList(),
    val repoUpdatedAt: Map<String, Long> = emptyMap(),
    val pluginSettings: List<PluginSettingRecord> = emptyList(),
    val pluginSettingTombstones: List<KeyTombstone> = emptyList(),
    val dbEpoch: Long = 0L,
    val hlcTime: Long = 0L,
    val hlcLogical: Int = 0,
) {
    /** Merges known device heartbeats cleanly and prunes legacy ghost duplicates. */
    fun withMergedDevice(
        localDevice: DeviceRecord,
        remoteDevices: List<DeviceRecord> = emptyList(),
        excludeIds: Set<String> = emptySet(),
        resetLegacy: Boolean = false,
        now: Long = SyncClock.nowUtcMs(),
    ): SyncPayload {
        val combined = knownDevices + remoteDevices + localDevice
        return copy(
            knownDevices = DeviceRecord.normalizeDevices(
                devices = combined,
                selfDeviceId = localDevice.deviceId,
                excludeIds = excludeIds,
                resetLegacy = resetLegacy,
                now = now,
            ),
        )
    }

    /** Deduplicates rows & repairs drift between header counts/timestamps and actual row lists. */
    fun reconciledCounts(): SyncPayload {
        val dedupHistory = linkedMapOf<Int, HistoryRecord>()
        history.forEach { row ->
            val cur = dedupHistory[row.parentId]
            if (cur == null || row.updateTime > cur.updateTime ||
                (row.updateTime == cur.updateTime && row.position > cur.position)
            ) {
                dedupHistory[row.parentId] = row
            }
        }
        val dedupBookmarks = linkedMapOf<Int, BookmarkRecord>()
        bookmarks.forEach { row ->
            val cur = dedupBookmarks[row.id]
            if (cur == null || row.bookmarkedTime > cur.bookmarkedTime ||
                (row.bookmarkedTime == cur.bookmarkedTime && row.latestUpdatedTime > cur.latestUpdatedTime)
            ) {
                dedupBookmarks[row.id] = row
            }
        }
        val dedupWatched = linkedMapOf<Int, WatchedEpisodeRecord>()
        watchedEpisodes.forEach { row ->
            val cur = dedupWatched[row.id]
            if (cur == null || row.updatedAt > cur.updatedAt) dedupWatched[row.id] = row
        }
        val dedupProgress = linkedMapOf<Int, EpisodeProgressRecord>()
        episodeProgress.forEach { row ->
            val cur = dedupProgress[row.episodeId]
            val ratio = row.position.toDouble() / row.duration.coerceAtLeast(1L)
            val curRatio = cur?.let { it.position.toDouble() / it.duration.coerceAtLeast(1L) } ?: -1.0
            if (cur == null || ratio > curRatio) dedupProgress[row.episodeId] = row
        }
        val dedupPlugins = linkedMapOf<String, PluginRecord>()
        plugins.forEach { row ->
            val key = row.internalName.trim().lowercase()
            if (key.isEmpty()) return@forEach
            val cur = dedupPlugins[key]
            if (cur == null || row.version > cur.version ||
                (row.version == cur.version && row.updatedAt > cur.updatedAt)
            ) {
                dedupPlugins[key] = row
            }
        }
        val dedupReposByCanon = linkedMapOf<String, String>()
        repos.forEach { url ->
            val canon = MergePlanner.canonicalRepoUrl(url)
            if (canon.isNotBlank()) dedupReposByCanon.putIfAbsent(canon, url.trim())
        }
        val dedupSettings = linkedMapOf<String, PluginSettingRecord>()
        pluginSettings.forEach { row ->
            val cur = dedupSettings[row.key]
            if (cur == null || row.updatedAt > cur.updatedAt) dedupSettings[row.key] = row
        }

        fun maxIntTombs(list: List<Tombstone>): List<Tombstone> =
            list.groupBy { it.id }.map { (id, group) -> Tombstone(id, group.maxOf { it.time }) }

        fun maxKeyTombs(list: List<KeyTombstone>, canon: (String) -> String = { it }): List<KeyTombstone> {
            val out = linkedMapOf<String, KeyTombstone>()
            list.forEach { t ->
                val k = canon(t.key)
                if (k.isBlank()) return@forEach
                val cur = out[k]
                if (cur == null || t.time > cur.time) out[k] = t
            }
            return out.values.toList()
        }

        val cleanHistory = dedupHistory.values.toList()
        val cleanBookmarks = dedupBookmarks.values.toList()
        val cleanWatched = dedupWatched.values.toList()
        val cleanProgress = dedupProgress.values.toList()
        val cleanPlugins = dedupPlugins.values.toList()
        val cleanRepos = dedupReposByCanon.values.toList()
        val cleanSettings = dedupSettings.values.toList()

        return copy(
            isNewDevice = cleanHistory.isEmpty() && cleanBookmarks.isEmpty() && cleanPlugins.isEmpty() &&
                cleanWatched.isEmpty() && cleanProgress.isEmpty() && cleanSettings.isEmpty(),
            historyCount = cleanHistory.size,
            bookmarkCount = cleanBookmarks.size,
            watchedCount = maxOf(watchedCount, cleanWatched.size),
            newestHistoryTime = maxOf(newestHistoryTime, cleanHistory.maxOfOrNull { it.updateTime } ?: 0L),
            newestBookmarkTime = maxOf(newestBookmarkTime, cleanBookmarks.maxOfOrNull { it.bookmarkedTime } ?: 0L),
            history = cleanHistory,
            bookmarks = cleanBookmarks,
            plugins = cleanPlugins,
            repos = cleanRepos,
            watchedEpisodes = cleanWatched,
            episodeProgress = cleanProgress,
            historyTombstones = maxIntTombs(historyTombstones),
            bookmarkTombstones = maxIntTombs(bookmarkTombstones),
            watchedTombstones = maxIntTombs(watchedTombstones),
            pluginTombstones = maxKeyTombs(pluginTombstones) { it.trim().lowercase() },
            repoTombstones = maxKeyTombs(repoTombstones, MergePlanner::canonicalRepoUrl),
            pluginSettings = cleanSettings,
            pluginSettingTombstones = maxKeyTombs(pluginSettingTombstones),
            warnings = emptyList(),
        )
    }

    /** Keeps only the sections the user asked to sync. */
    fun filtered(scope: SyncScope): SyncPayload = copy(
        history = if (scope.history) history else emptyList(),
        historyTombstones = if (scope.history) historyTombstones else emptyList(),
        watchedEpisodes = if (scope.history) watchedEpisodes else emptyList(),
        episodeProgress = if (scope.history) episodeProgress else emptyList(),
        watchedTombstones = if (scope.history) watchedTombstones else emptyList(),
        bookmarks = if (scope.bookmarks) bookmarks else emptyList(),
        bookmarkTombstones = if (scope.bookmarks) bookmarkTombstones else emptyList(),
        plugins = if (scope.plugins) plugins else emptyList(),
        repos = if (scope.plugins) repos else emptyList(),
        pluginTombstones = if (scope.plugins) pluginTombstones else emptyList(),
        repoTombstones = if (scope.plugins) repoTombstones else emptyList(),
        repoUpdatedAt = if (scope.plugins) repoUpdatedAt else emptyMap(),
        pluginSettings = if (scope.pluginSettings) pluginSettings else emptyList(),
        pluginSettingTombstones = if (scope.pluginSettings) pluginSettingTombstones else emptyList(),
    )
}
