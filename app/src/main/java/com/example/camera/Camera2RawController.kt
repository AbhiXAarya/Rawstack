package com.example.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import com.example.data.OverrideMode
import com.example.data.SensorSettings
import com.example.data.VendorTagType
import com.example.raw.CapturedRawFrame
import com.example.raw.RawBurstMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.pow

enum class CameraStatus {
    IDLE,
    OPENING,
    PREVIEWING,
    CAPTURING_BURST,
    NO_RAW_SUPPORT,
    ERROR,
}

data class CameraUiTelemetry(
    val status: CameraStatus = CameraStatus.IDLE,
    val cameraId: String = "",
    val lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK,
    val rawFormatLabel: String = "RAW_SENSOR",
    val rawResolutionLabel: String = "—",
    val liveExposureNs: Long = 10_000_000L,
    val liveIso: Int = 100,
    val liveZoomRatio: Float = 1.0f,
    val maxZoomRatio: Float = 4.0f,
    val burstCapturedCount: Int = 0,
    val burstTargetCount: Int = 5,
    val vendorTagStatus: String = "Off",
    val lastError: String? = null,
)

/**
 * Production Camera2 12-Bit RAW Burst Controller:
 *  - Dynamically constructs CaptureRequest.Key<T> for custom Vendor Tags (`INT`, `BYTE`, `LONG`, `FLOAT`)
 *    and injects them safely into both preview and burst requests.
 *  - Configures ImageReader for RAW_SENSOR (with RAW12 fallback) and maxImages matching user frame count.
 *  - Locks AE (CONTROL_AE_MODE_OFF) and AWB (CONTROL_AWB_LOCK) during bracketed exposure/ISO captureBurst().
 *  - Extracts exact ColorMatrix1/2, AsShotNeutral, BlackLevel, WhiteLevel, and CFAPattern from TotalCaptureResult.
 */
class Camera2RawController(private val context: Context) {

    private val tag = "Camera2RawController"
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var rawReader: ImageReader? = null
    private var currentCharacteristics: CameraCharacteristics? = null
    private var currentFormat: Int = ImageFormat.RAW_SENSOR
    private var currentRawSize: Size = Size(0, 0)
    private var currentSettings: SensorSettings = SensorSettings()
    private var lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK

    private val _telemetry = MutableStateFlow(CameraUiTelemetry())
    val telemetry: StateFlow<CameraUiTelemetry> = _telemetry.asStateFlow()

    @Volatile
    private var lastExposureNs: Long = 10_000_000L

    @Volatile
    private var lastIso: Int = 100

    @Volatile
    private var currentZoomRatio: Float = 1.0f

    @Volatile
    private var activeMaxZoom: Float = 4.0f

    private fun ensureThread() {
        if (bgThread == null) {
            bgThread = HandlerThread("RawStackCamera2").also { it.start() }
            bgHandler = Handler(bgThread!!.looper)
        }
    }

    fun updateSettings(settings: SensorSettings) {
        currentSettings = settings
        if (_telemetry.value.status == CameraStatus.PREVIEWING) {
            applyVendorTagToPreview()
        }
    }

    @SuppressLint("MissingPermission")
    fun openCamera(surfaceTexture: SurfaceTexture, settings: SensorSettings) {
        currentSettings = settings
        ensureThread()
        closeCamera()
        _telemetry.value = _telemetry.value.copy(status = CameraStatus.OPENING, lastError = null)

        val ids = runCatching { cameraManager.cameraIdList }.getOrNull().orEmpty()
        if (ids.isEmpty()) {
            _telemetry.value = _telemetry.value.copy(
                status = CameraStatus.NO_RAW_SUPPORT,
                lastError = "No hardware Camera2 device detected.",
            )
            return
        }

        val targetId = ids.firstOrNull { id ->
            runCatching {
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == lensFacing
            }.getOrDefault(false)
        } ?: ids.first()

        val chars = runCatching { cameraManager.getCameraCharacteristics(targetId) }.getOrNull()
        if (chars == null) {
            _telemetry.value = _telemetry.value.copy(
                status = CameraStatus.ERROR,
                lastError = "Failed to read characteristics for camera $targetId",
            )
            return
        }
        currentCharacteristics = chars
        activeMaxZoom = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 4.0f
        } else {
            chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f
        }.coerceAtLeast(1.0f)
        currentZoomRatio = 1.0f
        _telemetry.value = _telemetry.value.copy(liveZoomRatio = 1.0f, maxZoomRatio = activeMaxZoom)

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSensorSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
        val raw12Sizes = map?.getOutputSizes(ImageFormat.RAW12)
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val hasRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)

        val formatAndSize = when {
            !rawSensorSizes.isNullOrEmpty() -> ImageFormat.RAW_SENSOR to rawSensorSizes.maxBy { it.width * it.height }
            !raw12Sizes.isNullOrEmpty() -> ImageFormat.RAW12 to raw12Sizes.maxBy { it.width * it.height }
            else -> null
        }

        if (!hasRaw || formatAndSize == null) {
            _telemetry.value = _telemetry.value.copy(
                status = CameraStatus.NO_RAW_SUPPORT,
                cameraId = targetId,
                lensFacing = lensFacing,
                rawFormatLabel = "No RAW",
                lastError = "Camera $targetId lacks RAW_SENSOR / RAW12 capability. Use Synthetic 12-Bit Test Burst in Studio.",
            )
        }

        val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)
        val chosenPreview = previewSizes?.firstOrNull { it.width in 960..1920 }
            ?: previewSizes?.firstOrNull()
            ?: Size(1280, 720)
        surfaceTexture.setDefaultBufferSize(chosenPreview.width, chosenPreview.height)
        previewSurface = Surface(surfaceTexture)

        if (formatAndSize != null) {
            currentFormat = formatAndSize.first
            currentRawSize = formatAndSize.second
            val maxImages = (settings.frameCount + 2).coerceIn(5, 16)
            rawReader = ImageReader.newInstance(
                currentRawSize.width,
                currentRawSize.height,
                currentFormat,
                maxImages,
            )
            _telemetry.value = _telemetry.value.copy(
                cameraId = targetId,
                lensFacing = lensFacing,
                rawFormatLabel = if (currentFormat == ImageFormat.RAW12) "RAW12" else "RAW_SENSOR",
                rawResolutionLabel = "${currentRawSize.width}×${currentRawSize.height}",
            )
        }

        runCatching {
            cameraManager.openCamera(targetId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    createSession(device, hasRaw && rawReader != null)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    cameraDevice = null
                    _telemetry.value = _telemetry.value.copy(
                        status = CameraStatus.ERROR,
                        lastError = "Camera2 error code $error",
                    )
                }
            }, bgHandler)
        }.onFailure { err ->
            _telemetry.value = _telemetry.value.copy(
                status = CameraStatus.ERROR,
                lastError = err.message ?: "Unable to open camera.",
            )
        }
    }

    fun switchLens(surfaceTexture: SurfaceTexture, settings: SensorSettings) {
        lensFacing = if (lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        openCamera(surfaceTexture, settings)
    }

    @Suppress("DEPRECATION")
    private fun createSession(device: CameraDevice, includeRaw: Boolean) {
        val pSurf = previewSurface ?: return
        val targets = if (includeRaw && rawReader != null) {
            listOf(pSurf, rawReader!!.surface)
        } else {
            listOf(pSurf)
        }
        runCatching {
            device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    startPreview(device, session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    _telemetry.value = _telemetry.value.copy(
                        status = CameraStatus.ERROR,
                        lastError = "CaptureSession configuration failed.",
                    )
                }
            }, bgHandler)
        }.onFailure { err ->
            _telemetry.value = _telemetry.value.copy(
                status = CameraStatus.ERROR,
                lastError = err.message,
            )
        }
    }

    private fun startPreview(device: CameraDevice, session: CameraCaptureSession) {
        val pSurf = previewSurface ?: return
        val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(pSurf)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            applyZoomToBuilder(this, currentZoomRatio)
        }
        val tagStatus = injectCustomVendorTag(reqBuilder, currentSettings)
        _telemetry.value = _telemetry.value.copy(
            status = if (rawReader != null) CameraStatus.PREVIEWING else CameraStatus.NO_RAW_SUPPORT,
            vendorTagStatus = tagStatus,
            liveZoomRatio = currentZoomRatio,
        )

        runCatching {
            session.setRepeatingRequest(
                reqBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        result.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME)?.let {
                            lastExposureNs = it
                        }
                        result.get(TotalCaptureResult.SENSOR_SENSITIVITY)?.let {
                            lastIso = it
                        }
                        _telemetry.value = _telemetry.value.copy(
                            liveExposureNs = lastExposureNs,
                            liveIso = lastIso,
                        )
                    }
                },
                bgHandler,
            )
        }
    }

    private fun applyVendorTagToPreview() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        startPreview(device, session)
    }

    fun setZoomRatio(ratio: Float) {
        val clamped = ratio.coerceIn(1.0f, activeMaxZoom)
        currentZoomRatio = clamped
        _telemetry.value = _telemetry.value.copy(liveZoomRatio = clamped)
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        startPreview(device, session)
    }

    private fun applyZoomToBuilder(builder: CaptureRequest.Builder, zoom: Float) {
        val clamped = zoom.coerceIn(1.0f, activeMaxZoom)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            runCatching { builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped) }
        } else {
            val activeArray = currentCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: return
            val cropW = (activeArray.width() / clamped).toInt().coerceAtLeast(1)
            val cropH = (activeArray.height() / clamped).toInt().coerceAtLeast(1)
            val left = (activeArray.width() - cropW) / 2
            val top = (activeArray.height() - cropH) / 2
            builder.set(
                CaptureRequest.SCALER_CROP_REGION,
                android.graphics.Rect(left, top, left + cropW, top + cropH),
            )
        }
    }

    /**
     * Dynamically instantiates a vendor `CaptureRequest.Key<T>` via reflection and applies it
     * safely inside a try-catch block so unsupported keys never crash the capture pipeline.
     */
    @Suppress("UNCHECKED_CAST")
    private fun injectCustomVendorTag(
        builder: CaptureRequest.Builder,
        settings: SensorSettings,
    ): String {
        if (!settings.customVendorTagEnabled || settings.customVendorTagName.isBlank()) {
            return "Off"
        }
        return try {
            val keyName = settings.customVendorTagName.trim()
            val ctor = CaptureRequest.Key::class.java.getConstructor(String::class.java, Class::class.java)
            when (settings.customVendorTagType) {
                VendorTagType.INT -> {
                    val key = ctor.newInstance(keyName, java.lang.Integer::class.java) as CaptureRequest.Key<Int>
                    builder.set(key, settings.customVendorTagValue.toInt())
                }
                VendorTagType.BYTE -> {
                    val key = ctor.newInstance(keyName, java.lang.Byte::class.java) as CaptureRequest.Key<Byte>
                    builder.set(key, settings.customVendorTagValue.toByte())
                }
                VendorTagType.LONG -> {
                    val key = ctor.newInstance(keyName, java.lang.Long::class.java) as CaptureRequest.Key<Long>
                    builder.set(key, settings.customVendorTagValue.toLong())
                }
                VendorTagType.FLOAT -> {
                    val key = ctor.newInstance(keyName, java.lang.Float::class.java) as CaptureRequest.Key<Float>
                    builder.set(key, settings.customVendorTagValue.toFloat())
                }
            }
            "Active (${settings.customVendorTagType.label}=${settings.customVendorTagValue})"
        } catch (t: Throwable) {
            Log.w(tag, "Vendor tag ignored: ${t.message}")
            "Rejected: ${t.javaClass.simpleName}"
        }
    }

    /**
     * Captures a single full-resolution RAW_SENSOR (or RAW12 fallback) frame for Photo mode,
     * which is immediately compressed into a mathematically Lossless JPEG (LJ92) 12-bit DNG.
     */
    suspend fun captureSingleRawPhoto(
        settings: SensorSettings,
    ): Result<Pair<CapturedRawFrame, RawBurstMetadata>> {
        val device = cameraDevice
            ?: return Result.failure(IllegalStateException("Hardware camera is not active."))
        val session = captureSession
            ?: return Result.failure(IllegalStateException("Camera capture session is not ready."))
        val reader = rawReader
            ?: return Result.failure(IllegalStateException("This device does not expose a Camera2 RAW stream."))
        val chars = currentCharacteristics
            ?: return Result.failure(IllegalStateException("Missing camera characteristics."))

        val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(reader.surface)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            applyZoomToBuilder(this, currentZoomRatio)
        }
        injectCustomVendorTag(reqBuilder, settings)

        val frameDeferred = CompletableDeferred<CapturedRawFrame>()
        val resultDeferred = CompletableDeferred<TotalCaptureResult>()

        _telemetry.value = _telemetry.value.copy(
            status = CameraStatus.CAPTURING_BURST,
            burstCapturedCount = 0,
            burstTargetCount = 1,
        )

        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                val plane = img.planes[0]
                val buf = plane.buffer
                val copy = ByteArray(buf.remaining())
                buf.get(copy)
                val frame = CapturedRawFrame(
                    buffer = copy,
                    width = img.width,
                    height = img.height,
                    rowStrideBytes = plane.rowStride,
                    isPackedRaw12 = (img.format == ImageFormat.RAW12),
                    exposureTimeNs = lastExposureNs,
                    iso = lastIso,
                    evOffset = 0f,
                )
                _telemetry.value = _telemetry.value.copy(burstCapturedCount = 1)
                frameDeferred.complete(frame)
            } finally {
                img.close()
            }
        }, bgHandler)

        return runCatching {
            session.capture(
                reqBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        resultDeferred.complete(result)
                    }
                },
                bgHandler,
            )
            val frame = withTimeoutOrNull(8_000L) { frameDeferred.await() }
                ?: error("Timed out waiting for RAW photo frame.")
            val result = withTimeoutOrNull(3_000L) { resultDeferred.await() }
            reader.setOnImageAvailableListener(null, bgHandler)
            _telemetry.value = _telemetry.value.copy(status = CameraStatus.PREVIEWING)

            val meta = extractMetadata(chars, result, frame.width, frame.height, settings)
            val adjusted = frame.copy(
                exposureTimeNs = result?.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME) ?: lastExposureNs,
                iso = result?.get(TotalCaptureResult.SENSOR_SENSITIVITY) ?: lastIso,
            )
            adjusted to meta
        }.onFailure {
            reader.setOnImageAvailableListener(null, bgHandler)
            _telemetry.value = _telemetry.value.copy(status = CameraStatus.PREVIEWING)
        }
    }

    /**
     * Fires a locked-AE/AWB exposure-bracketed RAW burst using `captureBurst()`.
     */
    suspend fun captureRawBurst(
        settings: SensorSettings,
    ): Result<Pair<List<CapturedRawFrame>, RawBurstMetadata>> {
        val device = cameraDevice
            ?: return Result.failure(IllegalStateException("Hardware camera is not active."))
        val session = captureSession
            ?: return Result.failure(IllegalStateException("Camera capture session is not ready."))
        val reader = rawReader
            ?: return Result.failure(IllegalStateException("This device does not expose a Camera2 RAW stream."))
        val chars = currentCharacteristics
            ?: return Result.failure(IllegalStateException("Missing camera characteristics."))

        val n = settings.frameCount.coerceIn(3, 12)
        val evStep = settings.evBracketStep
        val midIdx = n / 2
        val baseExp = lastExposureNs.coerceIn(100_000L, 500_000_000L)
        val baseIso = lastIso.coerceIn(50, 6400)
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)

        val requests = ArrayList<CaptureRequest>(n)
        val frameEvs = ArrayList<Pair<Long, Int>>(n)
        val evOffsets = FloatArray(n)

        for (i in 0 until n) {
            val evOff = (i - midIdx) * evStep
            evOffsets[i] = evOff
            val mult = 2.0.pow(evOff.toDouble())
            var targetExp = (baseExp * mult).toLong()
            var targetIso = baseIso
            if (expRange != null) {
                if (targetExp > expRange.upper) {
                    val over = targetExp.toDouble() / expRange.upper.toDouble()
                    targetExp = expRange.upper
                    targetIso = (baseIso * over).toInt()
                }
                targetExp = targetExp.coerceIn(expRange.lower, expRange.upper)
            }
            if (isoRange != null) {
                targetIso = targetIso.coerceIn(isoRange.lower, isoRange.upper)
            }
            frameEvs += targetExp to targetIso

            val b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                set(CaptureRequest.CONTROL_AWB_LOCK, true)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExp)
                set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            }
            injectCustomVendorTag(b, settings)
            requests += b.build()
        }

        val capturedFrames = CopyOnWriteArrayList<CapturedRawFrame>()
        val results = CopyOnWriteArrayList<TotalCaptureResult>()
        val deferred = CompletableDeferred<Unit>()
        var frameIdxCounter = 0

        _telemetry.value = _telemetry.value.copy(
            status = CameraStatus.CAPTURING_BURST,
            burstCapturedCount = 0,
            burstTargetCount = n,
        )

        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                val plane = img.planes[0]
                val byteBuf = plane.buffer
                val copy = ByteArray(byteBuf.remaining())
                byteBuf.get(copy)
                val idx = frameIdxCounter.coerceIn(0, n - 1)
                frameIdxCounter++
                capturedFrames += CapturedRawFrame(
                    buffer = copy,
                    width = img.width,
                    height = img.height,
                    rowStrideBytes = plane.rowStride,
                    isPackedRaw12 = (img.format == ImageFormat.RAW12),
                    exposureTimeNs = frameEvs[idx].first,
                    iso = frameEvs[idx].second,
                    evOffset = evOffsets[idx],
                )
                _telemetry.value = _telemetry.value.copy(burstCapturedCount = capturedFrames.size)
                if (capturedFrames.size >= n && results.size >= n) {
                    deferred.complete(Unit)
                }
            } finally {
                img.close()
            }
        }, bgHandler)

        return runCatching {
            session.captureBurst(
                requests,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        results += result
                        if (capturedFrames.size >= n && results.size >= n) {
                            deferred.complete(Unit)
                        }
                    }
                },
                bgHandler,
            )
            withTimeoutOrNull(12_000L) { deferred.await() }
            reader.setOnImageAvailableListener(null, bgHandler)
            _telemetry.value = _telemetry.value.copy(status = CameraStatus.PREVIEWING)

            check(capturedFrames.isNotEmpty()) { "Timed out waiting for RAW burst frames." }
            val refResult = results.getOrNull(results.size / 2) ?: results.firstOrNull()
            val meta = extractMetadata(chars, refResult, currentRawSize.width, currentRawSize.height, settings)
            capturedFrames.toList() to meta
        }.onFailure {
            _telemetry.value = _telemetry.value.copy(status = CameraStatus.PREVIEWING)
        }
    }

    private fun extractMetadata(
        chars: CameraCharacteristics,
        result: TotalCaptureResult?,
        width: Int,
        height: Int,
        settings: SensorSettings,
    ): RawBurstMetadata {
        val reportedBl = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p ->
            val arr = IntArray(4)
            p.copyTo(arr, 0)
            FloatArray(4) { arr[it].toFloat() }
        } ?: floatArrayOf(64f, 64f, 64f, 64f)

        val bl = if (settings.blackLevelMode == OverrideMode.MANUAL) {
            settings.manualBlackLevels
        } else {
            reportedBl
        }

        val wl = if (settings.whiteLevelMode == OverrideMode.MANUAL) {
            settings.whiteLevel.toFloat()
        } else {
            (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 4095).toFloat()
        }

        val cfa = when (chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> 1
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> 2
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> 3
            else -> 0
        }

        val cm1 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.let { t ->
            FloatArray(9) { i -> t.getElement(i % 3, i / 3).toFloat() }
        } ?: floatArrayOf(
            0.6722f, -0.0635f, -0.0963f,
            -0.4287f, 1.2460f, 0.2028f,
            -0.0908f, 0.2162f, 0.5668f,
        )
        val cm2 = chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)?.let { t ->
            FloatArray(9) { i -> t.getElement(i % 3, i / 3).toFloat() }
        }

        val neutral = result?.get(TotalCaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.let { pts ->
            if (pts.size >= 3) floatArrayOf(pts[0].toFloat(), pts[1].toFloat(), pts[2].toFloat())
            else floatArrayOf(0.56f, 1.0f, 0.64f)
        } ?: floatArrayOf(0.56f, 1.0f, 0.64f)

        return RawBurstMetadata(
            width = width,
            height = height,
            cfaPattern = cfa,
            blackLevel = bl,
            whiteLevel = wl,
            bitDepth = settings.effectiveBitDepth,
            colorMatrix1 = cm1,
            colorMatrix2 = cm2,
            asShotNeutral = neutral,
            cameraModel = android.os.Build.MODEL ?: "Android RAW",
            exposureTimeNs = lastExposureNs,
            iso = lastIso,
            isSyntheticTestFrame = false,
        )
    }

    fun closeCamera() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { rawReader?.close() }
        rawReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
    }

    fun release() {
        closeCamera()
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
    }
}
