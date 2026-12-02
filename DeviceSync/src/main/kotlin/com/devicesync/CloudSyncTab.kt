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
internal fun CloudTabContent(state: UiState, controller: SyncUiController) {
    val account = state.cloudAccount
    if (account == null || !account.signedIn) {
        CloudSignedOutContent(state, controller)
        return
    }
    CloudSignedInContent(account, state, controller)
}

@Composable
private fun CloudSignedOutContent(state: UiState, controller: SyncUiController) {
    val flow = state.deviceFlow
    if (flow != null) {
        val primaryFocus = remember { FocusRequester() }
        LaunchedEffect(flow.deviceCode) { runCatching { primaryFocus.requestFocus() } }

        val targetUrl = flow.verificationUriComplete ?: flow.verificationUri
        StatusPill("GITHUB LOGIN", ACCENT, PILL)
        Spacer(Modifier.height(8.dp))
        Label("Enter code on GitHub", 18.sp, TEXT, FontWeight.SemiBold)
        Spacer(Modifier.height(12.dp))

        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(SURFACE)
                .border(1.dp, BORDER, RoundedCornerShape(16.dp))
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
        Spacer(Modifier.height(12.dp))
        QrCodeCard(
            url = targetUrl,
            title = "TV: scan with phone",
            subtitle = flow.verificationUri,
        )
        Spacer(Modifier.height(10.dp))
        Label("Waiting for approval...", 13.sp, MUTED)
        Spacer(Modifier.height(12.dp))

        BigButton(
            text = "Open GitHub & copy code",
            modifier = Modifier.focusRequester(primaryFocus),
        ) { controller.openVerificationBrowser(targetUrl, flow.userCode) }

        Spacer(Modifier.height(8.dp))
        BigButton("Cancel", primary = false) { controller.back() }
        return
    }

    val signInFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { signInFocus.requestFocus() } }

    SurfaceCard {
        Label("Back up to your GitHub", 17.sp, TEXT, FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Label("Private repo on your account · Syncs across devices.", 13.sp, MUTED)
    }

    Spacer(Modifier.height(12.dp))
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

    if (state.showPatInput) {
        var showPatQr by remember { mutableStateOf(false) }
        Spacer(Modifier.height(10.dp))
        SurfaceCard {
            Label("Create a GitHub token with 'repo' scope and paste it below.", 13.sp, MUTED)
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth()) {
                BigButton(
                    text = "Open GitHub",
                    primary = false,
                    modifier = Modifier.fillMaxWidth(0.49f),
                ) {
                    controller.openUrlInBrowser(
                        GitHubSync.PAT_NEW_URL,
                        "Open github.com/settings/tokens/new with 'repo' scope",
                    )
                }
                Spacer(Modifier.width(8.dp))
                BigButton(
                    text = if (showPatQr) "Hide QR" else "TV QR",
                    primary = false,
                    modifier = Modifier.fillMaxWidth(1f),
                ) { showPatQr = !showPatQr }
            }
            if (showPatQr) {
                Spacer(Modifier.height(10.dp))
                QrCodeCard(
                    url = GitHubSync.PAT_NEW_URL,
                    title = "Scan to open GitHub",
                    subtitle = "",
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

@Composable
private fun CloudSignedInContent(
    account: GitHubSync.AccountState,
    state: UiState,
    controller: SyncUiController,
) {
    val syncFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { syncFocus.requestFocus() } }
    var optionsOpen by remember { mutableStateOf(false) }

    val profileNum = (state.localSummary?.accountIndex ?: 0) + 1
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

    SurfaceCard {
        Box(Modifier.fillMaxWidth()) {
            Box(Modifier.align(Alignment.CenterStart)) {
                StatusPill("@${account.username ?: "github"}", OK, OK_BG)
            }
            Box(Modifier.align(Alignment.CenterEnd)) {
                val profileBadge = if (state.localProfiles.size > 1) {
                    "Profile $profileNum of ${state.localProfiles.size}"
                } else {
                    "Profile $profileNum"
                }
                StatusPill(profileBadge, MUTED, PILL)
            }
        }
        Spacer(Modifier.height(10.dp))
        SectionLabel("GITHUB REPOSITORY")
        Spacer(Modifier.height(2.dp))
        Label(repoText, 20.sp, TEXT, FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Label(syncStatusText, 13.sp, syncStatusColor, FontWeight.Medium)

        val devices = state.cloudPreview?.knownDevices.orEmpty()
        if (devices.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            val devSummary = devices.take(3).joinToString(" · ") {
                "${shorten(it.deviceName.ifBlank { "Device" }, 14)} (${SyncPreview.relative(it.lastSeenAt)})"
            } + if (devices.size > 3) " +${devices.size - 3}" else ""
            Label("Devices (${devices.size}): $devSummary", 12.sp, MUTED)
        }
        if (state.localProfiles.size > 1) {
            Spacer(Modifier.height(2.dp))
            Label("Syncs active profile only · Switch profile to sync others", 11.sp, MUTED)
        }
    }

    Spacer(Modifier.height(12.dp))
    StatusVerdictCard(
        preview = state.cloudPreview,
        loading = state.cloudPreviewLoading,
        remoteLabel = "Cloud",
        emptyTitle = "No backup for Profile $profileNum",
        emptyDetail = "Tap Sync Now to upload.",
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

    val mismatch = state.cloudPreview?.accountsMatch == false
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

    Spacer(Modifier.height(12.dp))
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

        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).height(1.dp).background(BORDER))

        ScopeToggles(
            scope = state.scope,
            enabled = !state.cloudSyncing,
            onPlugins = controller::setPlugins,
            onHistory = controller::setHistory,
            onBookmarks = controller::setBookmarks,
        )

        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).height(1.dp).background(BORDER))

        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp)) {
            TextAction(
                text = "Auto-fix & Sync",
                color = ACCENT,
                enabled = !state.cloudSyncing && !mismatch,
            ) { controller.repairCloudDatabase() }
            Spacer(Modifier.width(12.dp))
            TextAction(
                text = "Sign out",
                color = DANGER_TEXT,
                enabled = !state.cloudSyncing,
            ) { controller.signOutCloud() }
        }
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
