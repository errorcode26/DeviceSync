package com.devicesync

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.security.MessageDigest

/**
 * Wire format helpers kept free of Android imports so they can be exercised by
 * plain JVM unit tests.
 */
object SyncProtocol {

    const val DEFAULT_MAX_HEADER_LINES = 64
    const val DEFAULT_MAX_HEADER_LINE_BYTES = 8_192

    data class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
    )

    /** Accepts only loopback, link-local, RFC1918 site-local, or IPv6 unique-local (`fc00::/7`) addresses. */
    fun isLocalClientAddress(address: InetAddress?): Boolean {
        if (address == null) return false
        if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress) {
            return true
        }
        val raw = address.address
        return raw.size == 16 && (raw[0].toInt() and 0xFE) == 0xFC
    }

    /** Constant-time string equality for secrets, PINs, and bearer tokens. */
    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    /**
     * Reads HTTP headers into lowercase-keyed map. Returns null when line count or
     * per-line byte bounds are exceeded so slow/unbounded header floods abort cleanly.
     */
    fun readHttpHeaders(
        input: InputStream,
        maxLines: Int = DEFAULT_MAX_HEADER_LINES,
        maxLineBytes: Int = DEFAULT_MAX_HEADER_LINE_BYTES,
    ): Map<String, String>? {
        val headers = mutableMapOf<String, String>()
        var count = 0
        while (true) {
            val line = readHttpLine(input, maxBytes = maxLineBytes) ?: break
            if (line.isEmpty()) return headers
            if (++count > maxLines || line.length >= maxLineBytes) return null
            val sep = line.indexOf(':')
            if (sep > 0) {
                headers[line.substring(0, sep).trim().lowercase()] = line.substring(sep + 1).trim()
            }
        }
        return headers
    }

    /** Parses a raw request line such as `GET /ping?token=1234 HTTP/1.1`. */
    fun parseRequestLine(line: String): Request? {
        val parts = line.trim().split(" ")
        if (parts.size < 2) return null

        val method = parts[0].uppercase()
        val target = parts[1]
        if (method.isBlank() || !target.startsWith("/")) return null

        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "")
            .split('&')
            .filter { it.isNotBlank() }
            .mapNotNull { pair ->
                val key = pair.substringBefore('=')
                if (key.isBlank()) null else key to pair.substringAfter('=', "")
            }
            .toMap()

        return Request(method, path, query)
    }

    fun response(code: Int, contentType: String, body: String): ByteArray =
        responseBytes(code, "$contentType; charset=utf-8", body.toByteArray(Charsets.UTF_8))

    fun responseBytes(code: Int, contentType: String, body: ByteArray): ByteArray {
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        return header.toByteArray(Charsets.UTF_8) + body
    }

    /** One-line reason safe to embed in an `ERROR\nreason=` body. */
    fun escapeReason(value: String): String =
        value.replace('\r', ' ').replace('\n', ' ').trim().take(200)

    fun jsonEscape(value: String): String {
        val builder = StringBuilder(value.length + 8)
        for (char in value) {
            when (char) {
                '\\' -> builder.append("\\\\")
                '"' -> builder.append("\\\"")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> if (char < ' ') {
                    builder.append("\\u").append(char.code.toString(16).padStart(4, '0'))
                } else {
                    builder.append(char)
                }
            }
        }
        return builder.toString()
    }

    /** Decodes `%XX` sequences and `+` used by query parameters. */
    fun urlDecode(value: String): String {
        val input = value.replace("+", " ")
        val output = StringBuilder(input.length)
        var index = 0
        while (index < input.length) {
            val char = input[index]
            if (char == '%' && index + 2 < input.length) {
                val code = input.substring(index + 1, index + 3).toIntOrNull(16)
                if (code != null) {
                    output.append(code.toChar())
                    index += 3
                    continue
                }
            }
            output.append(char)
            index++
        }
        return output.toString()
    }

    /** Escapes HTML special characters for small embedded local status/helper pages. */
    fun htmlEscape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    fun readHttpLine(input: InputStream, maxBytes: Int = 8_192): String? {
        val buffer = ByteArrayOutputStream(128)
        while (true) {
            val value = input.read()
            if (value == -1) {
                return if (buffer.size() == 0) null else buffer.toString("UTF-8")
            }
            if (value == '\n'.code) break
            if (value != '\r'.code) {
                if (buffer.size() >= maxBytes) break
                buffer.write(value)
            }
        }
        return buffer.toString("UTF-8")
    }

    fun readHttpBytes(input: InputStream, length: Int): ByteArray {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read <= 0) break
            offset += read
        }
        return if (offset == length) buffer else buffer.copyOf(offset)
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        410 -> "Gone"
        413 -> "Payload Too Large"
        429 -> "Too Many Requests"
        503 -> "Service Unavailable"
        else -> "Internal Server Error"
    }
}
