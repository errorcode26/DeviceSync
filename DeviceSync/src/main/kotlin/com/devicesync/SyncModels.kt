package com.devicesync

import java.util.Locale

/**
 * Everything exchanged between two devices. This file is plain Kotlin on
 * purpose: the merge rules can be unit tested without Android.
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
         * - Automatically removes legacy pre-v23 random IDs matching any active `h-` device name,
         *   collapses remaining same-model legacy rows to the newest one, and drops >7d legacy ghosts.
         */
        fun normalizeDevices(
            devices: List<DeviceRecord>,
            selfDeviceId: String? = null,
            excludeIds: Set<String> = emptySet(),
            resetLegacy: Boolean = false,
            now: Long = System.currentTimeMillis(),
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
            now: Long = System.currentTimeMillis(),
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

        fun formatSummary(
            devices: List<DeviceRecord>,
            selfDeviceId: String?,
            maxShown: Int = 3,
            now: Long = System.currentTimeMillis(),
        ): String {
            val items = displayList(devices, selfDeviceId, now)
            if (items.isEmpty()) return ""
            val rendered = items.take(maxShown).joinToString(" · ") { item ->
                val name = if (item.tag != null) "${item.label} · ${item.tag}" else item.label
                if (item.isSelf) "$name (You · ${item.timeText})" else "$name (${item.timeText})"
            }
            val extra = if (items.size > maxShown) " +${items.size - maxShown}" else ""
            return "Devices (${items.size}): $rendered$extra"
        }
    }
}

data class SyncScope(
    val plugins: Boolean,
    val history: Boolean,
    val bookmarks: Boolean,
) {
    val any: Boolean get() = plugins || history || bookmarks

    fun asQuery(): String = buildString {
        append("plugins=").append(if (plugins) 1 else 0)
        append("&history=").append(if (history) 1 else 0)
        append("&bookmarks=").append(if (bookmarks) 1 else 0)
    }

    companion object {
        val ALL = SyncScope(plugins = true, history = true, bookmarks = true)

        fun fromQuery(value: (String) -> String?): SyncScope = SyncScope(
            plugins = value("plugins") == "1",
            history = value("history") == "1",
            bookmarks = value("bookmarks") == "1",
        )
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
 * What the user is about to do, in words, before anything is written.
 * Built from the two manifests so the screen can show which device holds the
 * newest data and which direction the copy will go.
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
     * Profiles are identified by index, not by name: two devices may both be
     * on profile 0 while calling it something different. Names are only a
     * fallback for older payloads that carry no index.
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
    fun verdict(remoteLabel: String = peerName, now: Long = System.currentTimeMillis()): SyncVerdict {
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

    /** One line that says what is about to happen. */
    fun headline(): String = when {
        peerIsNew -> "$peerName is empty. It will receive everything from this device."
        localIsNew -> "This device is empty. It will receive everything from $peerName."
        else -> "Both devices merge. Nothing here is replaced unless the other copy is newer."
    }

    fun detailLines(now: Long = System.currentTimeMillis()): List<String> = buildList {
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

        fun relative(time: Long, now: Long = System.currentTimeMillis()): String {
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
) {
    /** Merges known device heartbeats cleanly and prunes legacy ghost duplicates. */
    fun withMergedDevice(
        localDevice: DeviceRecord,
        remoteDevices: List<DeviceRecord> = emptyList(),
        excludeIds: Set<String> = emptySet(),
        resetLegacy: Boolean = false,
        now: Long = System.currentTimeMillis(),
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

    /** Repairs drift between header counts/timestamps and actual row lists. */
    fun reconciledCounts(): SyncPayload = copy(
        isNewDevice = history.isEmpty() && bookmarks.isEmpty() && plugins.isEmpty() &&
            watchedEpisodes.isEmpty() && episodeProgress.isEmpty(),
        historyCount = history.size,
        bookmarkCount = bookmarks.size,
        watchedCount = maxOf(watchedCount, watchedEpisodes.size),
        newestHistoryTime = maxOf(newestHistoryTime, history.maxOfOrNull { it.updateTime } ?: 0L),
        newestBookmarkTime = maxOf(newestBookmarkTime, bookmarks.maxOfOrNull { it.bookmarkedTime } ?: 0L),
        warnings = emptyList(),
    )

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
    )
}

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
) {
    val isEmpty: Boolean
        get() = historyWrites.isEmpty() && historyDeletes.isEmpty() &&
            bookmarkWrites.isEmpty() && bookmarkDeletes.isEmpty() &&
            pluginsToInstall.isEmpty() && pluginsToDelete.isEmpty() &&
            reposToAdd.isEmpty() && reposToDelete.isEmpty() &&
            watchedWrites.isEmpty() && watchedDeletes.isEmpty() &&
            episodeProgressWrites.isEmpty() && episodeProgressDeletes.isEmpty()
}

/**
 * Merges local state with remote state using last-write-wins + tombstones so deletions stick.
 */
object MergePlanner {

    fun plan(local: SyncPayload, remote: SyncPayload): MergePlan {
        val localHistory = local.history.associateBy { it.parentId }
        val localHistoryTombstones = local.historyTombstones.associateBy { it.id }
        val incomingHistory = remote.history
            .groupBy { it.parentId }
            .mapValues { (_, rows) -> rows.maxByOrNull { it.updateTime }!! }

        val historyWrites = mutableListOf<HistoryRecord>()
        var historyAdded = 0
        var historyUpdated = 0
        val writtenHistory = mutableSetOf<Int>()
        val suppressedHistory = mutableSetOf<Int>()

        incomingHistory.forEach { (id, record) ->
            val remoteTomb = remote.historyTombstones.firstOrNull { it.id == id }
            if (remoteTomb != null && remoteTomb.time >= record.updateTime) {
                suppressedHistory += id
                return@forEach
            }

            // If we deleted this show locally after the remote timestamp, don't let the cloud copy resurrect it.
            val localTomb = localHistoryTombstones[id]
            if (localTomb != null && localTomb.time >= record.updateTime) {
                suppressedHistory += id
                return@forEach
            }

            val mine = localHistory[id]
            when {
                mine == null -> {
                    historyWrites += record
                    historyAdded++
                    writtenHistory += id
                }
                record.updateTime > mine.updateTime -> {
                    historyWrites += record
                    historyUpdated++
                    writtenHistory += id
                }
            }
        }

        val historyDeletes = remote.historyTombstones.mapNotNull { tomb ->
            if (tomb.id in writtenHistory) return@mapNotNull null
            val mine = localHistory[tomb.id] ?: return@mapNotNull null
            if (mine.updateTime <= tomb.time) tomb.id else null
        }.distinct()

        val liveHistory = (localHistory.keys - historyDeletes.toSet()) + writtenHistory
        val historyTombstonesToStore = remote.historyTombstones.filter { it.id !in liveHistory }

        val localBookmarks = local.bookmarks.associateBy { it.id }
        val localBookmarkTombstones = local.bookmarkTombstones.associateBy { it.id }
        val incomingBookmarks = remote.bookmarks
            .groupBy { it.id }
            .mapValues { (_, rows) -> rows.maxByOrNull { it.bookmarkedTime }!! }

        val bookmarkWrites = mutableListOf<BookmarkRecord>()
        var bookmarksAdded = 0
        var bookmarksUpdated = 0
        val writtenBookmarks = mutableSetOf<Int>()

        incomingBookmarks.forEach { (id, record) ->
            val remoteTomb = remote.bookmarkTombstones.firstOrNull { it.id == id }
            if (remoteTomb != null && remoteTomb.time >= record.bookmarkedTime) return@forEach

            // Respect our own local bookmark deletes too so un-bookmarked items don't bounce right back.
            val localTomb = localBookmarkTombstones[id]
            if (localTomb != null && localTomb.time >= record.bookmarkedTime) return@forEach

            val mine = localBookmarks[id]
            when {
                mine == null -> {
                    bookmarkWrites += record
                    bookmarksAdded++
                    writtenBookmarks += id
                }
                record.bookmarkedTime > mine.bookmarkedTime -> {
                    bookmarkWrites += record
                    bookmarksUpdated++
                    writtenBookmarks += id
                }
            }
        }

        val bookmarkDeletes = remote.bookmarkTombstones.mapNotNull { tomb ->
            if (tomb.id in writtenBookmarks) return@mapNotNull null
            val mine = localBookmarks[tomb.id] ?: return@mapNotNull null
            if (mine.bookmarkedTime <= tomb.time) tomb.id else null
        }.distinct()

        val liveBookmarks = (localBookmarks.keys - bookmarkDeletes.toSet()) + writtenBookmarks
        val bookmarkTombstonesToStore = remote.bookmarkTombstones.filter { it.id !in liveBookmarks }

        // Note to self from v23: yes, making plugins add-only turned uninstall into an infinite zombie loop.
        // Now plugins AND user repos get proper tombstones too so deleted actually stays dead.
        val localPlugins = local.plugins.associateBy { it.internalName }
        val localPluginTombs = local.pluginTombstones.associateBy { it.key }
        val remotePluginTombs = remote.pluginTombstones.associateBy { it.key }
        val writtenPlugins = mutableSetOf<String>()
        val pluginsToInstall = remote.plugins.filter { candidate ->
            if (candidate.internalName.equals("DeviceSync", ignoreCase = true)) return@filter false
            val remoteTomb = remotePluginTombs[candidate.internalName]
            if (remoteTomb != null && remoteTomb.time >= candidate.updatedAt) return@filter false
            val localTomb = localPluginTombs[candidate.internalName]
            if (localTomb != null && localTomb.time >= candidate.updatedAt) return@filter false

            val mine = localPlugins[candidate.internalName]
            val install = mine == null || candidate.version > mine.version
            if (install) writtenPlugins += candidate.internalName
            install
        }

        val pluginsToDelete = remote.pluginTombstones.mapNotNull { tomb ->
            if (tomb.key.equals("DeviceSync", ignoreCase = true)) return@mapNotNull null
            if (tomb.key in writtenPlugins) return@mapNotNull null
            val mine = localPlugins[tomb.key] ?: return@mapNotNull null
            if (mine.updatedAt <= tomb.time) tomb.key else null
        }.distinct()

        val livePlugins = (localPlugins.keys - pluginsToDelete.toSet()) + writtenPlugins
        val pluginTombstonesToStore = remote.pluginTombstones.filter { it.key !in livePlugins }

        val localRepoSet = local.repos.toSet()
        val localRepoTombs = local.repoTombstones.associateBy { it.key }
        val remoteRepoTombs = remote.repoTombstones.associateBy { it.key }
        val writtenRepos = mutableSetOf<String>()
        val reposToAdd = remote.repos
            .filter { url ->
                if (url.isBlank() || url in localRepoSet) return@filter false
                val remoteTime = remote.repoUpdatedAt[url] ?: 0L
                val remoteTomb = remoteRepoTombs[url]
                if (remoteTomb != null && remoteTomb.time >= remoteTime) return@filter false
                val localTomb = localRepoTombs[url]
                if (localTomb != null && localTomb.time >= remoteTime) return@filter false
                writtenRepos += url
                true
            }
            .distinct()

        val reposToDelete = remote.repoTombstones.mapNotNull { tomb ->
            if (tomb.key in writtenRepos || tomb.key !in localRepoSet) return@mapNotNull null
            val localTime = local.repoUpdatedAt[tomb.key] ?: 0L
            if (localTime <= tomb.time) tomb.key else null
        }.distinct()

        val liveRepos = (localRepoSet - reposToDelete.toSet()) + writtenRepos
        val repoTombstonesToStore = remote.repoTombstones.filter { it.key !in liveRepos }
        val repoWriteTimes = reposToAdd.associateWith { url -> remote.repoUpdatedAt[url] ?: 0L }

        val localWatched = local.watchedEpisodes.associateBy { it.id }
        val localWatchedTombstones = local.watchedTombstones.associateBy { it.id }
        val incomingWatched = remote.watchedEpisodes
            .groupBy { it.id }
            .mapValues { (_, rows) -> rows.maxByOrNull { it.updatedAt }!! }

        val watchedWrites = mutableListOf<WatchedEpisodeRecord>()
        var watchedAdded = 0
        val writtenWatched = mutableSetOf<Int>()

        incomingWatched.forEach { (id, record) ->
            val remoteTomb = remote.watchedTombstones.firstOrNull { it.id == id }
            if (remoteTomb != null && remoteTomb.time >= record.updatedAt) return@forEach

            val localTomb = localWatchedTombstones[id]
            if (localTomb != null && localTomb.time >= record.updatedAt) return@forEach

            val mine = localWatched[id]
            if (mine == null) {
                watchedWrites += record
                watchedAdded++
                writtenWatched += id
            } else if (record.updatedAt > mine.updatedAt) {
                // Local is already marked Watched; store the newer timestamp without inflating counts.
                watchedWrites += record
                writtenWatched += id
            }
        }

        val watchedDeletes = remote.watchedTombstones.mapNotNull { tomb ->
            if (tomb.id in writtenWatched) return@mapNotNull null
            val mine = localWatched[tomb.id] ?: return@mapNotNull null
            if (mine.updatedAt <= tomb.time) tomb.id else null
        }.distinct()

        val liveWatched = (localWatched.keys - watchedDeletes.toSet()) + writtenWatched
        val watchedTombstonesToStore = remote.watchedTombstones.filter { it.id !in liveWatched }

        // If a show was removed from Continue Watching (here or on the peer), don't let its episode
        // resume progress leak back in and make the show look half-watched when opened.
        val activeHistoryEpisodes = buildSet {
            (localHistory.keys - historyDeletes.toSet()).forEach { id ->
                localHistory[id]?.episodeId?.let { add(it) }
            }
            historyWrites.forEach { it.episodeId?.let { ep -> add(ep) } }
        }
        val deletedHistoryEpisodes = buildSet {
            historyDeletes.forEach { id -> localHistory[id]?.episodeId?.let { add(it) } }
            (suppressedHistory + historyDeletes).forEach { id ->
                incomingHistory[id]?.episodeId?.let { add(it) }
            }
        } - activeHistoryEpisodes

        val localProgress = local.episodeProgress.associateBy { it.episodeId }
        val incomingProgress = remote.episodeProgress
            .filter { it.episodeId !in deletedHistoryEpisodes && it.duration >= 30_000L && it.position >= 0L }
            .groupBy { it.episodeId }
            .mapValues { (_, rows) ->
                rows.maxByOrNull { it.position.toDouble() / it.duration.coerceAtLeast(1L) }!!
            }

        val episodeProgressWrites = mutableListOf<EpisodeProgressRecord>()
        var progressUpdated = 0
        incomingProgress.forEach { (epId, record) ->
            val mine = localProgress[epId]
            if (mine == null) {
                episodeProgressWrites += record
                progressUpdated++
            } else {
                val remoteFrac = record.position.toDouble() / record.duration.coerceAtLeast(1L)
                val localFrac = mine.position.toDouble() / mine.duration.coerceAtLeast(1L)
                if (remoteFrac > localFrac + 0.005) {
                    episodeProgressWrites += record
                    progressUpdated++
                }
            }
        }
        val episodeProgressDeletes = (localProgress.keys intersect deletedHistoryEpisodes).toList()

        return MergePlan(
            historyWrites = historyWrites,
            historyDeletes = historyDeletes,
            bookmarkWrites = bookmarkWrites,
            bookmarkDeletes = bookmarkDeletes,
            pluginsToInstall = pluginsToInstall,
            reposToAdd = reposToAdd,
            historyTombstonesToStore = historyTombstonesToStore,
            bookmarkTombstonesToStore = bookmarkTombstonesToStore,
            historyAdded = historyAdded,
            historyUpdated = historyUpdated,
            bookmarksAdded = bookmarksAdded,
            bookmarksUpdated = bookmarksUpdated,
            watchedWrites = watchedWrites,
            watchedDeletes = watchedDeletes,
            episodeProgressWrites = episodeProgressWrites,
            watchedTombstonesToStore = watchedTombstonesToStore,
            watchedAdded = watchedAdded,
            progressUpdated = progressUpdated,
            episodeProgressDeletes = episodeProgressDeletes,
            pluginsToDelete = pluginsToDelete,
            reposToDelete = reposToDelete,
            pluginTombstonesToStore = pluginTombstonesToStore,
            repoTombstonesToStore = repoTombstonesToStore,
            repoWriteTimes = repoWriteTimes,
        )
    }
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
) {
    val localChangeCount: Int
        get() = historyAdded + historyUpdated + historyDeleted +
            bookmarksAdded + bookmarksUpdated + bookmarksDeleted +
            pluginsInstalled + pluginsDeleted + reposAdded + reposDeleted +
            watchedAdded + watchedDeleted + progressUpdated

    fun shortBannerText(): String {
        if (!ok) return "Sync paused · Check DeviceSync"
        val parts = buildList {
            val hist = historyAdded + historyUpdated + historyDeleted
            if (hist > 0) add("$hist history")
            val bmk = bookmarksAdded + bookmarksUpdated + bookmarksDeleted
            if (bmk > 0) add("$bmk bookmark${if (bmk == 1) "" else "s"}")
            val wat = watchedAdded + watchedDeleted
            if (wat > 0) add("$wat watched")
            val plug = pluginsInstalled + pluginsDeleted
            if (plug > 0) add("$plug plugin${if (plug == 1) "" else "s"}")
            val rep = reposAdded + reposDeleted
            if (rep > 0 && plug == 0) add("$rep repo${if (rep == 1) "" else "s"}")
        }
        return if (parts.isEmpty()) "Cloud in sync" else "Synced · ${parts.joinToString(", ")}"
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
        if (pluginsDeleted > 0) lines += "Plugins removed: $pluginsDeleted"
        if (pluginsSent > 0) lines += "Plugins sent: $pluginsSent"
        if (reposAdded > 0) lines += "Repositories added: $reposAdded"
        if (reposDeleted > 0) lines += "Repositories removed: $reposDeleted"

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

/**
 * Line based wire format. Every field is escaped so `|` and newlines inside
 * titles cannot corrupt the payload.
 *
 * DS1
 * device=...
 * new=1
 * account=...
 * accountIndex=0
 * ih=...
 * ib=...
 * nht=...
 * nbt=...
 * H|parentId|episodeId|episode|season|updateTime|isFromDownload|name|url|apiName|type|poster|pos|dur
 * B|id|watchState|bookmarkedTime|latestUpdatedTime|name|url|apiName|type|poster|year|plot
 * P|internalName|version|fileName|sha256|size|repositoryUrl|url
 * R|url
 * TH|id|time
 * TB|id|time
 */
object SyncWire {

    private const val HEADER = "DS1"

    fun encode(payload: SyncPayload): String = buildString {
        append(HEADER).append('\n')
        append("device=").append(escape(payload.device)).append('\n')
        append("new=").append(if (payload.isNewDevice) "1" else "0").append('\n')
        append("account=").append(escape(payload.account)).append('\n')
        append("accountIndex=").append(payload.accountIndex).append('\n')
        append("ih=").append(payload.historyCount).append('\n')
        append("ib=").append(payload.bookmarkCount).append('\n')
        if (payload.watchedCount > 0) {
            append("iw=").append(payload.watchedCount).append('\n')
        }
        append("nht=").append(payload.newestHistoryTime).append('\n')
        append("nbt=").append(payload.newestBookmarkTime).append('\n')

        payload.history.forEach { row ->
            append("H")
            append('|').append(row.parentId)
            append('|').append(row.episodeId ?: "")
            append('|').append(row.episode ?: "")
            append('|').append(row.season ?: "")
            append('|').append(row.updateTime)
            append('|').append(if (row.isFromDownload) "1" else "0")
            append('|').append(escape(row.name))
            append('|').append(escape(row.url))
            append('|').append(escape(row.apiName))
            append('|').append(escape(row.type))
            append('|').append(escape(row.poster))
            append('|').append(row.position)
            append('|').append(row.duration)
            append('\n')
        }

        payload.bookmarks.forEach { row ->
            append("B")
            append('|').append(row.id)
            append('|').append(row.watchState)
            append('|').append(row.bookmarkedTime)
            append('|').append(row.latestUpdatedTime)
            append('|').append(escape(row.name))
            append('|').append(escape(row.url))
            append('|').append(escape(row.apiName))
            append('|').append(escape(row.type))
            append('|').append(escape(row.posterUrl))
            append('|').append(row.year ?: "")
            append('|').append(escape(row.plot))
            append('\n')
        }

        payload.plugins.forEach { row ->
            append("P")
            append('|').append(escape(row.internalName))
            append('|').append(row.version)
            append('|').append(escape(row.fileName))
            append('|').append(escape(row.sha256))
            append('|').append(row.size)
            append('|').append(escape(row.repositoryUrl))
            append('|').append(escape(row.url))
            if (row.updatedAt > 0L) append('|').append(row.updatedAt)
            append('\n')
        }

        payload.repos.forEach { url ->
            append("R|").append(escape(url))
            val ts = payload.repoUpdatedAt[url] ?: 0L
            if (ts > 0L) append('|').append(ts)
            append('\n')
        }

        payload.historyTombstones.forEach { tomb ->
            append("TH|").append(tomb.id).append('|').append(tomb.time).append('\n')
        }

        payload.bookmarkTombstones.forEach { tomb ->
            append("TB|").append(tomb.id).append('|').append(tomb.time).append('\n')
        }

        payload.watchedEpisodes.forEach { row ->
            append("WE|").append(row.id).append('|').append(row.updatedAt).append('\n')
        }

        payload.episodeProgress.forEach { row ->
            append("EP|").append(row.episodeId).append('|').append(row.position).append('|').append(row.duration).append('\n')
        }

        payload.watchedTombstones.forEach { tomb ->
            append("TW|").append(tomb.id).append('|').append(tomb.time).append('\n')
        }

        payload.pluginTombstones.forEach { tomb ->
            append("TP|").append(escape(tomb.key)).append('|').append(tomb.time).append('\n')
        }

        payload.repoTombstones.forEach { tomb ->
            append("TR|").append(escape(tomb.key)).append('|').append(tomb.time).append('\n')
        }

        payload.knownDevices.forEach { dev ->
            append("D")
            append('|').append(escape(dev.deviceId))
            append('|').append(escape(dev.deviceName))
            append('|').append(dev.accountIndex)
            append('|').append(escape(dev.accountName))
            append('|').append(dev.lastSeenAt)
            append('\n')
        }
    }

    /** Returns null when the text is not a DeviceSync payload at all. */
    fun decode(text: String): SyncPayload? = decodeInternal(text, requireHeader = true, fallbackAccountIndex = -1)

    /**
     * Best-effort recovery parser for corrupted or truncated `.ds1` backups whose header
     * line was damaged. Extracts every valid record so merge rules can heal the database.
     */
    fun decodeLenient(text: String, fallbackAccountIndex: Int = -1): SyncPayload? =
        decode(text) ?: decodeInternal(text, requireHeader = false, fallbackAccountIndex = fallbackAccountIndex)

    private fun decodeInternal(
        text: String,
        requireHeader: Boolean,
        fallbackAccountIndex: Int,
    ): SyncPayload? {
        val lines = text.lineSequence()
            .map { it.trimEnd('\r') }
            .filter { it.isNotBlank() }
            .toList()

        if (lines.isEmpty()) return null
        val hasHeader = lines.first() == HEADER
        if (requireHeader && !hasHeader) return null

        var device = "device"
        var isNew = false
        var account = ""
        var accountIndex = fallbackAccountIndex
        var historyCount = 0
        var bookmarkCount = 0
        var watchedCount = 0
        var newestHistoryTime = 0L
        var newestBookmarkTime = 0L
        var parsedValidRecordOrMeta = false
        val history = mutableListOf<HistoryRecord>()
        val bookmarks = mutableListOf<BookmarkRecord>()
        val plugins = mutableListOf<PluginRecord>()
        val repos = mutableListOf<String>()
        val historyTombstones = mutableListOf<Tombstone>()
        val bookmarkTombstones = mutableListOf<Tombstone>()
        val watchedEpisodes = mutableListOf<WatchedEpisodeRecord>()
        val episodeProgress = mutableListOf<EpisodeProgressRecord>()
        val watchedTombstones = mutableListOf<Tombstone>()
        val knownDevices = mutableListOf<DeviceRecord>()
        val pluginTombstones = mutableListOf<KeyTombstone>()
        val repoTombstones = mutableListOf<KeyTombstone>()
        val repoUpdatedAt = linkedMapOf<String, Long>()
        val warnings = mutableListOf<String>()
        if (!hasHeader) warnings += "Missing header; recovered valid rows."

        val bodyLines = if (hasHeader) lines.drop(1) else lines
        bodyLines.forEach { line ->
            when {
                line.startsWith("device=") -> {
                    device = unescape(line.substringAfter('='))
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("new=") -> isNew = line.substringAfter('=') == "1"
                line.startsWith("account=") -> {
                    account = unescape(line.substringAfter('='))
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("accountIndex=") -> {
                    accountIndex = line.substringAfter('=').toIntOrNull() ?: fallbackAccountIndex
                }
                line.startsWith("ih=") -> historyCount = line.substringAfter('=').toIntOrNull() ?: 0
                line.startsWith("ib=") -> bookmarkCount = line.substringAfter('=').toIntOrNull() ?: 0
                line.startsWith("iw=") -> watchedCount = line.substringAfter('=').toIntOrNull() ?: 0
                line.startsWith("nht=") -> newestHistoryTime = line.substringAfter('=').toLongOrNull() ?: 0L
                line.startsWith("nbt=") -> newestBookmarkTime = line.substringAfter('=').toLongOrNull() ?: 0L
                line.startsWith("H|") -> {
                    val parsed = decodeHistory(line)
                    if (parsed == null) warnings += "Skipped a malformed history row."
                    else {
                        history += parsed
                        parsedValidRecordOrMeta = true
                    }
                }
                line.startsWith("B|") -> {
                    val parsed = decodeBookmark(line)
                    if (parsed == null) warnings += "Skipped a malformed bookmark row."
                    else {
                        bookmarks += parsed
                        parsedValidRecordOrMeta = true
                    }
                }
                line.startsWith("P|") -> {
                    val parsed = decodePlugin(line)
                    if (parsed == null) warnings += "Skipped a malformed plugin row."
                    else {
                        plugins += parsed
                        parsedValidRecordOrMeta = true
                    }
                }
                line.startsWith("R|") -> {
                    val parts = line.split('|')
                    val url = parts.getOrNull(1)?.let(::unescape).orEmpty()
                    if (url.isNotBlank()) {
                        repos += url
                        parts.getOrNull(2)?.toLongOrNull()?.let { if (it > 0L) repoUpdatedAt[url] = it }
                        parsedValidRecordOrMeta = true
                    }
                }
                line.startsWith("TH|") -> decodeTombstone(line)?.let {
                    historyTombstones += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("TB|") -> decodeTombstone(line)?.let {
                    bookmarkTombstones += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("WE|") -> decodeTombstone(line)?.let {
                    watchedEpisodes += WatchedEpisodeRecord(it.id, it.time)
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("EP|") -> decodeEpisodeProgress(line)?.let {
                    episodeProgress += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("TW|") -> decodeTombstone(line)?.let {
                    watchedTombstones += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("TP|") -> decodeKeyTombstone(line)?.let {
                    pluginTombstones += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("TR|") -> decodeKeyTombstone(line)?.let {
                    repoTombstones += it
                    parsedValidRecordOrMeta = true
                }
                line.startsWith("D|") -> decodeDevice(line)?.let {
                    knownDevices += it
                    parsedValidRecordOrMeta = true
                }
                else -> warnings += "Skipped an unknown row."
            }
        }

        if (!hasHeader && !parsedValidRecordOrMeta) return null

        val raw = SyncPayload(
            device = device,
            isNewDevice = isNew,
            account = account,
            accountIndex = accountIndex,
            historyCount = historyCount,
            bookmarkCount = bookmarkCount,
            newestHistoryTime = newestHistoryTime,
            newestBookmarkTime = newestBookmarkTime,
            history = history,
            bookmarks = bookmarks,
            plugins = plugins,
            repos = repos,
            historyTombstones = historyTombstones,
            bookmarkTombstones = bookmarkTombstones,
            warnings = warnings,
            watchedCount = watchedCount,
            watchedEpisodes = watchedEpisodes,
            episodeProgress = episodeProgress,
            watchedTombstones = watchedTombstones,
            knownDevices = knownDevices,
            pluginTombstones = pluginTombstones,
            repoTombstones = repoTombstones,
            repoUpdatedAt = repoUpdatedAt,
        )
        return if (hasHeader) raw else raw.reconciledCounts().copy(warnings = warnings)
    }

    private fun decodeHistory(line: String): HistoryRecord? {
        val f = line.split('|')
        if (f.size < 14) return null
        val parentId = f[1].toIntOrNull() ?: return null
        val updateTime = f[5].toLongOrNull() ?: return null
        return HistoryRecord(
            parentId = parentId,
            episodeId = f[2].toIntOrNull(),
            episode = f[3].toIntOrNull(),
            season = f[4].toIntOrNull(),
            updateTime = updateTime,
            isFromDownload = f[6] == "1",
            name = unescape(f[7]),
            url = unescape(f[8]),
            apiName = unescape(f[9]),
            type = unescape(f[10]),
            poster = unescape(f[11]).ifEmpty { null },
            position = f[12].toLongOrNull() ?: 0L,
            duration = f[13].toLongOrNull() ?: 0L,
        )
    }

    private fun decodeBookmark(line: String): BookmarkRecord? {
        val f = line.split('|')
        if (f.size < 12) return null
        val id = f[1].toIntOrNull() ?: return null
        val watchState = f[2].toIntOrNull() ?: return null
        val bookmarkedTime = f[3].toLongOrNull() ?: return null
        val latestUpdatedTime = f[4].toLongOrNull() ?: return null
        return BookmarkRecord(
            id = id,
            watchState = watchState,
            bookmarkedTime = bookmarkedTime,
            latestUpdatedTime = latestUpdatedTime,
            name = unescape(f[5]),
            url = unescape(f[6]),
            apiName = unescape(f[7]),
            type = unescape(f[8]),
            posterUrl = unescape(f[9]).ifEmpty { null },
            year = f[10].toIntOrNull(),
            plot = unescape(f[11]).ifEmpty { null },
        )
    }

    private fun decodePlugin(line: String): PluginRecord? {
        val f = line.split('|')
        if (f.size < 8) return null
        val version = f[2].toIntOrNull() ?: return null
        val size = f[5].toLongOrNull() ?: return null
        return PluginRecord(
            internalName = unescape(f[1]),
            version = version,
            fileName = unescape(f[3]),
            sha256 = unescape(f[4]),
            size = size,
            repositoryUrl = unescape(f[6]),
            url = unescape(f[7]).ifEmpty { null },
            updatedAt = f.getOrNull(8)?.toLongOrNull() ?: 0L,
        )
    }

    private fun decodeTombstone(line: String): Tombstone? {
        val f = line.split('|')
        if (f.size < 3) return null
        val id = f[1].toIntOrNull() ?: return null
        val time = f[2].toLongOrNull() ?: return null
        return Tombstone(id, time)
    }

    private fun decodeKeyTombstone(line: String): KeyTombstone? {
        val f = line.split('|')
        if (f.size < 3) return null
        val key = unescape(f[1]).takeIf { it.isNotBlank() } ?: return null
        val time = f[2].toLongOrNull() ?: return null
        return KeyTombstone(key, time)
    }

    private fun decodeEpisodeProgress(line: String): EpisodeProgressRecord? {
        val f = line.split('|')
        if (f.size < 4) return null
        val episodeId = f[1].toIntOrNull() ?: return null
        val position = f[2].toLongOrNull() ?: return null
        val duration = f[3].toLongOrNull() ?: return null
        return EpisodeProgressRecord(episodeId, position, duration)
    }

    private fun decodeDevice(line: String): DeviceRecord? {
        val f = line.split('|')
        if (f.size < 6) return null
        val deviceId = unescape(f[1]).takeIf { it.isNotBlank() } ?: return null
        val accountIndex = f[3].toIntOrNull() ?: -1
        val lastSeenAt = f[5].toLongOrNull() ?: return null
        return DeviceRecord(
            deviceId = deviceId,
            deviceName = unescape(f[2]),
            accountIndex = accountIndex,
            accountName = unescape(f[4]),
            lastSeenAt = lastSeenAt,
        )
    }

    fun escape(value: String?): String {
        if (value == null) return ""
        val builder = StringBuilder(value.length + 8)
        for (char in value) {
            when (char) {
                '%' -> builder.append("%25")
                '|' -> builder.append("%7C")
                '\n' -> builder.append("%0A")
                '\r' -> builder.append("%0D")
                else -> builder.append(char)
            }
        }
        return builder.toString()
    }

    fun unescape(value: String): String {
        if (value.indexOf('%') < 0) return value
        val builder = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char == '%' && index + 2 < value.length) {
                val code = value.substring(index + 1, index + 3).toIntOrNull(16)
                if (code != null) {
                    builder.append(code.toChar())
                    index += 3
                    continue
                }
            }
            builder.append(char)
            index++
        }
        return builder.toString()
    }
}
