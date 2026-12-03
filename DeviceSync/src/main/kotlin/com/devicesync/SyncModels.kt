package com.devicesync

import java.util.Locale

/**
 * Everything exchanged between two devices. Plain Kotlin on purpose so merge rules
 * and preview logic stay unit-testable on JVM without Android.
 */

data class HistoryRecord(
    val parentId: Int,
    val episodeId: Int?,
    val episode: Int?,
    val season: Int?,
    val updateTime: Long,
    val isFromDownload: Boolean,
    val name: String,
    val url: String,
    val apiName: String,
    val type: String,
    val poster: String?,
    val position: Long,
    val duration: Long,
)

data class BookmarkRecord(
    val id: Int,
    val watchState: Int,
    val bookmarkedTime: Long,
    val latestUpdatedTime: Long,
    val name: String,
    val url: String,
    val apiName: String,
    val type: String,
    val posterUrl: String?,
    val year: Int?,
    val plot: String?,
)

data class PluginRecord(
    val internalName: String,
    val version: Int,
    val fileName: String,
    val sha256: String,
    val size: Long,
    val repositoryUrl: String,
    val url: String?,
    val updatedAt: Long = 0L,
)

data class Tombstone(val id: Int, val time: Long)

data class KeyTombstone(val key: String, val time: Long)

data class PluginSettingRecord(
    val key: String,
    val valueType: String,
    val value: String,
    val updatedAt: Long,
)

data class WatchedEpisodeRecord(val id: Int, val updatedAt: Long)

data class EpisodeProgressRecord(
    val episodeId: Int,
    val position: Long,
    val duration: Long,
)

data class DeviceDisplayItem(
    val deviceId: String,
    val label: String,
    val tag: String?,
    val timeText: String,
    val isSelf: Boolean,
)

data class DeviceRecord(
    val deviceId: String,
    val deviceName: String,
    val accountIndex: Int,
    val accountName: String,
    val lastSeenAt: Long,
) {
    companion object {
        const val HW_ID_PREFIX = "h-"
        private const val HW_TTL_MS = 90L * 24 * 60 * 60 * 1000
        private const val LEGACY_TTL_MS = 7L * 24 * 60 * 60 * 1000

        /**
         * Canonical deduplication & ghost pruning:
         * - Keeps permanent hardware IDs (`h-...`) unique per physical device.
         * - Removes legacy pre-v23 random IDs matching any active `h-` device name,
         *   collapses remaining same-model legacy rows to the newest one, and drops >7d legacy ghosts.
         */
        fun normalizeDevices(
            devices: List<DeviceRecord>,
            selfDeviceId: String? = null,
            excludeIds: Set<String> = emptySet(),
            resetLegacy: Boolean = false,
            now: Long = SyncClock.nowUtcMs(),
        ): List<DeviceRecord> {
            val byId = devices
                .filter { it.deviceId.isNotBlank() && it.deviceId !in excludeIds }
                .groupBy { it.deviceId }
                .mapValues { (_, rows) -> rows.maxByOrNull { it.lastSeenAt }!! }
                .values

            val hw = byId.filter {
                it.deviceId.startsWith(HW_ID_PREFIX) && it.lastSeenAt >= now - HW_TTL_MS
            }
            val hwNames = hw.map { it.deviceName.trim().lowercase() }.toSet()

            val legacy = if (resetLegacy) {
                emptyList()
            } else {
                byId.filter {
                    !it.deviceId.startsWith(HW_ID_PREFIX) &&
                        it.lastSeenAt >= now - LEGACY_TTL_MS &&
                        it.deviceName.trim().lowercase() !in hwNames
                }
                    .groupBy { it.deviceName.ifBlank { "Device" }.trim().lowercase() }
                    .mapValues { (_, rows) -> rows.maxByOrNull { it.lastSeenAt }!! }
                    .values
            }

            return (hw + legacy)
                .sortedWith(
                    compareByDescending<DeviceRecord> { it.deviceId == selfDeviceId }
                        .thenByDescending { it.lastSeenAt }
                )
                .take(20)
        }

        /** Builds readable rows for the Repo card, adding a 4-char tag only on true same-model collisions. */
        fun displayList(
            devices: List<DeviceRecord>,
            selfDeviceId: String?,
            now: Long = SyncClock.nowUtcMs(),
        ): List<DeviceDisplayItem> {
            val normalized = normalizeDevices(devices, selfDeviceId = selfDeviceId, now = now)
            if (normalized.isEmpty()) return emptyList()

            val nameCounts = normalized.groupingBy {
                it.deviceName.ifBlank { "Device" }.trim().lowercase()
            }.eachCount()

            return normalized.map { dev ->
                val rawName = dev.deviceName.ifBlank { "Device" }.trim()
                val shortName = if (rawName.length <= 20) rawName else rawName.take(19) + "…"
                val collides = (nameCounts[rawName.lowercase()] ?: 0) > 1
                val shortTag = dev.deviceId.removePrefix(HW_ID_PREFIX).take(4).takeIf { collides && it.isNotBlank() }
                DeviceDisplayItem(
                    deviceId = dev.deviceId,
                    label = shortName,
                    tag = shortTag,
                    timeText = SyncPreview.relative(dev.lastSeenAt, now),
                    isSelf = dev.deviceId == selfDeviceId,
                )
            }
        }
    }
}

data class SyncScope(
    val plugins: Boolean,
    val history: Boolean,
    val bookmarks: Boolean,
    val pluginSettings: Boolean = plugins,
) {
    val any: Boolean get() = plugins || history || bookmarks || pluginSettings

    fun asQuery(): String = buildString {
        append("plugins=").append(if (plugins) 1 else 0)
        append("&history=").append(if (history) 1 else 0)
        append("&bookmarks=").append(if (bookmarks) 1 else 0)
        append("&pluginSettings=").append(if (pluginSettings) 1 else 0)
    }

    companion object {
        val ALL = SyncScope(plugins = true, history = true, bookmarks = true, pluginSettings = true)

        fun fromQuery(value: (String) -> String?): SyncScope {
            val plugins = value("plugins") == "1"
            val pluginSettings = value("pluginSettings")?.let { it == "1" } ?: plugins
            return SyncScope(
                plugins = plugins,
                history = value("history") == "1",
                bookmarks = value("bookmarks") == "1",
                pluginSettings = pluginSettings,
            )
        }
    }
}

data class DeviceInventory(
    val history: Int,
    val bookmarks: Int,
    val plugins: Int,
    val watched: Int = 0,
) {
    val isNew: Boolean get() = history == 0 && bookmarks == 0 && plugins == 0 && watched == 0

    fun describe(): String = when {
        isNew -> "new device, nothing to overwrite"
        watched > 0 -> "$history history, $watched watched, $bookmarks bookmarks, $plugins plugins"
        else -> "$history history, $bookmarks bookmarks, $plugins plugins"
    }
}

enum class VerdictKind {
    IN_SYNC,
    PEER_NEWER,
    LOCAL_NEWER,
    DIFFERENT_CHANGES,
    PEER_EMPTY,
    LOCAL_EMPTY,
    PROFILE_MISMATCH,
}

data class SyncVerdict(
    val kind: VerdictKind,
    val badge: String,
    val title: String,
    val detail: String,
    val remoteSummary: String,
)

/**
 * Preview built from both manifests before anything is written so the UI can show
 * which device holds the newest data and detect profile mismatches.
 */
data class SyncPreview(
    val localName: String,
    val peerName: String,
    val localAccount: String,
    val peerAccount: String,
    val localAccountIndex: Int = -1,
    val peerAccountIndex: Int = -1,
    val local: DeviceInventory,
    val peer: DeviceInventory,
    val localNewestHistory: Long = 0L,
    val peerNewestHistory: Long = 0L,
    val localNewestBookmark: Long = 0L,
    val peerNewestBookmark: Long = 0L,
    val knownDevices: List<DeviceRecord> = emptyList(),
) {
    /**
     * Profiles are keyed by index rather than name since devices may name slot 0 differently;
     * names are only a fallback for older payloads with no index.
     */
    val accountsMatch: Boolean
        get() = when {
            localAccountIndex >= 0 && peerAccountIndex >= 0 ->
                localAccountIndex == peerAccountIndex
            localAccount.isBlank() || peerAccount.isBlank() -> true
            else -> localAccount.equals(peerAccount, ignoreCase = true)
        }

    val peerIsNew: Boolean get() = peer.isNew
    val localIsNew: Boolean get() = local.isNew

    /** Concise status verdict answering what was found, which side is newer, and what gets updated. */
    fun verdict(remoteLabel: String = peerName, now: Long = SyncClock.nowUtcMs()): SyncVerdict {
        val mineTime = maxOf(localNewestHistory, localNewestBookmark)
        val theirsTime = maxOf(peerNewestHistory, peerNewestBookmark)
        val peerDesc = peer.describe()

        if (!accountsMatch) {
            return SyncVerdict(
                kind = VerdictKind.PROFILE_MISMATCH,
                badge = "WRONG PROFILE",
                title = "Profile mismatch",
                detail = "Here: ${profile(localAccount, localAccountIndex)} · $remoteLabel: ${profile(peerAccount, peerAccountIndex)}",
                remoteSummary = peerDesc,
            )
        }
        if (peerIsNew && !localIsNew) {
            return SyncVerdict(
                kind = VerdictKind.PEER_EMPTY,
                badge = "UPLOAD READY",
                title = "$remoteLabel empty",
                detail = "Sync Now uploads your data.",
                remoteSummary = peerDesc,
            )
        }
        if (localIsNew && !peerIsNew) {
            return SyncVerdict(
                kind = VerdictKind.LOCAL_EMPTY,
                badge = "DOWNLOAD READY",
                title = "Backup from $peerName",
                detail = "Sync Now downloads everything here.",
                remoteSummary = peerDesc,
            )
        }
        if (theirsTime > mineTime) {
            return SyncVerdict(
                kind = VerdictKind.PEER_NEWER,
                badge = "UPDATE READY",
                title = "$remoteLabel is newer · ${relative(theirsTime, now)}",
                detail = "Latest from $peerName. Sync Now pulls updates.",
                remoteSummary = peerDesc,
            )
        }
        if (mineTime > theirsTime) {
            return SyncVerdict(
                kind = VerdictKind.LOCAL_NEWER,
                badge = "LOCAL NEWER",
                title = "This device is newer · ${relative(mineTime, now)}",
                detail = "Sync Now uploads new changes.",
                remoteSummary = peerDesc,
            )
        }
        if (local != peer) {
            return SyncVerdict(
                kind = VerdictKind.DIFFERENT_CHANGES,
                badge = "MERGE READY",
                title = "Both sides changed",
                detail = "Sync Now merges both sides.",
                remoteSummary = peerDesc,
            )
        }
        return SyncVerdict(
            kind = VerdictKind.IN_SYNC,
            badge = "IN SYNC",
            title = "Up to date",
            detail = if (mineTime > 0L) "Updated ${relative(mineTime, now)}." else "No watch data yet.",
            remoteSummary = peerDesc,
        )
    }

    /** One line summarizing the upcoming merge. */
    fun headline(): String = when {
        peerIsNew -> "$peerName is empty. It will receive everything from this device."
        localIsNew -> "This device is empty. It will receive everything from $peerName."
        else -> "Both devices merge. Nothing here is replaced unless the other copy is newer."
    }

    fun detailLines(now: Long = SyncClock.nowUtcMs()): List<String> = buildList {
        add("This device: ${local.describe()}")
        add("Other device: ${peer.describe()}")
        if (!accountsMatch) {
            add(
                "Different profiles: this device is on ${profile(localAccount, localAccountIndex)}, " +
                    "the other on ${profile(peerAccount, peerAccountIndex)}. " +
                    "Switch both to the same profile before syncing."
            )
        }
        add("Newest history: ${newestSide(localNewestHistory, peerNewestHistory, now)}")
        add("Newest bookmarks: ${newestSide(localNewestBookmark, peerNewestBookmark, now)}")
    }

    private fun newestSide(mine: Long, theirs: Long, now: Long): String = when {
        mine <= 0L && theirs <= 0L -> "none on either device"
        theirs > mine -> "$peerName, ${relative(theirs, now)}"
        mine > theirs -> "this device, ${relative(mine, now)}"
        else -> "same on both, ${relative(mine, now)}"
    }

    private fun profile(name: String, index: Int): String = when {
        name.isNotBlank() && index >= 0 -> "\"$name\" (profile ${index + 1})"
        name.isNotBlank() -> "\"$name\""
        index >= 0 -> "profile ${index + 1}"
        else -> "an unknown profile"
    }

    companion object {
        fun from(local: SyncPayload, peer: SyncPayload): SyncPreview = SyncPreview(
            localName = local.device,
            peerName = peer.device,
            localAccount = local.account,
            peerAccount = peer.account,
            localAccountIndex = local.accountIndex,
            peerAccountIndex = peer.accountIndex,
            local = DeviceInventory(local.historyCount, local.bookmarkCount, local.plugins.size, local.watchedCount),
            peer = DeviceInventory(peer.historyCount, peer.bookmarkCount, peer.plugins.size, peer.watchedCount),
            localNewestHistory = local.newestHistoryTime,
            peerNewestHistory = peer.newestHistoryTime,
            localNewestBookmark = local.newestBookmarkTime,
            peerNewestBookmark = peer.newestBookmarkTime,
            knownDevices = (local.knownDevices + peer.knownDevices)
                .groupBy { it.deviceId }
                .mapValues { (_, list) -> list.maxByOrNull { it.lastSeenAt }!! }
                .values
                .sortedByDescending { it.lastSeenAt },
        )

        fun relative(time: Long, now: Long = SyncClock.nowUtcMs()): String {
            if (time <= 0L) return "never"
            val delta = (now - time).coerceAtLeast(0L)
            val minutes = delta / 60_000
            val hours = delta / 3_600_000
            val days = delta / 86_400_000
            return when {
                minutes < 1 -> "just now"
                minutes < 60 -> "$minutes min ago"
                hours < 24 -> if (hours == 1L) "1 hour ago" else "$hours hours ago"
                days == 1L -> "yesterday"
                days < 30 -> "$days days ago"
                days < 365 -> "${days / 30} months ago"
                else -> "over a year ago"
            }
        }
    }
}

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

data class SyncResult(
    val ok: Boolean,
    val message: String? = null,
    val durationMs: Long = 0L,
    val historyAdded: Int = 0,
    val historyUpdated: Int = 0,
    val historyDeleted: Int = 0,
    val bookmarksAdded: Int = 0,
    val bookmarksUpdated: Int = 0,
    val bookmarksDeleted: Int = 0,
    val pluginsInstalled: Int = 0,
    val pluginsSent: Int = 0,
    val reposAdded: Int = 0,
    val peerDevice: String? = null,
    val peerWasNew: Boolean = false,
    val errors: List<String> = emptyList(),
    val watchedAdded: Int = 0,
    val watchedDeleted: Int = 0,
    val progressUpdated: Int = 0,
    val pluginsDeleted: Int = 0,
    val reposDeleted: Int = 0,
    val settingsUpdated: Int = 0,
    val settingsDeleted: Int = 0,
    val pluginsRepaired: Int = 0,
    val pushed: Boolean = false,
    val resetDetected: Boolean = false,
    val localThrottleWaitMs: Long = 0L,
) {
    val localChangeCount: Int
        get() = historyAdded + historyUpdated + historyDeleted +
            bookmarksAdded + bookmarksUpdated + bookmarksDeleted +
            pluginsInstalled + pluginsDeleted + reposAdded + reposDeleted +
            watchedAdded + watchedDeleted + progressUpdated +
            settingsUpdated + settingsDeleted + pluginsRepaired

    fun shortBannerText(): String {
        if (!ok) return "Sync paused · Check DeviceSync"
        val parts = buildList {
            val hist = historyAdded + historyUpdated + historyDeleted
            if (hist > 0) add("$hist history")
            val bmk = bookmarksAdded + bookmarksUpdated + bookmarksDeleted
            if (bmk > 0) add("$bmk bookmark${if (bmk == 1) "" else "s"}")
            val wat = watchedAdded + watchedDeleted
            if (wat > 0) add("$wat watched")
            val plug = pluginsInstalled + pluginsDeleted + pluginsRepaired
            if (plug > 0) add("$plug plugin${if (plug == 1) "" else "s"}")
            val rep = reposAdded + reposDeleted
            if (rep > 0 && plug == 0) add("$rep repo${if (rep == 1) "" else "s"}")
            val sett = settingsUpdated + settingsDeleted
            if (sett > 0) add("$sett setting${if (sett == 1) "" else "s"}")
        }
        return if (parts.isEmpty()) {
            if (pushed) "Synced to cloud" else "Cloud in sync"
        } else {
            "Synced · ${parts.joinToString(", ")}"
        }
    }

    fun summary(): String {
        if (!ok) return message ?: "Sync failed."

        val lines = mutableListOf<String>()

        if (peerWasNew && peerDevice != null) {
            lines += "$peerDevice was empty, so it received a full copy."
        }

        val history = historyAdded + historyUpdated + historyDeleted
        if (history > 0) {
            lines += "History: $historyAdded new, $historyUpdated updated, $historyDeleted removed"
        }

        val watched = watchedAdded + watchedDeleted
        if (watched > 0) {
            lines += "Watched episodes: $watchedAdded marked, $watchedDeleted unmarked"
        }

        if (progressUpdated > 0) {
            lines += "Episode progress: $progressUpdated updated"
        }

        val bookmarks = bookmarksAdded + bookmarksUpdated + bookmarksDeleted
        if (bookmarks > 0) {
            lines += "Bookmarks: $bookmarksAdded new, $bookmarksUpdated updated, $bookmarksDeleted removed"
        }

        if (pluginsInstalled > 0) lines += "Plugins installed: $pluginsInstalled"
        if (pluginsRepaired > 0) lines += "Plugins repaired: $pluginsRepaired"
        if (pluginsDeleted > 0) lines += "Plugins removed: $pluginsDeleted"
        if (pluginsSent > 0) lines += "Plugins sent: $pluginsSent"
        if (reposAdded > 0) lines += "Repositories added: $reposAdded"
        if (reposDeleted > 0) lines += "Repositories removed: $reposDeleted"
        if (settingsUpdated > 0) lines += "Plugin settings updated: $settingsUpdated"
        if (settingsDeleted > 0) lines += "Plugin settings cleared: $settingsDeleted"

        if (!message.isNullOrBlank()) {
            lines.add(0, message)
        } else if (lines.isEmpty()) {
            lines += "Already up to date."
        }

        lines += "Finished in " + String.format(Locale.US, "%.1f", durationMs / 1000.0) + "s"

        if (errors.isNotEmpty()) {
            lines += "Problems:"
            errors.take(6).forEach { lines += "- $it" }
            if (errors.size > 6) lines += "- and ${errors.size - 6} more"
        }

        return lines.joinToString("\n")
    }
}
