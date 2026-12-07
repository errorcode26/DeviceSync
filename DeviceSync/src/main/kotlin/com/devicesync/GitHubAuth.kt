package com.devicesync

import android.content.Context
import android.content.SharedPreferences
import java.net.URLEncoder

/**
 * GitHub OAuth Device Flow and Personal Access Token (`repo` scope) authentication,
 * plus shared GitHub pref/API header helpers.
 */
internal object GitHubAuth {

    const val PREFS = "devicesync_github"
    const val PREFS_IDENTITY = "devicesync_identity"
    const val KEY_TOKEN = "token"
    const val KEY_USER = "username"
    const val KEY_REPO = "repo_full_name"
    const val KEY_AUTO_SYNC = "auto_sync"
    const val KEY_AUTO_SYNC_PLUGINS = "auto_sync_plugins"
    const val KEY_DEVICE_ID = "device_id"
    const val KEY_CUSTOM_DEVICE_NAME = "custom_device_name"
    const val KEY_LEGACY_DEVICE_ID = "legacy_device_id"
    const val KEY_RATE_LIMIT_UNTIL = "rate_limit_until_ms"
    const val KEY_SQUASH_EVERY = "commit_squash_every"
    const val KEY_PUSH_COUNT = "pushes_since_squash"
    const val KEY_LAST_RESET_EPOCH = "last_reset_epoch"
    const val KEY_DB_EPOCH = "db_epoch"
    const val KEY_REPO_BRANCH = "repo_default_branch"
    const val KEY_LAST_COMMIT_SHA = "last_commit_sha"

    const val REPO_NAME = "cloudstream-devicesync-data"
    const val RESET_SENTINEL_PATH = "sync_reset.json"
    const val DEFAULT_SQUASH_EVERY = 30
    val COMMIT_SQUASH_OPTIONS = listOf(0, 15, 30, 50, 100)
    const val VERIFICATION_URL = "https://github.com/login/device"
    const val PAT_NEW_URL = "https://github.com/settings/tokens/new?description=CloudStream%20DeviceSync&scopes=repo"
    const val PAT_FINE_GRAINED_URL = "https://github.com/settings/personal-access-tokens/new"
    const val PAT_MANAGE_URL = "https://github.com/settings/tokens"

    val CLIENT_ID: String get() = BuildConfig.GITHUB_CLIENT_ID
    val hasDeviceFlowClient: Boolean get() = CLIENT_ID.isNotBlank()

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun identityPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_IDENTITY, Context.MODE_PRIVATE)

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

    fun signOut(context: Context) {
        val store = prefs(context)
        val auto = store.getBoolean(KEY_AUTO_SYNC, true)
        val autoPlugins = store.getBoolean(KEY_AUTO_SYNC_PLUGINS, true)
        val squashEvery = store.getInt(KEY_SQUASH_EVERY, DEFAULT_SQUASH_EVERY)
        // Keep the upload passphrase: it is the only key to an encrypted repo, and
        // signing out must not make that repo unreadable on this device. A queued
        // rotation and its seal flag survive too, so the change still applies later.
        val passphrase = store.getString(CloudCrypto.KEY_PASSPHRASE, null)
        val salt = store.getString(CloudCrypto.KEY_SALT, null)
        val rotation = store.getString(CloudCrypto.KEY_PASSPHRASE_NEXT, null)
        val sealPending = store.getBoolean(CloudCrypto.KEY_SEAL_PENDING, false)
        val editor = store.edit()
            .clear()
            .putBoolean(KEY_AUTO_SYNC, auto)
            .putBoolean(KEY_AUTO_SYNC_PLUGINS, autoPlugins)
            .putInt(KEY_SQUASH_EVERY, squashEvery)
        if (passphrase != null) editor.putString(CloudCrypto.KEY_PASSPHRASE, passphrase)
        if (salt != null) editor.putString(CloudCrypto.KEY_SALT, salt)
        if (rotation != null) editor.putString(CloudCrypto.KEY_PASSPHRASE_NEXT, rotation)
        if (sealPending) editor.putBoolean(CloudCrypto.KEY_SEAL_PENDING, true)
        editor.apply()
    }

    fun startDeviceFlow(
        authBaseUrl: String = "https://github.com",
    ): Result<GitHubSync.DeviceFlowSession> {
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
            GitHubSync.DeviceFlowSession(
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
        session: GitHubSync.DeviceFlowSession,
        authBaseUrl: String = "https://github.com",
        apiBaseUrl: String = "https://api.github.com",
    ): GitHubSync.AuthPollResult {
        val clientId = CLIENT_ID
        if (clientId.isBlank()) {
            return GitHubSync.AuthPollResult.Failed("Quick GitHub login is not configured in this build.")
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
        val raw = res.body ?: return GitHubSync.AuthPollResult.Failed(res.reason() ?: "Network error")
        val json = GitHubJson.parseObject(raw)
            ?: return GitHubSync.AuthPollResult.Failed("Unexpected GitHub response")

        val token = GitHubJson.str(json, "access_token")
        if (!token.isNullOrBlank()) {
            return verifyAndSaveToken(context, token, apiBaseUrl)
        }

        return when (val err = GitHubJson.str(json, "error")) {
            "authorization_pending" -> GitHubSync.AuthPollResult.Pending
            "slow_down" -> GitHubSync.AuthPollResult.SlowDown(
                GitHubJson.long(json, "interval")?.toInt() ?: (session.intervalSeconds + 5)
            )
            "expired_token" -> GitHubSync.AuthPollResult.Failed("Code expired. Tap Sign in again.")
            "access_denied" -> GitHubSync.AuthPollResult.Failed("Authorization was cancelled.")
            else -> GitHubSync.AuthPollResult.Failed(GitHubJson.str(json, "error_description") ?: err ?: "Login failed")
        }
    }

    fun verifyAndSaveToken(
        context: Context,
        token: String,
        apiBaseUrl: String = "https://api.github.com",
    ): GitHubSync.AuthPollResult {
        val cleaned = token.trim()
        if (cleaned.isBlank()) return GitHubSync.AuthPollResult.Failed("Token cannot be empty.")

        val userRes = apiGet("$apiBaseUrl/user", cleaned)
        if (!userRes.ok || userRes.body == null) {
            return GitHubSync.AuthPollResult.Failed(
                if (userRes.code == 401) "Invalid GitHub token."
                else githubError(userRes, "Could not verify GitHub account.")
            )
        }
        val userJson = GitHubJson.parseObject(userRes.body)
        val login = GitHubJson.str(userJson, "login")
            ?.takeIf { it.isNotBlank() }
            ?: return GitHubSync.AuthPollResult.Failed("Could not read GitHub username.")

        val scopesHeader = userRes.oauthScopes
        if (scopesHeader != null) {
            val scopes = scopesHeader.split(',').map { it.trim() }
            if ("repo" !in scopes) {
                return GitHubSync.AuthPollResult.Failed("Token is missing the 'repo' scope. Create a token with 'repo' checked.")
            }
        }

        val store = prefs(context)
        val prevUser = store.getString(KEY_USER, null)
        val editor = store.edit()
        if (prevUser != null && !prevUser.equals(login, ignoreCase = true)) {
            val auto = store.getBoolean(KEY_AUTO_SYNC, true)
            val autoPlugins = store.getBoolean(KEY_AUTO_SYNC_PLUGINS, true)
            val squashEvery = store.getInt(KEY_SQUASH_EVERY, DEFAULT_SQUASH_EVERY)
            editor.clear()
                .putBoolean(KEY_AUTO_SYNC, auto)
                .putBoolean(KEY_AUTO_SYNC_PLUGINS, autoPlugins)
                .putInt(KEY_SQUASH_EVERY, squashEvery)
        }
        editor.putString(KEY_TOKEN, cleaned)
            .putString(KEY_USER, login)
            .apply()

        return GitHubSync.AuthPollResult.Authorized(login, cleaned)
    }

    fun apiGet(url: String, token: String): HttpResult =
        SyncHttp.apiRequest(url = url, method = "GET", headers = authHeaders(token), timeoutMs = 10_000)

    fun authHeaders(token: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer $token",
        "Accept" to "application/vnd.github+json",
        "X-GitHub-Api-Version" to "2022-11-28",
        "User-Agent" to "DeviceSync-CloudStream",
    )

    fun githubError(res: HttpResult, fallback: String): String {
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
}
