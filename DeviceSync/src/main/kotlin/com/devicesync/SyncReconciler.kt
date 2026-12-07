package com.devicesync

import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.runBlocking

/**
 * Reconciles plugin settings, string collections and typed collections against
 * the sync ledger before a snapshot is compared or committed.
 */
object SyncReconciler {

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
}
