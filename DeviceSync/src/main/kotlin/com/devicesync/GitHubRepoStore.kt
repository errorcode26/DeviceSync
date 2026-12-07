package com.devicesync

import android.content.Context
import android.content.SharedPreferences

/**
 * Private GitHub repository storage (`cloudstream-devicesync-data`): ETag/304 conditional reads,
 * SHA-guarded writes, rate-limit backoff tracking, and corrupted-file salvage.
 */
internal object GitHubRepoStore {

    class ConflictException(msg: String) : IllegalStateException(msg)
    class NotFoundPushException(msg: String) : IllegalStateException(msg)

    enum class SquashResult {
        COMPACTED,
        ALREADY_SINGLE_COMMIT,
        SKIPPED_CONCURRENT_PUSH,
    }

    data class ResetSentinel(
        val resetAt: Long,
        val device: String? = null,
    )

    data class DeviceStoreSnapshot(
        val mergedPayload: SyncPayload?,
        val basePayload: SyncPayload?,
        val selfDelta: SyncPayload?,
        val peerDeltas: List<SyncPayload>,
        val baseSha: String?,
        val selfSha: String?,
        val deltaFiles: Map<String, String>,
        val legacyMigrated: Boolean = false,
        val legacyFileExists: Boolean = false,
        val notModified: Boolean = false,
        val corrupted: Boolean = false,
    )

    const val BASE_FILE_NAME = "base.ds1"

    fun profileFilePath(accountIndex: Int): String = "profile_${accountIndex.coerceAtLeast(0)}.ds1"

    fun profileDirPath(accountIndex: Int): String = "p_${accountIndex.coerceAtLeast(0)}"

    fun deviceDeltaFileName(deviceId: String): String {
        val safe = deviceId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        return "dev_${safe.ifBlank { "unknown" }}.ds1"
    }

    private fun saveRepoMeta(prefs: SharedPreferences, fullName: String, json: Map<String, Any?>?) {
        val branch = GitHubJson.str(json, "default_branch")?.takeIf { it.isNotBlank() }
        prefs.edit().apply {
            putString(GitHubAuth.KEY_REPO, fullName)
            if (branch != null) putString(GitHubAuth.KEY_REPO_BRANCH, branch)
        }.apply()
    }

    fun ensurePrivateRepo(
        context: Context,
        token: String,
        username: String,
        apiBaseUrl: String = "https://api.github.com",
        allowCached: Boolean = false,
    ): Result<String> {
        val prefs = GitHubAuth.prefs(context)
        val canonical = "$username/${GitHubAuth.REPO_NAME}"
        val cached = prefs.getString(GitHubAuth.KEY_REPO, null)
        if (allowCached && cached.equals(canonical, ignoreCase = true)) {
            return Result.success(cached!!)
        }
        val target = if (cached.equals(canonical, ignoreCase = true)) cached!! else canonical

        val check = GitHubAuth.apiGet("$apiBaseUrl/repos/$target", token)
        if (check.ok) {
            val json = check.body?.let { GitHubJson.parseObject(it) }
            if (GitHubJson.bool(json, "private") == false) {
                return Result.failure(
                    IllegalStateException("Existing repo $target is public; refusing to upload sync data.")
                )
            }
            saveRepoMeta(prefs, target, json)
            return Result.success(target)
        }
        if (check.code != 404) {
            return Result.failure(IllegalStateException(GitHubAuth.githubError(check, "Could not access $target")))
        }

        val createBody = GitHubJson.objString(
            listOf(
                "name" to GitHubAuth.REPO_NAME,
                "description" to "Private sync store for CloudStream DeviceSync",
                "private" to true,
                "auto_init" to true,
            )
        )
        val create = SyncHttp.apiRequest(
            url = "$apiBaseUrl/user/repos",
            method = "POST",
            jsonBody = createBody,
            headers = GitHubAuth.authHeaders(token),
            timeoutMs = 15_000,
        )
        if (create.code == 422) {
            val verify = GitHubAuth.apiGet("$apiBaseUrl/repos/$canonical", token)
            if (verify.ok) {
                val json = verify.body?.let { GitHubJson.parseObject(it) }
                if (GitHubJson.bool(json, "private") == false) {
                    return Result.failure(
                        IllegalStateException("Existing repo $canonical is public; refusing to upload sync data.")
                    )
                }
                saveRepoMeta(prefs, canonical, json)
                return Result.success(canonical)
            }
        }
        if (!create.ok) {
            return Result.failure(
                IllegalStateException(GitHubAuth.githubError(create, "Could not create private repo ${GitHubAuth.REPO_NAME}"))
            )
        }
        val createdJson = create.body?.let { GitHubJson.parseObject(it) }
        val createdName = GitHubJson.str(createdJson, "full_name") ?: canonical
        saveRepoMeta(prefs, createdName, createdJson)
        return Result.success(createdName)
    }

    private fun fetchLegacyProfileFile(
        context: Context,
        token: String,
        repoFullName: String,
        accountIndex: Int,
        useEtag: Boolean,
        apiBaseUrl: String = "https://api.github.com",
    ): Result<GitHubSync.RemoteSnapshot> {
        val prefs = GitHubAuth.prefs(context)
        val path = profileFilePath(accountIndex)
        val headers = GitHubAuth.authHeaders(token).toMutableMap()
        if (useEtag) {
            prefs.getString("etag_$accountIndex", null)?.let { headers["If-None-Match"] = it }
        }

        val res = SyncHttp.apiRequest(
            url = "$apiBaseUrl/repos/$repoFullName/contents/$path",
            method = "GET",
            headers = headers,
            timeoutMs = 12_000,
        )

        GitHubGitApi.observeRateLimitHeaders(context, res)

        if (res.code == 304) {
            val cachedWire = prefs.getString("cached_wire_$accountIndex", null)
            val cachedSha = prefs.getString("cached_sha_$accountIndex", null)
            val cachedPayload = cachedWire?.let { SyncWire.decode(it) }
            if (cachedPayload == null) {
                clearCache(context, accountIndex)
                return fetchLegacyProfileFile(context, token, repoFullName, accountIndex, useEtag = false, apiBaseUrl = apiBaseUrl)
            }
            return Result.success(
                GitHubSync.RemoteSnapshot(
                    payload = cachedPayload,
                    sha = cachedSha,
                    etag = prefs.getString("etag_$accountIndex", null),
                    rawWire = cachedWire,
                    notModified = true,
                )
            )
        }

        if (res.code == 404) {
            return Result.success(GitHubSync.RemoteSnapshot(payload = null, sha = null, etag = null, rawWire = null))
        }

        if (!res.ok || res.body == null) {
            return Result.failure(IllegalStateException(GitHubAuth.githubError(res, "Could not fetch cloud data (${res.code})")))
        }

        val json = GitHubJson.parseObject(res.body)
            ?: return Result.failure(IllegalStateException("Malformed GitHub response"))
        val sha = GitHubJson.str(json, "sha")
        val wire = try {
            GitHubGitApi.decodeContentUtf8(context, json)
        } catch (locked: CloudCrypto.LockedException) {
            return Result.failure(locked)
        }
        val strictPayload = wire?.let { SyncWire.decode(it) }

        if (strictPayload == null) {
            prefs.edit()
                .remove("etag_$accountIndex")
                .remove("cached_wire_$accountIndex")
                .apply()
            val salvaged = wire?.let { SyncWire.decodeLenient(it, fallbackAccountIndex = accountIndex) }
                ?: fallbackBackupPayload(prefs, accountIndex)
            return Result.success(
                GitHubSync.RemoteSnapshot(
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
            GitHubSync.RemoteSnapshot(
                payload = strictPayload,
                sha = sha,
                etag = res.etag,
                rawWire = wire,
                corrupted = strictPayload.warnings.isNotEmpty(),
            )
        )
    }

    fun fetchDeviceStore(
        context: Context,
        token: String,
        repoFullName: String,
        accountIndex: Int,
        selfDeviceId: String,
        useEtag: Boolean,
        apiBaseUrl: String = "https://api.github.com",
    ): Result<DeviceStoreSnapshot> {
        val prefs = GitHubAuth.prefs(context)
        val dirPath = profileDirPath(accountIndex)
        val selfFile = deviceDeltaFileName(selfDeviceId)
        val headers = GitHubAuth.authHeaders(token).toMutableMap()
        if (useEtag) {
            prefs.getString("pdir_etag_$accountIndex", null)?.let { headers["If-None-Match"] = it }
        }

        val dirRes = SyncHttp.apiRequest(
            url = "$apiBaseUrl/repos/$repoFullName/contents/$dirPath",
            method = "GET",
            headers = headers,
            timeoutMs = 12_000,
        )
        GitHubGitApi.observeRateLimitHeaders(context, dirRes)

        if (dirRes.code == 304) {
            return readCachedDeviceStore(context, prefs, token, repoFullName, accountIndex, selfDeviceId, selfFile, apiBaseUrl)
        }
        if (dirRes.code == 404) {
            return fetchLegacyStoreFallback(context, token, repoFullName, accountIndex, apiBaseUrl)
        }
        if (!dirRes.ok || dirRes.body == null) {
            return Result.failure(IllegalStateException(GitHubAuth.githubError(dirRes, "Could not fetch cloud store (${dirRes.code})")))
        }

        val liveFiles = parseDirFiles(dirRes.body)
            ?: return Result.failure(IllegalStateException("Malformed GitHub directory response"))
        val (payloads, anyCorrupted) = downloadChangedDeviceFiles(
            context = context,
            prefs = prefs,
            token = token,
            repoFullName = repoFullName,
            dirPath = dirPath,
            accountIndex = accountIndex,
            liveFiles = liveFiles,
            apiBaseUrl = apiBaseUrl,
        ).getOrElse { return Result.failure(it) }

        val editor = prefs.edit().putString("pdir_files_$accountIndex", liveFiles.keys.joinToString(","))
        if (anyCorrupted || dirRes.etag.isNullOrBlank()) {
            editor.remove("pdir_etag_$accountIndex")
        } else {
            editor.putString("pdir_etag_$accountIndex", dirRes.etag)
        }
        pruneAccountFileCache(editor, prefs, accountIndex, keepFiles = liveFiles.keys)
        editor.apply()

        return Result.success(
            assembleStoreSnapshot(
                accountIndex = accountIndex,
                selfFile = selfFile,
                filePayloads = payloads,
                fileShas = liveFiles,
                notModified = false,
                corrupted = anyCorrupted,
            )
        )
    }

    private fun readCachedDeviceStore(
        context: Context,
        prefs: SharedPreferences,
        token: String,
        repoFullName: String,
        accountIndex: Int,
        selfDeviceId: String,
        selfFile: String,
        apiBaseUrl: String,
    ): Result<DeviceStoreSnapshot> {
        val cachedNames = prefs.getString("pdir_files_$accountIndex", null)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val cachedPayloads = decodeCachedDirFiles(prefs, accountIndex, cachedNames)
        if (cachedNames.isEmpty() || cachedPayloads == null) {
            clearCache(context, accountIndex)
            return fetchDeviceStore(context, token, repoFullName, accountIndex, selfDeviceId, useEtag = false, apiBaseUrl = apiBaseUrl)
        }
        val cachedShas = cachedNames.associateWith {
            prefs.getString("pfile_sha_${accountIndex}_$it", "") ?: ""
        }.filterValues { it.isNotEmpty() }
        return Result.success(
            assembleStoreSnapshot(
                accountIndex = accountIndex,
                selfFile = selfFile,
                filePayloads = cachedPayloads,
                fileShas = cachedShas,
                notModified = true,
                corrupted = false,
            )
        )
    }

    private fun fetchLegacyStoreFallback(
        context: Context,
        token: String,
        repoFullName: String,
        accountIndex: Int,
        apiBaseUrl: String,
    ): Result<DeviceStoreSnapshot> {
        val legacy = fetchLegacyProfileFile(context, token, repoFullName, accountIndex, useEtag = false, apiBaseUrl = apiBaseUrl)
            .getOrElse { return Result.failure(it) }
        val exists = legacy.payload != null || legacy.corrupted
        return Result.success(
            DeviceStoreSnapshot(
                mergedPayload = legacy.payload,
                basePayload = null,
                selfDelta = null,
                peerDeltas = emptyList(),
                baseSha = null,
                selfSha = null,
                deltaFiles = emptyMap(),
                legacyMigrated = exists,
                legacyFileExists = exists,
                corrupted = legacy.corrupted,
            )
        )
    }

    private fun downloadChangedDeviceFiles(
        context: Context,
        prefs: SharedPreferences,
        token: String,
        repoFullName: String,
        dirPath: String,
        accountIndex: Int,
        liveFiles: Map<String, String>,
        apiBaseUrl: String,
    ): Result<Pair<Map<String, SyncPayload>, Boolean>> {
        val payloads = LinkedHashMap<String, SyncPayload>()
        var anyCorrupted = false
        for ((name, sha) in liveFiles) {
            val cachedSha = prefs.getString("pfile_sha_${accountIndex}_$name", null)
            val cachedWire = prefs.getString("pfile_wire_${accountIndex}_$name", null)
            val cachedPayload = if (cachedSha == sha && cachedWire != null) SyncWire.decode(cachedWire) else null
            if (cachedPayload != null) {
                payloads[name] = cachedPayload
                continue
            }
            val fileRes = GitHubGitApi.apiGetChecked(
                context = context,
                url = "$apiBaseUrl/repos/$repoFullName/contents/$dirPath/$name",
                token = token,
                fallbackError = "Could not read $name",
            ).getOrElse { return Result.failure(it) }
            val fileJson = GitHubJson.parseObject(fileRes.body!!)
                ?: return Result.failure(IllegalStateException("Malformed file response for $name"))
            val wire = try {
                GitHubGitApi.decodeContentUtf8(context, fileJson)
            } catch (locked: CloudCrypto.LockedException) {
                return Result.failure(locked)
            }
            val strict = wire?.let { SyncWire.decode(it) }
            if (strict == null) {
                anyCorrupted = true
                wire?.let { SyncWire.decodeLenient(it, fallbackAccountIndex = accountIndex) }?.let { payloads[name] = it }
                prefs.edit()
                    .remove("pfile_sha_${accountIndex}_$name")
                    .remove("pfile_wire_${accountIndex}_$name")
                    .apply()
            } else {
                if (strict.warnings.isNotEmpty()) anyCorrupted = true
                payloads[name] = strict
                prefs.edit()
                    .putString("pfile_sha_${accountIndex}_$name", sha)
                    .putString("pfile_wire_${accountIndex}_$name", wire)
                    .apply()
            }
        }
        return Result.success(payloads to anyCorrupted)
    }

    private fun parseDirFiles(dirBody: String): Map<String, String>? {
        val entries = GitHubJson.parseArray(dirBody) ?: return null
        val liveFiles = LinkedHashMap<String, String>()
        entries.forEach { rawEntry ->
            @Suppress("UNCHECKED_CAST")
            val obj = rawEntry as? Map<String, Any?> ?: return@forEach
            val type = GitHubJson.str(obj, "type")
            val name = GitHubJson.str(obj, "name") ?: return@forEach
            val sha = GitHubJson.str(obj, "sha")?.takeIf { it.isNotBlank() } ?: return@forEach
            val isStoreFile = name == BASE_FILE_NAME || (name.startsWith("dev_") && name.endsWith(".ds1"))
            if (type == "file" && isStoreFile) liveFiles[name] = sha
        }
        return liveFiles
    }

    private fun decodeCachedDirFiles(
        prefs: SharedPreferences,
        accountIndex: Int,
        names: List<String>,
    ): Map<String, SyncPayload>? {
        val out = LinkedHashMap<String, SyncPayload>()
        for (name in names) {
            val wire = prefs.getString("pfile_wire_${accountIndex}_$name", null) ?: return null
            val parsed = SyncWire.decode(wire) ?: return null
            out[name] = parsed
        }
        return out
    }

    private fun assembleStoreSnapshot(
        accountIndex: Int,
        selfFile: String,
        filePayloads: Map<String, SyncPayload>,
        fileShas: Map<String, String>,
        notModified: Boolean,
        corrupted: Boolean,
    ): DeviceStoreSnapshot {
        val basePayload = filePayloads[BASE_FILE_NAME]
        val selfDelta = filePayloads[selfFile]
        val peerDeltas = filePayloads.entries
            .filter { (name, _) -> name != BASE_FILE_NAME && name != selfFile }
            .map { it.value }
        val allDocs = buildList {
            if (basePayload != null) add(basePayload)
            addAll(peerDeltas)
            if (selfDelta != null) add(selfDelta)
        }
        val mergedPayload = if (allDocs.isEmpty()) {
            null
        } else {
            MergePlanner.foldSnapshots(allDocs, maxAllowedTimeMs = SyncClock.maxAllowedFutureMsOrNull())
        }
        return DeviceStoreSnapshot(
            mergedPayload = mergedPayload,
            basePayload = basePayload,
            selfDelta = selfDelta,
            peerDeltas = peerDeltas,
            baseSha = fileShas[BASE_FILE_NAME],
            selfSha = fileShas[selfFile],
            deltaFiles = fileShas.filterKeys { it != BASE_FILE_NAME },
            notModified = notModified,
            corrupted = corrupted,
        )
    }

    /**
     * Rewrites every sync blob in the repo (`base.ds1` + all `dev_*.ds1` in every
     * `p_*` profile directory, plus any legacy `profile_*.ds1`) in encrypted form in
     * one atomic commit, so an existing plaintext repo is sealed right after a
     * passphrase is configured.
     *
     * Blobs already encrypted with the current passphrase are left untouched. A blob
     * encrypted with a different passphrase aborts the whole operation with
     * [CloudCrypto.LockedException] instead of being overwritten.
     *
     * @return the number of blobs rewritten (0 when everything was already sealed).
     */
    fun sealRepo(
        context: Context,
        token: String,
        repoFullName: String,
        apiBaseUrl: String = "https://api.github.com",
    ): Result<Int> {
        if (!CloudCrypto.isEnabled(context)) return Result.failure(CloudCrypto.LockedException())
        val branch = resolveDefaultBranch(context, token, repoFullName, apiBaseUrl)
            .getOrElse { return Result.failure(it) }
        val headSha = GitHubGitApi.fetchBranchHeadSha(context, token, repoFullName, branch, apiBaseUrl)
            .getOrElse { return Result.failure(it) }

        val rootRes = GitHubAuth.apiGet("$apiBaseUrl/repos/$repoFullName/contents/", token)
        GitHubGitApi.observeRateLimitHeaders(context, rootRes)
        if (!rootRes.ok || rootRes.body == null) {
            return Result.failure(
                IllegalStateException(GitHubAuth.githubError(rootRes, "Could not list repo root (${rootRes.code})"))
            )
        }

        val storeDirs = mutableListOf<String>()
        val legacyFiles = mutableListOf<String>()
        GitHubJson.parseArray(rootRes.body).orEmpty().forEach { raw ->
            @Suppress("UNCHECKED_CAST")
            val obj = raw as? Map<String, Any?> ?: return@forEach
            val name = GitHubJson.str(obj, "name") ?: return@forEach
            val type = GitHubJson.str(obj, "type") ?: return@forEach
            if (type == "dir" && isProfileDir(name)) storeDirs += name
            if (type == "file" && name.startsWith("profile_") && name.endsWith(".ds1")) legacyFiles += name
        }

        val paths = mutableListOf<String>()
        for (dir in storeDirs) {
            val dirRes = GitHubAuth.apiGet("$apiBaseUrl/repos/$repoFullName/contents/$dir", token)
            GitHubGitApi.observeRateLimitHeaders(context, dirRes)
            if (dirRes.code == 404) continue
            if (!dirRes.ok || dirRes.body == null) {
                return Result.failure(
                    IllegalStateException(GitHubAuth.githubError(dirRes, "Could not list $dir (${dirRes.code})"))
                )
            }
            parseDirFiles(dirRes.body).orEmpty().keys.sorted().forEach { paths += "$dir/$it" }
        }
        paths += legacyFiles

        val entries = mutableListOf<Map<String, Any?>>()
        val rotating = CloudCrypto.pendingPassphrase(context) != null
        var rewritten = 0
        for (path in paths) {
            val res = GitHubAuth.apiGet("$apiBaseUrl/repos/$repoFullName/contents/$path", token)
            GitHubGitApi.observeRateLimitHeaders(context, res)
            if (res.code == 404) continue
            if (!res.ok || res.body == null) {
                return Result.failure(
                    IllegalStateException(
                        GitHubAuth.githubError(res, "Could not read ${path.substringAfterLast('/')} (${res.code})")
                    )
                )
            }
            val name = path.substringAfterLast('/')
            val raw = GitHubGitApi.decodeRawUtf8(GitHubJson.parseObject(res.body))
                ?: return Result.failure(IllegalStateException("Could not read $name content"))
            val encrypted = raw.startsWith("DSENC1:")
            val plain = if (encrypted) {
                // Proves the active passphrase can read this blob; a different key aborts.
                try {
                    CloudCrypto.unwrap(context, raw)
                } catch (_: CloudCrypto.LockedException) {
                    return Result.failure(CloudCrypto.LockedException())
                }
            } else {
                raw
            }
            // Already sealed with the active key and no rotation queued: leave it alone.
            if (encrypted && !rotating) continue
            entries += mapOf(
                "path" to path,
                "mode" to "100644",
                "type" to "blob",
                "content" to CloudCrypto.wrap(context, plain),
            )
            rewritten++
        }

        if (entries.isEmpty()) {
            CloudCrypto.completeRotation(context)
            CloudCrypto.markSealed(context)
            return Result.success(0)
        }

        val commitRes = GitHubGitApi.apiGetChecked(
            context,
            "$apiBaseUrl/repos/$repoFullName/git/commits/$headSha",
            token,
            "Could not read HEAD commit",
        ).getOrElse { return Result.failure(it) }
        val commitJson = GitHubJson.parseObject(commitRes.body!!)
            ?: return Result.failure(IllegalStateException("Malformed commit JSON"))
        val headTreeSha = GitHubJson.str(GitHubJson.obj(commitJson, "tree"), "sha")
            ?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalStateException("Missing tree SHA"))

        val treeRes = SyncHttp.apiRequest(
            url = "$apiBaseUrl/repos/$repoFullName/git/trees",
            method = "POST",
            jsonBody = GitHubJson.objString(listOf("base_tree" to headTreeSha, "tree" to entries)),
            headers = GitHubAuth.authHeaders(token),
            timeoutMs = 15_000,
        )
        GitHubGitApi.observeRateLimitHeaders(context, treeRes)
        if (!treeRes.ok || treeRes.body == null) {
            return Result.failure(
                IllegalStateException(GitHubAuth.githubError(treeRes, "Could not build encrypted tree (${treeRes.code})"))
            )
        }
        val newTreeSha = GitHubJson.str(GitHubJson.parseObject(treeRes.body), "sha")
            ?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalStateException("Missing new tree SHA"))

        val moved = GitHubGitApi.createCommitAndMoveBranch(
            context = context,
            token = token,
            repoFullName = repoFullName,
            branch = branch,
            treeSha = newTreeSha,
            message = "chore: encrypt cloud sync store",
            parents = listOf(headSha),
            apiBaseUrl = apiBaseUrl,
            expectedHeadSha = headSha,
        ).getOrElse { return Result.failure(it) }
        if (moved == null) {
            // A peer pushed in between; keep the flag set and retry on the next sync.
            return Result.success(0)
        }

        val prefs = GitHubAuth.prefs(context)
        val editor = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith("pdir_etag_") || it.startsWith("etag_") }
            .forEach { editor.remove(it) }
        editor.apply()
        CloudCrypto.completeRotation(context)
        CloudCrypto.markSealed(context)
        return Result.success(rewritten)
    }

    private fun isProfileDir(name: String): Boolean =
        name.length > 2 && name.startsWith("p_") && name.substring(2).all { it.isDigit() }

    fun putDeviceStoreFile(
        context: Context,
        token: String,
        repoFullName: String,
        accountIndex: Int,
        fileName: String,
        wireText: String,
        previousSha: String?,
        commitMessage: String,
        apiBaseUrl: String = "https://api.github.com",
    ): Result<String?> {
        val path = "${profileDirPath(accountIndex)}/$fileName"
        return putRepoContentFile(
            context = context,
            token = token,
            repoFullName = repoFullName,
            path = path,
            wireText = wireText,
            previousSha = previousSha,
            commitMessage = commitMessage,
            apiBaseUrl = apiBaseUrl,
        ).onSuccess { newSha ->
            val prefs = GitHubAuth.prefs(context)
            val existingNames = prefs.getString("pdir_files_$accountIndex", null)
                ?.split(',')
                ?.map { it.trim() }
                ?.filterTo(linkedSetOf()) { it.isNotEmpty() }
                ?: linkedSetOf()
            existingNames += fileName
            prefs.edit().apply {
                remove("pdir_etag_$accountIndex")
                putString("pdir_files_$accountIndex", existingNames.joinToString(","))
                if (!newSha.isNullOrBlank()) putString("pfile_sha_${accountIndex}_$fileName", newSha)
                putString("pfile_wire_${accountIndex}_$fileName", wireText)
            }.apply()
        }
    }

    private fun putRepoContentFile(
        context: Context,
        token: String,
        repoFullName: String,
        path: String,
        wireText: String,
        previousSha: String?,
        commitMessage: String,
        apiBaseUrl: String,
    ): Result<String?> {
        val stored = CloudCrypto.wrap(context, wireText)
        val fields = mutableListOf<Pair<String, Any?>>(
            "message" to commitMessage,
            "content" to Base64Codec.encode(stored.toByteArray(Charsets.UTF_8)),
        )
        if (!previousSha.isNullOrBlank()) fields.add("sha" to previousSha)

        val res = SyncHttp.apiRequest(
            url = "$apiBaseUrl/repos/$repoFullName/contents/$path",
            method = "PUT",
            jsonBody = GitHubJson.objString(fields),
            headers = GitHubAuth.authHeaders(token),
            timeoutMs = 15_000,
        )
        GitHubGitApi.observeRateLimitHeaders(context, res)
        if (!res.ok) {
            if (res.code == 404) {
                return Result.failure(NotFoundPushException(GitHubAuth.githubError(res, "Repository not ready (404)")))
            }
            if (res.code == 409 || res.code == 422) {
                return Result.failure(ConflictException(GitHubAuth.githubError(res, "Cloud file changed concurrently (${res.code})")))
            }
            return Result.failure(IllegalStateException(GitHubAuth.githubError(res, "GitHub upload failed (${res.code})")))
        }
        val json = res.body?.let { GitHubJson.parseObject(it) }
        val newSha = GitHubJson.str(GitHubJson.obj(json, "content"), "sha")
        val commitSha = GitHubJson.str(GitHubJson.obj(json, "commit"), "sha")
        if (!commitSha.isNullOrBlank()) {
            GitHubAuth.prefs(context).edit().putString(GitHubAuth.KEY_LAST_COMMIT_SHA, commitSha).apply()
        }
        return Result.success(newSha)
    }

    /**
     * Atomically writes the compacted `p_<idx>/base.ds1`, deletes folded `dev_*.ds1` delta files
     * (and optional legacy `profile_<idx>.ds1`), and optionally squashes branch history to 1 root commit.
     * Aborts safely if any peer file SHA changed before the branch pointer moves.
     */
    fun foldProfileStore(
        context: Context,
        token: String,
        repoFullName: String,
        accountIndex: Int,
        foldedBaseWire: String,
        expectedDeltaFiles: Map<String, String>,
        expectedBaseSha: String?,
        deleteLegacyProfile: Boolean = false,
        squashCommitHistory: Boolean = false,
        apiBaseUrl: String = "https://api.github.com",
    ): Result<SquashResult> {
        val dirPath = profileDirPath(accountIndex)
        val branch = resolveDefaultBranch(context, token, repoFullName, apiBaseUrl)
            .getOrElse { return Result.failure(it) }
        val headSha = GitHubGitApi.fetchBranchHeadSha(context, token, repoFullName, branch, apiBaseUrl)
            .getOrElse { return Result.failure(it) }

        val commitRes = GitHubGitApi.apiGetChecked(
            context,
            "$apiBaseUrl/repos/$repoFullName/git/commits/$headSha",
            token,
            "Could not read HEAD commit",
        ).getOrElse { return Result.failure(it) }
        val commitJson = GitHubJson.parseObject(commitRes.body!!)
            ?: return Result.failure(IllegalStateException("Malformed commit JSON"))
        val headTreeSha = GitHubJson.str(GitHubJson.obj(commitJson, "tree"), "sha")
            ?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalStateException("Missing tree SHA"))
        val parents = GitHubJson.arr(commitJson, "parents")
        val commitParents = if (squashCommitHistory || (parents != null && parents.isEmpty())) emptyList() else listOf(headSha)

        if (!verifyDirShasUnchanged(token, repoFullName, dirPath, expectedBaseSha, expectedDeltaFiles, apiBaseUrl)) {
            return Result.success(SquashResult.SKIPPED_CONCURRENT_PUSH)
        }

        val treeEntries = buildFoldTreeEntries(
            dirPath,
            accountIndex,
            CloudCrypto.wrap(context, foldedBaseWire),
            expectedDeltaFiles.keys,
            deleteLegacyProfile,
        )
        val treeRes = SyncHttp.apiRequest(
            url = "$apiBaseUrl/repos/$repoFullName/git/trees",
            method = "POST",
            jsonBody = GitHubJson.objString(listOf("base_tree" to headTreeSha, "tree" to treeEntries)),
            headers = GitHubAuth.authHeaders(token),
            timeoutMs = 15_000,
        )
        GitHubGitApi.observeRateLimitHeaders(context, treeRes)
        if (!treeRes.ok || treeRes.body == null) {
            return Result.failure(IllegalStateException(GitHubAuth.githubError(treeRes, "Could not update cloud tree (${treeRes.code})")))
        }
        val treeJson = GitHubJson.parseObject(treeRes.body)
        val newTreeSha = GitHubJson.str(treeJson, "sha")?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalStateException("Missing new tree SHA"))

        val baseBlobSha = GitHubJson.arr(treeJson, "tree").orEmpty()
            .asSequence()
            .mapNotNull { @Suppress("UNCHECKED_CAST") (it as? Map<String, Any?>) }
            .firstOrNull { GitHubJson.str(it, "path") == "$dirPath/$BASE_FILE_NAME" }
            ?.let { GitHubJson.str(it, "sha") }

        val movedSha = GitHubGitApi.createCommitAndMoveBranch(
            context = context,
            token = token,
            repoFullName = repoFullName,
            branch = branch,
            treeSha = newTreeSha,
            message = if (commitParents.isEmpty()) "chore: fold deltas & compact history" else "sync: fold deltas into base",
            parents = commitParents,
            apiBaseUrl = apiBaseUrl,
            expectedHeadSha = headSha,
        ).getOrElse { return Result.failure(it) }
            ?: return Result.success(SquashResult.SKIPPED_CONCURRENT_PUSH)

        val prefs = GitHubAuth.prefs(context)
        val editor = prefs.edit()
            .remove("pdir_etag_$accountIndex")
            .putString("pdir_files_$accountIndex", BASE_FILE_NAME)
            .putString("pfile_wire_${accountIndex}_$BASE_FILE_NAME", foldedBaseWire)
            .putString(GitHubAuth.KEY_LAST_COMMIT_SHA, movedSha)
        if (!baseBlobSha.isNullOrBlank()) {
            editor.putString("pfile_sha_${accountIndex}_$BASE_FILE_NAME", baseBlobSha)
        } else {
            editor.remove("pfile_sha_${accountIndex}_$BASE_FILE_NAME")
        }
        pruneAccountFileCache(editor, prefs, accountIndex, keepFiles = setOf(BASE_FILE_NAME))
        editor.apply()
        return Result.success(SquashResult.COMPACTED)
    }

    private fun verifyDirShasUnchanged(
        token: String,
        repoFullName: String,
        dirPath: String,
        expectedBaseSha: String?,
        expectedDeltaFiles: Map<String, String>,
        apiBaseUrl: String,
    ): Boolean {
        if (expectedDeltaFiles.isEmpty() && expectedBaseSha == null) return true
        val dirCheck = GitHubAuth.apiGet("$apiBaseUrl/repos/$repoFullName/contents/$dirPath", token)
        if (!dirCheck.ok || dirCheck.body == null) return true
        val liveShas = parseDirFiles(dirCheck.body) ?: return true
        if (expectedBaseSha != null && liveShas[BASE_FILE_NAME] != expectedBaseSha) return false
        return liveShas.filterKeys { it != BASE_FILE_NAME } == expectedDeltaFiles
    }

    private fun buildFoldTreeEntries(
        dirPath: String,
        accountIndex: Int,
        foldedBaseWire: String,
        deltaFileNames: Set<String>,
        deleteLegacyProfile: Boolean,
    ): List<Map<String, Any?>> = buildList {
        add(mapOf("path" to "$dirPath/$BASE_FILE_NAME", "mode" to "100644", "type" to "blob", "content" to foldedBaseWire))
        deltaFileNames.forEach { fileName ->
            add(mapOf("path" to "$dirPath/$fileName", "mode" to "100644", "type" to "blob", "sha" to null))
        }
        if (deleteLegacyProfile) {
            add(mapOf("path" to profileFilePath(accountIndex), "mode" to "100644", "type" to "blob", "sha" to null))
        }
    }

    fun resolveDefaultBranch(
        context: Context,
        token: String,
        repoFullName: String,
        apiBaseUrl: String = "https://api.github.com",
    ): Result<String> {
        val prefs = GitHubAuth.prefs(context)
        prefs.getString(GitHubAuth.KEY_REPO_BRANCH, null)?.takeIf { it.isNotBlank() }?.let { return Result.success(it) }
        val res = GitHubGitApi.apiGetChecked(context, "$apiBaseUrl/repos/$repoFullName", token, "Could not inspect repo branch")
            .getOrElse { return Result.failure(it) }
        val branch = GitHubJson.str(GitHubJson.parseObject(res.body!!), "default_branch")?.takeIf { it.isNotBlank() } ?: "main"
        prefs.edit().putString(GitHubAuth.KEY_REPO_BRANCH, branch).apply()
        return Result.success(branch)
    }

    /**
     * Rewrites the branch tip to a single orphan root commit keeping the exact current tree
     * so long-lived sync repos don't accumulate thousands of daily sync commits.
     */
    fun squashCommitHistory(
        context: Context,
        token: String,
        repoFullName: String,
        expectedHeadCommitSha: String? = null,
        apiBaseUrl: String = "https://api.github.com",
    ): Result<SquashResult> {
        val branch = resolveDefaultBranch(context, token, repoFullName, apiBaseUrl).getOrElse { return Result.failure(it) }
        val headSha = GitHubGitApi.fetchBranchHeadSha(context, token, repoFullName, branch, apiBaseUrl).getOrElse { return Result.failure(it) }
        if (expectedHeadCommitSha != null && headSha != expectedHeadCommitSha) {
            return Result.success(SquashResult.SKIPPED_CONCURRENT_PUSH)
        }

        val commitRes = GitHubGitApi.apiGetChecked(context, "$apiBaseUrl/repos/$repoFullName/git/commits/$headSha", token, "Could not read HEAD commit")
            .getOrElse { return Result.failure(it) }
        val commitJson = GitHubJson.parseObject(commitRes.body!!)
            ?: return Result.failure(IllegalStateException("Malformed Git commit response"))
        val treeSha = GitHubJson.str(GitHubJson.obj(commitJson, "tree"), "sha")?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalStateException("Missing tree SHA in Git commit"))
        val parents = GitHubJson.arr(commitJson, "parents")
        if (parents != null && parents.isEmpty()) {
            GitHubAuth.prefs(context).edit().putString(GitHubAuth.KEY_LAST_COMMIT_SHA, headSha).apply()
            return Result.success(SquashResult.ALREADY_SINGLE_COMMIT)
        }

        val movedSha = GitHubGitApi.createCommitAndMoveBranch(
            context = context,
            token = token,
            repoFullName = repoFullName,
            branch = branch,
            treeSha = treeSha,
            message = "chore: compact sync history",
            parents = emptyList(),
            apiBaseUrl = apiBaseUrl,
            expectedHeadSha = headSha,
        ).getOrElse { return Result.failure(it) }

        return Result.success(
            if (movedSha == null) SquashResult.SKIPPED_CONCURRENT_PUSH else SquashResult.COMPACTED
        )
    }

    fun fetchResetEpoch(
        context: Context,
        token: String,
        repoFullName: String,
        apiBaseUrl: String = "https://api.github.com",
    ): Result<ResetSentinel?> {
        val res = GitHubAuth.apiGet("$apiBaseUrl/repos/$repoFullName/contents/${GitHubAuth.RESET_SENTINEL_PATH}", token)
        GitHubGitApi.observeRateLimitHeaders(context, res)
        if (res.code == 404) {
            return Result.success(null)
        }
        if (!res.ok || res.body == null) {
            return Result.failure(IllegalStateException(GitHubAuth.githubError(res, "Could not check reset marker (${res.code})")))
        }
        val raw = GitHubGitApi.decodeContentUtf8(context, GitHubJson.parseObject(res.body)) ?: return Result.success(null)
        val sentinel = GitHubJson.parseObject(raw) ?: return Result.success(null)
        val resetAt = GitHubJson.long(sentinel, "resetAt") ?: 0L
        if (resetAt <= 0L) return Result.success(null)
        return Result.success(ResetSentinel(resetAt = resetAt, device = GitHubJson.str(sentinel, "device")?.takeIf { it.isNotBlank() }))
    }

    /**
     * Replaces the entire GitHub store tree with a single clean reset marker commit
     * (deleting all profile_*.ds1 files and commit history in one `repo`-scoped operation).
     */
    fun resetCloudDatabase(
        context: Context,
        token: String,
        repoFullName: String,
        deviceName: String,
        resetAtMs: Long = SyncClock.nowUtcMs(),
        apiBaseUrl: String = "https://api.github.com",
    ): Result<String> {
        val branch = resolveDefaultBranch(context, token, repoFullName, apiBaseUrl)
            .getOrElse { return Result.failure(it) }
        val initialHeadSha = GitHubGitApi.fetchBranchHeadSha(context, token, repoFullName, branch, apiBaseUrl).getOrNull()

        val sentinelJson = GitHubJson.objString(
            listOf(
                "resetAt" to resetAtMs,
                "device" to deviceName,
            )
        )
        val treeBody = GitHubJson.objString(
            listOf(
                "tree" to listOf(
                    mapOf(
                        "path" to GitHubAuth.RESET_SENTINEL_PATH,
                        "mode" to "100644",
                        "type" to "blob",
                        "content" to sentinelJson,
                    )
                )
            )
        )
        val treeRes = SyncHttp.apiRequest(
            url = "$apiBaseUrl/repos/$repoFullName/git/trees",
            method = "POST",
            jsonBody = treeBody,
            headers = GitHubAuth.authHeaders(token),
            timeoutMs = 15_000,
        )
        GitHubGitApi.observeRateLimitHeaders(context, treeRes)
        if (!treeRes.ok || treeRes.body == null) {
            return Result.failure(IllegalStateException(GitHubAuth.githubError(treeRes, "Could not build empty cloud tree (${treeRes.code})")))
        }
        val newTreeSha = GitHubJson.str(GitHubJson.parseObject(treeRes.body), "sha")
            ?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalStateException("Missing tree SHA while resetting cloud store"))

        val commitSha = GitHubGitApi.createCommitAndMoveBranch(
            context = context,
            token = token,
            repoFullName = repoFullName,
            branch = branch,
            treeSha = newTreeSha,
            message = "chore: reset cloud sync database",
            parents = emptyList(),
            apiBaseUrl = apiBaseUrl,
            expectedHeadSha = initialHeadSha,
        ).getOrElse { return Result.failure(it) }
            ?: return Result.failure(IllegalStateException("Another device synced while resetting. Please try again."))

        return Result.success(commitSha)
    }

    /** Returns true if any profile on this device holds prior GitHub sync state. */
    fun hasAnyCloudSyncState(context: Context): Boolean {
        val prefs = GitHubAuth.prefs(context)
        if (prefs.getLong(GitHubAuth.KEY_DB_EPOCH, 0L) > 0L) return true
        return prefs.all.entries.any { (k, v) ->
            (k.startsWith("last_sync_at_") && (v as? Long ?: 0L) > 0L) ||
                k.startsWith("cached_wire_") ||
                k.startsWith("pdir_files_")
        }
    }

    private fun pruneAccountFileCache(
        editor: SharedPreferences.Editor,
        prefs: SharedPreferences,
        accountIndex: Int,
        keepFiles: Set<String>,
    ) {
        val shaPrefix = "pfile_sha_${accountIndex}_"
        val wirePrefix = "pfile_wire_${accountIndex}_"
        prefs.all.keys.forEach { k ->
            if (k.startsWith(shaPrefix) && k.removePrefix(shaPrefix) !in keepFiles) editor.remove(k)
            if (k.startsWith(wirePrefix) && k.removePrefix(wirePrefix) !in keepFiles) editor.remove(k)
        }
    }

    fun clearCache(context: Context, accountIndex: Int) {
        val prefs = GitHubAuth.prefs(context)
        val editor = prefs.edit()
            .remove("etag_$accountIndex")
            .remove("cached_sha_$accountIndex")
            .remove("cached_wire_$accountIndex")
            .remove("pdir_etag_$accountIndex")
            .remove("pdir_files_$accountIndex")
            .remove("last_local_digest_$accountIndex")
            .remove("last_quick_sig_$accountIndex")
            .remove("last_digest_$accountIndex")
        pruneAccountFileCache(editor, prefs, accountIndex, keepFiles = emptySet())
        editor.apply()
    }

    fun clearAllCaches(context: Context) {
        val prefs = GitHubAuth.prefs(context)
        val prefixes = listOf(
            "etag_",
            "cached_sha_",
            "cached_wire_",
            "pdir_etag_",
            "pdir_files_",
            "pfile_sha_",
            "pfile_wire_",
            "last_local_digest_",
            "last_quick_sig_",
            "last_digest_",
            "backup_wire_",
            "last_sync_at_",
            "last_sync_error_",
        )
        val editor = prefs.edit()
            .remove(GitHubAuth.KEY_PUSH_COUNT)
            .remove(GitHubAuth.KEY_LAST_COMMIT_SHA)
        prefs.all.keys.forEach { k ->
            if (prefixes.any { k.startsWith(it) }) editor.remove(k)
        }
        editor.apply()
    }

    private fun fallbackBackupPayload(
        prefs: SharedPreferences,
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
}
