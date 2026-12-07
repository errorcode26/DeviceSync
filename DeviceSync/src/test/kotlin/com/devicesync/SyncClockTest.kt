package com.devicesync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

class SyncClockTest {

    @Test
    fun `parseHttpDateUtcMs parses RFC 7231 IMF-fixdate accurately across leap years`() {
        assertEquals(0L, SyncClock.parseHttpDateUtcMs("Thu, 01 Jan 1970 00:00:00 GMT"))
        assertEquals(
            Instant.parse("2026-12-03T09:00:00Z").toEpochMilli(),
            SyncClock.parseHttpDateUtcMs("Thu, 03 Dec 2026 09:00:00 GMT"),
        )
        assertEquals(
            Instant.parse("2024-02-29T23:59:59Z").toEpochMilli(),
            SyncClock.parseHttpDateUtcMs("Thu, 29 Feb 2024 23:59:59 UTC"),
        )
        assertNull(SyncClock.parseHttpDateUtcMs("not-a-date"))
        assertNull(SyncClock.parseHttpDateUtcMs(""))
    }

    @Test
    fun `calibrates from GitHub Date header, filters Age caches and RTT spikes, and survives reboot`() {
        var wall = 30_000L // Broken 1970 Android TV boot clock
        var mono = 10_000L
        val clock = MonotonicHybridClock(wallMsProvider = { wall }, monotonicMsProvider = { mono })

        val serverDateStr = "Thu, 03 Dec 2026 09:00:00 GMT"
        val serverMs = Instant.parse("2026-12-03T09:00:00Z").toEpochMilli()

        // Non-GitHub LAN peer must never calibrate TrustedClock.
        assertFalse(clock.updateFromHttpResponse("192.168.1.50", serverDateStr, null, 10_000L, 10_050L))
        assertFalse(clock.isCalibrated())

        // Cached proxy response (Age > 0) must be ignored.
        assertFalse(clock.updateFromHttpResponse("api.github.com", serverDateStr, "120", 10_000L, 10_050L))
        assertFalse(clock.isCalibrated())

        // RTT spike (> 3000ms) must be rejected.
        assertFalse(clock.updateFromHttpResponse("api.github.com", serverDateStr, null, 10_000L, 14_500L))
        assertFalse(clock.isCalibrated())

        // Valid GitHub response with RTT = 200ms -> midpoint calibration (+500ms quant + 100ms half-RTT).
        assertTrue(clock.updateFromHttpResponse("api.github.com", serverDateStr, "0", 10_000L, 10_200L))
        mono = 10_200L
        assertTrue(clock.isCalibrated())
        assertEquals(serverMs + 600L, clock.nowUtcMs())

        // 5 seconds elapse monotonically even while TV wall clock jumps backwards to 0L.
        mono = 15_200L
        wall = 0L
        assertEquals(serverMs + 5_600L, clock.nowUtcMs())

        // Simulated reboot drops monotonic clock back to 500ms; persisted floor prevents jumping back to 1970.
        mono = 500L
        assertFalse(clock.isCalibrated())
        assertTrue(clock.nowUtcMs() >= serverMs + 600L)
    }

    @Test
    fun `HLC stays strictly monotonic across backward jumps and clamps rogue future peers`() {
        val serverMs = Instant.parse("2026-12-03T09:00:00Z").toEpochMilli()
        var wall = serverMs
        var mono = 50_000L
        val clock = MonotonicHybridClock(wallMsProvider = { wall }, monotonicMsProvider = { mono })
        assertTrue(clock.updateFromHttpResponse("api.github.com", "Thu, 03 Dec 2026 09:00:00 GMT", null, 50_000L, 50_000L))

        val t1 = clock.tick()
        val t2 = clock.tick() // same monotonic ms -> logical counter increments
        assertEquals(t1.physicalMs, t2.physicalMs)
        assertEquals(t1.logical + 1, t2.logical)
        assertTrue(t2 > t1)

        // Backwards wall jump does not regress HLC.
        wall = 0L
        mono = 50_001L
        val t3 = clock.tick()
        assertTrue(t3 > t2)

        // Rogue peer from +10 days in the future is clamped cleanly to nowUtc + MAX_FUTURE_DRIFT_MS.
        val rogueFutureMs = clock.nowUtcMs() + 10L * 86_400_000L
        val (received, clamped) = clock.receive(rogueFutureMs, remoteLogical = 7)
        assertTrue(clamped)
        assertEquals(clock.nowUtcMs() + SyncClock.MAX_FUTURE_DRIFT_MS, received.physicalMs)
    }

    @Test
    fun `translateWallTimestamp fixes skewed CloudStream writes while keeping unchanged remote writes stable`() {
        val trueUtc = Instant.parse("2026-12-03T14:05:00Z").toEpochMilli()
        val fourHoursMs = 4L * 3_600_000L
        var tvWall = trueUtc - fourHoursMs // TV clock is 4 hours slow
        var mono = 100_000L
        val clock = MonotonicHybridClock(wallMsProvider = { tvWall }, monotonicMsProvider = { mono })
        assertTrue(
            clock.updateFromHttpResponse(
                "api.github.com",
                "Thu, 03 Dec 2026 14:05:00 GMT",
                null,
                100_000L,
                100_000L,
            )
        )

        // Unchanged remote entry (raw == lastSeenRaw == trueUtc) stays at exact calibrated UTC without double-shifting.
        val stable = clock.translateWallTimestamp(rawLocalTs = trueUtc, lastSeenRawTs = trueUtc, lastTranslatedUtcTs = trueUtc)
        assertEquals(trueUtc, stable)

        // 10 real minutes pass (`mono` and `tvWall` both advance +600s); CloudStream stamps `tvWall`,
        // which is still behind `trueUtc` in raw wall time, and translation recovers `trueUtc + 600s`.
        mono += 600_000L
        tvWall += 600_000L
        val translated = clock.translateWallTimestamp(rawLocalTs = tvWall, lastSeenRawTs = trueUtc, lastTranslatedUtcTs = trueUtc)
        assertTrue(translated > trueUtc)
        assertTrue(translated >= trueUtc + 599_000L)

        // Rogue sudden future wall spike without elapsed monotonic time is clamped at `nowUtc + MAX_FUTURE_DRIFT_MS`.
        val futureSpike = clock.translateWallTimestamp(rawLocalTs = tvWall + 86_400_000L, lastSeenRawTs = tvWall, lastTranslatedUtcTs = translated)
        assertEquals(clock.nowUtcMs() + SyncClock.MAX_FUTURE_DRIFT_MS, futureSpike)
    }

    @Test
    fun `wire preserves HLC header and contentDigest ignores HLC counter bumps`() {
        val base = SyncPayload(
            device = "Pixel 8",
            hlcTime = 1_796_288_400_000L,
            hlcLogical = 4,
            history = listOf(HistoryRecord(1, 10, 1, 1, 1_796_288_400_000L, false, "Show", "https://e.t/s", "Src", "TvSeries", "", 100L, 1_000L)),
        )
        val wire = SyncWire.encode(base)
        val decoded = SyncWire.decode(wire)
        assertNotNull(decoded)
        assertEquals(1_796_288_400_000L, decoded!!.hlcTime)
        assertEquals(4, decoded.hlcLogical)

        val nextHlc = base.copy(hlcTime = 1_796_288_999_000L, hlcLogical = 9)
        assertEquals(CloudPayload.contentDigest(base), CloudPayload.contentDigest(nextHlc))
    }

    @Test
    fun `MergePlanner clamps future timestamps, breaks ties deterministically, and folds commutatively`() {
        val realNow = 100_000L
        val maxFuture = realNow + 10_000L
        val local = SyncPayload(
            device = "AlphaPhone",
            history = listOf(
                HistoryRecord(1, 10, 1, 1, realNow + 5_000L, false, "LocalNewer", "https://e.t/1", "S", "Anime", "", 0L, 0L),
                HistoryRecord(2, 20, 1, 1, realNow, false, "TieFromAlpha", "https://e.t/2", "S", "Anime", "", 0L, 0L),
            ),
        )
        val poisonedRemote = SyncPayload(
            device = "ZetaTV",
            history = listOf(
                // Wildly future clock (`9_999_999L`) would win if unclamped; clamped to `110_000L` here.
                HistoryRecord(1, 11, 2, 1, 9_999_999L, false, "RogueFuture", "https://e.t/1", "S", "Anime", "", 0L, 0L),
                HistoryRecord(2, 21, 2, 1, realNow, false, "TieFromZeta", "https://e.t/2", "S", "Anime", "", 0L, 0L),
            ),
        )

        val clampedPlan = MergePlanner.plan(local, poisonedRemote, maxAllowedTimeMs = maxFuture)
        assertEquals(1, clampedPlan.clockSkewClampedCount)
        assertEquals(maxFuture, clampedPlan.historyWrites.first { it.parentId == 1 }.updateTime)
        // Same-millisecond tie breaks deterministically: "ZetaTV" > "AlphaPhone"
        assertEquals("TieFromZeta", clampedPlan.historyWrites.first { it.parentId == 2 }.name)
        // Reverse direction on ZetaTV keeps "TieFromZeta" (no write-over by AlphaPhone).
        val reversePlan = MergePlanner.plan(poisonedRemote, local, maxAllowedTimeMs = maxFuture)
        assertTrue(reversePlan.historyWrites.none { it.parentId == 2 })

        // Commutative N-way fold on exact tied timestamp converges regardless of input list order.
        val docA = SyncPayload(device = "Alpha", history = listOf(HistoryRecord(5, 50, 1, 1, 50_000L, false, "FromA", "u", "S", "Movie", "", 0L, 0L)))
        val docB = SyncPayload(device = "Zulu", history = listOf(HistoryRecord(5, 51, 2, 1, 50_000L, false, "FromZ", "u", "S", "Movie", "", 0L, 0L)))
        assertEquals(
            MergePlanner.foldSnapshots(listOf(docA, docB)).history.single().name,
            MergePlanner.foldSnapshots(listOf(docB, docA)).history.single().name,
        )
        assertEquals("FromZ", MergePlanner.foldSnapshots(listOf(docA, docB)).history.single().name)
    }

    @Test
    fun `zombie offline device past 180d GC window retires old relics without wiping recent offline watches`() {
        val now = Instant.parse("2026-12-03T12:00:00Z").toEpochMilli()
        val lastSync200DaysAgo = now - 200L * 86_400_000L
        val recentOffline = now - 5L * 86_400_000L

        val local = SyncPayload(
            history = listOf(
                // Previously synced before going offline 200d ago; deleted on peer and GC'd past 180d -> must retire!
                HistoryRecord(10, 100, 1, 1, lastSync200DaysAgo - 1_000L, false, "OldDeletedShow", "u1", "S", "TvSeries", "", 0L, 0L),
                // Watched while offline 5 days ago -> must stay alive!
                HistoryRecord(20, 200, 1, 1, recentOffline, false, "FreshOfflineShow", "u2", "S", "TvSeries", "", 0L, 0L),
            ),
        )
        val remoteAfterGc = SyncPayload(history = emptyList())

        val guardedRemote = CloudPayload.injectZombieRelicTombstones(
            local = local,
            remote = remoteAfterGc,
            knownHistoryIds = setOf(10, 20),
            knownBookmarkIds = emptySet(),
            calHistoryTimes = mapOf(10 to lastSync200DaysAgo - 1_000L, 20 to recentOffline),
            calBookmarkTimes = emptyMap(),
            lastSyncAt = lastSync200DaysAgo,
            trustedNow = now,
        )
        val plan = MergePlanner.plan(local, guardedRemote)
        assertEquals(listOf(10), plan.historyDeletes)
    }

    @Test
    fun `decodeSntpTransmitTimestampMs extracts UTC epoch accurately`() {
        val packet = ByteArray(48)
        packet[0] = 0x1C // LI=0, VN=3, Mode=4 (server)
        // Encode 2026-12-03T09:00:00Z in NTP seconds (unixSec + 2_208_988_800)
        val unixSec = Instant.parse("2026-12-03T09:00:00Z").epochSecond
        val ntpSec = unixSec + 2_208_988_800L
        packet[40] = ((ntpSec ushr 24) and 0xFF).toByte()
        packet[41] = ((ntpSec ushr 16) and 0xFF).toByte()
        packet[42] = ((ntpSec ushr 8) and 0xFF).toByte()
        packet[43] = (ntpSec and 0xFF).toByte()
        // Half second fractional = 0x80000000 -> +500ms
        packet[44] = 0x80.toByte()

        assertEquals(
            Instant.parse("2026-12-03T09:00:00.500Z").toEpochMilli(),
            SyncClock.decodeSntpTransmitTimestampMs(packet),
        )
        assertNull(SyncClock.decodeSntpTransmitTimestampMs(ByteArray(12)))
    }

    @Test
    fun `calibration heals poisoned future HLC and late OS NTP still rescues 1970 RTC rows while keeping 2023 dates`() {
        val trueUtc = Instant.parse("2026-12-03T12:00:00Z").toEpochMilli()
        val year2030 = Instant.parse("2030-06-01T00:00:00Z").toEpochMilli()
        var wall = year2030
        var mono = 10_000L
        val clock = MonotonicHybridClock(wallMsProvider = { wall }, monotonicMsProvider = { mono })

        // Uncalibrated tick while clock was set to year 2030 poisons hlcL.
        val futureTick = clock.tick()
        assertEquals(year2030, futureTick.physicalMs)

        // First real GitHub Date response cures HLC back to calibrated 2026 UTC.
        assertTrue(clock.updateFromHttpResponse("api.github.com", "Thu, 03 Dec 2026 12:00:00 GMT", null, 10_000L, 10_000L))
        wall = trueUtc + 500L
        val curedTick = clock.tick()
        assertTrue(curedTick.physicalMs < year2030)
        assertTrue(curedTick.physicalMs >= trueUtc)

        // Broken 1970 RTC row written before OS NTP fixed the clock (skew ~ 0) is rescued to calibrated UTC.
        val broken1970Row = 60_000L
        val rescued = clock.translateWallTimestamp(broken1970Row, lastSeenRawTs = 0L, lastTranslatedUtcTs = 0L)
        assertTrue(rescued >= trueUtc)

        // Legitimate 2023 history row (>= 2020-01-01) is preserved verbatim when clock is sane.
        val real2023Bookmark = Instant.parse("2023-05-15T10:00:00Z").toEpochMilli()
        assertEquals(real2023Bookmark, clock.translateWallTimestamp(real2023Bookmark, lastSeenRawTs = 0L, lastTranslatedUtcTs = 0L))
    }
}
