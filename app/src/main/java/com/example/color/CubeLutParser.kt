package com.example.color

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Parsed Adobe .cube 3D LUT ready for direct upload into an OpenGL ES 3.2
 * GL_TEXTURE_3D (GL_RGBA16F / GL_RGBA8 trilinear sampler3D).
 *
 * Adobe Cube LUT Spec 1.0 ordering: Red varies fastest, then Green, then Blue.
 */
data class CubeLut3D(
    val title: String,
    val size: Int, // N for N x N x N lattice (e.g., 17, 33, 65)
    val domainMin: FloatArray,
    val domainMax: FloatArray,
    val rgbaFloatData: FloatArray, // N*N*N*4 tightly packed (R, G, B, 1.0f)
    val sourceFileName: String,
) {
    fun toDirectFloatBuffer(): FloatBuffer {
        val bb = ByteBuffer.allocateDirect(rgbaFloatData.size * 4).order(ByteOrder.nativeOrder())
        val fb = bb.asFloatBuffer()
        fb.put(rgbaFloatData)
        fb.position(0)
        return fb
    }

    /**
     * Converts float [0..1] RGBA table to 8-bit unsigned RGBA bytes for guaranteed
     * OpenGL ES 3.0/3.2 GL_TEXTURE_3D filterability across all mobile GPUs (Mali/Adreno/PowerVR).
     */
    fun toDirectRgba8Buffer(): ByteBuffer {
        val count = size * size * size * 4
        val bb = ByteBuffer.allocateDirect(count).order(ByteOrder.nativeOrder())
        for (i in 0 until count) {
            val v = (rgbaFloatData[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            bb.put(v.toByte())
        }
        bb.position(0)
        return bb
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CubeLut3D) return false
        return title == other.title && size == other.size && sourceFileName == other.sourceFileName
    }

    override fun hashCode(): Int = 31 * (31 * title.hashCode() + size) + sourceFileName.hashCode()
}

object CubeLutParser {

    fun parse(text: String, fileName: String): Result<CubeLut3D> = runCatching {
        var title = fileName.substringBeforeLast('.')
        var size = 0
        var domainMin = floatArrayOf(0f, 0f, 0f)
        var domainMax = floatArrayOf(1f, 1f, 1f)
        val triples = ArrayList<Float>(33 * 33 * 33 * 3)

        val lineSeq = text.lineSequence()
        for (rawLine in lineSeq) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue

            when {
                line.startsWith("TITLE", ignoreCase = true) -> {
                    title = line.substringAfter(' ', "")
                        .trim()
                        .removeSurrounding("\"")
                        .ifBlank { title }
                }
                line.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                    val parsed = line.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid LUT_3D_SIZE directive.")
                    require(parsed in 2..65) { "Unsupported 3D LUT size: $parsed (expected 2..65)." }
                    size = parsed
                }
                line.startsWith("LUT_1D_SIZE", ignoreCase = true) -> {
                    throw IllegalArgumentException("Only 3D .cube LUTs (LUT_3D_SIZE) are supported.")
                }
                line.startsWith("DOMAIN_MIN", ignoreCase = true) -> {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 4) {
                        domainMin = floatArrayOf(parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat())
                    }
                }
                line.startsWith("DOMAIN_MAX", ignoreCase = true) -> {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 4) {
                        domainMax = floatArrayOf(parts[1].toFloat(), parts[2].toFloat(), parts[3].toFloat())
                    }
                }
                else -> {
                    val c0 = line[0]
                    if (c0.isDigit() || c0 == '-' || c0 == '+') {
                        val parts = line.split(Regex("\\s+"))
                        if (parts.size >= 3) {
                            triples.add(parts[0].toFloat())
                            triples.add(parts[1].toFloat())
                            triples.add(parts[2].toFloat())
                        }
                    }
                }
            }
        }

        require(size in 2..65) { "Missing LUT_3D_SIZE header in .cube file." }
        val expectedEntries = size * size * size
        val actualEntries = triples.size / 3
        require(actualEntries >= expectedEntries) {
            "Incomplete .cube LUT: expected $expectedEntries RGB entries for ${size}³ lattice, got $actualEntries."
        }

        val rgba = FloatArray(expectedEntries * 4)
        for (i in 0 until expectedEntries) {
            rgba[i * 4 + 0] = triples[i * 3 + 0].coerceIn(0f, 1f)
            rgba[i * 4 + 1] = triples[i * 3 + 1].coerceIn(0f, 1f)
            rgba[i * 4 + 2] = triples[i * 3 + 2].coerceIn(0f, 1f)
            rgba[i * 4 + 3] = 1f
        }

        CubeLut3D(
            title = title,
            size = size,
            domainMin = domainMin,
            domainMax = domainMax,
            rgbaFloatData = rgba,
            sourceFileName = fileName,
        )
    }

    /**
     * Generates a 2x2x2 identity LUT used when no custom .cube file is loaded.
     */
    fun identityLut(): CubeLut3D {
        val data = floatArrayOf(
            0f, 0f, 0f, 1f,  1f, 0f, 0f, 1f,
            0f, 1f, 0f, 1f,  1f, 1f, 0f, 1f,
            0f, 0f, 1f, 1f,  1f, 0f, 1f, 1f,
            0f, 1f, 1f, 1f,  1f, 1f, 1f, 1f,
        )
        return CubeLut3D(
            title = "Identity (None)",
            size = 2,
            domainMin = floatArrayOf(0f, 0f, 0f),
            domainMax = floatArrayOf(1f, 1f, 1f),
            rgbaFloatData = data,
            sourceFileName = "",
        )
    }
}
