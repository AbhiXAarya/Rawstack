package com.example.portrait

import ai.onnxruntime.providers.NNAPIFlags
import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.util.EnumSet
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.util.Log
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.SegmentationMask
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight Stage-A live preview segmentation mask produced by ML Kit
 * STREAM_MODE (raw-size mask, pooled buffer reused across frames).
 */
data class PortraitLiveMask(
    val maskData: FloatArray,
    val width: Int,
    val height: Int,
    val timestampMs: Long,
)

/**
 * High-resolution Stage-B capture result holding normalized DA3-SMALL depth map
 * and high-res ML Kit SINGLE_IMAGE_MODE selfie mask for instant GPU bokeh re-rendering.
 *
 * Depth convention: `0.0f` = farthest background, `1.0f` = closest foreground.
 * Mask convention:  `0.0f` = background, `1.0f` = subject (>0.85 sharp, 0.15..0.85 hair feather).
 */
data class PortraitCaptureMaps(
    val sourceBitmap: Bitmap,
    val depthData: FloatArray,
    val depthWidth: Int,
    val depthHeight: Int,
    val maskData: FloatArray,
    val maskWidth: Int,
    val maskHeight: Int,
    val usedDepthModel: Boolean,
    val executionProvider: String,
    val inferenceTimeMs: Long,
)

/**
 * Power- & Speed-Optimized Two-Stage Portrait Bokeh Pipeline tuned for the
 * MediaTek Dimensity 7200 (Vivo T3):
 *
 * - **Lazy Lifecycle:** Initializes ONNX `OrtSession` only when entering Portrait mode
 *   and releases all native sessions + pooled buffers when switching back to Photo/Burst.
 * - **Hardware Acceleration:** Prioritizes NNAPI (MediaTek APU/NPU) with XNNPACK
 *   (`intraOpNumThreads = 4`) CPU fallback if NNAPI is unavailable or rejects a node.
 * - **Stage A (Live Viewfinder):** Runs ONLY ML Kit Selfie Segmentation (`STREAM_MODE`,
 *   `enableRawSizeMask`). Uses non-blocking keep-only-latest drop gating so stale frames
 *   never pile up on CPU/GPU queues.
 * - **Stage B (Shutter Capture):** Runs FP16 DA3-SMALL (504×504 ImageNet-normalized) and
 *   high-res ML Kit Selfie Segmentation (`SINGLE_IMAGE_MODE`) concurrently via coroutines
 *   while reusing pre-allocated `FloatBuffer`, `IntArray`, and `Bitmap` pools.
 */
class PortraitProcessor(context: Context) {

    private val appContext = context.applicationContext
    private val tag = "PortraitProcessor"

    private val sessionLock = Mutex()
    private val liveSegBusy = AtomicBoolean(false)

    // Lazy native ML resources (null whenever user is outside Portrait mode)
    @Volatile
    private var ortEnv: OrtEnvironment? = null

    @Volatile
    private var ortSession: OrtSession? = null

    @Volatile
    private var inputName: String = "pixel_values"

    @Volatile
    private var inputRank: Int = 5

    @Volatile
    private var depthOutputName: String = "predicted_depth"

    @Volatile
    private var liveSegmenter: Segmenter? = null

    @Volatile
    private var captureSegmenter: Segmenter? = null

    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    private val _isDepthModelReady = MutableStateFlow(false)
    val isDepthModelReady: StateFlow<Boolean> = _isDepthModelReady.asStateFlow()

    private val _activeProvider = MutableStateFlow("Inactive")
    val activeProvider: StateFlow<String> = _activeProvider.asStateFlow()

    // ---- Pre-allocated reusable memory pools (zero GC stalls across captures) ----
    private var pooledModelBitmap: Bitmap? = null
    private val modelCanvas = Canvas()
    private val modelPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val modelMatrix = Matrix()
    private val pooledPixels504 = IntArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE)
    private val pooledInputArray = FloatArray(3 * MODEL_INPUT_SIZE * MODEL_INPUT_SIZE)
    private val pooledInputBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(3 * MODEL_INPUT_SIZE * MODEL_INPUT_SIZE * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
    private val pooledDepthRaw = FloatArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE)
    private val pooledDepthNorm = FloatArray(MODEL_INPUT_SIZE * MODEL_INPUT_SIZE)

    private var pooledLiveMask = FloatArray(0)
    private var pooledCaptureMask = FloatArray(0)
    private val liveSegBitmapLock = Any()

    /**
     * Lazily initializes ML Kit segmenters and the ONNX DA3-SMALL session.
     * Safe to call repeatedly; returns immediately if already active.
     */
    suspend fun activate() = withContext(Dispatchers.IO) {
        sessionLock.withLock {
            if (_isActive.value) return@withLock

            ensureModelPools()
            initSegmentersLocked()
            initOnnxDepthSessionLocked()
            _isActive.value = true
        }
    }

    /**
     * Immediately releases ONNX Runtime session, ML Kit segmenters, and pooled
     * bitmaps when leaving Portrait mode to reclaim RAM and stop thermal/battery load.
     */
    suspend fun deactivate() = withContext(Dispatchers.IO) {
        sessionLock.withLock {
            releaseLocked()
        }
    }

    /**
     * Synchronous release hook suitable for `ViewModel.onCleared()`.
     */
    fun release() {
        runCatching {
            liveSegmenter?.close()
            captureSegmenter?.close()
            ortSession?.close()
            pooledModelBitmap?.recycle()
        }
        liveSegmenter = null
        captureSegmenter = null
        ortSession = null
        ortEnv = null
        pooledModelBitmap = null
        pooledLiveMask = FloatArray(0)
        pooledCaptureMask = FloatArray(0)
        _isActive.value = false
        _isDepthModelReady.value = false
        _activeProvider.value = "Inactive"
    }

    private fun releaseLocked() {
        runCatching { liveSegmenter?.close() }
        runCatching { captureSegmenter?.close() }
        runCatching { ortSession?.close() }
        runCatching { pooledModelBitmap?.recycle() }
        liveSegmenter = null
        captureSegmenter = null
        ortSession = null
        ortEnv = null
        pooledModelBitmap = null
        pooledLiveMask = FloatArray(0)
        pooledCaptureMask = FloatArray(0)
        _isActive.value = false
        _isDepthModelReady.value = false
        _activeProvider.value = "Inactive"
        Log.i(tag, "Portrait ML sessions released.")
    }

    private fun ensureModelPools() {
        val existing = pooledModelBitmap
        if (existing == null || existing.isRecycled) {
            pooledModelBitmap = Bitmap.createBitmap(
                MODEL_INPUT_SIZE,
                MODEL_INPUT_SIZE,
                Bitmap.Config.ARGB_8888,
            )
        }
    }

    private fun initSegmentersLocked() {
        if (liveSegmenter == null) {
            val liveOpts = SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                .enableRawSizeMask()
                .build()
            liveSegmenter = Segmentation.getClient(liveOpts)
        }
        if (captureSegmenter == null) {
            val capOpts = SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .enableRawSizeMask()
                .build()
            captureSegmenter = Segmentation.getClient(capOpts)
        }
    }

    private fun initOnnxDepthSessionLocked() {
        if (ortSession != null) return

        val modelFile = ensureAssetModelCopied() ?: run {
            _isDepthModelReady.value = false
            _activeProvider.value = "ML Kit only (missing $MODEL_ASSET_NAME)"
            Log.w(tag, "Asset $MODEL_ASSET_NAME not found; running ML Kit fallback depth until model is added.")
            return
        }

        val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }

        // Attempt 1: Prioritize NNAPI for MediaTek Dimensity 7200 APU/NPU acceleration
        val nnapiResult = runCatching {
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                setInterOpNumThreads(1)
                setIntraOpNumThreads(2)
                addNnapi(EnumSet.of(NNAPIFlags.USE_FP16))
            }
            val session = env.createSession(modelFile.absolutePath, opts)
            session to "NNAPI FP16 (APU/NPU)"
        }

        val (session, providerLabel) = nnapiResult.getOrElse { nnapiErr ->
            Log.w(tag, "NNAPI unavailable (${nnapiErr.message}); falling back to XNNPACK 4T CPU.")
            // Attempt 2: XNNPACK tuned for Dimensity 7200 (2×A715 + 2×A510 balanced workers)
            runCatching {
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                    setInterOpNumThreads(1)
                    setIntraOpNumThreads(4)
                    runCatching { addXnnpack(emptyMap()) }
                }
                val cpuSession = env.createSession(modelFile.absolutePath, opts)
                cpuSession to "XNNPACK (4 threads)"
            }.getOrElse { cpuErr ->
                Log.e(tag, "Failed to initialize ONNX DA3-SMALL session: ${cpuErr.message}", cpuErr)
                _isDepthModelReady.value = false
                _activeProvider.value = "ML Kit only (ONNX init failed)"
                return
            }
        }

        ortSession = session
        inputName = session.inputNames.firstOrNull() ?: "pixel_values"
        val inShape = (session.inputInfo[inputName]?.info as? ai.onnxruntime.TensorInfo)?.shape
        inputRank = if (inShape != null && inShape.size == 4) 4 else 5
        depthOutputName = session.outputNames.firstOrNull { it.contains("depth", ignoreCase = true) }
            ?: session.outputNames.firstOrNull()
            ?: "predicted_depth"
        _isDepthModelReady.value = true
        _activeProvider.value = providerLabel
        Log.i(tag, "Initialized DA3-SMALL ($providerLabel), input='$inputName' (${inputRank}D), output='$depthOutputName'")
    }

    /**
     * Copies `depth_anything_v3_small_fp16.onnx` from app assets to internal filesDir
     * (only when absent or size differs) so ONNX Runtime can mmap it with minimal heap usage.
     */
    private fun ensureAssetModelCopied(): File? {
        val assetSize = runCatching {
            appContext.assets.openFd(MODEL_ASSET_NAME).use { it.length }
        }.getOrNull() ?: run {
            val exists = runCatching {
                appContext.assets.open(MODEL_ASSET_NAME).use { true }
            }.getOrDefault(false)
            if (!exists) return null
            -1L
        }

        val outFile = File(appContext.filesDir, "models/$MODEL_ASSET_NAME")
        if (outFile.exists() && outFile.length() > 0L && (assetSize <= 0L || outFile.length() == assetSize)) {
            return outFile
        }

        return runCatching {
            outFile.parentFile?.mkdirs()
            appContext.assets.open(MODEL_ASSET_NAME).use { input ->
                FileOutputStream(outFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            outFile
        }.onFailure { err ->
            Log.e(tag, "Failed copying $MODEL_ASSET_NAME from assets: ${err.message}", err)
            runCatching { outFile.delete() }
        }.getOrNull()
    }

    /**
     * Stage A — Ultra-light live viewfinder segmentation (60 FPS, low power).
     *
     * Drops incoming frames immediately if the previous frame is still processing
     * (STRATEGY_KEEP_ONLY_LATEST behavior) so queues never grow.
     * Never runs DA3-SMALL during live preview.
     */
    fun processLiveFrame(
        bitmap: Bitmap,
        rotationDegrees: Int = 0,
        onMaskReady: (PortraitLiveMask) -> Unit,
    ): Boolean {
        val segmenter = liveSegmenter ?: return false
        if (!liveSegBusy.compareAndSet(false, true)) {
            // Drop stale frame immediately
            return false
        }

        val image = try {
            InputImage.fromBitmap(bitmap, rotationDegrees)
        } catch (t: Throwable) {
            liveSegBusy.set(false)
            return false
        }

        val timestamp = System.currentTimeMillis()
        segmenter.process(image)
            .addOnSuccessListener { mask ->
                try {
                    val liveMask = copyMaskToPool(mask, isLive = true, timestampMs = timestamp)
                    onMaskReady(liveMask)
                } finally {
                    liveSegBusy.set(false)
                }
            }
            .addOnFailureListener { err ->
                Log.w(tag, "Live selfie segmentation frame skipped: ${err.message}")
                liveSegBusy.set(false)
            }
        return true
    }

    /**
     * Stage B — Fast high-resolution shutter capture (<400ms target on Dimensity 7200).
     *
     * Concurrently executes:
     * 1. FP16 DA3-SMALL depth estimation (`504×504`, ImageNet mean/std normalization)
     * 2. High-res ML Kit Selfie Segmentation (`SINGLE_IMAGE_MODE`, raw-size mask)
     *
     * Uses pre-allocated pooled buffers/bitmaps to eliminate GC pauses.
     */
    suspend fun processCapture(
        sourceBitmap: Bitmap,
        rotationDegrees: Int = 0,
    ): PortraitCaptureMaps = withContext(Dispatchers.Default) {
        val t0 = System.nanoTime()

        // Ensure sessions are lazily initialized even if caller triggers capture rapidly
        if (!_isActive.value) {
            activate()
        }

        sessionLock.withLock {
            ensureModelPools()
            initSegmentersLocked()
            val segClient = checkNotNull(captureSegmenter) { "ML Kit capture segmenter unavailable." }
            val session = ortSession
            val env = ortEnv

            val (maskResult, depthResult) = coroutineScope {
                val maskDeferred = async(Dispatchers.Default) {
                    val input = InputImage.fromBitmap(sourceBitmap, rotationDegrees)
                    val segMask = segClient.process(input).awaitResult()
                    val copied = copyMaskToPool(segMask, isLive = false, timestampMs = System.currentTimeMillis())
                    // Copy out to an immutable capture array so review screen caches cleanly
                    Triple(copied.maskData.copyOf(copied.width * copied.height), copied.width, copied.height)
                }

                val depthDeferred = async(Dispatchers.Default) {
                    if (session != null && env != null) {
                        runCatching {
                            runDa3DepthInferenceLocked(env, session, sourceBitmap, rotationDegrees)
                        }.onFailure { err ->
                            Log.w(tag, "DA3-SMALL inference failed, using mask depth fallback: ${err.message}")
                        }.getOrNull()
                    } else {
                        null
                    }
                }

                maskDeferred.await() to depthDeferred.await()
            }

            val (rawMaskData, rawMaskW, rawMaskH) = maskResult
            val usedDepthModel: Boolean
            val rawDepthData: FloatArray
            val rawDepthW: Int
            val rawDepthH: Int

            if (depthResult != null) {
                usedDepthModel = true
                rawDepthData = depthResult.first
                rawDepthW = depthResult.second
                rawDepthH = depthResult.third
            } else {
                // Graceful fallback if .onnx model hasn't been added to assets yet
                usedDepthModel = false
                rawDepthData = rawMaskData.copyOf()
                rawDepthW = rawMaskW
                rawDepthH = rawMaskH
            }

            // Build ONE shared 512px RGB guide for both mask and depth passes (no duplicate 12 MP downscale/unpack)
            val trimmed = EdgeRefiner.trimIsolatedMaskFringe(rawMaskData, rawMaskW, rawMaskH)
            val sharedGuide = EdgeRefiner.buildGuide(sourceBitmap, maxGuideEdge = 512)
            val refinedMask = if (sharedGuide != null) {
                EdgeRefiner.refineWithGuide(
                    map = trimmed,
                    mapW = rawMaskW,
                    mapH = rawMaskH,
                    guide = sharedGuide,
                    radius = 4,
                    sigmaColor = 0.075f,
                    sigmaSpace = 3.2f,
                    isMask = true,
                )
            } else {
                Triple(trimmed, rawMaskW, rawMaskH)
            }
            val refinedDepth = if (sharedGuide != null) {
                EdgeRefiner.refineWithGuide(
                    map = rawDepthData,
                    mapW = rawDepthW,
                    mapH = rawDepthH,
                    guide = sharedGuide,
                    radius = 4,
                    sigmaColor = 0.090f,
                    sigmaSpace = 3.4f,
                    isMask = false,
                )
            } else {
                Triple(rawDepthData, rawDepthW, rawDepthH)
            }

            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            PortraitCaptureMaps(
                sourceBitmap = sourceBitmap,
                depthData = refinedDepth.first,
                depthWidth = refinedDepth.second,
                depthHeight = refinedDepth.third,
                maskData = refinedMask.first,
                maskWidth = refinedMask.second,
                maskHeight = refinedMask.third,
                usedDepthModel = usedDepthModel,
                executionProvider = _activeProvider.value,
                inferenceTimeMs = elapsedMs,
            )
        }
    }

    /**
     * Runs FP16 DA3-SMALL on the reusable 504×504 Bitmap & direct FloatBuffer pool.
     * Input layout: NCHW `[1, 3, 504, 504]`, ImageNet mean `[0.485, 0.456, 0.406]`
     * and std `[0.229, 0.224, 0.225]`.
     */
    private fun runDa3DepthInferenceLocked(
        env: OrtEnvironment,
        session: OrtSession,
        source: Bitmap,
        rotationDegrees: Int,
    ): Triple<FloatArray, Int, Int> {
        val dst = pooledModelBitmap ?: Bitmap.createBitmap(
            MODEL_INPUT_SIZE,
            MODEL_INPUT_SIZE,
            Bitmap.Config.ARGB_8888,
        ).also { pooledModelBitmap = it }

        modelCanvas.setBitmap(dst)
        modelCanvas.drawColor(android.graphics.Color.BLACK)
        modelMatrix.reset()
        val srcW = source.width.toFloat().coerceAtLeast(1f)
        val srcH = source.height.toFloat().coerceAtLeast(1f)
        val rotW = if (rotationDegrees % 180 != 0) srcH else srcW
        val rotH = if (rotationDegrees % 180 != 0) srcW else srcH
        // Aspect-preserving letterbox into 504×504 prevents stretching heads/shoulders on 4:3/16:9 RAW frames
        val fitScale = min(MODEL_INPUT_SIZE / rotW, MODEL_INPUT_SIZE / rotH)
        val drawnW = rotW * fitScale
        val drawnH = rotH * fitScale
        val padLeft = (MODEL_INPUT_SIZE - drawnW) * 0.5f
        val padTop = (MODEL_INPUT_SIZE - drawnH) * 0.5f

        modelMatrix.postTranslate(-srcW * 0.5f, -srcH * 0.5f)
        if (rotationDegrees != 0) {
            modelMatrix.postRotate(rotationDegrees.toFloat())
        }
        modelMatrix.postScale(fitScale, fitScale)
        modelMatrix.postTranslate(MODEL_INPUT_SIZE * 0.5f, MODEL_INPUT_SIZE * 0.5f)
        modelCanvas.drawBitmap(source, modelMatrix, modelPaint)

        val planeSize = MODEL_INPUT_SIZE * MODEL_INPUT_SIZE
        dst.getPixels(pooledPixels504, 0, MODEL_INPUT_SIZE, 0, 0, MODEL_INPUT_SIZE, MODEL_INPUT_SIZE)

        // Single-pass planar CHW ImageNet normalization into heap array, then one bulk direct-buffer write
        val inv255 = 1f / 255f
        val meanR = IMAGENET_MEAN[0]
        val meanG = IMAGENET_MEAN[1]
        val meanB = IMAGENET_MEAN[2]
        val invStdR = 1f / IMAGENET_STD[0]
        val invStdG = 1f / IMAGENET_STD[1]
        val invStdB = 1f / IMAGENET_STD[2]
        val planeG = planeSize
        val planeB = planeSize * 2

        for (i in 0 until planeSize) {
            val px = pooledPixels504[i]
            val r = ((px ushr 16) and 0xFF) * inv255
            val g = ((px ushr 8) and 0xFF) * inv255
            val b = (px and 0xFF) * inv255
            pooledInputArray[i] = (r - meanR) * invStdR
            pooledInputArray[planeG + i] = (g - meanG) * invStdG
            pooledInputArray[planeB + i] = (b - meanB) * invStdB
        }
        pooledInputBuffer.clear()
        pooledInputBuffer.put(pooledInputArray)
        pooledInputBuffer.rewind()

        val shape = if (inputRank == 5) {
            longArrayOf(1L, 1L, 3L, MODEL_INPUT_SIZE.toLong(), MODEL_INPUT_SIZE.toLong())
        } else {
            longArrayOf(1L, 3L, MODEL_INPUT_SIZE.toLong(), MODEL_INPUT_SIZE.toLong())
        }
        OnnxTensor.createTensor(env, pooledInputBuffer, shape).use { inputTensor ->
            session.run(mapOf(inputName to inputTensor), setOf(depthOutputName)).use { results ->
                val outValue = (results.get(depthOutputName).orElse(null) ?: results[0]) as? OnnxTensor
                    ?: error("Unexpected DA3-SMALL output tensor type.")
                val outInfo = outValue.info
                val dims = outInfo.shape
                val outH = if (dims.size >= 2) dims[dims.size - 2].toInt() else MODEL_INPUT_SIZE
                val outW = if (dims.size >= 1) dims[dims.size - 1].toInt() else MODEL_INPUT_SIZE
                val count = (outW * outH).coerceAtLeast(1)

                val rawBuf = if (count <= pooledDepthRaw.size) pooledDepthRaw else FloatArray(count)
                when (outInfo.type) {
                    OnnxJavaType.FLOAT16 -> {
                        val sb = outValue.shortBuffer
                        sb.rewind()
                        val n = min(count, sb.remaining())
                        for (i in 0 until n) {
                            rawBuf[i] = halfToFloat(sb.get())
                        }
                    }
                    OnnxJavaType.FLOAT -> {
                        val fb = outValue.floatBuffer
                        fb.rewind()
                        val n = min(count, fb.remaining())
                        fb.get(rawBuf, 0, n)
                    }
                    else -> error("Unsupported DA3-SMALL output data type: ${outInfo.type}")
                }

                // Crop out the letterbox region so returned depth aligns 1:1 with the photo UV frame
                val x0 = ((padLeft / MODEL_INPUT_SIZE) * outW).toInt().coerceIn(0, outW - 1)
                val y0 = ((padTop / MODEL_INPUT_SIZE) * outH).toInt().coerceIn(0, outH - 1)
                val cw = ((drawnW / MODEL_INPUT_SIZE) * outW).toInt().coerceIn(1, outW - x0)
                val ch = ((drawnH / MODEL_INPUT_SIZE) * outH).toInt().coerceIn(1, outH - y0)
                val croppedRaw = FloatArray(cw * ch)
                for (cy in 0 until ch) {
                    System.arraycopy(rawBuf, (y0 + cy) * outW + x0, croppedRaw, cy * cw, cw)
                }

                // DA3-SMALL outputs true depth (larger = farther); invert to shader convention (0 = far, 1 = close)
                val normalized = normalizeDepthRobust(croppedRaw, cw * ch, invertDepth = true)
                return Triple(normalized, cw, ch)
            }
        }
    }

    private fun normalizeDepthRobust(raw: FloatArray, count: Int, invertDepth: Boolean): FloatArray {
        var minV = Float.POSITIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY
        for (i in 0 until count) {
            val v = raw[i]
            if (v.isFinite()) {
                if (v < minV) minV = v
                if (v > maxV) maxV = v
            }
        }
        val out = FloatArray(count)
        if (!minV.isFinite() || !maxV.isFinite() || (maxV - minV) < 1e-5f) {
            return out
        }
        val invSpan = 1f / (maxV - minV)
        for (i in 0 until count) {
            val v = raw[i]
            if (v.isFinite()) {
                val t = ((v - minV) * invSpan).coerceIn(0f, 1f)
                out[i] = if (invertDepth) 1f - t else t
            } else {
                out[i] = 0f
            }
        }
        return out
    }

    private fun copyMaskToPool(
        segMask: SegmentationMask,
        isLive: Boolean,
        timestampMs: Long,
    ): PortraitLiveMask = synchronized(liveSegBitmapLock) {
        val w = segMask.width
        val h = segMask.height
        val count = max(1, w * h)
        val buf = segMask.buffer
        buf.rewind()

        val target: FloatArray = if (isLive) {
            if (pooledLiveMask.size != count) {
                pooledLiveMask = FloatArray(count)
            }
            pooledLiveMask
        } else {
            if (pooledCaptureMask.size != count) {
                pooledCaptureMask = FloatArray(count)
            }
            pooledCaptureMask
        }

        val floatView = buf.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val copyLen = min(count, floatView.remaining())
        floatView.get(target, 0, copyLen)
        PortraitLiveMask(
            maskData = target,
            width = w,
            height = h,
            timestampMs = timestampMs,
        )
    }

    /**
     * Converts IEEE-754 binary16 (FP16) bits to FP32 without extra dependencies.
     */
    private fun halfToFloat(half: Short): Float {
        val h = half.toInt() and 0xFFFF
        val sign = (h ushr 15) and 0x1
        var exp = (h ushr 10) and 0x1F
        var mant = h and 0x3FF

        val bits: Int = when (exp) {
            0 -> {
                if (mant == 0) {
                    sign shl 31
                } else {
                    // Subnormal FP16 -> normalized FP32
                    exp = 127 - 15 + 1
                    while ((mant and 0x400) == 0) {
                        mant = mant shl 1
                        exp--
                    }
                    mant = mant and 0x3FF
                    (sign shl 31) or (exp shl 23) or (mant shl 13)
                }
            }
            31 -> {
                // Inf / NaN
                (sign shl 31) or (0xFF shl 23) or (mant shl 13)
            }
            else -> {
                (sign shl 31) or ((exp - 15 + 127) shl 23) or (mant shl 13)
            }
        }
        return Float.fromBits(bits)
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { err ->
            if (cont.isActive) cont.resumeWithException(err)
        }
        addOnCanceledListener {
            cont.cancel()
        }
    }

    companion object {
        const val MODEL_ASSET_NAME = "depth_anything_v3_small_fp16.onnx"
        const val MODEL_INPUT_SIZE = 504
        val IMAGENET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        val IMAGENET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    }
}
