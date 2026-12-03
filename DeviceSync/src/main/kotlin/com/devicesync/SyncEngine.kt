package com.devicesync

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.CloudStreamApp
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
        now: Long = SyncClock.nowUtcMs(),
        currentHistoryIds: Set<Int>? = null,
        currentBookmarkIds: Set<Int>? = null,
        currentWatchedIds: Set<Int>? = null,
        currentHistoryTimes: Map<Int, Long>? = null,
        currentBookmarkTimes: Map<Int, Long>? = null,
        currentPluginSettings: List<PluginSettingRecord>? = null,
    ) {
        val rawHistMap = if (currentHistoryTimes == null && currentHistoryIds == null) SyncData.historyTimestampMap() else null
        val prevRawHist = ledger.rawHistoryTimes()
        val prevCalHist = ledger.historyTimes()
        val histTimes = currentHistoryTimes ?: rawHistMap?.mapValues { (id, rawTs) ->
            SyncClock.translateWallTimestamp(rawTs, prevRawHist[id] ?: 0L, prevCalHist[id] ?: 0L)
        }
        val resolvedHistIds = currentHistoryIds ?: histTimes?.keys ?: SyncData.historyIdsOrNull()

        val rawBmkMap = if (currentBookmarkTimes == null && currentBookmarkIds == null) SyncData.bookmarkTimestampMap() else null
        val prevRawBmk = ledger.rawBookmarkTimes()
        val prevCalBmk = ledger.bookmarkTimes()
        val bmkTimes = currentBookmarkTimes ?: rawBmkMap?.mapValues { (id, rawTs) ->
            SyncClock.translateWallTimestamp(rawTs, prevRawBmk[id] ?: 0L, prevCalBmk[id] ?: 0L)
        }
        val resolvedBmkIds = currentBookmarkIds ?: bmkTimes?.keys ?: SyncData.bookmarkIdsOrNull()

        // If a previous SyncData.apply crashed before commitMerge completed, re-sync the live disk
        // baseline cleanly without inventing false local-deletion tombstones.
        if (currentHistoryIds == null && currentBookmarkIds == null && ledger.wasApplyInterrupted()) {
            if (histTimes != null && bmkTimes != null) {
                ledger.commitWithTimes(histTimes, bmkTimes, rawHistMap ?: histTimes, rawBmkMap ?: bmkTimes)
            }
            ledger.clearApplyInProgress()
        }

        reconcileCollection(
            now = now,
            currentIds = resolvedHistIds,
            currentTimes = histTimes,
            knownIds = ledger.knownHistory(),
            previousTimes = prevCalHist,
            existingTombstones = ledger.historyTombstones(),
            addTombstones = ledger::storeHistoryTombstones,
            removeTombstones = ledger::removeHistoryTombstones,
        )

        reconcileCollection(
            now = now,
            currentIds = resolvedBmkIds,
            currentTimes = bmkTimes,
            knownIds = ledger.knownBookmarks(),
            previousTimes = prevCalBmk,
            existingTombstones = ledger.bookmarkTombstones(),
            addTombstones = ledger::storeBookmarkTombstones,
            removeTombstones = ledger::removeBookmarkTombstones,
        )

        val watchedIds = currentWatchedIds ?: SyncData.watchedEpisodeIdsOrNull()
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

        // Wait until CloudStream finishes loading plugins at boot — otherwise an early sync
        // sees an empty folder, panics, and tombstones every single extension the user owns. Ask me how I know.
        val pluginTimesOnDisk = PluginRepoStore.installedPluginMapOrNull()
        val protectedBrokenKeys = if (pluginTimesOnDisk != null && currentHistoryIds == null) {
            runCatching {
                PluginManager.getPluginsOnline().map { MergePlanner.canonicalPluginKey(it.internalName) }.toSet()
            }.getOrDefault(emptySet())
        } else {
            emptySet()
        }
        val prevPluginTimes = ledger.pluginTimes()
        val effectivePluginTimes = if (pluginTimesOnDisk != null && protectedBrokenKeys.isNotEmpty()) {
            val out = pluginTimesOnDisk.toMutableMap()
            prevPluginTimes.forEach { (k, ts) ->
                val ck = MergePlanner.canonicalPluginKey(k)
                if (ck in protectedBrokenKeys && out.keys.none { MergePlanner.canonicalPluginKey(it) == ck }) {
                    out[k] = ts
                }
            }
            out
        } else {
            pluginTimesOnDisk
        }
        reconcileStringCollection(
            now = now,
            baselineInitialized = ledger.hasPluginBaseline(),
            markBaseline = ledger::markPluginBaseline,
            currentTimes = effectivePluginTimes,
            previousTimes = prevPluginTimes,
            existingTombstones = ledger.pluginTombstones(),
            setTimes = ledger::setPluginTimes,
            addTombstones = ledger::storePluginTombstones,
            removeTombstones = ledger::removePluginTombstones,
            canonicalize = MergePlanner::canonicalPluginKey,
        )

        val prevRepos = ledger.repoTimes()
        val prevReposByCanon = prevRepos.entries.associate { MergePlanner.canonicalRepoUrl(it.key) to it.value }
        val hasRepoBaseline = ledger.hasRepoBaseline()
        val currentRepos = PluginRepoStore.userRepoUrlsOrNull()?.associateWith { url ->
            if (hasRepoBaseline) (prevReposByCanon[MergePlanner.canonicalRepoUrl(url)] ?: now) else 1L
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
            canonicalize = MergePlanner::canonicalRepoUrl,
        )

        reconcilePluginSettings(ledger, now, currentPluginSettings)
    }

    internal fun reconcilePluginSettings(
        ledger: SyncLedger,
        now: Long,
        explicitSettings: List<PluginSettingRecord>? = null,
    ) {
        val liveSettings = explicitSettings ?: runCatching {
            CloudStreamApp.context?.let { ctx ->
                PluginSettingsStore.readSnapshot(
                    context = ctx,
                    activeAccountIndex = DataStoreHelper.selectedKeyIndex.coerceAtLeast(0),
                    recordedTimes = ledger.pluginSettingTimes(),
                    defaultTimestamp = now,
                )
            }
        }.getOrNull() ?: return

        val prevTimes = ledger.pluginSettingTimes()
        val prevHashes = ledger.pluginSettingHashes()
        val baselineInitialized = ledger.hasPluginSettingBaseline()
        val liveByKey = liveSettings.associateBy { it.key }
        val resolvedTimes = LinkedHashMap<String, Long>()
        val resolvedHashes = LinkedHashMap<String, String>()

        liveSettings.forEach { row ->
            val fp = PluginSettingsStore.fingerprint(row.valueType, row.value)
            val prevFp = prevHashes[row.key]
            val prevTime = prevTimes[row.key]
            val t = when {
                prevTime == null -> if (baselineInitialized) maxOf(row.updatedAt, now) else 1L
                prevFp != null && fp != prevFp -> maxOf(now, prevTime + 1L)
                else -> prevTime
            }
            resolvedTimes[row.key] = t
            resolvedHashes[row.key] = fp
        }

        if (baselineInitialized) {
            val missing = prevTimes.keys - liveByKey.keys
            if (missing.isNotEmpty()) {
                ledger.storePluginSettingTombstones(
                    missing.map { k -> KeyTombstone(k, maxOf(now, prevTimes[k] ?: 0L)) }
                )
            }
        }

        val superseded = ledger.pluginSettingTombstones().mapNotNull { tomb ->
            val liveTime = resolvedTimes[tomb.key] ?: return@mapNotNull null
            if (liveTime > tomb.time) tomb.key else null
        }
        if (superseded.isNotEmpty()) ledger.removePluginSettingTombstones(superseded)

        ledger.setPluginSettingTimes(resolvedTimes)
        ledger.setPluginSettingHashes(resolvedHashes)
        ledger.markPluginSettingBaseline()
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
        canonicalize: (String) -> String = { it },
    ) {
        if (currentTimes == null) return

        val currByCanon = linkedMapOf<String, Pair<String, Long>>()
        currentTimes.forEach { (key, time) ->
            val canon = canonicalize(key)
            if (canon.isNotBlank()) currByCanon.putIfAbsent(canon, key to time)
        }

        if (!baselineInitialized) {
            // Seed existing plugins/repos without stamping `now` onto old stuff so a delete from another device still wins.
            setTimes(currentTimes)
            markBaseline()
            if (existingTombstones.isNotEmpty()) {
                val superseded = existingTombstones.mapNotNull { tomb ->
                    val live = currByCanon[canonicalize(tomb.key)] ?: return@mapNotNull null
                    if (live.second > tomb.time) tomb.key else null
                }
                if (superseded.isNotEmpty()) removeTombstones(superseded)
            }
            return
        }

        val prevByCanon = linkedMapOf<String, Pair<String, Long>>()
        previousTimes.forEach { (key, time) ->
            val canon = canonicalize(key)
            if (canon.isNotBlank()) {
                val existing = prevByCanon[canon]
                if (existing == null || time > existing.second) prevByCanon[canon] = key to time
            }
        }

        val updated = linkedMapOf<String, Long>()
        val removedTombs = mutableListOf<KeyTombstone>()
        var changed = false

        currByCanon.forEach { (canon, entry) ->
            val (liveKey, liveTime) = entry
            val prev = prevByCanon[canon]
            if (prev == null) {
                // Stamp at least `now` so reinstalling something beats its old delete tombstone.
                updated[liveKey] = maxOf(now, liveTime)
                changed = true
            } else {
                updated[liveKey] = prev.second
                if (liveKey != prev.first) changed = true
            }
        }

        prevByCanon.forEach { (canon, prev) ->
            if (canon !in currByCanon) {
                removedTombs += KeyTombstone(prev.first, maxOf(now, prev.second))
                changed = true
            }
        }
        if (removedTombs.isNotEmpty()) addTombstones(removedTombs)

        if (existingTombstones.isNotEmpty()) {
            val updatedByCanon = updated.entries.associate { canonicalize(it.key) to it.value }
            val superseded = existingTombstones.mapNotNull { tomb ->
                val liveTime = updatedByCanon[canonicalize(tomb.key)] ?: return@mapNotNull null
                if (liveTime > tomb.time) tomb.key else null
            }
            if (superseded.isNotEmpty()) removeTombstones(superseded)
        }

        if (changed) setTimes(updated)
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
    fun commitMerge(
        ledger: SyncLedger,
        plan: MergePlan,
        resolvedRepoUrls: Map<String, String> = emptyMap(),
    ) {
        ledger.storeHistoryTombstones(plan.historyTombstonesToStore)
        ledger.storeBookmarkTombstones(plan.bookmarkTombstonesToStore)
        ledger.recordWatched(plan.watchedWrites)
        ledger.forgetWatched(plan.watchedDeletes)
        ledger.storeWatchedTombstones(plan.watchedTombstonesToStore)
        ledger.storePluginTombstones(plan.pluginTombstonesToStore)
        ledger.storeRepoTombstones(plan.repoTombstonesToStore)
        ledger.storePluginSettingTombstones(plan.pluginSettingTombstonesToStore)

        // Forget remote-ordered deletes BEFORE re-checking disk so peer tombstones keep
        // their original timestamps while anything the user deleted mid-sync gets a fresh tombstone.
        if (plan.historyWrites.isNotEmpty() || plan.bookmarkWrites.isNotEmpty() ||
            plan.historyDeletes.isNotEmpty() || plan.bookmarkDeletes.isNotEmpty()
        ) {
            val histDeletes = plan.historyDeletes.toSet()
            val bmkDeletes = plan.bookmarkDeletes.toSet()
            val histTimes = ledger.historyTimes().toMutableMap()
            val rawHistTimes = ledger.rawHistoryTimes().toMutableMap()
            val bmkTimes = ledger.bookmarkTimes().toMutableMap()
            val rawBmkTimes = ledger.rawBookmarkTimes().toMutableMap()
            histDeletes.forEach { histTimes.remove(it); rawHistTimes.remove(it) }
            bmkDeletes.forEach { bmkTimes.remove(it); rawBmkTimes.remove(it) }
            plan.historyWrites.forEach { row ->
                histTimes[row.parentId] = row.updateTime
                rawHistTimes[row.parentId] = row.updateTime
            }
            plan.bookmarkWrites.forEach { row ->
                bmkTimes[row.id] = row.bookmarkedTime
                rawBmkTimes[row.id] = row.bookmarkedTime
            }
            val nextKnownHist = (ledger.knownHistory() - histDeletes) + plan.historyWrites.map { it.parentId }
            val nextKnownBmk = (ledger.knownBookmarks() - bmkDeletes) + plan.bookmarkWrites.map { it.id }
            ledger.commitWithTimes(
                nextKnownHist.associateWith { histTimes[it] ?: 0L },
                nextKnownBmk.associateWith { bmkTimes[it] ?: 0L },
                nextKnownHist.associateWith { rawHistTimes[it] ?: 0L },
                nextKnownBmk.associateWith { rawBmkTimes[it] ?: 0L },
            )
        }
        ledger.clearApplyInProgress()
        if (plan.pluginsToDelete.isNotEmpty()) {
            val deletedCanons = plan.pluginsToDelete.mapTo(mutableSetOf(), MergePlanner::canonicalPluginKey)
            ledger.setPluginTimes(ledger.pluginTimes().filterKeys { MergePlanner.canonicalPluginKey(it) !in deletedCanons })
        }
        if (plan.reposToDelete.isNotEmpty()) {
            val deletedCanons = plan.reposToDelete.mapTo(mutableSetOf(), MergePlanner::canonicalRepoUrl)
            ledger.setRepoTimes(ledger.repoTimes().filterKeys { MergePlanner.canonicalRepoUrl(it) !in deletedCanons })
        }
        if (plan.pluginSettingsToDelete.isNotEmpty()) {
            val deletedSettings = plan.pluginSettingsToDelete.toSet()
            ledger.setPluginSettingTimes(ledger.pluginSettingTimes().filterKeys { it !in deletedSettings })
            ledger.setPluginSettingHashes(ledger.pluginSettingHashes().filterKeys { it !in deletedSettings })
        }

        val preInstallPluginKeys = ledger.pluginTimes().keys.mapTo(mutableSetOf(), MergePlanner::canonicalPluginKey)
        val preInstallRepoCanons = ledger.repoTimes().keys.mapTo(mutableSetOf(), MergePlanner::canonicalRepoUrl)
        val preInstallSettingKeys = ledger.pluginSettingTimes().keys
        prepareLocal(ledger)

        // Store incoming timestamps before snapshot so cloud installs keep their origin time instead of local clock noise.
        if (plan.pluginsToInstall.isNotEmpty()) {
            val updated = ledger.pluginTimes().toMutableMap()
            plan.pluginsToInstall.forEach { plugin ->
                if (plugin.updatedAt > 0L) {
                    val cKey = MergePlanner.canonicalPluginKey(plugin.internalName)
                    val prev = if (cKey in preInstallPluginKeys) (updated[plugin.internalName] ?: 0L) else 0L
                    updated[plugin.internalName] = maxOf(prev, plugin.updatedAt)
                }
            }
            ledger.setPluginTimes(updated)
        }
        if (plan.repoWriteTimes.isNotEmpty()) {
            val updated = ledger.repoTimes().toMutableMap()
            plan.repoWriteTimes.forEach { (url, time) ->
                if (time > 0L) {
                    val savedKey = resolvedRepoUrls[url] ?: url
                    val canon = MergePlanner.canonicalRepoUrl(savedKey)
                    val prev = if (canon in preInstallRepoCanons) (updated[savedKey] ?: 0L) else 0L
                    updated[savedKey] = maxOf(prev, time)
                }
            }
            ledger.setRepoTimes(updated)
        }
        if (plan.pluginSettingsToWrite.isNotEmpty()) {
            val updatedTimes = ledger.pluginSettingTimes().toMutableMap()
            val updatedHashes = ledger.pluginSettingHashes().toMutableMap()
            plan.pluginSettingsToWrite.forEach { s ->
                val prev = if (s.key in preInstallSettingKeys) (updatedTimes[s.key] ?: 0L) else 0L
                if (s.updatedAt > 0L) updatedTimes[s.key] = maxOf(prev, s.updatedAt)
                updatedHashes[s.key] = PluginSettingsStore.fingerprint(s.valueType, s.value)
            }
            ledger.setPluginSettingTimes(updatedTimes)
            ledger.setPluginSettingHashes(updatedHashes)
            ledger.removePluginSettingTombstones(plan.pluginSettingsToWrite.map { it.key })
        }

        commitLocalSnapshot(ledger, checkDeletesFirst = false)
    }

    /** Saves current live history/bookmark/plugin/repo state and sweeps obsolete/expired tombstones. */
    fun commitLocalSnapshot(
        ledger: SyncLedger,
        checkDeletesFirst: Boolean = true,
        currentPluginSettings: List<PluginSettingRecord>? = null,
    ) {
        val now = SyncClock.nowUtcMs()
        if (checkDeletesFirst) prepareLocal(ledger, now)
        val rawHistTimes = SyncData.historyTimestampMap()
        val rawBmkTimes = SyncData.bookmarkTimestampMap()
        val prevRawHist = ledger.rawHistoryTimes()
        val prevCalHist = ledger.historyTimes()
        val prevRawBmk = ledger.rawBookmarkTimes()
        val prevCalBmk = ledger.bookmarkTimes()

        val histMap = rawHistTimes?.mapValues { (id, rawTs) ->
            SyncClock.translateWallTimestamp(rawTs, prevRawHist[id] ?: 0L, prevCalHist[id] ?: 0L)
        } ?: (SyncData.historyIdsOrNull() ?: ledger.knownHistory())
            .associateWith { prevCalHist[it] ?: 0L }
        val bmkMap = rawBmkTimes?.mapValues { (id, rawTs) ->
            SyncClock.translateWallTimestamp(rawTs, prevRawBmk[id] ?: 0L, prevCalBmk[id] ?: 0L)
        } ?: (SyncData.bookmarkIdsOrNull() ?: ledger.knownBookmarks())
            .associateWith { prevCalBmk[it] ?: 0L }

        if (rawHistTimes != null) {
            val staleHist = ledger.historyTombstones().mapNotNull { t ->
                val live = histMap[t.id] ?: return@mapNotNull null
                if (live > t.time) t.id else null
            }
            if (staleHist.isNotEmpty()) ledger.removeHistoryTombstones(staleHist)
        }
        if (rawBmkTimes != null) {
            val staleBmk = ledger.bookmarkTombstones().mapNotNull { t ->
                val live = bmkMap[t.id] ?: return@mapNotNull null
                if (live > t.time) t.id else null
            }
            if (staleBmk.isNotEmpty()) ledger.removeBookmarkTombstones(staleBmk)
        }

        ledger.commitWithTimes(
            histMap,
            bmkMap,
            rawHistTimes ?: histMap,
            rawBmkTimes ?: bmkMap,
        )

        PluginRepoStore.installedPluginMapOrNull()?.let { diskPlugins ->
            val prev = ledger.pluginTimes()
            val hasBaseline = ledger.hasPluginBaseline()
            val floor = if (hasBaseline) now else 1L
            val resolved = diskPlugins.mapValues { (name, diskMtime) ->
                val calDiskMtime = SyncClock.translateWallTimestamp(diskMtime)
                prev[name] ?: if (calDiskMtime > 0L) maxOf(calDiskMtime, floor) else floor
            }
            val stalePluginTombs = ledger.pluginTombstones().mapNotNull { t ->
                val live = resolved[t.key] ?: return@mapNotNull null
                if (live > t.time) t.key else null
            }
            if (stalePluginTombs.isNotEmpty()) ledger.removePluginTombstones(stalePluginTombs)
            ledger.setPluginTimes(resolved)
            ledger.markPluginBaseline()
        }

        PluginRepoStore.userRepoUrlsOrNull()?.let { liveRepos ->
            val prevByCanon = ledger.repoTimes().entries.associate {
                MergePlanner.canonicalRepoUrl(it.key) to it.value
            }
            val hasBaseline = ledger.hasRepoBaseline()
            val resolved = liveRepos.associateWith { url ->
                prevByCanon[MergePlanner.canonicalRepoUrl(url)] ?: if (hasBaseline) now else 1L
            }
            val resolvedByCanon = resolved.entries.associate {
                MergePlanner.canonicalRepoUrl(it.key) to it.value
            }
            val staleRepoTombs = ledger.repoTombstones().mapNotNull { t ->
                val live = resolvedByCanon[MergePlanner.canonicalRepoUrl(t.key)] ?: return@mapNotNull null
                if (live > t.time) t.key else null
            }
            if (staleRepoTombs.isNotEmpty()) ledger.removeRepoTombstones(staleRepoTombs)
            ledger.setRepoTimes(resolved)
            ledger.markRepoBaseline()
        }

        reconcilePluginSettings(ledger, now, currentPluginSettings)
        ledger.pruneExpiredTombstones(now)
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
        val started = SyncClock.monotonicMs()
        val errors = mutableListOf<String>()

        fun fail(message: String): SyncResult = SyncResult(
            ok = false,
            message = message,
            durationMs = SyncClock.monotonicMs() - started,
            errors = errors.toList(),
        )

        if (!scope.any) return fail("Pick at least one thing to sync.")
        val prefs = GitHubAuth.prefs(activity)
        SyncClock.restoreFromPrefs(prefs)

        try {
            val local = synchronized(stateLock) {
                prepareLocal(ledger)
                SyncData.snapshot(scope, deviceName, ledger)
            }

            onProgress("Contacting the other device...", 0.05f)
            val authHeaders = mapOf("Authorization" to "Bearer $token")
            val manifestResult = SyncHttp.getResult(
                url = "http://$host:$port/sync/manifest",
                timeoutMs = 8_000,
                headers = authHeaders,
            )
            val manifestText = manifestResult.body
                ?: return fail(
                    manifestResult.reason()
                        ?: "Could not reach the other device. Keep its DeviceSync screen open and try again."
                )

            val manifest = SyncWire.decode(manifestText)
                ?: return fail("The other device sent an unexpected response.")
            if (manifest.hlcTime > 0L) SyncClock.receive(manifest.hlcTime, manifest.hlcLogical, prefs)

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
                        PluginRepoStore.preparePluginTarget(activity, remote.internalName, remote.repositoryUrl)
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
                    } catch (e: Exception) {
                        errors += "Could not install ${remote.internalName}: " +
                            (e.message ?: "unknown error")
                    }
                }

                val peerPlugins = manifest.plugins.associateBy { it.internalName }
                local.plugins.forEachIndexed { index, mine ->
                    val theirs = peerPlugins[mine.internalName]
                    if (theirs != null && theirs.version >= mine.version) return@forEachIndexed
                    val rTomb = remoteTombs[mine.internalName]
                    if (rTomb != null && rTomb.time >= mine.updatedAt) return@forEachIndexed

                    val file = PluginRepoStore.pluginFileFor(mine.internalName) ?: return@forEachIndexed
                    onProgress("Sending ${mine.internalName}...", 0.5f + 0.1f * index / total)
                    try {
                        val url = "http://$host:$port/sync/plugin" +
                            "?name=${encode(mine.internalName)}" +
                            "&sha=${encode(mine.sha256)}" +
                            "&repo=${encode(mine.repositoryUrl)}"
                        val push = SyncHttp.postBytesResult(url, file.readBytes(), 120_000, authHeaders)
                        if (push.ok) sent++
                        else errors += "Could not send ${mine.internalName}: ${push.reason() ?: "rejected"}"
                    } catch (e: Exception) {
                        errors += "Could not send ${mine.internalName}: " +
                            (e.message ?: "unknown error")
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
                val outgoing = stampLocalHlc(local, prefs)
                val result = SyncHttp.postResult(
                    "http://$host:$port/sync/apply?${scope.asQuery()}",
                    SyncWire.encode(outgoing),
                    60_000,
                    authHeaders,
                )

                val response = result.body
                    ?: return fail(result.reason() ?: "The other device did not accept the data.")

                val remote = SyncWire.decode(response)
                    ?: return fail("The other device sent unexpected data.")

                onProgress("Applying changes...", 0.8f)
                val computed: MergePlan
                val applied: SyncData.ApplyOutcome
                val extOutcome: PluginRepoStore.ExtensionApplyOutcome
                synchronized(stateLock) {
                    if (remote.hlcTime > 0L) SyncClock.receive(remote.hlcTime, remote.hlcLogical, prefs)
                    computed = MergePlanner.plan(
                        local = local,
                        remote = remote.filtered(scope),
                        maxAllowedTimeMs = SyncClock.maxAllowedFutureMsOrNull(),
                    )
                    ledger.markApplyInProgress()
                    applied = AutoSync.suppressChanges { SyncData.apply(computed) }
                    extOutcome = PluginRepoStore.applyRepoAndPluginChanges(
                        context = activity,
                        plan = computed,
                        enabled = scope.plugins,
                        settingsEnabled = scope.pluginSettings,
                    )
                    // Commit only AFTER disk adds/deletes settle so snapshot doesn't capture stale state.
                    commitMerge(ledger, computed, extOutcome.resolvedUrls)
                }

                val repairedPlugins = if (scope.plugins) {
                    val (repairedCount, repairErrors) = AutoSync.suppressChanges {
                        PluginRepoStore.repairBrokenAndDuplicatePlugins(activity, activity, manifest.plugins, repairUnloaded = false)
                    }
                    errors += repairErrors
                    repairedCount
                } else {
                    0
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
                errors += extOutcome.errors
                errors += remote.warnings.take(5)

                reposAdded = extOutcome.reposAdded
                reposDeleted = extOutcome.reposDeleted
                pluginsDeleted = extOutcome.pluginsDeleted

                return SyncResult(
                    ok = true,
                    durationMs = SyncClock.monotonicMs() - started,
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
                    settingsUpdated = extOutcome.settingsUpdated,
                    settingsDeleted = extOutcome.settingsDeleted,
                    pluginsRepaired = repairedPlugins,
                )
            } else {
                synchronized(stateLock) { commitLocalSnapshot(ledger) }
            }

            onProgress("Finishing...", 0.97f)

            return SyncResult(
                ok = true,
                durationMs = SyncClock.monotonicMs() - started,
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
        } catch (e: Exception) {
            return fail("Sync stopped: ${e.message ?: e.javaClass.simpleName}")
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
        val started = SyncClock.monotonicMs()

        val incoming = SyncWire.decode(body)
            ?: return SyncResult(ok = false, message = "Malformed payload.") to ""

        accountMismatch(incoming)?.let {
            return SyncResult(ok = false, message = it) to ""
        }

        val prefs = GitHubAuth.prefs(context)
        SyncClock.restoreFromPrefs(prefs)

        return try {
            synchronized(stateLock) {
                prepareLocal(ledger)
                onProgress("Reading this device's data...", 0.2f)
                val local = SyncData.snapshot(scope, deviceName, ledger)

                onProgress("Merging history and bookmarks...", 0.55f)
                if (incoming.hlcTime > 0L) SyncClock.receive(incoming.hlcTime, incoming.hlcLogical, prefs)
                val plan = MergePlanner.plan(
                    local = local,
                    remote = incoming.filtered(scope),
                    maxAllowedTimeMs = SyncClock.maxAllowedFutureMsOrNull(),
                )
                ledger.markApplyInProgress()
                val outcome = AutoSync.suppressChanges { SyncData.apply(plan) }
                val extOutcome = PluginRepoStore.applyRepoAndPluginChanges(
                    context = context,
                    plan = plan,
                    enabled = scope.plugins,
                    settingsEnabled = scope.pluginSettings,
                )

                commitMerge(ledger, plan, extOutcome.resolvedUrls)

                val errors = outcome.errors + extOutcome.errors + incoming.warnings.take(5)

                val result = SyncResult(
                    ok = true,
                    durationMs = SyncClock.monotonicMs() - started,
                    historyAdded = plan.historyAdded,
                    historyUpdated = plan.historyUpdated,
                    historyDeleted = outcome.historyDeleted,
                    bookmarksAdded = plan.bookmarksAdded,
                    bookmarksUpdated = plan.bookmarksUpdated,
                    bookmarksDeleted = outcome.bookmarksDeleted,
                    reposAdded = extOutcome.reposAdded,
                    peerDevice = incoming.device,
                    peerWasNew = incoming.isNewDevice,
                    errors = errors,
                    watchedAdded = plan.watchedAdded,
                    watchedDeleted = outcome.watchedDeleted,
                    progressUpdated = outcome.progressWritten,
                    pluginsDeleted = extOutcome.pluginsDeleted,
                    reposDeleted = extOutcome.reposDeleted,
                    settingsUpdated = extOutcome.settingsUpdated,
                    settingsDeleted = extOutcome.settingsDeleted,
                )

                onProgress("Sending this device's data back...", 0.9f)
                result to SyncWire.encode(stampLocalHlc(local, prefs))
            }
        } catch (e: Exception) {
            return SyncResult(
                ok = false,
                message = "Could not apply the data: ${e.message ?: e.javaClass.simpleName}",
                durationMs = SyncClock.monotonicMs() - started,
            ) to ""
        }
    }

    internal fun stampLocalHlc(payload: SyncPayload, prefs: SharedPreferences? = null): SyncPayload {
        val hlc = SyncClock.tick(prefs)
        return payload.copy(hlcTime = hlc.physicalMs, hlcLogical = hlc.logical)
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
