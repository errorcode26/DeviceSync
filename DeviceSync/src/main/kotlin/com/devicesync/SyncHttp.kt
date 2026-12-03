package com.devicesync

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** A response plus a reason when it failed, so the UI never has to guess. */
data class HttpResult(
    val code: Int,
    val body: String?,
    val error: String?,
    val etag: String? = null,
    val retryAfterMs: Long = 0L,
    val oauthScopes: String? = null,
    val rateLimitRemaining: Int = -1,
    val rateLimitResetMs: Long = 0L,
    val pollIntervalMs: Long = 0L,
    val isLocalThrottle: Boolean = false,
) {
    val ok: Boolean get() = code in 200..299 && error == null

    /** Best-effort human explanation, or null when the call worked. */
    fun reason(): String? = when {
        ok -> null
        error != null -> error
        code == 403 -> "The other device refused the request."
        code == 404 -> "The other device does not have that."
        code == 413 -> "The data is too large for the other device."
        code == 429 -> "Too many attempts. Wait a minute and try again."
        code == 503 -> "The other device closed its sync screen."
        code in 500..599 -> "The other device hit an error ($code)."
        else -> "Unexpected answer ($code)."
    }
}

/** Tiny blocking HTTP helper shared by discovery, pairing and sync. */
object SyncHttp {

    fun get(url: String, timeoutMs: Int = 3_000): String? =
        getResult(url, timeoutMs).body

    fun post(url: String, body: String, timeoutMs: Int = 30_000): String? =
        postResult(url, body, timeoutMs).body

    fun getResult(
        url: String,
        timeoutMs: Int = 3_000,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = request(url, "GET", null, timeoutMs, extraHeaders = headers)

    fun postResult(
        url: String,
        body: String,
        timeoutMs: Int = 30_000,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = request(url, "POST", body.toByteArray(Charsets.UTF_8), timeoutMs, extraHeaders = headers)

    fun postBytesResult(
        url: String,
        body: ByteArray,
        timeoutMs: Int = 60_000,
        headers: Map<String, String> = emptyMap(),
    ): HttpResult = request(url, "POST", body, timeoutMs, "application/octet-stream", extraHeaders = headers)

    fun apiRequest(
        url: String,
        method: String = "GET",
        jsonBody: String? = null,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 15_000,
    ): HttpResult {
        val governorWaitMs = GitHubTrafficGovernor.tryAcquire(url, method)
        if (governorWaitMs > 0L) {
            return HttpResult(
                code = 429,
                body = null,
                error = "Local anti-spam guard active. Paused ${(governorWaitMs / 1_000L).coerceAtLeast(1L)}s to protect your GitHub quota.",
                retryAfterMs = governorWaitMs,
                isLocalThrottle = true,
            )
        }
        val bytes = jsonBody?.toByteArray(Charsets.UTF_8)
        val contentType = "application/json; charset=utf-8"
        if (method.equals("PATCH", ignoreCase = true)) {
            return patchViaSocket(url, bytes, contentType, headers, timeoutMs)
        }
        return request(
            url = url,
            method = method,
            payload = bytes,
            timeoutMs = timeoutMs,
            contentType = contentType,
            extraHeaders = headers,
        )
    }

    private fun request(
        url: String,
        method: String,
        payload: ByteArray?,
        timeoutMs: Int,
        contentType: String = "text/plain; charset=utf-8",
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpResult {
        var connection: HttpURLConnection? = null
        val sendMono = SyncClock.monotonicMs()
        var parsedHost: String? = null
        return try {
            val parsedUrl = URL(url)
            parsedHost = parsedUrl.host
            connection = parsedUrl.openConnection() as HttpURLConnection
            connection.connectTimeout = 5_000
            connection.readTimeout = timeoutMs
            connection.requestMethod = method
            extraHeaders.forEach { (k, v) -> connection.setRequestProperty(k, v) }

            if (payload != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", contentType)
                connection.setFixedLengthStreamingMode(payload.size)
                connection.outputStream.use { it.write(payload) }
            }

            val code = connection.responseCode
            val recvMono = SyncClock.monotonicMs()
            calibrateClockFromResponse(
                host = parsedHost,
                dateHeader = connection.getHeaderField("Date"),
                ageHeader = connection.getHeaderField("Age"),
                sendMono = sendMono,
                recvMono = recvMono,
            )

            val stream: InputStream? =
                if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }

            buildHttpResult(
                code = code,
                text = text,
                etag = connection.getHeaderField("ETag")?.trim(),
                retryAfterHeader = connection.getHeaderField("Retry-After"),
                remainingHeader = connection.getHeaderField("X-RateLimit-Remaining"),
                resetHeader = connection.getHeaderField("X-RateLimit-Reset"),
                pollIntervalHeader = connection.getHeaderField("X-Poll-Interval"),
                oauthScopes = connection.getHeaderField("X-OAuth-Scopes")?.trim(),
            )
        } catch (t: Throwable) {
            HttpResult(code = 0, body = null, error = describe(t, timeoutMs, parsedHost))
        } finally {
            connection?.disconnect()
        }
    }

    // HttpURLConnection throws ProtocolException("Invalid HTTP method: PATCH") on Android/JVM,
    // and reflection into java.base breaks on newer JDKs. A tiny HTTP/1.1 socket request avoids both.
    private fun patchViaSocket(
        url: String,
        payload: ByteArray?,
        contentType: String,
        extraHeaders: Map<String, String>,
        timeoutMs: Int,
    ): HttpResult {
        var sock: Socket? = null
        val sendMono = SyncClock.monotonicMs()
        var parsedHost: String? = null
        return try {
            val parsed = URL(url)
            val isHttps = parsed.protocol.equals("https", ignoreCase = true)
            val host = parsed.host
            parsedHost = host
            val port = if (parsed.port > 0) parsed.port else if (isHttps) 443 else 80
            val hostHeader = if (parsed.port > 0) "$host:${parsed.port}" else host
            val requestTarget = parsed.file.ifEmpty { "/" }

            val plain = Socket()
            plain.connect(InetSocketAddress(host, port), 5_000)
            plain.soTimeout = timeoutMs
            sock = if (isHttps) {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(plain, host, port, true) as SSLSocket
                ssl.startHandshake()
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                    ssl.close()
                    throw SSLPeerUnverifiedException("Hostname verification failed for $host")
                }
                ssl
            } else {
                plain
            }

            val bytes = payload ?: ByteArray(0)
            val headerBlock = buildString {
                append("PATCH ").append(requestTarget).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Connection: close\r\n")
                append("Accept-Encoding: identity\r\n")
                extraHeaders.forEach { (k, v) ->
                    append(k.replace("\r", "").replace("\n", ""))
                        .append(": ")
                        .append(v.replace("\r", "").replace("\n", ""))
                        .append("\r\n")
                }
                append("Content-Type: ").append(contentType).append("\r\n")
                append("Content-Length: ").append(bytes.size).append("\r\n")
                append("\r\n")
            }

            val out = BufferedOutputStream(sock.getOutputStream())
            out.write(headerBlock.toByteArray(Charsets.ISO_8859_1))
            if (bytes.isNotEmpty()) out.write(bytes)
            out.flush()

            val input = BufferedInputStream(sock.getInputStream())
            val statusLine = readAsciiLine(input) ?: return HttpResult(code = 0, body = null, error = "Empty HTTP response")
            val code = statusLine.trim().split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            val recvMono = SyncClock.monotonicMs()
            calibrateClockFromResponse(
                host = host,
                dateHeader = headers["date"],
                ageHeader = headers["age"],
                sendMono = sendMono,
                recvMono = recvMono,
            )

            val bodyBytes = readHttpBody(input, code, headers)
            val text = bodyBytes.toString(Charsets.UTF_8)

            buildHttpResult(
                code = code,
                text = text,
                etag = headers["etag"],
                retryAfterHeader = headers["retry-after"],
                remainingHeader = headers["x-ratelimit-remaining"],
                resetHeader = headers["x-ratelimit-reset"],
                pollIntervalHeader = headers["x-poll-interval"],
                oauthScopes = headers["x-oauth-scopes"],
            )
        } catch (t: Throwable) {
            HttpResult(code = 0, body = null, error = describe(t, timeoutMs, parsedHost))
        } finally {
            runCatching { sock?.close() }
        }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        var b = input.read()
        if (b == -1) return null
        while (b != -1 && b != '\n'.code) {
            if (b != '\r'.code) buf.write(b)
            b = input.read()
        }
        return buf.toString(Charsets.ISO_8859_1.name())
    }

    private fun readHttpBody(input: BufferedInputStream, code: Int, headers: Map<String, String>): ByteArray {
        if (code == 204 || code == 304) return ByteArray(0)
        val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        val out = ByteArrayOutputStream()
        if (isChunked) {
            while (true) {
                val sizeLine = readAsciiLine(input)?.trim() ?: break
                val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
                if (size <= 0) {
                    while (true) {
                        val trailer = readAsciiLine(input) ?: break
                        if (trailer.isEmpty()) break
                    }
                    break
                }
                val chunk = ByteArray(size)
                var offset = 0
                while (offset < size) {
                    val read = input.read(chunk, offset, size - offset)
                    if (read <= 0) break
                    offset += read
                }
                out.write(chunk, 0, offset)
                readAsciiLine(input)
            }
            return out.toByteArray()
        }
        val expected = headers["content-length"]?.toIntOrNull()
        if (expected != null) {
            if (expected <= 0) return ByteArray(0)
            val buf = ByteArray(expected)
            var offset = 0
            while (offset < expected) {
                val read = input.read(buf, offset, expected - offset)
                if (read <= 0) break
                offset += read
            }
            return if (offset == expected) buf else buf.copyOf(offset)
        }
        val tmp = ByteArray(4096)
        while (true) {
            val read = input.read(tmp)
            if (read <= 0) break
            out.write(tmp, 0, read)
        }
        return out.toByteArray()
    }

    internal fun buildHttpResult(
        code: Int,
        text: String?,
        etag: String?,
        retryAfterHeader: String?,
        remainingHeader: String?,
        resetHeader: String?,
        pollIntervalHeader: String? = null,
        oauthScopes: String?,
        nowMs: Long = SyncClock.nowUtcMs(),
    ): HttpResult {
        // The server puts a human reason in `ERROR\nreason=...`; keep it.
        val detail = if (code in 200..299 || code == 304) {
            null
        } else {
            text?.lineSequence()
                ?.firstOrNull { it.startsWith("reason=") }
                ?.substringAfter('=')
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        }
        val remaining = remainingHeader?.trim()?.toIntOrNull() ?: -1
        val resetEpochSec = resetHeader?.trim()?.toLongOrNull() ?: 0L
        val pollSec = pollIntervalHeader?.trim()?.toLongOrNull() ?: 0L
        return HttpResult(
            code = code,
            body = if (code in 200..299) text else null,
            error = detail,
            etag = etag,
            retryAfterMs = parseRetryDelayMs(retryAfterHeader, remainingHeader, resetHeader, code, nowMs),
            oauthScopes = oauthScopes,
            rateLimitRemaining = remaining,
            rateLimitResetMs = if (resetEpochSec > 0L) resetEpochSec * 1_000L else 0L,
            pollIntervalMs = if (pollSec > 0L) (pollSec * 1_000L).coerceAtMost(300_000L) else 0L,
        )
    }

    private fun calibrateClockFromResponse(
        host: String?,
        dateHeader: String?,
        ageHeader: String?,
        sendMono: Long,
        recvMono: Long,
    ) {
        if (!SyncClock.isTrustedReferenceHost(host) || dateHeader.isNullOrBlank()) return
        val prefs = runCatching { DeviceSyncPlugin.appContext?.let { GitHubAuth.prefs(it) } }.getOrNull()
        SyncClock.updateFromHttpResponse(host, dateHeader, ageHeader, sendMono, recvMono, prefs)
    }

    private fun parseRetryDelayMs(
        retryAfterHeader: String?,
        remainingHeader: String?,
        resetHeader: String?,
        code: Int,
        nowMs: Long = SyncClock.nowUtcMs(),
    ): Long {
        if (code != 403 && code != 429) return 0L
        val retryAfterSec = retryAfterHeader?.trim()?.toLongOrNull()
        if (retryAfterSec != null && retryAfterSec > 0L) {
            return (retryAfterSec * 1_000L).coerceAtMost(3_600_000L)
        }
        val remaining = remainingHeader?.trim()?.toIntOrNull()
        val resetEpochSec = resetHeader?.trim()?.toLongOrNull()
        if ((remaining == 0 || code == 429) && resetEpochSec != null && resetEpochSec > 0L) {
            val delta = resetEpochSec * 1_000L - nowMs
            if (delta > 0L) return delta.coerceAtMost(3_600_000L)
        }
        return 0L
    }

    private fun describe(t: Throwable, timeoutMs: Int, host: String? = null): String {
        if ((t is SSLHandshakeException || t is CertificateException || t.cause is CertificateException) &&
            System.currentTimeMillis() < SyncClock.MIN_SANE_EPOCH_MS
        ) {
            if (SyncClock.isTrustedReferenceHost(host)) {
                val prefs = runCatching { DeviceSyncPlugin.appContext?.let { GitHubAuth.prefs(it) } }.getOrNull()
                SyncClock.tryEmergencySntpCalibration(prefs)
            }
            return "Device date & time appear wrong (before 2025), breaking HTTPS certificates. Fix device time in Android settings."
        }
        return when (t) {
            is SocketTimeoutException -> "The other device did not answer within ${timeoutMs / 1000}s."
            is ConnectException -> "Could not connect. Is the other device still on this network?"
            is UnknownHostException -> "That address could not be found."
            else -> "Network error: ${t.message ?: t.javaClass.simpleName}"
        }
    }
}
