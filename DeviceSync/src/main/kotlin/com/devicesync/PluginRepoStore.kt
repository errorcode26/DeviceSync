package com.devicesync

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginWrapper
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages CloudStream plugins and user repositories for sync: reading, installing,
 * unloading, Android 14+ write-unlocking, and deleting.
 */
object PluginRepoStore {

    private const val SELF_PLUGIN = "DeviceSync"
    private const val FALLBACK_REPO = "https://devicesync.invalid"

    private data class CachedSha(val size: Long, val mtime: Long, val sha: String)

    private val pluginShaCache = ConcurrentHashMap<String, CachedSha>()

    data class RepoAddResult(
        val added: Int,
        val errors: List<String>,
        val resolvedUrls: Map<String, String> = emptyMap(),
    )

    data class ExtensionApplyOutcome(
        val reposAdded: Int = 0,
        val reposDeleted: Int = 0,
        val pluginsDeleted: Int = 0,
        val resolvedUrls: Map<String, String> = emptyMap(),
        val errors: List<String> = emptyList(),
    )

    fun applyRepoAndPluginChanges(
        context: Context,
        plan: MergePlan,
        enabled: Boolean = true,
    ): ExtensionApplyOutcome {
        if (!enabled || (plan.reposToAdd.isEmpty() && plan.reposToDelete.isEmpty() && plan.pluginsToDelete.isEmpty())) {
            return ExtensionApplyOutcome()
        }
        val repoAdd = AutoSync.suppressChanges { addRepositories(plan.reposToAdd) }
        val repoDel = AutoSync.suppressChanges { removeRepositories(context, plan.reposToDelete) }
        val pluginDel = AutoSync.suppressChanges { deleteCloudPlugins(plan.pluginsToDelete) }
        return ExtensionApplyOutcome(
            reposAdded = repoAdd.added,
            reposDeleted = repoDel.first,
            pluginsDeleted = pluginDel.first,
            resolvedUrls = repoAdd.resolvedUrls,
            errors = repoAdd.errors + repoDel.second + pluginDel.second,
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
        RepositoryManager.getRepositories()
            .asSequence()
            .map { it.url.trim() }
            .filter { url ->
                val canon = MergePlanner.canonicalRepoUrl(url)
                canon.isNotBlank() && canon !in prebuiltCanons
            }
            .toCollection(linkedSetOf())
    }.getOrNull()

    fun readUserRepos(): List<String> = userRepoUrlsOrNull().orEmpty().sorted()

    fun readPlugins(ledger: SyncLedger? = null): List<PluginRecord> {
        val recordedTimes = ledger?.pluginTimes().orEmpty()
        return installedPlugins().mapNotNull { (data, file) ->
            val sha = cachedFileSha256(file) ?: return@mapNotNull null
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
                updatedAt = recordedTimes[data.internalName] ?: maxOf(file.lastModified(), 1L),
            )
        }
    }

    fun pluginFileFor(internalName: String): File? =
        installedPlugins().firstOrNull { it.first.internalName == internalName }?.second

    fun installedPlugins(): List<Pair<PluginData, File>> {
        val raw = runCatching {
            PluginManager.getPluginsOnline().toList() + PluginManager.getPluginsLocal().toList()
        }.getOrNull() ?: return emptyList()

        val seen = mutableSetOf<String>()
        return raw.mapNotNull { data ->
            if (data.internalName.equals(SELF_PLUGIN, ignoreCase = true)) return@mapNotNull null
            if (!seen.add(data.internalName)) return@mapNotNull null
            val file = File(data.filePath)
            if (!file.isFile || file.length() <= 0L) return@mapNotNull null
            data to file
        }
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

    fun installCloudPlugins(
        activity: Activity,
        plugins: List<PluginRecord>,
        suppressLocalSkips: Boolean,
        onProgress: (String, Int, Int) -> Unit,
    ): Pair<Int, List<String>> {
        if (plugins.isEmpty()) return 0 to emptyList()

        var installed = 0
        val errors = mutableListOf<String>()
        val repoCache = mutableMapOf<String, List<PluginWrapper>>()

        fun lookupInRepo(repo: RepositoryData, internalName: String): PluginWrapper? {
            val entries = repoCache.getOrPut(repo.url) {
                runCatching { runBlocking { RepositoryManager.getRepoPlugins(repo) } }
                    .getOrNull()
                    .orEmpty()
            }
            return entries.firstOrNull { it.plugin.internalName.equals(internalName, ignoreCase = true) }
        }

        fun findLiveCandidate(p: PluginRecord): PluginWrapper? {
            val targetCanon = MergePlanner.canonicalRepoUrl(p.repositoryUrl)
            val repos = allRepositories().sortedByDescending {
                MergePlanner.canonicalRepoUrl(it.url).equals(targetCanon, ignoreCase = true)
            }
            for (repo in repos) {
                lookupInRepo(repo, p.internalName)?.let { return it }
            }
            val extraUrl = p.repositoryUrl
            if (extraUrl.startsWith("http") &&
                extraUrl != FALLBACK_REPO &&
                repos.none { MergePlanner.canonicalRepoUrl(it.url).equals(targetCanon, ignoreCase = true) }
            ) {
                lookupInRepo(RepositoryData("", "", extraUrl, null), p.internalName)?.let { return it }
            }
            return null
        }

        val total = plugins.size
        plugins.forEachIndexed { idx, p ->
            if (p.internalName.equals(SELF_PLUGIN, ignoreCase = true)) return@forEachIndexed
            onProgress(p.internalName, idx, total)
            val directUrl = p.url?.takeIf { it.startsWith("http") }
            var ok = false
            var lastError: String? = null

            if (directUrl != null) {
                val targetRepo = p.repositoryUrl.ifBlank { FALLBACK_REPO }
                preparePluginTarget(activity, p.internalName, targetRepo)
                try {
                    ok = runBlocking {
                        PluginManager.downloadPlugin(
                            activity,
                            directUrl,
                            p.sha256,
                            p.internalName,
                            targetRepo,
                            true,
                        )
                    }
                } catch (e: Exception) {
                    lastError = e.message
                }
            }

            if (!ok) {
                val live = findLiveCandidate(p)
                if (live != null && live.plugin.url.startsWith("http")) {
                    val liveRepoUrl = live.repositoryData.url.ifBlank { p.repositoryUrl.ifBlank { FALLBACK_REPO } }
                    preparePluginTarget(activity, live.plugin.internalName, liveRepoUrl)
                    try {
                        ok = runBlocking {
                            PluginManager.downloadPlugin(
                                activity,
                                live.plugin.url,
                                live.plugin.fileHash,
                                live.plugin.internalName,
                                liveRepoUrl,
                                live.plugin.status != 0,
                            )
                        }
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
        val localFiles = installedPlugins().associate { it.first.internalName to it.second }

        internalNames.forEach { name ->
            if (name.equals(SELF_PLUGIN, ignoreCase = true)) return@forEach
            val file = localFiles[name] ?: return@forEach
            try {
                unlockPluginFile(file)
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
        val cached = pluginShaCache[path]
        if (cached != null && cached.size == size && cached.mtime == mtime) return cached.sha
        val computed = runCatching { RepositoryManager.sha256(file) }.getOrNull() ?: return null
        pluginShaCache[path] = CachedSha(size, mtime, computed)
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
