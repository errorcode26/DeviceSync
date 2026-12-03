package com.devicesync

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** What a hosting device advertises on the local network. */
data class Beacon(
    val port: Int,
    val name: String,
    val account: String,
    val accountIndex: Int,
    val history: Int,
    val bookmarks: Int,
    val newestHistory: Long,
    val newestBookmark: Long,
)

/**
 * UDP broadcast discovery. A host answers both a code-specific probe and a
 * wildcard probe, so the joining device can either jump straight to a known
 * code or show a list of devices to pick from.
 */
object LanDiscovery {

    const val DISCOVERY_PORT = 45872

    private const val PROBE_PREFIX = "DEVICESYNC?"
    private const val REPLY_PREFIX = "DEVICESYNC!"
    private const val WILDCARD = "*"

    data class HostInfo(
        val address: String,
        val port: Int,
        val name: String,
        val account: String = "",
        val accountIndex: Int = -1,
        val history: Int = 0,
        val bookmarks: Int = 0,
        val newestHistory: Long = 0L,
        val newestBookmark: Long = 0L,
    ) {
        val inventory: DeviceInventory
            get() = DeviceInventory(history = history, bookmarks = bookmarks, plugins = 0)
    }

    /** Lists every hosting device on this network. */
    fun discover(timeoutMs: Int = 3_000): List<HostInfo> {
        val found = LinkedHashMap<String, HostInfo>()
        queryLan(
            queryCode = WILDCARD,
            timeoutMs = timeoutMs,
            socketTimeoutMs = 300,
            rebroadcastIntervalMs = 700L,
        ) { host ->
            found[host.address] = host
            false
        }
        return found.values.sortedBy { it.name.lowercase() }
    }

    fun probe(code: String, timeoutMs: Int = 3_000): HostInfo? {
        var matched: HostInfo? = null
        queryLan(
            queryCode = code,
            timeoutMs = timeoutMs,
            socketTimeoutMs = 500,
            rebroadcastIntervalMs = Long.MAX_VALUE,
        ) { host ->
            matched = host
            true
        }
        return matched
    }

    private fun queryLan(
        queryCode: String,
        timeoutMs: Int,
        socketTimeoutMs: Int,
        rebroadcastIntervalMs: Long,
        onHost: (HostInfo) -> Boolean,
    ) {
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = socketTimeoutMs

                val payload = "$PROBE_PREFIX$queryCode".toByteArray(Charsets.UTF_8)
                val deadline = System.currentTimeMillis() + timeoutMs
                var lastSend = 0L

                while (System.currentTimeMillis() < deadline) {
                    val now = System.currentTimeMillis()
                    if (lastSend == 0L || (rebroadcastIntervalMs < Long.MAX_VALUE && now - lastSend > rebroadcastIntervalMs)) {
                        broadcastAddresses().forEach { address ->
                            try {
                                socket.send(DatagramPacket(payload, payload.size, address, DISCOVERY_PORT))
                            } catch (_: IOException) {
                                // Try next subnet broadcast address.
                            }
                        }
                        lastSend = System.currentTimeMillis()
                    }

                    try {
                        val buffer = ByteArray(512)
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val host = parseReply(packet) ?: continue
                        if (onHost(host)) return
                    } catch (_: SocketTimeoutException) {
                        // Continue waiting until deadline.
                    }
                }
            }
        } catch (_: IOException) {
            // Network unavailable or UDP broadcast blocked.
        }
    }

    private fun parseReply(packet: DatagramPacket): HostInfo? {
        val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
        if (!text.startsWith(REPLY_PREFIX)) return null

        val parts = text.removePrefix(REPLY_PREFIX).split('|')
        val port = parts.getOrNull(0)?.toIntOrNull() ?: return null
        if (port <= 0) return null

        val address = packet.address?.hostAddress ?: return null
        return HostInfo(
            address = address,
            port = port,
            name = SyncWire.unescape(parts.getOrNull(1) ?: "device"),
            account = SyncWire.unescape(parts.getOrNull(2).orEmpty()),
            accountIndex = parts.getOrNull(3)?.toIntOrNull() ?: -1,
            history = parts.getOrNull(4)?.toIntOrNull() ?: 0,
            bookmarks = parts.getOrNull(5)?.toIntOrNull() ?: 0,
            newestHistory = parts.getOrNull(6)?.toLongOrNull() ?: 0L,
            newestBookmark = parts.getOrNull(7)?.toLongOrNull() ?: 0L,
        )
    }

    internal fun formatBeaconReply(info: Beacon, includeMetadata: Boolean): String = buildString {
        append(REPLY_PREFIX).append(info.port)
        append('|').append(SyncWire.escape(info.name))
        if (includeMetadata) {
            append('|').append(SyncWire.escape(info.account))
            append('|').append(info.accountIndex)
            append('|').append(info.history)
            append('|').append(info.bookmarks)
            append('|').append(info.newestHistory)
            append('|').append(info.newestBookmark)
        }
    }

    internal fun broadcastAddresses(): List<InetAddress> {
        val addresses = mutableListOf<InetAddress>()

        try {
            addresses.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: IOException) {
            // Global broadcast unavailable.
        }

        try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<java.net.Inet4Address>()
                .filter { it.isSiteLocalAddress }
                .forEach { local ->
                    val octets = local.address
                    val broadcast = byteArrayOf(octets[0], octets[1], octets[2], -1)
                    addresses.add(InetAddress.getByAddress(broadcast))
                }
        } catch (_: IOException) {
            // No interfaces available.
        }

        return addresses.distinctBy { it.hostAddress }
    }
}

/** Answers discovery probes while a host session is active. */
class DiscoveryResponder(
    private val code: String,
    private val beacon: () -> Beacon,
) {

    private val running = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    fun start() {
        if (running.get()) return

        val bound = try {
            DatagramSocket(LanDiscovery.DISCOVERY_PORT)
        } catch (_: IOException) {
            return
        }

        bound.soTimeout = 500
        socket = bound
        running.set(true)
        thread = Thread({ loop(bound) }, "DeviceSyncDiscovery").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
        thread = null
    }

    private fun loop(socket: DatagramSocket) {
        while (running.get()) {
            try {
                val buffer = ByteArray(256)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)

                if (!SyncProtocol.isLocalClientAddress(packet.address)) continue
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                val isCodeProbe = SyncProtocol.constantTimeEquals(text, "DEVICESYNC?$code")
                val isListProbe = text == "DEVICESYNC?*"
                if (!isCodeProbe && !isListProbe) continue

                val info = beacon()
                // Only disclose device name and port on unauthenticated wildcard scans;
                // profile identity and item counts require knowing the pairing code.
                val reply = LanDiscovery.formatBeaconReply(info, includeMetadata = isCodeProbe)

                val bytes = reply.toByteArray(Charsets.UTF_8)
                socket.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
            } catch (_: SocketTimeoutException) {
                // Loop again.
            } catch (_: IOException) {
                break
            }
        }
    }
}
