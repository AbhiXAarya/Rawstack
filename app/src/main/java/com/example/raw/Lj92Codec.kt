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

    private class BitWriter(initialCapacity: Int) {
        val out = ByteArrayOutputStream(initialCapacity)
        private var bitBuf = 0L
        private var bitCount = 0

        fun writeByteRaw(b: Int) {
            out.write(b and 0xFF)
        }

        fun writeU16(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }

        fun writeBits(value: Int, count: Int) {
            val mask = (1L shl count) - 1L
            bitBuf = (bitBuf shl count) or (value.toLong() and mask)
            bitCount += count
            while (bitCount >= 8) {
                bitCount -= 8
                val byte = ((bitBuf ushr bitCount) and 0xFFL).toInt()
                out.write(byte)
                // Escape literal 0xFF inside entropy-coded stream per JPEG byte stuffing rule
                if (byte == 0xFF) out.write(0x00)
            }
        }

        fun flushWithOnes() {
            if (bitCount > 0) {
                val pad = 8 - bitCount
                writeBits((1 shl pad) - 1, pad)
            }
        }
    }

    private fun categoryOf(diff: Int): Int {
        val wrapped = diff.toShort().toInt()
        if (wrapped == 0) return 0
        if (wrapped == -32768) return 16
        var mag = if (wrapped < 0) -wrapped else wrapped
        var cat = 0
        while (mag > 0) {
            mag = mag ushr 1
            cat++
        }
        return cat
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
        val codes = buildCodes(DHT_BITS, DHT_VALS)
        val bw = BitWriter(width * height)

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

        for (y in 0 until height) {
            val rowOff = y * width
            val prevRowOff = (y - 1) * width
            for (x in 0 until compWidth) {
                for (c in 0 until components) {
                    val colIdx = x * 2 + c
                    val sample = min(maxVal, bayerPixels[rowOff + colIdx].toInt() and 0xFFFF)
                    val pred = when {
                        x == 0 && y == 0 -> initialPred
                        x == 0 -> min(maxVal, bayerPixels[prevRowOff + colIdx].toInt() and 0xFFFF)
                        else -> min(maxVal, bayerPixels[rowOff + colIdx - 2].toInt() and 0xFFFF)
                    }
                    val diff = (sample - pred).toShort().toInt()
                    val cat = categoryOf(diff)
                    val hc = codes[cat]
                    bw.writeBits(hc.code, hc.length)
                    if (cat in 1..15) {
                        val encBits = if (diff > 0) diff else diff + ((1 shl cat) - 1)
                        bw.writeBits(encBits, cat)
                    }
                }
            }
        }

        bw.flushWithOnes()
        bw.writeU16(0xFFD9) // EOI
        return bw.out.toByteArray()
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
        // Fast lookup tables grouped by bit length (1..16)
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
                for (sym in 0..16) {
                    val hc = codes[sym]
                    if (hc.length == len && hc.code == code) return sym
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
                            repeat(cat) { raw = (raw shl 1) or pullBit() }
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
