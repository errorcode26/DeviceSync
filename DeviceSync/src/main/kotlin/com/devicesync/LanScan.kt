package com.devicesync

import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Fallback discovery for networks that drop UDP broadcasts: probes every address
 * on the local /24 for the sync port and verifies the service with /ping.
 */
object LanScan {

    private const val MAX_PARALLEL = 32

    fun localAddress(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    } catch (_: Throwable) {
        null
    }

    fun candidates(): List<String> {
        val local = localAddress() ?: return emptyList()
        val prefix = local.substringBeforeLast('.', "")
        if (prefix.isEmpty()) return emptyList()
        return (1..254).map { "$prefix.$it" }.filter { it != local }
    }

    fun findHosts(port: Int, connectTimeoutMs: Int = 250): List<String> {
        val hosts = candidates()
        if (hosts.isEmpty()) return emptyList()

        val found = Collections.synchronizedList(mutableListOf<String>())
        val pool = Executors.newFixedThreadPool(MAX_PARALLEL)
        val latch = CountDownLatch(hosts.size)

        hosts.forEach { host ->
            pool.execute {
                try {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                        found.add(host)
                    }
                } catch (_: Throwable) {
                    // Closed or filtered.
                } finally {
                    latch.countDown()
                }
            }
        }

        latch.await(connectTimeoutMs.toLong() * 2 + 1_000, TimeUnit.MILLISECONDS)
        pool.shutdownNow()
        return found.toList()
    }

    fun isDeviceSync(host: String, port: Int): Boolean {
        val body = SyncHttp.get("http://$host:$port/ping", 1_000) ?: return false
        return body.contains("\"app\":\"DeviceSync\"")
    }
}
