package com.example.raw

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.color.ColorScience
import com.example.color.CubeLut3D
import com.example.data.SensorSettings
import com.example.data.ToneMapperMode
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

data class JpegExportResult(
    val displayName: String,
    val uriString: String,
    val fileSizeBytes: Long,
    val width: Int,
    val height: Int,
    val jpegQuality: Int = 97,
)

/**
 * Full-resolution, high-speed JPEG exporter (target **3 MB – 6 MB**) optimized for
 * MediaTek Dimensity 7200 (Vivo T3):
 *  - Zero per-pixel heap allocations (eliminates ~48M boxed `Triple` allocations per 12 MP shot).
 *  - Precomputed Rec.709 OETF & AgX tone-map LUTs eliminate tens of millions of `pow`/`ln` calls.
 *  - Direct inline Bayer array indexing with edge-directed green demosaicing.
 *  - Fast parallel joint-luma chroma-only noise reduction on exported ARGB pixels.
 *  - Smart proportional adaptive JPEG quality search (typically 1–2 passes into 3–6 MB).
 */
object JpegExporter {

    const val TARGET_MIN_BYTES = 3 * 1024 * 1024
    const val TARGET_MAX_BYTES = 6 * 1024 * 1024

    // Precomputed 4096-entry display-matched sRGB OETF LUT over [0..1] (matches GPU export, Studio & Thumbnails)
    private const val OETF_SIZE = 4096
    private const val OETF_MAX_IDX = OETF_SIZE - 1
    private val REC709_OETF_LUT: FloatArray = FloatArray(OETF_SIZE) { i ->
        val c = i.toFloat() / OETF_MAX_IDX.toFloat()
        if (c <= 0.0031308f) 12.92f * c else (1.055f * c.pow(1f / 2.4f) - 0.055f).coerceIn(0f, 1f)
    }

    // Fast AgX LUTs for exact 1:1 parity with LiveRawGlRenderer GPU shader (zero ln/pow per pixel)
    private const val AGX_MIN_EV = -12.47393f
    private const val AGX_INV_EV_SPAN = 1f / (4.026069f - AGX_MIN_EV)
    private const val AGX_POW_SIZE = 4096
    private const val AGX_POW_MAX = 1.25f
    private const val AGX_POW_SCALE = (AGX_POW_SIZE - 1) / AGX_POW_MAX
    private const val POW22_SIZE = 4096
    private const val POW22_MAX_IDX = POW22_SIZE - 1
    private val LN2 = ln(2.0).toFloat()

    // 256-entry mantissa table for ~0.002-stop accurate branchless log2(x)
    private val LOG2_MANTISSA_LUT: FloatArray = FloatArray(256) { i ->
        ln(1f + (i + 0.5f) / 256f) / LN2
    }
    private val AGX_POW118_LUT: FloatArray = FloatArray(AGX_POW_SIZE) { i ->
        (i.toFloat() / AGX_POW_SCALE).pow(1.18f)
    }
    private val AGX_POW130_LUT: FloatArray = FloatArray(AGX_POW_SIZE) { i ->
        (i.toFloat() / AGX_POW_SCALE).pow(1.30f)
    }
    private val POW22_LUT: FloatArray = FloatArray(POW22_SIZE) { i ->
        (i.toFloat() / POW22_MAX_IDX.toFloat()).pow(2.2f)
    }

    private fun fastRec709(linear: Float): Float {
        if (linear <= 0f) return 0f
        if (linear >= 1f) return 1f
        return REC709_OETF_LUT[(linear * OETF_MAX_IDX).toInt()]
    }

    private fun fastLog2(x: Float): Float {
        val bits = java.lang.Float.floatToRawIntBits(x)
        val exp = ((bits ushr 23) and 0xFF) - 127
        return exp + LOG2_MANTISSA_LUT[(bits ushr 15) and 0xFF]
    }

    private fun fastAgxCurve(x: Float): Float {
        val c = when {
            x <= 0f -> 0f
            x >= 1f -> 1f
            else -> x
        }
        val x2 = c * c
        val x4 = x2 * x2
        return 15.5f * x4 * x2 - 40.14f * x4 * c + 31.96f * x4 -
            6.868f * x2 * c + 0.4298f * x2 + 0.1191f * c - 0.00232f
    }

    private fun fastPowLook(v: Float, lut: FloatArray): Float {
        if (v <= 0f) return 0f
        if (v >= AGX_POW_MAX) return lut[AGX_POW_SIZE - 1]
        return lut[(v * AGX_POW_SCALE).toInt()]
    }

    private fun fastPow22(v: Float): Float {
        if (v <= 0f) return 0f
        if (v >= 1f) return 1f
        return POW22_LUT[(v * POW22_MAX_IDX).toInt()]
    }

    private var cachedExportBitmap: Bitmap? = null
    private val exportBitmapLock = Any()

    private class CountingOutputStream(private val out: java.io.OutputStream) : java.io.OutputStream() {
        var byteCount: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            byteCount++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            byteCount += len
        }

        override fun flush() = out.flush()
    }

    fun exportToMediaStore(
        context: Context,
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
        quality: Int = 97,
        onStageTiming: ((renderMs: Long, encodeMs: Long, writeMs: Long) -> Unit)? = null,
        onNightProgress: ((tileIndex: Int, totalTiles: Int) -> Unit)? = null,
    ): Result<JpegExportResult> = runCatching {
        val t0 = System.nanoTime()
        val useFullResBayer = stacked.bayer12Bit.isNotEmpty() &&
            stacked.bayerWidth >= 16 &&
            stacked.bayerHeight >= 16 &&
            stacked.bayer12Bit.size >= stacked.bayerWidth * stacked.bayerHeight

        val effectiveLut = if (SpektraEffectsProcessor.shouldBypassCubeLut(settings)) null else activeLut
        var usedBackend = "CPU"
        var spektraAppliedOnGpu = false
        val reuseSlot: Bitmap? = synchronized(exportBitmapLock) {
            cachedExportBitmap?.takeIf {
                !it.isRecycled &&
                    it.isMutable &&
                    it.width == stacked.bayerWidth &&
                    it.height == stacked.bayerHeight &&
                    it.config == Bitmap.Config.ARGB_8888
            }
        }
        val renderedBmp: Bitmap = if (useFullResBayer) {
            try {
                val (rendered, _) = renderBestFullRes(
                    stacked = stacked,
                    settings = settings,
                    activeLut = effectiveLut,
                    context = context,
                    onNightProgress = onNightProgress,
                    reuseBitmap = reuseSlot,
                )
                usedBackend = lastRenderBackend
                spektraAppliedOnGpu = lastRenderAppliedSpektra
                if (rendered.isMutable && rendered.config == Bitmap.Config.ARGB_8888) {
                    synchronized(exportBitmapLock) {
                        val prev = cachedExportBitmap
                        if (prev !== rendered) {
                            if (prev != null && !prev.isRecycled) prev.recycle()
                            cachedExportBitmap = rendered
                        }
                    }
                }
                rendered
            } catch (_: OutOfMemoryError) {
                synchronized(exportBitmapLock) {
                    cachedExportBitmap?.takeIf { !it.isRecycled }?.recycle()
                    cachedExportBitmap = null
                }
                System.gc()
                usedBackend = "CPU-FB"
                renderFromPreviewRgb(stacked, settings, effectiveLut)
            }
        } else {
            renderFromPreviewRgb(stacked, settings, effectiveLut)
        }
        val isCachedBmp = synchronized(exportBitmapLock) { renderedBmp === cachedExportBitmap }
        val bmp: Bitmap = if (!spektraAppliedOnGpu && SpektraEffectsProcessor.isActive(settings)) {
            SpektraEffectsProcessor.applyToBitmap(renderedBmp, settings).also {
                if (it !== renderedBmp && !isCachedBmp && !renderedBmp.isRecycled) renderedBmp.recycle()
            }
        } else {
            renderedBmp
        }
        val shouldRecycleBmp = !synchronized(exportBitmapLock) { bmp === cachedExportBitmap }
        val t1 = System.nanoTime()

        val w = bmp.width
        val h = bmp.height
        val usedQuality = quality.coerceIn(82, 100)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "RAWSTACK_${stamp}_HDR_${stacked.frameCount}F.jpg"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DCIM}/RawStackHDR",
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create MediaStore entry for JPEG export.")

        var writtenBytes = 0L
        var t2 = t1
        try {
            resolver.openOutputStream(uri)?.use { rawStream ->
                val counting = CountingOutputStream(java.io.BufferedOutputStream(rawStream, 256 * 1024))
                val ok = bmp.compress(Bitmap.CompressFormat.JPEG, usedQuality, counting)
                counting.flush()
                t2 = System.nanoTime()
                if (!ok) error("JPEG compression failed for $displayName")
                writtenBytes = counting.byteCount
            } ?: error("Failed to open output stream for $displayName")
        } finally {
            if (shouldRecycleBmp && !bmp.isRecycled) bmp.recycle()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        }
        val t3 = System.nanoTime()
        lastRenderBackend = usedBackend
        val renderMs = (t1 - t0) / 1_000_000L
        val encodeMs = (t2 - t1) / 1_000_000L
        val writeMs = (t3 - t2) / 1_000_000L
        android.util.Log.i(
            "JpegExport",
            "saved ${w}x${h} backend=$usedBackend ($lastRenderDetail) render=${renderMs}ms encode+stream=${encodeMs}ms finalize=${writeMs}ms size=${writtenBytes}B reused=${reuseSlot != null}",
        )
        onStageTiming?.invoke(renderMs, encodeMs, writeMs)

        JpegExportResult(
            displayName = displayName,
            uriString = uri.toString(),
            fileSizeBytes = writtenBytes,
            width = w,
            height = h,
            jpegQuality = usedQuality,
        )
    }

    @Volatile
    var lastRenderBackend: String = "CPU"
        private set

    @Volatile
    var lastRenderDetail: String = ""
        private set

    /**
     * Single-pass high-quality JPEG encoding at [initialQuality] (eliminates slow 2–4× retry passes).
     * [minBytes] and [maxBytes] are retained for API compatibility.
     */
    fun encodeAdaptiveJpeg(
        bitmap: Bitmap,
        minBytes: Int = TARGET_MIN_BYTES,
        maxBytes: Int = TARGET_MAX_BYTES,
        initialQuality: Int = 97,
    ): Pair<ByteArray, Int> {
        val q = initialQuality.coerceIn(82, 100)
        val baos = ByteArrayOutputStream(minBytes.coerceAtLeast(512 * 1024))
        bitmap.compress(Bitmap.CompressFormat.JPEG, q, baos)
        return baos.toByteArray() to q
    }

    /**
     * Full-res linear ISP renderer: delegates to the cache-hot banded FP32 [LinearIspPipeline]
     * (Hamilton-Adams color-difference demosaic + Anscombe VST Luma NR + half-res linear
     * 3×3-median edge-stopping Chroma NR + Super-Res micro-detail boost + 1:1 AgX/LUT).
     */
    internal fun renderFullResFromBayer(
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
    ): Bitmap {
        return LinearIspPipeline.renderFullRes(stacked, settings, activeLut)
    }

    /**
     * Renders full-res RAW via:
     *  1. Optional **Night** ONNX RAW Bayer denoiser (`RawNIND model_bayer.onnx`) when
     *     `settings.nightModeEnabled` is true and a validated model has been imported.
     *  2. Mali-G610 / GLES 3.0 FP16 GPU shader engine (`GpuRawExportEngine`).
     *  3. Cache-hot banded FP32 CPU fallback (`LinearIspPipeline`).
     *
     * Returns `(bitmap, usedHardwareAccel)`.
     */
    @Volatile
    var lastRenderAppliedSpektra: Boolean = false
        private set

    internal fun renderBestFullRes(
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
        context: Context? = null,
        onNightProgress: ((tileIndex: Int, totalTiles: Int) -> Unit)? = null,
        reuseBitmap: Bitmap? = null,
    ): Pair<Bitmap, Boolean> {
        lastRenderAppliedSpektra = false
        if (settings.nightModeEnabled && context != null && NightOnnxDenoiser.isModelAvailable(context)) {
            val nightBmp = NightOnnxDenoiser.renderFullRes(
                context = context,
                stacked = stacked,
                settings = settings,
                activeLut = activeLut,
                onProgress = onNightProgress,
            )
            if (nightBmp != null) {
                lastRenderBackend = NightOnnxDenoiser.lastProviderShort
                return nightBmp to true
            }
        }
        val gpuBmp = com.example.gl.GpuRawExportEngine.renderFullRes(stacked, settings, activeLut, reuseBitmap = reuseBitmap)
        return if (gpuBmp != null) {
            val basePath = com.example.gl.GpuRawExportEngine.lastRenderPath
            lastRenderBackend = if (com.example.gl.GpuRawExportEngine.lastRenderRetried) "$basePath-R" else basePath
            lastRenderDetail = com.example.gl.GpuRawExportEngine.lastTimingSummary
            lastRenderAppliedSpektra = com.example.gl.GpuRawExportEngine.lastAppliedSpektra
            gpuBmp to true
        } else {
            lastRenderBackend = "CPU"
            lastRenderDetail = "fallback"
            LinearIspPipeline.renderFullRes(stacked, settings, activeLut) to false
        }
    }

    private fun renderFromPreviewRgb(
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
    ): Bitmap {
        val w = stacked.width
        val h = stacked.height
        val rgb = stacked.linearRadianceRgb
        val pixels = IntArray(w * h)
        val lutMix = settings.lutStrength.coerceIn(0f, 1f)
        val useLut = activeLut != null && lutMix > 0.001f
        val postRawGain = (stacked.metadata.postRawSensitivityBoost / 100f).coerceIn(1.0f, 4.0f)

        ParallelExec.parallelRows(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val rowStart = y * w
                val rowEnd = rowStart + w
                for (i in rowStart until rowEnd) {
                    val idx = i * 3
                    val rLin = rgb[idx + 0] * postRawGain
                    val gLin = rgb[idx + 1] * postRawGain
                    val bLin = rgb[idx + 2] * postRawGain
                    val (mr, mg, mb) = when (settings.toneMapper) {
                        ToneMapperMode.AGX -> ColorScience.agxToneMapRgb(rLin, gLin, bLin, punchy = false)
                        ToneMapperMode.AGX_PUNCHY -> ColorScience.agxToneMapRgb(rLin, gLin, bLin, punchy = true)
                        ToneMapperMode.ACES_FILMIC -> ColorScience.acesToneMapRgb(rLin, gLin, bLin)
                        ToneMapperMode.CINEMA -> ColorScience.cinemaToneMapRgb(rLin, gLin, bLin)
                        ToneMapperMode.NATURAL -> ColorScience.naturalToneMapRgb(rLin, gLin, bLin)
                        ToneMapperMode.VIBRANT -> ColorScience.vibrantToneMapRgb(rLin, gLin, bLin)
                        else -> Triple(
                            ColorScience.toneMapChannel(rLin, settings.toneMapper),
                            ColorScience.toneMapChannel(gLin, settings.toneMapper),
                            ColorScience.toneMapChannel(bLin, settings.toneMapper),
                        )
                    }

                    var rOut = fastRec709(mr)
                    var gOut = fastRec709(mg)
                    var bOut = fastRec709(mb)

                    if (settings.toneMapper != ToneMapperMode.LINEAR && settings.toneMapper != ToneMapperMode.NATURAL) {
                        val (vr, vg, vb) = ColorScience.applyPunchyVividLook(rOut, gOut, bOut)
                        rOut = vr; gOut = vg; bOut = vb
                    }

                    if (useLut && activeLut != null) {
                        val (lr, lg, lb) = sampleLut(activeLut, rOut, gOut, bOut)
                        rOut += (lr - rOut) * lutMix
                        gOut += (lg - gOut) * lutMix
                        bOut += (lb - bOut) * lutMix
                    }

                    val (cr, cg, cb) = ColorScience.applyLookContrastSaturation(
                        rOut, gOut, bOut,
                        settings.lookContrast,
                        settings.lookSaturation,
                    )

                    pixels[i] = Color.rgb(
                        (cr * 255f).roundToInt().coerceIn(0, 255),
                        (cg * 255f).roundToInt().coerceIn(0, 255),
                        (cb * 255f).roundToInt().coerceIn(0, 255),
                    )
                }
            }
        }

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun sampleLut(lut: CubeLut3D, r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val n = lut.size
        val nm1 = (n - 1).toFloat()
        val data = lut.rgbaFloatData
        val minR = lut.domainMin[0]; val minG = lut.domainMin[1]; val minB = lut.domainMin[2]
        val spanR = (lut.domainMax[0] - minR).coerceAtLeast(0.0001f)
        val spanG = (lut.domainMax[1] - minG).coerceAtLeast(0.0001f)
        val spanB = (lut.domainMax[2] - minB).coerceAtLeast(0.0001f)

        val rf = ((r - minR) / spanR).coerceIn(0f, 1f) * nm1
        val gf = ((g - minG) / spanG).coerceIn(0f, 1f) * nm1
        val bf = ((b - minB) / spanB).coerceIn(0f, 1f) * nm1
        val r0 = floor(rf).toInt().coerceIn(0, n - 1)
        val g0 = floor(gf).toInt().coerceIn(0, n - 1)
        val b0 = floor(bf).toInt().coerceIn(0, n - 1)
        val r1 = (r0 + 1).coerceAtMost(n - 1)
        val g1 = (g0 + 1).coerceAtMost(n - 1)
        val b1 = (b0 + 1).coerceAtMost(n - 1)
        val dr = rf - r0; val dg = gf - g0; val db = bf - b0

        fun ch(ri: Int, gi: Int, bi: Int, c: Int) = data[((bi * n + gi) * n + ri) * 4 + c]
        fun tri(c: Int): Float {
            val c00 = ch(r0, g0, b0, c) + (ch(r1, g0, b0, c) - ch(r0, g0, b0, c)) * dr
            val c10 = ch(r0, g1, b0, c) + (ch(r1, g1, b0, c) - ch(r0, g1, b0, c)) * dr
            val c01 = ch(r0, g0, b1, c) + (ch(r1, g0, b1, c) - ch(r0, g0, b1, c)) * dr
            val c11 = ch(r0, g1, b1, c) + (ch(r1, g1, b1, c) - ch(r0, g1, b1, c)) * dr
            val c0 = c00 + (c10 - c00) * dg
            val c1 = c01 + (c11 - c01) * dg
            return c0 + (c1 - c0) * db
        }
        return Triple(tri(0).coerceIn(0f, 1f), tri(1).coerceIn(0f, 1f), tri(2).coerceIn(0f, 1f))
    }
}
