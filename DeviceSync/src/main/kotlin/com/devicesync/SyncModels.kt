package com.devicesync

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
