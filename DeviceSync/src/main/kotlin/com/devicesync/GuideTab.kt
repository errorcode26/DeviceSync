package com.devicesync

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun GuideTabContent(state: UiState, controller: SyncUiController) {
    val topFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { topFocus.requestFocus() } }

    SurfaceCard {
        StatusPill("CLOUD", ACCENT, PILL)
        Spacer(Modifier.height(8.dp))
        Label("GitHub Sync", 16.sp, TEXT, FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Label(
            "1. Open Cloud -> Sign in with GitHub.\n" +
                "2. On TV, scan the QR with your phone.\n" +
                "3. Tap Sync Now or enable Auto-sync.",
            13.sp,
            MUTED,
        )
        Spacer(Modifier.height(10.dp))
        BigButton(
            text = "Open Cloud Sync",
            primary = false,
            modifier = Modifier.focusRequester(topFocus),
        ) { controller.selectTab(MainTab.CLOUD) }
    }

    Spacer(Modifier.height(10.dp))
    SurfaceCard {
        StatusPill("WI-FI", OK, OK_BG)
        Spacer(Modifier.height(8.dp))
        Label("Local Wi-Fi Sync", 16.sp, TEXT, FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Label(
            "1. Join the same Wi-Fi on both devices.\n" +
                "2. Tap Host on one and Join on the other.\n" +
                "3. Enter the 4-digit code and tap Sync Now.",
            13.sp,
            MUTED,
        )
        Spacer(Modifier.height(10.dp))
        BigButton("Open Wi-Fi Sync", primary = false) {
            controller.selectTab(MainTab.WIFI)
        }
    }

    Spacer(Modifier.height(10.dp))
    SurfaceCard {
        Label("Quick notes", 15.sp, TEXT, FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Label(
            "• Cloud saves inside your own private GitHub repo.\n" +
                "• Each profile keeps its own backup.\n" +
                "• Use Wi-Fi for offline .cs3 plugins.",
            13.sp,
            MUTED,
        )
    }

    Spacer(Modifier.height(10.dp))
    Label("DeviceSync v${BuildConfig.PLUGIN_VERSION}", 12.sp, MUTED)
}
