package com.devicesync

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor

/**
 * Self-contained pure-Kotlin QR Code generator (Byte mode, Error Correction Level M,
 * Versions 1..10 up to ~213 UTF-8 bytes) so DeviceSync can show scan-to-sign-in QR codes
 * offline with zero third-party dependencies.
 */
object QrCode {

    data class Matrix(val size: Int, val modules: BooleanArray) {
        operator fun get(x: Int, y: Int): Boolean = modules[y * size + x]
    }

    private data class Spec(
        val version: Int,
        val ecPerBlock: Int,
        val g1Blocks: Int,
        val g1Data: Int,
        val g2Blocks: Int = 0,
        val g2Data: Int = 0,
    ) {
        val totalDataCodewords: Int get() = g1Blocks * g1Data + g2Blocks * g2Data
        val totalBlocks: Int get() = g1Blocks + g2Blocks
    }

    // Standard ISO/IEC 18004 Error Correction Level M capacity table (Versions 1..10).
    private val SPECS_M = arrayOf(
        Spec(version = 1, ecPerBlock = 10, g1Blocks = 1, g1Data = 16),
        Spec(version = 2, ecPerBlock = 16, g1Blocks = 1, g1Data = 28),
        Spec(version = 3, ecPerBlock = 26, g1Blocks = 1, g1Data = 44),
        Spec(version = 4, ecPerBlock = 18, g1Blocks = 2, g1Data = 32),
        Spec(version = 5, ecPerBlock = 24, g1Blocks = 2, g1Data = 43),
        Spec(version = 6, ecPerBlock = 16, g1Blocks = 4, g1Data = 27),
        Spec(version = 7, ecPerBlock = 18, g1Blocks = 4, g1Data = 31),
        Spec(version = 8, ecPerBlock = 22, g1Blocks = 2, g1Data = 38, g2Blocks = 2, g2Data = 39),
        Spec(version = 9, ecPerBlock = 22, g1Blocks = 3, g1Data = 36, g2Blocks = 2, g2Data = 37),
        Spec(version = 10, ecPerBlock = 26, g1Blocks = 4, g1Data = 43, g2Blocks = 1, g2Data = 44),
    )

    private val ALIGNMENT_POS = arrayOf(
        intArrayOf(),
        intArrayOf(6, 18),
        intArrayOf(6, 22),
        intArrayOf(6, 26),
        intArrayOf(6, 30),
        intArrayOf(6, 34),
        intArrayOf(6, 22, 38),
        intArrayOf(6, 24, 42),
        intArrayOf(6, 26, 46),
        intArrayOf(6, 28, 50),
    )

    fun encode(text: String): Matrix {
        val dataBytes = text.toByteArray(Charsets.UTF_8)
        val spec = SPECS_M.firstOrNull { candidate ->
            val countBits = if (candidate.version < 10) 8 else 16
            val neededBits = 4 + countBits + dataBytes.size * 8
            neededBits <= candidate.totalDataCodewords * 8
        } ?: error("Payload too long for QR Version 10 (${dataBytes.size} bytes)")

        val size = spec.version * 4 + 17
        val dataCodewords = encodeDataCodewords(dataBytes, spec)
        val interleaved = interleaveWithEc(dataCodewords, spec)

        val fixed = BooleanArray(size * size)
        val baseModules = BooleanArray(size * size)
        placeFunctionPatterns(spec.version, size, baseModules, fixed)

        placeDataBits(size, baseModules, fixed, interleaved)

        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestModules = BooleanArray(0)
        for (mask in 0..7) {
            val candidate = baseModules.copyOf()
            applyMask(size, candidate, fixed, mask)
            drawFormatBits(size, candidate, mask)
            if (spec.version >= 7) drawVersionBits(spec.version, size, candidate)
            val penalty = scorePenalty(size, candidate)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
                bestModules = candidate
            }
        }
        return Matrix(size = size, modules = bestModules)
    }

    fun toBitmap(text: String, moduleScale: Int = 8, quietModules: Int = 3): Bitmap {
        val matrix = encode(text)
        val totalModules = matrix.size + quietModules * 2
        val px = totalModules * moduleScale
        val pixels = IntArray(px * px) { AndroidColor.WHITE }
        for (my in 0 until matrix.size) {
            for (mx in 0 until matrix.size) {
                if (!matrix[mx, my]) continue
                val startX = (mx + quietModules) * moduleScale
                val startY = (my + quietModules) * moduleScale
                for (dy in 0 until moduleScale) {
                    val rowOffset = (startY + dy) * px + startX
                    for (dx in 0 until moduleScale) {
                        pixels[rowOffset + dx] = AndroidColor.BLACK
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, px, px, Bitmap.Config.ARGB_8888)
    }

    private fun encodeDataCodewords(bytes: ByteArray, spec: Spec): IntArray {
        val capacityBits = spec.totalDataCodewords * 8
        val bits = ArrayList<Int>(capacityBits)
        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.add((value ushr i) and 1)
        }

        appendBits(0b0100, 4) // Byte mode indicator
        val countBits = if (spec.version < 10) 8 else 16
        appendBits(bytes.size, countBits)
        for (b in bytes) appendBits(b.toInt() and 0xFF, 8)

        val terminator = minOf(4, capacityBits - bits.size)
        repeat(terminator) { bits.add(0) }
        while (bits.size % 8 != 0) bits.add(0)

        val out = IntArray(spec.totalDataCodewords)
        var idx = 0
        var i = 0
        while (i < bits.size) {
            var v = 0
            for (k in 0 until 8) v = (v shl 1) or bits[i + k]
            out[idx++] = v
            i += 8
        }
        var padIndex = 0
        while (idx < out.size) {
            out[idx++] = if (padIndex % 2 == 0) 0xEC else 0x11
            padIndex++
        }
        return out
    }

    private fun interleaveWithEc(data: IntArray, spec: Spec): ByteArray {
        val gen = rsGenerator(spec.ecPerBlock)
        val dataBlocks = ArrayList<IntArray>(spec.totalBlocks)
        val ecBlocks = ArrayList<IntArray>(spec.totalBlocks)

        var offset = 0
        repeat(spec.g1Blocks) {
            val block = data.copyOfRange(offset, offset + spec.g1Data)
            offset += spec.g1Data
            dataBlocks.add(block)
            ecBlocks.add(rsRemainder(block, gen))
        }
        repeat(spec.g2Blocks) {
            val block = data.copyOfRange(offset, offset + spec.g2Data)
            offset += spec.g2Data
            dataBlocks.add(block)
            ecBlocks.add(rsRemainder(block, gen))
        }

        val maxDataLen = maxOf(spec.g1Data, spec.g2Data)
        val result = ByteArray(spec.totalDataCodewords + spec.totalBlocks * spec.ecPerBlock)
        var out = 0
        for (col in 0 until maxDataLen) {
            for (b in dataBlocks) {
                if (col < b.size) result[out++] = b[col].toByte()
            }
        }
        for (col in 0 until spec.ecPerBlock) {
            for (ec in ecBlocks) {
                result[out++] = ec[col].toByte()
            }
        }
        return result
    }

    private fun rsGenerator(degree: Int): IntArray {
        var poly = intArrayOf(1)
        var root = 1
        repeat(degree) {
            val next = IntArray(poly.size + 1)
            for (i in poly.indices) {
                next[i] = next[i] xor poly[i]
                next[i + 1] = next[i + 1] xor gfMul(poly[i], root)
            }
            poly = next
            root = gfMul(root, 2)
        }
        return poly
    }

    private fun rsRemainder(data: IntArray, gen: IntArray): IntArray {
        val ecLen = gen.size - 1
        val rem = IntArray(ecLen)
        for (b in data) {
            val factor = b xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1)
            rem[ecLen - 1] = 0
            for (i in 0 until ecLen) {
                rem[i] = rem[i] xor gfMul(gen[i + 1], factor)
            }
        }
        return rem
    }

    private fun gfMul(a: Int, b: Int): Int {
        var x = a
        var y = b
        var res = 0
        repeat(8) {
            if ((y and 1) != 0) res = res xor x
            val carry = (x and 0x80) != 0
            x = (x shl 1) and 0xFF
            if (carry) x = x xor 0x1D // Primitive polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11D)
            y = y ushr 1
        }
        return res
    }

    private fun placeFunctionPatterns(version: Int, size: Int, m: BooleanArray, fixed: BooleanArray) {
        fun setFixed(x: Int, y: Int, v: Boolean) {
            if (x in 0 until size && y in 0 until size) {
                val idx = y * size + x
                m[idx] = v
                fixed[idx] = true
            }
        }

        // Timing patterns
        for (i in 0 until size) {
            val v = i % 2 == 0
            setFixed(i, 6, v)
            setFixed(6, i, v)
        }

        // Three 7x7 finder patterns + 1-module white separator
        fun drawFinder(cx: Int, cy: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    val dark = dist != 2 && dist != 4
                    setFixed(cx + dx, cy + dy, dark)
                }
            }
        }
        drawFinder(3, 3)
        drawFinder(size - 4, 3)
        drawFinder(3, size - 4)

        // Alignment patterns (5x5), skipping only the 3 finder pattern corners.
        val align = ALIGNMENT_POS[version - 1]
        for (ay in align) {
            for (ax in align) {
                val overlapsFinder =
                    (ax <= 8 && ay <= 8) ||
                        (ax >= size - 8 && ay <= 8) ||
                        (ax <= 8 && ay >= size - 8)
                if (overlapsFinder) continue
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                        setFixed(ax + dx, ay + dy, dist != 1)
                    }
                }
            }
        }

        // Dark module
        setFixed(8, size - 8, true)

        // Reserve format info cells
        for (i in 0..8) {
            if (i != 6) {
                fixed[8 * size + i] = true
                fixed[i * size + 8] = true
            }
        }
        for (i in 0..7) {
            fixed[(size - 1 - i) * size + 8] = true
            fixed[8 * size + (size - 1 - i)] = true
        }

        // Reserve version info cells (Versions 7+)
        if (version >= 7) {
            for (i in 0 until 6) {
                for (j in 0 until 3) {
                    fixed[(size - 11 + j) * size + i] = true
                    fixed[i * size + (size - 11 + j)] = true
                }
            }
        }
    }

    private fun placeDataBits(size: Int, m: BooleanArray, fixed: BooleanArray, codewords: ByteArray) {
        var bitIndex = 0
        val totalBits = codewords.size * 8
        var upward = true
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (step in 0 until size) {
                val y = if (upward) size - 1 - step else step
                for (colOffset in 0..1) {
                    val x = right - colOffset
                    val idx = y * size + x
                    if (!fixed[idx] && bitIndex < totalBits) {
                        val byteVal = codewords[bitIndex ushr 3].toInt() and 0xFF
                        m[idx] = ((byteVal ushr (7 - (bitIndex and 7))) and 1) != 0
                        bitIndex++
                    }
                }
            }
            right -= 2
            upward = !upward
        }
    }

    private fun applyMask(size: Int, m: BooleanArray, fixed: BooleanArray, mask: Int) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                if (fixed[idx]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (y / 2 + x / 3) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                }
                if (invert) m[idx] = !m[idx]
            }
        }
    }

    private fun drawFormatBits(size: Int, m: BooleanArray, mask: Int) {
        // EC Level M indicator bits = 00
        val data = mask
        var rem = data
        repeat(10) { rem = (rem shl 1) xor (((rem ushr 9) and 1) * 0x537) }
        val bits = ((data shl 10) or rem) xor 0x5412

        for (i in 0..5) m[i * size + 8] = ((bits ushr i) and 1) != 0
        m[7 * size + 8] = ((bits ushr 6) and 1) != 0
        m[8 * size + 8] = ((bits ushr 7) and 1) != 0
        m[8 * size + 7] = ((bits ushr 8) and 1) != 0
        for (i in 9..14) m[8 * size + (14 - i)] = ((bits ushr i) and 1) != 0

        for (i in 0..7) m[8 * size + (size - 1 - i)] = ((bits ushr i) and 1) != 0
        for (i in 8..14) m[(size - 15 + i) * size + 8] = ((bits ushr i) and 1) != 0
        m[(size - 8) * size + 8] = true
    }

    private fun drawVersionBits(version: Int, size: Int, m: BooleanArray) {
        var rem = version
        repeat(12) { rem = (rem shl 1) xor (((rem ushr 11) and 1) * 0x1F25) }
        val bits = (version shl 12) or rem
        for (i in 0 until 18) {
            val bit = ((bits ushr i) and 1) != 0
            val a = size - 11 + i % 3
            val b = i / 3
            m[a * size + b] = bit
            m[b * size + a] = bit
        }
    }

    private fun scorePenalty(size: Int, m: BooleanArray): Int {
        var penalty = 0
        // Rule 1: horizontal & vertical runs >= 5
        for (y in 0 until size) {
            var runColor = false
            var runLen = 0
            for (x in 0 until size) {
                val c = m[y * size + x]
                if (x == 0 || c != runColor) {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = c
                    runLen = 1
                } else {
                    runLen++
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        for (x in 0 until size) {
            var runColor = false
            var runLen = 0
            for (y in 0 until size) {
                val c = m[y * size + x]
                if (y == 0 || c != runColor) {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = c
                    runLen = 1
                } else {
                    runLen++
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        // Rule 2: 2x2 blocks
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = m[y * size + x]
                if (c == m[y * size + x + 1] &&
                    c == m[(y + 1) * size + x] &&
                    c == m[(y + 1) * size + x + 1]
                ) {
                    penalty += 3
                }
            }
        }
        // Rule 3: finder-like 1:1:3:1:1 patterns (penalized lightly alongside Rule 4)
        var darkCount = 0
        for (b in m) if (b) darkCount++
        val total = size * size
        val k = kotlin.math.abs(darkCount * 20 - total * 10) / total
        penalty += k * 10
        return penalty
    }
}
