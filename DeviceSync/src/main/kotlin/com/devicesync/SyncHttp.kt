package com.devicesync

import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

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

/**
 * HTTP client shared by discovery, pairing, sync and the GitHub API.
 *
 * OkHttp is already part of the CloudStream runtime, so there is no reason to
 * hand-roll TLS, chunked decoding or PATCH handling on top of
 * [java.net.HttpURLConnection] (which rejects PATCH outright).
 */
object SyncHttp {

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    fun get(url: String, timeoutMs: Int = 3_000): String? =
        getResult(url, timeoutMs).body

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
        return request(
            url = url,
            method = method,
            payload = jsonBody?.toByteArray(Charsets.UTF_8),
            timeoutMs = timeoutMs,
            contentType = "application/json; charset=utf-8",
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
        val sendMono = SyncClock.monotonicMs()
        var parsedHost: String? = null
        return try {
            val builder = Request.Builder().url(url)
            extraHeaders.forEach { (key, value) -> builder.header(key, value) }
            val body = payload?.toRequestBody(contentType.toMediaTypeOrNull())
            builder.method(method, body)

            val call = builder.build()
            parsedHost = call.url.host

            baseClient.newBuilder()
                .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .build()
                .newCall(call)
                .execute()
                .use { response ->
                    val recvMono = SyncClock.monotonicMs()
                    calibrateClockFromResponse(
                        host = parsedHost,
                        dateHeader = response.header("Date"),
                        ageHeader = response.header("Age"),
                        sendMono = sendMono,
                        recvMono = recvMono,
                    )

                    buildHttpResult(
                        code = response.code,
                        text = response.body?.string(),
                        etag = response.header("ETag")?.trim(),
                        retryAfterHeader = response.header("Retry-After"),
                        remainingHeader = response.header("X-RateLimit-Remaining"),
                        resetHeader = response.header("X-RateLimit-Reset"),
                        pollIntervalHeader = response.header("X-Poll-Interval"),
                        oauthScopes = response.header("X-OAuth-Scopes")?.trim(),
                    )
                }
        } catch (t: Throwable) {
            HttpResult(code = 0, body = null, error = describe(t, timeoutMs, parsedHost))
        }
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
