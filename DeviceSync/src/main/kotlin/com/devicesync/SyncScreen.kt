package com.devicesync

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lagradost.cloudstream3.utils.DataStoreHelper

/**
 * Full-screen Compose version of the sync flow: pick a device or enter its
 * code, inspect what will be copied where, then sync with a real progress bar.
 *
 * It is added on top of the current activity content instead of replacing it,
 * so CloudStream's own screen is never detached or recomposed.
 */
class ComposeSyncScreen(private val activity: Activity) {

    private var root: View? = null
    private var controller: SyncUiController? = null
    private var backCallback: OnBackPressedCallback? = null

    fun show() {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
            ?: throw IllegalStateException("No content view to attach to")

        // The activity is edge-to-edge on Android 15+, so the overlay has to
        // inset itself or the header lands under the status bar. Padding on a
        // plain FrameLayout keeps the Compose content away from window-inset
        // APIs, which are another version-sensitive surface.
        val container = FrameLayout(activity)
        container.setBackgroundColor(BG_INT)
        container.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom,
                )
            }
            insets
        }

        val view = ComposeView(activity)
        view.setBackgroundColor(BG_INT)
        container.addView(view, ViewGroup.LayoutParams(-1, -1))
        content.addView(container, ViewGroup.LayoutParams(-1, -1))
        root = container

        try {
            val created = SyncUiController(activity) { close() }
            controller = created

            // While the overlay is open, Back must navigate it, not finish the
            // activity the user was in before.
            val back = object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val current = controller
                    if (current == null) close() else current.back()
                }
            }
            (activity as? OnBackPressedDispatcherOwner)?.onBackPressedDispatcher?.addCallback(back)
            backCallback = back

            view.setContent { DeviceSyncScreen(created) }
            created.start()
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    fun close() {
        backCallback?.remove()
        backCallback = null
        controller?.stop()
        controller = null
        root?.let { view -> (view.parent as? ViewGroup)?.removeView(view) }
        root = null
        if (DeviceSyncPlugin.currentActivity === activity) {
            DeviceSyncPlugin.currentActivity = null
        }
    }
}

// ------------------------------------------------------------------ palette

private val BG = Color(0xFF111317)
private val BG_INT = 0xFF111317.toInt()
private val CARD = Color(0xFF1A1F26)
private val CARD_SELECTED = Color(0xFF1E2B3A)
private val BORDER = Color(0xFF2E3844)
private val TEXT = Color(0xFFF2F5F7)
private val MUTED = Color(0xFF9FB0BD)
private val ACCENT = Color(0xFF4DA3FF)
private val ON_ACCENT = Color(0xFF07131F)
private val OK = Color(0xFF5BD68A)
private val OK_BG = Color(0xFF13261C)
private val WARN = Color(0xFFFFC266)
private val WARN_BG = Color(0xFF2B2214)
private val DANGER = Color(0xFFFF6B6B)
private val DANGER_TEXT = Color(0xFFFFB3B3)
private val DANGER_BG = Color(0xFF2A1618)
private val PILL = Color(0xFF25303C)
private val DISABLED_BG = Color(0xFF232B34)
private val DISABLED_TEXT = Color(0xFF6F8090)
private val FOCUS = Color(0xFF8FD0FF)

/**
 * Draws a ring around the element that currently has D-pad/keyboard focus.
 * Placed before [clickable] so it observes the focus node that clickable
 * creates; the ring is purely visual and never changes the hit area.
 */
@Composable
private fun Modifier.focusRing(shape: Shape): Modifier {
    var focused by remember { mutableStateOf(false) }
    return this
        .onFocusChanged { focused = it.isFocused }
        .then(if (focused) Modifier.border(3.dp, FOCUS, shape) else Modifier)
}

// -------------------------------------------------------------------- state

private enum class Page { HOME, HOSTING, CODE, CONNECTED }

private data class LocalSummary(
    val deviceName: String,
    val accountName: String,
    val accountIndex: Int,
    val inventory: DeviceInventory,
)

private data class UiState(
    val page: Page = Page.HOME,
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
)

/**
 * Owns the screen state and every background call. Compose only reads
 * [state]; nothing here touches views directly.
 */
private class SyncUiController(
    private val activity: Activity,
    private val onClose: () -> Unit,
) {

    val state = mutableStateOf(UiState())

    private val handler = Handler(Looper.getMainLooper())
    private var ticker: Runnable? = null
    private var closed = false
    private var scanGeneration = 0

    fun start() {
        refreshLocalSummary()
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
        ticker?.let { handler.removeCallbacks(it) }
        ticker = null
        SyncSession.stop()
        if (DeviceSyncPlugin.currentActivity === activity) {
            DeviceSyncPlugin.currentActivity = null
        }
    }

    fun refreshLocalSummary() {
        Thread {
            val summary = try {
                LocalSummary(
                    deviceName = SyncSession.deviceName,
                    accountName = SyncData.currentAccountName(),
                    accountIndex = DataStoreHelper.selectedKeyIndex,
                    inventory = SyncData.inventory(),
                )
            } catch (_: Throwable) {
                null
            }
            if (summary != null) {
                handler.post {
                    if (!closed) state.value = state.value.copy(localSummary = summary)
                }
            }
        }.apply { isDaemon = true }.start()
    }

    // ------------------------------------------------------------- navigation

    fun back() {
        if (state.value.syncing) return
        when (state.value.page) {
            Page.HOME -> onClose()
            Page.CODE -> {
                scanGeneration++
                state.value = state.value.copy(
                    page = Page.HOME,
                    busy = false,
                    scanning = false,
                    error = null,
                )
            }
            Page.HOSTING, Page.CONNECTED -> home()
        }
    }

    fun home() {
        if (state.value.syncing) return
        scanGeneration++
        SyncSession.stop()
        state.value = UiState(localSummary = state.value.localSummary)
        refreshLocalSummary()
    }

    // ---------------------------------------------------------------- hosting

    fun host() {
        val code = SyncSession.host()
        if (code == null) {
            state.value = state.value.copy(
                error = "Could not start the local server. Another app may be using the port.",
            )
            return
        }
        state.value = state.value.copy(
            page = Page.HOSTING,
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

    fun stopHosting() {
        if (state.value.syncing) return
        SyncSession.stop()
        state.value = UiState(localSummary = state.value.localSummary)
        refreshLocalSummary()
    }

    // ------------------------------------------------------------------ join

    /**
     * Opens the join screen and triggers a background LAN discovery scan so
     * nearby hosting devices appear automatically alongside direct code entry.
     */
    fun enterCode() {
        state.value = state.value.copy(
            page = Page.CODE,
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

    // -------------------------------------------------------------- connecting

    fun setCode(value: String) {
        state.value = state.value.copy(
            code = value.filter { it.isDigit() }.take(4),
            error = null,
        )
    }

    fun join() {
        val current = state.value
        if (current.busy) return
        if (current.code.length != 4) {
            state.value = current.copy(error = "Enter the 4-digit code from the other device.")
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
                            page = Page.CONNECTED,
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
                        loadPreview(clearFirst = true)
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

    /** Reads both manifests and works out which side has the newest data. */
    fun loadPreview(clearFirst: Boolean = true) {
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
                        "Could not read the other device's summary. You can still sync."
                    } else {
                        state.value.error
                    },
                )
            }
        }.apply { isDaemon = true }.start()
    }

    // ------------------------------------------------------------------ scope

    fun setPlugins(value: Boolean) {
        state.value = state.value.copy(scope = state.value.scope.copy(plugins = value))
    }

    fun setHistory(value: Boolean) {
        state.value = state.value.copy(scope = state.value.scope.copy(history = value))
    }

    fun setBookmarks(value: Boolean) {
        state.value = state.value.copy(scope = state.value.scope.copy(bookmarks = value))
    }

    // ------------------------------------------------------------------- sync

    fun startSync() {
        val current = state.value
        if (current.syncing || current.previewLoading) return
        if (!current.scope.any) {
            state.value = current.copy(error = "Pick at least one thing to sync.")
            return
        }
        if (current.preview?.accountsMatch == false) {
            state.value = current.copy(error = "Both devices must use the same profile.")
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
            if (result.ok) {
                loadPreview(clearFirst = false)
            }
        }
    }

    private fun syncFromSession() {
        val current = state.value
        val next = when (current.page) {
            Page.HOSTING -> current.copy(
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
            Page.CONNECTED -> current.copy(
                syncing = SyncSession.syncing,
                progress = SyncSession.progress,
                progressText = if (SyncSession.syncing) SyncSession.syncStatus else "",
                result = SyncSession.lastResult ?: current.result,
            )
            else -> current
        }
        if (next != current) state.value = next
    }
}

// -------------------------------------------------------------------- screen

@Composable
private fun DeviceSyncScreen(controller: SyncUiController) {
    val state = controller.state.value

    Box(
        Modifier
            .fillMaxSize()
            .background(BG),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier
                .widthIn(max = 680.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 18.dp),
        ) {
            Header(state.page, state.syncing, controller)
            Spacer(Modifier.height(16.dp))

            when (state.page) {
                Page.HOME -> HomePage(state, controller)
                Page.HOSTING -> HostPage(state, controller)
                Page.CODE -> CodePage(state, controller)
                Page.CONNECTED -> ConnectedPage(state, controller)
            }
        }
    }
}

@Composable
private fun Header(page: Page, syncing: Boolean, controller: SyncUiController) {
    // No Modifier.weight here: it compiles to a default-argument helper that
    // newer Compose builds no longer ship. Box alignment does the same job.
    Box(Modifier.fillMaxWidth()) {
        Label(
            text = when (page) {
                Page.HOME -> "Device Sync"
                Page.HOSTING -> "Host Device"
                Page.CODE -> "Join Device"
                Page.CONNECTED -> "Ready to Sync"
            },
            size = 26.sp,
            color = TEXT,
            weight = FontWeight.Bold,
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(end = 96.dp),
        )
        if (!syncing) {
            Box(Modifier.align(Alignment.CenterEnd)) {
                TextAction(if (page == Page.HOME) "Close" else "Back") { controller.back() }
            }
        }
    }
}

@Composable
private fun HomePage(state: UiState, controller: SyncUiController) {
    Label("Sync plugins, watch history and bookmarks over your Wi-Fi.", 15.sp, MUTED)
    Spacer(Modifier.height(16.dp))

    state.localSummary?.let { local ->
        LocalDeviceCard(local)
        Spacer(Modifier.height(16.dp))
    }

    // Give the first action focus so a TV remote works without hunting.
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }

    ActionCard(
        title = "Host this device",
        subtitle = "Show a 4-digit pairing code for another device.",
        badge = "SEND / RECEIVE",
        modifier = Modifier.focusRequester(first),
    ) { controller.host() }

    Spacer(Modifier.height(12.dp))

    ActionCard(
        title = "Join a device",
        subtitle = "Find nearby devices or enter the 4-digit code.",
        badge = "CONNECT",
    ) { controller.enterCode() }

    Spacer(Modifier.height(22.dp))
    Label(
        "Active profile only. Cloud library stays untouched. · v${BuildConfig.PLUGIN_VERSION}",
        13.sp,
        MUTED,
    )

    state.error?.let {
        Spacer(Modifier.height(14.dp))
        ErrorCard(it)
    }
}

@Composable
private fun HostPage(state: UiState, controller: SyncUiController) {
    if (state.connected) {
        StatusPill("CONNECTED", OK, OK_BG)
        Spacer(Modifier.height(10.dp))
        Label(
            "Paired with ${state.peerName ?: "the other device"}",
            22.sp,
            TEXT,
            FontWeight.SemiBold,
        )
        Spacer(Modifier.height(6.dp))
        Label(
            "Start the sync on ${state.peerName ?: "the other device"}. Keep this screen open.",
            15.sp,
            MUTED,
        )
        Spacer(Modifier.height(18.dp))

        state.localSummary?.let { local ->
            LocalDeviceCard(local)
            Spacer(Modifier.height(18.dp))
        }

        if (state.syncing) {
            Progress(state.progress, state.progressText.ifBlank { "Syncing..." })
            Spacer(Modifier.height(18.dp))
        }

        state.result?.let {
            ResultCard(it)
            Spacer(Modifier.height(18.dp))
        }

        state.error?.let {
            ErrorCard(it)
            Spacer(Modifier.height(14.dp))
        }

        BigButton(
            text = "Stop hosting",
            primary = false,
            enabled = !state.syncing,
        ) { controller.stopHosting() }
        return
    }

    Label("Enter this code on the other device", 15.sp, MUTED)
    Spacer(Modifier.height(12.dp))
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(CARD)
            .border(1.dp, if (state.codeExpired) WARN else BORDER, RoundedCornerShape(18.dp))
            .padding(vertical = 26.dp, horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            BasicText(
                text = state.hostCode ?: "----",
                style = TextStyle(
                    color = if (state.codeExpired) WARN else ACCENT,
                    fontSize = 54.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 12.sp,
                    textAlign = TextAlign.Center,
                ),
            )
            Spacer(Modifier.height(10.dp))
            if (state.codeExpired) {
                StatusPill("CODE EXPIRED", WARN, WARN_BG)
            } else {
                val mins = state.codeRemainingSeconds / 60
                val secs = state.codeRemainingSeconds % 60
                val timer = "%d:%02d".format(mins, secs)
                StatusPill("EXPIRES IN $timer", MUTED, PILL)
            }
        }
    }

    val address = state.hostAddress
    if (address != null && state.hostPort > 0) {
        Spacer(Modifier.height(12.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(CARD)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Column {
                Label("LOCAL ADDRESS", 10.sp, MUTED, FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Label("$address:${state.hostPort}", 15.sp, TEXT, FontWeight.Medium)
            }
        }
    }

    state.localSummary?.let { local ->
        Spacer(Modifier.height(12.dp))
        LocalDeviceCard(local)
    }

    Spacer(Modifier.height(14.dp))
    Label(
        if (state.codeExpired) {
            "This code expired. Generate a new code to pair."
        } else {
            "Waiting for another device to connect..."
        },
        15.sp,
        if (state.codeExpired) WARN else MUTED,
    )
    Spacer(Modifier.height(20.dp))

    BigButton("New code", primary = state.codeExpired) { controller.host() }
    Spacer(Modifier.height(10.dp))
    BigButton("Stop hosting", primary = false) { controller.stopHosting() }
}

@Composable
private fun CodePage(state: UiState, controller: SyncUiController) {
    val field = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { field.requestFocus() } }

    // Nearby devices discovered via LAN broadcast
    Box(Modifier.fillMaxWidth()) {
        Label(
            "NEARBY DEVICES",
            11.sp,
            MUTED,
            FontWeight.SemiBold,
            modifier = Modifier.align(Alignment.CenterStart),
        )
        if (!state.busy) {
            Box(Modifier.align(Alignment.CenterEnd)) {
                TextAction(if (state.scanning) "Scanning..." else "Scan again") {
                    if (!state.scanning) controller.scanDevices()
                }
            }
        }
    }
    Spacer(Modifier.height(6.dp))

    if (state.discovered.isEmpty()) {
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(CARD)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Label(
                if (state.scanning) {
                    "Looking for hosting devices on your Wi-Fi..."
                } else {
                    "No devices broadcast nearby. Enter the 4-digit code below — we'll still scan your network."
                },
                14.sp,
                MUTED,
            )
        }
    } else {
        state.discovered.forEach { host ->
            val selected = state.selectedHost?.address == host.address &&
                state.selectedHost.port == host.port
            val localIndex = state.localSummary?.accountIndex ?: -1
            val profileMismatch = localIndex >= 0 && host.accountIndex >= 0 &&
                localIndex != host.accountIndex

            DiscoveredHostCard(
                host = host,
                selected = selected,
                profileMismatch = profileMismatch,
                enabled = !state.busy,
            ) {
                controller.selectHost(host)
                runCatching { field.requestFocus() }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    Spacer(Modifier.height(16.dp))
    Label("Enter the 4-digit code", 20.sp, TEXT, FontWeight.SemiBold)
    Spacer(Modifier.height(4.dp))
    Label(
        state.selectedHost?.let { "Pairing with ${it.name} (${it.address})." }
            ?: "Shown on the hosting device.",
        14.sp,
        MUTED,
    )
    Spacer(Modifier.height(12.dp))

    CodeField(
        value = state.code,
        enabled = !state.busy,
        onValueChange = controller::setCode,
        onDone = {
            if (state.code.length == 4 && !state.busy) controller.join()
        },
        modifier = Modifier.focusRequester(field),
    )

    Spacer(Modifier.height(16.dp))
    state.error?.let {
        ErrorCard(it)
        Spacer(Modifier.height(12.dp))
    }
    if (state.busy) {
        Label(state.busyText.ifBlank { "Connecting..." }, 15.sp, TEXT)
        Spacer(Modifier.height(12.dp))
    }

    BigButton("Connect", enabled = state.code.length == 4 && !state.busy) { controller.join() }

    Spacer(Modifier.height(12.dp))
    TextAction(if (state.showAddress) "Hide manual IP address" else "Enter IP address manually") {
        controller.toggleAddress()
    }

    if (state.showAddress) {
        Spacer(Modifier.height(10.dp))
        AddressField(
            value = state.manualAddress,
            onValueChange = controller::setAddress,
            onDone = {
                if (state.code.length == 4 && !state.busy) controller.join()
            },
        )
        Spacer(Modifier.height(6.dp))
        Label("Use e.g. 192.168.1.50 or 192.168.1.50:45871 if automatic search fails.", 13.sp, MUTED)
    }
}

@Composable
private fun ConnectedPage(state: UiState, controller: SyncUiController) {
    StatusPill("PAIRED", OK, OK_BG)
    Spacer(Modifier.height(10.dp))
    Label("Connected to ${state.peerName ?: "the other device"}", 22.sp, TEXT, FontWeight.SemiBold)
    Spacer(Modifier.height(14.dp))

    if (state.previewLoading) {
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(CARD)
                .padding(18.dp),
        ) {
            Label("Checking the other device's profile and data...", 15.sp, MUTED)
        }
    } else {
        PreviewCard(state.preview)
    }
    Spacer(Modifier.height(16.dp))

    Label("INCLUDE IN SYNC", 11.sp, MUTED, FontWeight.SemiBold)
    Spacer(Modifier.height(6.dp))

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(CARD)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        CheckRow(
            label = "Plugins & repositories",
            detail = "Install missing or newer versions.",
            checked = state.scope.plugins,
            enabled = !state.syncing,
        ) { controller.setPlugins(!state.scope.plugins) }

        CheckRow(
            label = "Watch history",
            detail = "Merge resume progress & episodes.",
            checked = state.scope.history,
            enabled = !state.syncing,
        ) { controller.setHistory(!state.scope.history) }

        CheckRow(
            label = "Bookmarks",
            detail = "Merge library lists & watch status.",
            checked = state.scope.bookmarks,
            enabled = !state.syncing,
        ) { controller.setBookmarks(!state.scope.bookmarks) }
    }

    Spacer(Modifier.height(18.dp))

    if (state.syncing) {
        Progress(state.progress, state.progressText.ifBlank { "Syncing..." })
        Spacer(Modifier.height(16.dp))
    }

    state.result?.let {
        ResultCard(it)
        Spacer(Modifier.height(16.dp))
    }

    state.error?.let {
        ErrorCard(it)
        Spacer(Modifier.height(14.dp))
    }

    val blocked = state.preview?.accountsMatch == false
    BigButton(
        text = if (state.result?.ok == true) "Sync again" else "Sync now",
        enabled = !state.syncing && !state.previewLoading && state.scope.any && !blocked,
    ) { controller.startSync() }

    Spacer(Modifier.height(10.dp))
    BigButton("Disconnect", primary = false, enabled = !state.syncing) { controller.home() }
}

// ----------------------------------------------------------------- components

@Composable
private fun LocalDeviceCard(local: LocalSummary) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CARD)
            .border(1.dp, BORDER, RoundedCornerShape(14.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Box(Modifier.fillMaxWidth()) {
            Label(
                shorten(local.deviceName, 22),
                16.sp,
                TEXT,
                FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.CenterStart).padding(end = 120.dp),
            )
            Box(Modifier.align(Alignment.CenterEnd)) {
                val badge = "Profile ${local.accountIndex + 1} · ${shorten(local.accountName, 14)}"
                StatusPill(badge, MUTED, PILL)
            }
        }
        Spacer(Modifier.height(6.dp))
        Label(local.inventory.describe(), 13.sp, MUTED)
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
    val bg = if (selected) CARD_SELECTED else CARD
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
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Box(Modifier.fillMaxWidth()) {
            Label(
                shorten(host.name, 22),
                17.sp,
                TEXT,
                FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.CenterStart).padding(end = 110.dp),
            )
            Box(Modifier.align(Alignment.CenterEnd)) {
                if (selected) {
                    StatusPill("SELECTED", ON_ACCENT, ACCENT)
                } else if (host.accountIndex >= 0) {
                    val label = "Profile ${host.accountIndex + 1}" +
                        if (host.account.isNotBlank()) " · ${shorten(host.account, 10)}" else ""
                    StatusPill(
                        label,
                        if (profileMismatch) DANGER_TEXT else MUTED,
                        if (profileMismatch) DANGER_BG else PILL,
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Label(
            "${host.address}:${host.port} · ${host.history} history · ${host.bookmarks} bookmarks",
            13.sp,
            MUTED,
        )
        if (profileMismatch) {
            Spacer(Modifier.height(4.dp))
            Label("Different profile than this device", 12.sp, DANGER_TEXT)
        }
    }
}

@Composable
private fun PreviewCard(preview: SyncPreview?) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(CARD)
            .border(1.dp, if (preview?.accountsMatch == false) DANGER else BORDER, RoundedCornerShape(16.dp))
            .padding(18.dp),
    ) {
        if (preview == null) {
            Label("No summary from the other device. You can still sync.", 15.sp, MUTED)
            return@Column
        }

        // One verdict line first, so nobody has to read the table to get it.
        Label(
            summaryLine(preview),
            17.sp,
            if (preview.accountsMatch) TEXT else DANGER,
            FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        Label(
            if (preview.accountsMatch) {
                "Newest entry wins. Nothing is deleted unless removed since the last sync."
            } else {
                "Switch both devices to the same profile before syncing."
            },
            13.sp,
            if (preview.accountsMatch) MUTED else DANGER_TEXT,
        )
        Spacer(Modifier.height(16.dp))

        Row(Modifier.fillMaxWidth()) {
            Label(
                "THIS DEVICE",
                10.sp,
                MUTED,
                FontWeight.SemiBold,
                modifier = Modifier.fillMaxWidth(0.49f).padding(end = 12.dp),
            )
            Spacer(Modifier.width(1.dp))
            Label(
                "OTHER DEVICE",
                10.sp,
                MUTED,
                FontWeight.SemiBold,
                modifier = Modifier.fillMaxWidth(1f).padding(start = 12.dp),
            )
        }
        Spacer(Modifier.height(8.dp))

        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            DeviceColumn(
                name = preview.localName,
                account = preview.localAccount,
                index = preview.localAccountIndex,
                inventory = preview.local,
                sameProfile = preview.accountsMatch,
                modifier = Modifier.fillMaxWidth(0.49f).padding(end = 12.dp),
            )
            Box(Modifier.width(1.dp).fillMaxHeight().background(BORDER))
            DeviceColumn(
                name = preview.peerName,
                account = preview.peerAccount,
                index = preview.peerAccountIndex,
                inventory = preview.peer,
                sameProfile = preview.accountsMatch,
                modifier = Modifier.fillMaxWidth(1f).padding(start = 12.dp),
            )
        }

        Spacer(Modifier.height(16.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(BORDER))
        Spacer(Modifier.height(14.dp))

        Label("NEWEST DATA", 10.sp, MUTED, FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        NewestRow(
            "History",
            newestSide(
                preview.localNewestHistory,
                preview.peerNewestHistory,
                preview.peerName,
            ),
        )
        Spacer(Modifier.height(8.dp))
        NewestRow(
            "Bookmarks",
            newestSide(
                preview.localNewestBookmark,
                preview.peerNewestBookmark,
                preview.peerName,
            ),
        )
    }
}

@Composable
private fun DeviceColumn(
    name: String,
    account: String,
    index: Int,
    inventory: DeviceInventory,
    sameProfile: Boolean,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Label(shorten(name, 16), 17.sp, TEXT, FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        ProfileTag(account, index, sameProfile)
        Spacer(Modifier.height(12.dp))
        Metric("History", inventory.history)
        Spacer(Modifier.height(6.dp))
        Metric("Bookmarks", inventory.bookmarks)
        Spacer(Modifier.height(6.dp))
        Metric("Plugins", inventory.plugins)
    }
}

/** The profile each device will actually sync, shown as a small tag. */
@Composable
private fun ProfileTag(account: String, index: Int, sameProfile: Boolean) {
    val badge = if (index >= 0) "Profile ${index + 1}" else "Profile"
    val name = if (index >= 0) account else ""

    Column {
        StatusPill(
            text = badge,
            color = if (sameProfile) MUTED else DANGER_TEXT,
            background = if (sameProfile) PILL else DANGER_BG,
        )
        if (name.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Label(shorten(name, 18), 12.sp, if (sameProfile) MUTED else DANGER_TEXT)
        }
    }
}

@Composable
private fun Metric(label: String, value: Int) {
    Row(Modifier.fillMaxWidth()) {
        Label(label, 13.sp, MUTED, modifier = Modifier.fillMaxWidth(0.65f))
        Label(
            value.toString(),
            15.sp,
            if (value == 0) MUTED else TEXT,
            FontWeight.SemiBold,
            align = TextAlign.End,
            modifier = Modifier.fillMaxWidth(1f),
        )
    }
}

@Composable
private fun NewestRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Label(label, 14.sp, MUTED, modifier = Modifier.fillMaxWidth(0.32f))
        Label(value, 14.sp, TEXT, FontWeight.Medium, modifier = Modifier.fillMaxWidth(1f))
    }
}

private fun shorten(value: String, max: Int): String =
    if (value.length <= max) value else value.take(max - 1) + "…"

private fun newestSide(mine: Long, theirs: Long, peerName: String): String = when {
    mine <= 0L && theirs <= 0L -> "Nothing yet"
    theirs > mine -> "$peerName is newer · ${SyncPreview.relative(theirs)}"
    mine > theirs -> "This device is newer · ${SyncPreview.relative(mine)}"
    else -> "Both even · ${SyncPreview.relative(mine)}"
}

private fun summaryLine(preview: SyncPreview): String {
    if (!preview.accountsMatch) return "Profiles don't match"
    if (preview.peerIsNew) return "${preview.peerName} is empty · it receives everything"
    if (preview.localIsNew) return "This device is empty · it receives everything"

    val mine = maxOf(preview.localNewestHistory, preview.localNewestBookmark)
    val theirs = maxOf(preview.peerNewestHistory, preview.peerNewestBookmark)
    return when {
        mine <= 0L && theirs <= 0L -> "No watch data on either device"
        theirs > mine -> "${preview.peerName} has the newest data"
        mine > theirs -> "This device has the newest data"
        else -> "Both devices are equally fresh"
    }
}

@Composable
private fun StatusPill(text: String, color: Color, background: Color) {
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
private fun ResultCard(result: SyncResult) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (result.ok) CARD else DANGER_BG)
            .border(1.dp, if (result.ok) OK else DANGER, RoundedCornerShape(16.dp))
            .padding(18.dp),
    ) {
        Label(
            if (result.ok) "Sync finished" else "Sync stopped",
            18.sp,
            if (result.ok) OK else DANGER,
            FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))

        result.summary().lines().filter { it.isNotBlank() }.forEach { line ->
            Label(line, 15.sp, if (result.ok) TEXT else DANGER_TEXT)
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun Progress(fraction: Float, text: String) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CARD)
            .padding(16.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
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
            Spacer(Modifier.height(10.dp))
            Label(text, 14.sp, TEXT, FontWeight.Medium)
        }
    }
}

@Composable
private fun CheckRow(
    label: String,
    detail: String,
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
            .padding(vertical = 12.dp, horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(26.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(if (checked) ACCENT else Color.Transparent)
                .border(2.dp, if (checked) ACCENT else BORDER, RoundedCornerShape(7.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) Label("✓", 16.sp, ON_ACCENT, FontWeight.Bold)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.padding(end = 8.dp)) {
            Label(label, 17.sp, if (enabled) TEXT else MUTED, FontWeight.Medium)
            Label(detail, 13.sp, MUTED)
        }
    }
}

@Composable
private fun CodeField(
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
            .background(CARD)
            .border(if (focused) 3.dp else 1.dp, if (focused) FOCUS else BORDER, shape)
            .padding(18.dp),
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
                fontSize = 40.sp,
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
                        Label("0000", 40.sp, Color(0xFF44515C), FontWeight.Bold)
                    }
                    inner()
                }
            },
        )
    }
}

@Composable
private fun AddressField(
    value: String,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.dp)

    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(CARD)
            .border(if (focused) 3.dp else 1.dp, if (focused) FOCUS else BORDER, shape)
            .padding(horizontal = 18.dp, vertical = 16.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { focused = it.isFocused },
            textStyle = TextStyle(color = TEXT, fontSize = 18.sp),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            cursorBrush = SolidColor(ACCENT),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth()) {
                    if (value.isEmpty()) {
                        Label("192.168.1.50", 18.sp, Color(0xFF44515C))
                    }
                    inner()
                }
            },
        )
    }
}

@Composable
private fun ErrorCard(text: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(DANGER_BG)
            .border(1.dp, DANGER, RoundedCornerShape(12.dp))
            .padding(14.dp),
    ) {
        Label(text, 15.sp, DANGER_TEXT)
    }
}

@Composable
private fun ActionCard(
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
            .background(CARD)
            .border(1.dp, BORDER, shape)
            .focusRing(shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 18.dp),
    ) {
        if (badge != null) {
            StatusPill(badge, ACCENT, PILL)
            Spacer(Modifier.height(10.dp))
        }
        Label(title, 21.sp, TEXT, FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Label(subtitle, 14.sp, MUTED)
    }
}

@Composable
private fun BigButton(
    text: String,
    primary: Boolean = true,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    val bg = when {
        !enabled -> DISABLED_BG
        primary -> ACCENT
        else -> CARD
    }
    val fg = when {
        !enabled -> DISABLED_TEXT
        primary -> ON_ACCENT
        else -> TEXT
    }
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clip(shape)
            .background(bg)
            .then(if (primary && enabled) Modifier else Modifier.border(1.dp, BORDER, shape))
            .focusRing(shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 15.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(text, 17.sp, fg, FontWeight.SemiBold, TextAlign.Center)
    }
}

@Composable
private fun TextAction(text: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .heightIn(min = 44.dp)
            .clip(shape)
            .focusRing(shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Label(text, 15.sp, ACCENT, FontWeight.SemiBold)
    }
}

@Composable
private fun Label(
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
