package com.devicesync

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.utils.DataStoreHelper
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.UUID

/**
 * Coordinates GitHub cloud sync across profiles and devices while delegating
 * auth ([GitHubAuth]) and repository storage ([GitHubRepoStore]) to dedicated helpers.
 */
object GitHubSync {

    private val syncLock get() = SyncEngine.stateLock

    data class ProfileSyncInfo(
        val accountIndex: Int,
        val name: String,
        val lastSyncAt: Long,
        val hasError: Boolean,
    )

    data class DeviceFlowSession(
        val deviceCode: String,
        val userCode: String,
        val verificationUri: String,
        val expiresInSeconds: Int,
        val intervalSeconds: Int,
        val verificationUriComplete: String? = null,
    )

    sealed class AuthPollResult {
        data class Authorized(val username: String, val token: String) : AuthPollResult()
        data object Pending : AuthPollResult()
        data class SlowDown(val intervalSeconds: Int) : AuthPollResult()
        data class Failed(val reason: String) : AuthPollResult()
    }

    data class AccountState(
        val signedIn: Boolean,
        val username: String?,
        val repoFullName: String?,
        val autoSync: Boolean,
        val lastSyncAt: Long,
        val autoSyncPlugins: Boolean = true,
        val lastSyncError: String? = null,
        val commitSquashEvery: Int = GitHubAuth.DEFAULT_SQUASH_EVERY,
        val pushesSinceSquash: Int = 0,
    )

    data class RemoteSnapshot(
        val payload: SyncPayload?,
        val sha: String?,
        val etag: String?,
        val rawWire: String?,
        val notModified: Boolean = false,
        val corrupted: Boolean = false,
    )

    enum class SyncDirection {
        BOTH,
        PULL_ONLY,
        PUSH_ONLY,
    }

    fun accountState(context: Context): AccountState {
        val prefs = GitHubAuth.prefs(context)
        val token = prefs.getString(GitHubAuth.KEY_TOKEN, null)?.takeIf { it.isNotBlank() }
        val accountIdx = DataStoreHelper.selectedKeyIndex
        return AccountState(
            signedIn = token != null,
            username = prefs.getString(GitHubAuth.KEY_USER, null),
            repoFullName = prefs.getString(GitHubAuth.KEY_REPO, null),
            autoSync = prefs.getBoolean(GitHubAuth.KEY_AUTO_SYNC, true),
            lastSyncAt = prefs.getLong("last_sync_at_$accountIdx", 0L),
            autoSyncPlugins = prefs.getBoolean(GitHubAuth.KEY_AUTO_SYNC_PLUGINS, true),
            lastSyncError = prefs.getString("last_sync_error_$accountIdx", null),
            commitSquashEvery = prefs.getInt(GitHubAuth.KEY_SQUASH_EVERY, GitHubAuth.DEFAULT_SQUASH_EVERY),
            pushesSinceSquash = prefs.getInt(GitHubAuth.KEY_PUSH_COUNT, 0),
        )
    }

    fun setAutoSync(context: Context, enabled: Boolean) {
        GitHubAuth.prefs(context).edit().putBoolean(GitHubAuth.KEY_AUTO_SYNC, enabled).apply()
    }

    fun setAutoSyncPlugins(context: Context, enabled: Boolean) {
        GitHubAuth.prefs(context).edit().putBoolean(GitHubAuth.KEY_AUTO_SYNC_PLUGINS, enabled).apply()
    }

    fun setCommitSquashEvery(context: Context, every: Int) {
        val normalized = if (every <= 0) 0 else every
        GitHubAuth.prefs(context).edit().putInt(GitHubAuth.KEY_SQUASH_EVERY, normalized).apply()
    }

    fun isSignedIn(context: Context): Boolean =
        !GitHubAuth.prefs(context).getString(GitHubAuth.KEY_TOKEN, null).isNullOrBlank()

    fun isAutoSyncEnabled(context: Context): Boolean =
        isSignedIn(context) && GitHubAuth.prefs(context).getBoolean(GitHubAuth.KEY_AUTO_SYNC, true)

    fun isAutoSyncPluginsEnabled(context: Context): Boolean =
        isAutoSyncEnabled(context) && GitHubAuth.prefs(context).getBoolean(GitHubAuth.KEY_AUTO_SYNC_PLUGINS, true)

    /**
     * Permanent per-device hardware hash (`h-...`) stored outside signed-out prefs so Sign-Out,
     * cache clears, and app reinstalls deduplicate cleanly without leaving ghost entries.
     */
    fun deviceId(context: Context): String {
        val idStore = GitHubAuth.identityPrefs(context)
        val existing = idStore.getString(GitHubAuth.KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }
        if (existing != null && existing.startsWith(DeviceRecord.HW_ID_PREFIX)) return existing

        val legacyStore = GitHubAuth.prefs(context)
        val oldId = existing ?: legacyStore.getString(GitHubAuth.KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }

        val hardwareSeed = hardwareFingerprint(context)
        val resolved = if (hardwareSeed != null) {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("devicesync-hw-v2:$hardwareSeed".toByteArray(Charsets.UTF_8))
            DeviceRecord.HW_ID_PREFIX + digest.take(5).joinToString("") { "%02x".format(it) }
        } else {
            DeviceRecord.HW_ID_PREFIX + (
                oldId?.removePrefix(DeviceRecord.HW_ID_PREFIX)
                    ?: UUID.randomUUID().toString().replace("-", "")
                ).take(10)
        }

        val edit = idStore.edit().putString(GitHubAuth.KEY_DEVICE_ID, resolved)
        if (oldId != null && oldId != resolved) {
            edit.putString(GitHubAuth.KEY_LEGACY_DEVICE_ID, oldId)
        }
        edit.apply()
        if (legacyStore.contains(GitHubAuth.KEY_DEVICE_ID)) {
            legacyStore.edit().remove(GitHubAuth.KEY_DEVICE_ID).apply()
        }
        return resolved
    }

    private fun hardwareFingerprint(context: Context): String? {
        val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?.trim()
            ?.takeIf { it.isNotBlank() && !it.equals("9774d56d682e549c", ignoreCase = true) }
        if (androidId != null) return "aid:$androidId"

        val mac = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()
                .orEmpty()
                .filter { !it.isLoopback }
                .mapNotNull { iface ->
                    val bytes = iface.hardwareAddress ?: return@mapNotNull null
                    val hex = bytes.joinToString(":") { "%02x".format(it) }
                    hex.takeIf { hex.isNotBlank() && hex != "02:00:00:00:00:00" && hex != "00:00:00:00:00:00" }
                }
                .minOrNull()
        }.getOrNull()
        return mac?.let { "mac:$it" }
    }

    fun customDeviceName(context: Context): String =
        GitHubAuth.identityPrefs(context).getString(GitHubAuth.KEY_CUSTOM_DEVICE_NAME, null)?.trim().orEmpty()

    fun setCustomDeviceName(context: Context, name: String) {
        val cleaned = name.trim().take(28)
        val edit = GitHubAuth.identityPrefs(context).edit()
        if (cleaned.isBlank()) edit.remove(GitHubAuth.KEY_CUSTOM_DEVICE_NAME)
        else edit.putString(GitHubAuth.KEY_CUSTOM_DEVICE_NAME, cleaned)
        edit.apply()
        SyncSession.customDeviceName = cleaned.ifBlank { null }
    }

    fun deviceName(context: Context): String {
        val custom = customDeviceName(context)
        SyncSession.customDeviceName = custom.ifBlank { null }
        return custom.ifBlank { SyncSession.modelName }
    }

    private fun legacyDeviceIds(context: Context): Set<String> =
        GitHubAuth.identityPrefs(context).getString(GitHubAuth.KEY_LEGACY_DEVICE_ID, null)
            ?.takeIf { it.isNotBlank() }
            ?.let { setOf(it) }
            ?: emptySet()

    fun currentUsername(context: Context): String? =
        GitHubAuth.prefs(context).getString(GitHubAuth.KEY_USER, null)?.takeIf { it.isNotBlank() }

    fun rateLimitedUntilMs(context: Context): Long =
        GitHubAuth.prefs(context).getLong(GitHubAuth.KEY_RATE_LIMIT_UNTIL, 0L)

    fun localProfiles(context: Context): List<ProfileSyncInfo> {
        val store = GitHubAuth.prefs(context)
        val accounts = DataStoreHelper.getAccounts(context)
        if (accounts.isEmpty()) {
            val idx = DataStoreHelper.selectedKeyIndex.coerceAtLeast(0)
            return listOf(
                ProfileSyncInfo(
                    accountIndex = idx,
                    name = SyncData.currentAccountName(),
                    lastSyncAt = store.getLong("last_sync_at_$idx", 0L),
                    hasError = !store.getString("last_sync_error_$idx", null).isNullOrBlank(),
                )
            )
        }
        return accounts.map { acc ->
            val idx = acc.keyIndex
            ProfileSyncInfo(
                accountIndex = idx,
                name = acc.name.ifBlank { "Profile ${idx + 1}" },
                lastSyncAt = store.getLong("last_sync_at_$idx", 0L),
                hasError = !store.getString("last_sync_error_$idx", null).isNullOrBlank(),
            )
        }
    }

    /** Switches the active CloudStream profile cleanly without external toast popups. */
    fun switchProfile(context: Context, targetIndex: Int): Boolean {
        val target = DataStoreHelper.getAccounts(context).firstOrNull { it.keyIndex == targetIndex } ?: return false
        AutoSync.suppressChanges {
            DataStoreHelper.setAccount(target, false)
        }
        return true
    }

    /**
     * Syncs all local CloudStream profiles in one foreground pass under [syncLock]
     * and restores the originally active profile afterward.
     */
    fun syncAllProfiles(
        context: Context,
        activity: Activity?,
        scope: SyncScope,
        onProgress: (String, Float) -> Unit = { _, _ -> },
    ): SyncResult = synchronized(syncLock) {
        val started = SyncClock.monotonicMs()
        val profiles = localProfiles(context)
        if (profiles.size <= 1) {
            return syncNow(
                context = context,
                activity = activity,
                scope = scope,
                isBackground = false,
                direction = SyncDirection.BOTH,
                onProgress = onProgress,
            )
        }

        val originalIdx = DataStoreHelper.selectedKeyIndex
        var totalHistAdd = 0
        var totalHistUpd = 0
        var totalHistDel = 0
        var totalBmkAdd = 0
        var totalBmkUpd = 0
        var totalBmkDel = 0
        var totalPlug = 0
        var totalPlugDel = 0
        var totalRepo = 0
        var totalRepoDel = 0
        var totalWatchAdd = 0
        var totalWatchDel = 0
        var totalProg = 0
        var totalSetUpd = 0
        var totalSetDel = 0
        var totalPlugRep = 0
        val errors = mutableListOf<String>()

        AutoSync.suppressChanges {
            try {
                profiles.forEachIndexed { i, prof ->
                    onProgress("Syncing ${prof.name} (${i + 1}/${profiles.size})...", i.toFloat() / profiles.size.coerceAtLeast(1))
                    DataStoreHelper.selectedKeyIndex = prof.accountIndex
                    val res = syncNow(
                        context = context,
                        activity = activity,
                        scope = scope,
                        isBackground = false,
                        direction = SyncDirection.BOTH,
                        suppressUiRefresh = true,
                        onProgress = { msg, sub ->
                            val frac = (i + sub) / profiles.size.coerceAtLeast(1)
                            onProgress("${prof.name}: $msg", frac)
                        },
                    )
                    if (res.resetDetected) {
                        return@synchronized res.copy(
                            durationMs = SyncClock.monotonicMs() - started,
                            resetDetected = true,
                        )
                    }
                    totalHistAdd += res.historyAdded
                    totalHistUpd += res.historyUpdated
                    totalHistDel += res.historyDeleted
                    totalBmkAdd += res.bookmarksAdded
                    totalBmkUpd += res.bookmarksUpdated
                    totalBmkDel += res.bookmarksDeleted
                    totalPlug += res.pluginsInstalled
                    totalPlugDel += res.pluginsDeleted
                    totalRepo += res.reposAdded
                    totalRepoDel += res.reposDeleted
                    totalWatchAdd += res.watchedAdded
                    totalWatchDel += res.watchedDeleted
                    totalProg += res.progressUpdated
                    totalSetUpd += res.settingsUpdated
                    totalSetDel += res.settingsDeleted
                    totalPlugRep += res.pluginsRepaired
                    if (!res.ok && !res.message.isNullOrBlank()) {
                        errors += "${prof.name}: ${res.message}"
                    }
                    res.errors.forEach { errors += "${prof.name}: $it" }
                }
            } finally {
                DataStoreHelper.selectedKeyIndex = originalIdx
            }
        }

        val listsChanged = (totalHistAdd + totalHistUpd + totalHistDel +
            totalBmkAdd + totalBmkUpd + totalBmkDel +
            totalWatchAdd + totalWatchDel + totalProg) > 0
        val pluginsChanged = (totalPlug + totalPlugDel + totalPlugRep) > 0
        val reposChanged = (totalRepo + totalRepoDel) > 0
        if (pluginsChanged || reposChanged || listsChanged) {
            val refreshUi = {
                AutoSync.suppressChanges {
                    SyncData.refreshApp(
                        refreshPlugins = pluginsChanged,
                        refreshRepos = reposChanged,
                        refreshBookmarksAndLibrary = listsChanged,
                    )
                }
            }
            activity?.runOnUiThread(refreshUi) ?: refreshUi()
        }

        val okCount = profiles.size - errors.size.coerceAtMost(profiles.size)
        return SyncResult(
            ok = errors.isEmpty() || okCount > 0,
            message = "Synced ${profiles.size} profiles (${profiles.joinToString(", ") { it.name }}).",
            durationMs = SyncClock.monotonicMs() - started,
            historyAdded = totalHistAdd,
            historyUpdated = totalHistUpd,
            historyDeleted = totalHistDel,
            bookmarksAdded = totalBmkAdd,
            bookmarksUpdated = totalBmkUpd,
            bookmarksDeleted = totalBmkDel,
            pluginsInstalled = totalPlug,
            pluginsDeleted = totalPlugDel,
            reposAdded = totalRepo,
            reposDeleted = totalRepoDel,
            errors = errors,
            watchedAdded = totalWatchAdd,
            watchedDeleted = totalWatchDel,
            progressUpdated = totalProg,
            settingsUpdated = totalSetUpd,
            settingsDeleted = totalSetDel,
            pluginsRepaired = totalPlugRep,
        )
    }

    fun fetchPreview(context: Context): Result<SyncPreview?> {
        val prefs = GitHubAuth.prefs(context)
        val token = prefs.getString(GitHubAuth.KEY_TOKEN, null)
            ?: return Result.failure(IllegalStateException("Not signed in to GitHub."))
        val user = prefs.getString(GitHubAuth.KEY_USER, null)
            ?: return Result.failure(IllegalStateException("Missing GitHub username."))
        val repo = GitHubRepoStore.ensurePrivateRepo(context, token, user).getOrElse { return Result.failure(it) }
        val accountIdx = DataStoreHelper.selectedKeyIndex
        val remote = GitHubRepoStore.fetchDeviceStore(
            context = context,
            token = token,
            repoFullName = repo,
            accountIndex = accountIdx,
            selfDeviceId = deviceId(context),
            useEtag = false,
        ).getOrElse { return Result.failure(it) }
        if (remote.corrupted && remote.mergedPayload == null) {
            return Result.failure(IllegalStateException("Cloud backup is corrupted. Tap Auto-fix & Sync to repair."))
        }
        val local = synchronized(syncLock) {
            val ledger = SyncLedger(context)
            SyncEngine.prepareLocal(ledger)
            SyncData.manifest(deviceName(context), ledger)
        }
        return Result.success(remote.mergedPayload?.let { SyncPreview.from(local, it) })
    }

    fun cleanCommitHistoryNow(context: Context): Result<String> = synchronized(syncLock) {
        val prefs = GitHubAuth.prefs(context)
        val token = prefs.getString(GitHubAuth.KEY_TOKEN, null)
            ?: return@synchronized Result.failure(IllegalStateException("Not signed in to GitHub."))
        val user = prefs.getString(GitHubAuth.KEY_USER, null)
            ?: return@synchronized Result.failure(IllegalStateException("Missing GitHub username."))
        val repo = GitHubRepoStore.ensurePrivateRepo(context, token, user, allowCached = true)
            .getOrElse { return@synchronized Result.failure(it) }
        val accountIdx = DataStoreHelper.selectedKeyIndex
        val store = GitHubRepoStore.fetchDeviceStore(
            context = context,
            token = token,
            repoFullName = repo,
            accountIndex = accountIdx,
            selfDeviceId = deviceId(context),
            useEtag = false,
        ).getOrNull()
        val res = if (store != null && store.mergedPayload != null &&
            (store.deltaFiles.isNotEmpty() || store.legacyFileExists || store.basePayload == null)
        ) {
            GitHubRepoStore.foldProfileStore(
                context = context,
                token = token,
                repoFullName = repo,
                accountIndex = accountIdx,
                foldedBaseWire = SyncWire.encode(store.mergedPayload),
                expectedDeltaFiles = store.deltaFiles,
                expectedBaseSha = store.baseSha,
                deleteLegacyProfile = store.legacyFileExists,
                squashCommitHistory = true,
            )
        } else {
            GitHubRepoStore.squashCommitHistory(context, token, repo)
        }.getOrElse { return@synchronized Result.failure(it) }
        return@synchronized when (res) {
            GitHubRepoStore.SquashResult.COMPACTED -> {
                prefs.edit().putInt(GitHubAuth.KEY_PUSH_COUNT, 0).apply()
                Result.success("Commit history compacted to 1 clean commit.")
            }
            GitHubRepoStore.SquashResult.ALREADY_SINGLE_COMMIT -> {
                prefs.edit().putInt(GitHubAuth.KEY_PUSH_COUNT, 0).apply()
                Result.success("Commit history is already clean (1 commit).")
            }
            GitHubRepoStore.SquashResult.SKIPPED_CONCURRENT_PUSH ->
                Result.failure(IllegalStateException("Another device pushed while compacting. Please try again."))
        }
    }

    fun resetCloudDatabase(context: Context): Result<String> = synchronized(syncLock) {
        val prefs = GitHubAuth.prefs(context)
        SyncClock.restoreFromPrefs(prefs)
        val token = prefs.getString(GitHubAuth.KEY_TOKEN, null)
            ?: return@synchronized Result.failure(IllegalStateException("Not signed in to GitHub."))
        val user = prefs.getString(GitHubAuth.KEY_USER, null)
            ?: return@synchronized Result.failure(IllegalStateException("Missing GitHub username."))
        val repo = GitHubRepoStore.ensurePrivateRepo(context, token, user, allowCached = false)
            .getOrElse { return@synchronized Result.failure(it) }
        val resetAt = SyncClock.tick(prefs).physicalMs
        GitHubRepoStore.resetCloudDatabase(context, token, repo, deviceName(context), resetAtMs = resetAt)
            .getOrElse { return@synchronized Result.failure(it) }

        applyResetState(
            context = context,
            prefs = prefs,
            ledger = SyncLedger(context),
            resetEpoch = resetAt,
            dbEpoch = resetAt,
            clearLedgers = true,
            pauseAutoSync = true,
        )
        Result.success("Cloud database cleared & history reset. Auto-sync paused so this device won't re-upload automatically.")
    }

    /** Clears cached ETags/digests, salvages intact data across cloud/backups, and rewrites a clean snapshot. */
    fun repairAndSync(
        context: Context,
        activity: Activity?,
        scope: SyncScope = SyncScope.ALL,
        onProgress: (String, Float) -> Unit = { _, _ -> },
    ): SyncResult {
        GitHubRepoStore.clearCache(context, DataStoreHelper.selectedKeyIndex)
        synchronized(syncLock) {
            AutoSync.suppressChanges { SyncData.pruneOrphanHistoryEntries() }
        }
        return syncNow(
            context = context,
            activity = activity,
            scope = scope,
            isBackground = false,
            direction = SyncDirection.BOTH,
            repairMode = true,
            onProgress = onProgress,
        )
    }

    private class SyncCounters(
        var historyAdded: Int = 0,
        var historyUpdated: Int = 0,
        var historyDeleted: Int = 0,
        var bookmarksAdded: Int = 0,
        var bookmarksUpdated: Int = 0,
        var bookmarksDeleted: Int = 0,
        var reposAdded: Int = 0,
        var reposDeleted: Int = 0,
        var pluginsInstalled: Int = 0,
        var pluginsDeleted: Int = 0,
        var watchedAdded: Int = 0,
        var watchedDeleted: Int = 0,
        var progressUpdated: Int = 0,
        var settingsUpdated: Int = 0,
        var settingsDeleted: Int = 0,
        var pluginsRepaired: Int = 0,
        val errors: MutableList<String> = mutableListOf(),
    ) {
        val totalLocalChanges: Int
            get() = historyAdded + historyUpdated + historyDeleted +
                bookmarksAdded + bookmarksUpdated + bookmarksDeleted +
                pluginsInstalled + pluginsDeleted + reposAdded + reposDeleted +
                watchedAdded + watchedDeleted + progressUpdated +
                settingsUpdated + settingsDeleted + pluginsRepaired
    }

    private data class CloudWriteResult(
        val newSelfSha: String?,
        val foldedDuringUpload: Boolean = false,
        val error: Throwable? = null,
    )

    private data class PushOutcome(
        val pushed: Boolean = false,
        val finalMergedLocal: SyncPayload,
        val finalOutgoing: SyncPayload,
        val finalOutgoingDigest: String,
        val latestRemotePayload: SyncPayload? = null,
        val error: String? = null,
        val resetDetected: Boolean = false,
    )

    fun syncNow(
        context: Context,
        activity: Activity?,
        scope: SyncScope,
        isBackground: Boolean,
        direction: SyncDirection = SyncDirection.BOTH,
        repairMode: Boolean = false,
        suppressUiRefresh: Boolean = false,
        onProgress: (String, Float) -> Unit = { _, _ -> },
    ): SyncResult = synchronized(syncLock) {
        GitHubTrafficGovernor.withTrafficScope(isBackground) {
            val started = SyncClock.monotonicMs()
            val prefs = GitHubAuth.prefs(context)
            SyncClock.restoreFromPrefs(prefs)
            val accountIdx = DataStoreHelper.selectedKeyIndex
            val counters = SyncCounters()

            if (!scope.any) return failSync(prefs, accountIdx, started, "Pick at least one thing to sync.")
            val utcNow = SyncClock.nowUtcMs()
            val cooldownLeft = maxOf(
                rateLimitedUntilMs(context) - utcNow,
                GitHubTrafficGovernor.backgroundBackoffRemainingMs(prefs, utcNow),
            ).coerceAtLeast(0L)
            if (isBackground && cooldownLeft > 0L) {
                return SyncResult(
                    ok = false,
                    message = "Waiting for GitHub cooldown.",
                    durationMs = SyncClock.monotonicMs() - started,
                    localThrottleWaitMs = cooldownLeft,
                )
            }

        val token = prefs.getString(GitHubAuth.KEY_TOKEN, null)
            ?: return failSync(prefs, accountIdx, started, "Not signed in to GitHub.")
        val user = prefs.getString(GitHubAuth.KEY_USER, null)
            ?: return failSync(prefs, accountIdx, started, "Missing GitHub username.")
        val devId = deviceId(context)
        val currentDevName = deviceName(context)
        val legacyIds = legacyDeviceIds(context)
        val ledger = SyncLedger(context)

        try {
            onProgress(if (repairMode) "Repairing database..." else "Checking private GitHub repo...", 0.1f)
            val usedCachedRepo = isBackground && !repairMode
            var repo = GitHubRepoStore.ensurePrivateRepo(context, token, user, allowCached = usedCachedRepo)
                .getOrElse { return failSync(prefs, accountIdx, started, it.message ?: "Could not access private repo.") }

            onProgress("Checking cloud snapshot...", 0.25f)
            val quickSig = if (isBackground && direction == SyncDirection.BOTH && !repairMode) {
                SyncData.quickSignature()
            } else ""

            val remote = GitHubRepoStore.fetchDeviceStore(
                context = context,
                token = token,
                repoFullName = repo,
                accountIndex = accountIdx,
                selfDeviceId = devId,
                useEtag = isBackground && direction == SyncDirection.BOTH && !repairMode,
            ).getOrElse {
                if (it.message?.contains("(401)") == true) GitHubAuth.signOut(context)
                return failSync(prefs, accountIdx, started, it.message ?: "Could not reach GitHub.")
            }

            if (usedCachedRepo && remote.mergedPayload == null && !remote.notModified && !remote.legacyFileExists) {
                repo = GitHubRepoStore.ensurePrivateRepo(context, token, user, allowCached = false)
                    .getOrElse { return failSync(prefs, accountIdx, started, it.message ?: "Could not access private repo.") }
            }

            remote.mergedPayload?.let { mp ->
                if (mp.hlcTime > 0L) SyncClock.receive(mp.hlcTime, mp.hlcLogical, prefs)
            }

            reconcileRemoteResetOrEpoch(context, prefs, token, repo, accountIdx, ledger, remote)?.let { resetMsg ->
                return failSync(prefs, accountIdx, started, resetMsg, resetDetected = true)
            }

            val remoteDevices = remote.mergedPayload?.knownDevices.orEmpty()
            val hasStaleLegacyGhosts = remoteDevices.any {
                !it.deviceId.startsWith(DeviceRecord.HW_ID_PREFIX) &&
                    (it.deviceName.equals(currentDevName, ignoreCase = true) || it.deviceId in legacyIds)
            }
            val devRegistered = !hasStaleLegacyGhosts && remoteDevices.any {
                it.deviceId == devId && it.accountIndex == accountIdx && it.deviceName == currentDevName
            }
            val dbDamaged = remote.corrupted || (remote.mergedPayload?.warnings?.isNotEmpty() == true) || repairMode
            val bgDeltaFastPathEligible = !dbDamaged &&
                !remote.legacyMigrated &&
                isBackground &&
                direction == SyncDirection.BOTH &&
                remote.notModified &&
                devRegistered

            val lastQuickSig = prefs.getString("last_quick_sig_$accountIdx", null)
            if (bgDeltaFastPathEligible && quickSig.isNotBlank() && quickSig == lastQuickSig) {
                return recordFastNoOp(prefs, accountIdx, started)
            }

            if (scope.plugins) {
                val repairHost = activeHostActivity(activity)
                if (repairMode || repairHost != null) {
                    val (repairedCount, repairErrors) = AutoSync.suppressChanges {
                        PluginRepoStore.repairBrokenAndDuplicatePlugins(
                            activity = repairHost,
                            context = context,
                            remotePlugins = remote.mergedPayload?.plugins.orEmpty(),
                            repairUnloaded = repairMode,
                        )
                    }
                    counters.pluginsRepaired += repairedCount
                    counters.errors += repairErrors
                }
            }

            val localBefore = synchronized(SyncEngine.stateLock) {
                SyncEngine.prepareLocal(ledger)
                SyncData.snapshot(SyncScope.ALL, currentDevName, ledger)
            }
            val localFingerprint = contentDigest(localBefore)
            val lastLocalDigest = prefs.getString("last_local_digest_$accountIdx", null)
                ?: prefs.getString("last_digest_$accountIdx", null)
            if (bgDeltaFastPathEligible && localFingerprint == lastLocalDigest) {
                return recordFastNoOp(prefs, accountIdx, started, quickSig)
            }

            val remotePayload = remote.mergedPayload
            if (direction == SyncDirection.PULL_ONLY && remotePayload == null) {
                return failSync(
                    prefs,
                    accountIdx,
                    started,
                    if (remote.corrupted) "Cloud backup is corrupted. Tap Auto-fix & Sync to repair."
                    else "Nothing uploaded to GitHub yet for this profile.",
                )
            }

            val mergedLocal = if (direction != SyncDirection.PUSH_ONLY && remotePayload != null) {
                onProgress(
                    when {
                        repairMode || remote.corrupted -> "Recovering & merging data..."
                        direction == SyncDirection.PULL_ONLY -> "Applying cloud changes..."
                        else -> "Merging cloud changes..."
                    },
                    0.45f,
                )
                applyRemotePlan(
                    context = context,
                    prefs = prefs,
                    ledger = ledger,
                    accountIdx = accountIdx,
                    localSnapshot = localBefore,
                    remotePayload = remotePayload,
                    scope = scope,
                    saveBackupOnFailure = true,
                    hostActivity = activeHostActivity(activity),
                    isBackground = isBackground,
                    onProgress = onProgress,
                    counters = counters,
                )?.let { errMsg ->
                    return failSync(prefs, accountIdx, started, errMsg, counters.errors.toList())
                }
                synchronized(SyncEngine.stateLock) {
                    SyncData.snapshot(SyncScope.ALL, currentDevName, ledger)
                }
            } else {
                synchronized(SyncEngine.stateLock) {
                    SyncEngine.commitLocalSnapshot(ledger)
                    SyncData.snapshot(SyncScope.ALL, currentDevName, ledger)
                }
            }

            val activeDbEpoch = prefs.getLong(GitHubAuth.KEY_DB_EPOCH, 0L)
            val localAfterDigest = contentDigest(mergedLocal)
            val outgoingHlc = SyncClock.tick(prefs)
            val localDevice = DeviceRecord(
                deviceId = devId,
                deviceName = currentDevName,
                accountIndex = accountIdx,
                accountName = SyncData.currentAccountName(),
                lastSeenAt = outgoingHlc.physicalMs,
            )
            val initialOutgoing = buildOutgoingPayload(mergedLocal, remotePayload, scope)
                .withMergedDevice(
                    localDevice = localDevice,
                    remoteDevices = remotePayload?.knownDevices.orEmpty(),
                    excludeIds = legacyIds,
                    resetLegacy = repairMode,
                    now = outgoingHlc.physicalMs,
                )
                .copy(
                    dbEpoch = activeDbEpoch,
                    hlcTime = outgoingHlc.physicalMs,
                    hlcLogical = outgoingHlc.logical,
                )
                .reconciledCounts()
            val initialOutgoingDigest = contentDigest(initialOutgoing)

            val pushOutcome = if (direction != SyncDirection.PULL_ONLY) {
                pushWithRetries(
                    context = context,
                    prefs = prefs,
                    token = token,
                    user = user,
                    initialRepo = repo,
                    accountIdx = accountIdx,
                    devId = devId,
                    currentDevName = currentDevName,
                    legacyIds = legacyIds,
                    ledger = ledger,
                    scope = scope,
                    direction = direction,
                    repairMode = repairMode,
                    dbDamaged = dbDamaged,
                    hasStaleLegacyGhosts = hasStaleLegacyGhosts,
                    devRegistered = devRegistered,
                    initialDbEpoch = activeDbEpoch,
                    localDevice = localDevice,
                    initialRemote = remote,
                    initialMergedLocal = mergedLocal,
                    initialOutgoing = initialOutgoing,
                    initialOutgoingDigest = initialOutgoingDigest,
                    counters = counters,
                    onProgress = onProgress,
                )
            } else {
                PushOutcome(
                    pushed = false,
                    finalMergedLocal = mergedLocal,
                    finalOutgoing = initialOutgoing,
                    finalOutgoingDigest = initialOutgoingDigest,
                    latestRemotePayload = remotePayload,
                )
            }
            if (pushOutcome.error != null) {
                return failSync(
                    prefs = prefs,
                    accountIdx = accountIdx,
                    startedMs = started,
                    msg = pushOutcome.error,
                    errors = counters.errors.toList(),
                    resetDetected = pushOutcome.resetDetected,
                )
            }

            val finalMergedLocal = pushOutcome.finalMergedLocal
            val finalOutgoing = pushOutcome.finalOutgoing
            val finalLocalDigest = if (finalMergedLocal === mergedLocal) localAfterDigest else contentDigest(finalMergedLocal)
            val latestRemote = pushOutcome.latestRemotePayload ?: remotePayload
            val localPluginVersions = finalMergedLocal.plugins.associate { it.internalName to it.version }
            val localRepoCanons = finalMergedLocal.repos.mapTo(mutableSetOf()) { MergePlanner.canonicalRepoUrl(it) }
            val pendingRemoteInstall = latestRemote != null && direction != SyncDirection.PUSH_ONLY && scope.plugins &&
                (finalOutgoing.plugins.any { op -> (localPluginVersions[op.internalName] ?: -1) < op.version } ||
                    finalOutgoing.repos.any { MergePlanner.canonicalRepoUrl(it) !in localRepoCanons })
            val hasPendingWork = counters.errors.isNotEmpty() || pendingRemoteInstall

            prefs.edit().apply {
                if (hasPendingWork) {
                    remove("last_local_digest_$accountIdx")
                    remove("last_quick_sig_$accountIdx")
                } else {
                    putString("last_local_digest_$accountIdx", finalLocalDigest)
                    putString("last_quick_sig_$accountIdx", SyncData.quickSignature())
                }
                putString("last_digest_$accountIdx", pushOutcome.finalOutgoingDigest)
                putLong("last_sync_at_$accountIdx", SyncClock.nowUtcMs())
                remove("last_sync_error_$accountIdx")
            }.apply()

            if (pushOutcome.pushed) CloudNudge.sendAsync(user, accountIdx, devId)

            val localChanges = counters.totalLocalChanges
            val pluginsChanged = (counters.pluginsInstalled + counters.pluginsDeleted + counters.pluginsRepaired) > 0
            val reposChanged = (counters.reposAdded + counters.reposDeleted) > 0
            val listsChanged = (
                counters.historyAdded + counters.historyUpdated + counters.historyDeleted +
                    counters.bookmarksAdded + counters.bookmarksUpdated + counters.bookmarksDeleted +
                    counters.watchedAdded + counters.watchedDeleted + counters.progressUpdated
                ) > 0
            if ((pluginsChanged || reposChanged || listsChanged) && !suppressUiRefresh) {
                val refreshUi = {
                    AutoSync.suppressChanges {
                        SyncData.refreshApp(
                            refreshPlugins = pluginsChanged,
                            refreshRepos = reposChanged,
                            refreshBookmarksAndLibrary = listsChanged,
                        )
                    }
                }
                activity?.runOnUiThread(refreshUi) ?: refreshUi()
            }
            AutoSync.recordSuccess()

            val note = when {
                dbDamaged && pushOutcome.pushed ->
                    "Repaired database and merged cleanly."
                direction == SyncDirection.PULL_ONLY && localChanges == 0 ->
                    "This device already matches GitHub."
                direction == SyncDirection.PULL_ONLY ->
                    "Downloaded updates from GitHub."
                direction == SyncDirection.PUSH_ONLY && pushOutcome.pushed ->
                    "Uploaded snapshot to GitHub (${finalOutgoing.historyCount} history, ${finalOutgoing.watchedCount} watched, ${finalOutgoing.bookmarkCount} bookmarks, ${finalOutgoing.plugins.size} plugins)."
                direction == SyncDirection.PUSH_ONLY ->
                    "GitHub already matches this device."
                else -> null
            }

            onProgress("Finishing...", 0.98f)
            return SyncResult(
                ok = true,
                message = note,
                durationMs = SyncClock.monotonicMs() - started,
                historyAdded = counters.historyAdded,
                historyUpdated = counters.historyUpdated,
                historyDeleted = counters.historyDeleted,
                bookmarksAdded = counters.bookmarksAdded,
                bookmarksUpdated = counters.bookmarksUpdated,
                bookmarksDeleted = counters.bookmarksDeleted,
                pluginsInstalled = counters.pluginsInstalled,
                reposAdded = counters.reposAdded,
                peerDevice = "GitHub ($user)",
                peerWasNew = remotePayload == null && direction != SyncDirection.PULL_ONLY,
                errors = counters.errors,
                watchedAdded = counters.watchedAdded,
                watchedDeleted = counters.watchedDeleted,
                progressUpdated = counters.progressUpdated,
                pluginsDeleted = counters.pluginsDeleted,
                reposDeleted = counters.reposDeleted,
                settingsUpdated = counters.settingsUpdated,
                settingsDeleted = counters.settingsDeleted,
                pluginsRepaired = counters.pluginsRepaired,
                pushed = pushOutcome.pushed,
            )
        } catch (e: Exception) {
            return failSync(
                prefs,
                accountIdx,
                started,
                "Cloud sync failed: ${e.message ?: e.javaClass.simpleName}",
                counters.errors.toList(),
            )
        }
        }
    }

    private fun failSync(
        prefs: SharedPreferences,
        accountIdx: Int,
        startedMs: Long,
        msg: String,
        errors: List<String> = emptyList(),
        resetDetected: Boolean = false,
    ): SyncResult {
        val localThrottleWait = GitHubTrafficGovernor.currentLocalThrottleWaitMs()
        if (localThrottleWait <= 0L) {
            prefs.edit()
                .putString("last_sync_error_$accountIdx", msg)
                .remove("last_local_digest_$accountIdx")
                .remove("last_quick_sig_$accountIdx")
                .apply()
        }
        return SyncResult(
            ok = false,
            message = msg,
            durationMs = SyncClock.monotonicMs() - startedMs,
            errors = errors,
            resetDetected = resetDetected,
            localThrottleWaitMs = localThrottleWait,
        )
    }

    private fun recordFastNoOp(
        prefs: SharedPreferences,
        accountIdx: Int,
        startedMs: Long,
        quickSig: String? = null,
    ): SyncResult {
        prefs.edit().apply {
            putLong("last_sync_at_$accountIdx", SyncClock.nowUtcMs())
            if (quickSig != null) putString("last_quick_sig_$accountIdx", quickSig)
            remove("last_sync_error_$accountIdx")
        }.apply()
        AutoSync.recordSuccess()
        return SyncResult(ok = true, durationMs = SyncClock.monotonicMs() - startedMs)
    }

    private fun activeHostActivity(activity: Activity?): Activity? =
        (activity ?: AutoSync.currentResumedActivity() ?: CommonActivity.activity ?: DeviceSyncPlugin.currentActivity)
            ?.takeIf { !it.isDestroyed && !it.isFinishing }

    private fun hasAnySyncBaseline(context: Context, ledger: SyncLedger): Boolean =
        GitHubRepoStore.hasAnyCloudSyncState(context) ||
            ledger.knownHistory().isNotEmpty() ||
            ledger.knownBookmarks().isNotEmpty() ||
            ledger.hasPluginBaseline() ||
            ledger.hasRepoBaseline()

    private fun applyResetState(
        context: Context,
        prefs: SharedPreferences,
        ledger: SyncLedger,
        resetEpoch: Long,
        dbEpoch: Long,
        clearLedgers: Boolean,
        pauseAutoSync: Boolean,
    ) {
        synchronized(SyncEngine.stateLock) {
            if (clearLedgers) ledger.clearAll()
            GitHubRepoStore.clearAllCaches(context)
            prefs.edit().apply {
                putLong(GitHubAuth.KEY_LAST_RESET_EPOCH, resetEpoch)
                putLong(GitHubAuth.KEY_DB_EPOCH, dbEpoch)
                putInt(GitHubAuth.KEY_PUSH_COUNT, 0)
                if (pauseAutoSync) putBoolean(GitHubAuth.KEY_AUTO_SYNC, false)
            }.apply()
        }
    }

    internal fun reconcileRemoteResetOrEpoch(
        context: Context,
        prefs: SharedPreferences,
        token: String,
        repo: String,
        accountIdx: Int,
        ledger: SyncLedger,
        remote: GitHubRepoStore.DeviceStoreSnapshot,
        apiBaseUrl: String = "https://api.github.com",
    ): String? {
        val remotePayload = remote.mergedPayload
        val localResetEpoch = prefs.getLong(GitHubAuth.KEY_LAST_RESET_EPOCH, 0L)
        val localDbEpoch = prefs.getLong(GitHubAuth.KEY_DB_EPOCH, 0L)

        if (remotePayload == null && !remote.corrupted && !remote.notModified &&
            remote.baseSha == null && !remote.legacyFileExists
        ) {
            val sentinel = GitHubRepoStore.fetchResetEpoch(context, token, repo, apiBaseUrl).getOrNull() ?: return null
            if (sentinel.resetAt <= localResetEpoch) return null

            val hadPriorSync = hasAnySyncBaseline(context, ledger)
            applyResetState(
                context = context,
                prefs = prefs,
                ledger = ledger,
                resetEpoch = sentinel.resetAt,
                dbEpoch = sentinel.resetAt,
                clearLedgers = hadPriorSync,
                pauseAutoSync = hadPriorSync,
            )
            if (hadPriorSync) {
                val who = sentinel.device ?: "another device"
                return "Cloud database was reset on $who. Local sync cache cleared and auto-sync paused — tap Sync now to re-upload."
            }
            return null
        }

        if (remotePayload == null) return null

        val checkLegacyGhost = remotePayload.dbEpoch < localResetEpoch ||
            (!remote.notModified && remotePayload.dbEpoch == 0L && localResetEpoch == 0L && hasAnySyncBaseline(context, ledger))
        if (checkLegacyGhost) {
            val sentinel = GitHubRepoStore.fetchResetEpoch(context, token, repo, apiBaseUrl).getOrNull()
            if (sentinel != null && sentinel.resetAt >= localResetEpoch && remotePayload.dbEpoch < sentinel.resetAt) {
                val hadPriorSync = hasAnySyncBaseline(context, ledger)
                applyResetState(
                    context = context,
                    prefs = prefs,
                    ledger = ledger,
                    resetEpoch = sentinel.resetAt,
                    dbEpoch = maxOf(localDbEpoch, sentinel.resetAt),
                    clearLedgers = sentinel.resetAt > localResetEpoch && hadPriorSync,
                    pauseAutoSync = true,
                )
                val who = sentinel.device?.let { " (reset on $it)" }.orEmpty()
                return "Older pre-reset device uploaded stale data$who. Auto-sync paused — tap Reset Cloud DB again and update older devices."
            }
        }

        if (remotePayload.dbEpoch > localDbEpoch) {
            // Another device nuked and re-seeded a new DB epoch while this device was offline.
            // Clear stale pre-reset tombstones & caches across all profiles before merging cleanly.
            applyResetState(
                context = context,
                prefs = prefs,
                ledger = ledger,
                resetEpoch = maxOf(localResetEpoch, remotePayload.dbEpoch),
                dbEpoch = remotePayload.dbEpoch,
                clearLedgers = true,
                pauseAutoSync = false,
            )
        }
        return null
    }

    private fun applyRemotePlan(
        context: Context,
        prefs: SharedPreferences,
        ledger: SyncLedger,
        accountIdx: Int,
        localSnapshot: SyncPayload,
        remotePayload: SyncPayload,
        scope: SyncScope,
        saveBackupOnFailure: Boolean,
        hostActivity: Activity?,
        isBackground: Boolean,
        onProgress: (String, Float) -> Unit,
        counters: SyncCounters,
    ): String? {
        val plan: MergePlan
        val outcome: SyncData.ApplyOutcome
        synchronized(SyncEngine.stateLock) {
            val effectiveRemote = if (saveBackupOnFailure) {
                injectZombieRelicTombstones(
                    local = localSnapshot,
                    remote = remotePayload,
                    knownHistoryIds = ledger.knownHistory(),
                    knownBookmarkIds = ledger.knownBookmarks(),
                    calHistoryTimes = ledger.historyTimes(),
                    calBookmarkTimes = ledger.bookmarkTimes(),
                    lastSyncAt = prefs.getLong("last_sync_at_$accountIdx", 0L),
                )
            } else {
                remotePayload
            }
            plan = MergePlanner.plan(
                local = localSnapshot,
                remote = effectiveRemote.filtered(scope),
                maxAllowedTimeMs = SyncClock.maxAllowedFutureMsOrNull(),
            )
            if (saveBackupOnFailure && !plan.isEmpty) {
                prefs.edit().putString("backup_wire_$accountIdx", SyncWire.encode(localSnapshot)).apply()
            }
            ledger.markApplyInProgress()
            outcome = try {
                AutoSync.suppressChanges { SyncData.apply(plan) }
            } catch (applyError: Throwable) {
                if (saveBackupOnFailure) rollbackFromBackup(prefs, accountIdx, ledger)
                ledger.clearApplyInProgress()
                return "Recovered local data after write error: ${applyError.message ?: "unknown"}"
            }
        }
        counters.historyAdded += plan.historyAdded
        counters.historyUpdated += plan.historyUpdated
        counters.historyDeleted += outcome.historyDeleted
        counters.bookmarksAdded += plan.bookmarksAdded
        counters.bookmarksUpdated += plan.bookmarksUpdated
        counters.bookmarksDeleted += outcome.bookmarksDeleted
        counters.watchedAdded += plan.watchedAdded
        counters.watchedDeleted += outcome.watchedDeleted
        counters.progressUpdated += outcome.progressWritten
        counters.errors += outcome.errors

        val ext = AutoSync.suppressChanges {
            PluginRepoStore.applyRepoAndPluginChanges(
                context = context,
                plan = plan,
                enabled = scope.plugins,
                settingsEnabled = scope.pluginSettings,
            )
        }
        counters.reposAdded += ext.reposAdded
        counters.reposDeleted += ext.reposDeleted
        counters.pluginsDeleted += ext.pluginsDeleted
        counters.settingsUpdated += ext.settingsUpdated
        counters.settingsDeleted += ext.settingsDeleted
        counters.errors += ext.errors

        if (scope.plugins && plan.pluginsToInstall.isNotEmpty() && hostActivity != null) {
            val pluginResult = AutoSync.suppressChanges {
                PluginRepoStore.installCloudPlugins(
                    activity = hostActivity,
                    plugins = plan.pluginsToInstall,
                    suppressLocalSkips = isBackground,
                ) { name, idx, total ->
                    onProgress("Installing $name...", 0.5f + 0.3f * idx / total.coerceAtLeast(1))
                }
            }
            counters.pluginsInstalled += pluginResult.first
            counters.errors += pluginResult.second
        }

        synchronized(SyncEngine.stateLock) {
            SyncEngine.commitMerge(ledger, plan, ext.resolvedUrls)
        }
        return null
    }

    private fun pushWithRetries(
        context: Context,
        prefs: SharedPreferences,
        token: String,
        user: String,
        initialRepo: String,
        accountIdx: Int,
        devId: String,
        currentDevName: String,
        legacyIds: Set<String>,
        ledger: SyncLedger,
        scope: SyncScope,
        direction: SyncDirection,
        repairMode: Boolean,
        dbDamaged: Boolean,
        hasStaleLegacyGhosts: Boolean,
        devRegistered: Boolean,
        initialDbEpoch: Long,
        localDevice: DeviceRecord,
        initialRemote: GitHubRepoStore.DeviceStoreSnapshot,
        initialMergedLocal: SyncPayload,
        initialOutgoing: SyncPayload,
        initialOutgoingDigest: String,
        counters: SyncCounters,
        onProgress: (String, Float) -> Unit,
    ): PushOutcome {
        var repo = initialRepo
        var remote = initialRemote
        var mergedLocal = initialMergedLocal
        var fullOutgoingPayload = initialOutgoing
        var outgoingDigest = initialOutgoingDigest
        var activeDbEpoch = initialDbEpoch
        var activeDevice = localDevice
        val selfFile = GitHubRepoStore.deviceDeltaFileName(devId)
        var attempts = 0

        while (true) {
            val useBaseSeed = remote.basePayload == null || repairMode || remote.corrupted || hasStaleLegacyGhosts
            val deltaPayload = if (!useBaseSeed) {
                MergePlanner.computeDeviceDelta(
                    mergedLocal = fullOutgoingPayload,
                    baseSnapshot = remote.basePayload,
                    peerDeltas = remote.peerDeltas,
                    localDevice = activeDevice,
                    scope = scope,
                    existingSelfDelta = remote.selfDelta,
                    activeDbEpoch = activeDbEpoch,
                )
            } else null

            val selfDigest = remote.selfDelta?.let(::contentDigest)
            val deltaDigest = deltaPayload?.let(::contentDigest)
            val deltaEmpty = deltaPayload != null && hasNoDeltaData(deltaPayload)
            val shouldWriteDelta = deltaPayload != null && (
                dbDamaged ||
                    hasStaleLegacyGhosts ||
                    (remote.selfSha == null && (!devRegistered || !deltaEmpty)) ||
                    (remote.selfSha != null && deltaDigest != selfDigest)
                )
            val shouldSeedBase = useBaseSeed && (
                remote.mergedPayload == null ||
                    remote.basePayload == null ||
                    remote.legacyMigrated ||
                    dbDamaged ||
                    hasStaleLegacyGhosts ||
                    outgoingDigest != remote.mergedPayload?.let(::contentDigest)
                )

            if (!shouldSeedBase && !shouldWriteDelta) {
                return PushOutcome(
                    pushed = false,
                    finalMergedLocal = mergedLocal,
                    finalOutgoing = fullOutgoingPayload,
                    finalOutgoingDigest = outgoingDigest,
                    latestRemotePayload = remote.mergedPayload,
                )
            }

            onProgress(
                when {
                    shouldSeedBase -> "Updating cloud base snapshot..."
                    direction == SyncDirection.PUSH_ONLY -> "Pushing device changes to GitHub..."
                    else -> "Uploading changes..."
                },
                0.86f,
            )

            val write = writeCloudPayload(
                context = context,
                token = token,
                repo = repo,
                accountIdx = accountIdx,
                selfFile = selfFile,
                localDeviceName = activeDevice.deviceName,
                repairMode = repairMode,
                remote = remote,
                fullOutgoingPayload = fullOutgoingPayload,
                shouldSeedBase = shouldSeedBase,
                deltaPayload = deltaPayload,
            )
            if (write.error == null) {
                if (legacyIds.isNotEmpty()) {
                    GitHubAuth.identityPrefs(context).edit().remove(GitHubAuth.KEY_LEGACY_DEVICE_ID).apply()
                }
                maybeCompactAfterPush(
                    context = context,
                    prefs = prefs,
                    token = token,
                    repo = repo,
                    accountIdx = accountIdx,
                    selfFile = selfFile,
                    repairMode = repairMode,
                    shouldSeedBase = shouldSeedBase,
                    foldedDuringUpload = write.foldedDuringUpload,
                    remote = remote,
                    deltaPayload = deltaPayload,
                    newSelfSha = write.newSelfSha,
                    fullOutgoingPayload = fullOutgoingPayload,
                )
                return PushOutcome(
                    pushed = true,
                    finalMergedLocal = mergedLocal,
                    finalOutgoing = fullOutgoingPayload,
                    finalOutgoingDigest = outgoingDigest,
                    latestRemotePayload = remote.mergedPayload,
                )
            }

            val writeErr = write.error
            if ((writeErr !is GitHubRepoStore.ConflictException && writeErr !is GitHubRepoStore.NotFoundPushException) ||
                attempts >= 3
            ) {
                return PushOutcome(
                    pushed = false,
                    finalMergedLocal = mergedLocal,
                    finalOutgoing = fullOutgoingPayload,
                    finalOutgoingDigest = outgoingDigest,
                    latestRemotePayload = remote.mergedPayload,
                    error = writeErr.message ?: "Could not upload cloud snapshot.",
                )
            }
            attempts++
            if (writeErr is GitHubRepoStore.NotFoundPushException) {
                try {
                    Thread.sleep(1_000)
                } catch (_: InterruptedException) {
                }
                repo = GitHubRepoStore.ensurePrivateRepo(context, token, user, allowCached = false)
                    .getOrElse {
                        return PushOutcome(
                            pushed = false,
                            finalMergedLocal = mergedLocal,
                            finalOutgoing = fullOutgoingPayload,
                            finalOutgoingDigest = outgoingDigest,
                            latestRemotePayload = remote.mergedPayload,
                            error = it.message ?: "Could not verify private repo.",
                        )
                    }
            }
            remote = GitHubRepoStore.fetchDeviceStore(
                context = context,
                token = token,
                repoFullName = repo,
                accountIndex = accountIdx,
                selfDeviceId = devId,
                useEtag = false,
            ).getOrElse {
                return PushOutcome(
                    pushed = false,
                    finalMergedLocal = mergedLocal,
                    finalOutgoing = fullOutgoingPayload,
                    finalOutgoingDigest = outgoingDigest,
                    latestRemotePayload = remote.mergedPayload,
                    error = it.message ?: "Retry failed",
                )
            }

            reconcileRemoteResetOrEpoch(context, prefs, token, repo, accountIdx, ledger, remote)?.let { resetMsg ->
                return PushOutcome(
                    pushed = false,
                    finalMergedLocal = mergedLocal,
                    finalOutgoing = fullOutgoingPayload,
                    finalOutgoingDigest = outgoingDigest,
                    latestRemotePayload = remote.mergedPayload,
                    error = resetMsg,
                    resetDetected = true,
                )
            }
            activeDbEpoch = prefs.getLong(GitHubAuth.KEY_DB_EPOCH, activeDbEpoch)

            val latestRemotePayload = remote.mergedPayload
            if (latestRemotePayload != null && latestRemotePayload.hlcTime > 0L) {
                SyncClock.receive(latestRemotePayload.hlcTime, latestRemotePayload.hlcLogical, prefs)
            }

            val retryLocal = synchronized(SyncEngine.stateLock) {
                SyncEngine.prepareLocal(ledger)
                SyncData.snapshot(SyncScope.ALL, currentDevName, ledger)
            }
            mergedLocal = if (direction != SyncDirection.PUSH_ONLY && latestRemotePayload != null) {
                applyRemotePlan(
                    context = context,
                    prefs = prefs,
                    ledger = ledger,
                    accountIdx = accountIdx,
                    localSnapshot = retryLocal,
                    remotePayload = latestRemotePayload,
                    scope = scope,
                    saveBackupOnFailure = false,
                    hostActivity = null,
                    isBackground = false,
                    onProgress = onProgress,
                    counters = counters,
                )?.let { applyErr ->
                    return PushOutcome(
                        pushed = false,
                        finalMergedLocal = mergedLocal,
                        finalOutgoing = fullOutgoingPayload,
                        finalOutgoingDigest = outgoingDigest,
                        latestRemotePayload = latestRemotePayload,
                        error = applyErr,
                    )
                }
                synchronized(SyncEngine.stateLock) {
                    SyncData.snapshot(SyncScope.ALL, currentDevName, ledger)
                }
            } else {
                retryLocal
            }

            val retryHlc = SyncClock.tick(prefs)
            activeDevice = activeDevice.copy(lastSeenAt = retryHlc.physicalMs)
            fullOutgoingPayload = buildOutgoingPayload(mergedLocal, latestRemotePayload, scope)
                .withMergedDevice(
                    localDevice = activeDevice,
                    remoteDevices = latestRemotePayload?.knownDevices.orEmpty(),
                    excludeIds = legacyIds,
                    resetLegacy = repairMode,
                    now = retryHlc.physicalMs,
                )
                .copy(
                    dbEpoch = activeDbEpoch,
                    hlcTime = retryHlc.physicalMs,
                    hlcLogical = retryHlc.logical,
                )
                .reconciledCounts()
            outgoingDigest = contentDigest(fullOutgoingPayload)
        }
    }

    private fun writeCloudPayload(
        context: Context,
        token: String,
        repo: String,
        accountIdx: Int,
        selfFile: String,
        localDeviceName: String,
        repairMode: Boolean,
        remote: GitHubRepoStore.DeviceStoreSnapshot,
        fullOutgoingPayload: SyncPayload,
        shouldSeedBase: Boolean,
        deltaPayload: SyncPayload?,
    ): CloudWriteResult {
        if (shouldSeedBase) {
            val baseWire = SyncWire.encode(fullOutgoingPayload)
            if (remote.legacyFileExists || remote.deltaFiles.isNotEmpty() || (repairMode && remote.baseSha != null)) {
                val foldRes = GitHubRepoStore.foldProfileStore(
                    context = context,
                    token = token,
                    repoFullName = repo,
                    accountIndex = accountIdx,
                    foldedBaseWire = baseWire,
                    expectedDeltaFiles = remote.deltaFiles,
                    expectedBaseSha = remote.baseSha,
                    deleteLegacyProfile = remote.legacyFileExists,
                    squashCommitHistory = repairMode,
                )
                return when (foldRes.getOrNull()) {
                    GitHubRepoStore.SquashResult.SKIPPED_CONCURRENT_PUSH ->
                        CloudWriteResult(
                            newSelfSha = remote.selfSha,
                            error = GitHubRepoStore.ConflictException("Cloud store changed concurrently while folding"),
                        )
                    null -> CloudWriteResult(newSelfSha = remote.selfSha, error = foldRes.exceptionOrNull())
                    else -> CloudWriteResult(newSelfSha = remote.selfSha, foldedDuringUpload = true)
                }
            }
            val err = GitHubRepoStore.putDeviceStoreFile(
                context = context,
                token = token,
                repoFullName = repo,
                accountIndex = accountIdx,
                fileName = GitHubRepoStore.BASE_FILE_NAME,
                wireText = baseWire,
                previousSha = remote.baseSha,
                commitMessage = "sync: update profile $accountIdx base",
            ).exceptionOrNull()
            return CloudWriteResult(newSelfSha = remote.selfSha, error = err)
        }

        val putRes = GitHubRepoStore.putDeviceStoreFile(
            context = context,
            token = token,
            repoFullName = repo,
            accountIndex = accountIdx,
            fileName = selfFile,
            wireText = SyncWire.encode(deltaPayload!!),
            previousSha = remote.selfSha,
            commitMessage = "sync: $localDeviceName profile $accountIdx",
        )
        return CloudWriteResult(newSelfSha = putRes.getOrNull(), error = putRes.exceptionOrNull())
    }

    private fun maybeCompactAfterPush(
        context: Context,
        prefs: SharedPreferences,
        token: String,
        repo: String,
        accountIdx: Int,
        selfFile: String,
        repairMode: Boolean,
        shouldSeedBase: Boolean,
        foldedDuringUpload: Boolean,
        remote: GitHubRepoStore.DeviceStoreSnapshot,
        deltaPayload: SyncPayload?,
        newSelfSha: String?,
        fullOutgoingPayload: SyncPayload,
    ) {
        val squashEvery = prefs.getInt(GitHubAuth.KEY_SQUASH_EVERY, GitHubAuth.DEFAULT_SQUASH_EVERY)
        val newPushCount = if (repairMode) 0 else prefs.getInt(GitHubAuth.KEY_PUSH_COUNT, 0) + 1
        val shouldSquashCommits = !repairMode && squashEvery > 0 && newPushCount >= squashEvery

        var resetCount = false
        if (!foldedDuringUpload && !shouldSeedBase && deltaPayload != null) {
            val liveDeltas = remote.deltaFiles.toMutableMap()
            if (!newSelfSha.isNullOrBlank()) liveDeltas[selfFile] = newSelfSha
            val totalDeltaRows = dataRowCount(deltaPayload) + remote.peerDeltas.sumOf(::dataRowCount)
            if (shouldSquashCommits || liveDeltas.size >= 4 || totalDeltaRows >= 40) {
                val foldRes = GitHubRepoStore.foldProfileStore(
                    context = context,
                    token = token,
                    repoFullName = repo,
                    accountIndex = accountIdx,
                    foldedBaseWire = SyncWire.encode(fullOutgoingPayload),
                    expectedDeltaFiles = liveDeltas,
                    expectedBaseSha = remote.baseSha,
                    deleteLegacyProfile = remote.legacyFileExists,
                    squashCommitHistory = shouldSquashCommits,
                ).getOrNull()
                resetCount = shouldSquashCommits && foldRes == GitHubRepoStore.SquashResult.COMPACTED
            }
        } else if (shouldSquashCommits) {
            val squashRes = GitHubRepoStore.squashCommitHistory(
                context = context,
                token = token,
                repoFullName = repo,
                expectedHeadCommitSha = prefs.getString(GitHubAuth.KEY_LAST_COMMIT_SHA, null),
            ).getOrNull()
            resetCount = squashRes == GitHubRepoStore.SquashResult.COMPACTED ||
                squashRes == GitHubRepoStore.SquashResult.ALREADY_SINGLE_COMMIT
        }
        prefs.edit().putInt(GitHubAuth.KEY_PUSH_COUNT, if (resetCount) 0 else newPushCount).apply()
    }

    private fun rollbackFromBackup(
        prefs: SharedPreferences,
        accountIndex: Int,
        ledger: SyncLedger,
    ) {
        val backupWire = prefs.getString("backup_wire_$accountIndex", null) ?: return
        val backup = SyncWire.decode(backupWire) ?: return
        runCatching {
            val current = SyncData.snapshot(SyncScope.ALL, SyncSession.deviceName, ledger)
            val restorePlan = MergePlanner.plan(current, backup)
            AutoSync.suppressChanges { SyncData.apply(restorePlan) }
            SyncEngine.commitMerge(ledger, restorePlan)
        }
    }

    /**
     * Preserves un-tombstoned remote plugins/repos if a download failed (or ran without an Activity),
     * and preserves unchecked scopes when running partial background AutoSync (`plugins = false`).
     */
    internal fun buildOutgoingPayload(
        mergedLocal: SyncPayload,
        remotePayload: SyncPayload?,
        scope: SyncScope,
    ): SyncPayload {
        if (remotePayload == null) return mergedLocal

        val activePluginTombs = LinkedHashMap<String, Long>()
        (mergedLocal.pluginTombstones + remotePayload.pluginTombstones).forEach { t ->
            val canon = MergePlanner.canonicalPluginKey(t.key)
            if (canon.isNotBlank()) activePluginTombs[canon] = maxOf(activePluginTombs[canon] ?: 0L, t.time)
        }
        val activeRepoTombs = LinkedHashMap<String, Long>()
        (mergedLocal.repoTombstones + remotePayload.repoTombstones).forEach { t ->
            val canon = MergePlanner.canonicalRepoUrl(t.key)
            if (canon.isNotBlank()) activeRepoTombs[canon] = maxOf(activeRepoTombs[canon] ?: 0L, t.time)
        }
        val activeSettingTombs = (mergedLocal.pluginSettingTombstones + remotePayload.pluginSettingTombstones)
            .groupBy { it.key }
            .mapValues { (_, list) -> list.maxOf { it.time } }

        val mergedPlugins = if (scope.plugins) {
            val byName = linkedMapOf<String, PluginRecord>()
            mergedLocal.plugins.forEach { lp ->
                val canon = MergePlanner.canonicalPluginKey(lp.internalName)
                if (canon.isNotBlank()) byName[canon] = lp
            }
            remotePayload.plugins.forEach { rp ->
                val canon = MergePlanner.canonicalPluginKey(rp.internalName)
                if (canon.isBlank()) return@forEach
                val tombTime = activePluginTombs[canon]
                if (tombTime != null && tombTime >= rp.updatedAt) return@forEach
                val mine = byName[canon]
                if (mine == null || rp.version > mine.version) {
                    byName[canon] = rp
                }
            }
            byName.values.toList()
        } else {
            remotePayload.plugins
        }

        val mergedRepos: List<String>
        val mergedRepoTimes: Map<String, Long>
        if (scope.plugins) {
            val repoByCanon = linkedMapOf<String, String>()
            mergedLocal.repos.forEach { r ->
                val canon = MergePlanner.canonicalRepoUrl(r)
                if (canon.isNotBlank()) repoByCanon.putIfAbsent(canon, r)
            }
            val repoTimes = mergedLocal.repoUpdatedAt.toMutableMap()
            val remoteTimeByCanon = buildMap {
                remotePayload.repoUpdatedAt.forEach { (k, t) ->
                    val canon = MergePlanner.canonicalRepoUrl(k)
                    if (canon.isNotBlank()) put(canon, maxOf(get(canon) ?: 0L, t))
                }
            }
            remotePayload.repos.forEach { rr ->
                val canon = MergePlanner.canonicalRepoUrl(rr)
                if (canon.isBlank()) return@forEach
                val remoteTime = remoteTimeByCanon[canon] ?: 0L
                val tombTime = activeRepoTombs[canon]
                if (tombTime != null && tombTime >= remoteTime) return@forEach
                if (canon !in repoByCanon) {
                    repoByCanon[canon] = rr
                    if (remoteTime > 0L) repoTimes[rr] = maxOf(repoTimes[rr] ?: 0L, remoteTime)
                }
            }
            mergedRepos = repoByCanon.values.toList()
            mergedRepoTimes = repoTimes
        } else {
            mergedRepos = remotePayload.repos
            mergedRepoTimes = remotePayload.repoUpdatedAt
        }

        val mergedSettings = if (scope.pluginSettings) {
            val byKey = mergedLocal.pluginSettings.associateByTo(linkedMapOf()) { it.key }
            remotePayload.pluginSettings.forEach { rs ->
                val tombTime = activeSettingTombs[rs.key]
                if (tombTime != null && tombTime >= rs.updatedAt) return@forEach
                val mine = byKey[rs.key]
                if (mine == null || rs.updatedAt > mine.updatedAt) {
                    byKey[rs.key] = rs
                }
            }
            byKey.values.toList()
        } else {
            remotePayload.pluginSettings
        }

        if (scope == SyncScope.ALL) {
            return mergedLocal.copy(
                plugins = mergedPlugins,
                repos = mergedRepos,
                repoUpdatedAt = mergedRepoTimes,
                pluginSettings = mergedSettings,
            )
        }

        val history = if (scope.history) mergedLocal.history else remotePayload.history
        val bookmarks = if (scope.bookmarks) mergedLocal.bookmarks else remotePayload.bookmarks
        val watchedEpisodes = if (scope.history) mergedLocal.watchedEpisodes else remotePayload.watchedEpisodes
        val episodeProgress = if (scope.history) mergedLocal.episodeProgress else remotePayload.episodeProgress

        return mergedLocal.copy(
            isNewDevice = history.isEmpty() && bookmarks.isEmpty() && mergedPlugins.isEmpty() &&
                watchedEpisodes.isEmpty() && episodeProgress.isEmpty() && mergedSettings.isEmpty(),
            historyCount = if (scope.history) mergedLocal.historyCount else remotePayload.historyCount,
            newestHistoryTime = if (scope.history) mergedLocal.newestHistoryTime else remotePayload.newestHistoryTime,
            history = history,
            historyTombstones = if (scope.history) mergedLocal.historyTombstones else remotePayload.historyTombstones,
            watchedCount = if (scope.history) mergedLocal.watchedCount else remotePayload.watchedCount,
            watchedEpisodes = watchedEpisodes,
            episodeProgress = episodeProgress,
            watchedTombstones = if (scope.history) mergedLocal.watchedTombstones else remotePayload.watchedTombstones,
            bookmarkCount = if (scope.bookmarks) mergedLocal.bookmarkCount else remotePayload.bookmarkCount,
            newestBookmarkTime = if (scope.bookmarks) mergedLocal.newestBookmarkTime else remotePayload.newestBookmarkTime,
            bookmarks = bookmarks,
            bookmarkTombstones = if (scope.bookmarks) mergedLocal.bookmarkTombstones else remotePayload.bookmarkTombstones,
            plugins = mergedPlugins,
            repos = mergedRepos,
            pluginTombstones = if (scope.plugins) mergedLocal.pluginTombstones else remotePayload.pluginTombstones,
            repoTombstones = if (scope.plugins) mergedLocal.repoTombstones else remotePayload.repoTombstones,
            repoUpdatedAt = mergedRepoTimes,
            pluginSettings = mergedSettings,
            pluginSettingTombstones = if (scope.pluginSettings) {
                mergedLocal.pluginSettingTombstones
            } else {
                remotePayload.pluginSettingTombstones
            },
        )
    }

    private fun hasNoDeltaData(p: SyncPayload): Boolean =
        p.history.isEmpty() && p.bookmarks.isEmpty() && p.plugins.isEmpty() && p.repos.isEmpty() &&
            p.watchedEpisodes.isEmpty() && p.episodeProgress.isEmpty() && p.pluginSettings.isEmpty() &&
            p.historyTombstones.isEmpty() && p.bookmarkTombstones.isEmpty() &&
            p.watchedTombstones.isEmpty() && p.pluginTombstones.isEmpty() &&
            p.repoTombstones.isEmpty() && p.pluginSettingTombstones.isEmpty()

    private fun dataRowCount(p: SyncPayload): Int =
        p.history.size + p.bookmarks.size + p.plugins.size + p.repos.size +
            p.watchedEpisodes.size + p.episodeProgress.size + p.pluginSettings.size +
            p.historyTombstones.size + p.bookmarkTombstones.size +
            p.watchedTombstones.size + p.pluginTombstones.size + p.repoTombstones.size +
            p.pluginSettingTombstones.size

    /**
     * Retires pre-offline relics when a device reconnects after longer than the 180-day tombstone GC
     * window so deleted shows/bookmarks don't resurrect, while preserving anything updated offline.
     */
    internal fun injectZombieRelicTombstones(
        local: SyncPayload,
        remote: SyncPayload,
        knownHistoryIds: Set<Int>,
        knownBookmarkIds: Set<Int>,
        calHistoryTimes: Map<Int, Long>,
        calBookmarkTimes: Map<Int, Long>,
        lastSyncAt: Long,
        trustedNow: Long = SyncClock.nowUtcMs(),
    ): SyncPayload {
        if (lastSyncAt < SyncClock.MIN_SANE_EPOCH_MS ||
            (trustedNow - lastSyncAt) <= SyncClock.ZOMBIE_OFFLINE_THRESHOLD_MS
        ) {
            return remote
        }
        val remoteHistIds = remote.history.mapTo(HashSet()) { it.parentId }
        val remoteBmkIds = remote.bookmarks.mapTo(HashSet()) { it.id }

        val extraHistTombs = local.history.mapNotNull { row ->
            if (row.parentId in knownHistoryIds &&
                row.parentId !in remoteHistIds &&
                row.updateTime <= lastSyncAt &&
                (calHistoryTimes[row.parentId] ?: 0L) in 1L..lastSyncAt
            ) {
                Tombstone(row.parentId, trustedNow)
            } else {
                null
            }
        }
        val extraBmkTombs = local.bookmarks.mapNotNull { row ->
            if (row.id in knownBookmarkIds &&
                row.id !in remoteBmkIds &&
                row.bookmarkedTime <= lastSyncAt &&
                (calBookmarkTimes[row.id] ?: 0L) in 1L..lastSyncAt
            ) {
                Tombstone(row.id, trustedNow)
            } else {
                null
            }
        }
        if (extraHistTombs.isEmpty() && extraBmkTombs.isEmpty()) return remote
        return remote.copy(
            historyTombstones = remote.historyTombstones + extraHistTombs,
            bookmarkTombstones = remote.bookmarkTombstones + extraBmkTombs,
        )
    }

    /** Normalized content hash so device name, HLC counter, or heartbeat timestamps don't trigger redundant pushes. */
    fun contentDigest(payload: SyncPayload): String {
        val canonical = SyncWire.encode(
            payload.copy(
                device = "",
                isNewDevice = false,
                warnings = emptyList(),
                hlcTime = 0L,
                hlcLogical = 0,
                knownDevices = payload.knownDevices
                    .sortedBy { it.deviceId }
                    .map { it.copy(lastSeenAt = 0L) },
            )
        )
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
