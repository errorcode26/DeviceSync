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
internal fun WifiTabContent(
    state: UiState,
    controller: SyncUiController,
    isWide: Boolean = false,
) {
    when (state.wifiStep) {
        WifiStep.HOME -> WifiHomeContent(state, controller, isWide)
        WifiStep.HOSTING -> WifiHostContent(state, controller)
        WifiStep.JOINING -> WifiJoinContent(state, controller)
        WifiStep.CONNECTED -> WifiConnectedContent(state, controller, isWide)
    }
}

@Composable
private fun WifiHomeContent(
    state: UiState,
    controller: SyncUiController,
    isWide: Boolean,
) {
    IdentitySummaryCard(state, controller, showSyncAll = false)
    Spacer(Modifier.height(12.dp))

    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstFocus.requestFocus() } }

    if (isWide) {
        Row(Modifier.fillMaxWidth()) {
            ActionCard(
                title = "Host this device",
                subtitle = "Show 6-digit pairing code",
                badge = "HOST",
                modifier = Modifier.fillMaxWidth(0.49f).focusRequester(firstFocus),
            ) { controller.hostWifi() }
            Spacer(Modifier.width(12.dp))
            ActionCard(
                title = "Join another device",
                subtitle = "Pick nearby host or enter code",
                badge = "JOIN",
                modifier = Modifier.fillMaxWidth(1f),
            ) { controller.enterWifiCode() }
        }
    } else {
        ActionCard(
            title = "Host this device",
            subtitle = "Show 6-digit pairing code",
            badge = "HOST",
            modifier = Modifier.focusRequester(firstFocus),
        ) { controller.hostWifi() }

        Spacer(Modifier.height(10.dp))
        ActionCard(
            title = "Join another device",
            subtitle = "Pick nearby host or enter code",
            badge = "JOIN",
        ) { controller.enterWifiCode() }
    }

    state.error?.let { err ->
        Spacer(Modifier.height(12.dp))
        ErrorHandlerBanner(
            error = err,
            onDismiss = controller::clearWifiError,
        )
    }
}

@Composable
private fun WifiHostContent(state: UiState, controller: SyncUiController) {
    if (state.connected) {
        SurfaceCard {
            StatusPill("PAIRED", OK, OK_BG)
            Spacer(Modifier.height(8.dp))
            Label("Connected to ${state.peerName ?: "device"}", 19.sp, TEXT, FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Label("Tap Sync Now on the other device.", 13.sp, MUTED)
        }
        Spacer(Modifier.height(12.dp))

        if (state.syncing) {
            ProgressBarCard(state.progress, state.progressText.ifBlank { "Syncing..." })
            Spacer(Modifier.height(12.dp))
        }

        state.result?.let {
            ResultCard(it)
            Spacer(Modifier.height(12.dp))
        }

        state.error?.let { err ->
            ErrorHandlerBanner(error = err, onDismiss = controller::clearWifiError)
            Spacer(Modifier.height(12.dp))
        }

        BigButton(
            text = "Stop hosting",
            primary = false,
            enabled = !state.syncing,
        ) { controller.wifiHome() }
        return
    }

    SurfaceCard(borderColor = if (state.codeExpired) WARN else BORDER) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Label("Enter this code on the other device", 13.sp, MUTED)
            Spacer(Modifier.height(8.dp))
            BasicText(
                text = state.hostCode ?: "------",
                style = TextStyle(
                    color = if (state.codeExpired) WARN else ACCENT,
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 8.sp,
                    textAlign = TextAlign.Center,
                ),
            )
            Spacer(Modifier.height(8.dp))
            if (state.codeExpired) {
                StatusPill("CODE EXPIRED", WARN, WARN_BG)
            } else {
                val mins = state.codeRemainingSeconds / 60
                val secs = state.codeRemainingSeconds % 60
                StatusPill("EXPIRES IN %d:%02d".format(mins, secs), MUTED, PILL)
            }
            val address = state.hostAddress
            if (address != null && state.hostPort > 0) {
                Spacer(Modifier.height(8.dp))
                Label("$address:${state.hostPort}", 13.sp, MUTED)
            }
        }
    }

    Spacer(Modifier.height(12.dp))
    BigButton("New code", primary = state.codeExpired) { controller.hostWifi() }
    Spacer(Modifier.height(8.dp))
    BigButton("Stop hosting", primary = false) { controller.wifiHome() }
}

@Composable
private fun WifiJoinContent(state: UiState, controller: SyncUiController) {
    val field = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { field.requestFocus() } }

    Box(Modifier.fillMaxWidth()) {
        Box(Modifier.align(Alignment.CenterStart)) {
            SectionLabel("NEARBY DEVICES")
        }
        if (!state.busy) {
            Box(Modifier.align(Alignment.CenterEnd)) {
                TextAction(if (state.scanning) "Scanning..." else "Scan") {
                    if (!state.scanning) controller.scanDevices()
                }
            }
        }
    }
    Spacer(Modifier.height(6.dp))

    if (state.discovered.isEmpty()) {
        SurfaceCard {
            Label(
                if (state.scanning) "Searching on Wi-Fi..." else "No host found yet. Enter code below.",
                13.sp,
                MUTED,
            )
        }
    } else {
        state.discovered.forEach { host ->
            val selected = state.selectedHost?.address == host.address &&
                state.selectedHost.port == host.port
            val localIndex = state.localSummary?.accountIndex ?: -1
            val mismatch = localIndex >= 0 && host.accountIndex >= 0 && localIndex != host.accountIndex
            DiscoveredHostCard(
                host = host,
                selected = selected,
                profileMismatch = mismatch,
                enabled = !state.busy,
            ) {
                controller.selectHost(host)
                runCatching { field.requestFocus() }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    Spacer(Modifier.height(12.dp))
    Label("Pairing code", 15.sp, TEXT, FontWeight.SemiBold)
    Spacer(Modifier.height(6.dp))

    CodeField(
        value = state.code,
        enabled = !state.busy,
        onValueChange = controller::setCode,
        onDone = { if (state.code.length == SyncSession.PAIR_CODE_LENGTH && !state.busy) controller.joinWifi() },
        modifier = Modifier.focusRequester(field),
    )

    Spacer(Modifier.height(12.dp))
    state.error?.let { err ->
        ErrorHandlerBanner(
            error = err,
            primaryActionLabel = "Retry",
            onPrimaryAction = { if (state.code.length == SyncSession.PAIR_CODE_LENGTH && !state.busy) controller.joinWifi() },
            onDismiss = controller::clearWifiError,
        )
        Spacer(Modifier.height(10.dp))
    }

    if (state.busy) {
        Label(state.busyText.ifBlank { "Connecting..." }, 13.sp, TEXT)
        Spacer(Modifier.height(8.dp))
    }

    BigButton("Connect", enabled = state.code.length == SyncSession.PAIR_CODE_LENGTH && !state.busy) { controller.joinWifi() }
    Spacer(Modifier.height(8.dp))
    BigButton("Cancel", primary = false, enabled = !state.busy) { controller.wifiHome() }

    Spacer(Modifier.height(6.dp))
    TextAction(if (state.showAddress) "Hide manual IP" else "Enter IP manually") {
        controller.toggleAddress()
    }
    if (state.showAddress) {
        Spacer(Modifier.height(6.dp))
        TextInputField(
            value = state.manualAddress,
            placeholder = "192.168.1.50",
            keyboardType = KeyboardType.Uri,
            onValueChange = controller::setAddress,
            onDone = { if (state.code.length == SyncSession.PAIR_CODE_LENGTH && !state.busy) controller.joinWifi() },
        )
    }
}

@Composable
private fun WifiConnectedContent(
    state: UiState,
    controller: SyncUiController,
    isWide: Boolean,
) {
    var optionsOpen by remember { mutableStateOf(false) }
    val syncFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { syncFocus.requestFocus() } }

    val peerName = state.peerName ?: "Other device"
    val blocked = state.preview?.accountsMatch == false

    val heroPane: @Composable () -> Unit = {
        StatusVerdictHero(
            preview = state.preview,
            loading = state.previewLoading,
            remoteLabel = peerName,
            emptyTitle = "Ready to sync with $peerName",
            emptyDetail = "Tap Sync Now to start.",
            repoHeader = "Paired via Local Wi-Fi",
            lastSyncLabel = peerName,
            lastSyncColor = OK,
            onRefresh = {
                if (!state.syncing && !state.previewLoading) {
                    controller.loadWifiPreview(clearFirst = true)
                }
            },
            refreshEnabled = !state.syncing && !state.previewLoading,
        )

        Spacer(Modifier.height(12.dp))
        if (state.syncing) {
            ProgressBarCard(state.progress, state.progressText.ifBlank { "Syncing..." })
            Spacer(Modifier.height(12.dp))
        }

        state.result?.let {
            ResultCard(it)
            Spacer(Modifier.height(12.dp))
        }

        state.error?.let { err ->
            ErrorHandlerBanner(
                error = err,
                primaryActionLabel = "Retry",
                onPrimaryAction = controller::startWifiSync,
                onDismiss = controller::clearWifiError,
            )
            Spacer(Modifier.height(12.dp))
        }

        BigButton(
            text = if (state.result?.ok == true) "Sync again" else "Sync Now",
            enabled = !state.syncing && !state.previewLoading && state.scope.any && !blocked,
            modifier = Modifier.focusRequester(syncFocus),
        ) { controller.startWifiSync() }
    }

    val optionsPane: @Composable () -> Unit = {
        ExpandableOptionsCard(
            title = "What to sync",
            summary = scopeSummary(state.scope),
            expanded = optionsOpen,
            enabled = !state.syncing,
            onToggleExpand = { optionsOpen = !optionsOpen },
        ) {
            ScopeToggles(
                scope = state.scope,
                enabled = !state.syncing,
                onPlugins = controller::setPlugins,
                onPluginSettings = controller::setPluginSettings,
                onHistory = controller::setHistory,
                onBookmarks = controller::setBookmarks,
            )
        }
        Spacer(Modifier.height(10.dp))
        BigButton("Disconnect", primary = false, enabled = !state.syncing) {
            controller.wifiHome()
        }
    }

    IdentitySummaryCard(state, controller, showSyncAll = false)
    Spacer(Modifier.height(12.dp))
    if (isWide) {
        Row(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth(0.54f)) { heroPane() }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.fillMaxWidth(1f)) { optionsPane() }
        }
    } else {
        heroPane()
        Spacer(Modifier.height(12.dp))
        optionsPane()
    }
}

@Composable
private fun DiscoveredHostCard(
    host: LanDiscovery.HostInfo,
    selected: Boolean,
    profileMismatch: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    val bg = if (selected) SURFACE_SELECTED else SURFACE
    val borderColor = when {
        selected -> ACCENT
        profileMismatch -> DANGER
        else -> BORDER
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .border(if (selected) 2.dp else 1.dp, borderColor, shape)
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Box(Modifier.fillMaxWidth()) {
            Label(
                shorten(host.name, 22),
                15.sp,
                TEXT,
                FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.CenterStart).padding(end = 100.dp),
            )
            Box(Modifier.align(Alignment.CenterEnd)) {
                when {
                    selected -> StatusPill("SELECTED", ON_ACCENT, ACCENT)
                    host.accountIndex >= 0 -> {
                        val name = host.account.takeIf { it.isNotBlank() }?.let { shorten(it, 10) }
                            ?: "Profile ${host.accountIndex + 1}"
                        StatusPill(
                            name,
                            if (profileMismatch) DANGER_TEXT else MUTED,
                            if (profileMismatch) DANGER_BG else PILL,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        Label(
            if (profileMismatch) "${host.address} · different profile" else host.address,
            12.sp,
            if (profileMismatch) DANGER_TEXT else MUTED,
        )
    }
}
