package com.example.raw

import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * Bit-Exact ITU-T T.81 / Lossless JPEG (SOF3, LJ92) encoder & reference decoder
 * for 12-bit (and 10/14/16-bit) Bayer CFA DNG Compression = 7.
 *
 * Adobe DNG Bayer Interleaving Layout:
 *   Single-channel Bayer (W x H) is encoded as a 2-component interleaved image of
 *   size (W/2 x H), separating even and odd columns so predictors ONLY reference
 *   neighboring pixels from the exact same color filter plane (R<->R, Gr<->Gr, Gb<->Gb, B<->B).
 *
 * Predictor Selection Value 1 (Zero Quantization):
 *   - (x == 0, y == 0): pred = 1 << (bitDepth - 1)
 *   - (x == 0, y > 0):  pred = sample(x, y - 1)  [vertical same-channel Rb]
 *   - (x > 0,  any y):  pred = sample(x - 1, y)  [horizontal same-channel Ra, i.e., col - 2]
 *   diff = (short)(sample - pred)
 *   Entropy coding uses canonical T.81 Huffman table over category SSSS (0..16)
 *   with exact signed difference bits -> 100% mathematically reversible.
 */
object Lj92Codec {

    // ITU-T T.81 Annex K.3.1 lossless Huffman lengths extended cleanly to 17 symbols (0..16)
    private val DHT_BITS = intArrayOf(0, 1, 5, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0)
    private val DHT_VALS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)

    private class HuffCode(val code: Int, val length: Int)

    private val CACHED_CODES: Array<HuffCode> = buildCodes(DHT_BITS, DHT_VALS)
    private val ENC_CODE: IntArray = IntArray(17) { CACHED_CODES[it].code }
    private val ENC_LEN: IntArray = IntArray(17) { CACHED_CODES[it].length }

    private fun buildCodes(bits: IntArray, vals: IntArray): Array<HuffCode> {
        val table = Array(17) { HuffCode(0, 0) }
        var code = 0
        var idx = 0
        for (len in 1..16) {
            repeat(bits[len - 1]) {
                val sym = vals[idx++]
                table[sym] = HuffCode(code, len)
                code++
            }
            code = code shl 1
        }
        return table
    }

    private const val FAST_DIFF_HALF = 2048
    private const val FAST_DIFF_SIZE = FAST_DIFF_HALF * 2
    private val FAST_COMBINED_BITS = IntArray(FAST_DIFF_SIZE)
    private val FAST_COMBINED_LEN = ByteArray(FAST_DIFF_SIZE)

    init {
        for (idx in 0 until FAST_DIFF_SIZE) {
            val diff = idx - FAST_DIFF_HALF
            val cat = if (diff == 0) 0 else {
                val mag = if (diff < 0) -diff else diff
                32 - Integer.numberOfLeadingZeros(mag)
            }
            val hCode = ENC_CODE[cat]
            val hLen = ENC_LEN[cat]
            if (cat == 0) {
                FAST_COMBINED_BITS[idx] = hCode
                FAST_COMBINED_LEN[idx] = hLen.toByte()
            } else {
                val encBits = if (diff > 0) diff else diff + ((1 shl cat) - 1)
                FAST_COMBINED_BITS[idx] = (hCode shl cat) or encBits
                FAST_COMBINED_LEN[idx] = (hLen + cat).toByte()
            }
        }
    }

    /**
     * Unsynchronized growable byte buffer bit-writer with row-level capacity reservation.
     */
    private class BitWriter(initialCapacity: Int) {
        var data = ByteArray(initialCapacity.coerceAtLeast(1024))
        var size = 0
        var bitBuf = 0L
        var bitCount = 0

        fun ensureCap(extra: Int) {
            val need = size.toLong() + extra.toLong()
            if (need > data.size.toLong()) {
                var newCap = data.size.toLong() shl 1
                while (newCap < need) {
                    newCap = newCap shl 1
                }
                val safeCap = newCap.coerceAtMost((Int.MAX_VALUE - 8).toLong()).toInt()
                check(safeCap >= need) { "LJ92 output buffer exceeds maximum array size." }
                data = data.copyOf(safeCap)
            }
        }

        fun writeByteRaw(b: Int) {
            ensureCap(1)
            data[size++] = b.toByte()
        }

        fun writeU16(v: Int) {
            ensureCap(2)
            data[size++] = (v ushr 8).toByte()
            data[size++] = v.toByte()
        }

        fun writeBits(value: Int, count: Int) {
            val mask = (1L shl count) - 1L
            bitBuf = (bitBuf shl count) or (value.toLong() and mask)
            bitCount += count
            if (bitCount >= 8) {
                ensureCap((bitCount ushr 3) * 2 + 2)
                val d = data
                var s = size
                var bb = bitBuf
                var bc = bitCount
                while (bc >= 8) {
                    bc -= 8
                    val byte = ((bb ushr bc) and 0xFFL).toInt()
                    d[s++] = byte.toByte()
                    // Escape literal 0xFF inside entropy-coded stream per JPEG byte stuffing rule
                    if (byte == 0xFF) d[s++] = 0
                }
                size = s
                bitCount = bc
            }
        }

        fun flushWithOnes() {
            if (bitCount > 0) {
                val pad = 8 - bitCount
                writeBits((1 shl pad) - 1, pad)
            }
        }

        fun toByteArray(): ByteArray = data.copyOf(size)
    }

    private fun categoryOf(diff: Int): Int {
        val wrapped = diff.toShort().toInt()
        if (wrapped == 0) return 0
        if (wrapped == -32768) return 16
        val mag = if (wrapped < 0) -wrapped else wrapped
        return 32 - Integer.numberOfLeadingZeros(mag)
    }

    fun encodeBayer(
        bayerPixels: ShortArray,
        width: Int,
        height: Int,
        bitDepth: Int = 12,
    ): ByteArray {
        require(width > 0 && height > 0 && width % 2 == 0) {
            "Bayer width must be positive and even for 2-component LJ92 interleaving."
        }
        require(bitDepth in 8..16) { "Unsupported bit depth: $bitDepth" }

        // Use NDK C++ encoder if available
        if (NativeRawEngine.isLoaded) {
            NativeRawEngine.nativeEncodeLj92Bayer(bayerPixels, width, height, bitDepth)?.let {
                return it
            }
        }

        val compWidth = width / 2
        val components = 2
        val initialPred = 1 shl (bitDepth - 1)
        val maxVal = (1 shl bitDepth) - 1
        val encCode = ENC_CODE
        val encLen = ENC_LEN
        val fastBits = FAST_COMBINED_BITS
        val fastLen = FAST_COMBINED_LEN
        val initCap = ((width.toLong() * height.toLong()) * 7L / 10L)
            .coerceIn(1024L, 32L * 1024L * 1024L)
            .toInt()
        val bw = BitWriter(initCap)

        // SOI
        bw.writeU16(0xFFD8)

        // SOF3 (Lossless Huffman)
        bw.writeU16(0xFFC3)
        bw.writeU16(8 + 3 * components)
        bw.writeByteRaw(bitDepth)
        bw.writeU16(height)
        bw.writeU16(compWidth)
        bw.writeByteRaw(components)
        for (c in 0 until components) {
            bw.writeByteRaw(c + 1) // Component ID
            bw.writeByteRaw(0x11)  // H=1, V=1 sampling
            bw.writeByteRaw(0x00)  // Quant table selector (unused)
        }

        // DHT
        bw.writeU16(0xFFC4)
        bw.writeU16(2 + 1 + 16 + 17)
        bw.writeByteRaw(0x00) // Class 0 (DC/Lossless), ID 0
        for (b in DHT_BITS) bw.writeByteRaw(b)
        for (v in DHT_VALS) bw.writeByteRaw(v)

        // SOS (Predictor 1, Point transform Al=0)
        bw.writeU16(0xFFDA)
        bw.writeU16(6 + 2 * components)
        bw.writeByteRaw(components)
        for (c in 0 until components) {
            bw.writeByteRaw(c + 1)
            bw.writeByteRaw(0x00)
        }
        bw.writeByteRaw(0x01) // Ss = Predictor 1
        bw.writeByteRaw(0x00) // Se = 0
        bw.writeByteRaw(0x00) // Ah=0, Al=0

        // Worst-case bytes per row (after 0xFF byte stuffing): ~8 bytes/sample
        val maxRowBytes = width * 8 + 16
        val noClamp = bitDepth == 16

        for (y in 0 until height) {
            bw.ensureCap(maxRowBytes)
            val d = bw.data
            var s = bw.size
            var bb = bw.bitBuf
            var bc = bw.bitCount

            val rowOff = y * width
            val prevRowOff = rowOff - width

            // Peel x == 0 (first pair of even/odd columns uses vertical predictor)
            var r0 = bayerPixels[rowOff].toInt() and 0xFFFF
            if (!noClamp && r0 > maxVal) r0 = maxVal
            var r1 = bayerPixels[rowOff + 1].toInt() and 0xFFFF
            if (!noClamp && r1 > maxVal) r1 = maxVal

            var p0: Int
            var p1: Int
            if (y == 0) {
                p0 = initialPred
                p1 = initialPred
            } else {
                p0 = bayerPixels[prevRowOff].toInt() and 0xFFFF
                if (!noClamp && p0 > maxVal) p0 = maxVal
                p1 = bayerPixels[prevRowOff + 1].toInt() and 0xFFFF
                if (!noClamp && p1 > maxVal) p1 = maxVal
            }

            // Emit sample 0
            run {
                val diff = (r0 - p0).toShort().toInt()
                val fIdx = diff + FAST_DIFF_HALF
                if (fIdx in 0 until FAST_DIFF_SIZE) {
                    val len = fastLen[fIdx].toInt()
                    bb = (bb shl len) or (fastBits[fIdx].toLong() and ((1L shl len) - 1L))
                    bc += len
                } else {
                    val cat = categoryOf(diff)
                    val hLen = encLen[cat]
                    bb = (bb shl hLen) or (encCode[cat].toLong() and ((1L shl hLen) - 1L))
                    bc += hLen
                    if (cat in 1..15) {
                        val encBits = if (diff > 0) diff else diff + ((1 shl cat) - 1)
                        bb = (bb shl cat) or (encBits.toLong() and ((1L shl cat) - 1L))
                        bc += cat
                    }
                }
                while (bc >= 8) {
                    bc -= 8
                    val bOut = ((bb ushr bc) and 0xFFL).toInt()
                    d[s++] = bOut.toByte()
                    if (bOut == 0xFF) d[s++] = 0
                }
            }

            // Emit sample 1
            run {
                val diff = (r1 - p1).toShort().toInt()
                val fIdx = diff + FAST_DIFF_HALF
                if (fIdx in 0 until FAST_DIFF_SIZE) {
                    val len = fastLen[fIdx].toInt()
                    bb = (bb shl len) or (fastBits[fIdx].toLong() and ((1L shl len) - 1L))
                    bc += len
                } else {
                    val cat = categoryOf(diff)
                    val hLen = encLen[cat]
                    bb = (bb shl hLen) or (encCode[cat].toLong() and ((1L shl hLen) - 1L))
                    bc += hLen
                    if (cat in 1..15) {
                        val encBits = if (diff > 0) diff else diff + ((1 shl cat) - 1)
                        bb = (bb shl cat) or (encBits.toLong() and ((1L shl cat) - 1L))
                        bc += cat
                    }
                }
                while (bc >= 8) {
                    bc -= 8
                    val bOut = ((bb ushr bc) and 0xFFL).toInt()
                    d[s++] = bOut.toByte()
                    if (bOut == 0xFF) d[s++] = 0
                }
            }

            // Hot branch-minimal loop for x = 1 until compWidth (even/odd planes interleaved)
            var prevEven = r0
            var prevOdd = r1
            var col = rowOff + 2
            val rowEnd = rowOff + width
            while (col < rowEnd) {
                var s0 = bayerPixels[col].toInt() and 0xFFFF
                if (!noClamp && s0 > maxVal) s0 = maxVal
                val d0 = s0 - prevEven
                prevEven = s0
                val fi0 = d0 + FAST_DIFF_HALF
                if (fi0 >= 0 && fi0 < FAST_DIFF_SIZE) {
                    val len = fastLen[fi0].toInt()
                    bb = (bb shl len) or (fastBits[fi0].toLong() and ((1L shl len) - 1L))
                    bc += len
                } else {
                    val diff = d0.toShort().toInt()
                    val cat = categoryOf(diff)
                    val hLen = encLen[cat]
                    bb = (bb shl hLen) or (encCode[cat].toLong() and ((1L shl hLen) - 1L))
                    bc += hLen
                    if (cat in 1..15) {
                        val encBits = if (diff > 0) diff else diff + ((1 shl cat) - 1)
                        bb = (bb shl cat) or (encBits.toLong() and ((1L shl cat) - 1L))
                        bc += cat
                    }
                }
                while (bc >= 8) {
                    bc -= 8
                    val bOut = ((bb ushr bc) and 0xFFL).toInt()
                    d[s++] = bOut.toByte()
                    if (bOut == 0xFF) d[s++] = 0
                }

                var s1 = bayerPixels[col + 1].toInt() and 0xFFFF
                if (!noClamp && s1 > maxVal) s1 = maxVal
                val d1 = s1 - prevOdd
                prevOdd = s1
                val fi1 = d1 + FAST_DIFF_HALF
                if (fi1 >= 0 && fi1 < FAST_DIFF_SIZE) {
                    val len = fastLen[fi1].toInt()
                    bb = (bb shl len) or (fastBits[fi1].toLong() and ((1L shl len) - 1L))
                    bc += len
                } else {
                    val diff = d1.toShort().toInt()
                    val cat = categoryOf(diff)
                    val hLen = encLen[cat]
                    bb = (bb shl hLen) or (encCode[cat].toLong() and ((1L shl hLen) - 1L))
                    bc += hLen
                    if (cat in 1..15) {
                        val encBits = if (diff > 0) diff else diff + ((1 shl cat) - 1)
                        bb = (bb shl cat) or (encBits.toLong() and ((1L shl cat) - 1L))
                        bc += cat
                    }
                }
                while (bc >= 8) {
                    bc -= 8
                    val bOut = ((bb ushr bc) and 0xFFL).toInt()
                    d[s++] = bOut.toByte()
                    if (bOut == 0xFF) d[s++] = 0
                }

                col += 2
            }

            bw.size = s
            bw.bitBuf = bb
            bw.bitCount = bc
        }

        bw.flushWithOnes()
        bw.writeU16(0xFFD9) // EOI
        return bw.toByteArray()
    }

    /**
     * Full SOF3 reference decoder used to mathematically prove bit-for-bit equality
     * (`decoded_pixel == original_pixel` for every Bayer sample).
     */
    fun decodeBayer(jpegBytes: ByteArray): ShortArray {
        require(jpegBytes.size >= 16 && (jpegBytes[0].toInt() and 0xFF) == 0xFF && (jpegBytes[1].toInt() and 0xFF) == 0xD8) {
            "Invalid LJ92 SOI header."
        }
        var pos = 2
        var bitDepth = 12
        var height = 0
        var compWidth = 0
        var components = 0
        val bits = IntArray(16)
        val vals = IntArray(17)

        while (pos + 4 <= jpegBytes.size) {
            if ((jpegBytes[pos].toInt() and 0xFF) != 0xFF) break
            val marker = jpegBytes[pos + 1].toInt() and 0xFF
            pos += 2
            if (marker == 0xD9) break
            val len = ((jpegBytes[pos].toInt() and 0xFF) shl 8) or (jpegBytes[pos + 1].toInt() and 0xFF)
            pos += 2
            when (marker) {
                0xC3 -> {
                    bitDepth = jpegBytes[pos].toInt() and 0xFF
                    height = ((jpegBytes[pos + 1].toInt() and 0xFF) shl 8) or (jpegBytes[pos + 2].toInt() and 0xFF)
                    compWidth = ((jpegBytes[pos + 3].toInt() and 0xFF) shl 8) or (jpegBytes[pos + 4].toInt() and 0xFF)
                    components = jpegBytes[pos + 5].toInt() and 0xFF
                }
                0xC4 -> {
                    for (i in 0 until 16) bits[i] = jpegBytes[pos + 1 + i].toInt() and 0xFF
                    val count = bits.sum().coerceAtMost(17)
                    for (i in 0 until count) vals[i] = jpegBytes[pos + 17 + i].toInt() and 0xFF
                }
                0xDA -> {
                    pos += (len - 2)
                    break
                }
            }
            pos += (len - 2)
        }

        require(compWidth > 0 && height > 0 && components == 2) { "Corrupt LJ92 SOF3 frame header." }
        val codes = buildCodes(bits, vals)
        // Build O(1) canonical Huffman decode bounds per bit length (1..16)
        val minCode = IntArray(17) { -1 }
        val maxCode = IntArray(17) { -1 }
        val valOffset = IntArray(17)
        var symIdx = 0
        var cRun = 0
        for (len in 1..16) {
            val cnt = bits[len - 1]
            if (cnt > 0) {
                minCode[len] = cRun
                maxCode[len] = cRun + cnt - 1
                valOffset[len] = symIdx - cRun
                symIdx += cnt
                cRun += cnt
            }
            cRun = cRun shl 1
        }
        val _unusedCodes = codes

        val width = compWidth * components
        val out = ShortArray(width * height)
        val mask = (1 shl bitDepth) - 1
        val initialPred = 1 shl (bitDepth - 1)

        var bitBuf = 0L
        var bitCount = 0

        fun pullBit(): Int {
            if (bitCount == 0) {
                if (pos >= jpegBytes.size) return 0
                val b = jpegBytes[pos++].toInt() and 0xFF
                if (b == 0xFF && pos < jpegBytes.size && jpegBytes[pos].toInt() == 0) {
                    pos++
                }
                bitBuf = (bitBuf shl 8) or b.toLong()
                bitCount += 8
            }
            bitCount--
            return ((bitBuf ushr bitCount) and 1L).toInt()
        }

        fun decodeSymbol(): Int {
            var code = 0
            for (len in 1..16) {
                code = (code shl 1) or pullBit()
                val mx = maxCode[len]
                if (mx >= 0 && code >= minCode[len] && code <= mx) {
                    return vals[valOffset[len] + code]
                }
            }
            error("Invalid Huffman code in LJ92 bitstream.")
        }

        for (y in 0 until height) {
            val rowOff = y * width
            val prevRowOff = (y - 1) * width
            for (x in 0 until compWidth) {
                for (c in 0 until components) {
                    val cat = decodeSymbol()
                    val diff = when (cat) {
                        0 -> 0
                        16 -> -32768
                        else -> {
                            var raw = 0
                            for (b in 0 until cat) raw = (raw shl 1) or pullBit()
                            val half = 1 shl (cat - 1)
                            if (raw < half) raw - ((1 shl cat) - 1) else raw
                        }
                    }
                    val colIdx = x * 2 + c
                    val pred = when {
                        x == 0 && y == 0 -> initialPred
                        x == 0 -> out[prevRowOff + colIdx].toInt() and 0xFFFF
                        else -> out[rowOff + colIdx - 2].toInt() and 0xFFFF
                    }
                    out[rowOff + colIdx] = ((pred + diff) and mask).toShort()
                }
            }
        }
        return out
    }

    /**
     * Runs lossless encoding + full round-trip decoding verification and reports exact metrics.
     */
    fun verifyBitExact(
        bayerPixels: ShortArray,
        width: Int,
        height: Int,
        bitDepth: Int = 12,
    ): Lj92Stats {
        val t0 = System.nanoTime()
        val encoded = encodeBayer(bayerPixels, width, height, bitDepth)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        val decoded = decodeBayer(encoded)
        val maxVal = (1 shl bitDepth) - 1
        var maxErr = 0
        for (i in bayerPixels.indices) {
            val orig = (bayerPixels[i].toInt() and 0xFFFF).coerceAtMost(maxVal)
            val dec = decoded[i].toInt() and 0xFFFF
            val err = kotlin.math.abs(orig - dec)
            if (err > maxErr) maxErr = err
        }
        val rawBytes = bayerPixels.size * 2L
        val ratio = if (rawBytes > 0) (1f - encoded.size.toFloat() / rawBytes.toFloat()) * 100f else 0f
        return Lj92Stats(
            encodedBytes = encoded.size.toLong(),
            rawBytes = rawBytes,
            compressionRatioPercent = ratio,
            maxPixelError = maxErr,
            isBitExact = maxErr == 0,
            encodeTimeMs = elapsedMs,
        )
    }
}
