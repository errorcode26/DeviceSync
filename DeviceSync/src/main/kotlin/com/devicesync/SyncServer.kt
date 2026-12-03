package com.devicesync

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.plugins.PluginManager
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal HTTP server used for pairing and data exchange on the local network.
 * Binds to all interfaces; the app already holds the INTERNET permission.
 */
class SyncServer(
    private val preferredPort: Int = DEFAULT_PORT,
    private val deviceName: String = "android",
    private val pairCode: String? = null,
    private val codeExpiresAt: Long = 0L,
    private val context: Context? = null,
    private val activityProvider: () -> Activity? = { null },
    private val onPaired: ((name: String, address: String) -> Unit)? = null,
    private val onSyncEvent: ((String, Float) -> Unit)? = null,
    private val onSyncResult: ((SyncResult) -> Unit)? = null,
) {

    companion object {
        const val DEFAULT_PORT = 45871
        private const val SOCKET_TIMEOUT_MS = 15_000
        private const val MAX_PAIR_ATTEMPTS = 3
        private const val MAX_SYNC_AUTH_ATTEMPTS = 10
        private const val MAX_BODY_BYTES = 64L * 1024 * 1024
        private const val TOKEN_TTL_MS = 15 * 60_000L
    }

    private val running = AtomicBoolean(false)
    private val failures = ConcurrentHashMap<String, Int>()
    private val authFailures = ConcurrentHashMap<String, Int>()
    private val staged = ConcurrentHashMap<String, File>()
    private val pluginsSentCount = AtomicInteger(0)
    private val pluginsInstalledCount = AtomicInteger(0)

    @Volatile
    private var issuedToken: String? = null

    @Volatile
    private var pairedRemoteIp: String? = null

    @Volatile
    private var tokenExpiresAt: Long = 0L

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val isRunning: Boolean get() = running.get()
    val port: Int get() = serverSocket?.localPort ?: preferredPort

    fun start(): Boolean {
        if (running.get()) return true

        val bound = try {
            ServerSocket(preferredPort)
        } catch (_: Throwable) {
            // Preferred port busy: fall back to an ephemeral one.
            try {
                ServerSocket(0)
            } catch (_: Throwable) {
                return false
            }
        }

        return try {
            serverSocket = bound
            running.set(true)
            acceptThread = Thread({ acceptLoop(bound) }, "DeviceSyncServer").apply {
                isDaemon = true
                start()
            }
            true
        } catch (_: Throwable) {
            running.set(false)
            serverSocket = null
            try {
                bound.close()
            } catch (_: Throwable) {
                // Already closed.
            }
            false
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
            // Already closed.
        }
        serverSocket = null
        acceptThread = null
        issuedToken = null
        pairedRemoteIp = null
        tokenExpiresAt = 0L
        failures.clear()
        authFailures.clear()
        staged.values.forEach { it.delete() }
        staged.clear()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (_: Throwable) {
                break
            }
            Thread({ handle(client) }, "DeviceSyncClient").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            try {
                if (!SyncProtocol.isLocalClientAddress(socket.inetAddress)) {
                    writeResponse(socket, SyncProtocol.response(403, "text/plain", "ERROR\nreason=local network only"))
                    return
                }
                socket.soTimeout = SOCKET_TIMEOUT_MS
                val input = socket.getInputStream()

                val requestLine = SyncProtocol.readHttpLine(input) ?: return
                val headers = SyncProtocol.readHttpHeaders(input) ?: run {
                    writeResponse(socket, SyncProtocol.response(400, "text/plain", "Headers too large"))
                    return
                }

                val length = headers["content-length"]?.toLongOrNull() ?: 0L
                if (length < 0L || length > MAX_BODY_BYTES) {
                    writeResponse(socket, SyncProtocol.response(413, "text/plain", "Payload too large"))
                    return
                }

                val body = if (length > 0L) SyncProtocol.readHttpBytes(input, length.toInt()) else ByteArray(0)

                val remote = socket.inetAddress?.hostAddress ?: "unknown"
                val isLoopback = socket.inetAddress?.isLoopbackAddress == true
                val request = SyncProtocol.parseRequestLine(requestLine)

                val response = when {
                    request == null -> SyncProtocol.response(400, "text/plain", "Bad request")
                    request.path == "/ping" -> SyncProtocol.response(200, "application/json", pingJson())
                    request.path == "/pair" -> handlePair(request, remote)
                    request.path == "/" -> SyncProtocol.response(200, "text/html", statusPage())
                    request.path.startsWith("/sync/") -> handleSync(request, headers, remote, isLoopback, body)
                    else -> SyncProtocol.response(404, "text/plain", "Not found")
                }

                writeResponse(socket, response)
            } catch (_: Throwable) {
                // A dropped client must never take the server down.
            }
        }
    }

    private fun handleSync(
        request: SyncProtocol.Request,
        headers: Map<String, String>,
        remote: String,
        isLoopback: Boolean,
        body: ByteArray,
    ): ByteArray {
        val authFailCount = authFailures.getOrDefault(remote, 0)
        if (authFailCount >= MAX_SYNC_AUTH_ATTEMPTS) {
            return SyncProtocol.response(429, "text/plain", "ERROR\nreason=too many unauthorized requests")
        }

        val token = issuedToken
        val expired = tokenExpiresAt in 1..System.currentTimeMillis()
        val authHeader = headers["authorization"]
        val headerToken = if (authHeader != null && authHeader.startsWith("Bearer ", ignoreCase = true)) {
            authHeader.substring(7).trim()
        } else {
            null
        }
        val candidateToken = headerToken ?: request.query["token"]
        val expectedRemote = pairedRemoteIp
        val originAllowed = if (request.path == "/sync/staged") {
            isLoopback
        } else {
            expectedRemote != null && expectedRemote == remote
        }
        if (token != null && !expired && !originAllowed) {
            return SyncProtocol.response(403, "text/plain", "ERROR\nreason=session bound to another device")
        }
        if (token == null || expired || !SyncProtocol.constantTimeEquals(candidateToken, token)) {
            if (token != null && !expired) {
                authFailures[remote] = authFailCount + 1
            }
            val reason = if (expired) "session expired, pair again" else "not paired"
            return SyncProtocol.response(403, "text/plain", "ERROR\nreason=$reason")
        }
        authFailures.remove(remote)

        return try {
            when {
                request.method == "GET" && request.path == "/sync/manifest" -> {
                    val ctx = context ?: return SyncProtocol.response(500, "text/plain", "No context")
                    val prefs = GitHubAuth.prefs(ctx)
                    SyncClock.restoreFromPrefs(prefs)
                    val ledger = SyncLedger(ctx)
                    val manifest = synchronized(SyncEngine.stateLock) {
                        SyncEngine.prepareLocal(ledger)
                        SyncEngine.stampLocalHlc(SyncData.manifest(deviceName, ledger), prefs)
                    }
                    SyncProtocol.response(200, "text/plain", SyncWire.encode(manifest))
                }

                request.method == "POST" && request.path == "/sync/apply" -> {
                    val ctx = context ?: return SyncProtocol.response(500, "text/plain", "No context")
                    val ledger = SyncLedger(ctx)
                    val scope = SyncScope.fromQuery { request.query[it] }
                    onSyncEvent?.invoke("Receiving data...", 0.6f)
                    val (applyResult, payload) = SyncEngine.applyIncoming(
                        ctx,
                        body.toString(Charsets.UTF_8),
                        scope,
                        ledger,
                        deviceName,
                        onSyncEvent ?: { _, _ -> },
                    )
                    val sent = pluginsSentCount.getAndSet(0)
                    val installed = pluginsInstalledCount.getAndSet(0)
                    val result = applyResult.copy(
                        pluginsInstalled = installed,
                        pluginsSent = sent,
                    )
                    onSyncResult?.invoke(result)
                    if (result.ok) SyncProtocol.response(200, "text/plain", payload)
                    else SyncProtocol.response(
                        400,
                        "text/plain",
                        "ERROR\nreason=${SyncProtocol.escapeReason(result.message ?: "apply failed")}",
                    )
                }

                request.method == "GET" && request.path == "/sync/plugin" -> servePlugin(request)
                request.method == "POST" && request.path == "/sync/plugin" -> receivePlugin(request, body)
                request.method == "GET" && request.path == "/sync/staged" -> serveStaged(request)

                else -> SyncProtocol.response(404, "text/plain", "Not found")
            }
        } catch (t: Throwable) {
            pluginsSentCount.set(0)
            pluginsInstalledCount.set(0)
            onSyncResult?.invoke(SyncResult(ok = false, message = t.message ?: "Sync failed"))
            SyncProtocol.response(
                500,
                "text/plain",
                "ERROR\nreason=${SyncProtocol.escapeReason(t.message ?: "sync failed")}",
            )
        }
    }

    private fun servePlugin(request: SyncProtocol.Request): ByteArray {
        val name = SyncProtocol.urlDecode(request.query["name"].orEmpty())
        if (name.isBlank()) {
            return SyncProtocol.response(400, "text/plain", "ERROR\nreason=Missing plugin name")
        }

        val file = PluginRepoStore.pluginFileFor(name)
            ?: return SyncProtocol.response(404, "text/plain", "ERROR\nreason=Plugin not found")

        onSyncEvent?.invoke("Sending $name...", 0.25f)
        pluginsSentCount.incrementAndGet()
        return SyncProtocol.responseBytes(200, "application/octet-stream", file.readBytes())
    }

    private fun receivePlugin(request: SyncProtocol.Request, body: ByteArray): ByteArray {
        if (body.isEmpty()) return SyncProtocol.response(400, "text/plain", "ERROR\nreason=Empty plugin")

        val name = SyncProtocol.urlDecode(request.query["name"].orEmpty())
        if (name.isBlank()) {
            return SyncProtocol.response(400, "text/plain", "ERROR\nreason=Missing plugin name")
        }

        val expected = request.query["sha"]?.takeIf { it.isNotBlank() }
            ?: return SyncProtocol.response(400, "text/plain", "ERROR\nreason=Missing plugin checksum")
        if (expected != PluginRepoStore.sha256(body)) {
            return SyncProtocol.response(400, "text/plain", "ERROR\nreason=Hash mismatch")
        }

        val ctx = context ?: return SyncProtocol.response(500, "text/plain", "No context")
        val activity = activityProvider()
            ?: return SyncProtocol.response(
                503,
                "text/plain",
                "ERROR\nreason=Open the DeviceSync screen on this device",
            )

        val repo = SyncProtocol.urlDecode(request.query["repo"].orEmpty())
            .trim()
            .takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            ?: "https://devicesync.invalid"

        val id = UUID.randomUUID().toString().replace("-", "")
        val file = File(ctx.cacheDir, "devicesync-push-$id.cs3")
        file.writeBytes(body)
        staged[id] = file

        onSyncEvent?.invoke("Installing $name...", 0.45f)
        return try {
            val url = "http://127.0.0.1:$port/sync/staged?token=$issuedToken&id=$id"
            val ok = runBlocking {
                PluginManager.downloadPlugin(activity, url, expected, name, repo, true)
            }
            if (ok) {
                pluginsInstalledCount.incrementAndGet()
                SyncProtocol.response(200, "text/plain", "OK")
            } else {
                SyncProtocol.response(500, "text/plain", "ERROR\nreason=Could not install $name")
            }
        } catch (t: Throwable) {
            val msg = SyncProtocol.escapeReason(t.message ?: "install error")
            SyncProtocol.response(500, "text/plain", "ERROR\nreason=$msg")
        } finally {
            staged.remove(id)
            file.delete()
        }
    }

    private fun serveStaged(request: SyncProtocol.Request): ByteArray {
        val id = request.query["id"].orEmpty()
        val file = staged[id] ?: return SyncProtocol.response(404, "text/plain", "Not found")
        return SyncProtocol.responseBytes(200, "application/octet-stream", file.readBytes())
    }

    private fun handlePair(request: SyncProtocol.Request, remote: String): ByteArray {
        val expected = pairCode
            ?: return SyncProtocol.response(403, "text/plain", "ERROR\nreason=pairing disabled")

        val boundIp = pairedRemoteIp
        if (boundIp != null && boundIp != remote) {
            return SyncProtocol.response(403, "text/plain", "ERROR\nreason=already paired with another device")
        }

        if (request.query["protocol"]?.toIntOrNull() != DeviceSyncPlugin.PROTOCOL_VERSION) {
            return SyncProtocol.response(
                403,
                "text/plain",
                "ERROR\nreason=both devices need DeviceSync version ${DeviceSyncPlugin.PROTOCOL_VERSION}",
            )
        }

        if (codeExpiresAt in 1..System.currentTimeMillis()) {
            return SyncProtocol.response(403, "text/plain", "ERROR\nreason=code expired")
        }

        val attempts = failures.getOrDefault(remote, 0)
        if (attempts >= MAX_PAIR_ATTEMPTS) {
            return SyncProtocol.response(429, "text/plain", "ERROR\nreason=too many attempts")
        }

        if (!SyncProtocol.constantTimeEquals(request.query["code"], expected)) {
            failures[remote] = attempts + 1
            return SyncProtocol.response(403, "text/plain", "ERROR\nreason=wrong code")
        }
        failures.remove(remote)
        authFailures.remove(remote)
        pairedRemoteIp = remote

        val token = issuedToken ?: SyncSession.newToken().also {
            issuedToken = it
            tokenExpiresAt = System.currentTimeMillis() + TOKEN_TTL_MS
        }
        val guestName = SyncProtocol.urlDecode(request.query["name"].orEmpty())
            .trim()
            .take(64)
            .ifBlank { remote }

        onPaired?.invoke(guestName, remote)

        val body = buildString {
            append("OK\n")
            append("token=").append(token).append('\n')
            append("device=").append(deviceName).append('\n')
            append("port=").append(port).append('\n')
            append("protocol=").append(DeviceSyncPlugin.PROTOCOL_VERSION).append('\n')
        }
        return SyncProtocol.response(200, "text/plain", body)
    }

    private fun pingJson(): String = buildString {
        append('{')
        append("\"app\":\"DeviceSync\",")
        append("\"protocol\":").append(DeviceSyncPlugin.PROTOCOL_VERSION).append(',')
        append("\"device\":\"").append(SyncProtocol.jsonEscape(deviceName)).append("\",")
        append("\"port\":").append(port)
        append('}')
    }

    private fun statusPage(): String = """
        <!doctype html>
        <html>
        <head><meta name="viewport" content="width=device-width,initial-scale=1"><title>Device Sync</title></head>
        <body style="font-family:sans-serif;padding:24px">
        <h2>Device Sync is running</h2>
        <p>Device: ${htmlEscape(deviceName)}</p>
        <p>Port: $port</p>
        </body>
        </html>
    """.trimIndent()

    private fun htmlEscape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun writeResponse(socket: Socket, payload: ByteArray) {
        socket.getOutputStream().apply {
            write(payload)
            flush()
        }
    }
}
