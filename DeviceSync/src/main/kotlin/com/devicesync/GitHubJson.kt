package com.devicesync

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.ByteArrayOutputStream

/**
 * Thin JSON facade over Jackson, which the host app already ships. The helpers
 * keep GitHub call sites readable while the hand-written parser, its escape
 * rules and its edge cases are gone.
 */
object GitHubJson {

    private val mapper = ObjectMapper()

    private val objectType = object : TypeReference<Map<String, Any?>>() {}
    private val arrayType = object : TypeReference<List<Any?>>() {}

    fun parseObject(text: String): Map<String, Any?>? = try {
        mapper.readValue(text, objectType)
    } catch (_: Throwable) {
        null
    }

    fun parseArray(text: String): List<Any?>? = try {
        mapper.readValue(text, arrayType)
    } catch (_: Throwable) {
        null
    }

    fun str(obj: Map<String, Any?>?, key: String): String? = obj?.get(key) as? String

    fun bool(obj: Map<String, Any?>?, key: String): Boolean? = obj?.get(key) as? Boolean

    fun long(obj: Map<String, Any?>?, key: String): Long? = when (val v = obj?.get(key)) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull()
        else -> null
    }

    @Suppress("UNCHECKED_CAST")
    fun obj(obj: Map<String, Any?>?, key: String): Map<String, Any?>? =
        obj?.get(key) as? Map<String, Any?>

    fun arr(obj: Map<String, Any?>?, key: String): List<Any?>? =
        obj?.get(key) as? List<Any?>

    fun objString(pairs: List<Pair<String, Any?>>): String {
        val map = LinkedHashMap<String, Any?>(pairs.size)
        pairs.forEach { (key, value) -> map[key] = value }
        return try {
            mapper.writeValueAsString(map)
        } catch (_: Throwable) {
            "{}"
        }
    }
}

/** Pure-Kotlin Base64 (API 21+ and JVM unit-test safe). */
object Base64Codec {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE = IntArray(256) { -1 }.apply {
        ALPHABET.forEachIndexed { idx, c -> this[c.code] = idx }
    }

    fun encode(data: ByteArray): String {
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val has1 = i + 1 < data.size
            val has2 = i + 2 < data.size
            val b1 = if (has1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) data[i + 2].toInt() and 0xFF else 0

            out.append(ALPHABET[b0 shr 2])
            out.append(ALPHABET[((b0 and 0x03) shl 4) or (b1 shr 4)])
            out.append(if (has1) ALPHABET[((b1 and 0x0F) shl 2) or (b2 shr 6)] else '=')
            out.append(if (has2) ALPHABET[b2 and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    fun decode(text: String): ByteArray {
        val out = ByteArrayOutputStream((text.length * 3) / 4)
        var buf = 0
        var bits = 0
        for (c in text) {
            if (c == '=' || c <= ' ') continue
            val code = c.code
            val val6 = if (code < 256) DECODE[code] else -1
            if (val6 < 0) continue
            buf = (buf shl 6) or val6
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
