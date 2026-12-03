package com.devicesync

import android.content.SharedPreferences
import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.math.abs

/**
 * Calibrated UTC reference clock + Kulkarni/CockroachDB-style Hybrid Logical Clock `(l, c)`.
 *
 * Calibrates passively against GitHub's RFC 7231 `Date` response headers (0 extra requests),
 * anchored to Android's monotonic `SystemClock.elapsedRealtime()` so backwards clock jumps,
 * pre-NTP `1970` TV boots, or skewed device clocks cannot corrupt CRDT Last-Write-Wins merges
 * or premature tombstone garbage collection.
 */
data class HlcTimestamp(
    val physicalMs: Long,
    val logical: Int,
) : Comparable<HlcTimestamp> {
    override fun compareTo(other: HlcTimestamp): Int =
        if (physicalMs != other.physicalMs) physicalMs.compareTo(other.physicalMs)
        else logical.compareTo(other.logical)

    fun wireValue(): String = "$physicalMs:$logical"

    companion object {
        fun parse(raw: String?): HlcTimestamp? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.trim().split(':')
            if (parts.size != 2) return null
            val phys = parts[0].toLongOrNull() ?: return null
            val log = parts[1].toIntOrNull() ?: return null
            if (phys < 0L || log < 0) return null
            return HlcTimestamp(phys, log)
        }
    }
}

class MonotonicHybridClock(
    private val wallMsProvider: () -> Long = { System.currentTimeMillis() },
    private val monotonicMsProvider: () -> Long = { defaultMonotonicMs() },
) {

    @Volatile
    private var anchorRefUtcMs: Long = 0L

    @Volatile
    private var anchorMonoMs: Long = 0L

    @Volatile
    private var anchorRttMs: Long = Long.MAX_VALUE

    @Volatile
    private var persistedFloorUtcMs: Long = 0L

    @Volatile
    private var hlcL: Long = 0L

    @Volatile
    private var hlcC: Int = 0

    @Volatile
    var lastEmergencyDiagMs: Long = 0L
        private set

    @Synchronized
    fun restoreFromPrefs(prefs: SharedPreferences) {
        persistedFloorUtcMs = maxOf(persistedFloorUtcMs, prefs.getLong(KEY_LAST_TRUSTED_UTC, 0L))
        val savedL = prefs.getLong(KEY_HLC_L, 0L)
        val savedC = prefs.getInt(KEY_HLC_C, 0).coerceAtLeast(0)
        if (savedL > hlcL) {
            hlcL = savedL
            hlcC = savedC
        } else if (savedL == hlcL && savedC > hlcC) {
            hlcC = savedC
        }
        if (isCalibrated()) {
            val now = nowUtcMs()
            val maxValid = now + SyncClock.MAX_FUTURE_DRIFT_MS
            if (persistedFloorUtcMs > maxValid) persistedFloorUtcMs = now
            if (hlcL > maxValid) {
                hlcL = now
                hlcC = 0
            }
        }
    }

    fun monotonicMs(): Long = monotonicMsProvider()

    @Synchronized
    fun isCalibrated(): Boolean {
        val mono = monotonicMsProvider()
        return anchorRefUtcMs > 0L &&
            mono >= anchorMonoMs &&
            (mono - anchorMonoMs) <= SyncClock.ANCHOR_MAX_VALID_AGE_MS
    }

    @Synchronized
    fun nowUtcMs(): Long {
        val mono = monotonicMsProvider()
        val wall = wallMsProvider()
        if (anchorRefUtcMs > 0L) {
            if (mono < anchorMonoMs || (mono - anchorMonoMs) > SyncClock.ANCHOR_MAX_VALID_AGE_MS) {
                // Monotonic clock reset (device reboot) or anchor went stale past drift budget.
                anchorRefUtcMs = 0L
                anchorMonoMs = 0L
                anchorRttMs = Long.MAX_VALUE
            } else {
                val calibrated = anchorRefUtcMs + (mono - anchorMonoMs)
                if (calibrated > persistedFloorUtcMs) persistedFloorUtcMs = calibrated
                return calibrated
            }
        }
        return maxOf(wall, persistedFloorUtcMs)
    }

    @Synchronized
    fun maxAllowedFutureMsOrNull(): Long? {
        if (!isCalibrated()) return null
        return nowUtcMs() + SyncClock.MAX_FUTURE_DRIFT_MS
    }

    @Synchronized
    fun skewOffsetMs(): Long {
        if (!isCalibrated()) return 0L
        return nowUtcMs() - wallMsProvider()
    }

    @Synchronized
    fun currentHlc(): HlcTimestamp = HlcTimestamp(hlcL, hlcC)

    @Synchronized
    fun tick(prefs: SharedPreferences? = null): HlcTimestamp {
        val pt = nowUtcMs()
        val prevL = hlcL
        hlcL = maxOf(prevL, pt)
        hlcC = if (hlcL == prevL) hlcC + 1 else 0
        if (hlcL > persistedFloorUtcMs) persistedFloorUtcMs = hlcL
        persistState(prefs)
        return HlcTimestamp(hlcL, hlcC)
    }

    /**
     * Advances local HLC upon receiving a peer/cloud timestamp `(remotePhysicalMs, remoteLogical)`,
     * clamping rogue future clocks at `pt + MAX_FUTURE_DRIFT_MS` so one misconfigured device
     * cannot pull the rest of the devices years into the future.
     *
     * Returns `(newHlc, wasFutureClamped)`.
     */
    @Synchronized
    fun receive(
        remotePhysicalMs: Long,
        remoteLogical: Int = 0,
        prefs: SharedPreferences? = null,
    ): Pair<HlcTimestamp, Boolean> {
        val pt = nowUtcMs()
        val maxAllowed = if (isCalibrated()) pt + SyncClock.MAX_FUTURE_DRIFT_MS else Long.MAX_VALUE
        val wasClamped = remotePhysicalMs > maxAllowed
        val boundedMsgL = minOf(remotePhysicalMs, maxAllowed)
        val safeMsgC = if (wasClamped) 0 else remoteLogical.coerceAtLeast(0)

        val prevL = hlcL
        val nextL = maxOf(prevL, boundedMsgL, pt)
        val nextC = when {
            nextL == prevL && nextL == boundedMsgL -> maxOf(hlcC, safeMsgC) + 1
            nextL == prevL -> hlcC + 1
            nextL == boundedMsgL -> safeMsgC + 1
            else -> 0
        }
        hlcL = nextL
        hlcC = nextC
        if (hlcL > persistedFloorUtcMs) persistedFloorUtcMs = hlcL
        persistState(prefs)
        return HlcTimestamp(hlcL, hlcC) to wasClamped
    }

    @Synchronized
    fun updateFromHttpResponse(
        host: String?,
        dateHeader: String?,
        ageHeader: String?,
        sendMonoMs: Long,
        recvMonoMs: Long,
        prefs: SharedPreferences? = null,
        bypassHostFilter: Boolean = false,
    ): Boolean {
        if (!bypassHostFilter && !SyncClock.isTrustedReferenceHost(host)) return false
        val ageSec = ageHeader?.trim()?.toLongOrNull() ?: 0L
        if (ageSec > 0L) return false

        val rtt = recvMonoMs - sendMonoMs
        if (rtt < 0L || rtt > SyncClock.MAX_CALIBRATION_RTT_MS) return false

        val originUtcMs = SyncClock.parseHttpDateUtcMs(dateHeader) ?: return false
        val refUtcAtRecv = originUtcMs + SyncClock.HTTP_DATE_QUANTIZATION_MS + (rtt / 2L)
        return anchorFromEpochMs(refUtcAtRecv, rtt, recvMonoMs, prefs)
    }

    @Synchronized
    internal fun anchorFromEpochMs(
        refUtcAtRecvMs: Long,
        rttMs: Long,
        recvMonoMs: Long,
        prefs: SharedPreferences? = null,
    ): Boolean {
        if (rttMs < 0L || rttMs > SyncClock.MAX_CALIBRATION_RTT_MS) return false
        if (refUtcAtRecvMs < SyncClock.MIN_SANE_EPOCH_MS) return false

        val anchorExpired = anchorRefUtcMs <= 0L ||
            recvMonoMs < anchorMonoMs ||
            (recvMonoMs - anchorMonoMs) > SyncClock.ANCHOR_REFRESH_AGE_MS
        if (!anchorExpired && rttMs > anchorRttMs + 100L) {
            return false
        }

        anchorRefUtcMs = refUtcAtRecvMs
        anchorMonoMs = recvMonoMs
        anchorRttMs = rttMs
        val maxValid = refUtcAtRecvMs + SyncClock.MAX_FUTURE_DRIFT_MS
        if (persistedFloorUtcMs > maxValid) persistedFloorUtcMs = refUtcAtRecvMs
        if (hlcL > maxValid) {
            hlcL = refUtcAtRecvMs
            hlcC = 0
        }
        if (refUtcAtRecvMs > persistedFloorUtcMs) persistedFloorUtcMs = refUtcAtRecvMs
        persistState(prefs)
        return true
    }

    /**
     * Translates a local timestamp written by CloudStream core (`System.currentTimeMillis()`)
     * into calibrated UTC when the device clock differs significantly from GitHub's UTC time.
     * Also rescues pre-2020 broken-RTC timestamps even if OS NTP fixed the clock before sync ran,
     * while keeping unchanged timestamps idempotent.
     */
    @Synchronized
    fun translateWallTimestamp(
        rawLocalTs: Long,
        lastSeenRawTs: Long,
        lastTranslatedUtcTs: Long,
    ): Long {
        if (rawLocalTs <= 0L) return 0L
        if (lastSeenRawTs > 0L && rawLocalTs == lastSeenRawTs && lastTranslatedUtcTs > 0L) {
            return lastTranslatedUtcTs
        }
        if (!isCalibrated()) {
            return if (rawLocalTs >= SyncClock.MIN_VALID_APP_EPOCH_MS) {
                rawLocalTs
            } else {
                maxOf(rawLocalTs, persistedFloorUtcMs)
            }
        }
        val now = nowUtcMs()
        val skew = now - wallMsProvider()
        val shifted = if (abs(skew) > SyncClock.WALL_SKEW_THRESHOLD_MS) rawLocalTs + skew else rawLocalTs
        val rescued = if (shifted < SyncClock.MIN_VALID_APP_EPOCH_MS) maxOf(shifted, now) else shifted
        val ceiling = now + SyncClock.MAX_FUTURE_DRIFT_MS
        val bounded = minOf(maxOf(rescued, 1L), ceiling)
        return if (lastTranslatedUtcTs > 0L && rawLocalTs > lastSeenRawTs && bounded <= lastTranslatedUtcTs) {
            minOf(lastTranslatedUtcTs + 1L, ceiling)
        } else {
            bounded
        }
    }

    @Synchronized
    fun clearCalibrationForTest() {
        anchorRefUtcMs = 0L
        anchorMonoMs = 0L
        anchorRttMs = Long.MAX_VALUE
        persistedFloorUtcMs = 0L
        hlcL = 0L
        hlcC = 0
        lastEmergencyDiagMs = 0L
    }

    fun noteEmergencyProbeAttempt() {
        lastEmergencyDiagMs = monotonicMsProvider()
    }

    private fun persistState(prefs: SharedPreferences?) {
        prefs ?: return
        prefs.edit()
            .putLong(KEY_LAST_TRUSTED_UTC, persistedFloorUtcMs)
            .putLong(KEY_HLC_L, hlcL)
            .putInt(KEY_HLC_C, hlcC)
            .apply()
    }

    companion object {
        private const val KEY_LAST_TRUSTED_UTC = "clock_last_trusted_utc_ms"
        private const val KEY_HLC_L = "clock_hlc_l"
        private const val KEY_HLC_C = "clock_hlc_c"

        internal fun defaultMonotonicMs(): Long {
            val androidMono = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
            return if (androidMono > 0L) androidMono else (System.nanoTime() / 1_000_000L)
        }
    }
}

object SyncClock {

    const val MIN_VALID_APP_EPOCH_MS = 1_577_836_800_000L // 2020-01-01T00:00:00Z
    const val MIN_SANE_EPOCH_MS = 1_735_689_600_000L // 2025-01-01T00:00:00Z
    const val MAX_CALIBRATION_RTT_MS = 3_000L
    const val HTTP_DATE_QUANTIZATION_MS = 500L
    const val ANCHOR_REFRESH_AGE_MS = 5 * 60_000L
    const val ANCHOR_MAX_VALID_AGE_MS = 12 * 60 * 60_000L
    const val WALL_SKEW_THRESHOLD_MS = 5_000L
    const val SEVERE_SKEW_WARNING_MS = 60_000L
    const val MAX_FUTURE_DRIFT_MS = 120_000L
    const val ZOMBIE_OFFLINE_THRESHOLD_MS = 175L * 24 * 60 * 60 * 1000 // < 180d tombstone GC TTL

    private const val NTP_OFFSET_1900_TO_1970_SEC = 2_208_988_800L
    private const val SNTP_HOST = "time.google.com"
    private const val SNTP_PORT = 123

    private val months = mapOf(
        "jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4, "may" to 5, "jun" to 6,
        "jul" to 7, "aug" to 8, "sep" to 9, "oct" to 10, "nov" to 11, "dec" to 12,
    )

    private val instance = MonotonicHybridClock()

    fun isTrustedReferenceHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase() ?: return false
        return h == "api.github.com" || h == "github.com" || h.endsWith(".github.com")
    }

    fun monotonicMs(): Long = instance.monotonicMs()
    fun restoreFromPrefs(prefs: SharedPreferences) = instance.restoreFromPrefs(prefs)
    fun isCalibrated(): Boolean = instance.isCalibrated()
    fun nowUtcMs(): Long = instance.nowUtcMs()
    fun maxAllowedFutureMsOrNull(): Long? = instance.maxAllowedFutureMsOrNull()
    fun skewOffsetMs(): Long = instance.skewOffsetMs()
    fun tick(prefs: SharedPreferences? = null): HlcTimestamp = instance.tick(prefs)
    fun receive(remotePhysicalMs: Long, remoteLogical: Int = 0, prefs: SharedPreferences? = null) =
        instance.receive(remotePhysicalMs, remoteLogical, prefs)

    fun translateWallTimestamp(
        rawLocalTs: Long,
        lastSeenRawTs: Long = 0L,
        lastTranslatedUtcTs: Long = 0L,
    ): Long = instance.translateWallTimestamp(rawLocalTs, lastSeenRawTs, lastTranslatedUtcTs)

    fun updateFromHttpResponse(
        host: String?,
        dateHeader: String?,
        ageHeader: String?,
        sendMonoMs: Long,
        recvMonoMs: Long,
        prefs: SharedPreferences? = null,
    ): Boolean = instance.updateFromHttpResponse(host, dateHeader, ageHeader, sendMonoMs, recvMonoMs, prefs)

    fun clampTimestamp(ts: Long, ceilingMs: Long?): Long =
        if (ceilingMs != null && ts > ceilingMs) ceilingMs else ts

    /**
     * Parses RFC 7231 / RFC 1123 IMF-fixdate headers (`"Thu, 03 Dec 2026 09:00:00 GMT"`)
     * into exact UTC epoch milliseconds without Locale or SimpleDateFormat bugs.
     */
    fun parseHttpDateUtcMs(header: String?): Long? {
        val raw = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val afterComma = raw.substringAfter(',', raw).trim()
        val parts = afterComma.split(Regex("\\s+"))
        if (parts.size < 5) return null

        val day = parts[0].toIntOrNull() ?: return null
        val month = months[parts[1].lowercase()] ?: return null
        val year = parts[2].toIntOrNull() ?: return null
        val hms = parts[3].split(':')
        if (hms.size != 3) return null
        val hour = hms[0].toIntOrNull() ?: return null
        val minute = hms[1].toIntOrNull() ?: return null
        val second = hms[2].toIntOrNull() ?: return null
        val zone = parts[4].uppercase()
        if (zone != "GMT" && zone != "UTC") return null

        if (year < 1970 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..60) {
            return null
        }
        val days = epochDaysFromCivil(year, month, day)
        val clampedSec = second.coerceAtMost(59)
        return ((days * 86_400L) + (hour * 3_600L) + (minute * 60L) + clampedSec) * 1_000L
    }

    /**
     * Converts a proleptic Gregorian civil date to Unix epoch days (Howard Hinnant's algorithm).
     */
    internal fun epochDaysFromCivil(y: Int, m: Int, d: Int): Long {
        var year = y
        if (m <= 2) year -= 1
        val era = (if (year >= 0) year else year - 399) / 400
        val yoe = year - era * 400
        val doy = (153 * (m + if (m > 2) -3 else 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097L + doe - 719_468L
    }

    /**
     * Emergency read-only SNTP (UDP/123) check strictly when an Android TV box fails TLS
     * handshake because its system clock booted in the past (e.g. `1970`). Sends zero secrets.
     */
    fun tryEmergencySntpCalibration(prefs: SharedPreferences? = null): Long? {
        val nowMono = monotonicMs()
        if (instance.lastEmergencyDiagMs > 0L && nowMono - instance.lastEmergencyDiagMs < 30_000L) {
            return null
        }
        instance.noteEmergencyProbeAttempt()

        return try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 2_500
                val packetBytes = ByteArray(48)
                packetBytes[0] = 0x1B // LI=0, Version=3, Mode=3 (client)
                val addr = InetAddress.getByName(SNTP_HOST)
                val sendMono = monotonicMs()
                socket.send(DatagramPacket(packetBytes, packetBytes.size, addr, SNTP_PORT))
                val reply = ByteArray(48)
                val recvPacket = DatagramPacket(reply, reply.size)
                socket.receive(recvPacket)
                val recvMono = monotonicMs()
                val utcMs = decodeSntpTransmitTimestampMs(reply) ?: return null
                val rtt = (recvMono - sendMono).coerceAtLeast(0L)
                if (rtt > MAX_CALIBRATION_RTT_MS || utcMs < MIN_SANE_EPOCH_MS) return null
                instance.anchorFromEpochMs(
                    refUtcAtRecvMs = utcMs + (rtt / 2L),
                    rttMs = rtt,
                    recvMonoMs = recvMono,
                    prefs = prefs,
                )
                utcMs
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun decodeSntpTransmitTimestampMs(packet: ByteArray): Long? {
        if (packet.size < 48) return null
        val mode = packet[0].toInt() and 0x07
        if (mode != 4 && mode != 5) return null
        var sec = 0L
        for (i in 40..43) {
            sec = (sec shl 8) or (packet[i].toLong() and 0xFFL)
        }
        var frac = 0L
        for (i in 44..47) {
            frac = (frac shl 8) or (packet[i].toLong() and 0xFFL)
        }
        if (sec < NTP_OFFSET_1900_TO_1970_SEC) return null
        val unixSec = sec - NTP_OFFSET_1900_TO_1970_SEC
        val fracMs = (frac * 1_000L) ushr 32
        return unixSec * 1_000L + fracMs
    }
}
