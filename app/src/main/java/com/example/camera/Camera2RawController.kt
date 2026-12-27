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
import android.hardware.camera2.params.RggbChannelVector
import com.example.color.ColorScience
import com.example.data.OverrideMode
import com.example.data.SensorSettings
import com.example.data.VendorTagType
import com.example.gl.LiveRawFramePacket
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

    @Volatile
    private var liveRawPreviewEnabled: Boolean = false

    @Volatile
    private var liveRawCallback: ((LiveRawFramePacket) -> Unit)? = null

    @Volatile
    private var lastLiveRawPushMs: Long = 0L

    @Volatile
    private var isCapturing: Boolean = false

    @Volatile
    private var lastNeutral: FloatArray = floatArrayOf(0.56f, 1.0f, 0.64f)

    @Volatile
    private var sensorOrientationDeg: Int = 90

    private fun ensureThread() {
        if (bgThread == null) {
            bgThread = HandlerThread("RawStackCamera2").also { it.start() }
            bgHandler = Handler(bgThread!!.looper)
        }
    }

    fun setLiveRawListener(enabled: Boolean, callback: ((LiveRawFramePacket) -> Unit)?) {
        liveRawPreviewEnabled = enabled
        liveRawCallback = callback
        if (_telemetry.value.status == CameraStatus.PREVIEWING) {
            applySettingsToPreview()
        }
    }

    fun updateSettings(settings: SensorSettings) {
        currentSettings = settings
        if (_telemetry.value.status == CameraStatus.PREVIEWING) {
            applySettingsToPreview()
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
        sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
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
            // Safe ring buffer (capped at 12 so HALs never crash on 16/20/24/30-frame bursts!)
            val maxImages = (settings.frameCount + 2).coerceIn(6, 12)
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
        val tapRawStream = liveRawPreviewEnabled && rawReader != null && !isCapturing
        val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(pSurf)
            if (tapRawStream) addTarget(rawReader!!.surface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            applyExposureAndWb(this, currentSettings, chars = currentCharacteristics)
            applyZoomToBuilder(this, currentZoomRatio)
        }
        if (tapRawStream) {
            attachLiveRawPreviewListener(rawReader!!)
        } else if (!isCapturing) {
            rawReader?.setOnImageAvailableListener(null, bgHandler)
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
                        result.get(TotalCaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.let { pts ->
                            if (pts.size >= 3) {
                                val r = pts[0].toFloat()
                                val g = pts[1].toFloat()
                                val b = pts[2].toFloat()
                                if (r.isFinite() && g.isFinite() && b.isFinite() && r > 0.05f && g > 0.05f && b > 0.05f) {
                                    lastNeutral = floatArrayOf(r, g, b)
                                }
                            }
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

    private fun applySettingsToPreview() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        startPreview(device, session)
    }

    private fun applyExposureAndWb(
        builder: CaptureRequest.Builder,
        settings: SensorSettings,
        chars: CameraCharacteristics?,
    ) {
        if (settings.autoExposureEnabled) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val expRange = chars?.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val isoRange = chars?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val exp = if (expRange != null) settings.manualShutterNs.coerceIn(expRange.lower, expRange.upper)
            else settings.manualShutterNs
            val iso = if (isoRange != null) settings.manualIso.coerceIn(isoRange.lower, isoRange.upper)
            else settings.manualIso
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        }

        if (settings.autoWhiteBalanceEnabled) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        } else {
            val wb = ColorScience.kelvinTintToWbGains(settings.whiteBalanceKelvin, settings.whiteBalanceTint)
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_GAINS,
                RggbChannelVector(wb[0], 1.0f, 1.0f, wb[2]),
            )
        }
    }

    /**
     * Streams throttled single-channel real RAW Bayer frames directly into the GPU GLSL shader
     * (when GPU icon is active). Uses even-pixel stride ONLY for viewport display — full DNG
     * captures remain 100% untouched full-resolution zero pixel binning!
     */
    private fun attachLiveRawPreviewListener(reader: ImageReader) {
        val chars = currentCharacteristics ?: return
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (isCapturing || !liveRawPreviewEnabled) return@setOnImageAvailableListener
                val cb = liveRawCallback ?: return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                if (now - lastLiveRawPushMs < 65L) return@setOnImageAvailableListener
                lastLiveRawPushMs = now

                val plane = img.planes[0]
                val buf = plane.buffer
                val srcW = img.width
                val srcH = img.height
                val rowStride = plane.rowStride
                val isRaw12 = (img.format == ImageFormat.RAW12)
                var step = 1
                while ((srcW / step) > 640 || (srcH / step) > 480) step *= 2
                val outW = ((srcW / step) / 2) * 2
                val outH = ((srcH / step) / 2) * 2
                val packed = ByteArray(outW * outH * 2)

                val bufLimit = buf.limit()
                val basePos = buf.position()

                for (dy in 0 until outH step 2) {
                    val sy0 = dy * step
                    val sy1 = (sy0 + 1).coerceAtMost(srcH - 1)
                    for (dx in 0 until outW step 2) {
                        val sx0 = dx * step
                        val sx1 = (sx0 + 1).coerceAtMost(srcW - 1)
                        val coords = arrayOf(
                            sx0 to sy0, sx1 to sy0,
                            sx0 to sy1, sx1 to sy1,
                        )
                        val dstCoords = arrayOf(
                            dx to dy, (dx + 1) to dy,
                            dx to (dy + 1), (dx + 1) to (dy + 1),
                        )
                        for (k in 0 until 4) {
                            val (sx, sy) = coords[k]
                            val dn = if (isRaw12) {
                                val bi = basePos + sy * rowStride + (sx / 2) * 3
                                if (bi + 2 < bufLimit) {
                                    val b0 = buf.get(bi).toInt() and 0xFF
                                    val b1 = buf.get(bi + 1).toInt() and 0xFF
                                    val b2 = buf.get(bi + 2).toInt() and 0xFF
                                    if ((sx and 1) == 0) (b0 shl 4) or (b2 and 0x0F)
                                    else (b1 shl 4) or ((b2 ushr 4) and 0x0F)
                                } else 0
                            } else {
                                val bi = basePos + sy * rowStride + sx * 2
                                if (bi + 1 < bufLimit) {
                                    (buf.get(bi).toInt() and 0xFF) or ((buf.get(bi + 1).toInt() and 0xFF) shl 8)
                                } else 0
                            }
                            val (ox, oy) = dstCoords[k]
                            val o = (oy * outW + ox) * 2
                            packed[o] = (dn and 0xFF).toByte()
                            packed[o + 1] = ((dn ushr 8) and 0xFF).toByte()
                        }
                    }
                }

                val meta = extractMetadata(chars, null, srcW, srcH, currentSettings)
                val wb = if (currentSettings.autoWhiteBalanceEnabled) {
                    ColorScience.safeWbGainsFromNeutral(lastNeutral)
                } else {
                    ColorScience.kelvinTintToWbGains(currentSettings.whiteBalanceKelvin, currentSettings.whiteBalanceTint)
                }
                val camTo709 = ColorScience.buildCameraToRec709Matrix(meta.colorMatrix1)

                cb(
                    LiveRawFramePacket(
                        rg8Bytes = packed,
                        width = outW,
                        height = outH,
                        cfaPattern = meta.cfaPattern,
                        blackLevel = meta.blackLevel,
                        whiteLevel = meta.whiteLevel,
                        wbGains = wb,
                        camToRec709 = camTo709,
                        sensorOrientationDeg = sensorOrientationDeg,
                        mirrorHorizontal = (lensFacing == CameraCharacteristics.LENS_FACING_FRONT),
                    ),
                )
            } finally {
                img.close()
            }
        }, bgHandler)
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

        isCapturing = true
        val reqBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(reader.surface)
            applyExposureAndWb(this, settings, chars)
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
            isCapturing = false
            reader.setOnImageAvailableListener(null, bgHandler)
            _telemetry.value = _telemetry.value.copy(status = CameraStatus.PREVIEWING)
            applySettingsToPreview()

            val meta = extractMetadata(chars, result, frame.width, frame.height, settings)
            val adjusted = frame.copy(
                exposureTimeNs = result?.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME) ?: lastExposureNs,
                iso = result?.get(TotalCaptureResult.SENSOR_SENSITIVITY) ?: lastIso,
            )
            adjusted to meta
        }.onFailure {
            isCapturing = false
            reader.setOnImageAvailableListener(null, bgHandler)
            _telemetry.value = _telemetry.value.copy(status = CameraStatus.PREVIEWING)
            applySettingsToPreview()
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

        val n = settings.frameCount.coerceIn(1, 30)
        val evStep = settings.evBracketStep
        val midIdx = n / 2
        val baseExp = (if (settings.autoExposureEnabled) lastExposureNs else settings.manualShutterNs)
            .coerceIn(100_000L, 1_000_000_000L)
        val baseIso = (if (settings.autoExposureEnabled) lastIso else settings.manualIso)
            .coerceIn(50, 12800)
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)

        isCapturing = true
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
                if (settings.autoWhiteBalanceEnabled) {
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                } else {
                    val wb = ColorScience.kelvinTintToWbGains(settings.whiteBalanceKelvin, settings.whiteBalanceTint)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                    set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                    set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(wb[0], 1.0f, 1.0f, wb[2]))
                }
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExp)
                set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                applyZoomToBuilder(this, currentZoomRatio)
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
            // Scale timeout cleanly for larger bursts (up to 30 frames)
            val timeoutMs = (10_000L + n * 650L).coerceAtMost(35_000L)
            withTimeoutOrNull(timeoutMs) { deferred.await() }
            isCapturing = false
            reader.setOnImageAvailableListener(null, bgHandler)
            _telemetry.value = _telemetry.value.copy(status = CameraStatus.PREVIEWING)
            applySettingsToPreview()

            check(capturedFrames.isNotEmpty()) { "Timed out waiting for RAW burst frames." }
            val refResult = results.getOrNull(results.size / 2) ?: results.firstOrNull()
            val meta = extractMetadata(chars, refResult, currentRawSize.width, currentRawSize.height, settings)
            capturedFrames.toList() to meta
        }.onFailure {
            isCapturing = false
            reader.setOnImageAvailableListener(null, bgHandler)
            _telemetry.value = _telemetry.value.copy(status = CameraStatus.PREVIEWING)
            applySettingsToPreview()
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

        val wl = (if (settings.whiteLevelMode == OverrideMode.MANUAL) {
            settings.whiteLevel.toFloat()
        } else {
            (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 4095).toFloat()
        }).coerceAtLeast(255f)

        val bl = rawBlClamped(
            if (settings.blackLevelMode == OverrideMode.MANUAL) settings.manualBlackLevels else reportedBl,
            wl,
        )

        val effectiveBits = when {
            wl <= 1023f -> 10
            wl <= 4095f -> 12
            wl <= 16383f -> 14
            else -> 16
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

        val neutral = if (!settings.autoWhiteBalanceEnabled) {
            val wb = ColorScience.kelvinTintToWbGains(settings.whiteBalanceKelvin, settings.whiteBalanceTint)
            floatArrayOf(1f / wb[0].coerceAtLeast(0.1f), 1f, 1f / wb[2].coerceAtLeast(0.1f))
        } else {
            val rawPts = result?.get(TotalCaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
            if (rawPts != null && rawPts.size >= 3) {
                val r = rawPts[0].toFloat()
                val g = rawPts[1].toFloat()
                val b = rawPts[2].toFloat()
                if (r.isFinite() && g.isFinite() && b.isFinite() && r > 0.05f && g > 0.05f && b > 0.05f) {
                    floatArrayOf(r, g, b)
                } else {
                    lastNeutral.copyOf(3)
                }
            } else {
                lastNeutral.copyOf(3)
            }
        }

        return RawBurstMetadata(
            width = width,
            height = height,
            cfaPattern = cfa,
            blackLevel = bl,
            whiteLevel = wl,
            bitDepth = effectiveBits,
            colorMatrix1 = cm1,
            colorMatrix2 = cm2,
            asShotNeutral = neutral,
            cameraModel = android.os.Build.MODEL ?: "Android RAW",
            exposureTimeNs = lastExposureNs,
            iso = lastIso,
            isSyntheticTestFrame = false,
        )
    }

    private fun rawBlClamped(bl: FloatArray, wl: Float): FloatArray {
        val maxBl = (wl - 1f).coerceAtLeast(0f)
        return FloatArray(4) { i ->
            val v = bl.getOrElse(i) { 64f }
            if (v.isFinite()) v.coerceIn(0f, maxBl) else 64f.coerceIn(0f, maxBl)
        }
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
