package com.devicesync

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.runBlocking
import java.net.URLEncoder

/**
 * Drives a sync session. The device that joined is the one making requests;
 * the device that hosted only answers. Both sides merge, so the result is
 * identical either way.
 */
object SyncEngine {

    // Shared lock across Cloud Sync and Local Wi-Fi Sync so they don't step on each other's DataStore/ledger writes.
    internal val stateLock = Any()

    /**
     * Checks what disappeared since the last sync so deletions propagate as tombstones,
     * timestamps newly watched episodes, and clears old tombstones if items came back newer.
     */
    fun prepareLocal(
        ledger: SyncLedger,
        now: Long = System.currentTimeMillis(),
        currentHistoryIds: Set<Int>? = null,
        currentBookmarkIds: Set<Int>? = null,
        currentWatchedIds: Set<Int>? = null,
        currentHistoryTimes: Map<Int, Long>? = null,
        currentBookmarkTimes: Map<Int, Long>? = null,
    ) {
        val histTimes = currentHistoryTimes ?: if (currentHistoryIds == null) runCatching { SyncData.historyTimestampMap() }.getOrNull() else null
        val resolvedHistIds = currentHistoryIds ?: histTimes?.keys ?: runCatching { SyncData.historyIdsOrNull() }.getOrNull()
        reconcileCollection(
            now = now,
            currentIds = resolvedHistIds,
            currentTimes = histTimes,
            knownIds = ledger.knownHistory(),
            previousTimes = ledger.historyTimes(),
            existingTombstones = ledger.historyTombstones(),
            addTombstones = ledger::storeHistoryTombstones,
            removeTombstones = ledger::removeHistoryTombstones,
        )

        val bmkTimes = currentBookmarkTimes ?: if (currentBookmarkIds == null) runCatching { SyncData.bookmarkTimestampMap() }.getOrNull() else null
        val resolvedBmkIds = currentBookmarkIds ?: bmkTimes?.keys ?: runCatching { SyncData.bookmarkIdsOrNull() }.getOrNull()
        reconcileCollection(
            now = now,
            currentIds = resolvedBmkIds,
            currentTimes = bmkTimes,
            knownIds = ledger.knownBookmarks(),
            previousTimes = ledger.bookmarkTimes(),
            existingTombstones = ledger.bookmarkTombstones(),
            addTombstones = ledger::storeBookmarkTombstones,
            removeTombstones = ledger::removeBookmarkTombstones,
        )

        val watchedIds = currentWatchedIds ?: runCatching { SyncData.watchedEpisodeIdsOrNull() }.getOrNull()
        if (watchedIds != null) {
            val knownWatched = ledger.watchedTimes().toMutableMap()
            val unmarkedWatched = knownWatched.keys - watchedIds
            if (unmarkedWatched.isNotEmpty()) {
                val tombs = unmarkedWatched.map { id -> Tombstone(id, maxOf(now, knownWatched[id] ?: 0L)) }
                ledger.storeWatchedTombstones(tombs)
                unmarkedWatched.forEach { knownWatched.remove(it) }
            }
            val newlyMarkedWatched = watchedIds - knownWatched.keys
            if (newlyMarkedWatched.isNotEmpty()) {
                newlyMarkedWatched.forEach { knownWatched[it] = now }
                ledger.removeWatchedTombstones(newlyMarkedWatched)
            }
            if (unmarkedWatched.isNotEmpty() || newlyMarkedWatched.isNotEmpty()) {
                ledger.setWatchedTimes(knownWatched)
            }
        }

        // Wait until CloudStream actually finishes loading plugins at boot — otherwise an early sync
        // sees an empty folder, panics, and tombstones every single extension the user owns. Ask me how I know.
        val pluginTimesOnDisk = runCatching { SyncData.installedPluginMapOrNull() }.getOrNull()
        reconcileStringCollection(
            now = now,
            baselineInitialized = ledger.hasPluginBaseline(),
            markBaseline = ledger::markPluginBaseline,
            currentTimes = pluginTimesOnDisk,
            previousTimes = ledger.pluginTimes(),
            existingTombstones = ledger.pluginTombstones(),
            setTimes = ledger::setPluginTimes,
            addTombstones = ledger::storePluginTombstones,
            removeTombstones = ledger::removePluginTombstones,
        )

        val prevRepos = ledger.repoTimes()
        val hasRepoBaseline = ledger.hasRepoBaseline()
        val currentRepos = runCatching { SyncData.userRepoUrlsOrNull() }.getOrNull()?.associateWith { url ->
            if (hasRepoBaseline) (prevRepos[url] ?: now) else 1L
        }
        reconcileStringCollection(
            now = now,
            baselineInitialized = hasRepoBaseline,
            markBaseline = ledger::markRepoBaseline,
            currentTimes = currentRepos,
            previousTimes = prevRepos,
            existingTombstones = ledger.repoTombstones(),
            setTimes = ledger::setRepoTimes,
            addTombstones = ledger::storeRepoTombstones,
            removeTombstones = ledger::removeRepoTombstones,
        )
    }

    internal fun reconcileStringCollection(
        now: Long,
        baselineInitialized: Boolean,
        markBaseline: () -> Unit,
        currentTimes: Map<String, Long>?,
        previousTimes: Map<String, Long>,
        existingTombstones: List<KeyTombstone>,
        setTimes: (Map<String, Long>) -> Unit,
        addTombstones: (Collection<KeyTombstone>) -> Unit,
        removeTombstones: (Collection<String>) -> Unit,
    ) {
        if (currentTimes == null) return

        if (!baselineInitialized) {
            // Seed existing plugins/repos without stamping `now` onto old stuff so a delete from another device still wins.
            setTimes(currentTimes)
            markBaseline()
            if (existingTombstones.isNotEmpty()) {
                val superseded = existingTombstones.mapNotNull { tomb ->
                    val liveTime = currentTimes[tomb.key] ?: return@mapNotNull null
                    if (liveTime > tomb.time) tomb.key else null
                }
                if (superseded.isNotEmpty()) removeTombstones(superseded)
            }
            return
        }

        val updated = previousTimes.toMutableMap()
        val removed = previousTimes.keys - currentTimes.keys
        if (removed.isNotEmpty()) {
            addTombstones(removed.map { key -> KeyTombstone(key, maxOf(now, previousTimes[key] ?: 0L)) })
            removed.forEach { updated.remove(it) }
        }

        val added = currentTimes.keys - previousTimes.keys
        if (added.isNotEmpty()) {
            added.forEach { key ->
                // Stamp at least `now` so reinstalling something beats its old delete tombstone.
                updated[key] = maxOf(now, currentTimes[key] ?: 0L)
            }
        }

        if (existingTombstones.isNotEmpty()) {
            val superseded = existingTombstones.mapNotNull { tomb ->
                val liveTime = updated[tomb.key] ?: return@mapNotNull null
                if (liveTime > tomb.time) tomb.key else null
            }
            if (superseded.isNotEmpty()) removeTombstones(superseded)
        }

        if (removed.isNotEmpty() || added.isNotEmpty()) {
            setTimes(updated)
        }
    }

    internal fun reconcileCollection(
        now: Long,
        currentIds: Set<Int>?,
        currentTimes: Map<Int, Long>?,
        knownIds: Set<Int>,
        previousTimes: Map<Int, Long>,
        existingTombstones: List<Tombstone>,
        addTombstones: (Collection<Tombstone>) -> Unit,
        removeTombstones: (Collection<Int>) -> Unit,
    ) {
        if (currentIds == null) return

        val missing = knownIds - currentIds
        if (missing.isNotEmpty()) {
            // Stamp deletes at least as high as the item's last-seen timestamp so minor TV/phone
            // clock drift never causes an older item on a peer to overwrite our deletion.
            addTombstones(missing.map { id -> Tombstone(id, maxOf(now, previousTimes[id] ?: 0L)) })
        }

        if (currentTimes != null && existingTombstones.isNotEmpty()) {
            val superseded = existingTombstones.mapNotNull { tomb ->
                val liveTime = currentTimes[tomb.id] ?: return@mapNotNull null
                if (liveTime > tomb.time) tomb.id else null
            }
            if (superseded.isNotEmpty()) removeTombstones(superseded)
        }
    }

    /** Persists merge tombstones and updates known IDs/timestamps after applying [plan]. */
    fun commitMerge(ledger: SyncLedger, plan: MergePlan) {
        ledger.storeHistoryTombstones(plan.historyTombstonesToStore)
        ledger.storeBookmarkTombstones(plan.bookmarkTombstonesToStore)
        ledger.recordWatched(plan.watchedWrites)
        ledger.forgetWatched(plan.watchedDeletes)
        ledger.storeWatchedTombstones(plan.watchedTombstonesToStore)
        ledger.storePluginTombstones(plan.pluginTombstonesToStore)
        ledger.storeRepoTombstones(plan.repoTombstonesToStore)

        // Store incoming timestamps before snapshot so cloud installs keep their origin time instead of local clock noise.
        if (plan.pluginsToInstall.isNotEmpty() || plan.pluginsToDelete.isNotEmpty()) {
            val updated = ledger.pluginTimes().toMutableMap()
            plan.pluginsToDelete.forEach { updated.remove(it) }
            plan.pluginsToInstall.forEach { plugin ->
                if (plugin.updatedAt > 0L) {
                    updated[plugin.internalName] = maxOf(updated[plugin.internalName] ?: 0L, plugin.updatedAt)
                }
            }
            ledger.setPluginTimes(updated)
        }
        if (plan.reposToAdd.isNotEmpty() || plan.reposToDelete.isNotEmpty()) {
            val updated = ledger.repoTimes().toMutableMap()
            plan.reposToDelete.forEach { updated.remove(it) }
            plan.repoWriteTimes.forEach { (url, time) ->
                if (time > 0L) {
                    updated[url] = maxOf(updated[url] ?: 0L, time)
                }
            }
            ledger.setRepoTimes(updated)
        }

        commitLocalSnapshot(ledger)
    }

    /** Saves current live history/bookmark/plugin/repo state and clears any tombstones that live items beat. */
    fun commitLocalSnapshot(ledger: SyncLedger) {
        val now = System.currentTimeMillis()
        val histTimes = runCatching { SyncData.historyTimestampMap() }.getOrNull()
        val bmkTimes = runCatching { SyncData.bookmarkTimestampMap() }.getOrNull()
        val histMap = histTimes ?: (runCatching { SyncData.historyIdsOrNull() }.getOrNull() ?: ledger.knownHistory())
            .associateWith { ledger.historyTimes()[it] ?: 0L }
        val bmkMap = bmkTimes ?: (runCatching { SyncData.bookmarkIdsOrNull() }.getOrNull() ?: ledger.knownBookmarks())
            .associateWith { ledger.bookmarkTimes()[it] ?: 0L }

        if (histTimes != null) {
            val staleHist = ledger.historyTombstones().mapNotNull { t ->
                val live = histTimes[t.id] ?: return@mapNotNull null
                if (live > t.time) t.id else null
            }
            if (staleHist.isNotEmpty()) ledger.removeHistoryTombstones(staleHist)
        }
        if (bmkTimes != null) {
            val staleBmk = ledger.bookmarkTombstones().mapNotNull { t ->
                val live = bmkTimes[t.id] ?: return@mapNotNull null
                if (live > t.time) t.id else null
            }
            if (staleBmk.isNotEmpty()) ledger.removeBookmarkTombstones(staleBmk)
        }

        ledger.commitWithTimes(histMap, bmkMap)

        runCatching { SyncData.installedPluginMapOrNull() }.getOrNull()?.let { diskPlugins ->
            val prev = ledger.pluginTimes()
            val hasBaseline = ledger.hasPluginBaseline()
            val resolved = diskPlugins.mapValues { (name, diskMtime) ->
                prev[name] ?: maxOf(diskMtime, if (hasBaseline) now else 1L)
            }
            val stalePluginTombs = ledger.pluginTombstones().mapNotNull { t ->
                val live = resolved[t.key] ?: return@mapNotNull null
                if (live > t.time) t.key else null
            }
            if (stalePluginTombs.isNotEmpty()) ledger.removePluginTombstones(stalePluginTombs)
            ledger.setPluginTimes(resolved)
            ledger.markPluginBaseline()
        }

        runCatching { SyncData.userRepoUrlsOrNull() }.getOrNull()?.let { liveRepos ->
            val prev = ledger.repoTimes()
            val hasBaseline = ledger.hasRepoBaseline()
            val resolved = liveRepos.associateWith { url ->
                prev[url] ?: if (hasBaseline) now else 1L
            }
            val staleRepoTombs = ledger.repoTombstones().mapNotNull { t ->
                val live = resolved[t.key] ?: return@mapNotNull null
                if (live > t.time) t.key else null
            }
            if (staleRepoTombs.isNotEmpty()) ledger.removeRepoTombstones(staleRepoTombs)
            ledger.setRepoTimes(resolved)
            ledger.markRepoBaseline()
        }
    }

    fun syncAsGuest(
        activity: Activity,
        host: String,
        port: Int,
        token: String,
        scope: SyncScope,
        ledger: SyncLedger,
        deviceName: String,
        onProgress: (String, Float) -> Unit,
    ): SyncResult {
        val started = System.currentTimeMillis()
        val errors = mutableListOf<String>()

        fun fail(message: String): SyncResult = SyncResult(
            ok = false,
            message = message,
            durationMs = System.currentTimeMillis() - started,
            errors = errors.toList(),
        )

        if (!scope.any) return fail("Pick at least one thing to sync.")

        try {
            val local = synchronized(stateLock) {
                prepareLocal(ledger)
                SyncData.snapshot(scope, deviceName, ledger)
            }

            onProgress("Contacting the other device...", 0.05f)
            val manifestResult = SyncHttp.getResult(
                "http://$host:$port/sync/manifest?token=$token",
                8_000,
            )
            val manifestText = manifestResult.body
                ?: return fail(
                    manifestResult.reason()
                        ?: "Could not reach the other device. Keep its DeviceSync screen open and try again."
                )

            val manifest = SyncWire.decode(manifestText)
                ?: return fail("The other device sent an unexpected response.")

            accountMismatch(manifest)?.let { return fail(it) }

            var installed = 0
            var sent = 0

            if (scope.plugins) {
                val total = manifest.plugins.size.coerceAtLeast(1)
                val localTombs = local.pluginTombstones.associateBy { it.key }
                val remoteTombs = manifest.pluginTombstones.associateBy { it.key }

                manifest.plugins.forEachIndexed { index, remote ->
                    if (remote.internalName.equals("DeviceSync", ignoreCase = true)) return@forEachIndexed
                    val rTomb = remoteTombs[remote.internalName]
                    if (rTomb != null && rTomb.time >= remote.updatedAt) return@forEachIndexed
                    val lTomb = localTombs[remote.internalName]
                    if (lTomb != null && lTomb.time >= remote.updatedAt) return@forEachIndexed

                    val mine = local.plugins.firstOrNull { it.internalName == remote.internalName }
                    if (mine != null && mine.version >= remote.version) return@forEachIndexed

                    onProgress(
                        "Installing ${remote.internalName}...",
                        0.15f + 0.35f * index / total,
                    )
                    try {
                        SyncData.preparePluginTarget(activity, remote.internalName, remote.repositoryUrl)
                        val url = "http://$host:$port/sync/plugin" +
                            "?token=$token&name=${encode(remote.internalName)}"
                        val ok = runBlocking {
                            AutoSync.suppressChanges {
                                PluginManager.downloadPlugin(
                                    activity,
                                    url,
                                    remote.sha256,
                                    remote.internalName,
                                    remote.repositoryUrl,
                                    true,
                                )
                            }
                        }
                        if (ok) installed++
                        else errors += "Could not install ${remote.internalName}"
                    } catch (t: Throwable) {
                        errors += "Could not install ${remote.internalName}: " +
                            (t.message ?: "unknown error")
                    }
                }

                val peerPlugins = manifest.plugins.associateBy { it.internalName }
                local.plugins.forEachIndexed { index, mine ->
                    val theirs = peerPlugins[mine.internalName]
                    if (theirs != null && theirs.version >= mine.version) return@forEachIndexed
                    val rTomb = remoteTombs[mine.internalName]
                    if (rTomb != null && rTomb.time >= mine.updatedAt) return@forEachIndexed

                    val file = SyncData.pluginFileFor(mine.internalName) ?: return@forEachIndexed
                    onProgress("Sending ${mine.internalName}...", 0.5f + 0.1f * index / total)
                    try {
                        val url = "http://$host:$port/sync/plugin" +
                            "?token=$token" +
                            "&name=${encode(mine.internalName)}" +
                            "&sha=${encode(mine.sha256)}" +
                            "&repo=${encode(mine.repositoryUrl)}"
                        val push = SyncHttp.postBytesResult(url, file.readBytes(), 120_000)
                        if (push.ok) sent++
                        else errors += "Could not send ${mine.internalName}: ${push.reason() ?: "rejected"}"
                    } catch (t: Throwable) {
                        errors += "Could not send ${mine.internalName}: " +
                            (t.message ?: "unknown error")
                    }
                }
            }

            var historyDeleted = 0
            var bookmarksDeleted = 0
            var reposAdded = 0
            var reposDeleted = 0
            var pluginsDeleted = 0
            var historyAdded = 0
            var historyUpdated = 0
            var bookmarksAdded = 0
            var bookmarksUpdated = 0
            var watchedAdded = 0
            var watchedDeleted = 0
            var progressUpdated = 0

            // One round trip carries data and repositories, even for a plugins-only sync.
            if (scope.any) {
                onProgress("Merging history and bookmarks...", 0.62f)
                val result = SyncHttp.postResult(
                    "http://$host:$port/sync/apply?token=$token&${scope.asQuery()}",
                    SyncWire.encode(local),
                    60_000,
                )

                val response = result.body
                    ?: return fail(result.reason() ?: "The other device did not accept the data.")

                val remote = SyncWire.decode(response)
                    ?: return fail("The other device sent unexpected data.")

                onProgress("Applying changes...", 0.8f)
                val computed: MergePlan
                val applied: SyncData.ApplyOutcome
                val reposAddedRes: Pair<Int, List<String>>
                val reposDeletedRes: Pair<Int, List<String>>
                val pluginsDeletedRes: Pair<Int, List<String>>
                synchronized(stateLock) {
                    computed = MergePlanner.plan(local, remote.filtered(scope))
                    applied = AutoSync.suppressChanges { SyncData.apply(computed) }
                    reposAddedRes = if (scope.plugins) {
                        AutoSync.suppressChanges { SyncData.addRepositories(computed.reposToAdd) }
                    } else 0 to emptyList()
                    reposDeletedRes = if (scope.plugins) {
                        AutoSync.suppressChanges { SyncData.removeRepositories(activity, computed.reposToDelete) }
                    } else 0 to emptyList()
                    pluginsDeletedRes = if (scope.plugins) {
                        AutoSync.suppressChanges { SyncData.deleteCloudPlugins(computed.pluginsToDelete) }
                    } else 0 to emptyList()
                    // Commit only AFTER disk adds/deletes settle so snapshot doesn't capture stale state.
                    commitMerge(ledger, computed)
                }

                historyAdded = computed.historyAdded
                historyUpdated = computed.historyUpdated
                historyDeleted = applied.historyDeleted
                bookmarksAdded = computed.bookmarksAdded
                bookmarksUpdated = computed.bookmarksUpdated
                bookmarksDeleted = applied.bookmarksDeleted
                watchedAdded = computed.watchedAdded
                watchedDeleted = applied.watchedDeleted
                progressUpdated = applied.progressWritten

                errors += applied.errors
                errors += remote.warnings.take(5)

                reposAdded = reposAddedRes.first
                errors += reposAddedRes.second
                reposDeleted = reposDeletedRes.first
                errors += reposDeletedRes.second
                pluginsDeleted = pluginsDeletedRes.first
                errors += pluginsDeletedRes.second
            } else {
                synchronized(stateLock) { commitLocalSnapshot(ledger) }
            }

            onProgress("Finishing...", 0.97f)

            return SyncResult(
                ok = true,
                durationMs = System.currentTimeMillis() - started,
                historyAdded = historyAdded,
                historyUpdated = historyUpdated,
                historyDeleted = historyDeleted,
                bookmarksAdded = bookmarksAdded,
                bookmarksUpdated = bookmarksUpdated,
                bookmarksDeleted = bookmarksDeleted,
                pluginsInstalled = installed,
                pluginsSent = sent,
                reposAdded = reposAdded,
                peerDevice = manifest.device,
                peerWasNew = manifest.isNewDevice,
                errors = errors,
                watchedAdded = watchedAdded,
                watchedDeleted = watchedDeleted,
                progressUpdated = progressUpdated,
                pluginsDeleted = pluginsDeleted,
                reposDeleted = reposDeleted,
            )
        } catch (t: Throwable) {
            return fail("Sync stopped: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * Host side. Merges what the guest sent and returns this device's own
     * snapshot so the guest can merge it in turn.
     */
    fun applyIncoming(
        context: Context,
        body: String,
        scope: SyncScope,
        ledger: SyncLedger,
        deviceName: String,
        onProgress: (String, Float) -> Unit,
    ): Pair<SyncResult, String> {
        val started = System.currentTimeMillis()

        val incoming = SyncWire.decode(body)
            ?: return SyncResult(ok = false, message = "Malformed payload.") to ""

        accountMismatch(incoming)?.let {
            return SyncResult(ok = false, message = it) to ""
        }

        return try {
            synchronized(stateLock) {
                prepareLocal(ledger)
                onProgress("Reading this device's data...", 0.2f)
                val local = SyncData.snapshot(scope, deviceName, ledger)

                onProgress("Merging history and bookmarks...", 0.55f)
                val plan = MergePlanner.plan(local, incoming.filtered(scope))
                val outcome = AutoSync.suppressChanges { SyncData.apply(plan) }

                val repoResult = if (scope.plugins) {
                    AutoSync.suppressChanges { SyncData.addRepositories(plan.reposToAdd) }
                } else 0 to emptyList()
                val repoDelResult = if (scope.plugins) {
                    AutoSync.suppressChanges { SyncData.removeRepositories(context, plan.reposToDelete) }
                } else 0 to emptyList()
                val pluginDelResult = if (scope.plugins) {
                    AutoSync.suppressChanges { SyncData.deleteCloudPlugins(plan.pluginsToDelete) }
                } else 0 to emptyList()

                commitMerge(ledger, plan)

                val errors = buildList {
                    addAll(outcome.errors)
                    addAll(repoResult.second)
                    addAll(repoDelResult.second)
                    addAll(pluginDelResult.second)
                    addAll(incoming.warnings.take(5))
                }

                val result = SyncResult(
                    ok = true,
                    durationMs = System.currentTimeMillis() - started,
                    historyAdded = plan.historyAdded,
                    historyUpdated = plan.historyUpdated,
                    historyDeleted = outcome.historyDeleted,
                    bookmarksAdded = plan.bookmarksAdded,
                    bookmarksUpdated = plan.bookmarksUpdated,
                    bookmarksDeleted = outcome.bookmarksDeleted,
                    reposAdded = repoResult.first,
                    peerDevice = incoming.device,
                    peerWasNew = incoming.isNewDevice,
                    errors = errors,
                    watchedAdded = plan.watchedAdded,
                    watchedDeleted = outcome.watchedDeleted,
                    progressUpdated = outcome.progressWritten,
                    pluginsDeleted = pluginDelResult.first,
                    reposDeleted = repoDelResult.first,
                )

                onProgress("Sending this device's data back...", 0.9f)
                result to SyncWire.encode(local)
            }
        } catch (t: Throwable) {
            return SyncResult(
                ok = false,
                message = "Could not apply the data: ${t.message ?: t.javaClass.simpleName}",
                durationMs = System.currentTimeMillis() - started,
            ) to ""
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /**
     * Refuses to merge data from a different CloudStream profile. The app
     * namespaces history and bookmarks per profile, so copying across them
     * would mix two people's lists.
     */
    private fun accountMismatch(peer: SyncPayload): String? {
        val mine = DataStoreHelper.selectedKeyIndex
        val theirs = peer.accountIndex
        if (mine < 0 || theirs < 0 || mine == theirs) return null

        val mineName = SyncData.currentAccountName()
        val theirsName = peer.account.ifBlank { "profile ${theirs + 1}" }
        return "The other device is on a different profile (\"$mineName\" here, " +
            "\"$theirsName\" there). Switch both devices to the same profile, then try again."
    }
}
