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
        commitLocalSnapshot(ledger)
    }

    /** Saves current live history/bookmark IDs + timestamps and clears any dead tombstones they beat. */
    fun commitLocalSnapshot(ledger: SyncLedger) {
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

                manifest.plugins.forEachIndexed { index, remote ->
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
                            PluginManager.downloadPlugin(
                                activity,
                                url,
                                remote.sha256,
                                remote.internalName,
                                remote.repositoryUrl,
                                true,
                            )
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
                val (plan, outcome, reposAddedAndErrors) = synchronized(stateLock) {
                    val computed = MergePlanner.plan(local, remote.filtered(scope))
                    val applied = SyncData.apply(computed)
                    commitMerge(ledger, computed)
                    Triple(computed, applied, SyncData.addRepositories(computed.reposToAdd))
                }

                historyAdded = plan.historyAdded
                historyUpdated = plan.historyUpdated
                historyDeleted = outcome.historyDeleted
                bookmarksAdded = plan.bookmarksAdded
                bookmarksUpdated = plan.bookmarksUpdated
                bookmarksDeleted = outcome.bookmarksDeleted
                watchedAdded = plan.watchedAdded
                watchedDeleted = outcome.watchedDeleted
                progressUpdated = outcome.progressWritten

                errors += outcome.errors
                errors += remote.warnings.take(5)

                reposAdded = reposAddedAndErrors.first
                errors += reposAddedAndErrors.second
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
                val outcome = SyncData.apply(plan)

                val repoResult = SyncData.addRepositories(plan.reposToAdd)

                commitMerge(ledger, plan)

                val errors = buildList {
                    addAll(outcome.errors)
                    addAll(repoResult.second)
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
