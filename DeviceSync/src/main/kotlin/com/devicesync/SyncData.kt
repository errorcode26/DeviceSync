package com.devicesync

import android.app.Activity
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

    fun historyIdsOrNull(): Set<Int>? = runCatching {
        DataStoreHelper.getAllResumeStateIds()?.toSet() ?: emptySet()
    }.getOrNull()

    fun historyIds(): Set<Int> = historyIdsOrNull().orEmpty()

    fun bookmarkIdsOrNull(): Set<Int>? {
        val raw = readBookmarkedDataSafe() ?: return null
        return raw.mapNotNull { runCatching { it.id }.getOrNull() }.toSet()
    }

    fun bookmarkIds(): Set<Int> = bookmarkIdsOrNull().orEmpty()

    fun watchedEpisodeIdsOrNull(): Set<Int>? = runCatching {
        val folder = "${DataStoreHelper.currentAccount}/$VIDEO_WATCH_STATE"
        CloudStreamApp.getKeys(folder)
            ?.mapNotNull { key ->
                runCatching {
                    val id = key.removePrefix("$folder/").toIntOrNull() ?: return@mapNotNull null
                    if (DataStoreHelper.getVideoWatchState(id) == VideoWatchState.Watched) id else null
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
        val inv = inventory()
        val pluginVersionSum = installedPlugins().sumOf { it.first.version }
        val posCount = runCatching {
            val folder = "${DataStoreHelper.currentAccount}/$VIDEO_POS_DUR"
            CloudStreamApp.getKeys(folder)?.size ?: 0
        }.getOrDefault(0)
        val nht = newestHistoryTime()
        val nbt = newestBookmarkTime()
        "${DataStoreHelper.selectedKeyIndex}:${inv.history}:${inv.bookmarks}:${inv.watched}:${inv.plugins}:$pluginVersionSum:$posCount:$nht:$nbt"
    }.getOrElse { "" }

    fun snapshot(scope: SyncScope, deviceName: String, ledger: SyncLedger): SyncPayload {
        val inventory = inventory()
        val history = if (scope.history) readHistory() else emptyList()
        val bookmarks = if (scope.bookmarks) readBookmarks() else emptyList()
        val episodeProgress = if (scope.history) readEpisodeProgress() else emptyList()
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
            plugins = if (scope.plugins) readPlugins() else emptyList(),
            repos = if (scope.plugins) readRepos() else emptyList(),
            historyTombstones = if (scope.history) ledger.historyTombstones() else emptyList(),
            bookmarkTombstones = if (scope.bookmarks) ledger.bookmarkTombstones() else emptyList(),
            watchedCount = inventory.watched,
            watchedEpisodes = if (scope.history) readWatchedEpisodes(ledger) else emptyList(),
            episodeProgress = episodeProgress,
            watchedTombstones = if (scope.history) ledger.watchedTombstones() else emptyList(),
        )
    }

    fun pluginFileFor(internalName: String): File? =
        installedPlugins().firstOrNull { it.first.internalName == internalName }?.second

    /** Small payload used before a sync to tell the other side what exists. */
    fun manifest(deviceName: String): SyncPayload {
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
            plugins = readPlugins(),
            repos = readRepos(),
            watchedCount = inventory.watched,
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
                DataStoreHelper.setLastWatched(
                    row.parentId,
                    row.episodeId,
                    row.episode,
                    row.season,
                    isFromDownload = row.isFromDownload,
                    updateTime = row.updateTime,
                )

                val type = tvType(row.type)
                if (type != null && row.name.isNotBlank()) {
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
                DataStoreHelper.removeLastWatched(id)
                CloudStreamApp.removeKey(DOWNLOAD_HEADER_CACHE, id.toString())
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
                if (row.duration >= 30_000L) {
                    DataStoreHelper.setViewPos(row.episodeId, row.position, row.duration)
                    progressWritten++
                }
            } catch (t: Throwable) {
                errors += "Episode progress ${row.episodeId}: ${t.message ?: "could not write"}"
            }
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

    private fun readHistory(): List<HistoryRecord> {
        val ids = runCatching { DataStoreHelper.getAllResumeStateIds() }.getOrNull() ?: return emptyList()
        return ids.mapNotNull { id ->
            runCatching {
                val resume = DataStoreHelper.getLastWatched(id) ?: return@mapNotNull null
                // getKeyClass instead of the inline getKey: the app jar is built for JVM 11
                // and this module targets 1.8, so inlining it is not allowed.
                val header = runCatching {
                    CloudStreamApp.getKeyClass(
                        "$DOWNLOAD_HEADER_CACHE/$id",
                        DownloadObjects.DownloadHeaderCached::class.java,
                    )
                }.getOrNull()
                val position = runCatching { DataStoreHelper.getViewPos(resume.episodeId) }.getOrNull()

                HistoryRecord(
                    parentId = resume.parentId,
                    episodeId = resume.episodeId,
                    episode = resume.episode,
                    season = resume.season,
                    updateTime = resume.updateTime,
                    isFromDownload = resume.isFromDownload,
                    name = header?.name ?: "",
                    url = header?.url ?: "",
                    apiName = header?.apiName ?: "",
                    type = header?.type?.name ?: "",
                    poster = header?.poster,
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

    private fun readPlugins(): List<PluginRecord> = installedPlugins().mapNotNull { (data, file) ->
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
            )
        }.getOrNull()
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

    private fun tvType(name: String): TvType? =
        TvType.values().firstOrNull { it.name == name }

    fun sha256(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return "sha256-" + digest.joinToString("") { "%02x".format(it) }
    }
}
