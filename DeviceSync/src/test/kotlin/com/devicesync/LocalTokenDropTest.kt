package com.devicesync

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LocalTokenDropTest {

    @Test
    fun `extractToken parses form urlencoded and json payloads`() {
        assertEquals(
            "pat_sample_123+abc",
            LocalTokenDropServer.extractToken(
                "application/x-www-form-urlencoded",
                "unused=1&token=%20pat_sample_123%2Babc%20",
            ),
        )
        assertEquals(
            "pat_json_456",
            LocalTokenDropServer.extractToken(
                "application/json",
                """{"token":"  pat_json_456  "}""",
            ),
        )
        assertEquals("", LocalTokenDropServer.extractToken("text/plain", "hello=world"))
    }

    @Test
    fun `start returns null when no lan ip exists`() {
        val server = LocalTokenDropServer(
            deviceName = "Living Room TV",
            hostProvider = { null },
            onValidateToken = { GitHubSync.AuthPollResult.Failed("unused") },
        )
        assertNull(server.start())
        assertFalse(server.isRunning)
    }

    @Test
    fun `serves helper page, retries on bad token, accepts valid token and stops`() {
        val acceptedLatch = CountDownLatch(1)
        var acceptedUser: String? = null
        var rejectedReason: String? = null

        val server = LocalTokenDropServer(
            deviceName = "Bob's <TV>",
            hostProvider = { "127.0.0.1" },
            onValidateToken = { token ->
                if (token == "valid_pat_sample") {
                    GitHubSync.AuthPollResult.Authorized("octocat", token)
                } else {
                    GitHubSync.AuthPollResult.Failed("Invalid GitHub token.")
                }
            },
            onAccepted = { auth ->
                acceptedUser = auth.username
                acceptedLatch.countDown()
            },
            onRejected = { reason ->
                rejectedReason = reason
            },
        )

        val dropUrl = server.start()
        try {
            assertNotNull(dropUrl)
            assertTrue(server.isRunning)

            // Wrong secret path must return 404 without rendering the submission form.
            val wrongRes = http("GET", "http://127.0.0.1:${server.port}/wrongpath")
            assertEquals(404, wrongRes.first)
            assertFalse(wrongRes.second.contains("<form"))

            // Valid secret path serves escaped helper page with paste-first UI, fine-grained option, and QR size fits v10.
            assertTrue(QrCode.encode(dropUrl!!).size > 0)
            val getRes = http("GET", dropUrl)
            assertEquals(200, getRes.first)
            assertTrue(getRes.second.contains("Bob&#39;s &lt;TV&gt;"))
            assertTrue(getRes.second.contains("PASTE SAVED TOKEN"))
            assertTrue(getRes.second.contains("https://github.com/settings/personal-access-tokens/new"))
            assertTrue(getRes.second.contains("https://github.com/settings/tokens/new"))
            assertTrue(getRes.second.contains("https://github.com/settings/tokens"))
            assertTrue(getRes.second.contains("save it in Notes or a password manager"))
            assertTrue(getRes.second.contains("<form method=\"post\" action=\"/${server.secret}\""))

            // Bad token keeps the server running so the user can retry from their phone.
            val badPost = http(
                "POST",
                dropUrl,
                "token=bad_pat_value",
                "application/x-www-form-urlencoded",
            )
            assertEquals(400, badPost.first)
            assertTrue(badPost.second.contains("Invalid GitHub token."))
            assertTrue(badPost.second.contains("<form"))
            assertEquals("Invalid GitHub token.", rejectedReason)
            assertTrue(server.isRunning)

            // Valid token succeeds, delivers callback, and stops the server.
            val okPost = http(
                "POST",
                dropUrl,
                "token=%20valid_pat_sample%0A",
                "application/x-www-form-urlencoded",
            )
            assertEquals(200, okPost.first)
            assertTrue(okPost.second.contains("@octocat"))
            assertTrue(acceptedLatch.await(2, TimeUnit.SECONDS))
            assertEquals("octocat", acceptedUser)
            assertFalse(server.isRunning)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `rejects oversized payload and expired session`() {
        val server = LocalTokenDropServer(
            deviceName = "TV",
            hostProvider = { "127.0.0.1" },
            ttlMs = -1_000L,
            onValidateToken = { GitHubSync.AuthPollResult.Failed("nope") },
        )
        val dropUrl = server.start()!!
        try {
            val expiredRes = http("GET", dropUrl)
            assertEquals(410, expiredRes.first)
            assertTrue(expiredRes.second.contains("QR link expired"))
            Thread.sleep(50)
            assertFalse(server.isRunning)
        } finally {
            server.stop()
        }

        val liveServer = LocalTokenDropServer(
            deviceName = "TV",
            hostProvider = { "127.0.0.1" },
            onValidateToken = { GitHubSync.AuthPollResult.Failed("nope") },
        )
        val liveUrl = liveServer.start()!!
        try {
            val huge = "token=" + "a".repeat(10_000)
            val hugeRes = http("POST", liveUrl, huge, "application/x-www-form-urlencoded")
            assertEquals(413, hugeRes.first)
            assertTrue(liveServer.isRunning)
        } finally {
            liveServer.stop()
        }
    }

    @Test
    fun `extractToken unmasks fragment-padded cipher and enforces attempt lockout`() {
        val pad = ByteArray(108) { ((it * 37 + 11) and 0xFF).toByte() }
        val samplePat = "github_pat_11ABCDEFG_0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val patBytes = samplePat.toByteArray(Charsets.UTF_8)
        val cipherHex = buildString(patBytes.size * 2) {
            patBytes.forEachIndexed { idx, b ->
                val x = (b.toInt() and 0xFF) xor (pad[idx % pad.size].toInt() and 0xFF)
                append(x.toString(16).padStart(2, '0'))
            }
        }
        assertEquals(
            samplePat,
            LocalTokenDropServer.extractToken(
                "application/x-www-form-urlencoded",
                "cipher=$cipherHex",
                maskPad = pad,
            ),
        )
        assertNull(LocalTokenDropServer.unmaskHex("zz", pad))

        val server = LocalTokenDropServer(
            deviceName = "TV",
            hostProvider = { "127.0.0.1" },
            onValidateToken = { GitHubSync.AuthPollResult.Failed("Invalid GitHub token.") },
        )
        val url = server.start()!!
        try {
            repeat(4) {
                val res = http("POST", url, "token=bad_$it", "application/x-www-form-urlencoded")
                assertEquals(400, res.first)
                assertTrue(server.isRunning)
            }
            val fifth = http("POST", url, "token=bad_final", "application/x-www-form-urlencoded")
            assertEquals(429, fifth.first)
            Thread.sleep(50)
            assertFalse(server.isRunning)
        } finally {
            server.stop()
        }
    }

    private fun http(
        method: String,
        url: String,
        body: String? = null,
        contentType: String? = null,
    ): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 2_000
        conn.readTimeout = 2_000
        conn.requestMethod = method
        if (body != null) {
            conn.doOutput = true
            if (contentType != null) conn.setRequestProperty("Content-Type", contentType)
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to text
    }
}
