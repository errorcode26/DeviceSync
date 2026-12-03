package com.devicesync

import java.io.ByteArrayOutputStream

/**
 * Minimal pure-Kotlin JSON parser, JSON builder, and RFC-4648 Base64 codec.
 * Kept dependency-free and free of `android.util.Base64` / `org.json` so all
 * GitHub API payloads can be unit-tested on a plain JVM without Android stubs.
 */
object GitHubJson {

    fun parseObject(text: String): Map<String, Any?>? = try {
        Parser(text).parseRootObject()
    } catch (_: Throwable) {
        null
    }

    fun parseArray(text: String): List<Any?>? = try {
        Parser(text).parseRootArray()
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

    fun objString(pairs: List<Pair<String, Any?>>): String = buildString {
        append('{')
        pairs.forEachIndexed { index, (k, v) ->
            if (index > 0) append(',')
            append('"').append(SyncProtocol.jsonEscape(k)).append("\":")
            appendJsonValue(this, v)
        }
        append('}')
    }

    private fun appendJsonValue(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is Boolean, is Int, is Long -> sb.append(v.toString())
            is List<*> -> {
                sb.append('[')
                v.forEachIndexed { i, item ->
                    if (i > 0) sb.append(',')
                    appendJsonValue(sb, item)
                }
                sb.append(']')
            }
            is Map<*, *> -> {
                sb.append('{')
                v.entries.forEachIndexed { i, (mk, mv) ->
                    if (i > 0) sb.append(',')
                    sb.append('"').append(SyncProtocol.jsonEscape(mk.toString())).append("\":")
                    appendJsonValue(sb, mv)
                }
                sb.append('}')
            }
            else -> sb.append('"').append(SyncProtocol.jsonEscape(v.toString())).append('"')
        }
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun parseRootObject(): Map<String, Any?>? {
            skipWs()
            if (i >= s.length || s[i] != '{') return null
            return readObject()
        }

        fun parseRootArray(): List<Any?>? {
            skipWs()
            if (i >= s.length || s[i] != '[') return null
            return readArray()
        }

        private fun readValue(): Any? {
            skipWs()
            if (i >= s.length) throw IllegalArgumentException("Unexpected EOF")
            return when (val c = s[i]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> expect("true", true)
                'f' -> expect("false", false)
                'n' -> expect("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> throw IllegalArgumentException("Unexpected char $c")
            }
        }

        private fun readObject(): Map<String, Any?> {
            i++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (i < s.length && s[i] == '}') {
                i++
                return map
            }
            while (i < s.length) {
                skipWs()
                val key = readString()
                skipWs()
                if (i >= s.length || s[i] != ':') throw IllegalArgumentException("Expected ':'")
                i++
                map[key] = readValue()
                skipWs()
                if (i < s.length && s[i] == ',') {
                    i++
                } else if (i < s.length && s[i] == '}') {
                    i++
                    return map
                } else {
                    throw IllegalArgumentException("Expected ',' or '}'")
                }
            }
            throw IllegalArgumentException("Unterminated object")
        }

        private fun readArray(): List<Any?> {
            i++ // '['
            val list = mutableListOf<Any?>()
            skipWs()
            if (i < s.length && s[i] == ']') {
                i++
                return list
            }
            while (i < s.length) {
                list.add(readValue())
                skipWs()
                if (i < s.length && s[i] == ',') {
                    i++
                } else if (i < s.length && s[i] == ']') {
                    i++
                    return list
                } else {
                    throw IllegalArgumentException("Expected ',' or ']'")
                }
            }
            throw IllegalArgumentException("Unterminated array")
        }

        private fun readString(): String {
            if (i >= s.length || s[i] != '"') throw IllegalArgumentException("Expected '\"'")
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) throw IllegalArgumentException("Bad escape")
                        when (val esc = s[i++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw IllegalArgumentException("Bad unicode")
                                val code = s.substring(i, i + 4).toInt(16)
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun readNumber(): Number {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && s[i] in '0'..'9') i++
            var isFloat = false
            if (i < s.length && s[i] == '.') {
                isFloat = true
                i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                isFloat = true
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val raw = s.substring(start, i)
            return if (isFloat) raw.toDouble() else raw.toLong()
        }

        private fun <T> expect(literal: String, value: T): T {
            if (!s.startsWith(literal, i)) throw IllegalArgumentException("Expected $literal")
            i += literal.length
            return value
        }

        private fun skipWs() {
            while (i < s.length && s[i] in " \t\r\n") i++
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
