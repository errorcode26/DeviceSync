package com.devicesync

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Modern obsidian OLED & Android TV dark palette.
internal val BG = Color(0xFF090D12)
internal const val BG_INT = 0xFF090D12.toInt()
internal val SURFACE = Color(0xFF111822)
internal val SURFACE_ALT = Color(0xFF17202C)
internal val SURFACE_SELECTED = Color(0xFF172D47)
internal val BORDER = Color(0xFF223041)
internal val TEXT = Color(0xFFF2F7FC)
internal val MUTED = Color(0xFF8C9FB3)
internal val ACCENT = Color(0xFF4DA3FF)
internal val ON_ACCENT = Color(0xFF061422)
internal val OK = Color(0xFF4ED486)
internal val OK_BG = Color(0xFF11291E)
internal val WARN = Color(0xFFFFBF5E)
internal val WARN_BG = Color(0xFF2A2012)
internal val DANGER = Color(0xFFFF6B6B)
internal val DANGER_TEXT = Color(0xFFFFB4B4)
internal val DANGER_BG = Color(0xFF2B1519)
internal val PILL = Color(0xFF1C2735)
internal val DISABLED_BG = Color(0xFF19212B)
internal val DISABLED_TEXT = Color(0xFF607182)
internal val FOCUS = Color(0xFF9CD6FF)

/**
 * Draws a clear D-pad/keyboard focus ring around interactive controls for Android TV navigation.
 */
@Composable
internal fun Modifier.focusRing(shape: Shape): Modifier {
    var focused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(3.dp, FOCUS, shape) else Modifier)
}

@Composable
internal fun MobileHeaderBar(
    title: String,
    backLabel: String?,
    onBack: () -> Unit,
) {
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier.align(Alignment.CenterStart).padding(end = 92.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(9.dp).clip(CircleShape).background(ACCENT))
            Spacer(Modifier.width(10.dp))
            Label(title, 22.sp, TEXT, FontWeight.Bold)
        }
        if (backLabel != null) {
            PillButton(
                text = backLabel,
                onClick = onBack,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
    }
}

@Composable
internal fun TvSideNavRail(
    selectedTab: MainTab,
    enabled: Boolean,
    backLabel: String?,
    onSelect: (MainTab) -> Unit,
    onBack: () -> Unit,
) {
    Box(
        Modifier
            .width(204.dp)
            .fillMaxHeight()
            .background(SURFACE),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .align(Alignment.TopStart)
                .padding(horizontal = 14.dp, vertical = 20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 8.dp)) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(ACCENT))
                Spacer(Modifier.width(10.dp))
                Column {
                    Label("DeviceSync", 17.sp, TEXT, FontWeight.Bold)
                    Label("v${BuildConfig.PLUGIN_VERSION}", 11.sp, MUTED)
                }
            }

            Spacer(Modifier.height(22.dp))
            RailNavItem(
                tab = MainTab.CLOUD,
                label = "Cloud Sync",
                selected = selectedTab == MainTab.CLOUD,
                enabled = enabled,
            ) { onSelect(MainTab.CLOUD) }

            Spacer(Modifier.height(6.dp))
            RailNavItem(
                tab = MainTab.WIFI,
                label = "Local Wi-Fi",
                selected = selectedTab == MainTab.WIFI,
                enabled = enabled,
            ) { onSelect(MainTab.WIFI) }

            Spacer(Modifier.height(6.dp))
            RailNavItem(
                tab = MainTab.GUIDE,
                label = "Quick Guide",
                selected = selectedTab == MainTab.GUIDE,
                enabled = enabled,
            ) { onSelect(MainTab.GUIDE) }
        }

        if (backLabel != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomStart)
                    .padding(horizontal = 14.dp, vertical = 18.dp),
            ) {
                BigButton(
                    text = backLabel,
                    primary = false,
                    onClick = onBack,
                )
            }
        }

        Box(Modifier.align(Alignment.CenterEnd).width(1.dp).fillMaxHeight().background(BORDER))
    }
}

@Composable
private fun RailNavItem(
    tab: MainTab,
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val bg = when {
        selected && enabled -> SURFACE_SELECTED
        else -> Color.Transparent
    }
    val fg = when {
        !enabled -> DISABLED_TEXT
        selected -> TEXT
        else -> MUTED
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(bg)
            .then(if (selected) Modifier.border(1.dp, ACCENT, shape) else Modifier)
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NavGlyph(tab, if (selected && enabled) ACCENT else fg)
        Spacer(Modifier.width(12.dp))
        Label(label, 14.sp, fg, if (selected) FontWeight.SemiBold else FontWeight.Medium)
    }
}

@Composable
internal fun DockedBottomNav(
    selectedTab: MainTab,
    enabled: Boolean,
    onSelect: (MainTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxWidth()
            .background(SURFACE),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(BORDER))
        // Fractional widths avoid Modifier.weight binary incompatibility on Compose 1.11.x.
        Row(
            Modifier
                .widthIn(max = 620.dp)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BottomNavItem(
                tab = MainTab.CLOUD,
                label = "Cloud",
                selected = selectedTab == MainTab.CLOUD,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(0.333f).padding(horizontal = 4.dp),
            ) { onSelect(MainTab.CLOUD) }

            BottomNavItem(
                tab = MainTab.WIFI,
                label = "Wi-Fi",
                selected = selectedTab == MainTab.WIFI,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(0.5f).padding(horizontal = 4.dp),
            ) { onSelect(MainTab.WIFI) }

            BottomNavItem(
                tab = MainTab.GUIDE,
                label = "Guide",
                selected = selectedTab == MainTab.GUIDE,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(1f).padding(horizontal = 4.dp),
            ) { onSelect(MainTab.GUIDE) }
        }
    }
}

@Composable
private fun BottomNavItem(
    tab: MainTab,
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    val bg = when {
        selected && enabled -> SURFACE_SELECTED
        selected -> DISABLED_BG
        else -> Color.Transparent
    }
    val fg = when {
        !enabled -> DISABLED_TEXT
        selected -> ACCENT
        else -> MUTED
    }
    Column(
        modifier
            .heightIn(min = 52.dp)
            .clip(shape)
            .background(bg)
            .then(if (selected && enabled) Modifier.border(1.dp, Color(0xFF284B73), shape) else Modifier)
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 7.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        NavGlyph(tab, fg)
        Spacer(Modifier.height(3.dp))
        Label(
            text = label,
            size = 12.sp,
            color = if (selected && enabled) TEXT else fg,
            weight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            align = TextAlign.Center,
        )
    }
}

@Composable
private fun NavGlyph(tab: MainTab, color: Color) {
    when (tab) {
        MainTab.CLOUD -> {
            Box(Modifier.size(width = 20.dp, height = 14.dp)) {
                Box(
                    Modifier
                        .size(width = 18.dp, height = 9.dp)
                        .align(Alignment.BottomCenter)
                        .clip(RoundedCornerShape(5.dp))
                        .background(color),
                )
                Box(
                    Modifier
                        .size(9.dp)
                        .align(Alignment.TopCenter)
                        .clip(CircleShape)
                        .background(color),
                )
            }
        }
        MainTab.WIFI -> {
            Row(Modifier.height(14.dp), verticalAlignment = Alignment.Bottom) {
                Box(Modifier.size(width = 4.dp, height = 5.dp).clip(RoundedCornerShape(2.dp)).background(color))
                Spacer(Modifier.width(3.dp))
                Box(Modifier.size(width = 4.dp, height = 9.dp).clip(RoundedCornerShape(2.dp)).background(color))
                Spacer(Modifier.width(3.dp))
                Box(Modifier.size(width = 4.dp, height = 13.dp).clip(RoundedCornerShape(2.dp)).background(color))
            }
        }
        MainTab.GUIDE -> {
            Column(
                Modifier
                    .size(width = 16.dp, height = 14.dp)
                    .border(1.5.dp, color, RoundedCornerShape(4.dp))
                    .padding(horizontal = 3.dp, vertical = 3.dp),
            ) {
                Box(Modifier.fillMaxWidth().height(2.dp).background(color))
                Spacer(Modifier.height(2.dp))
                Box(Modifier.fillMaxWidth(0.68f).height(2.dp).background(color))
            }
        }
    }
}

@Composable
internal fun DeviceGlyph(color: Color = ACCENT) {
    Box(
        Modifier
            .size(width = 14.dp, height = 18.dp)
            .border(1.6.dp, color, RoundedCornerShape(4.dp))
            .padding(bottom = 2.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Box(Modifier.size(width = 6.dp, height = 2.dp).clip(CircleShape).background(color))
    }
}

@Composable
internal fun ProfileGlyph(color: Color = OK) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        Spacer(Modifier.height(1.5.dp))
        Box(Modifier.size(width = 13.dp, height = 6.dp).clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp)).background(color))
    }
}

@Composable
internal fun IdentitySummaryCard(
    state: UiState,
    controller: SyncUiController,
    showSyncAll: Boolean = false,
) {
    val activeIdx = state.localSummary?.accountIndex ?: 0
    val activeName = state.localSummary?.accountName ?: "Default"
    val deviceName = state.deviceLabelInput.takeIf { it.isNotBlank() }
        ?: state.localSummary?.deviceName
        ?: SyncSession.deviceName

    SurfaceCard {
        Row(Modifier.fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxWidth(0.49f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(SURFACE_ALT)
                    .border(1.dp, BORDER, RoundedCornerShape(12.dp))
                    .focusRing(RoundedCornerShape(12.dp))
                    .clickable(enabled = !state.anySyncing) { controller.toggleDeviceRename() }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Box(Modifier.fillMaxWidth()) {
                    Row(Modifier.align(Alignment.CenterStart), verticalAlignment = Alignment.CenterVertically) {
                        DeviceGlyph(ACCENT)
                        Spacer(Modifier.width(6.dp))
                        Label("THIS DEVICE", 10.sp, MUTED, FontWeight.SemiBold)
                    }
                    Label(
                        text = if (state.showDeviceRename) "Done" else "Edit",
                        size = 11.sp,
                        color = ACCENT,
                        weight = FontWeight.SemiBold,
                        modifier = Modifier.align(Alignment.CenterEnd),
                    )
                }
                Spacer(Modifier.height(5.dp))
                Label(shorten(deviceName, 18), 14.sp, TEXT, FontWeight.SemiBold)
            }

            Spacer(Modifier.width(8.dp))

            Column(
                Modifier
                    .fillMaxWidth(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(SURFACE_ALT)
                    .border(1.dp, BORDER, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Box(Modifier.fillMaxWidth()) {
                    Row(Modifier.align(Alignment.CenterStart), verticalAlignment = Alignment.CenterVertically) {
                        ProfileGlyph(OK)
                        Spacer(Modifier.width(6.dp))
                        Label("PROFILE", 10.sp, MUTED, FontWeight.SemiBold)
                    }
                    Label(
                        text = "#${activeIdx + 1}",
                        size = 11.sp,
                        color = MUTED,
                        weight = FontWeight.SemiBold,
                        modifier = Modifier.align(Alignment.CenterEnd),
                    )
                }
                Spacer(Modifier.height(5.dp))
                Label(shorten(activeName, 18), 14.sp, TEXT, FontWeight.SemiBold)
            }
        }

        if (state.showDeviceRename) {
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.fillMaxWidth(0.74f)) {
                    TextInputField(
                        value = state.deviceLabelInput,
                        placeholder = SyncSession.modelName,
                        keyboardType = KeyboardType.Text,
                        onValueChange = controller::setDeviceLabelInput,
                        onDone = { controller.saveDeviceLabel() },
                    )
                }
                Spacer(Modifier.width(8.dp))
                Box(Modifier.fillMaxWidth(1f), contentAlignment = Alignment.Center) {
                    TextAction("Save", enabled = !state.anySyncing) { controller.saveDeviceLabel() }
                }
            }
        }

        if (state.localProfiles.size > 1) {
            Spacer(Modifier.height(10.dp))
            Box(Modifier.fillMaxWidth()) {
                Label("SWITCH PROFILE", 10.sp, MUTED, FontWeight.SemiBold, modifier = Modifier.align(Alignment.CenterStart))
                if (showSyncAll) {
                    Box(Modifier.align(Alignment.CenterEnd)) {
                        TextAction("Sync All Profiles", enabled = !state.anySyncing) {
                            controller.syncAllProfiles()
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            state.localProfiles.chunked(2).forEachIndexed { rowIdx, pair ->
                if (rowIdx > 0) Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth()) {
                    val left = pair[0]
                    ProfileChip(
                        profile = left,
                        selected = left.accountIndex == activeIdx,
                        enabled = !state.anySyncing,
                        modifier = Modifier.fillMaxWidth(if (pair.size == 2) 0.49f else 1f),
                    ) { controller.switchProfile(left.accountIndex) }

                    if (pair.size == 2) {
                        Spacer(Modifier.width(8.dp))
                        val right = pair[1]
                        ProfileChip(
                            profile = right,
                            selected = right.accountIndex == activeIdx,
                            enabled = !state.anySyncing,
                            modifier = Modifier.fillMaxWidth(1f),
                        ) { controller.switchProfile(right.accountIndex) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileChip(
    profile: GitHubSync.ProfileSyncInfo,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    val bg = if (selected) SURFACE_SELECTED else SURFACE_ALT
    val borderColor = if (selected) ACCENT else BORDER
    Row(
        modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .focusRing(shape)
            .clickable(enabled = enabled && !selected, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(if (selected) OK else MUTED))
        Spacer(Modifier.width(8.dp))
        Column {
            Label(shorten(profile.name, 15), 13.sp, TEXT, if (selected) FontWeight.SemiBold else FontWeight.Medium)
            val sub = if (profile.lastSyncAt > 0L) SyncPreview.relative(profile.lastSyncAt) else "Not synced"
            Label(sub, 11.sp, if (profile.hasError) WARN else MUTED)
        }
    }
}

@Composable
internal fun SurfaceCard(
    borderColor: Color = BORDER,
    backgroundColor: Color = SURFACE,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(backgroundColor)
            .border(1.dp, borderColor, RoundedCornerShape(18.dp))
            .padding(16.dp),
        content = content,
    )
}

@Composable
internal fun SectionLabel(text: String) {
    Label(text, 11.sp, MUTED, FontWeight.SemiBold)
}

@Composable
internal fun StatusVerdictHero(
    preview: SyncPreview?,
    loading: Boolean,
    remoteLabel: String,
    emptyTitle: String,
    emptyDetail: String,
    repoHeader: String? = null,
    lastSyncLabel: String? = null,
    lastSyncColor: Color = MUTED,
    onRefresh: (() -> Unit)? = null,
    refreshEnabled: Boolean = true,
) {
    if (loading) {
        SurfaceCard {
            StatusPill("CHECKING", MUTED, PILL)
            Spacer(Modifier.height(10.dp))
            Label("Checking $remoteLabel...", 17.sp, TEXT, FontWeight.SemiBold)
            if (!repoHeader.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Label(repoHeader, 12.sp, MUTED)
            }
        }
        return
    }

    if (preview == null) {
        SurfaceCard {
            Box(Modifier.fillMaxWidth()) {
                Box(Modifier.align(Alignment.CenterStart)) {
                    StatusPill("NO BACKUP", WARN, WARN_BG)
                }
                if (onRefresh != null) {
                    Box(Modifier.align(Alignment.CenterEnd)) {
                        TextAction("Refresh", enabled = refreshEnabled, onClick = onRefresh)
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Label(emptyTitle, 18.sp, TEXT, FontWeight.Bold)
            if (emptyDetail.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Label(emptyDetail, 13.sp, MUTED)
            }
            if (!repoHeader.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(BORDER))
                Spacer(Modifier.height(8.dp))
                Label(repoHeader, 12.sp, TEXT, FontWeight.Medium)
                if (!lastSyncLabel.isNullOrBlank()) {
                    Label(lastSyncLabel, 12.sp, lastSyncColor)
                }
            }
        }
        return
    }

    val verdict = preview.verdict(remoteLabel = remoteLabel)
    val (pillColor, pillBg, cardBorder) = when (verdict.kind) {
        VerdictKind.PROFILE_MISMATCH -> Triple(DANGER_TEXT, DANGER_BG, DANGER)
        VerdictKind.PEER_EMPTY -> Triple(WARN, WARN_BG, BORDER)
        VerdictKind.LOCAL_EMPTY,
        VerdictKind.PEER_NEWER,
        VerdictKind.DIFFERENT_CHANGES -> Triple(ACCENT, SURFACE_SELECTED, ACCENT)
        VerdictKind.LOCAL_NEWER,
        VerdictKind.IN_SYNC -> Triple(OK, OK_BG, BORDER)
    }

    SurfaceCard(borderColor = cardBorder) {
        Box(Modifier.fillMaxWidth()) {
            Box(Modifier.align(Alignment.CenterStart)) {
                StatusPill(verdict.badge, pillColor, pillBg)
            }
            if (onRefresh != null) {
                Box(Modifier.align(Alignment.CenterEnd)) {
                    TextAction("Refresh", enabled = refreshEnabled, onClick = onRefresh)
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Label(verdict.title, 19.sp, TEXT, FontWeight.Bold)
        Spacer(Modifier.height(3.dp))
        Label(verdict.detail, 13.sp, MUTED)
        if (verdict.remoteSummary.isNotBlank() && verdict.kind != VerdictKind.IN_SYNC && verdict.kind != VerdictKind.PEER_EMPTY) {
            Spacer(Modifier.height(6.dp))
            Label("$remoteLabel: ${verdict.remoteSummary}", 12.sp, MUTED)
        }
        if (!repoHeader.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(BORDER))
            Spacer(Modifier.height(8.dp))
            Label(repoHeader, 13.sp, TEXT, FontWeight.SemiBold)
            if (!lastSyncLabel.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Label(lastSyncLabel, 12.sp, lastSyncColor, FontWeight.Medium)
            }
        }
    }
}

@Composable
internal fun ConnectedDevicesCard(
    devices: List<DeviceRecord>,
    selfDeviceId: String?,
) {
    val rows = DeviceRecord.displayList(devices, selfDeviceId)
    if (rows.isEmpty()) return

    SurfaceCard {
        Box(Modifier.fillMaxWidth()) {
            SectionLabel("CONNECTED DEVICES")
            Box(Modifier.align(Alignment.CenterEnd)) {
                StatusPill("${rows.size}", ACCENT, PILL)
            }
        }
        Spacer(Modifier.height(8.dp))
        rows.take(6).forEachIndexed { idx, dev ->
            if (idx > 0) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(BORDER))
            }
            Box(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Row(
                    Modifier.align(Alignment.CenterStart).padding(end = 92.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DeviceGlyph(if (dev.isSelf) OK else MUTED)
                    Spacer(Modifier.width(10.dp))
                    Label(
                        text = dev.label,
                        size = 14.sp,
                        color = TEXT,
                        weight = if (dev.isSelf) FontWeight.SemiBold else FontWeight.Medium,
                    )
                    if (dev.tag != null) {
                        Spacer(Modifier.width(6.dp))
                        StatusPill("#${dev.tag}", MUTED, PILL)
                    }
                    if (dev.isSelf) {
                        Spacer(Modifier.width(6.dp))
                        StatusPill("YOU", OK, OK_BG)
                    }
                }
                Label(
                    text = dev.timeText,
                    size = 12.sp,
                    color = if (dev.isSelf) OK else MUTED,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }
        }
        if (rows.size > 6) {
            Spacer(Modifier.height(4.dp))
            Label("+${rows.size - 6} more devices", 11.sp, MUTED)
        }
    }
}

@Composable
internal fun ErrorHandlerBanner(
    error: String,
    primaryActionLabel: String? = null,
    onPrimaryAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
) {
    SurfaceCard(borderColor = DANGER, backgroundColor = DANGER_BG) {
        StatusPill("ERROR", DANGER_TEXT, DANGER_BG)
        Spacer(Modifier.height(6.dp))
        Label(error, 13.sp, DANGER_TEXT, FontWeight.Medium)
        if ((primaryActionLabel != null && onPrimaryAction != null) || onDismiss != null) {
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth()) {
                if (primaryActionLabel != null && onPrimaryAction != null) {
                    TextAction(primaryActionLabel, color = TEXT, onClick = onPrimaryAction)
                    Spacer(Modifier.width(8.dp))
                }
                if (onDismiss != null) {
                    TextAction("Dismiss", color = MUTED, onClick = onDismiss)
                }
            }
        }
    }
}

@Composable
internal fun ExpandableOptionsCard(
    title: String,
    summary: String,
    expanded: Boolean,
    enabled: Boolean = true,
    onToggleExpand: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(SURFACE)
            .border(1.dp, BORDER, shape)
            .padding(vertical = 4.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .focusRing(RoundedCornerShape(14.dp))
                .clickable(enabled = enabled, onClick = onToggleExpand)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Column(Modifier.align(Alignment.CenterStart).padding(end = 68.dp)) {
                Label(title, 15.sp, TEXT, FontWeight.SemiBold)
                if (summary.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Label(summary, 12.sp, MUTED)
                }
            }
            Label(
                text = if (expanded) "Hide" else "Edit",
                size = 13.sp,
                color = ACCENT,
                weight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
        if (expanded) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(BORDER))
            Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp), content = content)
        }
    }
}

@Composable
internal fun ScopeToggles(
    scope: SyncScope,
    enabled: Boolean,
    onPlugins: (Boolean) -> Unit,
    onHistory: (Boolean) -> Unit,
    onBookmarks: (Boolean) -> Unit,
) {
    CheckRow(
        label = "Plugins",
        checked = scope.plugins,
        enabled = enabled,
    ) { onPlugins(!scope.plugins) }

    CheckRow(
        label = "Watch history & episodes",
        checked = scope.history,
        enabled = enabled,
    ) { onHistory(!scope.history) }

    CheckRow(
        label = "Bookmarks",
        checked = scope.bookmarks,
        enabled = enabled,
    ) { onBookmarks(!scope.bookmarks) }
}

@Composable
internal fun CheckRow(
    label: String,
    detail: String = "",
    checked: Boolean,
    enabled: Boolean = true,
    onToggle: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onToggle)
            .padding(vertical = 10.dp, horizontal = 10.dp),
    ) {
        Column(Modifier.align(Alignment.CenterStart).padding(end = 56.dp)) {
            Label(label, 14.sp, if (enabled) TEXT else MUTED, FontWeight.Medium)
            if (detail.isNotBlank()) {
                Label(detail, 12.sp, MUTED)
            }
        }
        ToggleSwitch(
            checked = checked,
            enabled = enabled,
            modifier = Modifier.align(Alignment.CenterEnd),
        )
    }
}

@Composable
internal fun ToggleSwitch(
    checked: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val trackBg = when {
        !enabled && checked -> DISABLED_BG
        !enabled -> Color(0xFF151C25)
        checked -> ACCENT
        else -> SURFACE_ALT
    }
    val trackBorder = when {
        checked && enabled -> ACCENT
        else -> BORDER
    }
    val thumbColor = when {
        !enabled -> DISABLED_TEXT
        checked -> ON_ACCENT
        else -> MUTED
    }
    Box(
        modifier
            .size(width = 44.dp, height = 24.dp)
            .clip(CircleShape)
            .background(trackBg)
            .border(1.dp, trackBorder, CircleShape)
            .padding(horizontal = 3.dp),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(Modifier.size(18.dp).clip(CircleShape).background(thumbColor))
    }
}

@Composable
internal fun ActionCard(
    title: String,
    subtitle: String,
    badge: String? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(SURFACE)
            .border(1.dp, BORDER, shape)
            .focusRing(shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 15.dp),
    ) {
        if (badge != null) {
            StatusPill(badge, ACCENT, SURFACE_SELECTED)
            Spacer(Modifier.height(6.dp))
        }
        Label(title, 17.sp, TEXT, FontWeight.SemiBold)
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Label(subtitle, 13.sp, MUTED)
        }
    }
}

@Composable
internal fun BigButton(
    text: String,
    primary: Boolean = true,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    val bg = when {
        !enabled -> DISABLED_BG
        primary -> ACCENT
        else -> SURFACE_ALT
    }
    val fg = when {
        !enabled -> DISABLED_TEXT
        primary -> ON_ACCENT
        else -> TEXT
    }
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(bg)
            .then(if (primary && enabled) Modifier else Modifier.border(1.dp, BORDER, shape))
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(text, 15.sp, fg, FontWeight.SemiBold, TextAlign.Center)
    }
}

@Composable
internal fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = CircleShape
    Box(
        modifier
            .heightIn(min = 36.dp)
            .clip(shape)
            .background(SURFACE_ALT)
            .border(1.dp, BORDER, shape)
            .focusRing(shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(text, 13.sp, TEXT, FontWeight.SemiBold)
    }
}

@Composable
internal fun TextAction(
    text: String,
    color: Color = ACCENT,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .heightIn(min = 38.dp)
            .clip(shape)
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(text, 13.sp, if (enabled) color else DISABLED_TEXT, FontWeight.SemiBold)
    }
}

@Composable
internal fun StatusPill(text: String, color: Color, background: Color) {
    Box(
        Modifier
            .clip(CircleShape)
            .background(background)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    ) {
        Label(text, 11.sp, color, FontWeight.SemiBold)
    }
}

@Composable
internal fun ProgressBarCard(fraction: Float, text: String) {
    SurfaceCard {
        Box(
            Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape)
                .background(BORDER),
        ) {
            Box(
                Modifier
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(ACCENT),
            )
        }
        if (text.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Label(text, 13.sp, TEXT, FontWeight.Medium)
        }
    }
}

@Composable
internal fun ResultCard(result: SyncResult) {
    SurfaceCard(
        borderColor = if (result.ok) OK else DANGER,
        backgroundColor = if (result.ok) SURFACE else DANGER_BG,
    ) {
        Label(
            if (result.ok) "Sync complete" else "Sync stopped",
            15.sp,
            if (result.ok) OK else DANGER,
            FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        result.summary().lines().filter { it.isNotBlank() }.forEach { line ->
            Label(line, 13.sp, if (result.ok) TEXT else DANGER_TEXT)
            Spacer(Modifier.height(2.dp))
        }
    }
}

@Composable
internal fun QrCodeCard(url: String, title: String, subtitle: String) {
    val qrBitmap = remember(url) {
        runCatching { QrCode.toBitmap(url, moduleScale = 8, quietModules = 3).asImageBitmap() }.getOrNull()
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(SURFACE)
            .border(1.dp, BORDER, RoundedCornerShape(18.dp))
            .padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (qrBitmap != null) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White)
                    .padding(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = qrBitmap,
                    contentDescription = title,
                    modifier = Modifier.size(164.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
        }
        Label(title, 14.sp, TEXT, FontWeight.SemiBold, align = TextAlign.Center)
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Label(subtitle, 12.sp, MUTED, align = TextAlign.Center)
        }
    }
}

@Composable
internal fun CodeField(
    value: String,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)

    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(SURFACE)
            .border(if (focused) 3.dp else 1.dp, if (focused) FOCUS else BORDER, shape)
            .padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            modifier = modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused },
            textStyle = TextStyle(
                color = TEXT,
                fontSize = 36.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                letterSpacing = 10.sp,
            ),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            cursorBrush = SolidColor(ACCENT),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (value.isEmpty()) {
                        Label("0000", 36.sp, Color(0xFF3E4B59), FontWeight.Bold)
                    }
                    inner()
                }
            },
        )
    }
}

@Composable
internal fun TextInputField(
    value: String,
    placeholder: String,
    keyboardType: KeyboardType,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)

    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(SURFACE_ALT)
            .border(if (focused) 2.5.dp else 1.dp, if (focused) FOCUS else BORDER, shape)
            .padding(horizontal = 14.dp, vertical = 11.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused },
            textStyle = TextStyle(color = TEXT, fontSize = 14.sp),
            keyboardOptions = KeyboardOptions(
                keyboardType = keyboardType,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            cursorBrush = SolidColor(ACCENT),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth()) {
                    if (value.isEmpty()) {
                        Label(placeholder, 14.sp, Color(0xFF4F5E6E))
                    }
                    inner()
                }
            },
        )
    }
}

@Composable
internal fun Label(
    text: String,
    size: TextUnit,
    color: Color,
    weight: FontWeight = FontWeight.Normal,
    align: TextAlign = TextAlign.Start,
    modifier: Modifier = Modifier,
) {
    BasicText(
        text = text,
        modifier = modifier,
        style = TextStyle(
            color = color,
            fontSize = size,
            fontWeight = weight,
            textAlign = align,
            lineHeight = (size.value * 1.35f).sp,
        ),
    )
}

internal fun shorten(value: String, max: Int): String =
    if (value.length <= max) value else value.take(max - 1) + "…"
