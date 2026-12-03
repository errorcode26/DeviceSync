package com.devicesync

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
}
