package com.devicesync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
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
 * Event-driven + adaptive foreground keep-fresh background sync for GitHub Cloud Sync:
 * - Startup / profile-switch pull with quiet non-spammy top status pill (shown only when data moves or errors).
 * - Adaptive foreground ETag `304` poll (`12s -> 20s -> 40s -> 60s`, paused during active playback).
 * - Playback scrobbling on pause/stop (`10s` tick-silence / `800ms` exit flush) + `5m` safety checkpoint
 *   instead of pushing mid-movie every 25 seconds.
 * - Same-LAN instant wakeup via UDP nudge (`CloudNudge`, `3s` dedupe).
 */
object AutoSync {

    private const val STARTUP_DELAY_MS = 600L
    private val FOREGROUND_POLL_STEPS_MS = longArrayOf(12_000L, 20_000L, 40_000L, 60_000L)
    private const val MIN_IDLE_RESUME_MS = 8_000L
    private const val NUDGE_DEBOUNCE_MS = 3_000L
    private const val ACTION_DEBOUNCE_MS = 5_000L
    private const val MAX_DISCRETE_BATCH_WAIT_MS = 12_000L
    private const val PLAYBACK_PAUSE_FLUSH_MS = 10_000L
    private const val LONG_PLAY_CHECKPOINT_MS = 300_000L
    private const val PLAYBACK_QUIET_WINDOW_MS = 15_000L
    private const val STOP_FLUSH_DELAY_MS = 800L
    private const val MIN_BACKGROUND_SYNC_GAP_MS = 3_000L

    private val BACKOFF_MS = GitHubTrafficGovernor.BACKOFF_STEPS_MS

    private val handler = Handler(Looper.getMainLooper())
    private val inFlight = AtomicBoolean(false)
    private val consecutiveFailures = AtomicInteger(0)
    private val stateLock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var started = false

    private val activeActivities = mutableListOf<Activity>()

    @Volatile
    private var suppressDepth = 0

    @Volatile
    private var suppressUntilMs = 0L

    @Volatile
    private var lastPlaybackTickAtMs = 0L

    @Volatile
    private var pendingPlaybackCatchUp = false

    private var lastAttemptByProfile = mutableMapOf<Int, Long>()
    private var dirtyProfiles = mutableSetOf<Int>()
    private var discreteDirtySinceMs = 0L
    private var playbackDirtySinceMs = 0L
    private var idlePollTier = 0
    private var pendingDueAtMs = Long.MAX_VALUE
    private var pendingShowBanner = false
    private var lastProfileIndex = -1
    private var lastNudgeAcceptedAtMs = 0L
    private var lastBackgroundRunMonoMs = 0L

    private var lifecycleCallbacks: Application.ActivityLifecycleCallbacks? = null
    private var pendingRunnable: Runnable? = null
    private var foregroundPollRunnable: Runnable? = null
    private var prefListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var watchedPrefs: SharedPreferences? = null

    @Volatile
    private var cachedPlayerHolderId: Int? = null

    @Volatile
    private var cachedPlayerViewId: Int? = null

    @Volatile
    private var cachedPlayerBgId: Int? = null

    @Volatile
    private var cachedPlayerLoadingId: Int? = null

    private val bookmarkListener: (Boolean) -> Unit = { _ ->
        if (!isSuppressed()) {
            onLocalMutation(isDiscreteAction = true)
        }
    }

    private val accountListener: (Boolean) -> Unit = { _ ->
        if (!isSuppressed()) {
            val active = activeProfileIndex()
            synchronized(stateLock) {
                if (lastProfileIndex >= 0 && lastProfileIndex != active &&
                    (discreteDirtySinceMs > 0L || playbackDirtySinceMs > 0L)
                ) {
                    dirtyProfiles += lastProfileIndex
                }
                lastProfileIndex = active
                idlePollTier = 0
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

    fun currentResumedActivity(): Activity? = synchronized(stateLock) {
        activeActivities.lastOrNull { !it.isFinishing && !it.isDestroyed }
    }

    private fun trackResumedActivity(activity: Activity): Boolean {
        val wasEmpty = activeActivities.isEmpty()
        activeActivities.removeAll { it === activity || it.isDestroyed || it.isFinishing }
        activeActivities.add(activity)
        return wasEmpty
    }

    fun start(context: Context) {
        if (started) return
        val appCtx = context.applicationContext
        appContext = appCtx
        started = true
        GitHubSync.deviceName(appCtx)
        val ghPrefs = GitHubAuth.prefs(appCtx)
        SyncClock.restoreFromPrefs(ghPrefs)
        consecutiveFailures.set(GitHubTrafficGovernor.failureCount(ghPrefs))
        lastProfileIndex = activeProfileIndex()

        // Plugin loads after MainActivity.onResume() has already fired at cold start; seed it so
        // foreground keep-fresh polling and CloudNudge work immediately without minimizing first.
        val currentUi = (CommonActivity.activity ?: DeviceSyncPlugin.currentActivity)
            ?.takeIf { !it.isFinishing && !it.isDestroyed }
        val app = appCtx as? Application
        if (app != null) {
            val cb = object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) {
                    val wasBackground: Boolean
                    val returningFromPlayback: Boolean
                    val profile = activeProfileIndex()
                    val playbackNowOpen = isPlaybackUiOpen(activity)
                    synchronized(stateLock) {
                        wasBackground = trackResumedActivity(activity)
                        returningFromPlayback = !playbackNowOpen && pendingPlaybackCatchUp
                        if (wasBackground || returningFromPlayback) {
                            idlePollTier = 0
                        }
                        if (returningFromPlayback) {
                            pendingPlaybackCatchUp = false
                        }
                    }
                    val monoNow = SyncClock.monotonicMs()
                    val lastForProfile = synchronized(stateLock) { lastAttemptByProfile[profile] }
                    val cooldown = maxOf(MIN_IDLE_RESUME_MS, currentBackoffMs())
                    if ((wasBackground || returningFromPlayback) &&
                        !playbackNowOpen &&
                        (lastForProfile == null || monoNow - lastForProfile >= cooldown)
                    ) {
                        scheduleSync(
                            delayMs = STARTUP_DELAY_MS,
                            showBanner = false,
                            forceImmediateWindow = false,
                        )
                    }
                    ensureForegroundPollRunning()
                    startCloudNudge(appCtx)
                }

                override fun onActivityPaused(activity: Activity) {
                    val empty = synchronized(stateLock) {
                        activeActivities.removeAll { it === activity || it.isDestroyed }
                        activeActivities.isEmpty()
                    }
                    if (empty) {
                        stopForegroundPoll()
                        CloudNudge.stopListening()
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    val profile = activeProfileIndex()
                    val (empty, hasDirty) = synchronized(stateLock) {
                        activeActivities.removeAll { it === activity || it.isDestroyed }
                        activeActivities.isEmpty() to (profile in dirtyProfiles)
                    }
                    if (!activity.isChangingConfigurations && empty && hasDirty) {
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
                override fun onActivityDestroyed(a: Activity) {
                    synchronized(stateLock) { activeActivities.removeAll { it === a || it.isDestroyed } }
                }
            }
            lifecycleCallbacks = cb
            app.registerActivityLifecycleCallbacks(cb)
        }

        if (currentUi != null) {
            synchronized(stateLock) { trackResumedActivity(currentUi) }
            ensureForegroundPollRunning()
            startCloudNudge(appCtx)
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
                GitHubSync.isAutoSyncPluginsEnabled(appCtx) &&
                    PluginSettingsStore.isSyncableDataStoreKey(key, activeProfileIndex()) -> {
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
        scheduleSync(delayMs = STARTUP_DELAY_MS, showBanner = false, forceImmediateWindow = true)
    }

    fun stop() {
        started = false
        synchronized(stateLock) {
            activeActivities.clear()
            idlePollTier = 0
            discreteDirtySinceMs = 0L
            playbackDirtySinceMs = 0L
        }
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
            // Keep brief post-apply window so rapid user taps after refresh still register.
            suppressUntilMs = SyncClock.monotonicMs() + 250L
        }
    }

    fun recordSuccess() {
        consecutiveFailures.set(0)
        appContext?.let { GitHubTrafficGovernor.recordBackgroundSuccess(GitHubAuth.prefs(it)) }
    }

    private fun isSuppressed(): Boolean =
        suppressDepth > 0 || SyncClock.monotonicMs() < suppressUntilMs

    fun isPlaybackUiOpen(activity: Activity? = currentResumedActivity()): Boolean {
        val recentTick = lastPlaybackTickAtMs > 0L &&
            (SyncClock.monotonicMs() - lastPlaybackTickAtMs) < PLAYBACK_QUIET_WINDOW_MS
        if (recentTick) return true
        val inPip = runCatching { CommonActivity.isInPIPMode || CommonActivity.isPipDesired }.getOrDefault(false)
        if (inPip) return true
        if (activity == null || activity.isFinishing || activity.isDestroyed) return false
        if (activity.javaClass.simpleName.contains("Player", ignoreCase = true)) return true

        val res = activity.resources
        val pkg = activity.packageName
        val holderId = cachedPlayerHolderId ?: res.getIdentifier("player_holder", "id", pkg).also {
            cachedPlayerHolderId = it
        }
        if (holderId != 0 && runCatching { activity.findViewById<View>(holderId)?.isShown == true }.getOrDefault(false)) {
            return true
        }
        val playerViewId = cachedPlayerViewId ?: res.getIdentifier("player_view", "id", pkg).also {
            cachedPlayerViewId = it
        }
        if (playerViewId != 0 && runCatching { activity.findViewById<View>(playerViewId)?.isShown == true }.getOrDefault(false)) {
            return true
        }
        val playerBgId = cachedPlayerBgId ?: res.getIdentifier("player_background", "id", pkg).also {
            cachedPlayerBgId = it
        }
        if (playerBgId != 0 && runCatching { activity.findViewById<View>(playerBgId)?.isShown == true }.getOrDefault(false)) {
            return true
        }
        val playerLoadingId = cachedPlayerLoadingId ?: res.getIdentifier("player_loading_overlay", "id", pkg).also {
            cachedPlayerLoadingId = it
        }
        if (playerLoadingId != 0 && runCatching { activity.findViewById<View>(playerLoadingId)?.isShown == true }.getOrDefault(false)) {
            return true
        }

        val decor = activity.window?.decorView ?: return false
        val statusBarHidden = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { decor.rootWindowInsets?.isVisible(WindowInsets.Type.statusBars()) == false }.getOrDefault(false)
        } else {
            @Suppress("DEPRECATION")
            (decor.systemUiVisibility and View.SYSTEM_UI_FLAG_FULLSCREEN) != 0
        }
        return statusBarHidden
    }

    private fun activeProfileIndex(): Int =
        DataStoreHelper.selectedKeyIndex.coerceAtLeast(0)

    private fun currentBackoffMs(): Long {
        val prefsFails = appContext?.let { GitHubTrafficGovernor.failureCount(GitHubAuth.prefs(it)) } ?: 0
        val fails = maxOf(consecutiveFailures.get(), prefsFails)
        if (fails <= 0) return 0L
        return BACKOFF_MS[(fails - 1).coerceIn(0, BACKOFF_MS.lastIndex)]
    }

    private fun cooldownWaitMs(context: Context): Long {
        val now = SyncClock.nowUtcMs()
        val rateWait = (GitHubSync.rateLimitedUntilMs(context) - now).coerceAtLeast(0L)
        val backoffWait = GitHubTrafficGovernor.backgroundBackoffRemainingMs(GitHubAuth.prefs(context), now)
        return maxOf(rateWait, backoffWait)
    }

    private fun onLocalMutation(isDiscreteAction: Boolean) {
        val now = SyncClock.monotonicMs()
        val profile = activeProfileIndex()
        if (isDiscreteAction) {
            val desiredDelay = synchronized(stateLock) {
                dirtyProfiles += profile
                idlePollTier = 0
                if (discreteDirtySinceMs == 0L) discreteDirtySinceMs = now
                val targetAt = minOf(now + ACTION_DEBOUNCE_MS, discreteDirtySinceMs + MAX_DISCRETE_BATCH_WAIT_MS)
                (targetAt - now).coerceAtLeast(1_200L)
            }
            scheduleSync(
                delayMs = desiredDelay,
                showBanner = false,
                forceImmediateWindow = false,
                slideDeadline = true,
            )
            return
        }

        // Scrobble mode: while player ticks continuously arrive every few seconds, push the 10s
        // pause/stop detector forward up to a 5-min safety checkpoint instead of pushing mid-scene.
        SyncStatusBanner.hide()
        val (skipSchedule, delay) = synchronized(stateLock) {
            lastPlaybackTickAtMs = now
            pendingPlaybackCatchUp = true
            dirtyProfiles += profile
            idlePollTier = 0
            if (playbackDirtySinceMs == 0L) playbackDirtySinceMs = now
            if (discreteDirtySinceMs > 0L && pendingRunnable != null) {
                true to 0L
            } else {
                val pauseDueAt = now + PLAYBACK_PAUSE_FLUSH_MS
                val checkpointDueAt = playbackDirtySinceMs + LONG_PLAY_CHECKPOINT_MS
                val desiredDelay = (minOf(pauseDueAt, checkpointDueAt) - now).coerceAtLeast(0L)
                false to desiredDelay
            }
        }
        if (!skipSchedule) {
            scheduleSync(
                delayMs = delay,
                showBanner = false,
                forceImmediateWindow = false,
                slidePlaybackDeadline = true,
            )
        }
    }

    private fun scheduleSync(
        delayMs: Long,
        showBanner: Boolean,
        forceImmediateWindow: Boolean,
        slidePlaybackDeadline: Boolean = false,
        slideDeadline: Boolean = false,
    ) {
        if (!started) return
        val ctx = appContext ?: return
        if (!GitHubSync.isAutoSyncEnabled(ctx)) return

        val monoNow = SyncClock.monotonicMs()
        val rawCooldown = cooldownWaitMs(ctx)
        val cooldownWithJitter = if (rawCooldown > 0L) rawCooldown + GitHubTrafficGovernor.jitterMs(500L, 2_500L) else 0L
        val effectiveDelay = maxOf(delayMs, cooldownWithJitter)
        val desiredDueAt = monoNow + effectiveDelay

        synchronized(stateLock) {
            if (showBanner) pendingShowBanner = true
            if (pendingRunnable != null && !forceImmediateWindow) {
                if (slidePlaybackDeadline) {
                    if (pendingDueAtMs <= monoNow + 1_500L || discreteDirtySinceMs > 0L) return
                } else if (slideDeadline) {
                    // Wait cleanly inside MAX_DISCRETE_BATCH_WAIT_MS instead of shortening or double-posting.
                } else if (pendingDueAtMs <= desiredDueAt) {
                    return
                }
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
        val baseStep = synchronized(stateLock) {
            FOREGROUND_POLL_STEPS_MS[idlePollTier.coerceIn(0, FOREGROUND_POLL_STEPS_MS.lastIndex)]
        }
        val cooldownWait = appContext?.let { cooldownWaitMs(it) } ?: 0L
        val rawDelay = maxOf(baseStep, cooldownWait, currentBackoffMs())
        val stepDelay = rawDelay + if (cooldownWait > 0L) {
            GitHubTrafficGovernor.jitterMs(500L, 2_500L)
        } else {
            GitHubTrafficGovernor.jitterMs(0L, 2_500L)
        }
        val ticker = object : Runnable {
            override fun run() {
                foregroundPollRunnable = null
                val hasActiveUi = synchronized(stateLock) { activeActivities.isNotEmpty() }
                if (!started || !hasActiveUi) return
                val ctx = appContext ?: return
                if (GitHubSync.isAutoSyncEnabled(ctx)) {
                    startCloudNudge(ctx)
                    val profile = activeProfileIndex()
                    val monoNow = SyncClock.monotonicMs()
                    val isPlayingActively = lastPlaybackTickAtMs > 0L && (monoNow - lastPlaybackTickAtMs) < PLAYBACK_QUIET_WINDOW_MS
                    if (!isPlayingActively) {
                        val (lastForProfile, currentStepDelay) = synchronized(stateLock) {
                            lastAttemptByProfile[profile] to
                                FOREGROUND_POLL_STEPS_MS[idlePollTier.coerceIn(0, FOREGROUND_POLL_STEPS_MS.lastIndex)]
                        }
                        val minGap = maxOf(currentStepDelay, currentBackoffMs())
                        if ((lastForProfile == null || monoNow - lastForProfile >= minGap) && !inFlight.get()) {
                            scheduleSync(delayMs = 0L, showBanner = false, forceImmediateWindow = true)
                        }
                    }
                }
                ensureForegroundPollRunning()
            }
        }
        foregroundPollRunnable = ticker
        handler.postDelayed(ticker, stepDelay)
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
        val hasActiveUi = synchronized(stateLock) { activeActivities.isNotEmpty() }
        if (!started || !hasActiveUi) return
        if (nudgeProfile != activeProfileIndex()) return
        val monoNow = SyncClock.monotonicMs()
        synchronized(stateLock) {
            if (lastNudgeAcceptedAtMs > 0L && monoNow - lastNudgeAcceptedAtMs < NUDGE_DEBOUNCE_MS) return
            lastNudgeAcceptedAtMs = monoNow
            idlePollTier = 0
        }
        scheduleSync(
            delayMs = 250L + GitHubTrafficGovernor.jitterMs(0L, 900L),
            showBanner = false,
            forceImmediateWindow = true,
        )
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

        if (cooldownWaitMs(context) > 0L) {
            scheduleSync(delayMs = ACTION_DEBOUNCE_MS, showBanner = showBanner, forceImmediateWindow = false)
            return
        }
        val monoNow = SyncClock.monotonicMs()
        val sinceLastGlobal = if (lastBackgroundRunMonoMs > 0L) monoNow - lastBackgroundRunMonoMs else Long.MAX_VALUE
        if (sinceLastGlobal < MIN_BACKGROUND_SYNC_GAP_MS) {
            scheduleSync(
                delayMs = (MIN_BACKGROUND_SYNC_GAP_MS - sinceLastGlobal) + GitHubTrafficGovernor.jitterMs(150L, 750L),
                showBanner = showBanner,
                forceImmediateWindow = false,
            )
            return
        }
        val backoff = currentBackoffMs()
        val lastAttempt = synchronized(stateLock) { lastAttemptByProfile[profile] }
        if (backoff > 0L && lastAttempt != null && monoNow - lastAttempt < backoff) return
        if (!inFlight.compareAndSet(false, true)) return

        val hadDirtyProfile = synchronized(stateLock) {
            val dirty = profile in dirtyProfiles || discreteDirtySinceMs > 0L || playbackDirtySinceMs > 0L
            dirtyProfiles.remove(profile)
            discreteDirtySinceMs = 0L
            playbackDirtySinceMs = 0L
            lastAttemptByProfile[profile] = monoNow
            lastBackgroundRunMonoMs = monoNow
            dirty
        }

        val activeUi = {
            (currentResumedActivity() ?: CommonActivity.activity ?: DeviceSyncPlugin.currentActivity)
                ?.takeIf { !it.isDestroyed && !it.isFinishing }
        }
        // Keep background sync silent so overlays/toasts never annoy playback or rapid browsing.
        SyncStatusBanner.hide()

        Thread {
            var rescheduleDelayMs: Long? = null
            try {
                val activity = activeUi()
                val syncPlugins = GitHubSync.isAutoSyncPluginsEnabled(context)
                val res = GitHubSync.syncNow(
                    context = context,
                    activity = activity,
                    scope = SyncScope(plugins = syncPlugins, history = true, bookmarks = true, pluginSettings = syncPlugins),
                    isBackground = true,
                )
                val suppressOverlay = isPlaybackUiOpen(activeUi())
                if (res.ok) {
                    recordSuccess()
                    val changed = res.localChangeCount > 0 || res.pushed
                    synchronized(stateLock) {
                        idlePollTier = if (changed) {
                            0
                        } else {
                            (idlePollTier + 1).coerceAtMost(FOREGROUND_POLL_STEPS_MS.lastIndex)
                        }
                    }
                    SyncStatusBanner.hide()
                } else if (res.resetDetected) {
                    recordSuccess()
                    if (!suppressOverlay) {
                        SyncStatusBanner.show(
                            activeUi(),
                            res.shortBannerText(),
                            inProgress = false,
                            isError = true,
                            autoHideMs = 3_000L,
                        )
                    } else {
                        SyncStatusBanner.hide()
                    }
                } else if (res.localThrottleWaitMs > 0L) {
                    // Deferred by local anti-spam / cooldown: keep dirty state queued quietly
                    // without incrementing failure backoff or showing any error banner.
                    synchronized(stateLock) {
                        if (hadDirtyProfile) dirtyProfiles += profile
                    }
                    rescheduleDelayMs = res.localThrottleWaitMs + GitHubTrafficGovernor.jitterMs(300L, 1_500L)
                    SyncStatusBanner.hide()
                } else {
                    val fails = GitHubTrafficGovernor.recordBackgroundFailure(GitHubAuth.prefs(context))
                    consecutiveFailures.set(fails)
                    synchronized(stateLock) {
                        if (hadDirtyProfile) dirtyProfiles += profile
                    }
                    SyncStatusBanner.hide()
                }
            } catch (_: Exception) {
                val fails = GitHubTrafficGovernor.recordBackgroundFailure(GitHubAuth.prefs(context))
                consecutiveFailures.set(fails)
                synchronized(stateLock) {
                    if (hadDirtyProfile) dirtyProfiles += profile
                }
                SyncStatusBanner.hide()
            } finally {
                val dirtyPending = synchronized(stateLock) { activeProfileIndex() in dirtyProfiles }
                inFlight.set(false)
                val retryDelay = rescheduleDelayMs ?: if (dirtyPending) ACTION_DEBOUNCE_MS else null
                if (retryDelay != null && started && GitHubSync.isAutoSyncEnabled(context)) {
                    scheduleSync(delayMs = retryDelay, showBanner = false, forceImmediateWindow = false)
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }
}
