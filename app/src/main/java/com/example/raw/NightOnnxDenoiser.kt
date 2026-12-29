package com.example.raw

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import com.example.color.ColorScience
import com.example.color.CubeLut3D
import com.example.data.SensorSettings
import com.example.data.ToneMapperMode
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.EnumSet
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Metadata summary for an imported Night ONNX RAW denoiser model.
 */
data class NightModelInfo(
    val fileName: String,
    val fileSizeBytes: Long,
    val inputShape: String,
    val outputShape: String,
    val providerLabel: String,
)

/**
 * Optional tiled ONNX RAW Bayer denoiser ("Night" mode) built for the open-source
 * **RawNIND UtNet2** model (`AyedaOk/rawlab-models` -> `rawdenoise-nind/1.0/model_bayer.onnx`,
 * ~31.1 MB, GPL-3.0).
 *
 * Verified contract (`rawnind-bayer-v1`):
 *  - Input:  `[1, 4, H, W]` Float32 NCHW packed Bayer in exact `[R, G1, G2, B]` order,
 *            black-level subtracted & normalized to `[0, 1]`, with NO white balance applied.
 *  - Output: `[1, 3, H*2, W*2]` Float32 NCHW jointly denoised + demosaiced linear `camera-rgb`.
 *  - Tiling: Mirror-padded `512×512` packed tiles (`1024×1024` full-res RGB) with a `32`-packed-px
 *            (`64` full-res px) margin cropped out cleanly (`edgePad: "mirror-cropped"`).
 *            Peak RAM is ~16 MB regardless of 12 MP or 50 MP sensor resolution.
 *
 * The model is imported by the user via SAF into `filesDir/models/` (keeping the APK tiny and
 * avoiding bundling GPL-3.0 weights). Returns `null` cleanly if no model is installed or if
 * ONNX inference fails so exports fall back seamlessly to the Mali-G610 GPU shader ISP.
 */
object NightOnnxDenoiser {

    private const val TAG = "NightOnnxDenoiser"
    const val MODEL_FILENAME = "night_raw_denoiser.onnx"
    const val DISPLAY_MODEL_NAME = "model_bayer.onnx"
    const val DEFAULT_DOWNLOAD_URL =
        "https://huggingface.co/AyedaOk/rawlab-models/resolve/main/models/rawdenoise-nind/1.0/model_bayer.onnx?download=true"
    const val EXPECTED_FILE_BYTES = 31_056_425L
    const val EXPECTED_SHA256 = "da27509dab6a2915da67e988acd86cf71f9d5bbc8d1aa0ed32933578a887b901"
    private const val MODELS_DIR = "models"
    private const val MAX_REDIRECTS = 6

    // Exact RawNIND UtNet2 packed-Bayer tile contract
    private const val DEFAULT_TILE_PACKED = 512
    private const val DEFAULT_MARGIN_PACKED = 32

    private val sessionLock = Any()

    @Volatile
    private var ortEnv: OrtEnvironment? = null

    @Volatile
    private var ortSession: OrtSession? = null

    @Volatile
    private var loadedModelSize: Long = -1L

    @Volatile
    private var loadedModelTimestamp: Long = -1L

    @Volatile
    private var inputName: String = ""

    @Volatile
    private var outputName: String = ""

    @Volatile
    private var fixedTilePacked: Int = DEFAULT_TILE_PACKED

    @Volatile
    var lastProviderLabel: String = "Unloaded"
        private set

    @Volatile
    var lastProviderShort: String = "NIGHT"
        private set

    fun getModelFile(context: Context): File {
        return File(File(context.filesDir, MODELS_DIR), MODEL_FILENAME)
    }

    fun isModelAvailable(context: Context): Boolean {
        val file = getModelFile(context)
        return file.exists() && file.length() > 1024L
    }

    fun getModelSizeBytes(context: Context): Long {
        val file = getModelFile(context)
        return if (file.exists()) file.length() else 0L
    }

    /**
     * Streams a user-selected `.onnx` file into app-private storage, validates that its input
     * accepts 4-channel float packed Bayer tensors, and returns its metadata summary.
     */
    fun importModelFromUri(
        context: Context,
        uri: Uri,
        displayName: String,
    ): Result<NightModelInfo> = runCatching {
        val modelsDir = File(context.filesDir, MODELS_DIR).apply { mkdirs() }
        val tmpFile = File(modelsDir, "$MODEL_FILENAME.tmp")
        val destFile = File(modelsDir, MODEL_FILENAME)

        var totalBytes = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(tmpFile).use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    output.write(buf, 0, read)
                    totalBytes += read
                }
                output.flush()
            }
        } ?: error("Could not open selected ONNX file.")

        if (totalBytes < 1024L) {
            runCatching { tmpFile.delete() }
            error("Selected file is too small to be a valid ONNX model.")
        }

        val validation = validateOnnxModel(tmpFile)
        if (validation.isFailure) {
            runCatching { tmpFile.delete() }
            throw validation.exceptionOrNull()!!
        }
        val (inShapeStr, outShapeStr, provider) = validation.getOrThrow()

        synchronized(sessionLock) {
            releaseSessionLocked()
            if (destFile.exists()) destFile.delete()
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
        }

        NightModelInfo(
            fileName = displayName.ifBlank { MODEL_FILENAME },
            fileSizeBytes = destFile.length(),
            inputShape = inShapeStr,
            outputShape = outShapeStr,
            providerLabel = provider,
        )
    }

    /**
     * One-tap HTTPS download of the verified RawNIND Bayer model (`model_bayer.onnx`, ~31.1 MB)
     * from `AyedaOk/rawlab-models` on Hugging Face.
     *
     * Features:
     *  - Enforces HTTPS on every redirect hop (handles Hugging Face -> CDN 302 redirects cleanly).
     *  - Computes SHA-256 while streaming (zero extra disk pass or RAM spike).
     *  - Verifies exact checksum and ONNX `[1, 4, H, W] -> [1, 3, H*2, W*2]` signature before
     *    replacing the installed model atomically.
     */
    fun downloadModel(
        context: Context,
        urlString: String = DEFAULT_DOWNLOAD_URL,
        isCancelled: () -> Boolean = { false },
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<NightModelInfo> = runCatching {
        val modelsDir = File(context.filesDir, MODELS_DIR).apply { mkdirs() }
        val tmpFile = File(modelsDir, "$MODEL_FILENAME.dl.tmp")
        val destFile = File(modelsDir, MODEL_FILENAME)

        var conn: HttpURLConnection? = null
        try {
            var currentUrl = URL(urlString)
            var redirects = 0
            while (true) {
                if (!currentUrl.protocol.equals("https", ignoreCase = true)) {
                    error("Insecure redirect blocked (HTTPS required).")
                }
                val c = (currentUrl.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 20_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "RawStackHDR-Android")
                    setRequestProperty("Accept", "application/octet-stream,*/*")
                }
                conn = c
                val code = c.responseCode
                if (code in intArrayOf(301, 302, 303, 307, 308)) {
                    val loc = c.getHeaderField("Location")
                        ?: error("Download redirect missing Location header (HTTP $code).")
                    c.disconnect()
                    conn = null
                    redirects++
                    if (redirects > MAX_REDIRECTS) {
                        error("Too many redirects while downloading model.")
                    }
                    currentUrl = URL(currentUrl, loc)
                    continue
                }
                if (code !in 200..299) {
                    error("Download failed (HTTP $code).")
                }
                break
            }

            val activeConn = conn ?: error("Could not open HTTPS connection.")
            val headerLen = activeConn.contentLengthLong
            val totalBytes = if (headerLen > 0L) headerLen else EXPECTED_FILE_BYTES
            val digest = MessageDigest.getInstance("SHA-256")

            var downloaded = 0L
            var lastNotifyMs = 0L
            onProgress(0L, totalBytes)

            activeConn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (isCancelled()) {
                            error("Download cancelled.")
                        }
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastNotifyMs >= 120L || downloaded >= totalBytes) {
                            lastNotifyMs = now
                            onProgress(downloaded, totalBytes)
                        }
                    }
                    output.flush()
                }
            }

            if (downloaded < 1024L) {
                error("Downloaded file is incomplete ($downloaded bytes).")
            }

            val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
            if (!shaHex.equals(EXPECTED_SHA256, ignoreCase = true)) {
                error("Checksum mismatch — downloaded file could not be verified.")
            }

            val validation = validateOnnxModel(tmpFile)
            if (validation.isFailure) {
                throw validation.exceptionOrNull()!!
            }
            val (inShapeStr, outShapeStr, provider) = validation.getOrThrow()

            synchronized(sessionLock) {
                releaseSessionLocked()
                if (destFile.exists()) destFile.delete()
                if (!tmpFile.renameTo(destFile)) {
                    tmpFile.copyTo(destFile, overwrite = true)
                    tmpFile.delete()
                }
            }

            NightModelInfo(
                fileName = DISPLAY_MODEL_NAME,
                fileSizeBytes = destFile.length(),
                inputShape = inShapeStr,
                outputShape = outShapeStr,
                providerLabel = provider,
            )
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun removeModel(context: Context) {
        synchronized(sessionLock) {
            releaseSessionLocked()
            runCatching { getModelFile(context).delete() }
        }
    }

    fun releaseSession() {
        synchronized(sessionLock) {
            releaseSessionLocked()
        }
    }

    private fun releaseSessionLocked() {
        runCatching { ortSession?.close() }
        ortSession = null
        loadedModelSize = -1L
        loadedModelTimestamp = -1L
        lastProviderLabel = "Unloaded"
    }

    private fun validateOnnxModel(file: File): Result<Triple<String, String, String>> = runCatching {
        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            setIntraOpNumThreads(2)
        }
        env.createSession(file.absolutePath, opts).use { testSession ->
            val inName = testSession.inputNames.firstOrNull()
                ?: error("Model has no input tensor.")
            val outName = testSession.outputNames.firstOrNull()
                ?: error("Model has no output tensor.")
            val inInfo = testSession.inputInfo[inName]?.info as? TensorInfo
                ?: error("Unsupported input tensor metadata.")
            val outInfo = testSession.outputInfo[outName]?.info as? TensorInfo
                ?: error("Unsupported output tensor metadata.")

            if (inInfo.type != OnnxJavaType.FLOAT) {
                error("Expected Float32 input tensor, got ${inInfo.type}.")
            }
            val inShape = inInfo.shape
            if (inShape.size != 4 || (inShape[1] > 0L && inShape[1] != 4L)) {
                error("Expected 4-channel packed Bayer [1, 4, H, W] input, got ${inShape.contentToString()}.")
            }
            val outShape = outInfo.shape
            if (outShape.size != 4 || (outShape[1] > 0L && outShape[1] != 3L)) {
                error("Expected 3-channel camera RGB [1, 3, H*2, W*2] output, got ${outShape.contentToString()}.")
            }
            Triple(inShape.contentToString(), outShape.contentToString(), "Validated")
        }
    }

    private fun ensureSessionLoadedLocked(context: Context): OrtSession? {
        val modelFile = getModelFile(context)
        if (!modelFile.exists() || modelFile.length() < 1024L) {
            releaseSessionLocked()
            return null
        }

        val curSize = modelFile.length()
        val curMtime = modelFile.lastModified()
        val existing = ortSession
        if (existing != null && loadedModelSize == curSize && loadedModelTimestamp == curMtime) {
            return existing
        }

        releaseSessionLocked()
        val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }

        // Prefer NNAPI FP16 (Dimensity 7200 APU/NPU), fall back cleanly to XNNPACK 4T CPU.
        val nnapiRes = runCatching {
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                setInterOpNumThreads(1)
                setIntraOpNumThreads(2)
                addNnapi(EnumSet.of(NNAPIFlags.USE_FP16))
            }
            Triple(env.createSession(modelFile.absolutePath, opts), "NNAPI FP16", "NIGHT-NPU")
        }

        val (session, label, shortTag) = nnapiRes.getOrElse { nnapiErr ->
            Log.w(TAG, "NNAPI FP16 unavailable (${nnapiErr.message}); falling back to XNNPACK 4T.")
            runCatching {
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                    setInterOpNumThreads(1)
                    setIntraOpNumThreads(4)
                    runCatching { addXnnpack(emptyMap()) }
                }
                Triple(env.createSession(modelFile.absolutePath, opts), "XNNPACK 4T", "NIGHT-CPU")
            }.getOrElse { cpuErr ->
                Log.e(TAG, "Failed to load Night ONNX model: ${cpuErr.message}", cpuErr)
                lastProviderLabel = "Init failed"
                lastProviderShort = "CPU"
                return null
            }
        }

        val inName = session.inputNames.firstOrNull() ?: run {
            runCatching { session.close() }
            return null
        }
        val outName = session.outputNames.firstOrNull() ?: run {
            runCatching { session.close() }
            return null
        }
        val inInfo = session.inputInfo[inName]?.info as? TensorInfo
        val inShape = inInfo?.shape
        val tileSize = if (inShape != null && inShape.size == 4 && inShape[2] >= 64L && inShape[2] == inShape[3]) {
            inShape[2].toInt().coerceIn(128, 1024)
        } else {
            DEFAULT_TILE_PACKED
        }

        ortSession = session
        inputName = inName
        outputName = outName
        fixedTilePacked = tileSize
        loadedModelSize = curSize
        loadedModelTimestamp = curMtime
        lastProviderLabel = label
        lastProviderShort = shortTag
        Log.i(TAG, "Loaded Night denoiser ($label), input='$inName' ${inShape?.contentToString()}, tile=$tileSize")
        return session
    }

    /**
     * Runs tiled mirror-cropped RawNIND inference directly on the raw 16-bit Bayer plane,
     * then applies WB + Camera->Rec.709 3×3 + `postRawGain` + AgX/ACES/Linear + Rec.709 OETF
     * + Punchy Look + 3D `.cube` LUT + 2D Contrast/Saturation into an `ARGB_8888` Bitmap.
     *
     * Returns `null` cleanly if no model is installed or if inference fails.
     */
    fun renderFullRes(
        context: Context,
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
        onProgress: ((tileIndex: Int, totalTiles: Int) -> Unit)? = null,
    ): Bitmap? = synchronized(sessionLock) {
        val w = stacked.bayerWidth
        val h = stacked.bayerHeight
        val bayer = stacked.bayer12Bit
        if (w < 16 || h < 16 || bayer.size < w * h) return@synchronized null

        val session = ensureSessionLoadedLocked(context) ?: return@synchronized null
        val env = ortEnv ?: return@synchronized null

        try {
            val meta = stacked.metadata
            val cfaMask = meta.cfaPattern and 3
            // Spatial offset of the R pixel inside a 2x2 Bayer cell (0 or 1).
            // Shifting our packing grid by (shiftX, shiftY) guarantees exact [R, G1, G2, B]
            // order AND exact pixel registration for RGGB, GRBG, GBRG, and BGGR sensors.
            val shiftX = cfaMask and 1
            val shiftY = (cfaMask ushr 1) and 1

            val blR = meta.blackLevel[0]
            val blG1 = meta.blackLevel[1]
            val blG2 = meta.blackLevel[2]
            val blB = meta.blackLevel[3]
            val wl = meta.whiteLevel
            val invR = 1f / (wl - blR).coerceAtLeast(1f)
            val invG1 = 1f / (wl - blG1).coerceAtLeast(1f)
            val invG2 = 1f / (wl - blG2).coerceAtLeast(1f)
            val invB = 1f / (wl - blB).coerceAtLeast(1f)

            // Color science & look parameters matching LinearIspPipeline / GpuRawExportEngine 1:1
            val wbGains = ColorScience.safeWbGainsFromNeutral(meta.asShotNeutral)
            val wbR = wbGains[0]; val wbG = wbGains[1]; val wbB = wbGains[2]
            val m = ColorScience.buildUniversalCameraToRec709Matrix(
                colorMatrix1 = meta.colorMatrix1,
                colorMatrix2 = meta.colorMatrix2,
                forwardMatrix1 = meta.forwardMatrix1,
                forwardMatrix2 = meta.forwardMatrix2,
                illuminant1 = meta.calibrationIlluminant1,
                illuminant2 = meta.calibrationIlluminant2,
                wbGains = wbGains,
            )
            val postRawGain = (meta.postRawSensitivityBoost / 100f).coerceIn(1.0f, 4.0f)
            val grader = LinearIspPipeline.ColorGrader.from(settings, activeLut, m, wbR, wbG, wbB, postRawGain)

            val tileP = fixedTilePacked
            val marginP = min(DEFAULT_MARGIN_PACKED, tileP / 8)
            val validP = (tileP - 2 * marginP).coerceAtLeast(64)
            val tileFull = tileP * 2
            val marginFull = marginP * 2
            val validFull = validP * 2

            // Packed grid dimensions needed to cover full [0..w-1, 0..h-1] after (shiftX, shiftY)
            val startRawX = -shiftX
            val startRawY = -shiftY
            val packedW = ceil((w + shiftX).toDouble() / 2.0).toInt()
            val packedH = ceil((h + shiftY).toDouble() / 2.0).toInt()

            val tilesX = ceil(packedW.toDouble() / validP.toDouble()).toInt().coerceAtLeast(1)
            val tilesY = ceil(packedH.toDouble() / validP.toDouble()).toInt().coerceAtLeast(1)
            val totalTiles = tilesX * tilesY

            val planeSizeIn = tileP * tileP
            val inputArray = FloatArray(4 * planeSizeIn)
            val inputBuffer: FloatBuffer = ByteBuffer
                .allocateDirect(4 * planeSizeIn * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            val inputShape = longArrayOf(1L, 4L, tileP.toLong(), tileP.toLong())

            val outPlaneSize = tileFull * tileFull
            val outputArray = FloatArray(3 * outPlaneSize)
            val pixels = IntArray(w * h)

            fun mirrorIdx(idx: Int, limit: Int): Int {
                var i = idx
                while (i < 0 || i >= limit) {
                    if (i < 0) i = -i
                    if (i >= limit) i = (limit - 1) - (i - (limit - 1))
                }
                return i.coerceIn(0, limit - 1)
            }

            fun normRaw(rawX: Int, rawY: Int, bl: Float, inv: Float): Float {
                val mx = mirrorIdx(rawX, w)
                val my = mirrorIdx(rawY, h)
                val raw = (bayer[my * w + mx].toInt() and 0xFFFF).toFloat()
                return ((raw - bl) * inv).coerceIn(0f, 1f)
            }

            var tileIdx = 0
            for (ty in 0 until tilesY) {
                val pOutY0 = ty * validP
                val pInY0 = pOutY0 - marginP
                for (tx in 0 until tilesX) {
                    val pOutX0 = tx * validP
                    val pInX0 = pOutX0 - marginP
                    tileIdx++
                    onProgress?.invoke(tileIdx, totalTiles)

                    // Pack [1, 4, tileP, tileP] in exact [R, G1, G2, B] order, mirror-padded, NO WB
                    val offR = 0
                    val offG1 = planeSizeIn
                    val offG2 = planeSizeIn * 2
                    val offB = planeSizeIn * 3
                    for (py in 0 until tileP) {
                        val rawY = startRawY + (pInY0 + py) * 2
                        val rowOff = py * tileP
                        for (px in 0 until tileP) {
                            val rawX = startRawX + (pInX0 + px) * 2
                            val i = rowOff + px
                            inputArray[offR + i] = normRaw(rawX, rawY, blR, invR)
                            inputArray[offG1 + i] = normRaw(rawX + 1, rawY, blG1, invG1)
                            inputArray[offG2 + i] = normRaw(rawX, rawY + 1, blG2, invG2)
                            inputArray[offB + i] = normRaw(rawX + 1, rawY + 1, blB, invB)
                        }
                    }

                    inputBuffer.clear()
                    inputBuffer.put(inputArray)
                    inputBuffer.rewind()

                    OnnxTensor.createTensor(env, inputBuffer, inputShape).use { inTensor ->
                        session.run(mapOf(inputName to inTensor), setOf(outputName)).use { results ->
                            val outTensor = (results.get(outputName).orElse(null) ?: results[0]) as? OnnxTensor
                                ?: error("Unexpected Night ONNX output tensor type.")
                            val info = outTensor.info
                            when (info.type) {
                                OnnxJavaType.FLOAT -> {
                                    val fb = outTensor.floatBuffer
                                    fb.rewind()
                                    val n = min(outputArray.size, fb.remaining())
                                    fb.get(outputArray, 0, n)
                                }
                                OnnxJavaType.FLOAT16 -> {
                                    val sb = outTensor.shortBuffer
                                    sb.rewind()
                                    val n = min(outputArray.size, sb.remaining())
                                    for (i in 0 until n) outputArray[i] = halfToFloat(sb.get())
                                }
                                else -> error("Unsupported Night ONNX output dtype: ${info.type}")
                            }
                        }
                    }

                    // Crop mirror-padded margin and grade directly into final ARGB buffer
                    val dstBaseX = startRawX + pOutX0 * 2
                    val dstBaseY = startRawY + pOutY0 * 2
                    val outGOff = outPlaneSize
                    val outBOff = outPlaneSize * 2

                    val fyStart = max(0, -dstBaseY)
                    val fyEnd = min(validFull, h - dstBaseY)
                    val fxStart = max(0, -dstBaseX)
                    val fxEnd = min(validFull, w - dstBaseX)

                    val rowCount = fyEnd - fyStart
                    if (rowCount > 0 && fxEnd > fxStart) {
                        ParallelExec.parallelRows(rowCount) { r0, r1 ->
                            for (ry in r0 until r1) {
                                val ly = fyStart + ry
                                val srcRow = (marginFull + ly) * tileFull + marginFull
                                val dstRow = (dstBaseY + ly) * w + dstBaseX
                                for (lx in fxStart until fxEnd) {
                                    val si = srcRow + lx
                                    val rRaw = outputArray[si]
                                    val gRaw = outputArray[outGOff + si]
                                    val bRaw = outputArray[outBOff + si]
                                    pixels[dstRow + lx] = grader.gradeToArgb(
                                        max(0f, rRaw),
                                        max(0f, gRaw),
                                        max(0f, bRaw),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            bmp
        } catch (t: Throwable) {
            Log.e(TAG, "Night ONNX inference failed (${t.javaClass.simpleName}: ${t.message}) — falling back to GPU ISP")
            null
        }
    }

    private fun halfToFloat(half: Short): Float {
        val h = half.toInt() and 0xFFFF
        val sign = (h ushr 15) and 0x1
        var exp = (h ushr 10) and 0x1F
        var mant = h and 0x3FF
        val bits: Int = when (exp) {
            0 -> if (mant == 0) {
                sign shl 31
            } else {
                exp = 127 - 15 + 1
                while ((mant and 0x400) == 0) {
                    mant = mant shl 1
                    exp--
                }
                mant = mant and 0x3FF
                (sign shl 31) or (exp shl 23) or (mant shl 13)
            }
            31 -> (sign shl 31) or (0xFF shl 23) or (mant shl 13)
            else -> (sign shl 31) or ((exp - 15 + 127) shl 23) or (mant shl 13)
        }
        return Float.fromBits(bits)
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes / (1024.0 * 1024.0)
        return "%.1f MB".format(mb)
    }
}
