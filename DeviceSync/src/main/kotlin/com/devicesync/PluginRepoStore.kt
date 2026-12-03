package com.devicesync

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.PROVIDER_STATUS_DOWN
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginWrapper
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.settings.extensions.REPOSITORIES_KEY
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * Manages CloudStream plugins and user repositories for sync: reading, installing,
 * unloading, Android 14+ write-unlocking, and deleting.
 */
object PluginRepoStore {

    private const val SELF_PLUGIN = "DeviceSync"
    private const val FALLBACK_REPO = "https://devicesync.invalid"
    private const val MIN_CS3_ZIP_BYTES = 22L

    private data class CachedFileState(
        val size: Long,
        val mtime: Long,
        val sha: String?,
        val validCs3: Boolean,
    )

    private val pluginFileCache = ConcurrentHashMap<String, CachedFileState>()

    data class RepoAddResult(
        val added: Int,
        val errors: List<String>,
        val resolvedUrls: Map<String, String> = emptyMap(),
    )

    data class ExtensionApplyOutcome(
        val reposAdded: Int = 0,
        val reposDeleted: Int = 0,
        val pluginsDeleted: Int = 0,
        val pluginsRepaired: Int = 0,
        val settingsUpdated: Int = 0,
        val settingsDeleted: Int = 0,
        val resolvedUrls: Map<String, String> = emptyMap(),
        val errors: List<String> = emptyList(),
    )

    fun applyRepoAndPluginChanges(
        context: Context,
        plan: MergePlan,
        enabled: Boolean = true,
        settingsEnabled: Boolean = enabled,
    ): ExtensionApplyOutcome {
        val repoRes = if (enabled && (plan.reposToAdd.isNotEmpty() || plan.reposToDelete.isNotEmpty())) {
            val add = AutoSync.suppressChanges { addRepositories(plan.reposToAdd) }
            val del = AutoSync.suppressChanges { removeRepositories(context, plan.reposToDelete) }
            add to del
        } else {
            RepoAddResult(0, emptyList()) to (0 to emptyList())
        }
        val pluginDel = if (enabled && plan.pluginsToDelete.isNotEmpty()) {
            AutoSync.suppressChanges { deleteCloudPlugins(plan.pluginsToDelete) }
        } else {
            0 to emptyList()
        }
        val settingsOutcome = if (settingsEnabled &&
            (plan.pluginSettingsToWrite.isNotEmpty() || plan.pluginSettingsToDelete.isNotEmpty())
        ) {
            AutoSync.suppressChanges {
                PluginSettingsStore.applyChanges(
                    context = context,
                    writes = plan.pluginSettingsToWrite,
                    deletes = plan.pluginSettingsToDelete,
                )
            }
        } else {
            Triple(0, 0, emptyList())
        }
        return ExtensionApplyOutcome(
            reposAdded = repoRes.first.added,
            reposDeleted = repoRes.second.first,
            pluginsDeleted = pluginDel.first,
            resolvedUrls = repoRes.first.resolvedUrls,
            settingsUpdated = settingsOutcome.first,
            settingsDeleted = settingsOutcome.second,
            errors = repoRes.first.errors + repoRes.second.second + pluginDel.second + settingsOutcome.third,
        )
    }

    /** Returns null until CloudStream finishes loading plugins at boot so unloaded plugins aren't tombstoned. */
    fun installedPluginMapOrNull(): Map<String, Long>? {
        if (!PluginManager.loadedLocalPlugins || !PluginManager.loadedOnlinePlugins) return null
        return installedPlugins().associate { (data, file) ->
            data.internalName to maxOf(file.lastModified(), 1L)
        }
    }

    /** Only tracks user-added repos — built-in prebuilt repos aren't deletable and sync per CloudStream build. */
    fun userRepoUrlsOrNull(): Set<String>? = runCatching {
        val prebuiltCanons = RepositoryManager.PREBUILT_REPOSITORIES
            .mapTo(mutableSetOf()) { MergePlanner.canonicalRepoUrl(it.url) }
        val byCanon = linkedMapOf<String, String>()
        RepositoryManager.getRepositories().forEach { repo ->
            val url = repo.url.trim()
            val canon = MergePlanner.canonicalRepoUrl(url)
            if (canon.isNotBlank() && canon !in prebuiltCanons) {
                byCanon.putIfAbsent(canon, url)
            }
        }
        byCanon.values.toCollection(linkedSetOf())
    }.getOrNull()

    fun readUserRepos(): List<String> = userRepoUrlsOrNull().orEmpty().sorted()

    fun readPlugins(ledger: SyncLedger? = null): List<PluginRecord> {
        val recordedTimes = ledger?.pluginTimes().orEmpty()
        val recordedByCanon = recordedTimes.entries.associate {
            MergePlanner.canonicalPluginKey(it.key) to it.value
        }
        return installedPlugins().mapNotNull { (data, file) ->
            val sha = cachedFileSha256(file) ?: return@mapNotNull null
            val canonKey = MergePlanner.canonicalPluginKey(data.internalName)
            PluginRecord(
                internalName = data.internalName,
                version = data.version,
                fileName = file.name,
                sha256 = sha,
                size = file.length(),
                repositoryUrl = repositoryUrlFor(file)
                    ?: data.url?.substringBeforeLast('/', "")?.takeIf { it.isNotBlank() }
                    ?: FALLBACK_REPO,
                url = data.url,
                updatedAt = recordedTimes[data.internalName]
                    ?: recordedByCanon[canonKey]
                    ?: maxOf(file.lastModified(), 1L),
            )
        }
    }

    fun pluginFileFor(internalName: String): File? =
        installedPlugins().firstOrNull { it.first.internalName.equals(internalName, ignoreCase = true) }?.second

    /** Validates `.cs3` ZIP structure, `manifest.json`, and readable `classes.dex`. */
    fun isValidCs3File(file: File): Boolean {
        if (!file.isFile || file.length() <= MIN_CS3_ZIP_BYTES) return false
        val path = file.absolutePath
        val size = file.length()
        val mtime = file.lastModified()
        val cached = pluginFileCache[path]
        if (cached != null && cached.size == size && cached.mtime == mtime) return cached.validCs3

        val valid = inspectCs3Zip(file)
        pluginFileCache[path] = CachedFileState(size, mtime, cached?.sha, valid)
        return valid
    }

    internal fun inspectCs3Zip(file: File): Boolean = runCatching {
        ZipFile(file).use { zip ->
            val manifestEntry = zip.getEntry("manifest.json") ?: return@runCatching false
            val manifestText = zip.getInputStream(manifestEntry).bufferedReader(Charsets.UTF_8).use {
                it.readText()
            }
            val manifestObj = GitHubJson.parseObject(manifestText) ?: return@runCatching false
            val pluginClass = GitHubJson.str(manifestObj, "pluginClassName")
            if (pluginClass.isNullOrBlank()) return@runCatching false
            val dexEntry = zip.getEntry("classes.dex") ?: return@runCatching false
            zip.getInputStream(dexEntry).use { stream ->
                val head = ByteArray(4)
                val read = stream.read(head)
                read >= 4 && head[0] == 'd'.code.toByte() && head[1] == 'e'.code.toByte() &&
                    head[2] == 'x'.code.toByte() && head[3] == '\n'.code.toByte()
            }
        }
    }.getOrDefault(false)

    private fun isLoadedInManager(file: File): Boolean =
        runCatching { file.absolutePath in PluginManager.plugins }.getOrDefault(false)

    private fun rankPluginPair(data: PluginData, file: File): Long {
        val loaded = if (isLoadedInManager(file)) 1L shl 52 else 0L
        val online = if (data.isOnline) 1L shl 51 else 0L
        val ver = data.version.coerceIn(0, 1_000_000).toLong() shl 28
        val age = (file.lastModified() / 1_000L).coerceIn(0L, (1L shl 28) - 1L)
        return loaded or online or ver or age
    }

    fun installedPlugins(): List<Pair<PluginData, File>> {
        val raw = runCatching {
            PluginManager.getPluginsOnline().toList() + PluginManager.getPluginsLocal().toList()
        }.getOrNull() ?: return emptyList()

        val winners = linkedMapOf<String, Pair<PluginData, File>>()
        raw.forEach { data ->
            if (data.internalName.equals(SELF_PLUGIN, ignoreCase = true)) return@forEach
            val key = MergePlanner.canonicalPluginKey(data.internalName)
            if (key.isEmpty()) return@forEach
            val file = File(data.filePath)
            if (!isValidCs3File(file)) return@forEach
            val cur = winners[key]
            if (cur == null || rankPluginPair(data, file) > rankPluginPair(cur.first, cur.second)) {
                winners[key] = data to file
            }
        }
        return winners.values.toList()
    }

    fun preparePluginTarget(activity: Activity, internalName: String, repositoryUrl: String) {
        val target = PluginManager.getPluginPath(activity, internalName, repositoryUrl)
        unlockPluginFile(target)
    }

    fun addRepositories(urls: List<String>): RepoAddResult {
        if (urls.isEmpty()) return RepoAddResult(0, emptyList())

        var added = 0
        val errors = mutableListOf<String>()
        val resolvedUrls = linkedMapOf<String, String>()

        runBlocking {
            val knownCanons = allRepositories()
                .mapTo(mutableSetOf()) { MergePlanner.canonicalRepoUrl(it.url) }

            urls.forEach { rawUrl ->
                val canon = MergePlanner.canonicalRepoUrl(rawUrl)
                if (canon.isBlank() || rawUrl == FALLBACK_REPO || canon in knownCanons) return@forEach

                try {
                    val resolvedUrl = (RepositoryManager.parseRepoUrl(canon) ?: canon).trim()
                    val resolvedCanon = MergePlanner.canonicalRepoUrl(resolvedUrl)
                    if (resolvedCanon.isBlank() || resolvedCanon in knownCanons) {
                        resolvedUrls[rawUrl] = resolvedUrl
                        return@forEach
                    }
                    val repo = RepositoryManager.parseRepository(resolvedUrl)
                    if (repo == null) {
                        errors += "Repository unreachable: $rawUrl"
                        return@forEach
                    }
                    RepositoryManager.addRepository(
                        RepositoryData(
                            repo.iconUrl ?: "",
                            repo.name,
                            resolvedUrl,
                            repo.description,
                        )
                    )
                    knownCanons += resolvedCanon
                    resolvedUrls[rawUrl] = resolvedUrl
                    added++
                } catch (e: Exception) {
                    errors += "Repository $rawUrl: ${e.message ?: "could not add"}"
                }
            }
        }

        return RepoAddResult(added, errors, resolvedUrls)
    }

    /** Removes user-added repositories deleted on a synced device (prebuilt CloudStream repos stay untouched). */
    fun removeRepositories(context: Context, urls: List<String>): Pair<Int, List<String>> {
        if (urls.isEmpty()) return 0 to emptyList()

        var removed = 0
        val errors = mutableListOf<String>()
        val prebuiltCanons = RepositoryManager.PREBUILT_REPOSITORIES
            .mapTo(mutableSetOf()) { MergePlanner.canonicalRepoUrl(it.url) }
        val userRepos = RepositoryManager.getRepositories().toList()

        runBlocking {
            urls.forEach { rawUrl ->
                val targetCanon = MergePlanner.canonicalRepoUrl(rawUrl)
                if (targetCanon.isBlank() || targetCanon in prebuiltCanons) return@forEach

                val repo = userRepos.firstOrNull { MergePlanner.canonicalRepoUrl(it.url) == targetCanon }
                    ?: run {
                        val parsed = runCatching { RepositoryManager.parseRepoUrl(targetCanon) }.getOrNull()
                        val parsedCanon = parsed?.let(MergePlanner::canonicalRepoUrl)
                        if (parsedCanon != null) {
                            userRepos.firstOrNull { MergePlanner.canonicalRepoUrl(it.url) == parsedCanon }
                        } else null
                    }
                    ?: return@forEach

                try {
                    val repoDir = PluginManager.getPluginPath(context, "__probe__", repo.url).parentFile
                    repoDir?.listFiles()?.forEach(::unlockPluginFile)
                    RepositoryManager.removeRepository(context, repo)
                    removed++
                } catch (e: Exception) {
                    errors += "Repository $rawUrl: ${e.message ?: "could not remove"}"
                }
            }
        }

        return removed to errors
    }

    private fun downloadValidatedPlugin(
        activity: Activity,
        pluginUrl: String,
        pluginHash: String?,
        internalName: String,
        repositoryUrl: String,
        loadPlugin: Boolean,
    ): Boolean {
        preparePluginTarget(activity, internalName, repositoryUrl)
        val targetFile = PluginManager.getPluginPath(activity, internalName, repositoryUrl)
        pluginFileCache.remove(targetFile.absolutePath)
        val downloaded = runBlocking {
            PluginManager.downloadPlugin(
                activity,
                pluginUrl,
                pluginHash,
                internalName,
                repositoryUrl,
                loadPlugin,
            )
        }
        if (!downloaded) return false
        if (!isValidCs3File(targetFile)) {
            pluginFileCache.remove(targetFile.absolutePath)
            unlockPluginFile(targetFile)
            runCatching { runBlocking { PluginManager.deletePlugin(targetFile) } }
            return false
        }
        return true
    }

    private fun findLiveCandidate(
        internalName: String,
        repositoryUrl: String,
        repoCache: MutableMap<String, List<PluginWrapper>>,
    ): PluginWrapper? {
        fun lookupInRepo(repo: RepositoryData): PluginWrapper? {
            val entries = repoCache.getOrPut(repo.url) {
                runCatching { runBlocking { RepositoryManager.getRepoPlugins(repo) } }
                    .getOrNull()
                    .orEmpty()
            }
            return entries.firstOrNull { it.plugin.internalName.equals(internalName, ignoreCase = true) }
        }

        val targetCanon = MergePlanner.canonicalRepoUrl(repositoryUrl)
        val repos = allRepositories().sortedByDescending {
            MergePlanner.canonicalRepoUrl(it.url).equals(targetCanon, ignoreCase = true)
        }
        for (repo in repos) {
            lookupInRepo(repo)?.let { return it }
        }
        if (repositoryUrl.startsWith("http") &&
            repositoryUrl != FALLBACK_REPO &&
            repos.none { MergePlanner.canonicalRepoUrl(it.url).equals(targetCanon, ignoreCase = true) }
        ) {
            lookupInRepo(RepositoryData("", "", repositoryUrl, null))?.let { return it }
        }
        return null
    }

    /**
     * Deduplicates duplicate plugin/repo entries and automatically uninstalls + reinstalls
     * corrupted or broken `.cs3` archives from live repositories or remote records.
     */
    fun repairBrokenAndDuplicatePlugins(
        activity: Activity?,
        context: Context,
        remotePlugins: List<PluginRecord> = emptyList(),
        repairUnloaded: Boolean = false,
    ): Pair<Int, List<String>> {
        var repaired = 0
        val errors = mutableListOf<String>()

        runCatching { deduplicateRepositories(context) }

        val onlineList = runCatching { PluginManager.getPluginsOnline().toList() }.getOrDefault(emptyList())
        val localList = runCatching { PluginManager.getPluginsLocal().toList() }.getOrDefault(emptyList())

        // 1. Clean duplicate app-private online `.cs3` files for the same internalName.
        val healthyGrouped = (onlineList + localList)
            .filter { !it.internalName.equals(SELF_PLUGIN, ignoreCase = true) }
            .groupBy { MergePlanner.canonicalPluginKey(it.internalName) }

        healthyGrouped.values.forEach { group ->
            if (group.size <= 1) return@forEach
            val winner = group
                .filter { isValidCs3File(File(it.filePath)) }
                .maxByOrNull { rankPluginPair(it, File(it.filePath)) }
                ?: return@forEach
            group.forEach { dup ->
                val dupFile = File(dup.filePath)
                if (dup.filePath != winner.filePath && dup.isOnline) {
                    unlockPluginFile(dupFile)
                    pluginFileCache.remove(dupFile.absolutePath)
                    runCatching { runBlocking { PluginManager.deletePlugin(dupFile) } }
                }
            }
        }

        // 2. Detect corrupt `.cs3` files (bad ZIP / 0-byte / HTML 404 / broken dex) or failed-to-load plugins.
        val repoCache = mutableMapOf<String, List<PluginWrapper>>()
        val remoteByKey = remotePlugins.associateBy { MergePlanner.canonicalPluginKey(it.internalName) }
        val safeMode = runCatching { PluginManager.isSafeMode() }.getOrDefault(false)
        val allLoaded = runCatching { PluginManager.loadedOnlinePlugins }.getOrDefault(false)

        val candidatesToHeal = onlineList.filter { data ->
            if (data.internalName.equals(SELF_PLUGIN, ignoreCase = true)) return@filter false
            val file = File(data.filePath)
            val corruptArchive = !isValidCs3File(file)
            if (corruptArchive) return@filter true
            if (repairUnloaded && allLoaded && !safeMode && !isLoadedInManager(file)) {
                val repoUrl = repositoryUrlFor(file) ?: data.url?.substringBeforeLast('/', "").orEmpty()
                val live = findLiveCandidate(data.internalName, repoUrl, repoCache)
                live != null && live.plugin.status != PROVIDER_STATUS_DOWN
            } else {
                false
            }
        }

        candidatesToHeal.forEach { broken ->
            val brokenFile = File(broken.filePath)
            val repoHint = repositoryUrlFor(brokenFile)
                ?: broken.url?.substringBeforeLast('/', "")?.takeIf { it.isNotBlank() }
                ?: remoteByKey[MergePlanner.canonicalPluginKey(broken.internalName)]?.repositoryUrl
                ?: FALLBACK_REPO

            unlockPluginFile(brokenFile)
            pluginFileCache.remove(brokenFile.absolutePath)
            runCatching { runBlocking { PluginManager.deletePlugin(brokenFile) } }

            if (activity == null) return@forEach

            val live = findLiveCandidate(broken.internalName, repoHint, repoCache)
            var ok = false
            var lastError: String? = null
            if (live != null && live.plugin.url.startsWith("http") && live.plugin.status != PROVIDER_STATUS_DOWN) {
                val liveRepoUrl = live.repositoryData.url.ifBlank { repoHint }
                try {
                    ok = downloadValidatedPlugin(
                        activity = activity,
                        pluginUrl = live.plugin.url,
                        pluginHash = live.plugin.fileHash,
                        internalName = live.plugin.internalName,
                        repositoryUrl = liveRepoUrl,
                        loadPlugin = true,
                    )
                } catch (e: Exception) {
                    lastError = e.message
                }
            }
            if (!ok) {
                val fallback = remoteByKey[MergePlanner.canonicalPluginKey(broken.internalName)]
                val fallbackUrl = fallback?.url?.takeIf { it.startsWith("http") }
                    ?: broken.url?.takeIf { it.startsWith("http") }
                if (fallbackUrl != null) {
                    val targetRepo = fallback?.repositoryUrl?.ifBlank { repoHint } ?: repoHint
                    try {
                        ok = downloadValidatedPlugin(
                            activity = activity,
                            pluginUrl = fallbackUrl,
                            pluginHash = fallback?.sha256,
                            internalName = broken.internalName,
                            repositoryUrl = targetRepo,
                            loadPlugin = true,
                        )
                    } catch (e: Exception) {
                        lastError = e.message
                    }
                }
            }
            if (ok) {
                repaired++
            } else {
                errors += "Could not repair ${broken.internalName}${lastError?.let { ": $it" } ?: ""}"
            }
        }

        return repaired to errors
    }

    private fun deduplicateRepositories(context: Context): Int {
        val current = RepositoryManager.getRepositories().toList()
        if (current.size <= 1) return 0
        val prebuiltCanons = RepositoryManager.PREBUILT_REPOSITORIES
            .mapTo(mutableSetOf()) { MergePlanner.canonicalRepoUrl(it.url) }
        val grouped = current.groupBy { MergePlanner.canonicalRepoUrl(it.url) }
        var changed = false
        val deduped = mutableListOf<RepositoryData>()
        grouped.forEach { (canon, group) ->
            if (canon.isBlank() || canon in prebuiltCanons) {
                changed = true
                return@forEach
            }
            if (group.size > 1) {
                changed = true
                val best = group.maxByOrNull { repo ->
                    val dir = PluginManager.getPluginPath(context, "__probe__", repo.url).parentFile
                    dir?.listFiles()?.count { it.extension == "cs3" } ?: 0
                } ?: group.first()
                deduped += best
            } else {
                deduped += group.first()
            }
        }
        if (changed) {
            CloudStreamApp.setKey(REPOSITORIES_KEY, deduped.toTypedArray())
        }
        return (current.size - deduped.size).coerceAtLeast(0)
    }

    fun installCloudPlugins(
        activity: Activity,
        plugins: List<PluginRecord>,
        suppressLocalSkips: Boolean,
        onProgress: (String, Int, Int) -> Unit,
    ): Pair<Int, List<String>> {
        if (plugins.isEmpty()) return 0 to emptyList()

        val uniquePlugins = plugins
            .filter { !it.internalName.equals(SELF_PLUGIN, ignoreCase = true) }
            .groupBy { MergePlanner.canonicalPluginKey(it.internalName) }
            .mapValues { (_, list) ->
                list.maxByOrNull { it.version * 1_000_000_000L + (it.updatedAt.coerceAtLeast(0L) % 1_000_000_000L) }!!
            }
            .values
            .toList()
        if (uniquePlugins.isEmpty()) return 0 to emptyList()

        var installed = 0
        val errors = mutableListOf<String>()
        val repoCache = mutableMapOf<String, List<PluginWrapper>>()

        val total = uniquePlugins.size
        uniquePlugins.forEachIndexed { idx, p ->
            onProgress(p.internalName, idx, total)
            val directUrl = p.url?.takeIf { it.startsWith("http") }
            var ok = false
            var lastError: String? = null

            if (directUrl != null) {
                val targetRepo = p.repositoryUrl.ifBlank { FALLBACK_REPO }
                try {
                    ok = downloadValidatedPlugin(
                        activity = activity,
                        pluginUrl = directUrl,
                        pluginHash = p.sha256,
                        internalName = p.internalName,
                        repositoryUrl = targetRepo,
                        loadPlugin = true,
                    )
                } catch (e: Exception) {
                    lastError = e.message
                }
            }

            if (!ok) {
                val live = findLiveCandidate(p.internalName, p.repositoryUrl, repoCache)
                if (live != null && live.plugin.url.startsWith("http") && live.plugin.status != PROVIDER_STATUS_DOWN) {
                    val liveRepoUrl = live.repositoryData.url.ifBlank { p.repositoryUrl.ifBlank { FALLBACK_REPO } }
                    try {
                        ok = downloadValidatedPlugin(
                            activity = activity,
                            pluginUrl = live.plugin.url,
                            pluginHash = live.plugin.fileHash,
                            internalName = live.plugin.internalName,
                            repositoryUrl = liveRepoUrl,
                            loadPlugin = true,
                        )
                    } catch (e: Exception) {
                        lastError = e.message
                    }
                }
            }

            if (ok) {
                installed++
            } else if (directUrl == null) {
                if (!suppressLocalSkips) {
                    errors += "Skipped ${p.internalName}: local/sideloaded plugin (use Local Wi-Fi Sync)."
                }
            } else {
                errors += "Could not install ${p.internalName}${lastError?.let { ": $it" } ?: ""}"
            }
        }

        return installed to errors
    }

    /** Uninstalls plugins deleted on a synced device (unlocks read-only `.cs3` files first for Android 14+). */
    fun deleteCloudPlugins(internalNames: List<String>): Pair<Int, List<String>> {
        if (internalNames.isEmpty()) return 0 to emptyList()

        var deleted = 0
        val errors = mutableListOf<String>()
        val localFiles = installedPlugins().associate {
            MergePlanner.canonicalPluginKey(it.first.internalName) to it.second
        }

        internalNames.forEach { name ->
            if (name.equals(SELF_PLUGIN, ignoreCase = true)) return@forEach
            val file = localFiles[MergePlanner.canonicalPluginKey(name)] ?: return@forEach
            try {
                unlockPluginFile(file)
                pluginFileCache.remove(file.absolutePath)
                val ok = runBlocking { PluginManager.deletePlugin(file) }
                if (ok) deleted++
                else errors += "Could not remove plugin $name"
            } catch (e: Exception) {
                errors += "Could not remove plugin $name: ${e.message ?: "unknown error"}"
            }
        }
        return deleted to errors
    }

    fun cachedFileSha256(file: File): String? {
        val path = file.absolutePath
        val size = file.length()
        val mtime = file.lastModified()
        val cached = pluginFileCache[path]
        if (cached != null && cached.size == size && cached.mtime == mtime && cached.sha != null) return cached.sha
        val computed = runCatching { RepositoryManager.sha256(file) }.getOrNull() ?: return null
        val valid = cached?.takeIf { it.size == size && it.mtime == mtime }?.validCs3 ?: inspectCs3Zip(file)
        pluginFileCache[path] = CachedFileState(size, mtime, computed, valid)
        return computed
    }

    fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return "sha256-" + digest.joinToString("") { "%02x".format(it) }
    }

    private fun unlockPluginFile(file: File) {
        runCatching { PluginManager.unloadPlugin(file.absolutePath) }
        if (file.exists()) file.setWritable(true)
    }

    private fun allRepositories(): List<RepositoryData> =
        (RepositoryManager.getRepositories().toList() + RepositoryManager.PREBUILT_REPOSITORIES.toList())
            .distinctBy { MergePlanner.canonicalRepoUrl(it.url) }

    /** Maps a plugin `.cs3` parent folder back to its repository URL across user and prebuilt repos. */
    private fun repositoryUrlFor(file: File): String? {
        val folder = file.parentFile?.name ?: return null
        return allRepositories()
            .firstOrNull { PluginManager.getPluginSanitizedFileName(it.url) == folder }
            ?.url
    }
}
