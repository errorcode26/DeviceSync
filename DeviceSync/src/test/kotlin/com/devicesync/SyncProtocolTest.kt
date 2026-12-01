package com.devicesync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
    fun `server ping and pair enforce protocol and pair code`() {
        var pairedName: String? = null
        val server = SyncServer(
            preferredPort = 0,
            deviceName = "LivingRoomTV",
            pairCode = "4321",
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

            val wrongProto = SyncHttp.getResult("$base/pair?code=4321&name=Phone&protocol=1")
            assertEquals(403, wrongProto.code)
            assertTrue(wrongProto.reason()!!.contains("DeviceSync version"))

            val wrongCode = SyncHttp.getResult("$base/pair?code=9999&name=Phone&protocol=${DeviceSyncPlugin.PROTOCOL_VERSION}")
            assertEquals(403, wrongCode.code)
            assertEquals("wrong code", wrongCode.reason())

            val ok = SyncHttp.getResult("$base/pair?code=4321&name=Pixel+8&protocol=${DeviceSyncPlugin.PROTOCOL_VERSION}")
            assertTrue(ok.ok)
            assertTrue(ok.body!!.contains("token="))
            assertEquals("Pixel 8", pairedName)

            val postResult = SyncHttp.postBytesResult("$base/sync/plugin?token=bad&name=Test", byteArrayOf(1, 2))
            assertEquals(403, postResult.code)
            assertEquals("not paired", postResult.reason())
        } finally {
            server.stop()
        }
    }
}
