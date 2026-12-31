package com.example.portrait

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.EnumSet
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Bundled ONNX MODNet Photographic Portrait Alpha Matting engine (`modnet_portrait_matting_fp16.onnx`).
 *
 * Produces continuous `[0.0 .. 1.0]` strand-level opacity masks (wispy hair, ears, glasses,
 * gaps between fingers/branches) directly in high resolution without letterbox waste.
 *
 * Graph contract (verified on bundled `Xenova/modnet` FP16 ONNX, Apache-2.0):
 *  - Input:  `"input"`  `FLOAT` `[1, 3, H, W]` where `H, W` are multiples of 32,
 *            normalized with `mean = [0.5, 0.5, 0.5]`, `std = [0.5, 0.5, 0.5]` (`[-1 .. +1]`).
 *  - Output: `"output"` `FLOAT` `[1, 1, H, W]` continuous alpha matte in `[0 .. 1]`.
 */
class ModnetMattingEngine(private val appContext: Context) {

    private val tag = "ModnetMattingEngine"

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var inputName: String = "input"

    @Volatile
    private var outputName: String = "output"

    @Volatile
    private var providerLabel: String = "Inactive"

    val isReady: Boolean
        get() = session != null

    val activeProvider: String
        get() = providerLabel

    // Reusable pools keyed by current working resolution to avoid GC stalls across shots
    private var pooledBitmap: Bitmap? = null
    private var pooledPixels = IntArray(0)
    private var pooledInputArray = FloatArray(0)
    private var pooledInputBuffer: FloatBuffer? = null
    private val canvas = Canvas()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private val matrix = Matrix()

    /**
     * Initializes the MODNet ONNX Runtime session using the shared [env].
     * Prefers NNAPI FP16 (Dimensity 7200 APU/NPU) with XNNPACK 4-thread CPU fallback.
     */
    fun initialize(env: OrtEnvironment): Boolean {
        if (session != null) return true

        val modelFile = ensureAssetModelCopied(appContext, MODEL_ASSET_NAME) ?: run {
            providerLabel = "Missing $MODEL_ASSET_NAME"
            Log.w(tag, "Asset $MODEL_ASSET_NAME not found; will fall back to ML Kit segmentation.")
            return false
        }

        val nnapiResult = runCatching {
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                setInterOpNumThreads(1)
                setIntraOpNumThreads(2)
                addNnapi(EnumSet.of(NNAPIFlags.USE_FP16))
            }
            env.createSession(modelFile.absolutePath, opts) to "NNAPI FP16"
        }

        val (created, label) = nnapiResult.getOrElse { nnapiErr ->
            Log.w(tag, "MODNet NNAPI unavailable (${nnapiErr.message}); falling back to XNNPACK 4T CPU.")
            runCatching {
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                    setInterOpNumThreads(1)
                    setIntraOpNumThreads(4)
                    runCatching { addXnnpack(emptyMap()) }
                }
                env.createSession(modelFile.absolutePath, opts) to "XNNPACK 4T"
            }.getOrElse { cpuErr ->
                Log.e(tag, "Failed to initialize MODNet session: ${cpuErr.message}", cpuErr)
                providerLabel = "Init failed"
                return false
            }
        }

        session = created
        inputName = created.inputNames.firstOrNull() ?: "input"
        outputName = created.outputNames.firstOrNull() ?: "output"
        providerLabel = label
        Log.i(tag, "Initialized MODNet ($label), input='$inputName', output='$outputName'")
        return true
    }

    /**
     * Runs photographic alpha matting on [source], returning `(alphaMatte, width, height)`
     * aligned 1:1 with the rotated photo UV frame (no letterbox bars).
     */
    fun inferAlphaMatte(
        env: OrtEnvironment,
        source: Bitmap,
        rotationDegrees: Int = 0,
    ): Triple<FloatArray, Int, Int>? {
        val activeSession = session ?: return null
        if (source.isRecycled) return null

        val srcW = source.width.coerceAtLeast(1)
        val srcH = source.height.coerceAtLeast(1)
        val rotW = if (rotationDegrees % 180 != 0) srcH else srcW
        val rotH = if (rotationDegrees % 180 != 0) srcW else srcH

        val (matW, matH) = computeModnetSize(rotW, rotH)
        val planeSize = matW * matH
        val tensorSize = 3 * planeSize

        val dst = pooledBitmap?.takeIf { !it.isRecycled && it.width == matW && it.height == matH }
            ?: run {
                pooledBitmap?.recycle()
                Bitmap.createBitmap(matW, matH, Bitmap.Config.ARGB_8888).also { pooledBitmap = it }
            }

        canvas.setBitmap(dst)
        matrix.reset()
        matrix.postTranslate(-srcW * 0.5f, -srcH * 0.5f)
        if (rotationDegrees != 0) {
            matrix.postRotate(rotationDegrees.toFloat())
        }
        matrix.postScale(matW.toFloat() / rotW.toFloat(), matH.toFloat() / rotH.toFloat())
        matrix.postTranslate(matW * 0.5f, matH * 0.5f)
        canvas.drawBitmap(source, matrix, paint)

        if (pooledPixels.size != planeSize) pooledPixels = IntArray(planeSize)
        if (pooledInputArray.size != tensorSize) pooledInputArray = FloatArray(tensorSize)
        val inputBuf = pooledInputBuffer?.takeIf { it.capacity() == tensorSize }
            ?: ByteBuffer.allocateDirect(tensorSize * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .also { pooledInputBuffer = it }

        dst.getPixels(pooledPixels, 0, matW, 0, 0, matW, matH)

        // MODNet normalization: (rgb / 255 - 0.5) / 0.5 == rgb * (2 / 255) - 1
        val scale = 2f / 255f
        val planeG = planeSize
        val planeB = planeSize * 2
        for (i in 0 until planeSize) {
            val px = pooledPixels[i]
            val r = ((px ushr 16) and 0xFF) * scale - 1f
            val g = ((px ushr 8) and 0xFF) * scale - 1f
            val b = (px and 0xFF) * scale - 1f
            pooledInputArray[i] = r
            pooledInputArray[planeG + i] = g
            pooledInputArray[planeB + i] = b
        }

        inputBuf.clear()
        inputBuf.put(pooledInputArray)
        inputBuf.rewind()

        val shape = longArrayOf(1L, 3L, matH.toLong(), matW.toLong())
        return OnnxTensor.createTensor(env, inputBuf, shape).use { inputTensor ->
            activeSession.run(mapOf(inputName to inputTensor), setOf(outputName)).use { results ->
                val outTensor = (results.get(outputName).orElse(null) ?: results[0]) as? OnnxTensor
                    ?: error("Unexpected MODNet output tensor type.")
                val outInfo = outTensor.info
                val dims = outInfo.shape
                val outH = if (dims.size >= 2) dims[dims.size - 2].toInt().coerceAtLeast(1) else matH
                val outW = if (dims.size >= 1) dims[dims.size - 1].toInt().coerceAtLeast(1) else matW
                val count = outW * outH
                val matte = FloatArray(count)

                when (outInfo.type) {
                    OnnxJavaType.FLOAT -> {
                        val fb = outTensor.floatBuffer
                        fb.rewind()
                        fb.get(matte, 0, min(count, fb.remaining()))
                    }
                    OnnxJavaType.FLOAT16 -> {
                        val sb = outTensor.shortBuffer
                        sb.rewind()
                        val n = min(count, sb.remaining())
                        for (i in 0 until n) {
                            matte[i] = halfToFloatBits(sb.get())
                        }
                    }
                    else -> error("Unsupported MODNet output data type: ${outInfo.type}")
                }

                // Clamp strictly to [0..1] and guard against NaN/Inf
                for (i in 0 until count) {
                    val v = matte[i]
                    matte[i] = if (v.isFinite()) v.coerceIn(0f, 1f) else 0f
                }

                Triple(matte, outW, outH)
            }
        }
    }

    fun release() {
        runCatching { session?.close() }
        runCatching { pooledBitmap?.recycle() }
        session = null
        pooledBitmap = null
        pooledPixels = IntArray(0)
        pooledInputArray = FloatArray(0)
        pooledInputBuffer = null
        providerLabel = "Inactive"
    }

    companion object {
        const val MODEL_ASSET_NAME = "modnet_portrait_matting_fp16.onnx"
        const val MAX_EDGE = 640
        const val MIN_EDGE = 256
        const val SIZE_DIVISIBILITY = 32

        /**
         * Computes aspect-preserving `(width, height)` divisible by 32 with longest edge <= [MAX_EDGE]
         * so 4:3 runs at `480×640` (zero letterbox bars) and 16:9 runs at `352×640`.
         */
        fun computeModnetSize(srcW: Int, srcH: Int): Pair<Int, Int> {
            val w = srcW.coerceAtLeast(1).toFloat()
            val h = srcH.coerceAtLeast(1).toFloat()
            val scale = MAX_EDGE.toFloat() / max(w, h)
            val tw = (((w * scale) / SIZE_DIVISIBILITY).roundToInt() * SIZE_DIVISIBILITY)
                .coerceIn(MIN_EDGE, MAX_EDGE)
            val th = (((h * scale) / SIZE_DIVISIBILITY).roundToInt() * SIZE_DIVISIBILITY)
                .coerceIn(MIN_EDGE, MAX_EDGE)
            return tw to th
        }

        /**
         * Copies a bundled `.onnx` asset into `filesDir/models/` once (or when file size differs)
         * so ONNX Runtime can mmap it directly from flash storage.
         */
        internal fun ensureAssetModelCopied(context: Context, assetName: String): File? {
            val assetSize = runCatching {
                context.assets.openFd(assetName).use { it.length }
            }.getOrNull() ?: run {
                val exists = runCatching {
                    context.assets.open(assetName).use { true }
                }.getOrDefault(false)
                if (!exists) return null
                -1L
            }

            val outFile = File(context.filesDir, "models/$assetName")
            if (outFile.exists() && outFile.length() > 0L && (assetSize <= 0L || outFile.length() == assetSize)) {
                return outFile
            }

            return runCatching {
                outFile.parentFile?.mkdirs()
                context.assets.open(assetName).use { input ->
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
                Log.e("ModelAssetCopy", "Failed copying $assetName from assets: ${err.message}", err)
                runCatching { outFile.delete() }
            }.getOrNull()
        }

        internal fun halfToFloatBits(half: Short): Float {
            val h = half.toInt() and 0xFFFF
            val sign = (h ushr 15) and 0x1
            var exp = (h ushr 10) and 0x1F
            var mant = h and 0x3FF

            val bits: Int = when (exp) {
                0 -> {
                    if (mant == 0) {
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
                }
                31 -> (sign shl 31) or (0xFF shl 23) or (mant shl 13)
                else -> (sign shl 31) or ((exp - 15 + 127) shl 23) or (mant shl 13)
            }
            return Float.fromBits(bits)
        }
    }
}
