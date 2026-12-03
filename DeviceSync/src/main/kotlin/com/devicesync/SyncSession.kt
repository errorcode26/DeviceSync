package com.devicesync

import android.app.Activity
import android.os.Build
import com.lagradost.cloudstream3.utils.DataStoreHelper
import java.net.URLEncoder
import java.security.SecureRandom

/**
 * Holds the current pairing state. Either side can host or join; the role only
 * describes the current session, not the device.
 */
object SyncSession {

    enum class Role { NONE, HOST, GUEST }

    const val PAIR_CODE_LENGTH = 6
    private const val CODE_TTL_MS = 120_000L
    private const val TOKEN_TTL_MS = 15 * 60_000L
    private const val BEACON_CACHE_MS = 3_000L
    private val secureRandom = SecureRandom()

    @Volatile
    var role: Role = Role.NONE
        private set

    @Volatile
    var code: String? = null
        private set

    @Volatile
    var token: String? = null
        private set

    @Volatile
    var peerName: String? = null
        private set

    @Volatile
    var peerAddress: String? = null
        private set

    @Volatile
    var peerPort: Int = 0
        private set

    @Volatile
    var peerHost: LanDiscovery.HostInfo? = null
        private set

    @Volatile
    var syncing: Boolean = false
        private set

    @Volatile
    var syncStatus: String = ""
        private set

    @Volatile
    var progress: Float = 0f
        private set

    @Volatile
    var lastResult: SyncResult? = null
        private set

    /** Scope for the next sync. The dialog writes this before starting. */
    @Volatile
    var scope: SyncScope = SyncScope.ALL

    @Volatile
    private var tokenExpiresAt: Long = 0L

    @Volatile
    private var expiresAt: Long = 0L

    @Volatile
    private var beaconCache: Beacon? = null

    @Volatile
    private var beaconCacheAt: Long = 0L

    private var server: SyncServer? = null
    private var responder: DiscoveryResponder? = null

    @Volatile
    var customDeviceName: String? = null

    val modelName: String
        get() = Build.MODEL?.takeIf { it.isNotBlank() } ?: "android"

    val deviceName: String
        get() = customDeviceName?.trim()?.takeIf { it.isNotBlank() } ?: modelName

    val isHosting: Boolean
        get() = role == Role.HOST && server?.isRunning == true

    val hostPort: Int
        get() = server?.port ?: 0

    /** LAN address shown on the hosting screen so the other device can connect manually. */
    val hostAddress: String?
        get() = LanScan.localAddress()

    val codeExpired: Boolean
        get() = expiresAt > 0L && System.currentTimeMillis() > expiresAt

    val codeRemainingSeconds: Int
        get() {
            if (expiresAt <= 0L) return 0
            return ((expiresAt - System.currentTimeMillis()).coerceAtLeast(0L) / 1000L).toInt()
        }

    val tokenExpired: Boolean
        get() = tokenExpiresAt > 0L && System.currentTimeMillis() > tokenExpiresAt

    /** Starts hosting and returns the 6-digit code, or null when the port is unavailable. */
    fun host(): String? {
        stop()

        val newCode = (100_000 + secureRandom.nextInt(900_000)).toString()
        val expiry = System.currentTimeMillis() + CODE_TTL_MS

        val created = SyncServer(
            deviceName = deviceName,
            pairCode = newCode,
            codeExpiresAt = expiry,
            context = DeviceSyncPlugin.appContext,
            activityProvider = {
                DeviceSyncPlugin.currentActivity?.takeIf { !it.isDestroyed }
            },
            onPaired = { name, address ->
                peerName = name
                peerAddress = address
                role = Role.HOST
            },
            onSyncEvent = { message, fraction ->
                if (!syncing) lastResult = null
                syncing = true
                syncStatus = message
                progress = fraction
            },
            onSyncResult = { result ->
                syncing = false
                lastResult = result
                syncStatus = result.summary()
                progress = 1f
                DeviceSyncPlugin.currentActivity?.let { activity ->
                    if (result.ok && result.localChangeCount > 0) {
                        activity.runOnUiThread {
                            AutoSync.suppressChanges { SyncData.refreshApp(result) }
                        }
                    }
                }
            },
        )

        if (!created.start()) return null

        server = created
        responder = DiscoveryResponder(newCode) { currentBeacon(created.port) }.also { it.start() }

        code = newCode
        expiresAt = expiry
        role = Role.HOST
        return newCode
    }

    fun stop() {
        responder?.stop()
        responder = null
        server?.stop()
        server = null

        role = Role.NONE
        code = null
        token = null
        peerName = null
        peerAddress = null
        peerPort = 0
        peerHost = null
        expiresAt = 0L
        tokenExpiresAt = 0L
        syncing = false
        syncStatus = ""
        progress = 0f
        lastResult = null
        beaconCache = null
        beaconCacheAt = 0L
    }

    sealed class JoinResult {
        data class Success(val name: String, val address: String) : JoinResult()
        data class Failure(val reason: String) : JoinResult()
    }

    /**
     * Connects to a specific device when [selected] is set, otherwise falls back
     * to code discovery, a /24 scan, and finally a manually entered address.
     */
    fun join(
        code: String,
        manualHost: String? = null,
        selected: LanDiscovery.HostInfo? = null,
        onProgress: (String) -> Unit = {},
    ): JoinResult {
        if (!code.matches(Regex("\\d{$PAIR_CODE_LENGTH}"))) {
            return JoinResult.Failure("Enter exactly $PAIR_CODE_LENGTH digits.")
        }

        val targets: List<Pair<String, Int>> = when {
            selected != null -> listOf(selected.address to selected.port)
            manualHost != null -> {
                val parsed = parseHost(manualHost)
                    ?: return JoinResult.Failure("Enter a valid address, for example 192.168.1.50")
                listOf(parsed)
            }

            else -> {
                onProgress("Looking for the device...")
                val viaBroadcast = LanDiscovery.probe(code)?.let { listOf(it.address to it.port) }
                if (viaBroadcast != null) {
                    viaBroadcast
                } else {
                    onProgress("Scanning the network...")
                    LanScan.findHosts(SyncServer.DEFAULT_PORT)
                        .filter { LanScan.isDeviceSync(it, SyncServer.DEFAULT_PORT) }
                        .map { it to SyncServer.DEFAULT_PORT }
                }
            }
        }

        if (targets.isEmpty()) {
            return JoinResult.Failure(
                "No device found. Check the code and that both devices are on the same network."
            )
        }

        var lastReason: String? = null
        for ((host, port) in targets) {
            val encodedName = URLEncoder.encode(deviceName, "UTF-8")
            val response = SyncHttp.getResult(
                "http://$host:$port/pair?code=$code&name=$encodedName" +
                    "&protocol=${DeviceSyncPlugin.PROTOCOL_VERSION}",
                3_000,
            )
            if (!response.ok) {
                lastReason = response.reason()
                continue
            }

            val body = response.body ?: continue
            if (body.lineValue("protocol")?.toIntOrNull() != DeviceSyncPlugin.PROTOCOL_VERSION) {
                lastReason = "The other device is running a different DeviceSync version. " +
                    "Update both devices, then try again."
                continue
            }
            val receivedToken = body.lineValue("token") ?: continue

            role = Role.GUEST
            token = receivedToken
            tokenExpiresAt = System.currentTimeMillis() + TOKEN_TTL_MS
            peerName = body.lineValue("device") ?: host
            peerAddress = host
            peerPort = port
            peerHost = selected
            this.code = code

            return JoinResult.Success(peerName ?: host, host)
        }

        return JoinResult.Failure(
            lastReason ?: "No device accepted the code. Check the code and try again."
        )
    }

    /** Asks the host what it currently has. */
    fun fetchPeerManifest(): SyncPayload? {
        val host = peerAddress ?: return null
        val sessionToken = token ?: return null
        val result = SyncHttp.getResult(
            url = "http://$host:$peerPort/sync/manifest",
            timeoutMs = 8_000,
            headers = mapOf("Authorization" to "Bearer $sessionToken"),
        )
        val text = result.body ?: return null
        return SyncWire.decode(text)
    }

    /** Asks the host what it currently has, for the pre-sync summary. */
    fun fetchPeerInventory(): DeviceInventory? {
        val payload = fetchPeerManifest() ?: return null
        return DeviceInventory(
            history = payload.historyCount,
            bookmarks = payload.bookmarkCount,
            plugins = payload.plugins.size,
            watched = payload.watchedCount,
        )
    }

    /** Runs the whole transfer on a background thread and reports back on the UI thread. */
    fun startGuestSync(
        activity: Activity,
        selected: SyncScope,
        onSyncProgress: (String, Float) -> Unit = { _, _ -> },
        onFinished: (SyncResult) -> Unit,
    ) {
        if (syncing) return

        val host = peerAddress
        val sessionToken = token
        if (host == null || sessionToken == null) {
            onFinished(SyncResult(ok = false, message = "Not connected to a device."))
            return
        }

        scope = selected
        syncing = true
        lastResult = null
        syncStatus = "Starting..."
        progress = 0f

        Thread {
            val result = try {
                SyncEngine.syncAsGuest(
                    activity = activity,
                    host = host,
                    port = peerPort,
                    token = sessionToken,
                    scope = selected,
                    ledger = SyncLedger(activity),
                    deviceName = deviceName,
                    onProgress = { message, fraction ->
                        syncStatus = message
                        progress = fraction
                        onSyncProgress(message, fraction)
                    },
                )
            } catch (t: Throwable) {
                SyncResult(ok = false, message = t.message ?: "Sync failed")
            }

            syncing = false
            lastResult = result
            syncStatus = result.summary()
            progress = 1f

            activity.runOnUiThread {
                if (result.ok && result.localChangeCount > 0) {
                    AutoSync.suppressChanges { SyncData.refreshApp(result) }
                }
                onFinished(result)
            }
        }.apply { isDaemon = true }.start()
    }

    /** Accepts `192.168.1.50` or `192.168.1.50:45871`. */
    fun parseHost(value: String): Pair<String, Int>? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null

        val host = trimmed.substringBefore(':')
        val port = if (trimmed.contains(':')) {
            trimmed.substringAfter(':').toIntOrNull() ?: return null
        } else {
            SyncServer.DEFAULT_PORT
        }
        if (port !in 1..65535) return null

        val octets = host.split('.')
        if (octets.size != 4) return null
        for (octet in octets) {
            val number = octet.toIntOrNull() ?: return null
            if (number !in 0..255) return null
        }

        return host to port
    }

    private fun String.lineValue(key: String): String? =
        lines().firstOrNull { it.startsWith("$key=") }?.substringAfter('=')?.trim()

    /** Cached so discovery probes do not re-read the whole history each time. */
    private fun currentBeacon(port: Int): Beacon {
        val now = System.currentTimeMillis()
        val cached = beaconCache
        if (cached != null && now - beaconCacheAt < BEACON_CACHE_MS) {
            return cached.copy(port = port)
        }

        val inventory = SyncData.inventory()
        val beacon = Beacon(
            port = port,
            name = deviceName,
            account = SyncData.currentAccountName(),
            accountIndex = DataStoreHelper.selectedKeyIndex,
            history = inventory.history,
            bookmarks = inventory.bookmarks,
            newestHistory = SyncData.newestHistoryTime(),
            newestBookmark = SyncData.newestBookmarkTime(),
        )

        beaconCache = beacon
        beaconCacheAt = now
        return beacon
    }

    fun newToken(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
