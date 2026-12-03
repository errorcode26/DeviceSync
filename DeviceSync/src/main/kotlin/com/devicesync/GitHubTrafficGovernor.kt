package com.devicesync

import android.content.SharedPreferences
import java.net.URL
import java.util.concurrent.ThreadLocalRandom

/**
 * Hard client-side traffic governor and persistent backoff store for GitHub API calls.
 *
 * Ensures that even if upstream polling, triggers, or noisy extensions misbehave:
 * 1. Requests to `api.github.com` are physically bounded by persistent sliding-window
 *    per-minute and per-hour read/write caps before opening a socket.
 * 2. Background sync has a tighter budget than manual user clicks so foreground actions
 *    (Sync now, Clean commits, Reset DB) keep reserve headroom under the global ceiling.
 * 3. Background failure backoff survives app force-stops/restarts instead of resetting to 0.
 */
internal object GitHubTrafficGovernor {

    private const val ONE_MINUTE_MS = 60_000L
    private const val ONE_HOUR_MS = 3_600_000L
    private const val MIN_BLOCK_WAIT_MS = 5_000L

    internal const val BG_REQUESTS_PER_MIN = 40
    internal const val BG_REQUESTS_PER_HOUR = 600
    internal const val BG_WRITES_PER_MIN = 20
    internal const val BG_WRITES_PER_HOUR = 150

    internal const val TOTAL_REQUESTS_PER_MIN = 60
    internal const val TOTAL_REQUESTS_PER_HOUR = 900
    internal const val TOTAL_WRITES_PER_MIN = 30
    internal const val TOTAL_WRITES_PER_HOUR = 220

    internal val BACKOFF_STEPS_MS = longArrayOf(60_000L, 300_000L, 900_000L)

    internal const val KEY_REQ_TIMESTAMPS = "gh_gov_req_ts"
    internal const val KEY_WRITE_TIMESTAMPS = "gh_gov_write_ts"
    internal const val KEY_BG_FAIL_COUNT = "gh_bg_fail_count"
    internal const val KEY_BG_BACKOFF_UNTIL = "gh_bg_backoff_until_ms"

    private val lock = Any()
    private val inMemoryReqTs = mutableListOf<Long>()
    private val inMemoryWriteTs = mutableListOf<Long>()

    private val backgroundScope = ThreadLocal<Boolean>()
    private val localThrottleWaitThread = ThreadLocal<Long>()

    inline fun <T> withTrafficScope(isBackground: Boolean, block: () -> T): T {
        val prevBg = enterTrafficScope(isBackground)
        val prevThrottle = enterThrottleTracker()
        return try {
            block()
        } finally {
            leaveTrafficScope(prevBg)
            leaveThrottleTracker(prevThrottle)
        }
    }

    @PublishedApi
    internal fun enterTrafficScope(isBackground: Boolean): Boolean? {
        val prev = backgroundScope.get()
        backgroundScope.set(isBackground)
        return prev
    }

    @PublishedApi
    internal fun leaveTrafficScope(previous: Boolean?) {
        if (previous == null) backgroundScope.remove() else backgroundScope.set(previous)
    }

    @PublishedApi
    internal fun enterThrottleTracker(): Long? {
        val prev = localThrottleWaitThread.get()
        localThrottleWaitThread.set(0L)
        return prev
    }

    @PublishedApi
    internal fun leaveThrottleTracker(previous: Long?) {
        if (previous == null) localThrottleWaitThread.remove() else localThrottleWaitThread.set(previous)
    }

    fun currentLocalThrottleWaitMs(): Long = localThrottleWaitThread.get() ?: 0L

    fun isInBackgroundScope(): Boolean = backgroundScope.get() == true

    fun isGovernedUrl(url: String): Boolean {
        val host = runCatching { URL(url).host }.getOrNull() ?: return false
        return host.equals("api.github.com", ignoreCase = true)
    }

    internal fun isWriteMethod(method: String): Boolean = when (method.uppercase()) {
        "POST", "PUT", "PATCH", "DELETE" -> true
        else -> false
    }

    /**
     * Checks persistent 1-minute / 1-hour read and write budgets before an API call.
     * Returns `0L` and records the attempt if permitted, or a positive cooldown `retryAfterMs`
     * without making any network call if the budget is exhausted.
     */
    fun tryAcquire(
        url: String,
        method: String,
        prefs: SharedPreferences? = runCatching {
            DeviceSyncPlugin.appContext?.let { GitHubAuth.prefs(it) }
        }.getOrNull(),
        isBackground: Boolean = isInBackgroundScope(),
        nowMs: Long = SyncClock.nowUtcMs(),
    ): Long {
        if (!isGovernedUrl(url)) return 0L
        return tryAcquireForGovernedCall(method, prefs, isBackground, nowMs)
    }

    internal fun tryAcquireForGovernedCall(
        method: String,
        prefs: SharedPreferences?,
        isBackground: Boolean,
        nowMs: Long = SyncClock.nowUtcMs(),
    ): Long = synchronized(lock) {
        val write = isWriteMethod(method)
        val reqList = loadPruned(prefs, KEY_REQ_TIMESTAMPS, inMemoryReqTs, nowMs)
        val writeList = loadPruned(prefs, KEY_WRITE_TIMESTAMPS, inMemoryWriteTs, nowMs)

        val reqMinCap = if (isBackground) BG_REQUESTS_PER_MIN else TOTAL_REQUESTS_PER_MIN
        val reqHourCap = if (isBackground) BG_REQUESTS_PER_HOUR else TOTAL_REQUESTS_PER_HOUR
        val writeMinCap = if (isBackground) BG_WRITES_PER_MIN else TOTAL_WRITES_PER_MIN
        val writeHourCap = if (isBackground) BG_WRITES_PER_HOUR else TOTAL_WRITES_PER_HOUR

        var blockUntil = 0L
        blockUntil = maxOf(blockUntil, windowBlockUntil(reqList, reqMinCap, ONE_MINUTE_MS, nowMs))
        blockUntil = maxOf(blockUntil, windowBlockUntil(reqList, reqHourCap, ONE_HOUR_MS, nowMs))
        if (write) {
            blockUntil = maxOf(blockUntil, windowBlockUntil(writeList, writeMinCap, ONE_MINUTE_MS, nowMs))
            blockUntil = maxOf(blockUntil, windowBlockUntil(writeList, writeHourCap, ONE_HOUR_MS, nowMs))
        }

        if (blockUntil > nowMs) {
            val waitMs = (blockUntil - nowMs).coerceIn(MIN_BLOCK_WAIT_MS, ONE_HOUR_MS)
            localThrottleWaitThread.set(maxOf(localThrottleWaitThread.get() ?: 0L, waitMs))
            return@synchronized waitMs
        }

        reqList += nowMs
        savePruned(prefs, KEY_REQ_TIMESTAMPS, inMemoryReqTs, reqList)
        if (write) {
            writeList += nowMs
            savePruned(prefs, KEY_WRITE_TIMESTAMPS, inMemoryWriteTs, writeList)
        }
        0L
    }

    fun recordBackgroundFailure(
        prefs: SharedPreferences?,
        nowMs: Long = SyncClock.nowUtcMs(),
        minWaitMs: Long = 0L,
    ): Int {
        if (prefs == null) return 1
        synchronized(lock) {
            val prevUntil = prefs.getLong(KEY_BG_BACKOFF_UNTIL, 0L)
            val prevFails = prefs.getInt(KEY_BG_FAIL_COUNT, 0).coerceAtLeast(0)
            val fails = prevFails + 1
            val stepDelay = BACKOFF_STEPS_MS[(fails - 1).coerceIn(0, BACKOFF_STEPS_MS.lastIndex)]
            val wait = maxOf(stepDelay, minWaitMs)
            val nextUntil = maxOf(prevUntil, nowMs + wait)
            prefs.edit()
                .putInt(KEY_BG_FAIL_COUNT, fails)
                .putLong(KEY_BG_BACKOFF_UNTIL, nextUntil)
                .apply()
            return fails
        }
    }

    fun recordBackgroundSuccess(prefs: SharedPreferences?) {
        if (prefs == null) return
        synchronized(lock) {
            if (prefs.contains(KEY_BG_FAIL_COUNT) || prefs.contains(KEY_BG_BACKOFF_UNTIL)) {
                prefs.edit()
                    .remove(KEY_BG_FAIL_COUNT)
                    .remove(KEY_BG_BACKOFF_UNTIL)
                    .apply()
            }
        }
    }

    fun failureCount(prefs: SharedPreferences?): Int =
        prefs?.getInt(KEY_BG_FAIL_COUNT, 0)?.coerceAtLeast(0) ?: 0

    fun backgroundBackoffRemainingMs(
        prefs: SharedPreferences?,
        nowMs: Long = SyncClock.nowUtcMs(),
    ): Long {
        if (prefs == null) return 0L
        val until = prefs.getLong(KEY_BG_BACKOFF_UNTIL, 0L)
        if (until <= 0L) return 0L
        // Guard against bad future device clock skew locking out sync indefinitely.
        if (until - nowMs > ONE_HOUR_MS) {
            prefs.edit().putLong(KEY_BG_BACKOFF_UNTIL, nowMs + BACKOFF_STEPS_MS.last()).apply()
            return BACKOFF_STEPS_MS.last()
        }
        return (until - nowMs).coerceAtLeast(0L)
    }

    fun currentBackoffStepMs(prefs: SharedPreferences?): Long {
        val fails = failureCount(prefs)
        if (fails <= 0) return 0L
        return BACKOFF_STEPS_MS[(fails - 1).coerceIn(0, BACKOFF_STEPS_MS.lastIndex)]
    }

    fun jitterMs(minMs: Long, maxMs: Long): Long {
        if (maxMs <= minMs) return minMs.coerceAtLeast(0L)
        return ThreadLocalRandom.current().nextLong(minMs, maxMs + 1L)
    }

    internal fun clearInMemoryForTest() {
        synchronized(lock) {
            inMemoryReqTs.clear()
            inMemoryWriteTs.clear()
        }
    }

    private fun windowBlockUntil(
        timestamps: List<Long>,
        cap: Int,
        windowMs: Long,
        nowMs: Long,
    ): Long {
        val cutoff = nowMs - windowMs
        var count = 0
        var oldestInWindow = Long.MAX_VALUE
        for (ts in timestamps) {
            if (ts > cutoff && ts <= nowMs + 120_000L) {
                count++
                if (ts < oldestInWindow) oldestInWindow = ts
            }
        }
        if (count < cap || oldestInWindow == Long.MAX_VALUE) return 0L
        return oldestInWindow + windowMs
    }

    private fun loadPruned(
        prefs: SharedPreferences?,
        key: String,
        fallback: MutableList<Long>,
        nowMs: Long,
    ): MutableList<Long> {
        val cutoff = nowMs - ONE_HOUR_MS
        val futureMax = nowMs + 120_000L
        val parsed = if (prefs != null) {
            prefs.getString(key, null)
                ?.split(',')
                ?.mapNotNull { it.trim().toLongOrNull() }
                ?.filter { it in (cutoff + 1L)..futureMax }
                ?.toMutableList()
                ?: mutableListOf()
        } else {
            fallback.filterTo(mutableListOf()) { it in (cutoff + 1L)..futureMax }
        }
        return parsed
    }

    private fun savePruned(
        prefs: SharedPreferences?,
        key: String,
        fallback: MutableList<Long>,
        updated: List<Long>,
    ) {
        if (prefs != null) {
            val encoded = updated.takeLast(TOTAL_REQUESTS_PER_HOUR).joinToString(",")
            prefs.edit().putString(key, encoded).apply()
        } else {
            fallback.clear()
            fallback.addAll(updated.takeLast(TOTAL_REQUESTS_PER_HOUR))
        }
    }
}
