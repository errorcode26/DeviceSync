package com.devicesync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.PLUGINS_KEY
import com.lagradost.cloudstream3.plugins.PLUGINS_KEY_LOCAL
import com.lagradost.cloudstream3.ui.settings.extensions.REPOSITORIES_KEY
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.PREFERENCES_NAME
import com.lagradost.cloudstream3.utils.RESULT_RESUME_WATCHING
import com.lagradost.cloudstream3.utils.RESULT_WATCH_STATE
import com.lagradost.cloudstream3.utils.RESULT_WATCH_STATE_DATA
import com.lagradost.cloudstream3.utils.VIDEO_POS_DUR
import com.lagradost.cloudstream3.utils.VIDEO_WATCH_STATE
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Event-driven + foreground keep-fresh background sync for GitHub Cloud Sync:
 * - Priority startup sync (`600ms` after app opens) with non-intrusive status banner.
 * - Foreground keep-fresh ETag `304` poll every `90s` while app is in foreground (`0` primary quota when idle).
 * - Immediate profile-switch sync and per-profile dirty tracking.
 * - Coalesced upstream pushes (`8s` for actions, `25s`–`45s` max-hold during continuous playback,
 *   and `800ms` flush when leaving the app) so continuous playback never starves upstream updates.
 */
object AutoSync {

    private const val STARTUP_DELAY_MS = 600L
    private const val FOREGROUND_POLL_INTERVAL_MS = 20_000L
    private const val MIN_IDLE_RESUME_MS = 20_000L
    private const val NUDGE_DEBOUNCE_MS = 3_000L
    private const val ACTION_DEBOUNCE_MS = 8_000L
    private const val PROGRESS_DEBOUNCE_MS = 25_000L
    private const val MAX_DIRTY_HOLD_MS = 45_000L
    private const val STOP_FLUSH_DELAY_MS = 800L

    private val BACKOFF_MS = longArrayOf(60_000L, 300_000L, 900_000L)

    private val handler = Handler(Looper.getMainLooper())
    private val inFlight = AtomicBoolean(false)
    private val consecutiveFailures = AtomicInteger(0)
    private val stateLock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var started = false

    @Volatile
    private var resumedActivities = 0

    @Volatile
    private var suppressDepth = 0

    @Volatile
    private var suppressUntilMs = 0L

    private var lastAttemptByProfile = mutableMapOf<Int, Long>()
    private var dirtyProfiles = mutableSetOf<Int>()
    private var firstDirtyAtMs = 0L
    private var pendingDueAtMs = Long.MAX_VALUE
    private var pendingShowBanner = false
    private var lastProfileIndex = -1
    private var lastNudgeAcceptedAtMs = 0L

    private var lifecycleCallbacks: Application.ActivityLifecycleCallbacks? = null
    private var pendingRunnable: Runnable? = null
    private var foregroundPollRunnable: Runnable? = null
    private var prefListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var watchedPrefs: SharedPreferences? = null

    private val bookmarkListener: (Boolean) -> Unit = { _ ->
        if (!isSuppressed()) {
            onLocalMutation(isDiscreteAction = true)
        }
    }

    private val accountListener: (Boolean) -> Unit = { _ ->
        if (!isSuppressed()) {
            val active = activeProfileIndex()
            synchronized(stateLock) {
                if (lastProfileIndex >= 0 && lastProfileIndex != active && firstDirtyAtMs > 0L) {
                    dirtyProfiles += lastProfileIndex
                }
                lastProfileIndex = active
            }
            scheduleSync(delayMs = STARTUP_DELAY_MS, showBanner = true, forceImmediateWindow = true)
        }
    }

    private val pluginListener: (Boolean) -> Unit = { _ ->
        val ctx = appContext
        if (!isSuppressed() && ctx != null && GitHubSync.isAutoSyncPluginsEnabled(ctx)) {
            onLocalMutation(isDiscreteAction = true)
        }
    }

    fun start(context: Context) {
        if (started) return
        val appCtx = context.applicationContext
        appContext = appCtx
        started = true
        runCatching { GitHubSync.deviceName(appCtx) }
        lastProfileIndex = activeProfileIndex()

        val app = appCtx as? Application
        if (app != null) {
            val cb = object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    val wasBackground = resumedActivities == 0
                    resumedActivities++
                    val profile = activeProfileIndex()
                    val now = System.currentTimeMillis()
                    val lastForProfile = synchronized(stateLock) { lastAttemptByProfile[profile] ?: 0L }
                    val cooldown = maxOf(MIN_IDLE_RESUME_MS, currentBackoffMs())
                    if (wasBackground && now - lastForProfile >= cooldown) {
                        scheduleSync(
                            delayMs = STARTUP_DELAY_MS,
                            showBanner = lastForProfile == 0L,
                            forceImmediateWindow = false,
                        )
                    }
                    ensureForegroundPollRunning()
                    startCloudNudge(appCtx)
                }

                override fun onActivityPaused(activity: Activity) {
                    resumedActivities = (resumedActivities - 1).coerceAtLeast(0)
                    if (resumedActivities == 0) {
                        stopForegroundPoll()
                        CloudNudge.stopListening()
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    val profile = activeProfileIndex()
                    val hasDirty = synchronized(stateLock) { profile in dirtyProfiles }
                    if (!activity.isChangingConfigurations && resumedActivities == 0 && hasDirty) {
                        scheduleSync(
                            delayMs = STOP_FLUSH_DELAY_MS,
                            showBanner = false,
                            forceImmediateWindow = true,
                        )
                    }
                }

                override fun onActivityCreated(a: Activity, b: Bundle?) {}
                override fun onActivityStarted(a: Activity) {}
                override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(a: Activity) {}
            }
            lifecycleCallbacks = cb
            app.registerActivityLifecycleCallbacks(cb)
        }

        val prefs = appCtx.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { sharedPrefs, key ->
            if (key == null || isSuppressed()) return@OnSharedPreferenceChangeListener
            val keyRemoved = !sharedPrefs.contains(key)
            when {
                key.contains("/$VIDEO_WATCH_STATE/") ||
                    key.contains("/$RESULT_WATCH_STATE/") ||
                    key.contains("/$RESULT_WATCH_STATE_DATA/") -> {
                    onLocalMutation(isDiscreteAction = true)
                }
                key.contains("/$RESULT_RESUME_WATCHING/") -> {
                    // Removing a show from Continue Watching deletes the key; push that right away
                    // like other discrete edits, while regular playback ticks still batch slowly.
                    onLocalMutation(isDiscreteAction = keyRemoved)
                }
                key.contains("/$VIDEO_POS_DUR/") -> {
                    onLocalMutation(isDiscreteAction = false)
                }
                (key == PLUGINS_KEY || key == PLUGINS_KEY_LOCAL || key == REPOSITORIES_KEY) &&
                    GitHubSync.isAutoSyncPluginsEnabled(appCtx) -> {
                    onLocalMutation(isDiscreteAction = true)
                }
            }
        }
        watchedPrefs = prefs
        prefListener = listener
        prefs.registerOnSharedPreferenceChangeListener(listener)

        runCatching { MainActivity.bookmarksUpdatedEvent += bookmarkListener }
        runCatching { MainActivity.reloadAccountEvent += accountListener }
        runCatching { MainActivity.afterPluginsLoadedEvent += pluginListener }
        scheduleSync(delayMs = STARTUP_DELAY_MS, showBanner = true, forceImmediateWindow = true)
    }

    fun stop() {
        started = false
        resumedActivities = 0
        SyncStatusBanner.hide()
        stopForegroundPoll()
        CloudNudge.stopListening()
        pendingRunnable?.let { handler.removeCallbacks(it) }
        pendingRunnable = null

        val app = appContext as? Application
        val cb = lifecycleCallbacks
        if (app != null && cb != null) {
            app.unregisterActivityLifecycleCallbacks(cb)
        }
        lifecycleCallbacks = null
        prefListener?.let { watchedPrefs?.unregisterOnSharedPreferenceChangeListener(it) }
        prefListener = null
        watchedPrefs = null
        runCatching { MainActivity.bookmarksUpdatedEvent -= bookmarkListener }
        runCatching { MainActivity.reloadAccountEvent -= accountListener }
        runCatching { MainActivity.afterPluginsLoadedEvent -= pluginListener }
    }

    /** Prevents SyncData.apply / refreshApp from re-triggering AutoSync in a feedback loop. */
    inline fun <T> suppressChanges(block: () -> T): T {
        beginSuppress()
        return try {
            block()
        } finally {
            endSuppress()
        }
    }

    @PublishedApi
    internal fun beginSuppress() {
        synchronized(this) { suppressDepth++ }
    }

    @PublishedApi
    internal fun endSuppress() {
        synchronized(this) {
            suppressDepth = (suppressDepth - 1).coerceAtLeast(0)
            suppressUntilMs = System.currentTimeMillis() + 1_500L
        }
    }

    fun recordSuccess() {
        consecutiveFailures.set(0)
    }

    private fun isSuppressed(): Boolean =
        suppressDepth > 0 || System.currentTimeMillis() < suppressUntilMs

    private fun activeProfileIndex(): Int =
        runCatching { DataStoreHelper.selectedKeyIndex }.getOrDefault(0).coerceAtLeast(0)

    private fun currentBackoffMs(): Long {
        val fails = consecutiveFailures.get()
        if (fails <= 0) return 0L
        return BACKOFF_MS[(fails - 1).coerceIn(0, BACKOFF_MS.lastIndex)]
    }

    private fun onLocalMutation(isDiscreteAction: Boolean) {
        val now = System.currentTimeMillis()
        val profile = activeProfileIndex()
        val delay = synchronized(stateLock) {
            dirtyProfiles += profile
            if (firstDirtyAtMs == 0L) firstDirtyAtMs = now
            val holdRemaining = (firstDirtyAtMs + MAX_DIRTY_HOLD_MS - now).coerceAtLeast(0L)
            val baseDelay = if (isDiscreteAction) ACTION_DEBOUNCE_MS else PROGRESS_DEBOUNCE_MS
            minOf(baseDelay, holdRemaining)
        }
        scheduleSync(delayMs = delay, showBanner = false, forceImmediateWindow = false)
    }

    private fun scheduleSync(
        delayMs: Long,
        showBanner: Boolean,
        forceImmediateWindow: Boolean,
    ) {
        if (!started) return
        val ctx = appContext ?: return
        if (!GitHubSync.isAutoSyncEnabled(ctx)) return

        val now = System.currentTimeMillis()
        val rateWait = (GitHubSync.rateLimitedUntilMs(ctx) - now).coerceAtLeast(0L)
        val effectiveDelay = maxOf(delayMs, rateWait)
        val desiredDueAt = now + effectiveDelay

        synchronized(stateLock) {
            if (showBanner) pendingShowBanner = true
            // Keep earlier deadline if already queued sooner (prevents continuous playback from starving pushes).
            if (!forceImmediateWindow && pendingRunnable != null && pendingDueAtMs <= desiredDueAt) {
                return
            }
            pendingDueAtMs = desiredDueAt
        }

        pendingRunnable?.let { handler.removeCallbacks(it) }
        val task = Runnable { runInBackground(ctx) }
        pendingRunnable = task
        handler.postDelayed(task, effectiveDelay)
    }

    private fun ensureForegroundPollRunning() {
        if (!started || foregroundPollRunnable != null) return
        val ticker = object : Runnable {
            override fun run() {
                foregroundPollRunnable = null
                if (!started || resumedActivities <= 0) return
                val ctx = appContext ?: return
                if (GitHubSync.isAutoSyncEnabled(ctx)) {
                    startCloudNudge(ctx)
                    val profile = activeProfileIndex()
                    val now = System.currentTimeMillis()
                    val lastForProfile = synchronized(stateLock) { lastAttemptByProfile[profile] ?: 0L }
                    val minGap = maxOf(FOREGROUND_POLL_INTERVAL_MS, currentBackoffMs())
                    if (now - lastForProfile >= minGap && !inFlight.get()) {
                        scheduleSync(delayMs = 0L, showBanner = false, forceImmediateWindow = true)
                    }
                }
                ensureForegroundPollRunning()
            }
        }
        foregroundPollRunnable = ticker
        handler.postDelayed(ticker, FOREGROUND_POLL_INTERVAL_MS)
    }

    private fun stopForegroundPoll() {
        foregroundPollRunnable?.let { handler.removeCallbacks(it) }
        foregroundPollRunnable = null
    }

    private fun startCloudNudge(context: Context) {
        if (!started || !GitHubSync.isAutoSyncEnabled(context)) return
        CloudNudge.startListening(
            expectedTagProvider = { CloudNudge.accountTag(GitHubSync.currentUsername(context)) },
            selfDeviceIdProvider = { GitHubSync.deviceId(context) },
        ) { nudgeProfile ->
            onCloudNudge(nudgeProfile)
        }
    }

    private fun onCloudNudge(nudgeProfile: Int) {
        if (!started || resumedActivities <= 0) return
        if (nudgeProfile != activeProfileIndex()) return
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            if (now - lastNudgeAcceptedAtMs < NUDGE_DEBOUNCE_MS) return
            lastNudgeAcceptedAtMs = now
        }
        scheduleSync(delayMs = 250L, showBanner = true, forceImmediateWindow = true)
    }

    private fun runInBackground(context: Context) {
        pendingRunnable = null
        val (showBanner, profile) = synchronized(stateLock) {
            val banner = pendingShowBanner
            pendingShowBanner = false
            pendingDueAtMs = Long.MAX_VALUE
            banner to activeProfileIndex()
        }
        if (!started || !GitHubSync.isAutoSyncEnabled(context)) return

        val now = System.currentTimeMillis()
        if (now < GitHubSync.rateLimitedUntilMs(context)) {
            scheduleSync(delayMs = ACTION_DEBOUNCE_MS, showBanner = showBanner, forceImmediateWindow = false)
            return
        }
        val backoff = currentBackoffMs()
        val lastAttempt = synchronized(stateLock) { lastAttemptByProfile[profile] ?: 0L }
        if (backoff > 0L && now - lastAttempt < backoff) return
        if (!inFlight.compareAndSet(false, true)) return

        synchronized(stateLock) {
            dirtyProfiles.remove(profile)
            firstDirtyAtMs = 0L
            lastAttemptByProfile[profile] = now
        }

        val activeUi = {
            (CommonActivity.activity ?: DeviceSyncPlugin.currentActivity)
                ?.takeIf { !it.isDestroyed && !it.isFinishing }
        }
        if (showBanner) {
            SyncStatusBanner.show(activeUi(), "Syncing cloud...", inProgress = true)
        }

        Thread {
            var shouldRescheduleDirty = false
            try {
                val activity = activeUi()
                val syncPlugins = GitHubSync.isAutoSyncPluginsEnabled(context)
                val res = GitHubSync.syncNow(
                    context = context,
                    activity = activity,
                    scope = SyncScope(plugins = syncPlugins, history = true, bookmarks = true),
                    isBackground = true,
                )
                if (res.ok) {
                    consecutiveFailures.set(0)
                    if (showBanner) {
                        val ms = if (res.localChangeCount > 0) 2_200L else 1_200L
                        SyncStatusBanner.show(activeUi(), res.shortBannerText(), inProgress = false, autoHideMs = ms)
                    } else if (res.localChangeCount > 0) {
                        // Upstream brought new updates while sitting on Home/Library: give brief subtle notice.
                        SyncStatusBanner.show(activeUi(), res.shortBannerText(), inProgress = false, autoHideMs = 2_000L)
                    }
                } else {
                    consecutiveFailures.incrementAndGet()
                    if (showBanner) {
                        SyncStatusBanner.show(
                            activeUi(),
                            res.shortBannerText(),
                            inProgress = false,
                            isError = true,
                            autoHideMs = 2_800L,
                        )
                    }
                }
            } catch (_: Throwable) {
                consecutiveFailures.incrementAndGet()
                if (showBanner) SyncStatusBanner.hide()
            } finally {
                synchronized(stateLock) {
                    shouldRescheduleDirty = activeProfileIndex() in dirtyProfiles
                }
                inFlight.set(false)
                if (shouldRescheduleDirty && started) {
                    scheduleSync(delayMs = ACTION_DEBOUNCE_MS, showBanner = false, forceImmediateWindow = true)
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }
}
