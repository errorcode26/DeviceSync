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
 * Event-driven + adaptive foreground keep-fresh background sync for GitHub Cloud Sync:
 * - Startup / profile-switch pull with quiet non-spammy top status pill (shown only when data moves or errors).
 * - Adaptive foreground ETag `304` poll (`45s -> 90s -> 180s -> 300s`, paused during active playback).
 * - Playback scrobbling on pause/stop (`10s` tick-silence / `800ms` exit flush) + `5m` safety checkpoint
 *   instead of pushing mid-movie every 25 seconds.
 * - Same-LAN instant wakeup via UDP nudge (`CloudNudge`, `3s` dedupe).
 */
object AutoSync {

    private const val STARTUP_DELAY_MS = 600L
    private val FOREGROUND_POLL_STEPS_MS = longArrayOf(45_000L, 90_000L, 180_000L, 300_000L)
    private const val MIN_IDLE_RESUME_MS = 30_000L
    private const val NUDGE_DEBOUNCE_MS = 3_000L
    private const val ACTION_DEBOUNCE_MS = 5_000L
    private const val PLAYBACK_PAUSE_FLUSH_MS = 10_000L
    private const val LONG_PLAY_CHECKPOINT_MS = 300_000L
    private const val PLAYBACK_QUIET_WINDOW_MS = 15_000L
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

    private val activeActivities = mutableListOf<Activity>()

    @Volatile
    private var suppressDepth = 0

    @Volatile
    private var suppressUntilMs = 0L

    @Volatile
    private var lastPlaybackTickAtMs = 0L

    private var lastAttemptByProfile = mutableMapOf<Int, Long>()
    private var dirtyProfiles = mutableSetOf<Int>()
    private var discreteDirtySinceMs = 0L
    private var playbackDirtySinceMs = 0L
    private var idlePollTier = 0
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
        SyncClock.restoreFromPrefs(GitHubAuth.prefs(appCtx))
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
                    val profile = activeProfileIndex()
                    synchronized(stateLock) {
                        wasBackground = trackResumedActivity(activity)
                        if (wasBackground) idlePollTier = 0
                    }
                    val monoNow = SyncClock.monotonicMs()
                    val lastForProfile = synchronized(stateLock) { lastAttemptByProfile[profile] }
                    val cooldown = maxOf(MIN_IDLE_RESUME_MS, currentBackoffMs())
                    if (wasBackground && (lastForProfile == null || monoNow - lastForProfile >= cooldown)) {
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
    }

    private fun isSuppressed(): Boolean =
        suppressDepth > 0 || SyncClock.monotonicMs() < suppressUntilMs

    private fun activeProfileIndex(): Int =
        DataStoreHelper.selectedKeyIndex.coerceAtLeast(0)

    private fun currentBackoffMs(): Long {
        val fails = consecutiveFailures.get()
        if (fails <= 0) return 0L
        return BACKOFF_MS[(fails - 1).coerceIn(0, BACKOFF_MS.lastIndex)]
    }

    private fun onLocalMutation(isDiscreteAction: Boolean) {
        val now = SyncClock.monotonicMs()
        val profile = activeProfileIndex()
        if (isDiscreteAction) {
            synchronized(stateLock) {
                dirtyProfiles += profile
                idlePollTier = 0
                if (discreteDirtySinceMs == 0L) discreteDirtySinceMs = now
            }
            scheduleSync(delayMs = ACTION_DEBOUNCE_MS, showBanner = false, forceImmediateWindow = false)
            return
        }

        // Scrobble mode: while player ticks continuously arrive every few seconds, push the 10s
        // pause/stop detector forward up to a 5-min safety checkpoint instead of pushing mid-scene.
        val (skipSchedule, delay) = synchronized(stateLock) {
            lastPlaybackTickAtMs = now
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
    ) {
        if (!started) return
        val ctx = appContext ?: return
        if (!GitHubSync.isAutoSyncEnabled(ctx)) return

        val monoNow = SyncClock.monotonicMs()
        val rateWait = (GitHubSync.rateLimitedUntilMs(ctx) - SyncClock.nowUtcMs()).coerceAtLeast(0L)
        val effectiveDelay = maxOf(delayMs, rateWait)
        val desiredDueAt = monoNow + effectiveDelay

        synchronized(stateLock) {
            if (showBanner) pendingShowBanner = true
            if (pendingRunnable != null && !forceImmediateWindow) {
                if (slidePlaybackDeadline) {
                    if (pendingDueAtMs <= monoNow + 1_500L || discreteDirtySinceMs > 0L) return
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
        val stepDelay = synchronized(stateLock) {
            FOREGROUND_POLL_STEPS_MS[idlePollTier.coerceIn(0, FOREGROUND_POLL_STEPS_MS.lastIndex)]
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
        scheduleSync(delayMs = 250L, showBanner = false, forceImmediateWindow = true)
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

        val now = SyncClock.nowUtcMs()
        if (now < GitHubSync.rateLimitedUntilMs(context)) {
            scheduleSync(delayMs = ACTION_DEBOUNCE_MS, showBanner = showBanner, forceImmediateWindow = false)
            return
        }
        val monoNow = SyncClock.monotonicMs()
        val backoff = currentBackoffMs()
        val lastAttempt = synchronized(stateLock) { lastAttemptByProfile[profile] }
        if (backoff > 0L && lastAttempt != null && monoNow - lastAttempt < backoff) return
        if (!inFlight.compareAndSet(false, true)) return

        synchronized(stateLock) {
            dirtyProfiles.remove(profile)
            discreteDirtySinceMs = 0L
            playbackDirtySinceMs = 0L
            lastAttemptByProfile[profile] = monoNow
        }

        val activeUi = {
            (currentResumedActivity() ?: CommonActivity.activity ?: DeviceSyncPlugin.currentActivity)
                ?.takeIf { !it.isDestroyed && !it.isFinishing }
        }
        if (showBanner) {
            SyncStatusBanner.show(activeUi(), "Switching profile sync...", inProgress = true, autoHideMs = 4_000L)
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
                    val changed = res.localChangeCount > 0 || res.pushed
                    synchronized(stateLock) {
                        idlePollTier = if (changed) {
                            0
                        } else {
                            (idlePollTier + 1).coerceAtMost(FOREGROUND_POLL_STEPS_MS.lastIndex)
                        }
                    }
                    val playingNow = lastPlaybackTickAtMs > 0L &&
                        (SyncClock.monotonicMs() - lastPlaybackTickAtMs) < PLAYBACK_QUIET_WINDOW_MS
                    when {
                        res.localChangeCount > 0 ->
                            SyncStatusBanner.show(activeUi(), res.shortBannerText(), inProgress = false, autoHideMs = 2_200L)
                        res.pushed && !playingNow ->
                            SyncStatusBanner.show(activeUi(), res.shortBannerText(), inProgress = false, autoHideMs = 1_600L)
                        showBanner ->
                            SyncStatusBanner.show(activeUi(), res.shortBannerText(), inProgress = false, autoHideMs = 1_000L)
                    }
                } else {
                    if (res.resetDetected) {
                        consecutiveFailures.set(0)
                        SyncStatusBanner.show(
                            activeUi(),
                            res.shortBannerText(),
                            inProgress = false,
                            isError = true,
                            autoHideMs = 3_000L,
                        )
                    } else {
                        val fails = consecutiveFailures.incrementAndGet()
                        if (showBanner || fails == 1) {
                            SyncStatusBanner.show(
                                activeUi(),
                                res.shortBannerText(),
                                inProgress = false,
                                isError = true,
                                autoHideMs = 2_800L,
                            )
                        }
                    }
                }
            } catch (_: Exception) {
                val fails = consecutiveFailures.incrementAndGet()
                if (showBanner || fails == 1) SyncStatusBanner.hide()
            } finally {
                synchronized(stateLock) {
                    shouldRescheduleDirty = activeProfileIndex() in dirtyProfiles
                }
                inFlight.set(false)
                if (shouldRescheduleDirty && started && GitHubSync.isAutoSyncEnabled(context)) {
                    scheduleSync(delayMs = ACTION_DEBOUNCE_MS, showBanner = false, forceImmediateWindow = false)
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }
}
