package com.devicesync

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginWrapper
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.RESULT_WATCH_STATE_DATA
import com.lagradost.cloudstream3.utils.VIDEO_POS_DUR
import com.lagradost.cloudstream3.utils.VIDEO_WATCH_STATE
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.runBlocking
import java.io.File

/**
 * Reads and writes the app's own history, bookmarks and plugin files.
 * Every write is guarded individually so one bad row cannot abort a sync.
 */
object SyncData {

    private const val SELF_PLUGIN = "DeviceSync"
    private const val FALLBACK_REPO = "https://devicesync.invalid"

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
     * CloudStream Home drops any row missing a cached header, so we skip headless
     * leftovers here too — otherwise they spread invisible "resume" state to other devices.
     */
    fun historyTimestampMap(): Map<Int, Long>? {
        val ids = runCatching { DataStoreHelper.getAllResumeStateIds() }.getOrNull() ?: return null
        val out = linkedMapOf<Int, Long>()
        ids.forEach { id ->
            if (id == 0) return@forEach
            val resume = runCatching { DataStoreHelper.getLastWatched(id) }.getOrNull() ?: return@forEach
            val header = readHeaderCache(id) ?: return@forEach
            if (header.name.isBlank()) return@forEach
            out[id] = resume.updateTime
        }
        return out
    }

    fun bookmarkIdsOrNull(): Set<Int>? = bookmarkTimestampMap()?.keys

    fun bookmarkIds(): Set<Int> = bookmarkIdsOrNull().orEmpty()

    /** Keep deletion tracking matched 1:1 with `readBookmarks()` by ignoring `WatchType.NONE` rows. */
    fun bookmarkTimestampMap(): Map<Int, Long>? {
        val raw = readBookmarkedDataSafe() ?: return null
        val out = linkedMapOf<Int, Long>()
        raw.forEach { data ->
            val id = runCatching { data.id }.getOrNull() ?: return@forEach
            if (id == 0) return@forEach
            val state = runCatching { DataStoreHelper.getResultWatchState(id) }.getOrNull() ?: WatchType.NONE
            if (state == WatchType.NONE) return@forEach
            out[id] = data.bookmarkedTime
        }
        return out
    }

    fun watchedEpisodeIdsOrNull(): Set<Int>? = runCatching {
        val folder = "${DataStoreHelper.currentAccount}/$VIDEO_WATCH_STATE"
        CloudStreamApp.getKeys(folder)
            ?.mapNotNull { key ->
                runCatching {
                    val id = key.removePrefix("$folder/").toIntOrNull() ?: return@mapNotNull null
                    if (id != 0 && DataStoreHelper.getVideoWatchState(id) == VideoWatchState.Watched) id else null
                }.getOrNull()
            }
            ?.toSet()
            ?: emptySet()
    }.getOrNull()

    fun watchedEpisodeIds(): Set<Int> = watchedEpisodeIdsOrNull().orEmpty()

    fun inventory(): DeviceInventory = DeviceInventory(
        history = historyIds().size,
        bookmarks = bookmarkIds().size,
        plugins = installedPlugins().size,
        watched = watchedEpisodeIds().size,
    )

    /** Lightweight state fingerprint (no `.cs3` SHA-256 disk reads) for fast `304` idle checks. */
    fun quickSignature(): String = runCatching {
        val histMap = historyTimestampMap().orEmpty()
        val bmkMap = bookmarkTimestampMap().orEmpty()
        val watIds = watchedEpisodeIds()
        val plugins = installedPlugins()
        val pluginVersionSum = plugins.sumOf { it.first.version }
        val posCount = runCatching {
            val folder = "${DataStoreHelper.currentAccount}/$VIDEO_POS_DUR"
            CloudStreamApp.getKeys(folder)?.size ?: 0
        }.getOrDefault(0)
        val nht = histMap.values.maxOrNull() ?: 0L
        val nbt = bmkMap.values.maxOrNull() ?: 0L
        val histSum = histMap.keys.sumOf { it.toLong() }
        val bmkSum = bmkMap.keys.sumOf { it.toLong() }
        val pluginNameSum = plugins.sumOf { it.first.internalName.hashCode().toLong() }
        val userRepos = userRepoUrlsOrNull()
        val repoSum = userRepos?.sumOf { it.hashCode().toLong() } ?: 0L
        val repoCount = userRepos?.size ?: 0
        "${DataStoreHelper.selectedKeyIndex}:${histMap.size}:${bmkMap.size}:${watIds.size}:${plugins.size}:$pluginVersionSum:$pluginNameSum:$repoCount:$repoSum:$posCount:$nht:$nbt:$histSum:$bmkSum"
    }.getOrElse { "" }

    fun snapshot(scope: SyncScope, deviceName: String, ledger: SyncLedger): SyncPayload {
        val inventory = inventory()
        val history = if (scope.history) readHistory() else emptyList()
        val bookmarks = if (scope.bookmarks) readBookmarks() else emptyList()
        val episodeProgress = if (scope.history) readEpisodeProgress() else emptyList()
        val repoTimes = if (scope.plugins) ledger.repoTimes() else emptyMap()
        return SyncPayload(
            device = deviceName,
            isNewDevice = inventory.isNew && episodeProgress.isEmpty(),
            account = currentAccountName(),
            accountIndex = DataStoreHelper.selectedKeyIndex,
            historyCount = inventory.history,
            bookmarkCount = inventory.bookmarks,
            newestHistoryTime = history.maxOfOrNull { it.updateTime } ?: 0L,
            newestBookmarkTime = bookmarks.maxOfOrNull { it.bookmarkedTime } ?: 0L,
            history = history,
            bookmarks = bookmarks,
            plugins = if (scope.plugins) readPlugins(ledger) else emptyList(),
            repos = if (scope.plugins) readRepos() else emptyList(),
            historyTombstones = if (scope.history) ledger.historyTombstones() else emptyList(),
            bookmarkTombstones = if (scope.bookmarks) ledger.bookmarkTombstones() else emptyList(),
            watchedCount = inventory.watched,
            watchedEpisodes = if (scope.history) readWatchedEpisodes(ledger) else emptyList(),
            episodeProgress = episodeProgress,
            watchedTombstones = if (scope.history) ledger.watchedTombstones() else emptyList(),
            pluginTombstones = if (scope.plugins) ledger.pluginTombstones() else emptyList(),
            repoTombstones = if (scope.plugins) ledger.repoTombstones() else emptyList(),
            repoUpdatedAt = repoTimes,
        )
    }

    fun pluginFileFor(internalName: String): File? =
        installedPlugins().firstOrNull { it.first.internalName == internalName }?.second

    /** Small payload used before a sync to tell the other side what exists. */
    fun manifest(deviceName: String, ledger: SyncLedger? = null): SyncPayload {
        val inventory = inventory()
        val history = readHistory()
        val bookmarks = readBookmarks()
        return SyncPayload(
            device = deviceName,
            isNewDevice = inventory.isNew && readEpisodeProgress().isEmpty(),
            account = currentAccountName(),
            accountIndex = DataStoreHelper.selectedKeyIndex,
            historyCount = inventory.history,
            bookmarkCount = inventory.bookmarks,
            newestHistoryTime = history.maxOfOrNull { it.updateTime } ?: 0L,
            newestBookmarkTime = bookmarks.maxOfOrNull { it.bookmarkedTime } ?: 0L,
            plugins = readPlugins(ledger),
            repos = readRepos(),
            watchedCount = inventory.watched,
            pluginTombstones = ledger?.pluginTombstones().orEmpty(),
            repoTombstones = ledger?.repoTombstones().orEmpty(),
        )
    }

    /** Name of the active CloudStream profile, shown in the sync screen. */
    fun currentAccountName(): String =
        try {
            DataStoreHelper.getCurrentAccount()?.name?.takeIf { it.isNotBlank() } ?: "Default"
        } catch (_: Throwable) {
            "Default"
        }

    /** Newest history timestamp, or 0 when there is none. */
    fun newestHistoryTime(): Long =
        try {
            readHistory().maxOfOrNull { it.updateTime } ?: 0L
        } catch (_: Throwable) {
            0L
        }

    /** Newest bookmark timestamp, or 0 when there is none. */
    fun newestBookmarkTime(): Long =
        try {
            readBookmarks().maxOfOrNull { it.bookmarkedTime } ?: 0L
        } catch (_: Throwable) {
            0L
        }

    fun apply(plan: MergePlan): ApplyOutcome {
        val errors = mutableListOf<String>()
        var historyWritten = 0
        var historyDeleted = 0
        var bookmarksWritten = 0
        var bookmarksDeleted = 0
        var watchedDeleted = 0
        var progressWritten = 0

        plan.historyWrites.forEach { row ->
            try {
                if (row.parentId == 0) return@forEach
                val existingHeader = readHeaderCache(row.parentId)
                val resolvedName = row.name.takeIf { it.isNotBlank() } ?: existingHeader?.name.orEmpty()
                // Don't create a headless ResumeWatching entry that Home Continue Watching will just hide.
                if (resolvedName.isBlank()) return@forEach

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
                            cacheTime = System.currentTimeMillis(),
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
            } catch (t: Throwable) {
                errors += "History ${row.parentId}: ${t.message ?: "could not write"}"
            }
        }

        plan.historyDeletes.forEach { id ->
            try {
                val prevEpisodeId = runCatching { DataStoreHelper.getLastWatched(id)?.episodeId }.getOrNull()
                DataStoreHelper.removeLastWatched(id)
                CloudStreamApp.removeKey(DOWNLOAD_HEADER_CACHE, id.toString())
                if (prevEpisodeId != null && prevEpisodeId != 0) {
                    clearEpisodeProgress(prevEpisodeId)
                }
                historyDeleted++
            } catch (t: Throwable) {
                errors += "History $id: ${t.message ?: "could not delete"}"
            }
        }

        plan.bookmarkWrites.forEach { row ->
            try {
                if (row.watchState == WatchType.NONE.internalId) return@forEach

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
            } catch (t: Throwable) {
                errors += "Bookmark ${row.id}: ${t.message ?: "could not write"}"
            }
        }

        plan.bookmarkDeletes.forEach { id ->
            try {
                DataStoreHelper.setResultWatchState(id, WatchType.NONE.internalId)
                DataStoreHelper.deleteBookmarkedData(id)
                bookmarksDeleted++
            } catch (t: Throwable) {
                errors += "Bookmark $id: ${t.message ?: "could not delete"}"
            }
        }

        plan.watchedWrites.forEach { row ->
            try {
                if (DataStoreHelper.getVideoWatchState(row.id) != VideoWatchState.Watched) {
                    DataStoreHelper.setVideoWatchState(row.id, VideoWatchState.Watched)
                }
            } catch (t: Throwable) {
                errors += "Watched ${row.id}: ${t.message ?: "could not mark"}"
            }
        }

        plan.watchedDeletes.forEach { id ->
            try {
                if (DataStoreHelper.getVideoWatchState(id) == VideoWatchState.Watched) {
                    DataStoreHelper.setVideoWatchState(id, VideoWatchState.None)
                    watchedDeleted++
                }
            } catch (t: Throwable) {
                errors += "Watched $id: ${t.message ?: "could not unmark"}"
            }
        }

        plan.episodeProgressWrites.forEach { row ->
            try {
                if (row.episodeId != 0 && row.duration >= 30_000L) {
                    DataStoreHelper.setViewPos(row.episodeId, row.position, row.duration)
                    progressWritten++
                }
            } catch (t: Throwable) {
                errors += "Episode progress ${row.episodeId}: ${t.message ?: "could not write"}"
            }
        }

        plan.episodeProgressDeletes.forEach { epId ->
            runCatching { clearEpisodeProgress(epId) }
        }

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

    /** Adds repositories that came from the other device. Network failures are reported, not fatal. */
    fun addRepositories(urls: List<String>): Pair<Int, List<String>> {
        if (urls.isEmpty()) return 0 to emptyList()

        var added = 0
        val errors = mutableListOf<String>()

        runBlocking {
            val known = allRepositories().map { it.url }.toMutableSet()
            urls.forEach { rawUrl ->
                if (rawUrl.isBlank() || rawUrl == FALLBACK_REPO) return@forEach
                try {
                    val resolvedUrl = RepositoryManager.parseRepoUrl(rawUrl) ?: rawUrl
                    if (resolvedUrl in known) return@forEach
                    val repo = RepositoryManager.parseRepository(resolvedUrl)
                    if (repo == null) {
                        errors += "Repository unreachable: $rawUrl"
                        return@forEach
                    }
                    RepositoryManager.addRepository(
                        RepositoryData(
                            repo.iconUrl ?: "",
                            repo.name,
                            resolvedUrl,
                            repo.description,
                        )
                    )
                    known += resolvedUrl
                    added++
                } catch (t: Throwable) {
                    errors += "Repository $rawUrl: ${t.message ?: "could not add"}"
                }
            }
        }

        return added to errors
    }

    /** Clears Android 14+ read-only protection on an existing plugin file before replacing it. */
    fun preparePluginTarget(activity: Activity, internalName: String, repositoryUrl: String) {
        runCatching {
            val target = PluginManager.getPluginPath(activity, internalName, repositoryUrl)
            PluginManager.unloadPlugin(target.absolutePath)
            if (target.exists()) target.setWritable(true)
        }
    }

    /**
     * Installs plugins from cloud sync using direct URL first and falling back to live
     * repository lookups (which fixes updated hashes, moved filenames, or prebuilt repos).
     */
    fun installCloudPlugins(
        activity: Activity,
        plugins: List<PluginRecord>,
        suppressLocalSkips: Boolean,
        onProgress: (String, Int, Int) -> Unit,
    ): Pair<Int, List<String>> {
        if (plugins.isEmpty()) return 0 to emptyList()

        var installed = 0
        val errors = mutableListOf<String>()
        val repoCache = mutableMapOf<String, List<PluginWrapper>>()

        fun lookupInRepo(repo: RepositoryData, internalName: String): PluginWrapper? {
            val entries = repoCache.getOrPut(repo.url) {
                runCatching { runBlocking { RepositoryManager.getRepoPlugins(repo) } }
                    .getOrNull()
                    .orEmpty()
            }
            return entries.firstOrNull { it.plugin.internalName.equals(internalName, ignoreCase = true) }
        }

        fun findLiveCandidate(p: PluginRecord): PluginWrapper? {
            val repos = allRepositories().sortedByDescending {
                it.url.equals(p.repositoryUrl, ignoreCase = true)
            }
            for (repo in repos) {
                lookupInRepo(repo, p.internalName)?.let { return it }
            }
            val extraUrl = p.repositoryUrl
            if (extraUrl.startsWith("http") &&
                extraUrl != FALLBACK_REPO &&
                repos.none { it.url.equals(extraUrl, ignoreCase = true) }
            ) {
                val adhoc = RepositoryData("", "", extraUrl, null)
                lookupInRepo(adhoc, p.internalName)?.let { return it }
            }
            return null
        }

        val total = plugins.size
        plugins.forEachIndexed { idx, p ->
            onProgress(p.internalName, idx, total)
            val directUrl = p.url?.takeIf { it.startsWith("http") }
            var ok = false
            var lastError: String? = null

            if (directUrl != null) {
                val targetRepo = p.repositoryUrl.ifBlank { FALLBACK_REPO }
                preparePluginTarget(activity, p.internalName, targetRepo)
                try {
                    ok = runBlocking {
                        PluginManager.downloadPlugin(
                            activity,
                            directUrl,
                            p.sha256,
                            p.internalName,
                            targetRepo,
                            true,
                        )
                    }
                } catch (t: Throwable) {
                    lastError = t.message
                }
            }

            if (!ok) {
                val live = findLiveCandidate(p)
                if (live != null && live.plugin.url.startsWith("http")) {
                    val liveRepoUrl = live.repositoryData.url.ifBlank { p.repositoryUrl.ifBlank { FALLBACK_REPO } }
                    preparePluginTarget(activity, live.plugin.internalName, liveRepoUrl)
                    try {
                        ok = runBlocking {
                            PluginManager.downloadPlugin(
                                activity,
                                live.plugin.url,
                                live.plugin.fileHash,
                                live.plugin.internalName,
                                liveRepoUrl,
                                live.plugin.status != 0,
                            )
                        }
                    } catch (t: Throwable) {
                        lastError = t.message
                    }
                }
            }

            if (ok) {
                installed++
            } else if (directUrl == null) {
                if (!suppressLocalSkips) {
                    errors += "Skipped ${p.internalName}: local/sideloaded plugin (use Local Wi-Fi Sync)."
                }
            } else {
                errors += "Could not install ${p.internalName}${lastError?.let { ": $it" } ?: ""}"
            }
        }

        return installed to errors
    }

    /** Uninstalls plugins that the user deleted on a synced device (never touches DeviceSync itself). */
    fun deleteCloudPlugins(internalNames: List<String>): Pair<Int, List<String>> {
        if (internalNames.isEmpty()) return 0 to emptyList()
        var deleted = 0
        val errors = mutableListOf<String>()
        val localFiles = installedPlugins().associate { it.first.internalName to it.second }

        internalNames.forEach { name ->
            if (name.equals(SELF_PLUGIN, ignoreCase = true)) return@forEach
            val file = localFiles[name] ?: return@forEach
            try {
                val ok = runBlocking { PluginManager.deletePlugin(file) }
                if (ok) deleted++
                else errors += "Could not remove plugin $name"
            } catch (t: Throwable) {
                errors += "Could not remove plugin $name: ${t.message ?: "unknown error"}"
            }
        }
        return deleted to errors
    }

    /** Removes user-added repositories deleted on a synced device (prebuilt CloudStream repos stay safe). */
    fun removeRepositories(context: Context, urls: List<String>): Pair<Int, List<String>> {
        if (urls.isEmpty()) return 0 to emptyList()
        var removed = 0
        val errors = mutableListOf<String>()
        val prebuilt = runCatching { RepositoryManager.PREBUILT_REPOSITORIES.map { it.url }.toSet() }
            .getOrElse { emptySet() }
        val userRepos = runCatching { RepositoryManager.getRepositories().toList() }
            .getOrElse { return 0 to emptyList() }

        urls.forEach { url ->
            if (url.isBlank() || url in prebuilt) return@forEach
            val repo = userRepos.firstOrNull { it.url == url } ?: return@forEach
            try {
                runBlocking { RepositoryManager.removeRepository(context, repo) }
                removed++
            } catch (t: Throwable) {
                errors += "Repository $url: ${t.message ?: "could not remove"}"
            }
        }
        return removed to errors
    }

    fun refreshApp() {
        try {
            MainActivity.afterPluginsLoadedEvent.invoke(false)
        } catch (_: Throwable) {
            // The app may already be gone; the data is still written.
        }
        try {
            MainActivity.bookmarksUpdatedEvent.invoke(true)
        } catch (_: Throwable) {
        }
        try {
            MainActivity.reloadHomeEvent.invoke(true)
        } catch (_: Throwable) {
        }
        try {
            MainActivity.reloadLibraryEvent.invoke(true)
        } catch (_: Throwable) {
        }
    }

    private fun readHeaderCache(id: Int): DownloadObjects.DownloadHeaderCached? =
        runCatching {
            CloudStreamApp.getKeyClass(
                "$DOWNLOAD_HEADER_CACHE/$id",
                DownloadObjects.DownloadHeaderCached::class.java,
            )
        }.getOrNull() ?: runCatching {
            CloudStreamApp.getKeyClass(
                "$DOWNLOAD_HEADER_CACHE_BACKUP/$id",
                DownloadObjects.DownloadHeaderCached::class.java,
            )
        }.getOrNull()

    private fun clearEpisodeProgress(episodeId: Int) {
        if (episodeId == 0) return
        CloudStreamApp.removeKey("${DataStoreHelper.currentAccount}/$VIDEO_POS_DUR", episodeId.toString())
    }

    /** Cleans out broken headless Continue Watching rows that aren't shown on Home anyway. */
    fun pruneOrphanHistoryEntries(): Int {
        val ids = runCatching { DataStoreHelper.getAllResumeStateIds() }.getOrNull() ?: return 0
        var pruned = 0
        ids.forEach { id ->
            val header = if (id == 0) null else readHeaderCache(id)
            if (id == 0 || header == null || header.name.isBlank()) {
                runCatching { DataStoreHelper.removeLastWatched(id) }
                pruned++
            }
        }
        return pruned
    }

    private fun readHistory(): List<HistoryRecord> {
        val ids = runCatching { DataStoreHelper.getAllResumeStateIds() }.getOrNull() ?: return emptyList()
        return ids.mapNotNull { id ->
            runCatching {
                if (id == 0) return@mapNotNull null
                val resume = DataStoreHelper.getLastWatched(id) ?: return@mapNotNull null
                // CloudStream Home drops any Continue Watching item whose cached header is missing, so
                // check the backup key too and skip headless ghosts rather than syncing them elsewhere.
                val header = readHeaderCache(id) ?: return@mapNotNull null
                if (header.name.isBlank()) return@mapNotNull null
                val position = runCatching { DataStoreHelper.getViewPos(resume.episodeId) }.getOrNull()

                HistoryRecord(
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
            }.getOrNull()
        }
    }

    private fun readBookmarkedDataSafe(): List<DataStoreHelper.BookmarkedData>? {
        val bulk = runCatching { DataStoreHelper.getAllBookmarkedData() }
        if (bulk.isSuccess) return bulk.getOrThrow()

        // If one corrupted entry breaks getAllBookmarkedData(), recover all other rows key-by-key.
        val folder = "${DataStoreHelper.currentAccount}/$RESULT_WATCH_STATE_DATA"
        val keys = runCatching { CloudStreamApp.getKeys(folder) }.getOrNull() ?: return null
        return keys.mapNotNull { key ->
            val id = key.removePrefix("$folder/").toIntOrNull() ?: return@mapNotNull null
            runCatching { DataStoreHelper.getBookmarkedData(id) }.getOrNull()
        }
    }

    private fun readBookmarks(): List<BookmarkRecord> {
        val raw = readBookmarkedDataSafe() ?: return emptyList()
        return raw.mapNotNull { data ->
            runCatching {
                val id = data.id ?: return@mapNotNull null
                val state = DataStoreHelper.getResultWatchState(id)
                if (state == WatchType.NONE) return@mapNotNull null

                BookmarkRecord(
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
            }.getOrNull()
        }
    }

    private fun readWatchedEpisodes(ledger: SyncLedger): List<WatchedEpisodeRecord> {
        val times = ledger.watchedTimes()
        val now = System.currentTimeMillis()
        return watchedEpisodeIds().sorted().map { id ->
            WatchedEpisodeRecord(id = id, updatedAt = times[id] ?: now)
        }
    }

    private fun readEpisodeProgress(): List<EpisodeProgressRecord> = try {
        val folder = "${DataStoreHelper.currentAccount}/$VIDEO_POS_DUR"
        CloudStreamApp.getKeys(folder)
            ?.mapNotNull { key ->
                runCatching {
                    val epId = key.removePrefix("$folder/").toIntOrNull() ?: return@mapNotNull null
                    if (epId == 0) return@mapNotNull null
                    val posDur = DataStoreHelper.getViewPos(epId) ?: return@mapNotNull null
                    if (posDur.duration < 30_000L) return@mapNotNull null
                    EpisodeProgressRecord(
                        episodeId = epId,
                        position = posDur.position.coerceAtLeast(0L),
                        duration = posDur.duration,
                    )
                }.getOrNull()
            }
            ?.sortedBy { it.episodeId }
            ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    /** Returns null until CloudStream finishes loading plugins at startup so we never treat unloaded plugins as deleted. */
    fun installedPluginMapOrNull(): Map<String, Long>? {
        val loaded = runCatching {
            PluginManager.loadedLocalPlugins && PluginManager.loadedOnlinePlugins
        }.getOrDefault(false)
        if (!loaded) return null

        return installedPlugins().associate { (data, file) ->
            data.internalName to maxOf(file.lastModified(), 1L)
        }
    }

    /** Only tracks removable user repos — CloudStream's built-in repo entries are hardcoded in the app and aren't deletable, though extensions from them totally are. */
    fun userRepoUrlsOrNull(): Set<String>? = runCatching {
        val prebuilt = RepositoryManager.PREBUILT_REPOSITORIES.map { it.url }.toSet()
        RepositoryManager.getRepositories()
            .map { it.url }
            .filter { it.isNotBlank() && it !in prebuilt }
            .toSet()
    }.getOrNull()

    private fun readPlugins(ledger: SyncLedger? = null): List<PluginRecord> {
        val recordedTimes = ledger?.pluginTimes().orEmpty()
        return installedPlugins().mapNotNull { (data, file) ->
            runCatching {
                PluginRecord(
                    internalName = data.internalName,
                    version = data.version,
                    fileName = file.name,
                    sha256 = RepositoryManager.sha256(file),
                    size = file.length(),
                    repositoryUrl = repositoryUrlFor(file)
                        ?: data.url?.substringBeforeLast('/', "")?.takeIf { it.isNotBlank() }
                        ?: FALLBACK_REPO,
                    url = data.url,
                    updatedAt = recordedTimes[data.internalName] ?: maxOf(file.lastModified(), 1L),
                )
            }.getOrNull()
        }
    }

    private fun allRepositories(): List<RepositoryData> = runCatching {
        (RepositoryManager.getRepositories().toList() + RepositoryManager.PREBUILT_REPOSITORIES.toList())
            .distinctBy { it.url }
    }.getOrElse { emptyList() }

    private fun readRepos(): List<String> =
        allRepositories().map { it.url }.distinct()

    private fun installedPlugins(): List<Pair<PluginData, File>> = runCatching {
        val seen = mutableSetOf<String>()
        (PluginManager.getPluginsOnline().toList() + PluginManager.getPluginsLocal().toList())
            .mapNotNull { data ->
                runCatching {
                    if (data.internalName.equals(SELF_PLUGIN, ignoreCase = true)) return@mapNotNull null
                    if (!seen.add(data.internalName)) return@mapNotNull null

                    val file = File(data.filePath)
                    if (!file.isFile || file.length() <= 0L) return@mapNotNull null

                    data to file
                }.getOrNull()
            }
    }.getOrElse { emptyList() }

    /** Recovers the repository a plugin belongs to from its folder name across user & prebuilt repos. */
    private fun repositoryUrlFor(file: File): String? {
        val folder = file.parentFile?.name ?: return null
        return allRepositories()
            .firstOrNull { PluginManager.getPluginSanitizedFileName(it.url) == folder }
            ?.url
    }

    private fun tvType(name: String): TvType? {
        val cleaned = name.trim()
        if (cleaned.isEmpty()) return null
        return TvType.values().firstOrNull { it.name.equals(cleaned, ignoreCase = true) }
    }

    fun sha256(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return "sha256-" + digest.joinToString("") { "%02x".format(it) }
    }
}
