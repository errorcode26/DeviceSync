package com.devicesync

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
