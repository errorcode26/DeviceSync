package com.devicesync

import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.RESULT_WATCH_STATE_DATA
import com.lagradost.cloudstream3.utils.VIDEO_POS_DUR
import com.lagradost.cloudstream3.utils.VIDEO_WATCH_STATE
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects

/**
 * Reads and writes CloudStream watch history, bookmarks, watched states,
 * and episode resume positions for the active profile.
 */
object SyncData {

    data class ApplyOutcome(
        val historyWritten: Int,
        val historyDeleted: Int,
        val bookmarksWritten: Int,
        val bookmarksDeleted: Int,
        val errors: List<String>,
        val watchedDeleted: Int = 0,
        val progressWritten: Int = 0,
    )

    fun historyIdsOrNull(): Set<Int>? = historyTimestampMap()?.keys

    fun historyIds(): Set<Int> = historyIdsOrNull().orEmpty()

    /**
     * Reads `(parentId -> updateTime)` for real Continue Watching entries.
     * CloudStream Home skips rows without a cached header, so we skip headless leftovers too.
     */
    fun historyTimestampMap(): Map<Int, Long>? {
        val ids = runCatching { DataStoreHelper.getAllResumeStateIds() }.getOrNull() ?: return null
        val out = linkedMapOf<Int, Long>()
        ids.forEach { id ->
            if (id == 0) return@forEach
            val resume = DataStoreHelper.getLastWatched(id) ?: return@forEach
            val header = readHeaderCache(id) ?: return@forEach
            if (header.name.isBlank()) return@forEach
            out[id] = resume.updateTime
        }
        return out
    }

    fun bookmarkIdsOrNull(): Set<Int>? = bookmarkTimestampMap()?.keys

    fun bookmarkIds(): Set<Int> = bookmarkIdsOrNull().orEmpty()

    /** Matches `readBookmarks()` 1:1 by ignoring `WatchType.NONE` rows. */
    fun bookmarkTimestampMap(): Map<Int, Long>? {
        val raw = readBookmarkedDataSafe() ?: return null
        val out = linkedMapOf<Int, Long>()
        raw.forEach { data ->
            val id = data.id ?: return@forEach
            if (id == 0) return@forEach
            if (DataStoreHelper.getResultWatchState(id) == WatchType.NONE) return@forEach
            out[id] = data.bookmarkedTime
        }
        return out
    }

    fun watchedEpisodeIdsOrNull(): Set<Int>? {
        val folder = "${DataStoreHelper.currentAccount}/$VIDEO_WATCH_STATE"
        val keys = CloudStreamApp.getKeys(folder) ?: return null
        return keys.mapNotNull { key ->
            val id = key.removePrefix("$folder/").toIntOrNull() ?: return@mapNotNull null
            if (id != 0 && DataStoreHelper.getVideoWatchState(id) == VideoWatchState.Watched) id else null
        }.toSet()
    }

    fun watchedEpisodeIds(): Set<Int> = watchedEpisodeIdsOrNull().orEmpty()

    fun inventory(): DeviceInventory = DeviceInventory(
        history = historyIds().size,
        bookmarks = bookmarkIds().size,
        plugins = PluginRepoStore.installedPlugins().size,
        watched = watchedEpisodeIds().size,
    )

    /** Lightweight state fingerprint (no `.cs3` SHA-256 disk reads) for fast `304` idle checks. */
    fun quickSignature(): String = runCatching {
        val histMap = historyTimestampMap().orEmpty()
        val bmkMap = bookmarkTimestampMap().orEmpty()
        val watIds = watchedEpisodeIds()
        val plugins = PluginRepoStore.installedPlugins()
        val pluginVersionSum = plugins.sumOf { it.first.version }
        val pluginNameSum = plugins.sumOf { it.first.internalName.hashCode().toLong() }
        val userRepos = PluginRepoStore.userRepoUrlsOrNull()
        val repoSum = userRepos?.sumOf { it.hashCode().toLong() } ?: 0L
        val repoCount = userRepos?.size ?: 0
        val posCount = CloudStreamApp.getKeys("${DataStoreHelper.currentAccount}/$VIDEO_POS_DUR")?.size ?: 0
        val nht = histMap.values.maxOrNull() ?: 0L
        val nbt = bmkMap.values.maxOrNull() ?: 0L
        val histSum = histMap.keys.sumOf { it.toLong() }
        val bmkSum = bmkMap.keys.sumOf { it.toLong() }
        val ctx = runCatching { CloudStreamApp.context }.getOrNull()
        val settingsSig = if (ctx != null) {
            val s = PluginSettingsStore.readSnapshot(ctx, DataStoreHelper.selectedKeyIndex.coerceAtLeast(0))
            "${s.size}:${s.sumOf { (it.key.hashCode().toLong() shl 16) xor it.value.hashCode().toLong() }}"
        } else {
            "0:0"
        }
        "${DataStoreHelper.selectedKeyIndex}:${histMap.size}:${bmkMap.size}:${watIds.size}:${plugins.size}:$pluginVersionSum:$pluginNameSum:$repoCount:$repoSum:$posCount:$nht:$nbt:$histSum:$bmkSum:$settingsSig"
    }.getOrElse { "" }

    fun snapshot(
        scope: SyncScope,
        deviceName: String,
        ledger: SyncLedger,
        hlc: HlcTimestamp? = null,
    ): SyncPayload {
        val inv = inventory()
        val rawHist = if (scope.history) readHistory() else emptyList()
        val rawBmk = if (scope.bookmarks) readBookmarks() else emptyList()
        val calHistTimes = if (scope.history) ledger.historyTimes() else emptyMap()
        val rawHistMap = if (scope.history) ledger.rawHistoryTimes() else emptyMap()
        val calBmkTimes = if (scope.bookmarks) ledger.bookmarkTimes() else emptyMap()
        val rawBmkMap = if (scope.bookmarks) ledger.rawBookmarkTimes() else emptyMap()

        val history = rawHist.map { row ->
            val calibrated = SyncClock.translateWallTimestamp(
                rawLocalTs = row.updateTime,
                lastSeenRawTs = rawHistMap[row.parentId] ?: 0L,
                lastTranslatedUtcTs = calHistTimes[row.parentId] ?: 0L,
            )
            if (calibrated != row.updateTime) row.copy(updateTime = calibrated) else row
        }
        val bookmarks = rawBmk.map { row ->
            val calibrated = SyncClock.translateWallTimestamp(
                rawLocalTs = row.bookmarkedTime,
                lastSeenRawTs = rawBmkMap[row.id] ?: 0L,
                lastTranslatedUtcTs = calBmkTimes[row.id] ?: 0L,
            )
            if (calibrated != row.bookmarkedTime) row.copy(bookmarkedTime = calibrated) else row
        }
        val episodeProgress = if (scope.history) readEpisodeProgress() else emptyList()
        val ctx = if (scope.pluginSettings) runCatching { CloudStreamApp.context }.getOrNull() else null
        val settings = if (ctx != null && scope.pluginSettings) {
            PluginSettingsStore.readSnapshot(
                context = ctx,
                activeAccountIndex = DataStoreHelper.selectedKeyIndex.coerceAtLeast(0),
                recordedTimes = ledger.pluginSettingTimes(),
                defaultTimestamp = SyncClock.nowUtcMs(),
            )
        } else {
            emptyList()
        }
        return SyncPayload(
            device = deviceName,
            isNewDevice = inv.isNew && episodeProgress.isEmpty() && settings.isEmpty(),
            account = currentAccountName(),
            accountIndex = DataStoreHelper.selectedKeyIndex,
            historyCount = inv.history,
            bookmarkCount = inv.bookmarks,
            newestHistoryTime = history.maxOfOrNull { it.updateTime } ?: 0L,
            newestBookmarkTime = bookmarks.maxOfOrNull { it.bookmarkedTime } ?: 0L,
            history = history,
            bookmarks = bookmarks,
            plugins = if (scope.plugins) PluginRepoStore.readPlugins(ledger) else emptyList(),
            repos = if (scope.plugins) PluginRepoStore.readUserRepos() else emptyList(),
            historyTombstones = if (scope.history) ledger.historyTombstones() else emptyList(),
            bookmarkTombstones = if (scope.bookmarks) ledger.bookmarkTombstones() else emptyList(),
            watchedCount = inv.watched,
            watchedEpisodes = if (scope.history) readWatchedEpisodes(ledger) else emptyList(),
            episodeProgress = episodeProgress,
            watchedTombstones = if (scope.history) ledger.watchedTombstones() else emptyList(),
            pluginTombstones = if (scope.plugins) ledger.pluginTombstones() else emptyList(),
            repoTombstones = if (scope.plugins) ledger.repoTombstones() else emptyList(),
            repoUpdatedAt = if (scope.plugins) ledger.repoTimes() else emptyMap(),
            pluginSettings = settings,
            pluginSettingTombstones = if (scope.pluginSettings) ledger.pluginSettingTombstones() else emptyList(),
            hlcTime = hlc?.physicalMs ?: 0L,
            hlcLogical = hlc?.logical ?: 0,
        )
    }

    /** Small payload sent before a full sync so the peer can compare profiles and manifest plugins. */
    fun manifest(deviceName: String, ledger: SyncLedger? = null): SyncPayload {
        val inv = inventory()
        val history = readHistory()
        val bookmarks = readBookmarks()
        return SyncPayload(
            device = deviceName,
            isNewDevice = inv.isNew && readEpisodeProgress().isEmpty(),
            account = currentAccountName(),
            accountIndex = DataStoreHelper.selectedKeyIndex,
            historyCount = inv.history,
            bookmarkCount = inv.bookmarks,
            newestHistoryTime = history.maxOfOrNull { it.updateTime } ?: 0L,
            newestBookmarkTime = bookmarks.maxOfOrNull { it.bookmarkedTime } ?: 0L,
            plugins = PluginRepoStore.readPlugins(ledger),
            repos = PluginRepoStore.readUserRepos(),
            watchedCount = inv.watched,
            pluginTombstones = ledger?.pluginTombstones().orEmpty(),
            repoTombstones = ledger?.repoTombstones().orEmpty(),
        )
    }

    fun currentAccountName(): String =
        DataStoreHelper.getCurrentAccount()?.name?.takeIf { it.isNotBlank() } ?: "Default"

    fun newestHistoryTime(): Long = readHistory().maxOfOrNull { it.updateTime } ?: 0L

    fun newestBookmarkTime(): Long = readBookmarks().maxOfOrNull { it.bookmarkedTime } ?: 0L

    fun apply(plan: MergePlan): ApplyOutcome {
        val errors = mutableListOf<String>()
        var historyWritten = 0
        var historyDeleted = 0
        var bookmarksWritten = 0
        var bookmarksDeleted = 0
        var watchedDeleted = 0
        var progressWritten = 0

        applyEach(plan.historyWrites, errors, { "History ${it.parentId}" }) { row ->
            if (row.parentId == 0) return@applyEach
            val existingHeader = readHeaderCache(row.parentId)
            val resolvedName = row.name.takeIf { it.isNotBlank() } ?: existingHeader?.name.orEmpty()
            // Don't create a headless ResumeWatching entry that Home Continue Watching will just hide.
            if (resolvedName.isBlank()) return@applyEach

            val type = tvType(row.type) ?: existingHeader?.type ?: TvType.Others
            if (row.name.isNotBlank()) {
                CloudStreamApp.setKey(
                    DOWNLOAD_HEADER_CACHE,
                    row.parentId.toString(),
                    DownloadObjects.DownloadHeaderCached(
                        apiName = row.apiName,
                        url = row.url,
                        type = type,
                        name = row.name,
                        poster = row.poster,
                        cacheTime = SyncClock.nowUtcMs(),
                        id = row.parentId,
                    ),
                )
            }
            DataStoreHelper.setLastWatched(
                row.parentId,
                row.episodeId,
                row.episode,
                row.season,
                isFromDownload = row.isFromDownload,
                updateTime = row.updateTime,
            )
            if (row.episodeId != null && row.duration >= 30_000L) {
                DataStoreHelper.setViewPos(row.episodeId, row.position, row.duration)
            }
            historyWritten++
        }

        applyEach(plan.historyDeletes, errors, { "History $it" }) { id ->
            val prevEpisodeId = DataStoreHelper.getLastWatched(id)?.episodeId
            DataStoreHelper.removeLastWatched(id)
            CloudStreamApp.removeKey(DOWNLOAD_HEADER_CACHE, id.toString())
            if (prevEpisodeId != null && prevEpisodeId != 0) clearEpisodeProgress(prevEpisodeId)
            historyDeleted++
        }

        applyEach(plan.bookmarkWrites, errors, { "Bookmark ${it.id}" }) { row ->
            if (row.watchState == WatchType.NONE.internalId) return@applyEach
            DataStoreHelper.setResultWatchState(row.id, row.watchState)
            DataStoreHelper.setBookmarkedData(
                row.id,
                DataStoreHelper.BookmarkedData(
                    bookmarkedTime = row.bookmarkedTime,
                    id = row.id,
                    latestUpdatedTime = row.latestUpdatedTime,
                    name = row.name,
                    url = row.url,
                    apiName = row.apiName,
                    type = tvType(row.type),
                    posterUrl = row.posterUrl,
                    year = row.year,
                    plot = row.plot,
                ),
            )
            bookmarksWritten++
        }

        applyEach(plan.bookmarkDeletes, errors, { "Bookmark $it" }) { id ->
            DataStoreHelper.setResultWatchState(id, WatchType.NONE.internalId)
            DataStoreHelper.deleteBookmarkedData(id)
            bookmarksDeleted++
        }

        applyEach(plan.watchedWrites, errors, { "Watched ${it.id}" }) { row ->
            if (DataStoreHelper.getVideoWatchState(row.id) != VideoWatchState.Watched) {
                DataStoreHelper.setVideoWatchState(row.id, VideoWatchState.Watched)
            }
        }

        applyEach(plan.watchedDeletes, errors, { "Watched $it" }) { id ->
            if (DataStoreHelper.getVideoWatchState(id) == VideoWatchState.Watched) {
                DataStoreHelper.setVideoWatchState(id, VideoWatchState.None)
                watchedDeleted++
            }
        }

        applyEach(plan.episodeProgressWrites, errors, { "Episode progress ${it.episodeId}" }) { row ->
            if (row.episodeId != 0 && row.duration >= 30_000L) {
                DataStoreHelper.setViewPos(row.episodeId, row.position, row.duration)
                progressWritten++
            }
        }

        plan.episodeProgressDeletes.forEach(::clearEpisodeProgress)

        return ApplyOutcome(
            historyWritten = historyWritten,
            historyDeleted = historyDeleted,
            bookmarksWritten = bookmarksWritten,
            bookmarksDeleted = bookmarksDeleted,
            errors = errors,
            watchedDeleted = watchedDeleted,
            progressWritten = progressWritten,
        )
    }

    /** Notifies only the CloudStream views whose synced data changed, avoiding full homepage reloads. */
    fun refreshApp(
        refreshPlugins: Boolean = false,
        refreshRepos: Boolean = false,
        refreshBookmarksAndLibrary: Boolean = true,
    ) {
        val events = mutableListOf<() -> Unit>()
        if (refreshPlugins) events += { MainActivity.afterPluginsLoadedEvent.invoke(false) }
        if (refreshRepos) events += { MainActivity.afterRepositoryLoadedEvent.invoke(true) }
        if (refreshBookmarksAndLibrary) {
            // `bookmarksUpdatedEvent` triggers `HomeViewModel.reloadStored()` (Continue Watching + Bookmarks)
            // without calling `reloadHomeEvent(true)`, which clears and re-fetches the whole homepage feed.
            events += { MainActivity.bookmarksUpdatedEvent.invoke(true) }
            events += { MainActivity.reloadLibraryEvent.invoke(true) }
        }
        events.forEach { fire -> runCatching { fire() } }
    }

    fun refreshApp(result: SyncResult) {
        val pluginsChanged = (result.pluginsInstalled + result.pluginsDeleted + result.pluginsRepaired) > 0
        val reposChanged = (result.reposAdded + result.reposDeleted) > 0
        val listsChanged = (
            result.historyAdded + result.historyUpdated + result.historyDeleted +
                result.bookmarksAdded + result.bookmarksUpdated + result.bookmarksDeleted +
                result.watchedAdded + result.watchedDeleted + result.progressUpdated
            ) > 0
        if (!pluginsChanged && !reposChanged && !listsChanged) return
        refreshApp(
            refreshPlugins = pluginsChanged,
            refreshRepos = reposChanged,
            refreshBookmarksAndLibrary = listsChanged,
        )
    }

    /** Cleans out broken headless Continue Watching rows that Home never displays anyway. */
    fun pruneOrphanHistoryEntries(): Int {
        val ids = DataStoreHelper.getAllResumeStateIds() ?: return 0
        var pruned = 0
        ids.forEach { id ->
            val header = if (id == 0) null else readHeaderCache(id)
            if (id == 0 || header == null || header.name.isBlank()) {
                DataStoreHelper.removeLastWatched(id)
                pruned++
            }
        }
        return pruned
    }

    private inline fun <T> applyEach(
        items: List<T>,
        errors: MutableList<String>,
        crossinline label: (T) -> String,
        block: (T) -> Unit,
    ) {
        items.forEach { item ->
            try {
                block(item)
            } catch (e: Exception) {
                errors += "${label(item)}: ${e.message ?: "failed"}"
            }
        }
    }

    private fun readHeaderCache(id: Int): DownloadObjects.DownloadHeaderCached? =
        CloudStreamApp.getKeyClass("$DOWNLOAD_HEADER_CACHE/$id", DownloadObjects.DownloadHeaderCached::class.java)
            ?: CloudStreamApp.getKeyClass("$DOWNLOAD_HEADER_CACHE_BACKUP/$id", DownloadObjects.DownloadHeaderCached::class.java)

    private fun clearEpisodeProgress(episodeId: Int) {
        if (episodeId == 0) return
        CloudStreamApp.removeKey("${DataStoreHelper.currentAccount}/$VIDEO_POS_DUR", episodeId.toString())
    }

    private fun readHistory(): List<HistoryRecord> {
        val byParent = linkedMapOf<Int, HistoryRecord>()
        DataStoreHelper.getAllResumeStateIds().orEmpty().forEach { id ->
            if (id == 0) return@forEach
            val resume = DataStoreHelper.getLastWatched(id) ?: return@forEach
            val header = readHeaderCache(id) ?: return@forEach
            if (header.name.isBlank()) return@forEach
            val position = DataStoreHelper.getViewPos(resume.episodeId)

            val row = HistoryRecord(
                parentId = resume.parentId,
                episodeId = resume.episodeId,
                episode = resume.episode,
                season = resume.season,
                updateTime = resume.updateTime,
                isFromDownload = resume.isFromDownload,
                name = header.name,
                url = header.url,
                apiName = header.apiName,
                type = header.type?.name ?: "",
                poster = header.poster,
                position = position?.position ?: 0L,
                duration = position?.duration ?: 0L,
            )
            val cur = byParent[row.parentId]
            if (cur == null || row.updateTime > cur.updateTime ||
                (row.updateTime == cur.updateTime && row.position > cur.position)
            ) {
                byParent[row.parentId] = row
            }
        }
        return byParent.values.toList()
    }

    private fun readBookmarkedDataSafe(): List<DataStoreHelper.BookmarkedData>? {
        val bulk = runCatching { DataStoreHelper.getAllBookmarkedData() }
        if (bulk.isSuccess) return bulk.getOrThrow()

        // If one corrupted entry breaks getAllBookmarkedData(), recover all other rows key-by-key.
        val folder = "${DataStoreHelper.currentAccount}/$RESULT_WATCH_STATE_DATA"
        val keys = CloudStreamApp.getKeys(folder) ?: return null
        return keys.mapNotNull { key ->
            val id = key.removePrefix("$folder/").toIntOrNull() ?: return@mapNotNull null
            runCatching { DataStoreHelper.getBookmarkedData(id) }.getOrNull()
        }
    }

    private fun readBookmarks(): List<BookmarkRecord> {
        val raw = readBookmarkedDataSafe() ?: return emptyList()
        val byId = linkedMapOf<Int, BookmarkRecord>()
        raw.forEach { data ->
            val id = data.id ?: return@forEach
            val state = DataStoreHelper.getResultWatchState(id)
            if (state == WatchType.NONE) return@forEach

            val row = BookmarkRecord(
                id = id,
                watchState = state.internalId,
                bookmarkedTime = data.bookmarkedTime,
                latestUpdatedTime = data.latestUpdatedTime,
                name = data.name,
                url = data.url,
                apiName = data.apiName,
                type = data.type?.name ?: "",
                posterUrl = data.posterUrl,
                year = data.year,
                plot = data.plot,
            )
            val cur = byId[row.id]
            if (cur == null || row.bookmarkedTime > cur.bookmarkedTime ||
                (row.bookmarkedTime == cur.bookmarkedTime && row.latestUpdatedTime > cur.latestUpdatedTime)
            ) {
                byId[row.id] = row
            }
        }
        return byId.values.toList()
    }

    private fun readWatchedEpisodes(ledger: SyncLedger): List<WatchedEpisodeRecord> {
        val times = ledger.watchedTimes()
        val now = SyncClock.nowUtcMs()
        return watchedEpisodeIds().sorted().map { id ->
            WatchedEpisodeRecord(id = id, updatedAt = times[id] ?: now)
        }
    }

    private fun readEpisodeProgress(): List<EpisodeProgressRecord> {
        val folder = "${DataStoreHelper.currentAccount}/$VIDEO_POS_DUR"
        val keys = CloudStreamApp.getKeys(folder) ?: return emptyList()
        return keys.mapNotNull { key ->
            val epId = key.removePrefix("$folder/").toIntOrNull() ?: return@mapNotNull null
            if (epId == 0) return@mapNotNull null
            val posDur = DataStoreHelper.getViewPos(epId) ?: return@mapNotNull null
            if (posDur.duration < 30_000L) return@mapNotNull null
            EpisodeProgressRecord(
                episodeId = epId,
                position = posDur.position.coerceAtLeast(0L),
                duration = posDur.duration,
            )
        }.sortedBy { it.episodeId }
    }

    private fun tvType(name: String): TvType? {
        val cleaned = name.trim()
        if (cleaned.isEmpty()) return null
        return TvType.values().firstOrNull { it.name.equals(cleaned, ignoreCase = true) }
    }
}
