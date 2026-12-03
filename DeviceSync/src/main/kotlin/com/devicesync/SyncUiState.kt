package com.devicesync

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.runtime.mutableStateOf
import com.lagradost.cloudstream3.utils.DataStoreHelper

internal enum class MainTab {
    CLOUD,
    WIFI,
    GUIDE,
}

internal enum class WifiStep {
    HOME,
    HOSTING,
    JOINING,
    CONNECTED,
}

internal data class LocalSummary(
    val deviceName: String,
    val accountName: String,
    val accountIndex: Int,
    val inventory: DeviceInventory,
)

internal data class UiState(
    val tab: MainTab = MainTab.CLOUD,
    val wifiStep: WifiStep = WifiStep.HOME,
    val localSummary: LocalSummary? = null,
    val busy: Boolean = false,
    val busyText: String = "",
    val code: String = "",
    val manualAddress: String = "",
    val showAddress: Boolean = false,
    val scanning: Boolean = false,
    val discovered: List<LanDiscovery.HostInfo> = emptyList(),
    val selectedHost: LanDiscovery.HostInfo? = null,
    val error: String? = null,
    val preview: SyncPreview? = null,
    val previewLoading: Boolean = false,
    val scope: SyncScope = SyncScope.ALL,
    val syncing: Boolean = false,
    val progress: Float = 0f,
    val progressText: String = "",
    val result: SyncResult? = null,
    val hostCode: String? = null,
    val hostAddress: String? = null,
    val hostPort: Int = 0,
    val codeRemainingSeconds: Int = 0,
    val codeExpired: Boolean = false,
    val peerName: String? = null,
    val connected: Boolean = false,
    val cloudAccount: GitHubSync.AccountState? = null,
    val deviceFlow: GitHubSync.DeviceFlowSession? = null,
    val cloudStartingAuth: Boolean = false,
    val showPatInput: Boolean = false,
    val patInput: String = "",
    val tokenDropUrl: String? = null,
    val tokenDropNote: String? = null,
    val cloudPreview: SyncPreview? = null,
    val cloudPreviewLoading: Boolean = false,
    val cloudSyncing: Boolean = false,
    val cloudProgress: Float = 0f,
    val cloudProgressText: String = "",
    val cloudResult: SyncResult? = null,
    val cloudError: String? = null,
    val localProfiles: List<GitHubSync.ProfileSyncInfo> = emptyList(),
    val selfDeviceId: String = "",
    val deviceLabelInput: String = "",
    val showDeviceRename: Boolean = false,
    val cloudMaintenanceBusy: Boolean = false,
    val cloudNotice: String? = null,
) {
    val anySyncing: Boolean get() = syncing || cloudSyncing || cloudMaintenanceBusy
}

/**
 * Owns all Compose UI state and background operations for Cloud, Wi-Fi, and Guide tabs.
 */
internal class SyncUiController(
    private val activity: Activity,
    private val onClose: () -> Unit,
) {

    val state = mutableStateOf(UiState())

    private val handler = Handler(Looper.getMainLooper())
    private var ticker: Runnable? = null
    private var closed = false
    private var scanGeneration = 0
    private var authGeneration = 0
    private var tokenDropGeneration = 0
    private var tokenDropServer: LocalTokenDropServer? = null

    fun start() {
        val account = GitHubSync.accountState(activity)
        val profiles = GitHubSync.localProfiles(activity)
        val devId = GitHubSync.deviceId(activity)
        val customLabel = GitHubSync.customDeviceName(activity)
        GitHubSync.deviceName(activity)
        state.value = state.value.copy(
            cloudAccount = account,
            localProfiles = profiles,
            selfDeviceId = devId,
            deviceLabelInput = customLabel,
        )
        refreshLocalSummary()
        if (account.signedIn) {
            loadCloudPreview(clearFirst = true)
        }

        val runnable = object : Runnable {
            override fun run() {
                if (closed) return
                if (activity.isDestroyed || activity.isFinishing) {
                    stop()
                    return
                }
                syncFromSession()
                handler.postDelayed(this, 500)
            }
        }
        ticker = runnable
        handler.postDelayed(runnable, 300)
    }

    fun stop() {
        closed = true
        authGeneration++
        stopTokenDropServer()
        ticker?.let { handler.removeCallbacks(it) }
        ticker = null
        SyncSession.stop()
        if (DeviceSyncPlugin.currentActivity === activity) {
            DeviceSyncPlugin.currentActivity = null
        }
    }

    fun refreshLocalSummary() {
        Thread {
            val summary = runCatching {
                LocalSummary(
                    deviceName = SyncSession.deviceName,
                    accountName = SyncData.currentAccountName(),
                    accountIndex = DataStoreHelper.selectedKeyIndex,
                    inventory = SyncData.inventory(),
                )
            }.getOrNull()
            val cloud = GitHubSync.accountState(activity)
            val profiles = GitHubSync.localProfiles(activity)
            handler.post {
                if (!closed) {
                    state.value = state.value.copy(
                        localSummary = summary ?: state.value.localSummary,
                        cloudAccount = cloud,
                        localProfiles = if (profiles.isNotEmpty()) profiles else state.value.localProfiles,
                    )
                }
            }
        }.apply { isDaemon = true }.start()
    }

    // ------------------------------------------------------------- navigation

    fun selectTab(tab: MainTab) {
        val current = state.value
        if (current.anySyncing || current.tab == tab) return

        if (current.tab == MainTab.WIFI && current.wifiStep != WifiStep.HOME) {
            scanGeneration++
            SyncSession.stop()
        }
        if (current.tab == MainTab.CLOUD && current.deviceFlow != null) {
            authGeneration++
        }
        if (current.tab == MainTab.CLOUD && current.showPatInput) {
            stopTokenDropServer()
        }

        state.value = current.copy(
            tab = tab,
            wifiStep = if (current.tab == MainTab.WIFI) WifiStep.HOME else current.wifiStep,
            busy = false,
            scanning = false,
            error = null,
            deviceFlow = null,
            cloudStartingAuth = false,
            showPatInput = if (current.tab == MainTab.CLOUD) false else current.showPatInput,
            tokenDropUrl = if (current.tab == MainTab.CLOUD) null else current.tokenDropUrl,
            tokenDropNote = if (current.tab == MainTab.CLOUD) null else current.tokenDropNote,
        )

        if (tab == MainTab.CLOUD && current.cloudAccount?.signedIn == true && current.cloudPreview == null) {
            loadCloudPreview(clearFirst = true)
        }
    }

    fun back() {
        val current = state.value
        if (current.anySyncing) return

        when {
            current.tab == MainTab.CLOUD && current.deviceFlow != null -> {
                authGeneration++
                state.value = current.copy(
                    deviceFlow = null,
                    cloudStartingAuth = false,
                    cloudError = null,
                )
            }
            current.tab == MainTab.CLOUD && current.showPatInput -> {
                showPatSetup(false)
            }
            current.tab == MainTab.WIFI && current.wifiStep != WifiStep.HOME -> wifiHome()
            current.tab != MainTab.CLOUD -> selectTab(MainTab.CLOUD)
            else -> onClose()
        }
    }

    fun wifiHome() {
        if (state.value.syncing) return
        scanGeneration++
        SyncSession.stop()
        state.value = state.value.copy(
            tab = MainTab.WIFI,
            wifiStep = WifiStep.HOME,
            busy = false,
            busyText = "",
            scanning = false,
            discovered = emptyList(),
            selectedHost = null,
            error = null,
            preview = null,
            previewLoading = false,
            syncing = false,
            progress = 0f,
            progressText = "",
            result = null,
            hostCode = null,
            hostAddress = null,
            hostPort = 0,
            codeRemainingSeconds = 0,
            codeExpired = false,
            peerName = null,
            connected = false,
        )
        refreshLocalSummary()
    }

    // --------------------------------------------------------------- wifi tab

    fun hostWifi() {
        val code = SyncSession.host()
        if (code == null) {
            state.value = state.value.copy(
                error = "Could not start the local Wi-Fi server. Another app may be using the port.",
            )
            return
        }
        state.value = state.value.copy(
            tab = MainTab.WIFI,
            wifiStep = WifiStep.HOSTING,
            hostCode = code,
            hostAddress = SyncSession.hostAddress,
            hostPort = SyncSession.hostPort,
            codeRemainingSeconds = SyncSession.codeRemainingSeconds,
            codeExpired = false,
            peerName = null,
            connected = false,
            syncing = false,
            progress = 0f,
            progressText = "",
            result = null,
            error = null,
        )
    }

    fun enterWifiCode() {
        state.value = state.value.copy(
            tab = MainTab.WIFI,
            wifiStep = WifiStep.JOINING,
            code = "",
            manualAddress = "",
            showAddress = false,
            discovered = emptyList(),
            selectedHost = null,
            error = null,
        )
        scanDevices()
    }

    fun scanDevices() {
        val gen = ++scanGeneration
        state.value = state.value.copy(scanning = true)
        Thread {
            val found = LanDiscovery.discover(timeoutMs = 2_500)
            handler.post {
                if (closed || gen != scanGeneration) return@post
                val currentSelected = state.value.selectedHost
                val keptSelection = currentSelected?.let { sel ->
                    found.firstOrNull { it.address == sel.address && it.port == sel.port }
                }
                state.value = state.value.copy(
                    scanning = false,
                    discovered = found,
                    selectedHost = keptSelection,
                )
            }
        }.apply { isDaemon = true }.start()
    }

    fun selectHost(host: LanDiscovery.HostInfo) {
        val current = state.value.selectedHost
        val next = if (current?.address == host.address && current.port == host.port) null else host
        state.value = state.value.copy(
            selectedHost = next,
            showAddress = if (next != null) false else state.value.showAddress,
            manualAddress = if (next != null) "" else state.value.manualAddress,
            error = null,
        )
    }

    fun toggleAddress() {
        val nextShow = !state.value.showAddress
        state.value = state.value.copy(
            showAddress = nextShow,
            selectedHost = if (nextShow) null else state.value.selectedHost,
            error = null,
        )
    }

    fun setAddress(value: String) {
        state.value = state.value.copy(
            manualAddress = value,
            selectedHost = if (value.isNotBlank()) null else state.value.selectedHost,
            error = null,
        )
    }

    fun setCode(value: String) {
        state.value = state.value.copy(
            code = value.filter { it.isDigit() }.take(SyncSession.PAIR_CODE_LENGTH),
            error = null,
        )
    }

    fun joinWifi() {
        val current = state.value
        if (current.busy) return
        if (current.code.length != SyncSession.PAIR_CODE_LENGTH) {
            state.value = current.copy(error = "Enter the ${SyncSession.PAIR_CODE_LENGTH}-digit code shown on the host device.")
            return
        }
        val manual = current.manualAddress.ifBlank { null }
        if (manual != null && SyncSession.parseHost(manual) == null) {
            state.value = current.copy(error = "Enter a valid address like 192.168.1.50")
            return
        }

        val chosen = if (manual == null) current.selectedHost else null
        val initialText = if (chosen != null) "Connecting to ${chosen.name}..." else "Connecting..."
        state.value = current.copy(busy = true, busyText = initialText, error = null)

        Thread {
            val result = SyncSession.join(
                code = current.code,
                manualHost = manual,
                selected = chosen,
                onProgress = { text ->
                    handler.post {
                        if (!closed) state.value = state.value.copy(busyText = text)
                    }
                },
            )
            handler.post {
                if (closed) return@post
                when (result) {
                    is SyncSession.JoinResult.Success -> {
                        scanGeneration++
                        state.value = state.value.copy(
                            wifiStep = WifiStep.CONNECTED,
                            busy = false,
                            busyText = "",
                            scanning = false,
                            peerName = result.name,
                            error = null,
                            result = null,
                            syncing = false,
                            progress = 0f,
                            progressText = "",
                        )
                        loadWifiPreview(clearFirst = true)
                    }
                    is SyncSession.JoinResult.Failure -> state.value = state.value.copy(
                        busy = false,
                        busyText = "",
                        error = result.reason,
                    )
                }
            }
        }.apply { isDaemon = true }.start()
    }

    fun loadWifiPreview(clearFirst: Boolean = true) {
        state.value = state.value.copy(
            preview = if (clearFirst) null else state.value.preview,
            previewLoading = clearFirst,
        )
        Thread {
            val peer = SyncSession.fetchPeerManifest()
            val local = SyncData.manifest(SyncSession.deviceName)
            val preview = peer?.let { SyncPreview.from(local, it) }
            handler.post {
                if (closed) return@post
                state.value = state.value.copy(
                    preview = preview ?: state.value.preview,
                    previewLoading = false,
                    error = if (peer == null && clearFirst) {
                        "Could not reach the other device's status. You can still sync."
                    } else {
                        state.value.error
                    },
                )
            }
        }.apply { isDaemon = true }.start()
    }

    fun startWifiSync() {
        val current = state.value
        if (current.syncing || current.previewLoading) return
        if (!current.scope.any) {
            state.value = current.copy(error = "Select at least one category to sync.")
            return
        }
        if (current.preview?.accountsMatch == false) {
            state.value = current.copy(error = "Both devices must be on the same CloudStream profile.")
            return
        }

        state.value = current.copy(
            syncing = true,
            progress = 0f,
            progressText = "Starting...",
            result = null,
            error = null,
        )

        SyncSession.startGuestSync(activity, current.scope) { result ->
            if (closed) return@startGuestSync
            state.value = state.value.copy(
                syncing = false,
                progress = 1f,
                progressText = "",
                result = result,
            )
            refreshLocalSummary()
            if (result.ok) loadWifiPreview(clearFirst = false)
        }
    }

    fun clearWifiError() {
        state.value = state.value.copy(error = null)
    }

    private fun syncFromSession() {
        val current = state.value
        if (current.tab != MainTab.WIFI) return
        val next = when (current.wifiStep) {
            WifiStep.HOSTING -> current.copy(
                hostCode = SyncSession.code,
                hostAddress = SyncSession.hostAddress,
                hostPort = SyncSession.hostPort,
                codeRemainingSeconds = SyncSession.codeRemainingSeconds,
                codeExpired = SyncSession.codeExpired,
                peerName = SyncSession.peerName,
                connected = SyncSession.peerName != null,
                syncing = SyncSession.syncing,
                progress = SyncSession.progress,
                progressText = SyncSession.syncStatus,
                result = SyncSession.lastResult,
            )
            WifiStep.CONNECTED -> current.copy(
                syncing = SyncSession.syncing,
                progress = SyncSession.progress,
                progressText = if (SyncSession.syncing) SyncSession.syncStatus else "",
                result = SyncSession.lastResult ?: current.result,
            )
            else -> current
        }
        if (next != current) state.value = next
    }

    // ------------------------------------------------------------------ scope

    fun setPlugins(value: Boolean) {
        state.value = state.value.copy(scope = state.value.scope.copy(plugins = value))
    }

    fun setPluginSettings(value: Boolean) {
        state.value = state.value.copy(scope = state.value.scope.copy(pluginSettings = value))
    }

    fun setHistory(value: Boolean) {
        state.value = state.value.copy(scope = state.value.scope.copy(history = value))
    }

    fun setBookmarks(value: Boolean) {
        state.value = state.value.copy(scope = state.value.scope.copy(bookmarks = value))
    }

    // -------------------------------------------------------------- cloud tab

    fun startCloudSignIn() {
        if (state.value.cloudStartingAuth) return
        val gen = ++authGeneration
        stopTokenDropServer()
        state.value = state.value.copy(
            cloudStartingAuth = true,
            deviceFlow = null,
            showPatInput = false,
            tokenDropUrl = null,
            tokenDropNote = null,
            cloudError = null,
        )
        Thread {
            val started = GitHubAuth.startDeviceFlow()
            handler.post {
                if (closed || gen != authGeneration) return@post
                started.fold(
                    onSuccess = { session ->
                        state.value = state.value.copy(
                            cloudStartingAuth = false,
                            deviceFlow = session,
                            cloudError = null,
                        )
                        pollCloudAuth(gen, session)
                    },
                    onFailure = { err ->
                        val msg = err.message ?: "Could not start GitHub login."
                        val openPat = msg.contains("busy", ignoreCase = true) ||
                            msg.contains("limit", ignoreCase = true) ||
                            msg.contains("token", ignoreCase = true) ||
                            msg.contains("configured", ignoreCase = true)
                        state.value = state.value.copy(
                            cloudStartingAuth = false,
                            showPatInput = if (openPat) true else state.value.showPatInput,
                            cloudError = msg,
                        )
                        if (openPat) startTokenDropServer()
                    },
                )
            }
        }.apply { isDaemon = true }.start()
    }

    private fun pollCloudAuth(gen: Int, session: GitHubSync.DeviceFlowSession) {
        var intervalSec = session.intervalSeconds
        Thread {
            val deadline = System.currentTimeMillis() + session.expiresInSeconds * 1000L
            while (!closed && gen == authGeneration && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(intervalSec * 1000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (closed || gen != authGeneration) break

                when (val poll = GitHubAuth.pollDeviceFlow(activity, session)) {
                    is GitHubSync.AuthPollResult.Authorized -> {
                        val account = GitHubSync.accountState(activity)
                        handler.post {
                            if (closed || gen != authGeneration) return@post
                            state.value = state.value.copy(
                                deviceFlow = null,
                                cloudAccount = account,
                                cloudError = null,
                            )
                            loadCloudPreview(clearFirst = true)
                        }
                        break
                    }
                    is GitHubSync.AuthPollResult.Pending -> Unit
                    is GitHubSync.AuthPollResult.SlowDown -> intervalSec = poll.intervalSeconds
                    is GitHubSync.AuthPollResult.Failed -> {
                        handler.post {
                            if (closed || gen != authGeneration) return@post
                            state.value = state.value.copy(
                                deviceFlow = null,
                                cloudError = poll.reason,
                            )
                        }
                        break
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    fun openVerificationBrowser(uri: String, userCode: String) {
        runCatching {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("GitHub code", userCode))
            Toast.makeText(activity, "Code $userCode copied", Toast.LENGTH_SHORT).show()
        }
        openUrlInBrowser(uri, fallbackHint = "Open $uri on your phone and enter $userCode")
    }

    fun openUrlInBrowser(uri: String, fallbackHint: String = "Open $uri in a browser") {
        val opened = runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
            true
        }.getOrDefault(false)
        if (!opened) {
            Toast.makeText(activity, fallbackHint, Toast.LENGTH_LONG).show()
        }
    }

    fun showPatSetup(show: Boolean = true) {
        if (show) {
            authGeneration++
            state.value = state.value.copy(
                showPatInput = true,
                deviceFlow = null,
                cloudStartingAuth = false,
                tokenDropNote = null,
                cloudError = null,
            )
            startTokenDropServer()
        } else {
            stopTokenDropServer()
            state.value = state.value.copy(
                showPatInput = false,
                tokenDropUrl = null,
                tokenDropNote = null,
                cloudError = null,
            )
        }
    }

    fun refreshTokenDropQr() {
        if (!state.value.showPatInput) return
        startTokenDropServer()
    }

    private fun startTokenDropServer() {
        val gen = ++tokenDropGeneration
        tokenDropServer?.stop()
        tokenDropServer = null
        state.value = state.value.copy(tokenDropUrl = null, tokenDropNote = null)

        val devName = GitHubSync.deviceName(activity)
        Thread({
            val server = LocalTokenDropServer(
                deviceName = devName,
                githubTokenUrl = GitHubAuth.patNewUrl(devName),
                onValidateToken = { token -> GitHubAuth.verifyAndSaveToken(activity, token) },
                onAccepted = { auth ->
                    handler.post {
                        if (closed || gen != tokenDropGeneration) return@post
                        tokenDropServer = null
                        state.value = state.value.copy(
                            cloudStartingAuth = false,
                            showPatInput = false,
                            patInput = "",
                            tokenDropUrl = null,
                            tokenDropNote = null,
                            cloudAccount = GitHubSync.accountState(activity),
                            cloudError = null,
                        )
                        Toast.makeText(activity, "Connected as @${auth.username}", Toast.LENGTH_SHORT).show()
                        loadCloudPreview(clearFirst = true)
                    }
                },
                onRejected = { reason ->
                    handler.post {
                        if (closed || gen != tokenDropGeneration) return@post
                        state.value = state.value.copy(tokenDropNote = "Phone error: $reason")
                    }
                },
            )
            val url = server.start()
            handler.post {
                if (closed || gen != tokenDropGeneration) {
                    server.stop()
                    return@post
                }
                tokenDropServer = if (url != null) server else null
                state.value = state.value.copy(
                    tokenDropUrl = url,
                    tokenDropNote = if (url == null) "No local Wi-Fi IP found — QR opens GitHub directly" else null,
                )
            }
        }, "TokenDropStart").apply { isDaemon = true }.start()
    }

    private fun stopTokenDropServer() {
        tokenDropGeneration++
        tokenDropServer?.stop()
        tokenDropServer = null
    }

    fun setPatInput(value: String) {
        state.value = state.value.copy(patInput = value, cloudError = null)
    }

    fun savePat() {
        val raw = state.value.patInput.trim()
        if (raw.isBlank() || state.value.cloudStartingAuth) return
        state.value = state.value.copy(cloudStartingAuth = true, cloudError = null)
        Thread {
            val res = GitHubAuth.verifyAndSaveToken(activity, raw)
            handler.post {
                if (closed) return@post
                when (res) {
                    is GitHubSync.AuthPollResult.Authorized -> {
                        stopTokenDropServer()
                        state.value = state.value.copy(
                            cloudStartingAuth = false,
                            showPatInput = false,
                            patInput = "",
                            tokenDropUrl = null,
                            tokenDropNote = null,
                            cloudAccount = GitHubSync.accountState(activity),
                            cloudError = null,
                        )
                        loadCloudPreview(clearFirst = true)
                    }
                    is GitHubSync.AuthPollResult.Failed -> state.value = state.value.copy(
                        cloudStartingAuth = false,
                        cloudError = res.reason,
                    )
                    else -> state.value = state.value.copy(cloudStartingAuth = false)
                }
            }
        }.apply { isDaemon = true }.start()
    }

    fun setAutoSync(enabled: Boolean) {
        GitHubSync.setAutoSync(activity, enabled)
        state.value = state.value.copy(cloudAccount = GitHubSync.accountState(activity))
    }

    fun setAutoSyncPlugins(enabled: Boolean) {
        GitHubSync.setAutoSyncPlugins(activity, enabled)
        state.value = state.value.copy(cloudAccount = GitHubSync.accountState(activity))
    }

    fun setCommitSquashEvery(every: Int) {
        GitHubSync.setCommitSquashEvery(activity, every)
        state.value = state.value.copy(cloudAccount = GitHubSync.accountState(activity))
    }

    fun cleanCommitHistoryNow() {
        val current = state.value
        if (current.anySyncing) return
        state.value = current.copy(cloudMaintenanceBusy = true, cloudError = null, cloudNotice = null)
        Thread {
            val res = GitHubSync.cleanCommitHistoryNow(activity)
            handler.post {
                if (closed) return@post
                state.value = state.value.copy(
                    cloudMaintenanceBusy = false,
                    cloudAccount = GitHubSync.accountState(activity),
                    cloudError = res.exceptionOrNull()?.message,
                    cloudNotice = res.getOrNull(),
                )
            }
        }.apply { isDaemon = true }.start()
    }

    fun resetCloudDatabase() {
        val current = state.value
        if (current.anySyncing) return
        state.value = current.copy(
            cloudMaintenanceBusy = true,
            cloudError = null,
            cloudNotice = null,
            cloudResult = null,
        )
        Thread {
            val res = GitHubSync.resetCloudDatabase(activity)
            handler.post {
                if (closed) return@post
                state.value = state.value.copy(
                    cloudMaintenanceBusy = false,
                    cloudAccount = GitHubSync.accountState(activity),
                    cloudPreview = if (res.isSuccess) null else state.value.cloudPreview,
                    cloudError = res.exceptionOrNull()?.message,
                    cloudNotice = res.getOrNull(),
                )
                refreshLocalSummary()
                if (res.isSuccess) loadCloudPreview(clearFirst = true)
            }
        }.apply { isDaemon = true }.start()
    }

    fun loadCloudPreview(clearFirst: Boolean = true) {
        state.value = state.value.copy(
            cloudPreview = if (clearFirst) null else state.value.cloudPreview,
            cloudPreviewLoading = true,
            cloudError = if (clearFirst) null else state.value.cloudError,
        )
        Thread {
            val res = GitHubSync.fetchPreview(activity)
            val account = GitHubSync.accountState(activity)
            handler.post {
                if (closed) return@post
                state.value = state.value.copy(
                    cloudAccount = account,
                    cloudPreview = if (res.isSuccess) res.getOrNull() else state.value.cloudPreview,
                    cloudPreviewLoading = false,
                    cloudError = if (res.isSuccess) null else (res.exceptionOrNull()?.message ?: state.value.cloudError),
                )
            }
        }.apply { isDaemon = true }.start()
    }

    fun startCloudSync(direction: GitHubSync.SyncDirection = GitHubSync.SyncDirection.BOTH) {
        val initialText = when (direction) {
            GitHubSync.SyncDirection.PULL_ONLY -> "Downloading from GitHub..."
            GitHubSync.SyncDirection.PUSH_ONLY -> "Uploading to GitHub..."
            GitHubSync.SyncDirection.BOTH -> "Syncing with GitHub..."
        }
        runCloudOperation(initialText) { scope, onProgress ->
            GitHubSync.syncNow(
                context = activity,
                activity = activity,
                scope = scope,
                isBackground = false,
                direction = direction,
                onProgress = onProgress,
            )
        }
    }

    fun repairCloudDatabase() {
        runCloudOperation("Repairing & syncing...") { scope, onProgress ->
            GitHubSync.repairAndSync(
                context = activity,
                activity = activity,
                scope = scope,
                onProgress = onProgress,
            )
        }
    }

    private fun runCloudOperation(
        initialText: String,
        action: (SyncScope, (String, Float) -> Unit) -> SyncResult,
    ) {
        val current = state.value
        if (current.anySyncing) return
        if (!current.scope.any) {
            state.value = current.copy(cloudError = "Select at least one category to sync.")
            return
        }
        state.value = current.copy(
            cloudSyncing = true,
            cloudProgress = 0f,
            cloudProgressText = initialText,
            cloudResult = null,
            cloudError = null,
            cloudNotice = null,
        )
        Thread {
            val result = action(current.scope) { msg, frac ->
                handler.post {
                    if (!closed) {
                        state.value = state.value.copy(cloudProgressText = msg, cloudProgress = frac)
                    }
                }
            }
            handler.post {
                if (closed) return@post
                state.value = state.value.copy(
                    cloudSyncing = false,
                    cloudProgress = 1f,
                    cloudProgressText = "",
                    cloudResult = result,
                    cloudError = if (result.ok) null else result.message,
                    cloudAccount = GitHubSync.accountState(activity),
                )
                refreshLocalSummary()
                if (result.ok) loadCloudPreview(clearFirst = false)
            }
        }.apply { isDaemon = true }.start()
    }

    fun toggleDeviceRename() {
        val next = !state.value.showDeviceRename
        state.value = state.value.copy(
            showDeviceRename = next,
            deviceLabelInput = if (next) GitHubSync.customDeviceName(activity) else state.value.deviceLabelInput,
        )
    }

    fun setDeviceLabelInput(value: String) {
        state.value = state.value.copy(deviceLabelInput = value.take(28))
    }

    fun saveDeviceLabel() {
        val raw = state.value.deviceLabelInput
        GitHubSync.setCustomDeviceName(activity, raw)
        val saved = GitHubSync.customDeviceName(activity)
        state.value = state.value.copy(
            deviceLabelInput = saved,
            showDeviceRename = false,
        )
        refreshLocalSummary()
        if (state.value.cloudAccount?.signedIn == true && !state.value.cloudSyncing) {
            startCloudSync(GitHubSync.SyncDirection.BOTH)
        } else {
            Toast.makeText(
                activity,
                if (saved.isBlank()) "Using default (${SyncSession.modelName})" else "Device named \"$saved\"",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    fun switchProfile(targetIndex: Int) {
        if (state.value.anySyncing) return
        val currentIdx = state.value.localSummary?.accountIndex ?: DataStoreHelper.selectedKeyIndex
        if (currentIdx == targetIndex) return
        if (GitHubSync.switchProfile(activity, targetIndex)) {
            refreshLocalSummary()
            if (state.value.cloudAccount?.signedIn == true) {
                state.value = state.value.copy(cloudPreview = null, cloudResult = null, cloudError = null)
                loadCloudPreview(clearFirst = true)
            }
            if (state.value.wifiStep == WifiStep.CONNECTED) {
                loadWifiPreview(clearFirst = true)
            }
        }
    }

    fun syncAllProfiles() {
        runCloudOperation("Syncing all profiles...") { scope, onProgress ->
            GitHubSync.syncAllProfiles(
                context = activity,
                activity = activity,
                scope = scope,
                onProgress = onProgress,
            )
        }
    }

    fun clearCloudError() {
        state.value = state.value.copy(cloudError = null)
    }

    fun clearCloudNotice() {
        state.value = state.value.copy(cloudNotice = null)
    }

    fun signOutCloud() {
        if (state.value.anySyncing) return
        authGeneration++
        GitHubAuth.signOut(activity)
        state.value = state.value.copy(
            cloudAccount = GitHubSync.accountState(activity),
            deviceFlow = null,
            cloudPreview = null,
            cloudResult = null,
            cloudError = null,
            cloudNotice = null,
        )
    }
}
