package com.devicesync

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp

/**
 * Full-screen Compose overlay with a docked bottom bar (Cloud, Wi-Fi, Guide)
 * designed for both mobile touch and Android TV D-pad navigation.
 */
class ComposeSyncScreen(private val activity: Activity) {

    private var root: View? = null
    private var controller: SyncUiController? = null
    private var backCallback: OnBackPressedCallback? = null
    private var decorViewRef: View? = null
    private var globalLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    fun show() {
        SyncStatusBanner.hide()
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
            ?: throw IllegalStateException("No content view to attach to")
        val decor = activity.window?.decorView

        val container = FrameLayout(activity).apply {
            setBackgroundColor(BG_INT)
            isClickable = true
            isFocusable = true
        }

        fun applySafeInsets(dispatchedInsets: WindowInsets?) {
            val local = extractSystemInsets(dispatchedInsets)
            val rootRaw = decor?.rootWindowInsets?.let(::extractSystemInsets)
            val neededFromRoot = computeRemainingRootInsets(
                rootInsets = rootRaw,
                decor = decor,
                container = container,
                fallbackParent = content,
            )

            val left = maxOf(local[0], neededFromRoot[0])
            val top = maxOf(local[1], neededFromRoot[1])
            val right = maxOf(local[2], neededFromRoot[2])
            val bottom = maxOf(local[3], neededFromRoot[3])

            if (container.paddingLeft != left ||
                container.paddingTop != top ||
                container.paddingRight != right ||
                container.paddingBottom != bottom
            ) {
                container.setPadding(left, top, right, bottom)
            }
        }

        container.setOnApplyWindowInsetsListener { _, insets ->
            applySafeInsets(insets)
            insets
        }
        container.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.requestApplyInsets()
                applySafeInsets(null)
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })

        val view = ComposeView(activity)
        view.setBackgroundColor(BG_INT)
        container.addView(view, ViewGroup.LayoutParams(-1, -1))
        content.addView(container, ViewGroup.LayoutParams(-1, -1))
        container.bringToFront()
        root = container

        // Compute safe area immediately and re-sync whenever system bars, rotation, or keyboard change.
        applySafeInsets(null)
        container.post {
            container.requestApplyInsets()
            applySafeInsets(null)
        }
        if (decor != null) {
            val listener = ViewTreeObserver.OnGlobalLayoutListener { applySafeInsets(null) }
            decor.viewTreeObserver.addOnGlobalLayoutListener(listener)
            decorViewRef = decor
            globalLayoutListener = listener
        }

        try {
            val created = SyncUiController(activity) { close() }
            controller = created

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
        val listener = globalLayoutListener
        val decor = decorViewRef
        if (listener != null && decor != null) {
            runCatching {
                if (decor.viewTreeObserver.isAlive) {
                    decor.viewTreeObserver.removeOnGlobalLayoutListener(listener)
                }
            }
        }
        globalLayoutListener = null
        decorViewRef = null
        root?.setOnApplyWindowInsetsListener(null)
        controller?.stop()
        controller = null
        root?.let { view -> (view.parent as? ViewGroup)?.removeView(view) }
        root = null
        if (DeviceSyncPlugin.currentActivity === activity) {
            DeviceSyncPlugin.currentActivity = null
        }
    }

    private fun extractSystemInsets(insets: WindowInsets?): IntArray {
        if (insets == null) return intArrayOf(0, 0, 0, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars()
                    or WindowInsets.Type.displayCutout()
                    or WindowInsets.Type.ime()
            )
            return intArrayOf(bars.left, bars.top, bars.right, bars.bottom)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            val cutout = insets.displayCutout
            @Suppress("DEPRECATION")
            return intArrayOf(
                maxOf(insets.systemWindowInsetLeft, cutout?.safeInsetLeft ?: 0),
                maxOf(insets.systemWindowInsetTop, cutout?.safeInsetTop ?: 0),
                maxOf(insets.systemWindowInsetRight, cutout?.safeInsetRight ?: 0),
                maxOf(insets.systemWindowInsetBottom, cutout?.safeInsetBottom ?: 0),
            )
        }
        @Suppress("DEPRECATION")
        return intArrayOf(
            insets.systemWindowInsetLeft,
            insets.systemWindowInsetTop,
            insets.systemWindowInsetRight,
            insets.systemWindowInsetBottom,
        )
    }

    private fun computeRemainingRootInsets(
        rootInsets: IntArray?,
        decor: View?,
        container: View,
        fallbackParent: View,
    ): IntArray {
        if (rootInsets == null || decor == null || decor.width <= 0 || decor.height <= 0) {
            return intArrayOf(0, 0, 0, 0)
        }
        val target = when {
            container.width > 0 && container.height > 0 -> container
            fallbackParent.width > 0 && fallbackParent.height > 0 -> fallbackParent
            else -> return rootInsets
        }
        val decorLoc = IntArray(2).also { decor.getLocationInWindow(it) }
        val targetLoc = IntArray(2).also { target.getLocationInWindow(it) }
        val offsetLeft = (targetLoc[0] - decorLoc[0]).coerceAtLeast(0)
        val offsetTop = (targetLoc[1] - decorLoc[1]).coerceAtLeast(0)
        val offsetRight = ((decorLoc[0] + decor.width) - (targetLoc[0] + target.width)).coerceAtLeast(0)
        val offsetBottom = ((decorLoc[1] + decor.height) - (targetLoc[1] + target.height)).coerceAtLeast(0)

        return intArrayOf(
            (rootInsets[0] - offsetLeft).coerceAtLeast(0),
            (rootInsets[1] - offsetTop).coerceAtLeast(0),
            (rootInsets[2] - offsetRight).coerceAtLeast(0),
            (rootInsets[3] - offsetBottom).coerceAtLeast(0),
        )
    }
}

@Composable
private fun DeviceSyncScreen(controller: SyncUiController) {
    val state = controller.state.value

    val title = when (state.tab) {
        MainTab.CLOUD -> "Cloud Sync"
        MainTab.WIFI -> when (state.wifiStep) {
            WifiStep.HOME -> "Local Wi-Fi"
            WifiStep.HOSTING -> "Host Device"
            WifiStep.JOINING -> "Join Device"
            WifiStep.CONNECTED -> "Wi-Fi Sync"
        }
        MainTab.GUIDE -> "Guide"
    }

    val backLabel = when {
        state.anySyncing -> null
        state.tab == MainTab.CLOUD && state.deviceFlow != null -> "Back"
        state.tab == MainTab.WIFI && state.wifiStep != WifiStep.HOME -> "Back"
        else -> "Close"
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(BG),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .padding(bottom = 76.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 620.dp).fillMaxWidth()) {
                TopBar(
                    title = title,
                    backLabel = backLabel,
                    onBack = controller::back,
                )
                Spacer(Modifier.height(12.dp))

                when (state.tab) {
                    MainTab.CLOUD -> CloudTabContent(state, controller)
                    MainTab.WIFI -> WifiTabContent(state, controller)
                    MainTab.GUIDE -> GuideTabContent(state, controller)
                }
            }
        }

        DockedBottomNav(
            selectedTab = state.tab,
            enabled = !state.anySyncing,
            onSelect = controller::selectTab,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}
