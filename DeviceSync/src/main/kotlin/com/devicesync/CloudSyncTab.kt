package com.devicesync

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
        DeviceCodeVerificationPane(flow = flow, isWide = isWide, controller = controller)
        return
    }

    val signInFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { signInFocus.requestFocus() } }

    TwoPaneSection(
        isWide = isWide,
        showSecondary = state.showPatInput,
        primary = {
            IdentitySummaryCard(state, controller, showSyncAll = false)
            Spacer(Modifier.height(12.dp))
            SignedOutAuthCard(state = state, controller = controller, isWide = isWide, signInFocus = signInFocus)
        },
        secondary = {
            PatSetupCard(state = state, controller = controller, isWide = isWide)
        },
    )
}

@Composable
private fun DeviceCodeVerificationPane(
    flow: GitHubSync.DeviceFlowSession,
    isWide: Boolean,
    controller: SyncUiController,
) {
    val primaryFocus = remember { FocusRequester() }
    LaunchedEffect(flow.deviceCode) { runCatching { primaryFocus.requestFocus() } }
    val targetUrl = flow.verificationUriComplete ?: flow.verificationUri

    TwoPaneSection(
        isWide = isWide,
        leftFraction = 0.54f,
        primary = {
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
        },
        secondary = {
            QrCodeCard(
                url = targetUrl,
                title = if (isWide) "Scan QR with phone" else "TV: scan with phone",
                subtitle = flow.verificationUri,
            )
        },
    )
}

@Composable
private fun SignedOutAuthCard(
    state: UiState,
    controller: SyncUiController,
    isWide: Boolean,
    signInFocus: FocusRequester,
) {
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

@Composable
private fun PatSetupCard(
    state: UiState,
    controller: SyncUiController,
    isWide: Boolean,
) {
    var showPhoneQr by remember { mutableStateOf(false) }
    val devLabel = state.localSummary?.deviceName ?: SyncSession.deviceName
    val fallbackPatUrl = remember(devLabel) { GitHubAuth.patNewUrl(devLabel) }

    SurfaceCard {
        if (isWide) {
            StatusPill("PHONE -> TV DROP", ACCENT, SURFACE_SELECTED)
            Spacer(Modifier.height(8.dp))
        }
        Label("Personal Access Token", 16.sp, TEXT, FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Label(
            text = if (isWide) {
                "Paste a saved token, or create a Fine-grained token limited only to ${GitHubAuth.REPO_NAME}. Avoid QR Wi-Fi drop on public networks."
            } else {
                "Paste a saved token, or create a Fine-grained token limited only to ${GitHubAuth.REPO_NAME} (safer than classic full 'repo' access)."
            },
            size = 13.sp,
            color = MUTED,
        )
        Spacer(Modifier.height(10.dp))

        if (isWide) {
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
        } else {
            Row(Modifier.fillMaxWidth()) {
                BigButton(
                    text = "Open GitHub",
                    primary = false,
                    modifier = Modifier.fillMaxWidth(0.49f),
                ) {
                    controller.openUrlInBrowser(
                        GitHubAuth.patNewUrl(devLabel),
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
        }

        TextInputField(
            value = state.patInput,
            placeholder = "ghp_... or github_pat_...",
            keyboardType = KeyboardType.Password,
            onValueChange = controller::setPatInput,
            onDone = { controller.savePat() },
        )
        Spacer(Modifier.height(10.dp))

        if (isWide) {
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
    isWide: Boolean,
) {
    val syncFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { syncFocus.requestFocus() } }
    var optionsOpen by remember { mutableStateOf(false) }
    var confirmResetDb by remember { mutableStateOf(false) }

    IdentitySummaryCard(state, controller, showSyncAll = true)
    Spacer(Modifier.height(if (isWide) 14.dp else 12.dp))
    TwoPaneSection(
        isWide = isWide,
        primary = {
            CloudHeroAndActions(
                account = account,
                state = state,
                controller = controller,
                syncFocus = syncFocus,
            )
        },
        secondary = {
            CloudDevicesAndOptions(
                account = account,
                state = state,
                controller = controller,
                optionsOpen = optionsOpen,
                onToggleOptions = {
                    optionsOpen = !optionsOpen
                    if (!optionsOpen) confirmResetDb = false
                },
                confirmResetDb = confirmResetDb,
                onResetPromptChange = { confirmResetDb = it },
            )
        },
    )
}

@Composable
private fun CloudHeroAndActions(
    account: GitHubSync.AccountState,
    state: UiState,
    controller: SyncUiController,
    syncFocus: FocusRequester,
) {
    val activeIdx = state.localSummary?.accountIndex ?: 0
    val activeProfileName = state.localSummary?.accountName ?: "Default"
    val repoText = account.repoFullName ?: "${account.username ?: "github"}/${GitHubAuth.REPO_NAME}"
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
    if (state.cloudSyncing || state.cloudMaintenanceBusy) {
        ProgressBarCard(
            if (state.cloudSyncing) state.cloudProgress else 0.5f,
            if (state.cloudSyncing) state.cloudProgressText.ifBlank { "Syncing..." } else "Updating cloud store...",
        )
        Spacer(Modifier.height(12.dp))
    }

    state.cloudNotice?.let { note ->
        SurfaceCard(borderColor = OK) {
            Label("Done", 14.sp, OK, FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Label(note, 13.sp, TEXT)
            Spacer(Modifier.height(6.dp))
            TextAction("Dismiss", MUTED) { controller.clearCloudNotice() }
        }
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

    val canSync = !state.anySyncing && state.scope.any && !mismatch
    BigButton(
        text = "Sync Now",
        enabled = canSync,
        modifier = Modifier.focusRequester(syncFocus),
    ) { controller.startCloudSync(GitHubSync.SyncDirection.BOTH) }

    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth()) {
        BigButton(
            text = "Download",
            primary = false,
            enabled = canSync,
            modifier = Modifier.fillMaxWidth(0.49f),
        ) { controller.startCloudSync(GitHubSync.SyncDirection.PULL_ONLY) }
        Spacer(Modifier.width(8.dp))
        BigButton(
            text = "Upload",
            primary = false,
            enabled = canSync,
            modifier = Modifier.fillMaxWidth(1f),
        ) { controller.startCloudSync(GitHubSync.SyncDirection.PUSH_ONLY) }
    }
}

@Composable
private fun CloudDevicesAndOptions(
    account: GitHubSync.AccountState,
    state: UiState,
    controller: SyncUiController,
    optionsOpen: Boolean,
    onToggleOptions: () -> Unit,
    confirmResetDb: Boolean,
    onResetPromptChange: (Boolean) -> Unit,
) {
    val mismatch = state.cloudPreview?.accountsMatch == false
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
        enabled = !state.anySyncing,
        onToggleExpand = onToggleOptions,
    ) {
        CheckRow(
            label = "Auto-sync in background",
            checked = account.autoSync,
            enabled = !state.anySyncing,
        ) { controller.setAutoSync(!account.autoSync) }

        if (account.autoSync) {
            CheckRow(
                label = "Auto-sync plugins",
                checked = account.autoSyncPlugins,
                enabled = !state.anySyncing,
            ) { controller.setAutoSyncPlugins(!account.autoSyncPlugins) }
        }

        OptionsDivider()

        ScopeToggles(
            scope = state.scope,
            enabled = !state.anySyncing,
            onPlugins = controller::setPlugins,
            onPluginSettings = controller::setPluginSettings,
            onHistory = controller::setHistory,
            onBookmarks = controller::setBookmarks,
        )

        OptionsDivider()

        CompactHistorySection(
            account = account,
            enabled = !state.anySyncing,
            controller = controller,
        )

        OptionsDivider()

        EncryptionSection(state = state, controller = controller)

        OptionsDivider()

        if (confirmResetDb) {
            ResetCloudConfirmCard(
                enabled = !state.anySyncing,
                onCancel = { onResetPromptChange(false) },
                onConfirm = {
                    onResetPromptChange(false)
                    controller.resetCloudDatabase()
                },
            )
        }

        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp)) {
            TextAction(
                text = "Auto-fix & Sync",
                color = ACCENT,
                enabled = !state.anySyncing && !mismatch,
            ) { controller.repairCloudDatabase() }
            Spacer(Modifier.width(12.dp))
            TextAction(
                text = "Sign out",
                color = DANGER_TEXT,
                enabled = !state.anySyncing,
            ) { controller.signOutCloud() }
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp)) {
            TextAction(
                text = "Reset Cloud DB",
                color = DANGER_TEXT,
                enabled = !state.anySyncing,
            ) { onResetPromptChange(true) }
        }
    }
}

@Composable
private fun EncryptionSection(
    state: UiState,
    controller: SyncUiController,
) {
    Label("ENCRYPTION", 11.sp, MUTED, FontWeight.SemiBold)
    Spacer(Modifier.height(4.dp))
    Label(
        when {
            !state.hasSyncPassphrase -> "Uploads are plain text inside your private repo."
            state.syncSealPending -> "Encryption on — the next sync seals the whole repo (AES-256-GCM)."
            else -> "Whole repo is encrypted (AES-256-GCM)."
        },
        13.sp,
        if (state.hasSyncPassphrase) OK else MUTED,
    )
    Spacer(Modifier.height(4.dp))
    Label(
        "Use the same passphrase on every device. It never leaves the device, and losing it makes the uploaded data unreadable.",
        12.sp,
        MUTED,
    )
    Spacer(Modifier.height(8.dp))
    TextInputField(
        value = state.syncPassphraseInput,
        placeholder = if (state.hasSyncPassphrase) "Change passphrase" else "Sync passphrase",
        keyboardType = KeyboardType.Password,
        onValueChange = controller::setSyncPassphraseInput,
        onDone = controller::saveSyncPassphrase,
        password = true,
    )
    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp)) {
        TextAction(
            text = "Save passphrase",
            color = ACCENT,
            enabled = !state.anySyncing && state.syncPassphraseInput.trim().length >= 8,
        ) { controller.saveSyncPassphrase() }
        if (state.hasSyncPassphrase) {
            Spacer(Modifier.width(12.dp))
            TextAction(
                text = "Turn off encryption",
                color = DANGER_TEXT,
                enabled = !state.anySyncing,
            ) { controller.clearSyncPassphrase() }
        }
    }
    if (state.hasSyncPassphrase) {
        Spacer(Modifier.height(6.dp))
        Label(
            "Turning it off does not decrypt what is already uploaded — the repo stays unreadable until the passphrase is entered again.",
            11.sp,
            MUTED,
        )
    }
}

@Composable
private fun CompactHistorySection(
    account: GitHubSync.AccountState,
    enabled: Boolean,
    controller: SyncUiController,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)) {
        Label("Compact Git history", 14.sp, TEXT, FontWeight.Medium)
        Spacer(Modifier.height(2.dp))
        val squashSummary = if (account.commitSquashEvery > 0) {
            "Every ${account.commitSquashEvery} pushes (${account.pushesSinceSquash}/${account.commitSquashEvery} since last cleanup)"
        } else {
            "Auto-cleanup off (${account.pushesSinceSquash} pushes since last cleanup)"
        }
        Label(squashSummary, 12.sp, MUTED)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth()) {
            GitHubAuth.COMMIT_SQUASH_OPTIONS.forEachIndexed { idx, opt ->
                if (idx > 0) Spacer(Modifier.width(6.dp))
                CommitFrequencyChip(
                    label = if (opt <= 0) "Off" else "$opt",
                    selected = account.commitSquashEvery == opt,
                    enabled = enabled,
                ) { controller.setCommitSquashEvery(opt) }
            }
        }
        Spacer(Modifier.height(6.dp))
        TextAction(
            text = "Clean commits now",
            color = ACCENT,
            enabled = enabled,
        ) { controller.cleanCommitHistoryNow() }
    }
}

@Composable
private fun ResetCloudConfirmCard(
    enabled: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    Box(Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
        SurfaceCard(
            borderColor = DANGER,
            backgroundColor = DANGER_BG,
        ) {
            Label("Reset Cloud Database?", 14.sp, DANGER, FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Label(
                "Clears all profile backups and commit history on GitHub, resets sync ledgers, and pauses auto-sync. Local CloudStream data on this device is kept.",
                12.sp,
                DANGER_TEXT,
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth()) {
                TextAction("Cancel", MUTED, enabled = enabled, onClick = onCancel)
                Spacer(Modifier.width(14.dp))
                TextAction("Confirm Reset", DANGER_TEXT, enabled = enabled, onClick = onConfirm)
            }
        }
    }
}

@Composable
private fun OptionsDivider() {
    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).height(1.dp).background(BORDER))
}

@Composable
private fun TwoPaneSection(
    isWide: Boolean,
    leftFraction: Float = 0.52f,
    showSecondary: Boolean = true,
    primary: @Composable () -> Unit,
    secondary: @Composable () -> Unit,
) {
    if (isWide) {
        Row(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth(leftFraction)) { primary() }
            if (showSecondary) {
                Spacer(Modifier.width(16.dp))
                Column(Modifier.fillMaxWidth(1f)) { secondary() }
            }
        }
    } else {
        primary()
        if (showSecondary) {
            Spacer(Modifier.height(12.dp))
            secondary()
        }
    }
}

internal fun scopeSummary(scope: SyncScope): String {
    val parts = buildList {
        if (scope.plugins) add("Plugins")
        if (scope.pluginSettings) add("Settings")
        if (scope.history) add("History")
        if (scope.bookmarks) add("Bookmarks")
    }
    return when {
        parts.isEmpty() -> "Nothing selected"
        parts.size == 4 -> "All categories"
        else -> parts.joinToString(", ")
    }
}

@Composable
private fun CommitFrequencyChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    val bg = if (selected) SURFACE_SELECTED else SURFACE_ALT
    val borderColor = if (selected) ACCENT else BORDER
    val textColor = when {
        !enabled -> MUTED
        selected -> ACCENT
        else -> TEXT
    }
    Box(
        Modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(label, 12.sp, textColor, FontWeight.SemiBold)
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
        "was reset" in lower ->
            "Sync now" to { controller.startCloudSync(GitHubSync.SyncDirection.BOTH) }
        else ->
            "Auto-fix & Sync" to { controller.repairCloudDatabase() }
    }
}
