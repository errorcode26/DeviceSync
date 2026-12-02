package com.devicesync

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun CloudTabContent(
    state: UiState,
    controller: SyncUiController,
    isWide: Boolean = false,
) {
    val account = state.cloudAccount
    if (account == null || !account.signedIn) {
        CloudSignedOutContent(state, controller, isWide)
        return
    }
    CloudSignedInContent(account, state, controller, isWide)
}

@Composable
private fun CloudSignedOutContent(
    state: UiState,
    controller: SyncUiController,
    isWide: Boolean,
) {
    val flow = state.deviceFlow
    if (flow != null) {
        val primaryFocus = remember { FocusRequester() }
        LaunchedEffect(flow.deviceCode) { runCatching { primaryFocus.requestFocus() } }

        val targetUrl = flow.verificationUriComplete ?: flow.verificationUri
        val codeBlock: @Composable () -> Unit = {
            SurfaceCard {
                StatusPill("GITHUB LOGIN", ACCENT, SURFACE_SELECTED)
                Spacer(Modifier.height(10.dp))
                Label("Enter code on GitHub", 19.sp, TEXT, FontWeight.Bold)
                Spacer(Modifier.height(12.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(SURFACE_ALT)
                        .border(1.dp, BORDER, RoundedCornerShape(14.dp))
                        .padding(vertical = 16.dp, horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = flow.userCode,
                        style = TextStyle(
                            color = ACCENT,
                            fontSize = 34.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 6.sp,
                            textAlign = TextAlign.Center,
                        ),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Label("Waiting for approval...", 13.sp, MUTED)
                Spacer(Modifier.height(12.dp))
                BigButton(
                    text = "Open GitHub & copy code",
                    modifier = Modifier.focusRequester(primaryFocus),
                ) { controller.openVerificationBrowser(targetUrl, flow.userCode) }
                Spacer(Modifier.height(8.dp))
                BigButton("Cancel", primary = false) { controller.back() }
            }
        }

        if (isWide) {
            Row(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth(0.54f)) { codeBlock() }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.fillMaxWidth(1f)) {
                    QrCodeCard(
                        url = targetUrl,
                        title = "Scan QR with phone",
                        subtitle = flow.verificationUri,
                    )
                }
            }
        } else {
            codeBlock()
            Spacer(Modifier.height(12.dp))
            QrCodeCard(
                url = targetUrl,
                title = "TV: scan with phone",
                subtitle = flow.verificationUri,
            )
        }
        return
    }

    val signInFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { signInFocus.requestFocus() } }

    val authCard: @Composable () -> Unit = {
        SurfaceCard {
            StatusPill("PRIVATE CLOUD", OK, OK_BG)
            Spacer(Modifier.height(10.dp))
            Label("Back up to your GitHub", 19.sp, TEXT, FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Label("Stored privately in your account · Syncs across Phone & TV.", 13.sp, MUTED)
            Spacer(Modifier.height(14.dp))

            state.cloudError?.let { err ->
                val suggestToken = err.contains("busy", ignoreCase = true) ||
                    err.contains("limit", ignoreCase = true) ||
                    err.contains("token", ignoreCase = true)
                ErrorHandlerBanner(
                    error = err,
                    primaryActionLabel = if (suggestToken) "Use Token" else "Retry",
                    onPrimaryAction = {
                        if (suggestToken) controller.showPatSetup(true) else controller.startCloudSignIn()
                    },
                    onDismiss = controller::clearCloudError,
                )
                Spacer(Modifier.height(12.dp))
            }

            BigButton(
                text = if (state.cloudStartingAuth) "Contacting GitHub..." else "Sign in with GitHub",
                enabled = !state.cloudStartingAuth,
                modifier = Modifier.focusRequester(signInFocus),
            ) { controller.startCloudSignIn() }

            Spacer(Modifier.height(8.dp))
            BigButton(
                text = if (state.showPatInput) "Hide Token setup" else "Use Personal Token",
                primary = false,
                enabled = !state.cloudStartingAuth,
            ) { controller.showPatSetup(!state.showPatInput) }

            Spacer(Modifier.height(10.dp))
            Label(
                text = if (isWide) {
                    "Quick login scans a code. Personal Token lets you paste straight from your phone over Wi-Fi."
                } else {
                    "Quick login opens GitHub to approve. Personal Token avoids shared login limits."
                },
                size = 12.sp,
                color = MUTED,
            )
        }
    }

    val patCard: @Composable () -> Unit = {
        var showPhoneQr by remember { mutableStateOf(false) }
        val devLabel = state.localSummary?.deviceName ?: SyncSession.deviceName
        val fallbackPatUrl = remember(devLabel) { GitHubSync.patNewUrl(devLabel) }
        SurfaceCard {
            if (isWide) {
                StatusPill("PHONE -> TV DROP", ACCENT, SURFACE_SELECTED)
                Spacer(Modifier.height(8.dp))
            }
            Label("Personal Access Token", 16.sp, TEXT, FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Label(
                text = if (isWide) {
                    "Paste a saved token from your phone, or create one once and keep it safe — one token works on all your devices."
                } else {
                    "Paste a saved token, or create one once ('repo' scope) and save it somewhere safe to reuse on your TV & other devices."
                },
                size = 13.sp,
                color = MUTED,
            )

            if (isWide) {
                Spacer(Modifier.height(10.dp))
                val dropUrl = state.tokenDropUrl
                QrCodeCard(
                    url = dropUrl ?: fallbackPatUrl,
                    title = if (dropUrl != null) "Scan QR with phone" else "Scan to create token",
                    subtitle = if (dropUrl != null) {
                        "Paste existing token or create & save one safely -> Send to TV"
                    } else {
                        state.tokenDropNote ?: "Save the token to reuse across devices, then enter below"
                    },
                )
                Spacer(Modifier.height(8.dp))
                val statusMsg = state.tokenDropNote ?: dropUrl?.let { "Waiting on Wi-Fi ($it)" }
                if (!statusMsg.isNullOrBlank()) {
                    Label(
                        text = statusMsg,
                        size = 12.sp,
                        color = if (state.tokenDropNote != null) WARN else MUTED,
                    )
                    Spacer(Modifier.height(8.dp))
                }
                SectionLabel("OR ENTER MANUALLY")
                Spacer(Modifier.height(6.dp))
                TextInputField(
                    value = state.patInput,
                    placeholder = "ghp_... or github_pat_...",
                    keyboardType = KeyboardType.Password,
                    onValueChange = controller::setPatInput,
                    onDone = { controller.savePat() },
                )
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth()) {
                    BigButton(
                        text = if (state.cloudStartingAuth) "Checking..." else "Save token",
                        enabled = state.patInput.isNotBlank() && !state.cloudStartingAuth,
                        modifier = Modifier.fillMaxWidth(0.62f),
                    ) { controller.savePat() }
                    Spacer(Modifier.width(8.dp))
                    BigButton(
                        text = "New QR",
                        primary = false,
                        enabled = !state.cloudStartingAuth,
                        modifier = Modifier.fillMaxWidth(1f),
                    ) { controller.refreshTokenDropQr() }
                }
            } else {
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth()) {
                    BigButton(
                        text = "Open GitHub",
                        primary = false,
                        modifier = Modifier.fillMaxWidth(0.49f),
                    ) {
                        controller.openUrlInBrowser(
                            GitHubSync.patNewUrl(devLabel),
                            "Open github.com/settings/tokens/new with 'repo' scope",
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    BigButton(
                        text = if (showPhoneQr) "Hide QR" else "Share QR",
                        primary = false,
                        modifier = Modifier.fillMaxWidth(1f),
                    ) { showPhoneQr = !showPhoneQr }
                }
                if (showPhoneQr) {
                    Spacer(Modifier.height(10.dp))
                    QrCodeCard(
                        url = state.tokenDropUrl ?: fallbackPatUrl,
                        title = if (state.tokenDropUrl != null) "Scan from another device" else "Scan to open GitHub",
                        subtitle = state.tokenDropNote ?: "",
                    )
                }
                Spacer(Modifier.height(10.dp))
                TextInputField(
                    value = state.patInput,
                    placeholder = "ghp_... or github_pat_...",
                    keyboardType = KeyboardType.Password,
                    onValueChange = controller::setPatInput,
                    onDone = { controller.savePat() },
                )
                Spacer(Modifier.height(10.dp))
                BigButton(
                    text = if (state.cloudStartingAuth) "Checking token..." else "Save token",
                    enabled = state.patInput.isNotBlank() && !state.cloudStartingAuth,
                ) { controller.savePat() }
            }
        }
    }

    if (isWide) {
        Row(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth(0.52f)) {
                IdentitySummaryCard(state, controller, showSyncAll = false)
                Spacer(Modifier.height(12.dp))
                authCard()
            }
            if (state.showPatInput) {
                Spacer(Modifier.width(16.dp))
                Column(Modifier.fillMaxWidth(1f)) { patCard() }
            }
        }
    } else {
        IdentitySummaryCard(state, controller, showSyncAll = false)
        Spacer(Modifier.height(12.dp))
        authCard()
        if (state.showPatInput) {
            Spacer(Modifier.height(12.dp))
            patCard()
        }
    }
}

@Composable
private fun CloudSignedInContent(
    account: GitHubSync.AccountState,
    state: UiState,
    controller: SyncUiController,
    isWide: Boolean,
) {
    val syncFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { syncFocus.requestFocus() } }
    var optionsOpen by remember { mutableStateOf(false) }

    val activeIdx = state.localSummary?.accountIndex ?: 0
    val activeProfileName = state.localSummary?.accountName ?: "Default"
    val repoText = account.repoFullName ?: "${account.username ?: "github"}/${GitHubSync.REPO_NAME}"
    val syncStatusText = when {
        !account.lastSyncError.isNullOrBlank() -> "Issue: ${account.lastSyncError}"
        account.lastSyncAt > 0L -> "Last synced ${SyncPreview.relative(account.lastSyncAt)}" +
            if (account.autoSync) " · Auto-sync On" else ""
        else -> "Not synced yet"
    }
    val syncStatusColor = when {
        !account.lastSyncError.isNullOrBlank() -> WARN
        account.lastSyncAt > 0L -> OK
        else -> MUTED
    }
    val mismatch = state.cloudPreview?.accountsMatch == false

    val heroAndActions: @Composable () -> Unit = {
        StatusVerdictHero(
            preview = state.cloudPreview,
            loading = state.cloudPreviewLoading,
            remoteLabel = "Cloud",
            emptyTitle = "No backup for $activeProfileName",
            emptyDetail = "Tap Sync Now to create backup #${activeIdx + 1}.",
            repoHeader = repoText,
            lastSyncLabel = syncStatusText,
            lastSyncColor = syncStatusColor,
            onRefresh = {
                if (!state.cloudSyncing && !state.cloudPreviewLoading) {
                    controller.loadCloudPreview(clearFirst = true)
                }
            },
            refreshEnabled = !state.cloudSyncing && !state.cloudPreviewLoading,
        )

        Spacer(Modifier.height(12.dp))
        if (state.cloudSyncing) {
            ProgressBarCard(state.cloudProgress, state.cloudProgressText.ifBlank { "Syncing..." })
            Spacer(Modifier.height(12.dp))
        }

        state.cloudResult?.takeIf { it.ok }?.let {
            ResultCard(it)
            Spacer(Modifier.height(12.dp))
        }

        state.cloudError?.let { err ->
            val action = cloudErrorAction(err, controller)
            ErrorHandlerBanner(
                error = err,
                primaryActionLabel = action.first,
                onPrimaryAction = action.second,
                onDismiss = controller::clearCloudError,
            )
            Spacer(Modifier.height(12.dp))
        }

        BigButton(
            text = "Sync Now",
            enabled = !state.cloudSyncing && state.scope.any && !mismatch,
            modifier = Modifier.focusRequester(syncFocus),
        ) { controller.startCloudSync(GitHubSync.SyncDirection.BOTH) }

        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth()) {
            BigButton(
                text = "Download",
                primary = false,
                enabled = !state.cloudSyncing && state.scope.any && !mismatch,
                modifier = Modifier.fillMaxWidth(0.49f),
            ) { controller.startCloudSync(GitHubSync.SyncDirection.PULL_ONLY) }
            Spacer(Modifier.width(8.dp))
            BigButton(
                text = "Upload",
                primary = false,
                enabled = !state.cloudSyncing && state.scope.any && !mismatch,
                modifier = Modifier.fillMaxWidth(1f),
            ) { controller.startCloudSync(GitHubSync.SyncDirection.PUSH_ONLY) }
        }
    }

    val devicesAndOptions: @Composable () -> Unit = {
        val knownDevices = state.cloudPreview?.knownDevices.orEmpty()
        if (knownDevices.isNotEmpty()) {
            ConnectedDevicesCard(
                devices = knownDevices,
                selfDeviceId = state.selfDeviceId.ifBlank { null },
            )
            Spacer(Modifier.height(12.dp))
        }

        val autoText = if (account.autoSync) "Auto-sync On" else "Auto-sync Off"
        ExpandableOptionsCard(
            title = "Sync options",
            summary = "$autoText · ${scopeSummary(state.scope)}",
            expanded = optionsOpen,
            enabled = !state.cloudSyncing,
            onToggleExpand = { optionsOpen = !optionsOpen },
        ) {
            CheckRow(
                label = "Auto-sync in background",
                checked = account.autoSync,
                enabled = !state.cloudSyncing,
            ) { controller.setAutoSync(!account.autoSync) }

            if (account.autoSync) {
                CheckRow(
                    label = "Auto-sync plugins",
                    checked = account.autoSyncPlugins,
                    enabled = !state.cloudSyncing,
                ) { controller.setAutoSyncPlugins(!account.autoSyncPlugins) }
            }

            Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).height(1.dp).background(BORDER))

            ScopeToggles(
                scope = state.scope,
                enabled = !state.cloudSyncing,
                onPlugins = controller::setPlugins,
                onHistory = controller::setHistory,
                onBookmarks = controller::setBookmarks,
            )

            Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).height(1.dp).background(BORDER))

            Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp)) {
                TextAction(
                    text = "Auto-fix & Sync",
                    color = ACCENT,
                    enabled = !state.cloudSyncing && !mismatch,
                ) { controller.repairCloudDatabase() }
                Spacer(Modifier.width(10.dp))
                TextAction(
                    text = "Sign out",
                    color = DANGER_TEXT,
                    enabled = !state.cloudSyncing,
                ) { controller.signOutCloud() }
            }
        }
    }

    if (isWide) {
        IdentitySummaryCard(state, controller, showSyncAll = true)
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth(0.52f)) { heroAndActions() }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.fillMaxWidth(1f)) { devicesAndOptions() }
        }
    } else {
        IdentitySummaryCard(state, controller, showSyncAll = true)
        Spacer(Modifier.height(12.dp))
        heroAndActions()
        Spacer(Modifier.height(12.dp))
        devicesAndOptions()
    }
}

internal fun scopeSummary(scope: SyncScope): String {
    val parts = buildList {
        if (scope.plugins) add("Plugins")
        if (scope.history) add("History")
        if (scope.bookmarks) add("Bookmarks")
    }
    return when {
        parts.isEmpty() -> "Nothing selected"
        parts.size == 3 -> "All categories"
        else -> parts.joinToString(", ")
    }
}

private fun cloudErrorAction(
    error: String,
    controller: SyncUiController,
): Pair<String, () -> Unit> {
    val lower = error.lowercase()
    return when {
        "401" in lower || "expired" in lower || "revoked" in lower ->
            "Sign in again" to { controller.signOutCloud() }
        "403" in lower || "429" in lower || "rate limit" in lower ->
            "Refresh" to { controller.loadCloudPreview(clearFirst = true) }
        else ->
            "Auto-fix & Sync" to { controller.repairCloudDatabase() }
    }
}
