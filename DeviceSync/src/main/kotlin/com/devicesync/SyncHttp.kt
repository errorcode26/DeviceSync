package com.devicesync

import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

/** A response plus a reason when it failed, so the UI never has to guess. */
data class HttpResult(
    val code: Int,
    val body: String?,
    val error: String?,
    val etag: String? = null,
    val retryAfterMs: Long = 0L,
    val oauthScopes: String? = null,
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

    fun getResult(url: String, timeoutMs: Int = 3_000): HttpResult =
        request(url, "GET", null, timeoutMs)

    fun postResult(url: String, body: String, timeoutMs: Int = 30_000): HttpResult =
        request(url, "POST", body.toByteArray(Charsets.UTF_8), timeoutMs)

    fun postBytes(url: String, body: ByteArray, timeoutMs: Int = 60_000): Boolean =
        postBytesResult(url, body, timeoutMs).ok

    fun postBytesResult(url: String, body: ByteArray, timeoutMs: Int = 60_000): HttpResult =
        request(url, "POST", body, timeoutMs, "application/octet-stream")

    fun apiRequest(
        url: String,
        method: String = "GET",
        jsonBody: String? = null,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 15_000,
    ): HttpResult = request(
        url = url,
        method = method,
        payload = jsonBody?.toByteArray(Charsets.UTF_8),
        timeoutMs = timeoutMs,
        contentType = "application/json; charset=utf-8",
        extraHeaders = headers,
    )

    private fun request(
        url: String,
        method: String,
        payload: ByteArray?,
        timeoutMs: Int,
        contentType: String = "text/plain; charset=utf-8",
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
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
            val etag = connection.getHeaderField("ETag")?.trim()
            val retryAfterMs = parseRetryDelayMs(connection, code)
            val oauthScopes = connection.getHeaderField("X-OAuth-Scopes")?.trim()
            val stream: InputStream? =
                if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }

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

            HttpResult(
                code = code,
                body = if (code in 200..299) text else null,
                error = detail,
                etag = etag,
                retryAfterMs = retryAfterMs,
                oauthScopes = oauthScopes,
            )
        } catch (t: Throwable) {
            HttpResult(code = 0, body = null, error = describe(t, timeoutMs))
        } finally {
            connection?.disconnect()
        }
    }

    private fun parseRetryDelayMs(
        connection: HttpURLConnection,
        code: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        if (code != 403 && code != 429) return 0L
        val retryAfterSec = connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
        if (retryAfterSec != null && retryAfterSec > 0L) {
            return (retryAfterSec * 1_000L).coerceAtMost(3_600_000L)
        }
        val remaining = connection.getHeaderField("X-RateLimit-Remaining")?.trim()?.toIntOrNull()
        val resetEpochSec = connection.getHeaderField("X-RateLimit-Reset")?.trim()?.toLongOrNull()
        if ((remaining == 0 || code == 429) && resetEpochSec != null && resetEpochSec > 0L) {
            val delta = resetEpochSec * 1_000L - nowMs
            if (delta > 0L) return delta.coerceAtMost(3_600_000L)
        }
        return 0L
    }

    private fun describe(t: Throwable, timeoutMs: Int): String = when (t) {
        is SocketTimeoutException -> "The other device did not answer within ${timeoutMs / 1000}s."
        is ConnectException -> "Could not connect. Is the other device still on this network?"
        is UnknownHostException -> "That address could not be found."
        else -> "Network error: ${t.message ?: t.javaClass.simpleName}"
    }
}
