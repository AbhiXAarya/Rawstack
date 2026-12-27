package com.example.color

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import java.io.File
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Persisted library entry for an imported 3D `.cube` LUT (33³ or any valid 2..65 lattice),
 * paired with a real trilinearly-graded miniature thumbnail preview bitmap.
 */
data class ImportedLutEntry(
    val id: String,
    val filePath: String,
    val fileName: String,
    val lut: CubeLut3D,
    val previewBitmap: Bitmap,
    val isBuiltIn: Boolean = false,
)

object CubeLutLibrary {

    private const val DIR_NAME = "luts"
    private const val THUMB_W = 128
    private const val THUMB_H = 128

    fun lutDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { mkdirs() }

    /**
     * Saves raw `.cube` text under a unique sanitized filename inside app-private storage,
     * parses it, and renders a genuine preview thumbnail through the 3D LUT lattice.
     */
    fun saveAndLoadLut(
        context: Context,
        rawText: String,
        originalFileName: String,
        basePreview: Bitmap? = null,
    ): Result<ImportedLutEntry> = runCatching {
        val parsed = CubeLutParser.parse(rawText, originalFileName).getOrThrow()
        val dir = lutDir(context)
        val stem = originalFileName
            .substringBeforeLast('.')
            .lowercase()
            .replace(Regex("[^a-z0-9_-]"), "_")
            .ifBlank { "lut" }
            .take(40)
        val destFile = File(dir, "${stem}_${System.currentTimeMillis()}.cube")
        destFile.writeText(rawText)
        val thumb = renderPreviewThumbnail(parsed, basePreview)
        ImportedLutEntry(
            id = destFile.name,
            filePath = destFile.absolutePath,
            fileName = originalFileName,
            lut = parsed,
            previewBitmap = thumb,
        )
    }

    /**
     * Loads all persisted user-imported `.cube` LUTs (newest-first) followed by the
     * 10 built-in 33³ photographic & cinematic LUTs.
     */
    fun loadAll(context: Context, basePreview: Bitmap? = null): List<ImportedLutEntry> {
        val dir = lutDir(context)
        val files = dir.listFiles { f -> f.isFile && f.extension.equals("cube", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

        val result = ArrayList<ImportedLutEntry>(files.size + BuiltInCubeLuts.specs.size)
        for (file in files) {
            val text = runCatching { file.readText() }.getOrNull() ?: continue
            val parsed = CubeLutParser.parse(text, file.name).getOrNull() ?: continue
            val thumb = renderPreviewThumbnail(parsed, basePreview)
            result += ImportedLutEntry(
                id = file.name,
                filePath = file.absolutePath,
                fileName = file.name,
                lut = parsed,
                previewBitmap = thumb,
                isBuiltIn = false,
            )
        }
        val refBase = basePreview ?: createReferenceChartBitmap(THUMB_W, THUMB_H)
        for ((spec, lut) in BuiltInCubeLuts.buildAll()) {
            val thumb = renderPreviewThumbnail(lut, refBase)
            result += ImportedLutEntry(
                id = "builtin_${spec.id}",
                filePath = spec.virtualPath,
                fileName = spec.fileName,
                lut = lut,
                previewBitmap = thumb,
                isBuiltIn = true,
            )
        }
        return result
    }

    /**
     * Resolves a saved LUT path whether it refers to a built-in `builtin:<id>` LUT
     * or an imported `.cube` file on disk.
     */
    fun resolveLutByPath(path: String, fallbackName: String): CubeLut3D? {
        if (BuiltInCubeLuts.isBuiltInPath(path)) {
            return BuiltInCubeLuts.buildByPath(path)
        }
        val file = File(path)
        if (!file.exists()) return null
        return runCatching { CubeLutParser.parse(file.readText(), fallbackName).getOrNull() }.getOrNull()
    }

    fun deleteLut(entry: ImportedLutEntry): Boolean {
        if (entry.isBuiltIn) return false
        return runCatching { File(entry.filePath).delete() }.getOrDefault(false)
    }

    /**
     * Generates a clean reference swatch card when no live camera frame is available yet,
     * covering skin tones, sky/foliage hues, and smooth highlight-to-shadow luminance roll-off.
     */
    fun createReferenceChartBitmap(width: Int = THUMB_W, height: Int = THUMB_H): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val v = y.toFloat() / (height - 1).coerceAtLeast(1)
            for (x in 0 until width) {
                val u = x.toFloat() / (width - 1).coerceAtLeast(1)

                // Smooth sunset-to-teal atmospheric gradient + soft sunlit orb + neutral ground band
                val skyR = 0.14f + 0.72f * (1f - v) * (0.45f + 0.55f * u)
                val skyG = 0.24f + 0.44f * (1f - v) * (0.65f + 0.35f * (1f - u))
                val skyB = 0.46f + 0.42f * (1f - v) * (1f - 0.65f * u)

                val dx = u - 0.34f
                val dy = v - 0.32f
                val sun = exp(-(dx * dx + dy * dy) * 26f)

                // Foliage & warm terracotta tone strip at lower third for clear LUT differentiation
                val groundMask = ((v - 0.62f) / 0.14f).coerceIn(0f, 1f)
                val foliageR = 0.18f + 0.52f * u
                val foliageG = 0.42f + 0.18f * (1f - u)
                val foliageB = 0.16f + 0.14f * (1f - u)

                val r = (skyR * (1f - groundMask) + foliageR * groundMask + sun * 0.55f).coerceIn(0f, 1f)
                val g = (skyG * (1f - groundMask) + foliageG * groundMask + sun * 0.46f).coerceIn(0f, 1f)
                val b = (skyB * (1f - groundMask) + foliageB * groundMask + sun * 0.26f).coerceIn(0f, 1f)

                // Subtle luminance vignette for photographic feel
                val vx = (u - 0.5f) * 2f
                val vy = (v - 0.5f) * 2f
                val vig = (1f - 0.18f * sqrt(vx * vx + vy * vy)).coerceIn(0.65f, 1f)

                pixels[y * width + x] = Color.rgb(
                    (r * vig * 255f).roundToInt().coerceIn(0, 255),
                    (g * vig * 255f).roundToInt().coerceIn(0, 255),
                    (b * vig * 255f).roundToInt().coerceIn(0, 255),
                )
            }
        }
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        return bmp
    }

    /**
     * Evaluates a true trilinear 3D lookup across the given `.cube` LUT lattice to produce
     * an accurate miniature preview bitmap of how that LUT transforms colors.
     */
    fun renderPreviewThumbnail(lut: CubeLut3D, sourceBitmap: Bitmap? = null): Bitmap {
        val base = if (sourceBitmap != null) {
            Bitmap.createScaledBitmap(sourceBitmap, THUMB_W, THUMB_H, true)
        } else {
            createReferenceChartBitmap(THUMB_W, THUMB_H)
        }
        val w = base.width
        val h = base.height
        val src = IntArray(w * h)
        base.getPixels(src, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)

        val n = lut.size
        val nMinus1 = (n - 1).toFloat()
        val data = lut.rgbaFloatData
        val minR = lut.domainMin[0]
        val minG = lut.domainMin[1]
        val minB = lut.domainMin[2]
        val spanR = (lut.domainMax[0] - minR).coerceAtLeast(0.0001f)
        val spanG = (lut.domainMax[1] - minG).coerceAtLeast(0.0001f)
        val spanB = (lut.domainMax[2] - minB).coerceAtLeast(0.0001f)

        for (i in src.indices) {
            val px = src[i]
            val rIn = (((px shr 16) and 0xFF) / 255f - minR) / spanR
            val gIn = (((px shr 8) and 0xFF) / 255f - minG) / spanG
            val bIn = ((px and 0xFF) / 255f - minB) / spanB

            val rf = rIn.coerceIn(0f, 1f) * nMinus1
            val gf = gIn.coerceIn(0f, 1f) * nMinus1
            val bf = bIn.coerceIn(0f, 1f) * nMinus1

            val r0 = floor(rf).toInt().coerceIn(0, n - 1)
            val g0 = floor(gf).toInt().coerceIn(0, n - 1)
            val b0 = floor(bf).toInt().coerceIn(0, n - 1)
            val r1 = (r0 + 1).coerceAtMost(n - 1)
            val g1 = (g0 + 1).coerceAtMost(n - 1)
            val b1 = (b0 + 1).coerceAtMost(n - 1)

            val dr = rf - r0
            val dg = gf - g0
            val db = bf - b0

            fun sample(ri: Int, gi: Int, bi: Int, ch: Int): Float {
                val idx = ((bi * n + gi) * n + ri) * 4 + ch
                return data[idx]
            }

            fun trilerp(ch: Int): Float {
                val c000 = sample(r0, g0, b0, ch)
                val c100 = sample(r1, g0, b0, ch)
                val c010 = sample(r0, g1, b0, ch)
                val c110 = sample(r1, g1, b0, ch)
                val c001 = sample(r0, g0, b1, ch)
                val c101 = sample(r1, g0, b1, ch)
                val c011 = sample(r0, g1, b1, ch)
                val c111 = sample(r1, g1, b1, ch)

                val c00 = c000 + (c100 - c000) * dr
                val c10 = c010 + (c110 - c010) * dr
                val c01 = c001 + (c101 - c001) * dr
                val c11 = c011 + (c111 - c011) * dr

                val c0 = c00 + (c10 - c00) * dg
                val c1 = c01 + (c11 - c01) * dg
                return c0 + (c1 - c0) * db
            }

            val rr = (trilerp(0).coerceIn(0f, 1f) * 255f).roundToInt()
            val gg = (trilerp(1).coerceIn(0f, 1f) * 255f).roundToInt()
            val bb = (trilerp(2).coerceIn(0f, 1f) * 255f).roundToInt()
            out[i] = Color.rgb(rr, gg, bb)
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(out, 0, w, 0, 0, w, h)
        if (sourceBitmap != null && base !== sourceBitmap) base.recycle()
        return result
    }
}
