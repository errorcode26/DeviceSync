package com.devicesync

import android.content.Context

/**
 * Low-level GitHub REST plumbing: checked GETs, commit creation, branch
 * fast-forwarding and rate-limit cooldown tracking. The repository layout and
 * snapshot read/write logic lives in [GitHubRepoStore].
 */
object GitHubGitApi {

internal fun apiGetChecked(
    context: Context,
    url: String,
    token: String,
    fallbackError: String,
): Result<HttpResult> {
    val res = GitHubAuth.apiGet(url, token)
    GitHubGitApi.observeRateLimitHeaders(context, res)
    if (!res.ok || res.body == null) {
        return Result.failure(IllegalStateException(GitHubAuth.githubError(res, "$fallbackError (${res.code})")))
    }
    return Result.success(res)
}

internal fun decodeContentUtf8(context: Context, json: Map<String, Any?>?): String? {
    val b64 = GitHubJson.str(json, "content").orEmpty()
    if (b64.isBlank()) return null
    val text = try {
        Base64Codec.decode(b64).toString(Charsets.UTF_8)
    } catch (_: IllegalArgumentException) {
        return null
    }
    // Throws CloudCrypto.LockedException when the blob is encrypted and this
    // device has no matching passphrase; callers abort instead of overwriting.
    return CloudCrypto.unwrap(context, text)
}

/** Base64-decodes a Contents API blob without attempting to decrypt it. */
internal fun decodeRawUtf8(json: Map<String, Any?>?): String? {
    val b64 = GitHubJson.str(json, "content").orEmpty()
    if (b64.isBlank()) return null
    return try {
        Base64Codec.decode(b64).toString(Charsets.UTF_8)
    } catch (_: IllegalArgumentException) {
        null
    }
}


internal fun fetchBranchHeadSha(
    context: Context,
    token: String,
    repoFullName: String,
    branch: String,
    apiBaseUrl: String,
): Result<String> {
    val res = GitHubGitApi.apiGetChecked(
        context,
        "$apiBaseUrl/repos/$repoFullName/git/ref/heads/$branch",
        token,
        "Could not read branch ref",
    ).getOrElse { return Result.failure(it) }
    val headSha = GitHubJson.str(GitHubJson.obj(GitHubJson.parseObject(res.body!!), "object"), "sha")
        ?.takeIf { it.isNotBlank() }
        ?: return Result.failure(IllegalStateException("Missing commit SHA on $branch"))
    return Result.success(headSha)
}

internal fun createCommitAndMoveBranch(
    context: Context,
    token: String,
    repoFullName: String,
    branch: String,
    treeSha: String,
    message: String,
    parents: List<String>,
    apiBaseUrl: String,
    expectedHeadSha: String?,
): Result<String?> {
    val commitBody = GitHubJson.objString(
        listOf(
            "message" to message,
            "tree" to treeSha,
            "parents" to parents,
        )
    )
    val commitRes = SyncHttp.apiRequest(
        url = "$apiBaseUrl/repos/$repoFullName/git/commits",
        method = "POST",
        jsonBody = commitBody,
        headers = GitHubAuth.authHeaders(token),
        timeoutMs = 15_000,
    )
    GitHubGitApi.observeRateLimitHeaders(context, commitRes)
    if (!commitRes.ok || commitRes.body == null) {
        return Result.failure(IllegalStateException(GitHubAuth.githubError(commitRes, "Could not create commit (${commitRes.code})")))
    }
    val newCommitSha = GitHubJson.str(GitHubJson.parseObject(commitRes.body), "sha")
        ?.takeIf { it.isNotBlank() }
        ?: return Result.failure(IllegalStateException("Missing new commit SHA from GitHub"))

    // Re-verify HEAD right before force-updating the branch so a simultaneous peer upload isn't discarded.
    if (expectedHeadSha != null) {
        val latestHead = GitHubGitApi.fetchBranchHeadSha(context, token, repoFullName, branch, apiBaseUrl)
            .getOrElse { return Result.failure(it) }
        if (latestHead != expectedHeadSha) return Result.success(null)
    }

    val patchRes = SyncHttp.apiRequest(
        url = "$apiBaseUrl/repos/$repoFullName/git/refs/heads/$branch",
        method = "PATCH",
        jsonBody = GitHubJson.objString(
            listOf(
                "sha" to newCommitSha,
                "force" to true,
            )
        ),
        headers = GitHubAuth.authHeaders(token),
        timeoutMs = 15_000,
    )
    GitHubGitApi.observeRateLimitHeaders(context, patchRes)
    if (!patchRes.ok) {
        return Result.failure(IllegalStateException(GitHubAuth.githubError(patchRes, "Could not move branch $branch (${patchRes.code})")))
    }
    GitHubAuth.prefs(context).edit().putString(GitHubAuth.KEY_LAST_COMMIT_SHA, newCommitSha).apply()
    return Result.success(newCommitSha)
}


internal fun computeRateLimitCooldownUntilMs(res: HttpResult, nowMs: Long): Long? {
    if (res.code == 403 || res.code == 429) {
        val delayMs = if (res.retryAfterMs > 0L) res.retryAfterMs else 60_000L
        return nowMs + delayMs
    }
    if (res.rateLimitRemaining in 0..25) {
        val resetWait = (res.rateLimitResetMs - nowMs).coerceIn(30_000L, 3_600_000L)
        return nowMs + if (res.rateLimitResetMs > nowMs) resetWait else 120_000L
    }
    if (res.pollIntervalMs > 0L) {
        return nowMs + res.pollIntervalMs.coerceAtMost(300_000L)
    }
    return null
}

internal fun observeRateLimitHeaders(context: Context, res: HttpResult) {
    if (res.code == 0 || res.isLocalThrottle) return
    val now = SyncClock.nowUtcMs()
    val cooldownUntil = GitHubGitApi.computeRateLimitCooldownUntilMs(res, now)
    val store = GitHubAuth.prefs(context)
    if (cooldownUntil != null) {
        val prev = store.getLong(GitHubAuth.KEY_RATE_LIMIT_UNTIL, 0L)
        val next = maxOf(prev, cooldownUntil)
        store.edit().putLong(GitHubAuth.KEY_RATE_LIMIT_UNTIL, next).apply()
    } else if (res.code in 200..299 || res.code == 304 || res.code == 404) {
        if (store.getLong(GitHubAuth.KEY_RATE_LIMIT_UNTIL, 0L) != 0L) {
            store.edit().remove(GitHubAuth.KEY_RATE_LIMIT_UNTIL).apply()
        }
    }
}

}
