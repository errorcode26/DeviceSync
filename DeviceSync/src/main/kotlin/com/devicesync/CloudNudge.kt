package com.devicesync

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tiny 1-packet UDP broadcast nudge on local Wi-Fi when another device on the same
 * GitHub account pushes new updates. Lets Phone <-> TV on home Wi-Fi sync in <1s
 * without waiting for the foreground ETag poll interval.
 */
internal object CloudNudge {

    const val NUDGE_PORT = 45873
    private const val PREFIX = "DEVICESYNC_CLOUD|"

    data class NudgePacket(
        val accountTag: String,
        val accountIndex: Int,
        val senderDeviceId: String,
    )

    private val listening = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    fun accountTag(username: String?): String {
        val raw = username?.trim()?.lowercase().orEmpty()
        if (raw.isBlank()) return ""
        val digest = MessageDigest.getInstance("SHA-256").digest("nudge:$raw".toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    fun buildPacket(accountTag: String, accountIndex: Int, senderDeviceId: String): String =
        "$PREFIX$accountTag|$accountIndex|$senderDeviceId"

    fun parsePacket(raw: String): NudgePacket? {
        val text = raw.trim()
        if (!text.startsWith(PREFIX)) return null
        val parts = text.removePrefix(PREFIX).split('|')
        if (parts.size < 3) return null
        val tag = parts[0].takeIf { it.isNotBlank() } ?: return null
        val index = parts[1].toIntOrNull() ?: return null
        val sender = parts[2].takeIf { it.isNotBlank() } ?: return null
        return NudgePacket(tag, index, sender)
    }

    /** Fires a non-blocking single-shot LAN nudge after a successful upstream push. */
    fun sendAsync(username: String?, accountIndex: Int, senderDeviceId: String) {
        val tag = accountTag(username)
        if (tag.isBlank() || senderDeviceId.isBlank()) return
        val bytes = buildPacket(tag, accountIndex, senderDeviceId).toByteArray(Charsets.UTF_8)
        Thread {
            try {
                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    LanDiscovery.broadcastAddresses().forEach { addr ->
                        runCatching { sock.send(DatagramPacket(bytes, bytes.size, addr, NUDGE_PORT)) }
                    }
                }
            } catch (_: Throwable) {
                // Local broadcast unavailable or blocked; foreground poll catches up automatically.
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    fun startListening(
        expectedTagProvider: () -> String,
        selfDeviceIdProvider: () -> String,
        onNudge: (Int) -> Unit,
    ) {
        if (!listening.compareAndSet(false, true)) return
        val bound = try {
            DatagramSocket(NUDGE_PORT).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1_000
            }
        } catch (_: Throwable) {
            listening.set(false)
            return
        }
        socket = bound
        thread = Thread({
            val buf = ByteArray(256)
            while (listening.get()) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    bound.receive(packet)
                    val parsed = parsePacket(String(packet.data, 0, packet.length, Charsets.UTF_8))
                        ?: continue
                    val expectedTag = expectedTagProvider()
                    if (expectedTag.isBlank() || parsed.accountTag != expectedTag) continue
                    if (parsed.senderDeviceId == selfDeviceIdProvider()) continue
                    onNudge(parsed.accountIndex)
                } catch (_: SocketTimeoutException) {
                    // Continue waiting while active in foreground.
                } catch (_: Throwable) {
                    break
                }
            }
            listening.set(false)
        }, "DeviceSyncNudge").apply {
            isDaemon = true
            start()
        }
    }

    fun stopListening() {
        listening.set(false)
        runCatching { socket?.close() }
        socket = null
        thread = null
    }
}
