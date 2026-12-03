package com.devicesync

import android.content.SharedPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress

class SyncProtocolTest {

    @Test
    fun `parses path and query`() {
        val request = SyncProtocol.parseRequestLine("GET /ping?token=1234&mode=host HTTP/1.1")
        assertEquals("GET", request?.method)
        assertEquals("/ping", request?.path)
        assertEquals("1234", request?.query?.get("token"))
        assertEquals("host", request?.query?.get("mode"))
    }

    @Test
    fun `parses path without query`() {
        val request = SyncProtocol.parseRequestLine("GET / HTTP/1.1")
        assertEquals("/", request?.path)
        assertTrue(request?.query?.isEmpty() == true)
    }

    @Test
    fun `rejects malformed request lines`() {
        assertNull(SyncProtocol.parseRequestLine(""))
        assertNull(SyncProtocol.parseRequestLine("GET"))
        assertNull(SyncProtocol.parseRequestLine("GET ping HTTP/1.1"))
    }

    @Test
    fun `response declares exact body length`() {
        val body = "{\"ok\":true}"
        val bytes = SyncProtocol.response(200, "application/json", body)
        val text = bytes.toString(Charsets.UTF_8)

        assertTrue(text.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(text.contains("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n"))
        assertTrue(text.endsWith(body))
    }

    @Test
    fun `json escape handles quotes and backslashes`() {
        assertEquals("a\\\"b\\\\c", SyncProtocol.jsonEscape("a\"b\\c"))
    }

    @Test
    fun `url decode handles escapes and plus`() {
        assertEquals("Pixel 7", SyncProtocol.urlDecode("Pixel+7"))
        assertEquals("a b", SyncProtocol.urlDecode("a%20b"))
        assertEquals("%zz", SyncProtocol.urlDecode("%zz"))
    }

    @Test
    fun `pair request keeps code and device name`() {
        val request = SyncProtocol.parseRequestLine("GET /pair?code=4821&name=Pixel+7 HTTP/1.1")
        assertEquals("/pair", request?.path)
        assertEquals("4821", request?.query?.get("code"))
        assertEquals("Pixel 7", SyncProtocol.urlDecode(request?.query?.get("name").orEmpty()))
    }

    @Test
    fun `manual host uses default port`() {
        assertEquals("192.168.1.50" to 45871, SyncSession.parseHost("192.168.1.50"))
    }

    @Test
    fun `manual host accepts custom port`() {
        assertEquals("192.168.1.50" to 9000, SyncSession.parseHost("192.168.1.50:9000"))
    }

    @Test
    fun `manual host rejects invalid input`() {
        assertNull(SyncSession.parseHost("nope"))
        assertNull(SyncSession.parseHost("999.1.1.1"))
        assertNull(SyncSession.parseHost("192.168.1.50:99999"))
    }

    @Test
    fun `http result prefers server reason over generic status text`() {
        val custom = HttpResult(503, null, "Open the DeviceSync screen on this device")
        assertEquals("Open the DeviceSync screen on this device", custom.reason())

        val fallback = HttpResult(503, null, null)
        assertEquals("The other device closed its sync screen.", fallback.reason())
    }

    @Test
    fun `server ping, pair, header auth, and checksum enforcement work securely`() {
        var pairedName: String? = null
        val server = SyncServer(
            preferredPort = 0,
            deviceName = "LivingRoomTV",
            pairCode = "482913",
            codeExpiresAt = System.currentTimeMillis() + 60_000L,
            onPaired = { name, _ -> pairedName = name },
        )
        assertTrue(server.start())
        try {
            val base = "http://127.0.0.1:${server.port}"
            val ping = SyncHttp.getResult("$base/ping")
            assertTrue(ping.ok)
            assertTrue(ping.body!!.contains("\"app\":\"DeviceSync\""))
            assertTrue(ping.body!!.contains("\"device\":\"LivingRoomTV\""))

            val wrongProto = SyncHttp.getResult("$base/pair?code=482913&name=Phone&protocol=1")
            assertEquals(403, wrongProto.code)
            assertTrue(wrongProto.reason()!!.contains("DeviceSync version"))

            val wrongCode = SyncHttp.getResult("$base/pair?code=999999&name=Phone&protocol=${DeviceSyncPlugin.PROTOCOL_VERSION}")
            assertEquals(403, wrongCode.code)
            assertEquals("wrong code", wrongCode.reason())

            val ok = SyncHttp.getResult("$base/pair?code=482913&name=Pixel+8&protocol=${DeviceSyncPlugin.PROTOCOL_VERSION}")
            assertTrue(ok.ok)
            assertTrue(ok.body!!.contains("token="))
            assertEquals("Pixel 8", pairedName)

            val issuedToken = ok.body!!.lines().first { it.startsWith("token=") }.substringAfter('=')

            val missingSha = SyncHttp.postBytesResult(
                "$base/sync/plugin?name=Test",
                byteArrayOf(1, 2),
                headers = mapOf("Authorization" to "Bearer $issuedToken"),
            )
            assertEquals(400, missingSha.code)
            assertEquals("Missing plugin checksum", missingSha.reason())

            val badSha = SyncHttp.postBytesResult(
                "$base/sync/plugin?name=Test&sha=sha256-deadbeef",
                byteArrayOf(1, 2),
                headers = mapOf("Authorization" to "Bearer $issuedToken"),
            )
            assertEquals(400, badSha.code)
            assertEquals("Hash mismatch", badSha.reason())

            val badBearer = SyncHttp.postBytesResult(
                "$base/sync/plugin?name=Test&sha=sha256-1234",
                byteArrayOf(1, 2),
                headers = mapOf("Authorization" to "Bearer wrongtoken"),
            )
            assertEquals(403, badBearer.code)
            assertEquals("not paired", badBearer.reason())
        } finally {
            server.stop()
        }
    }

    @Test
    fun `isLocalClientAddress accepts private LAN and rejects public IPs`() {
        assertTrue(SyncProtocol.isLocalClientAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(SyncProtocol.isLocalClientAddress(InetAddress.getByName("192.168.1.50")))
        assertTrue(SyncProtocol.isLocalClientAddress(InetAddress.getByName("10.0.0.15")))
        assertTrue(SyncProtocol.isLocalClientAddress(InetAddress.getByName("172.16.4.20")))
        assertTrue(SyncProtocol.isLocalClientAddress(InetAddress.getByName("fc00::1")))
        assertFalse(SyncProtocol.isLocalClientAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(SyncProtocol.isLocalClientAddress(InetAddress.getByName("1.1.1.1")))
        assertFalse(SyncProtocol.isLocalClientAddress(null))
    }

    @Test
    fun `readHttpHeaders rejects floods past max header lines`() {
        val spam = buildString {
            repeat(70) { append("X-Test-$it: val\r\n") }
            append("\r\n")
        }
        assertNull(SyncProtocol.readHttpHeaders(ByteArrayInputStream(spam.toByteArray(Charsets.UTF_8))))

        val valid = "Host: localhost\r\nAuthorization: Bearer abc\r\n\r\n"
        val parsed = SyncProtocol.readHttpHeaders(ByteArrayInputStream(valid.toByteArray(Charsets.UTF_8)))
        assertEquals("Bearer abc", parsed?.get("authorization"))
    }

    @Test
    fun `wildcard discovery beacon omits account and watch stats`() {
        val beacon = Beacon(
            port = 45871,
            name = "LivingRoomTV",
            account = "PrivateProfile",
            accountIndex = 2,
            history = 42,
            bookmarks = 19,
            newestHistory = 1_700_000L,
            newestBookmark = 1_650_000L,
        )
        val wildcard = LanDiscovery.formatBeaconReply(beacon, includeMetadata = false)
        assertEquals("DEVICESYNC!45871|LivingRoomTV", wildcard)
        assertFalse(wildcard.contains("PrivateProfile"))

        val withCode = LanDiscovery.formatBeaconReply(beacon, includeMetadata = true)
        assertTrue(withCode.contains("PrivateProfile"))
        assertTrue(withCode.contains("|42|19|"))
    }

    @Test
    fun `proactive rate-limit headers pause polling before hitting zero quota`() {
        val nowMs = 1_796_000_000_000L
        val healthy = SyncHttp.buildHttpResult(
            code = 304,
            text = null,
            etag = "\"abc\"",
            retryAfterHeader = null,
            remainingHeader = "4980",
            resetHeader = "${(nowMs / 1_000L) + 1_800L}",
            pollIntervalHeader = null,
            oauthScopes = null,
            nowMs = nowMs,
        )
        assertEquals(4980, healthy.rateLimitRemaining)
        assertEquals(0L, healthy.pollIntervalMs)
        assertNull(GitHubRepoStore.computeRateLimitCooldownUntilMs(healthy, nowMs))

        val pollHint = SyncHttp.buildHttpResult(
            code = 304,
            text = null,
            etag = "\"abc\"",
            retryAfterHeader = null,
            remainingHeader = "4980",
            resetHeader = "${(nowMs / 1_000L) + 1_800L}",
            pollIntervalHeader = "60",
            oauthScopes = null,
            nowMs = nowMs,
        )
        assertEquals(60_000L, pollHint.pollIntervalMs)
        assertEquals(nowMs + 60_000L, GitHubRepoStore.computeRateLimitCooldownUntilMs(pollHint, nowMs))

        val lowRemaining = SyncHttp.buildHttpResult(
            code = 200,
            text = "{}",
            etag = null,
            retryAfterHeader = null,
            remainingHeader = "10",
            resetHeader = "${(nowMs / 1_000L) + 900L}",
            pollIntervalHeader = null,
            oauthScopes = null,
            nowMs = nowMs,
        )
        assertEquals(nowMs + 900_000L, GitHubRepoStore.computeRateLimitCooldownUntilMs(lowRemaining, nowMs))

        val throttled = SyncHttp.buildHttpResult(
            code = 429,
            text = null,
            etag = null,
            retryAfterHeader = "45",
            remainingHeader = "0",
            resetHeader = "${(nowMs / 1_000L) + 900L}",
            pollIntervalHeader = null,
            oauthScopes = null,
            nowMs = nowMs,
        )
        assertEquals(45_000L, throttled.retryAfterMs)
        assertEquals(nowMs + 45_000L, GitHubRepoStore.computeRateLimitCooldownUntilMs(throttled, nowMs))
    }

    @Test
    fun `GitHubTrafficGovernor hard-caps background reads and writes and blocks SyncHttp without sockets`() {
        val prefs = MemoryPrefs()
        var now = 1_796_000_000_000L
        val apiUrl = "https://api.github.com/repos/user/cloudstream-devicesync-data/contents/p_0"

        // Rapid deletes/edits within a minute (e.g., 15 writes) succeed smoothly without blocking,
        // while filling the full background read budget (BG_REQUESTS_PER_MIN) hard-stops #41+.
        repeat(15) { i ->
            assertEquals(0L, GitHubTrafficGovernor.tryAcquire(apiUrl, "PUT", prefs = prefs, isBackground = true, nowMs = now + i * 10L))
        }
        val readsLeft = GitHubTrafficGovernor.BG_REQUESTS_PER_MIN - 15
        repeat(readsLeft) { i ->
            assertEquals(0L, GitHubTrafficGovernor.tryAcquire(apiUrl, "GET", prefs = prefs, isBackground = true, nowMs = now + 200L + i))
        }
        val bgBlockedWait = GitHubTrafficGovernor.tryAcquire(apiUrl, "GET", prefs = prefs, isBackground = true, nowMs = now + 1_000L)
        assertTrue(bgBlockedWait >= 5_000L)

        // Manual foreground clicks still have reserved headroom above the background cap up to TOTAL_REQUESTS_PER_MIN.
        val headroom = GitHubTrafficGovernor.TOTAL_REQUESTS_PER_MIN - GitHubTrafficGovernor.BG_REQUESTS_PER_MIN
        repeat(headroom) { i ->
            assertEquals(0L, GitHubTrafficGovernor.tryAcquire(apiUrl, "GET", prefs = prefs, isBackground = false, nowMs = now + 1_100L + i))
        }
        assertTrue(GitHubTrafficGovernor.tryAcquire(apiUrl, "GET", prefs = prefs, isBackground = false, nowMs = now + 1_500L) > 0L)

        // Local LAN/device sync URLs are never throttled by the GitHub governor.
        assertEquals(0L, GitHubTrafficGovernor.tryAcquire("http://192.168.1.50:45871/ping", "GET", prefs = prefs, isBackground = true, nowMs = now + 1_500L))

        // After 1 minute rolls over, test full write budget cap (BG_WRITES_PER_MIN).
        now += 61_000L
        repeat(GitHubTrafficGovernor.BG_WRITES_PER_MIN) { i ->
            assertEquals(0L, GitHubTrafficGovernor.tryAcquire(apiUrl, "PUT", prefs = prefs, isBackground = true, nowMs = now + i * 10L))
        }
        assertTrue(GitHubTrafficGovernor.tryAcquire(apiUrl, "PATCH", prefs = prefs, isBackground = true, nowMs = now + 200L) > 0L)

        // Verify SyncHttp.apiRequest rejects over-cap api.github.com calls synchronously without opening a socket,
        // and marks isLocalThrottle = true so real GitHub rate-limit cooldown / error backoff are not poisoned.
        GitHubTrafficGovernor.clearInMemoryForTest()
        try {
            GitHubTrafficGovernor.withTrafficScope(isBackground = true) {
                repeat(GitHubTrafficGovernor.BG_REQUESTS_PER_MIN) {
                    assertEquals(0L, GitHubTrafficGovernor.tryAcquire(apiUrl, "GET", prefs = null))
                }
                val blocked = SyncHttp.apiRequest(apiUrl, "GET")
                assertEquals(429, blocked.code)
                assertTrue(blocked.isLocalThrottle)
                assertTrue(blocked.retryAfterMs >= 5_000L)
                assertTrue(blocked.error!!.contains("anti-spam guard"))
                assertTrue(GitHubTrafficGovernor.currentLocalThrottleWaitMs() >= 5_000L)
            }
        } finally {
            GitHubTrafficGovernor.clearInMemoryForTest()
        }
    }

    @Test
    fun `GitHubTrafficGovernor persists exponential failure backoff across restarts`() {
        val prefs = MemoryPrefs()
        val t0 = 1_796_000_000_000L

        assertEquals(1, GitHubTrafficGovernor.recordBackgroundFailure(prefs, nowMs = t0))
        assertEquals(60_000L, GitHubTrafficGovernor.currentBackoffStepMs(prefs))
        assertEquals(60_000L, GitHubTrafficGovernor.backgroundBackoffRemainingMs(prefs, nowMs = t0))

        assertEquals(2, GitHubTrafficGovernor.recordBackgroundFailure(prefs, nowMs = t0 + 60_000L))
        assertEquals(300_000L, GitHubTrafficGovernor.currentBackoffStepMs(prefs))
        assertEquals(300_000L, GitHubTrafficGovernor.backgroundBackoffRemainingMs(prefs, nowMs = t0 + 60_000L))

        assertEquals(3, GitHubTrafficGovernor.recordBackgroundFailure(prefs, nowMs = t0 + 360_000L))
        assertEquals(900_000L, GitHubTrafficGovernor.currentBackoffStepMs(prefs))

        GitHubTrafficGovernor.recordBackgroundSuccess(prefs)
        assertEquals(0, GitHubTrafficGovernor.failureCount(prefs))
        assertEquals(0L, GitHubTrafficGovernor.backgroundBackoffRemainingMs(prefs, nowMs = t0 + 360_000L))
    }

    private class MemoryPrefs : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val ops = mutableListOf<() -> Unit>()
            private var wipe = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) ops += { if (value == null) map.remove(key) else map[key] = value } }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) ops += { if (values == null) map.remove(key) else map[key] = values.toSet() } }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) ops += { map[key] = value } }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) ops += { map[key] = value } }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) ops += { map[key] = value } }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) ops += { map[key] = value } }
            override fun remove(key: String?) = apply { if (key != null) ops += { map.remove(key) } }
            override fun clear() = apply { wipe = true; ops.clear() }
            override fun commit(): Boolean {
                if (wipe) map.clear()
                ops.forEach { it() }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
