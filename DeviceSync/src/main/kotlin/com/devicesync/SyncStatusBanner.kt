package com.devicesync

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.lang.ref.WeakReference

/**
 * Lightweight, non-focusable, non-blocking top status pill for background/startup sync.
 * Attaches to the window decor overlay with high elevation and falls back to Toast if unattached.
 */
internal object SyncStatusBanner {

    private val handler = Handler(Looper.getMainLooper())
    private var bannerRef: WeakReference<View>? = null
    private var toastRef: WeakReference<Toast>? = null
    private var hideRunnable: Runnable? = null

    fun show(
        activity: Activity?,
        text: String,
        inProgress: Boolean,
        isError: Boolean = false,
        autoHideMs: Long = 2_200L,
    ) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) return
        handler.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            // Don't float over DeviceSync's own full-screen overlay.
            if (DeviceSyncPlugin.currentActivity === activity) return@post

            val decor = activity.window?.decorView as? ViewGroup
            val host = (decor as? FrameLayout)
                ?: activity.findViewById<ViewGroup>(android.R.id.content)
            if (host == null || (decor != null && !decor.isAttachedToWindow)) {
                showFallbackToast(activity, text, autoHideMs)
                return@post
            }

            cancelPendingHide()
            removeCurrentBanner()
            toastRef?.get()?.cancel()
            toastRef = null

            fun dp(value: Float): Int = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                activity.resources.displayMetrics,
            ).toInt()

            val dotColor = when {
                isError -> 0xFFFFBF5E.toInt()
                inProgress -> 0xFF4DA3FF.toInt()
                else -> 0xFF4ED486.toInt()
            }

            val pillBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20f).toFloat()
                setColor(0xF2131A22.toInt())
                setStroke(dp(1f).coerceAtLeast(1), 0xFF243140.toInt())
            }

            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillBg
                setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
                elevation = dp(24f).toFloat()
                translationZ = dp(24f).toFloat()
                isFocusable = false
                isFocusableInTouchMode = false
                isClickable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }

            val dot = View(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(dotColor)
                }
                isFocusable = false
                isClickable = false
            }
            val dotSize = dp(8f)
            row.addView(
                dot,
                LinearLayout.LayoutParams(dotSize, dotSize).apply {
                    rightMargin = dp(8f)
                },
            )

            val label = TextView(activity).apply {
                this.text = text
                setTextColor(0xFFF0F6FC.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                isFocusable = false
                isClickable = false
            }
            row.addView(label)

            val topMargin = computeTopInset(decor, host) + dp(10f)
            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                this.topMargin = topMargin
                leftMargin = dp(16f)
                rightMargin = dp(16f)
            }

            val attached = runCatching {
                host.addView(row, lp)
                row.bringToFront()
            }.isSuccess
            if (!attached) {
                showFallbackToast(activity, text, autoHideMs)
                return@post
            }
            bannerRef = WeakReference(row)

            if (autoHideMs > 0L) {
                val task = Runnable { removeCurrentBanner() }
                hideRunnable = task
                handler.postDelayed(task, autoHideMs)
            }
        }
    }

    private fun showFallbackToast(activity: Activity, text: String, autoHideMs: Long) {
        runCatching {
            toastRef?.get()?.cancel()
            val dur = if (autoHideMs > 2_500L) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            val toast = Toast.makeText(activity.applicationContext, text, dur)
            toastRef = WeakReference(toast)
            toast.show()
        }
    }

    fun hide() {
        handler.post {
            cancelPendingHide()
            removeCurrentBanner()
            toastRef?.get()?.cancel()
            toastRef = null
        }
    }

    private fun cancelPendingHide() {
        hideRunnable?.let { handler.removeCallbacks(it) }
        hideRunnable = null
    }

    private fun removeCurrentBanner() {
        val existing = bannerRef?.get()
        bannerRef = null
        if (existing != null) {
            runCatching { (existing.parent as? ViewGroup)?.removeView(existing) }
        }
    }

    private fun computeTopInset(decor: View?, content: View): Int {
        val insets = decor?.rootWindowInsets ?: return 0
        val sysTop = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).top
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            maxOf(insets.systemWindowInsetTop, insets.displayCutout?.safeInsetTop ?: 0)
        } else {
            @Suppress("DEPRECATION")
            insets.systemWindowInsetTop
        }
        if (decor.width <= 0 || content.height <= 0) return sysTop
        val decorLoc = IntArray(2).also { decor.getLocationInWindow(it) }
        val contentLoc = IntArray(2).also { content.getLocationInWindow(it) }
        val offsetTop = (contentLoc[1] - decorLoc[1]).coerceAtLeast(0)
        return (sysTop - offsetTop).coerceAtLeast(0)
    }
}
