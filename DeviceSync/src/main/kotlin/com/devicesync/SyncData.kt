package com.devicesync

import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStoreHelper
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
    )

    fun historyIds(): Set<Int> = DataStoreHelper.getAllResumeStateIds()?.toSet() ?: emptySet()

    fun bookmarkIds(): Set<Int> = DataStoreHelper.getAllBookmarkedData()
        .mapNotNull { it.id }
        .toSet()

    fun inventory(): DeviceInventory = DeviceInventory(
        history = DataStoreHelper.getAllResumeStateIds()?.size ?: 0,
        bookmarks = DataStoreHelper.getAllBookmarkedData().size,
        plugins = installedPlugins().size,
    )

    fun snapshot(scope: SyncScope, deviceName: String, ledger: SyncLedger): SyncPayload {
        val inventory = inventory()
        val history = if (scope.history) readHistory() else emptyList()
        val bookmarks = if (scope.bookmarks) readBookmarks() else emptyList()
        return SyncPayload(
            device = deviceName,
            isNewDevice = inventory.isNew,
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
            isNewDevice = inventory.isNew,
            account = currentAccountName(),
            accountIndex = DataStoreHelper.selectedKeyIndex,
            historyCount = inventory.history,
            bookmarkCount = inventory.bookmarks,
            newestHistoryTime = history.maxOfOrNull { it.updateTime } ?: 0L,
            newestBookmarkTime = bookmarks.maxOfOrNull { it.bookmarkedTime } ?: 0L,
            plugins = readPlugins(),
            repos = readRepos(),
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
                DataStoreHelper.deleteBookmarkedData(id)
                bookmarksDeleted++
            } catch (t: Throwable) {
                errors += "Bookmark $id: ${t.message ?: "could not delete"}"
            }
        }

        return ApplyOutcome(
            historyWritten = historyWritten,
            historyDeleted = historyDeleted,
            bookmarksWritten = bookmarksWritten,
            bookmarksDeleted = bookmarksDeleted,
            errors = errors,
        )
    }

    /** Adds repositories that came from the other device. Network failures are reported, not fatal. */
    fun addRepositories(urls: List<String>): Pair<Int, List<String>> {
        if (urls.isEmpty()) return 0 to emptyList()

        var added = 0
        val errors = mutableListOf<String>()

        runBlocking {
            urls.forEach { url ->
                try {
                    if (RepositoryManager.getRepositories().any { it.url == url }) return@forEach
                    val repo = RepositoryManager.parseRepository(url)
                    if (repo == null) {
                        errors += "Repository unreachable: $url"
                        return@forEach
                    }
                    RepositoryManager.addRepository(
                        RepositoryData(
                            repo.iconUrl ?: "",
                            repo.name,
                            url,
                            repo.description,
                        )
                    )
                    added++
                } catch (t: Throwable) {
                    errors += "Repository $url: ${t.message ?: "could not add"}"
                }
            }
        }

        return added to errors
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
        val ids = DataStoreHelper.getAllResumeStateIds() ?: return emptyList()
        return ids.mapNotNull { id ->
            val resume = DataStoreHelper.getLastWatched(id) ?: return@mapNotNull null
            // getKeyClass instead of the inline getKey: the app jar is built for JVM 11
            // and this module targets 1.8, so inlining it is not allowed.
            val header = CloudStreamApp.getKeyClass(
                "$DOWNLOAD_HEADER_CACHE/$id",
                DownloadObjects.DownloadHeaderCached::class.java,
            )
            val position = DataStoreHelper.getViewPos(resume.episodeId)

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
        }
    }

    private fun readBookmarks(): List<BookmarkRecord> =
        DataStoreHelper.getAllBookmarkedData().mapNotNull { data ->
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
        }

    private fun readPlugins(): List<PluginRecord> = installedPlugins().map { (data, file) ->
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
    }

    private fun readRepos(): List<String> =
        RepositoryManager.getRepositories().map { it.url }.distinct()

    private fun installedPlugins(): List<Pair<PluginData, File>> {
        val seen = mutableSetOf<String>()
        return (PluginManager.getPluginsOnline().toList() + PluginManager.getPluginsLocal().toList())
            .mapNotNull { data ->
                if (data.internalName.equals(SELF_PLUGIN, ignoreCase = true)) return@mapNotNull null
                if (!seen.add(data.internalName)) return@mapNotNull null

                val file = File(data.filePath)
                if (!file.isFile || file.length() <= 0L) return@mapNotNull null

                data to file
            }
    }

    /** Recovers the repository a plugin belongs to from its folder name. */
    private fun repositoryUrlFor(file: File): String? {
        val folder = file.parentFile?.name ?: return null
        return RepositoryManager.getRepositories()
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
