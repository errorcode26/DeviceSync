package com.devicesync

import android.app.Activity
import android.content.Context
import android.provider.Settings
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.utils.DataStoreHelper
import java.net.NetworkInterface
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID

/**
 * GitHub Device Flow authentication + private repository (`cloudstream-devicesync-data`)
 * cloud sync. Uses ETag (`304 Not Modified`) checks and read-merge-write semantics so
 * multiple devices can sync asynchronously without spamming API limits or overwriting each other.
 */
object GitHubSync {

    val CLIENT_ID: String get() = BuildConfig.GITHUB_CLIENT_ID
    const val REPO_NAME = "cloudstream-devicesync-data"
    const val VERIFICATION_URL = "https://github.com/login/device"
    const val PAT_NEW_URL = "https://github.com/settings/tokens/new?description=CloudStream%20DeviceSync&scopes=repo"
    const val PAT_MANAGE_URL = "https://github.com/settings/tokens"

    val hasDeviceFlowClient: Boolean get() = CLIENT_ID.isNotBlank()

    /**
     * Builds a token-creation URL with a unique description (`CloudStream DeviceSync - <Device> (<tag>)`)
     * so creating a token on a second device never hits GitHub's "Description has already been taken" error.
     */
    fun patNewUrl(
        deviceName: String = "",
        tag: String = LocalTokenDropServer.generateSecret(4),
    ): String {
        val cleanedDev = deviceName.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(24)
        val cleanedTag = tag.trim().take(8).ifBlank { LocalTokenDropServer.generateSecret(4) }
        val desc = if (cleanedDev.isNotBlank()) {
            "CloudStream DeviceSync - $cleanedDev ($cleanedTag)"
        } else {
            "CloudStream DeviceSync ($cleanedTag)"
        }
        val encoded = URLEncoder.encode(desc, "UTF-8").replace("+", "%20")
        return "https://github.com/settings/tokens/new?description=$encoded&scopes=repo"
    }

    private const val PREFS = "devicesync_github"
    private const val PREFS_IDENTITY = "devicesync_identity"
    private const val KEY_TOKEN = "token"
    private const val KEY_USER = "username"
    private const val KEY_REPO = "repo_full_name"
    private const val KEY_AUTO_SYNC = "auto_sync"
    private const val KEY_AUTO_SYNC_PLUGINS = "auto_sync_plugins"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_CUSTOM_DEVICE_NAME = "custom_device_name"
    private const val KEY_LEGACY_DEVICE_ID = "legacy_device_id"
    private const val KEY_RATE_LIMIT_UNTIL = "rate_limit_until_ms"

    private class ConflictException(msg: String) : IllegalStateException(msg)
    private class NotFoundPushException(msg: String) : IllegalStateException(msg)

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
        val prefs = prefs(context)
        val token = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }
        val accountIdx = DataStoreHelper.selectedKeyIndex
        return AccountState(
            signedIn = token != null,
            username = prefs.getString(KEY_USER, null),
            repoFullName = prefs.getString(KEY_REPO, null),
            autoSync = prefs.getBoolean(KEY_AUTO_SYNC, true),
            lastSyncAt = prefs.getLong("last_sync_at_$accountIdx", 0L),
            autoSyncPlugins = prefs.getBoolean(KEY_AUTO_SYNC_PLUGINS, true),
            lastSyncError = prefs.getString("last_sync_error_$accountIdx", null),
        )
    }

    fun setAutoSync(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SYNC, enabled).apply()
    }

    fun setAutoSyncPlugins(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SYNC_PLUGINS, enabled).apply()
    }

    fun isSignedIn(context: Context): Boolean =
        !prefs(context).getString(KEY_TOKEN, null).isNullOrBlank()

    fun isAutoSyncEnabled(context: Context): Boolean =
        isSignedIn(context) && prefs(context).getBoolean(KEY_AUTO_SYNC, true)

    fun isAutoSyncPluginsEnabled(context: Context): Boolean =
        isAutoSyncEnabled(context) && prefs(context).getBoolean(KEY_AUTO_SYNC_PLUGINS, true)

    /**
     * Permanent per-device hardware hash (`h-...`) stored outside signed-out prefs so Sign-Out,
     * cache clears, and app reinstalls deduplicate cleanly without leaving ghost entries.
     */
    fun deviceId(context: Context): String {
        val idStore = identityPrefs(context)
        val existing = idStore.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }
        if (existing != null && existing.startsWith(DeviceRecord.HW_ID_PREFIX)) return existing

        val legacyStore = prefs(context)
        val oldId = existing ?: legacyStore.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }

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

        val edit = idStore.edit().putString(KEY_DEVICE_ID, resolved)
        if (oldId != null && oldId != resolved) {
            edit.putString(KEY_LEGACY_DEVICE_ID, oldId)
        }
        edit.apply()
        if (legacyStore.contains(KEY_DEVICE_ID)) {
            legacyStore.edit().remove(KEY_DEVICE_ID).apply()
        }
        return resolved
    }

    private fun hardwareFingerprint(context: Context): String? {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.trim()?.takeIf {
            it.isNotBlank() && !it.equals("9774d56d682e549c", ignoreCase = true)
        }
        if (androidId != null) return "aid:$androidId"

        val mac = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList()
                .orEmpty()
                .filter { !it.isLoopback }
                .mapNotNull { iface ->
                    val bytes = runCatching { iface.hardwareAddress }.getOrNull() ?: return@mapNotNull null
                    val hex = bytes.joinToString(":") { "%02x".format(it) }
                    hex.takeIf { hex.isNotBlank() && hex != "02:00:00:00:00:00" && hex != "00:00:00:00:00:00" }
                }
                .minOrNull()
        }.getOrNull()
        return mac?.let { "mac:$it" }
    }

    fun customDeviceName(context: Context): String =
        identityPrefs(context).getString(KEY_CUSTOM_DEVICE_NAME, null)?.trim().orEmpty()

    fun setCustomDeviceName(context: Context, name: String) {
        val cleaned = name.trim().take(28)
        val edit = identityPrefs(context).edit()
        if (cleaned.isBlank()) edit.remove(KEY_CUSTOM_DEVICE_NAME)
        else edit.putString(KEY_CUSTOM_DEVICE_NAME, cleaned)
        edit.apply()
        SyncSession.customDeviceName = cleaned.ifBlank { null }
    }

    fun deviceName(context: Context): String {
        val custom = customDeviceName(context)
        SyncSession.customDeviceName = custom.ifBlank { null }
        return custom.ifBlank { SyncSession.modelName }
    }

    private fun legacyDeviceIds(context: Context): Set<String> =
        identityPrefs(context).getString(KEY_LEGACY_DEVICE_ID, null)
            ?.takeIf { it.isNotBlank() }
            ?.let { setOf(it) }
            ?: emptySet()

    fun currentUsername(context: Context): String? =
        prefs(context).getString(KEY_USER, null)?.takeIf { it.isNotBlank() }

    fun rateLimitedUntilMs(context: Context): Long =
        prefs(context).getLong(KEY_RATE_LIMIT_UNTIL, 0L)

    fun localProfiles(context: Context): List<ProfileSyncInfo> {
        val store = prefs(context)
        val accounts = runCatching { DataStoreHelper.getAccounts(context) }.getOrElse { emptyList() }
        if (accounts.isEmpty()) {
            val idx = runCatching { DataStoreHelper.selectedKeyIndex }.getOrDefault(0).coerceAtLeast(0)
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

    /** Switches the active CloudStream profile safely without popping external toasts. */
    fun switchProfile(context: Context, targetIndex: Int): Boolean {
        val accounts = runCatching { DataStoreHelper.getAccounts(context) }.getOrElse { emptyList() }
        val target = accounts.firstOrNull { it.keyIndex == targetIndex } ?: return false
        return runCatching {
            AutoSync.suppressChanges {
                DataStoreHelper.setAccount(target, false)
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Explicitly syncs all local CloudStream profiles in one foreground pass while holding
     * [syncLock], restoring the originally active profile index afterward cleanly.
     */
    fun syncAllProfiles(
        context: Context,
        activity: Activity?,
        scope: SyncScope,
        onProgress: (String, Float) -> Unit = { _, _ -> },
    ): SyncResult = synchronized(syncLock) {
        val started = System.currentTimeMillis()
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

        val originalIdx = runCatching { DataStoreHelper.selectedKeyIndex }.getOrDefault(0)
        var totalHistAdd = 0
        var totalHistUpd = 0
        var totalHistDel = 0
        var totalBmkAdd = 0
        var totalBmkUpd = 0
        var totalBmkDel = 0
        var totalPlug = 0
        var totalRepo = 0
        var totalWatchAdd = 0
        var totalWatchDel = 0
        var totalProg = 0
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
                    totalHistAdd += res.historyAdded
                    totalHistUpd += res.historyUpdated
                    totalHistDel += res.historyDeleted
                    totalBmkAdd += res.bookmarksAdded
                    totalBmkUpd += res.bookmarksUpdated
                    totalBmkDel += res.bookmarksDeleted
                    totalPlug += res.pluginsInstalled
                    totalRepo += res.reposAdded
                    totalWatchAdd += res.watchedAdded
                    totalWatchDel += res.watchedDeleted
                    totalProg += res.progressUpdated
                    if (!res.ok && !res.message.isNullOrBlank()) {
                        errors += "${prof.name}: ${res.message}"
                    }
                    res.errors.forEach { errors += "${prof.name}: $it" }
                }
            } finally {
                DataStoreHelper.selectedKeyIndex = originalIdx
            }
        }

        val totalChanges = totalHistAdd + totalHistUpd + totalHistDel +
            totalBmkAdd + totalBmkUpd + totalBmkDel +
            totalPlug + totalRepo + totalWatchAdd + totalWatchDel + totalProg
        if (totalChanges > 0) {
            AutoSync.suppressChanges {
                activity?.runOnUiThread { SyncData.refreshApp() }
                    ?: runCatching { SyncData.refreshApp() }
            }
        }

        val okCount = profiles.size - errors.size.coerceAtMost(profiles.size)
        return SyncResult(
            ok = errors.isEmpty() || okCount > 0,
            message = "Synced ${profiles.size} profiles (${profiles.joinToString(", ") { it.name }}).",
            durationMs = System.currentTimeMillis() - started,
            historyAdded = totalHistAdd,
            historyUpdated = totalHistUpd,
            historyDeleted = totalHistDel,
            bookmarksAdded = totalBmkAdd,
            bookmarksUpdated = totalBmkUpd,
            bookmarksDeleted = totalBmkDel,
            pluginsInstalled = totalPlug,
            reposAdded = totalRepo,
            errors = errors,
            watchedAdded = totalWatchAdd,
            watchedDeleted = totalWatchDel,
            progressUpdated = totalProg,
        )
    }

    fun signOut(context: Context) {
        val store = prefs(context)
        val auto = store.getBoolean(KEY_AUTO_SYNC, true)
        val autoPlugins = store.getBoolean(KEY_AUTO_SYNC_PLUGINS, true)
        store.edit()
            .clear()
            .putBoolean(KEY_AUTO_SYNC, auto)
            .putBoolean(KEY_AUTO_SYNC_PLUGINS, autoPlugins)
            .apply()
    }

    // ------------------------------------------------------------------ auth

    fun startDeviceFlow(
        authBaseUrl: String = "https://github.com",
    ): Result<DeviceFlowSession> {
        val clientId = CLIENT_ID
        if (clientId.isBlank()) {
            return Result.failure(
                IllegalStateException(
                    "Quick GitHub login is not configured in this build. Use Sign in with Personal Token below."
                )
            )
        }
        val body = GitHubJson.objString(
            listOf(
                "client_id" to clientId,
                "scope" to "repo",
            )
        )
        val res = SyncHttp.apiRequest(
            url = "$authBaseUrl/login/device/code",
            method = "POST",
            jsonBody = body,
            headers = mapOf(
                "Accept" to "application/json",
                "User-Agent" to "DeviceSync-CloudStream",
            ),
            timeoutMs = 10_000,
        )
        if (!res.ok || res.body == null) {
            return Result.failure(
                IllegalStateException(
                    if (res.code == 403 || res.code == 429) {
                        "GitHub quick-login is busy right now (${res.code}). Tap Create GitHub Token below for instant sign-in."
                    } else {
                        githubError(res, "Could not reach GitHub login.")
                    }
                )
            )
        }
        val json = GitHubJson.parseObject(res.body)
            ?: return Result.failure(IllegalStateException("Unexpected response from GitHub."))
        val err = GitHubJson.str(json, "error")
        if (err != null) {
            val desc = GitHubJson.str(json, "error_description") ?: err
            return Result.failure(
                IllegalStateException(
                    if (err == "slow_down" || err.contains("limit", ignoreCase = true)) {
                        "GitHub quick-login is busy right now ($err). Tap Create GitHub Token below."
                    } else {
                        desc
                    }
                )
            )
        }
        val deviceCode = GitHubJson.str(json, "device_code")
        val userCode = GitHubJson.str(json, "user_code")
        val uri = GitHubJson.str(json, "verification_uri") ?: VERIFICATION_URL
        val uriComplete = GitHubJson.str(json, "verification_uri_complete")?.takeIf { it.isNotBlank() }
        val expires = GitHubJson.long(json, "expires_in")?.toInt() ?: 900
        val interval = GitHubJson.long(json, "interval")?.toInt() ?: 5
        if (deviceCode.isNullOrBlank() || userCode.isNullOrBlank()) {
            return Result.failure(IllegalStateException("Missing device code from GitHub."))
        }
        return Result.success(
            DeviceFlowSession(
                deviceCode = deviceCode,
                userCode = userCode,
                verificationUri = uri,
                expiresInSeconds = expires,
                intervalSeconds = interval.coerceAtLeast(5),
                verificationUriComplete = uriComplete,
            )
        )
    }

    fun pollDeviceFlow(
        context: Context,
        session: DeviceFlowSession,
        authBaseUrl: String = "https://github.com",
        apiBaseUrl: String = "https://api.github.com",
    ): AuthPollResult {
        val clientId = CLIENT_ID
        if (clientId.isBlank()) {
            return AuthPollResult.Failed("Quick GitHub login is not configured in this build.")
        }
        val body = GitHubJson.objString(
            listOf(
                "client_id" to clientId,
                "device_code" to session.deviceCode,
                "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
            )
        )
        val res = SyncHttp.apiRequest(
            url = "$authBaseUrl/login/oauth/access_token",
            method = "POST",
            jsonBody = body,
            headers = mapOf(
                "Accept" to "application/json",
                "User-Agent" to "DeviceSync-CloudStream",
            ),
            timeoutMs = 10_000,
        )
        val raw = res.body ?: return AuthPollResult.Failed(res.reason() ?: "Network error")
        val json = GitHubJson.parseObject(raw)
            ?: return AuthPollResult.Failed("Unexpected GitHub response")

        val token = GitHubJson.str(json, "access_token")
        if (!token.isNullOrBlank()) {
            return verifyAndSaveToken(context, token, apiBaseUrl)
        }

        return when (val err = GitHubJson.str(json, "error")) {
            "authorization_pending" -> AuthPollResult.Pending
            "slow_down" -> AuthPollResult.SlowDown(
                GitHubJson.long(json, "interval")?.toInt() ?: (session.intervalSeconds + 5)
            )
            "expired_token" -> AuthPollResult.Failed("Code expired. Tap Sign in again.")
            "access_denied" -> AuthPollResult.Failed("Authorization was cancelled.")
            else -> AuthPollResult.Failed(GitHubJson.str(json, "error_description") ?: err ?: "Login failed")
        }
    }

    fun verifyAndSaveToken(
        context: Context,
        token: String,
        apiBaseUrl: String = "https://api.github.com",
    ): AuthPollResult {
        val cleaned = token.trim()
        if (cleaned.isBlank()) return AuthPollResult.Failed("Token cannot be empty.")

        val userRes = apiGet("$apiBaseUrl/user", cleaned)
        if (!userRes.ok || userRes.body == null) {
            return AuthPollResult.Failed(
                if (userRes.code == 401) "Invalid GitHub token."
                else githubError(userRes, "Could not verify GitHub account.")
            )
        }
        val userJson = GitHubJson.parseObject(userRes.body)
        val login = GitHubJson.str(userJson, "login")
            ?.takeIf { it.isNotBlank() }
            ?: return AuthPollResult.Failed("Could not read GitHub username.")

        val scopesHeader = userRes.oauthScopes
        if (scopesHeader != null) {
            val scopes = scopesHeader.split(',').map { it.trim() }
            if ("repo" !in scopes) {
                return AuthPollResult.Failed("Token is missing the 'repo' scope. Create a token with 'repo' checked.")
            }
        }

        val store = prefs(context)
        val prevUser = store.getString(KEY_USER, null)
        val editor = store.edit()
        if (prevUser != null && !prevUser.equals(login, ignoreCase = true)) {
            val auto = store.getBoolean(KEY_AUTO_SYNC, true)
            val autoPlugins = store.getBoolean(KEY_AUTO_SYNC_PLUGINS, true)
            editor.clear()
                .putBoolean(KEY_AUTO_SYNC, auto)
                .putBoolean(KEY_AUTO_SYNC_PLUGINS, autoPlugins)
        }
        editor.putString(KEY_TOKEN, cleaned)
            .putString(KEY_USER, login)
            .apply()

        return AuthPollResult.Authorized(login, cleaned)
    }

    // -------------------------------------------------------------- repo / io

    fun ensurePrivateRepo(
        context: Context,
        token: String,
        username: String,
        apiBaseUrl: String = "https://api.github.com",
        allowCached: Boolean = false,
    ): Result<String> {
        val canonical = "$username/$REPO_NAME"
        val cached = prefs(context).getString(KEY_REPO, null)
        if (allowCached && cached.equals(canonical, ignoreCase = true)) {
            return Result.success(cached!!)
        }
        val target = if (cached.equals(canonical, ignoreCase = true)) cached!! else canonical

        val check = apiGet("$apiBaseUrl/repos/$target", token)
        if (check.ok) {
            val json = check.body?.let { GitHubJson.parseObject(it) }
            if (GitHubJson.bool(json, "private") == false) {
                return Result.failure(
                    IllegalStateException("Existing repo $target is public; refusing to upload sync data.")
                )
            }
            prefs(context).edit().putString(KEY_REPO, target).apply()
            return Result.success(target)
        }
        if (check.code != 404) {
            return Result.failure(IllegalStateException(githubError(check, "Could not access $target")))
        }

        val createBody = GitHubJson.objString(
            listOf(
                "name" to REPO_NAME,
                "description" to "Private sync store for CloudStream DeviceSync",
                "private" to true,
                "auto_init" to true,
            )
        )
        val create = SyncHttp.apiRequest(
            url = "$apiBaseUrl/user/repos",
            method = "POST",
            jsonBody = createBody,
            headers = authHeaders(token),
            timeoutMs = 15_000,
        )
        if (create.code == 422) {
            // Repo already exists under this user (e.g. another device created it first); verify it is private.
            val verify = apiGet("$apiBaseUrl/repos/$canonical", token)
            if (verify.ok) {
                val json = verify.body?.let { GitHubJson.parseObject(it) }
                if (GitHubJson.bool(json, "private") == false) {
                    return Result.failure(
                        IllegalStateException("Existing repo $canonical is public; refusing to upload sync data.")
                    )
                }
                prefs(context).edit().putString(KEY_REPO, canonical).apply()
                return Result.success(canonical)
            }
        }
        if (!create.ok) {
            return Result.failure(
                IllegalStateException(githubError(create, "Could not create private repo $REPO_NAME"))
            )
        }
        val createdName = create.body
            ?.let { GitHubJson.parseObject(it) }
            ?.let { GitHubJson.str(it, "full_name") }
            ?: canonical
        prefs(context).edit().putString(KEY_REPO, createdName).apply()
        return Result.success(createdName)
    }

    fun fetchProfileFile(
        context: Context,
        token: String,
        repoFullName: String,
        accountIndex: Int,
        useEtag: Boolean,
        apiBaseUrl: String = "https://api.github.com",
    ): Result<RemoteSnapshot> {
        val prefs = prefs(context)
        val path = profileFilePath(accountIndex)
        val headers = authHeaders(token).toMutableMap()
        if (useEtag) {
            prefs.getString("etag_$accountIndex", null)?.let { headers["If-None-Match"] = it }
        }

        val res = SyncHttp.apiRequest(
            url = "$apiBaseUrl/repos/$repoFullName/contents/$path",
            method = "GET",
            headers = headers,
            timeoutMs = 12_000,
        )

        if (res.code == 403 || res.code == 429) {
            recordRateLimit(context, res)
        }

        if (res.code == 304) {
            clearRateLimit(context)
            val cachedWire = prefs.getString("cached_wire_$accountIndex", null)
            val cachedSha = prefs.getString("cached_sha_$accountIndex", null)
            val cachedPayload = cachedWire?.let { SyncWire.decode(it) }
            if (cachedPayload == null) {
                // Self-heal missing or corrupted local ETag cache by forcing a fresh fetch.
                clearCache(context, accountIndex)
                return fetchProfileFile(context, token, repoFullName, accountIndex, useEtag = false, apiBaseUrl = apiBaseUrl)
            }
            return Result.success(
                RemoteSnapshot(
                    payload = cachedPayload,
                    sha = cachedSha,
                    etag = prefs.getString("etag_$accountIndex", null),
                    rawWire = cachedWire,
                    notModified = true,
                )
            )
        }

        if (res.code == 404) {
            clearRateLimit(context)
            return Result.success(RemoteSnapshot(payload = null, sha = null, etag = null, rawWire = null))
        }

        if (!res.ok || res.body == null) {
            return Result.failure(IllegalStateException(githubError(res, "Could not fetch cloud data (${res.code})")))
        }
        clearRateLimit(context)

        val json = GitHubJson.parseObject(res.body)
            ?: return Result.failure(IllegalStateException("Malformed GitHub response"))
        val sha = GitHubJson.str(json, "sha")
        val contentB64 = GitHubJson.str(json, "content").orEmpty()
        val wire = runCatching { Base64Codec.decode(contentB64).toString(Charsets.UTF_8) }.getOrNull()
        val strictPayload = wire?.let { SyncWire.decode(it) }

        if (strictPayload == null) {
            // Remote file exists (has SHA) but header or encoding was damaged; salvage valid rows.
            prefs.edit()
                .remove("etag_$accountIndex")
                .remove("cached_wire_$accountIndex")
                .apply()
            val salvaged = wire?.let { SyncWire.decodeLenient(it, fallbackAccountIndex = accountIndex) }
                ?: fallbackBackupPayload(prefs, accountIndex)
            return Result.success(
                RemoteSnapshot(
                    payload = salvaged,
                    sha = sha,
                    etag = null,
                    rawWire = wire,
                    corrupted = true,
                )
            )
        }

        prefs.edit()
            .putString("etag_$accountIndex", res.etag)
            .putString("cached_sha_$accountIndex", sha)
            .putString("cached_wire_$accountIndex", wire)
            .apply()

        return Result.success(
            RemoteSnapshot(
                payload = strictPayload,
                sha = sha,
                etag = res.etag,
                rawWire = wire,
                corrupted = strictPayload.warnings.isNotEmpty(),
            )
        )
    }

    fun putProfileFile(
        context: Context,
        token: String,
        repoFullName: String,
        accountIndex: Int,
        wireText: String,
        previousSha: String?,
        apiBaseUrl: String = "https://api.github.com",
    ): Result<String?> {
        val path = profileFilePath(accountIndex)
        val fields = mutableListOf<Pair<String, Any?>>(
            "message" to "sync: update profile $accountIndex",
            "content" to Base64Codec.encode(wireText.toByteArray(Charsets.UTF_8)),
        )
        if (!previousSha.isNullOrBlank()) {
            fields.add("sha" to previousSha)
        }
        val res = SyncHttp.apiRequest(
            url = "$apiBaseUrl/repos/$repoFullName/contents/$path",
            method = "PUT",
            jsonBody = GitHubJson.objString(fields),
            headers = authHeaders(token),
            timeoutMs = 15_000,
        )
        if (!res.ok) {
            if (res.code == 403 || res.code == 429) {
                recordRateLimit(context, res)
            }
            if (res.code == 404) {
                return Result.failure(NotFoundPushException(githubError(res, "Repository not ready (404)")))
            }
            if (res.code == 409 || res.code == 422) {
                return Result.failure(ConflictException(githubError(res, "Cloud file changed concurrently (${res.code})")))
            }
            return Result.failure(IllegalStateException(githubError(res, "GitHub upload failed (${res.code})")))
        }
        clearRateLimit(context)
        val json = res.body?.let { GitHubJson.parseObject(it) }
        val newSha = GitHubJson.str(GitHubJson.obj(json, "content"), "sha")
        prefs(context).edit()
            .remove("etag_$accountIndex")
            .putString("cached_sha_$accountIndex", newSha)
            .putString("cached_wire_$accountIndex", wireText)
            .apply()
        return Result.success(newSha)
    }

    // -------------------------------------------------------------- preview & sync

    fun fetchPreview(context: Context): Result<SyncPreview?> {
        val prefs = prefs(context)
        val token = prefs.getString(KEY_TOKEN, null)
            ?: return Result.failure(IllegalStateException("Not signed in to GitHub."))
        val user = prefs.getString(KEY_USER, null)
            ?: return Result.failure(IllegalStateException("Missing GitHub username."))
        val repo = ensurePrivateRepo(context, token, user).getOrElse { return Result.failure(it) }
        val accountIdx = DataStoreHelper.selectedKeyIndex
        val remote = fetchProfileFile(context, token, repo, accountIdx, useEtag = false)
            .getOrElse { return Result.failure(it) }
        if (remote.corrupted && remote.payload == null) {
            return Result.failure(IllegalStateException("Cloud backup is corrupted. Tap Auto-fix & Sync to repair."))
        }
        val local = SyncData.manifest(deviceName(context))
        return Result.success(remote.payload?.let { SyncPreview.from(local, it) })
    }

    /**
     * Clears cached ETags/digests, verifies the repo, salvages intact data across cloud/backups,
     * merges using timestamp rules, and rewrites a clean canonical snapshot.
     */
    fun repairAndSync(
        context: Context,
        activity: Activity?,
        scope: SyncScope = SyncScope.ALL,
        onProgress: (String, Float) -> Unit = { _, _ -> },
    ): SyncResult {
        val accountIdx = DataStoreHelper.selectedKeyIndex
        clearCache(context, accountIdx)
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
        val started = System.currentTimeMillis()
        val errors = mutableListOf<String>()

        fun fail(msg: String): SyncResult {
            val idx = DataStoreHelper.selectedKeyIndex
            prefs(context).edit()
                .putString("last_sync_error_$idx", msg)
                // Drop fast-path cache if a sync died mid-flight so next run re-checks cleanly.
                .remove("last_local_digest_$idx")
                .remove("last_quick_sig_$idx")
                .apply()
            return SyncResult(
                ok = false,
                message = msg,
                durationMs = System.currentTimeMillis() - started,
                errors = errors.toList(),
            )
        }

        if (!scope.any) return fail("Pick at least one thing to sync.")
        if (isBackground && System.currentTimeMillis() < rateLimitedUntilMs(context)) {
            return SyncResult(ok = false, message = "Waiting for GitHub rate-limit cooldown.", durationMs = System.currentTimeMillis() - started)
        }

        val prefs = prefs(context)
        val token = prefs.getString(KEY_TOKEN, null) ?: return fail("Not signed in to GitHub.")
        val user = prefs.getString(KEY_USER, null) ?: return fail("Missing GitHub username.")
        val devId = deviceId(context)
        val currentDevName = deviceName(context)
        val legacyIds = legacyDeviceIds(context)
        val accountIdx = DataStoreHelper.selectedKeyIndex
        val ledger = SyncLedger(context)

        try {
            onProgress(if (repairMode) "Repairing database..." else "Checking private GitHub repo...", 0.1f)
            var usedCachedRepo = isBackground && !repairMode
            var repo = ensurePrivateRepo(context, token, user, allowCached = usedCachedRepo)
                .getOrElse { return fail(it.message ?: "Could not access private repo.") }

            onProgress("Checking cloud snapshot...", 0.25f)
            val quickSig = if (isBackground && direction == SyncDirection.BOTH && !repairMode) {
                SyncData.quickSignature()
            } else ""

            var remote = fetchProfileFile(
                context,
                token,
                repo,
                accountIdx,
                useEtag = isBackground && direction == SyncDirection.BOTH && !repairMode,
            ).getOrElse {
                if (it.message?.contains("(401)") == true) {
                    signOut(context)
                }
                return fail(it.message ?: "Could not reach GitHub.")
            }

            if (usedCachedRepo && remote.payload == null && remote.sha == null && !remote.notModified) {
                // Verify/create the canonical private repo only on a genuine 404 miss so cached 304 polls cost 1 request.
                repo = ensurePrivateRepo(context, token, user, allowCached = false)
                    .getOrElse { return fail(it.message ?: "Could not access private repo.") }
                usedCachedRepo = false
            }

            val lastQuickSig = prefs.getString("last_quick_sig_$accountIdx", null)
            val remoteDevices = remote.payload?.knownDevices.orEmpty()
            val hasStaleLegacyGhosts = remoteDevices.any {
                !it.deviceId.startsWith(DeviceRecord.HW_ID_PREFIX) &&
                    (it.deviceName.equals(currentDevName, ignoreCase = true) ||
                        it.deviceId in legacyIds)
            }
            val devRegistered = !hasStaleLegacyGhosts && remoteDevices.any {
                it.deviceId == devId && it.accountIndex == accountIdx && it.deviceName == currentDevName
            }
            val dbDamaged = remote.corrupted || (remote.payload?.warnings?.isNotEmpty() == true) || repairMode
            if (!dbDamaged &&
                isBackground &&
                direction == SyncDirection.BOTH &&
                remote.notModified &&
                devRegistered &&
                quickSig.isNotBlank() &&
                quickSig == lastQuickSig
            ) {
                prefs.edit()
                    .putLong("last_sync_at_$accountIdx", System.currentTimeMillis())
                    .remove("last_sync_error_$accountIdx")
                    .apply()
                AutoSync.recordSuccess()
                return SyncResult(ok = true, durationMs = System.currentTimeMillis() - started)
            }

            SyncEngine.prepareLocal(ledger)
            val localBefore = SyncData.snapshot(SyncScope.ALL, currentDevName, ledger)
            val localFingerprint = contentDigest(localBefore)

            val lastLocalDigest = prefs.getString("last_local_digest_$accountIdx", null)
                ?: prefs.getString("last_digest_$accountIdx", null)
            if (!dbDamaged &&
                isBackground &&
                direction == SyncDirection.BOTH &&
                remote.notModified &&
                devRegistered &&
                localFingerprint == lastLocalDigest
            ) {
                prefs.edit()
                    .putLong("last_sync_at_$accountIdx", System.currentTimeMillis())
                    .putString("last_quick_sig_$accountIdx", quickSig)
                    .remove("last_sync_error_$accountIdx")
                    .apply()
                AutoSync.recordSuccess()
                return SyncResult(ok = true, durationMs = System.currentTimeMillis() - started)
            }

            var historyAdded = 0
            var historyUpdated = 0
            var historyDeleted = 0
            var bookmarksAdded = 0
            var bookmarksUpdated = 0
            var bookmarksDeleted = 0
            var reposAdded = 0
            var reposDeleted = 0
            var pluginsInstalled = 0
            var pluginsDeleted = 0
            var watchedAdded = 0
            var watchedDeleted = 0
            var progressUpdated = 0

            val remotePayload = remote.payload
            if (direction == SyncDirection.PULL_ONLY && remotePayload == null) {
                return fail(
                    if (remote.corrupted) "Cloud backup is corrupted. Tap Auto-fix & Sync to repair."
                    else "Nothing uploaded to GitHub yet for this profile."
                )
            }

            if (direction != SyncDirection.PUSH_ONLY && remotePayload != null) {
                onProgress(
                    when {
                        repairMode || remote.corrupted -> "Recovering & merging data..."
                        direction == SyncDirection.PULL_ONLY -> "Applying cloud changes..."
                        else -> "Merging cloud changes..."
                    },
                    0.45f,
                )
                val plan = MergePlanner.plan(localBefore, remotePayload.filtered(scope))
                if (!plan.isEmpty) {
                    // Save a pre-merge local rollback copy before mutating local prefs.
                    prefs.edit().putString("backup_wire_$accountIdx", SyncWire.encode(localBefore)).apply()
                }
                val outcome = try {
                    AutoSync.suppressChanges { SyncData.apply(plan) }
                } catch (applyError: Throwable) {
                    // Attempt automatic rollback/merge from saved local backup if apply threw mid-write.
                    rollbackFromBackup(prefs, accountIdx, ledger)
                    return fail("Recovered local data after write error: ${applyError.message ?: "unknown"}")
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

                if (scope.plugins) {
                    val repoResult = AutoSync.suppressChanges { SyncData.addRepositories(plan.reposToAdd) }
                    reposAdded = repoResult.first
                    errors += repoResult.second

                    val repoDelResult = AutoSync.suppressChanges { SyncData.removeRepositories(context, plan.reposToDelete) }
                    reposDeleted = repoDelResult.first
                    errors += repoDelResult.second

                    val pluginDelResult = AutoSync.suppressChanges { SyncData.deleteCloudPlugins(plan.pluginsToDelete) }
                    pluginsDeleted = pluginDelResult.first
                    errors += pluginDelResult.second
                }

                val hostActivity = (activity ?: CommonActivity.activity ?: DeviceSyncPlugin.currentActivity)
                    ?.takeIf { !it.isDestroyed && !it.isFinishing }
                if (scope.plugins && plan.pluginsToInstall.isNotEmpty() && hostActivity != null) {
                    val pluginResult = AutoSync.suppressChanges {
                        SyncData.installCloudPlugins(
                            activity = hostActivity,
                            plugins = plan.pluginsToInstall,
                            suppressLocalSkips = isBackground,
                        ) { name, idx, total ->
                            onProgress("Installing $name...", 0.5f + 0.3f * idx / total.coerceAtLeast(1))
                        }
                    }
                    pluginsInstalled = pluginResult.first
                    errors += pluginResult.second
                }

                // Commit after disk installs & uninstalls settle so we keep remote install times and don't forget failed downloads.
                SyncEngine.commitMerge(ledger, plan)
            } else {
                SyncEngine.commitLocalSnapshot(ledger)
            }

            val mergedLocal = SyncData.snapshot(SyncScope.ALL, currentDevName, ledger)
            val localAfterDigest = contentDigest(mergedLocal)
            val localDevice = DeviceRecord(
                deviceId = devId,
                deviceName = currentDevName,
                accountIndex = accountIdx,
                accountName = SyncData.currentAccountName(),
                lastSeenAt = System.currentTimeMillis(),
            )
            val outgoingPayload = buildOutgoingPayload(mergedLocal, remotePayload, scope)
                .withMergedDevice(
                    localDevice = localDevice,
                    remoteDevices = remotePayload?.knownDevices.orEmpty(),
                    excludeIds = legacyIds,
                    resetLegacy = repairMode,
                )
                .reconciledCounts()
            val outgoingDigest = contentDigest(outgoingPayload)
            val remoteDigest = remotePayload?.let { contentDigest(it) }

            var pushed = false
            val needsPush = direction != SyncDirection.PULL_ONLY &&
                (remotePayload == null || outgoingDigest != remoteDigest || dbDamaged || hasStaleLegacyGhosts)
            if (needsPush) {
                onProgress(
                    if (direction == SyncDirection.PUSH_ONLY) "Pushing snapshot to GitHub..." else "Uploading clean snapshot...",
                    0.86f,
                )
                var pushResult = putProfileFile(
                    context,
                    token,
                    repo,
                    accountIdx,
                    SyncWire.encode(outgoingPayload),
                    remote.sha,
                )
                var attempts = 0
                while (pushResult.isFailure && attempts < 3) {
                    val err = pushResult.exceptionOrNull()
                    if (err !is ConflictException && err !is NotFoundPushException) break
                    attempts++
                    if (err is NotFoundPushException) {
                        runCatching { Thread.sleep(1_000) }
                        repo = ensurePrivateRepo(context, token, user, allowCached = false)
                            .getOrElse { return fail(it.message ?: "Could not verify private repo.") }
                    }
                    // Two devices pushed around the same time: re-fetch and re-merge, keeping any fresh local deletes.
                    remote = fetchProfileFile(context, token, repo, accountIdx, useEtag = false)
                        .getOrElse { return fail(it.message ?: "Retry failed") }
                    SyncEngine.prepareLocal(ledger)
                    val retryLocal = SyncData.snapshot(SyncScope.ALL, currentDevName, ledger)
                    if (direction != SyncDirection.PUSH_ONLY) {
                        remote.payload?.let { latestRemote ->
                            val retryPlan = MergePlanner.plan(retryLocal, latestRemote.filtered(scope))
                            AutoSync.suppressChanges { SyncData.apply(retryPlan) }
                            if (scope.plugins) {
                                val retryRepoAdd = AutoSync.suppressChanges { SyncData.addRepositories(retryPlan.reposToAdd) }
                                reposAdded += retryRepoAdd.first
                                errors += retryRepoAdd.second
                                val retryRepoDel = AutoSync.suppressChanges { SyncData.removeRepositories(context, retryPlan.reposToDelete) }
                                reposDeleted += retryRepoDel.first
                                errors += retryRepoDel.second
                                val retryPlugDel = AutoSync.suppressChanges { SyncData.deleteCloudPlugins(retryPlan.pluginsToDelete) }
                                pluginsDeleted += retryPlugDel.first
                                errors += retryPlugDel.second
                            }
                            SyncEngine.commitMerge(ledger, retryPlan)
                        }
                    }
                    val retrySnapshot = SyncData.snapshot(SyncScope.ALL, currentDevName, ledger)
                    val retryDevice = localDevice.copy(lastSeenAt = System.currentTimeMillis())
                    val finalPayload = buildOutgoingPayload(retrySnapshot, remote.payload, scope)
                        .withMergedDevice(
                            localDevice = retryDevice,
                            remoteDevices = remote.payload?.knownDevices.orEmpty(),
                            excludeIds = legacyIds,
                            resetLegacy = repairMode,
                        )
                        .reconciledCounts()
                    pushResult = putProfileFile(
                        context,
                        token,
                        repo,
                        accountIdx,
                        SyncWire.encode(finalPayload),
                        remote.sha,
                    )
                }
                pushResult.getOrElse { return fail(it.message ?: "Could not upload cloud snapshot.") }
                pushed = true
                if (legacyIds.isNotEmpty()) {
                    identityPrefs(context).edit().remove(KEY_LEGACY_DEVICE_ID).apply()
                }
            }

            val localPluginVersions = mergedLocal.plugins.associate { it.internalName to it.version }
            val localRepoSet = mergedLocal.repos.toSet()
            val pendingRemoteInstall = remotePayload != null && direction != SyncDirection.PUSH_ONLY && scope.plugins &&
                (outgoingPayload.plugins.any { op -> (localPluginVersions[op.internalName] ?: -1) < op.version } ||
                    outgoingPayload.repos.any { it !in localRepoSet })
            val hasPendingWork = errors.isNotEmpty() || pendingRemoteInstall

            prefs.edit().apply {
                if (hasPendingWork) {
                    // Something didn't finish (flaky Wi-Fi or background run with no Activity); keep re-trying next sync.
                    remove("last_local_digest_$accountIdx")
                    remove("last_quick_sig_$accountIdx")
                } else {
                    putString("last_local_digest_$accountIdx", localAfterDigest)
                    putString("last_quick_sig_$accountIdx", SyncData.quickSignature())
                }
                putString("last_digest_$accountIdx", outgoingDigest)
                putLong("last_sync_at_$accountIdx", System.currentTimeMillis())
                remove("last_sync_error_$accountIdx")
            }.apply()

            if (pushed) {
                CloudNudge.sendAsync(user, accountIdx, devId)
            }

            val localChanges = historyAdded + historyUpdated + historyDeleted +
                bookmarksAdded + bookmarksUpdated + bookmarksDeleted +
                pluginsInstalled + pluginsDeleted + reposAdded + reposDeleted +
                watchedAdded + watchedDeleted + progressUpdated
            if (localChanges > 0 && !suppressUiRefresh) {
                AutoSync.suppressChanges {
                    activity?.runOnUiThread { SyncData.refreshApp() }
                        ?: runCatching { SyncData.refreshApp() }
                }
            }
            AutoSync.recordSuccess()

            val note = when {
                dbDamaged && pushed ->
                    "Repaired database and merged cleanly."
                direction == SyncDirection.PULL_ONLY && localChanges == 0 ->
                    "This device already matches GitHub."
                direction == SyncDirection.PULL_ONLY ->
                    "Downloaded updates from GitHub."
                direction == SyncDirection.PUSH_ONLY && pushed ->
                    "Uploaded snapshot to GitHub (${outgoingPayload.historyCount} history, ${outgoingPayload.watchedCount} watched, ${outgoingPayload.bookmarkCount} bookmarks, ${outgoingPayload.plugins.size} plugins)."
                direction == SyncDirection.PUSH_ONLY ->
                    "GitHub already matches this device."
                else -> null
            }

            onProgress("Finishing...", 0.98f)
            return SyncResult(
                ok = true,
                message = note,
                durationMs = System.currentTimeMillis() - started,
                historyAdded = historyAdded,
                historyUpdated = historyUpdated,
                historyDeleted = historyDeleted,
                bookmarksAdded = bookmarksAdded,
                bookmarksUpdated = bookmarksUpdated,
                bookmarksDeleted = bookmarksDeleted,
                pluginsInstalled = pluginsInstalled,
                reposAdded = reposAdded,
                peerDevice = "GitHub ($user)",
                peerWasNew = remotePayload == null && direction != SyncDirection.PULL_ONLY,
                errors = errors,
                watchedAdded = watchedAdded,
                watchedDeleted = watchedDeleted,
                progressUpdated = progressUpdated,
                pluginsDeleted = pluginsDeleted,
                reposDeleted = reposDeleted,
            )
        } catch (t: Throwable) {
            return fail("Cloud sync failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun clearCache(context: Context, accountIndex: Int) {
        prefs(context).edit()
            .remove("etag_$accountIndex")
            .remove("cached_sha_$accountIndex")
            .remove("cached_wire_$accountIndex")
            .remove("last_local_digest_$accountIndex")
            .remove("last_quick_sig_$accountIndex")
            .remove("last_digest_$accountIndex")
            .apply()
    }

    private fun recordRateLimit(context: Context, res: HttpResult) {
        val delayMs = if (res.retryAfterMs > 0L) res.retryAfterMs else 60_000L
        val until = System.currentTimeMillis() + delayMs
        prefs(context).edit().putLong(KEY_RATE_LIMIT_UNTIL, until).apply()
    }

    private fun clearRateLimit(context: Context) {
        val store = prefs(context)
        if (store.getLong(KEY_RATE_LIMIT_UNTIL, 0L) != 0L) {
            store.edit().remove(KEY_RATE_LIMIT_UNTIL).apply()
        }
    }

    private fun fallbackBackupPayload(
        prefs: android.content.SharedPreferences,
        accountIndex: Int,
    ): SyncPayload? {
        val candidates = listOfNotNull(
            prefs.getString("cached_wire_$accountIndex", null),
            prefs.getString("backup_wire_$accountIndex", null),
        )
        for (raw in candidates) {
            SyncWire.decode(raw)?.let { return it }
        }
        return null
    }

    private fun rollbackFromBackup(
        prefs: android.content.SharedPreferences,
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
     * Preserves unchecked sections from [remotePayload] when syncing only a partial [scope]
     * (such as background AutoSync with `plugins = false`), so a device never wipes remote
     * plugins or collections it chose not to sync.
     */
    internal fun buildOutgoingPayload(
        mergedLocal: SyncPayload,
        remotePayload: SyncPayload?,
        scope: SyncScope,
    ): SyncPayload {
        if (remotePayload == null) return mergedLocal

        // Oops-proof safety net: if a plugin download or repo add choked on bad Wi-Fi (or background sync
        // had no Activity), don't accidentally wipe it from GitHub when we push back — keep anything un-tombstoned.
        val activePluginTombs = (mergedLocal.pluginTombstones + remotePayload.pluginTombstones)
            .groupBy { it.key }
            .mapValues { (_, list) -> list.maxOf { it.time } }
        val activeRepoTombs = (mergedLocal.repoTombstones + remotePayload.repoTombstones)
            .groupBy { it.key }
            .mapValues { (_, list) -> list.maxOf { it.time } }

        val mergedPlugins = if (scope.plugins) {
            val byName = mergedLocal.plugins.associateByTo(linkedMapOf()) { it.internalName }
            remotePayload.plugins.forEach { rp ->
                val tombTime = activePluginTombs[rp.internalName]
                if (tombTime != null && tombTime >= rp.updatedAt) return@forEach
                val mine = byName[rp.internalName]
                if (mine == null || rp.version > mine.version) {
                    byName[rp.internalName] = rp
                }
            }
            byName.values.toList()
        } else {
            remotePayload.plugins
        }

        val mergedRepos: List<String>
        val mergedRepoTimes: Map<String, Long>
        if (scope.plugins) {
            val repoSet = mergedLocal.repos.toCollection(linkedSetOf())
            val repoTimes = mergedLocal.repoUpdatedAt.toMutableMap()
            remotePayload.repos.forEach { rr ->
                val remoteTime = remotePayload.repoUpdatedAt[rr] ?: 0L
                val tombTime = activeRepoTombs[rr]
                if (tombTime != null && tombTime >= remoteTime) return@forEach
                if (repoSet.add(rr) && remoteTime > 0L) {
                    repoTimes[rr] = maxOf(repoTimes[rr] ?: 0L, remoteTime)
                }
            }
            mergedRepos = repoSet.toList()
            mergedRepoTimes = repoTimes
        } else {
            mergedRepos = remotePayload.repos
            mergedRepoTimes = remotePayload.repoUpdatedAt
        }

        if (scope == SyncScope.ALL) {
            return mergedLocal.copy(
                plugins = mergedPlugins,
                repos = mergedRepos,
                repoUpdatedAt = mergedRepoTimes,
            )
        }

        val history = if (scope.history) mergedLocal.history else remotePayload.history
        val bookmarks = if (scope.bookmarks) mergedLocal.bookmarks else remotePayload.bookmarks
        val watchedEpisodes = if (scope.history) mergedLocal.watchedEpisodes else remotePayload.watchedEpisodes
        val episodeProgress = if (scope.history) mergedLocal.episodeProgress else remotePayload.episodeProgress

        return mergedLocal.copy(
            isNewDevice = history.isEmpty() && bookmarks.isEmpty() && mergedPlugins.isEmpty() &&
                watchedEpisodes.isEmpty() && episodeProgress.isEmpty(),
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
        )
    }

    /** Normalized content hash so device name or heartbeat timestamp changes don't trigger redundant pushes. */
    fun contentDigest(payload: SyncPayload): String {
        val canonical = SyncWire.encode(
            payload.copy(
                device = "",
                isNewDevice = false,
                warnings = emptyList(),
                knownDevices = payload.knownDevices
                    .sortedBy { it.deviceId }
                    .map { it.copy(lastSeenAt = 0L) },
            )
        )
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun profileFilePath(accountIndex: Int): String = "profile_${accountIndex.coerceAtLeast(0)}.ds1"

    private fun apiGet(url: String, token: String): HttpResult =
        SyncHttp.apiRequest(url = url, method = "GET", headers = authHeaders(token), timeoutMs = 10_000)

    private fun authHeaders(token: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer $token",
        "Accept" to "application/vnd.github+json",
        "X-GitHub-Api-Version" to "2022-11-28",
        "User-Agent" to "DeviceSync-CloudStream",
    )

    private fun githubError(res: HttpResult, fallback: String): String {
        res.error?.takeIf { it.isNotBlank() }?.let { return it }
        val apiMsg = res.body
            ?.let { GitHubJson.parseObject(it) }
            ?.let { GitHubJson.str(it, "message") }
            ?.takeIf { it.isNotBlank() }
        return when (res.code) {
            401 -> "GitHub sign-in expired or revoked (401). Please sign in again."
            403, 429 -> apiMsg?.let { "$it (${res.code})" }
                ?: "GitHub rate limit or permission check (${res.code}). Try again in a minute."
            else -> apiMsg ?: fallback
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun identityPrefs(context: Context) =
        context.getSharedPreferences(PREFS_IDENTITY, Context.MODE_PRIVATE)
}
