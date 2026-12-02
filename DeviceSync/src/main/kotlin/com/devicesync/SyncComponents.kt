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

// Clean OLED / Android-TV dark palette.
internal val BG = Color(0xFF0B1016)
internal const val BG_INT = 0xFF0B1016.toInt()
internal val SURFACE = Color(0xFF131A22)
internal val SURFACE_ALT = Color(0xFF1A2330)
internal val SURFACE_SELECTED = Color(0xFF192B40)
internal val BORDER = Color(0xFF243140)
internal val TEXT = Color(0xFFF0F6FC)
internal val MUTED = Color(0xFF8FA1B3)
internal val ACCENT = Color(0xFF4DA3FF)
internal val ON_ACCENT = Color(0xFF061320)
internal val OK = Color(0xFF4ED486)
internal val OK_BG = Color(0xFF12291E)
internal val WARN = Color(0xFFFFBF5E)
internal val WARN_BG = Color(0xFF2A2012)
internal val DANGER = Color(0xFFFF6B6B)
internal val DANGER_TEXT = Color(0xFFFFB4B4)
internal val DANGER_BG = Color(0xFF2B1519)
internal val PILL = Color(0xFF1F2A37)
internal val DISABLED_BG = Color(0xFF1C242E)
internal val DISABLED_TEXT = Color(0xFF647585)
internal val FOCUS = Color(0xFF8FD0FF)

/**
 * Draws a crisp D-pad/keyboard focus ring around interactive elements for TV navigation.
 */
@Composable
internal fun Modifier.focusRing(shape: Shape): Modifier {
    var focused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(3.dp, FOCUS, shape) else Modifier)
}

@Composable
internal fun TopBar(
    title: String,
    subtitle: String = "",
    backLabel: String?,
    onBack: () -> Unit,
) {
    Box(Modifier.fillMaxWidth()) {
        Column(Modifier.align(Alignment.CenterStart).padding(end = 90.dp)) {
            Label(title, 22.sp, TEXT, FontWeight.Bold)
            if (subtitle.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Label(subtitle, 12.sp, MUTED)
            }
        }
        if (backLabel != null) {
            Box(Modifier.align(Alignment.CenterEnd)) {
                TextAction(backLabel, onClick = onBack)
            }
        }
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
        // Fractional widths sum cleanly (0.333f of 100%, 0.5f of remaining 66.7%, 1f of 33.3%)
        // so we avoid Modifier.weight which can mismatch Compose 1.11.x defaults.
        Row(
            Modifier
                .widthIn(max = 620.dp)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NavTabButton(
                label = "Cloud",
                selected = selectedTab == MainTab.CLOUD,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(0.333f).padding(horizontal = 4.dp),
            ) { onSelect(MainTab.CLOUD) }

            NavTabButton(
                label = "Wi-Fi",
                selected = selectedTab == MainTab.WIFI,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(0.5f).padding(horizontal = 4.dp),
            ) { onSelect(MainTab.WIFI) }

            NavTabButton(
                label = "Guide",
                selected = selectedTab == MainTab.GUIDE,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(1f).padding(horizontal = 4.dp),
            ) { onSelect(MainTab.GUIDE) }
        }
    }
}

@Composable
private fun NavTabButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val bg = when {
        selected && enabled -> ACCENT
        selected -> DISABLED_BG
        else -> Color.Transparent
    }
    val fg = when {
        !enabled -> DISABLED_TEXT
        selected -> ON_ACCENT
        else -> MUTED
    }
    Box(
        modifier
            .heightIn(min = 44.dp)
            .clip(shape)
            .background(bg)
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(
            text = label,
            size = 15.sp,
            color = fg,
            weight = if (selected) FontWeight.Bold else FontWeight.Medium,
            align = TextAlign.Center,
        )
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
            .clip(RoundedCornerShape(16.dp))
            .background(backgroundColor)
            .border(1.dp, borderColor, RoundedCornerShape(16.dp))
            .padding(14.dp),
        content = content,
    )
}

@Composable
internal fun SectionLabel(text: String) {
    Label(text, 11.sp, MUTED, FontWeight.SemiBold)
}

@Composable
internal fun StatusVerdictCard(
    preview: SyncPreview?,
    loading: Boolean,
    remoteLabel: String,
    emptyTitle: String,
    emptyDetail: String,
    onRefresh: (() -> Unit)? = null,
    refreshEnabled: Boolean = true,
) {
    if (loading) {
        SurfaceCard {
            StatusPill("CHECKING", MUTED, PILL)
            Spacer(Modifier.height(8.dp))
            Label("Checking $remoteLabel...", 15.sp, TEXT, FontWeight.Medium)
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
            Spacer(Modifier.height(8.dp))
            Label(emptyTitle, 16.sp, TEXT, FontWeight.SemiBold)
            if (emptyDetail.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Label(emptyDetail, 12.sp, MUTED)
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
        VerdictKind.DIFFERENT_CHANGES -> Triple(ACCENT, PILL, ACCENT)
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
        Spacer(Modifier.height(8.dp))
        Label(verdict.title, 17.sp, TEXT, FontWeight.SemiBold)
        Spacer(Modifier.height(2.dp))
        Label(verdict.detail, 13.sp, MUTED)
        if (verdict.remoteSummary.isNotBlank() && verdict.kind != VerdictKind.IN_SYNC && verdict.kind != VerdictKind.PEER_EMPTY) {
            Spacer(Modifier.height(8.dp))
            Label("$remoteLabel: ${verdict.remoteSummary}", 12.sp, MUTED)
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
    val shape = RoundedCornerShape(16.dp)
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
                .padding(horizontal = 14.dp, vertical = 12.dp),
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
            Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(1.dp).background(BORDER))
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
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onToggle)
            .padding(vertical = 10.dp, horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(22.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (checked && enabled) ACCENT else if (checked) DISABLED_BG else Color.Transparent)
                .border(2.dp, if (checked && enabled) ACCENT else BORDER, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) Label("✓", 14.sp, if (enabled) ON_ACCENT else DISABLED_TEXT, FontWeight.Bold)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.padding(end = 8.dp)) {
            Label(label, 15.sp, if (enabled) TEXT else MUTED, FontWeight.Medium)
            if (detail.isNotBlank()) {
                Label(detail, 12.sp, MUTED)
            }
        }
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
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(SURFACE)
            .border(1.dp, BORDER, shape)
            .focusRing(shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        if (badge != null) {
            StatusPill(badge, ACCENT, PILL)
            Spacer(Modifier.height(6.dp))
        }
        Label(title, 18.sp, TEXT, FontWeight.SemiBold)
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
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
        else -> SURFACE
    }
    val fg = when {
        !enabled -> DISABLED_TEXT
        primary -> ON_ACCENT
        else -> TEXT
    }
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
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
internal fun TextAction(
    text: String,
    color: Color = ACCENT,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .heightIn(min = 40.dp)
            .clip(shape)
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(text, 13.sp, if (enabled) color else DISABLED_TEXT, FontWeight.SemiBold)
    }
}

@Composable
internal fun StatusPill(text: String, color: Color, background: Color) {
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(background)
            .padding(horizontal = 8.dp, vertical = 3.dp),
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
                .clip(RoundedCornerShape(4.dp))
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
            16.sp,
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
            .clip(RoundedCornerShape(16.dp))
            .background(SURFACE)
            .border(1.dp, BORDER, RoundedCornerShape(16.dp))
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
                    modifier = Modifier.size(168.dp),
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
    val shape = RoundedCornerShape(14.dp)

    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(SURFACE)
            .border(if (focused) 3.dp else 1.dp, if (focused) FOCUS else BORDER, shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused },
            textStyle = TextStyle(color = TEXT, fontSize = 15.sp),
            keyboardOptions = KeyboardOptions(
                keyboardType = keyboardType,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            cursorBrush = SolidColor(ACCENT),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth()) {
                    if (value.isEmpty()) {
                        Label(placeholder, 15.sp, Color(0xFF44515C))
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
