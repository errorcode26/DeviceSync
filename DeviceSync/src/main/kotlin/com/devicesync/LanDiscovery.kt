package com.devicesync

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

        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 300

                val payload = "$PROBE_PREFIX$WILDCARD".toByteArray(Charsets.UTF_8)
                val deadline = System.currentTimeMillis() + timeoutMs
                var lastSend = 0L

                while (System.currentTimeMillis() < deadline) {
                    if (System.currentTimeMillis() - lastSend > 700) {
                        broadcastAddresses().forEach { address ->
                            try {
                                socket.send(
                                    DatagramPacket(payload, payload.size, address, DISCOVERY_PORT)
                                )
                            } catch (_: Throwable) {
                                // Try the next broadcast address.
                            }
                        }
                        lastSend = System.currentTimeMillis()
                    }

                    try {
                        val buffer = ByteArray(512)
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        parseReply(packet)?.let { found[it.address] = it }
                    } catch (_: SocketTimeoutException) {
                        // Keep waiting until the deadline.
                    }
                }
            }
        } catch (_: Throwable) {
            // No network, or broadcasts blocked.
        }

        return found.values.sortedBy { it.name.lowercase() }
    }

    fun probe(code: String, timeoutMs: Int = 3_000): HostInfo? {
        return try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 500

                val payload = "$PROBE_PREFIX$code".toByteArray(Charsets.UTF_8)
                broadcastAddresses().forEach { address ->
                    try {
                        socket.send(DatagramPacket(payload, payload.size, address, DISCOVERY_PORT))
                    } catch (_: Throwable) {
                        // Try the next broadcast address.
                    }
                }

                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val buffer = ByteArray(512)
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        parseReply(packet)?.let { return it }
                    } catch (_: SocketTimeoutException) {
                        // Keep waiting until the deadline.
                    }
                }
                null
            }
        } catch (_: Throwable) {
            null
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

    internal fun broadcastAddresses(): List<InetAddress> {
        val addresses = mutableListOf<InetAddress>()

        try {
            addresses.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Throwable) {
            // Global broadcast unavailable.
        }

        try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<java.net.Inet4Address>()
                .filter { it.isSiteLocalAddress }
                .forEach { local ->
                    val octets = local.address
                    val broadcast = byteArrayOf(octets[0], octets[1], octets[2], -1)
                    try {
                        addresses.add(InetAddress.getByAddress(broadcast))
                    } catch (_: Throwable) {
                        // Skip this interface.
                    }
                }
        } catch (_: Throwable) {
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
        } catch (_: Throwable) {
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
        try {
            socket?.close()
        } catch (_: Throwable) {
            // Already closed.
        }
        socket = null
        thread = null
    }

    private fun loop(socket: DatagramSocket) {
        while (running.get()) {
            try {
                val buffer = ByteArray(256)
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)

                val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                val isCodeProbe = text == "DEVICESYNC?$code"
                val isListProbe = text == "DEVICESYNC?*"
                if (!isCodeProbe && !isListProbe) continue

                val info = beacon()
                val reply = buildString {
                    append("DEVICESYNC!").append(info.port)
                    append('|').append(SyncWire.escape(info.name))
                    append('|').append(SyncWire.escape(info.account))
                    append('|').append(info.accountIndex)
                    append('|').append(info.history)
                    append('|').append(info.bookmarks)
                    append('|').append(info.newestHistory)
                    append('|').append(info.newestBookmark)
                }

                val bytes = reply.toByteArray(Charsets.UTF_8)
                socket.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
            } catch (_: SocketTimeoutException) {
                // Loop again.
            } catch (_: Throwable) {
                break
            }
        }
    }
}
