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
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.RggbChannelVector
import com.example.color.ColorScience
import com.example.data.OverrideMode
import com.example.data.SensorSettings
import com.example.data.VendorTagType
import com.example.gl.LiveRawFramePacket
import com.example.raw.CapturedRawFrame
import com.example.raw.LensShadingData
import com.example.raw.RawBurstMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlin.math.roundToInt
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

data class LiveHistogramData(
    val luma: FloatArray,
    val r: FloatArray,
    val g: FloatArray,
    val b: FloatArray,
    val highlightClipPercent: Float = 0f,
)

data class CameraUiTelemetry(
    val status: CameraStatus = CameraStatus.IDLE,
    val cameraId: String = "",
    val lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK,
    val rawFormatLabel: String = "RAW_SENSOR",
    val rawResolutionLabel: String = "—",
    val liveExposureNs: Long = 10_000_000L,
    val liveIso: Int = 100,
    val livePostRawGain: Float = 1.0f,
    val liveZoomRatio: Float = 1.0f,
    val maxZoomRatio: Float = 4.0f,
    val minFocusDistance: Float = 0f,
    val afAeLocked: Boolean = false,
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
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val stateLock = Any()

    @Volatile
    private var openGeneration: Long = 0L

    @Volatile
    private var activeSurfaceTexture: SurfaceTexture? = null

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

    private val _liveHistogram = MutableStateFlow<LiveHistogramData?>(null)
    val liveHistogram: StateFlow<LiveHistogramData?> = _liveHistogram.asStateFlow()

    @Volatile
    private var lastExposureNs: Long = 10_000_000L

    @Volatile
    private var lastIso: Int = 100

    // Small timestamp ring buffer so each live RAW ImageReader frame knows its exact ISO & shutter
    private val frameMetaLock = Any()
    private val frameMetaTs = LongArray(12)
    private val frameMetaIso = IntArray(12)
    private val frameMetaExp = LongArray(12)
    private var frameMetaHead = 0

    private val previewUpdateRunnable = Runnable {
        val (gen, device, session) = synchronized(stateLock) {
            Triple(openGeneration, cameraDevice, captureSession)
        }
        if (device != null && session != null) {
            startPreview(gen, device, session, hasRawTarget = (rawReader != null))
        }
    }

    @Volatile
    private var currentZoomRatio: Float = 1.0f

    @Volatile
    private var activeMaxZoom: Float = 4.0f

    @Volatile
    private var activeMinFocusDistance: Float = 0f

    @Volatile
    private var afAeLocked: Boolean = false

    @Volatile
    private var activeMeteringRect: MeteringRectangle? = null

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
    private var lastPostRawBoost: Int = 100

    @Volatile
    private var sensorOrientationDeg: Int = 90

    fun getCurrentSensorOrientation(): Pair<Int, Boolean> =
        sensorOrientationDeg to (lensFacing == CameraCharacteristics.LENS_FACING_FRONT)

    private fun ensureThread(): Handler? = synchronized(stateLock) {
        if (bgThread == null || bgThread?.isAlive != true) {
            runCatching {
                bgThread = HandlerThread("RawStackCamera2").also { it.start() }
                bgHandler = Handler(bgThread!!.looper)
            }.onFailure { err ->
                Log.e(tag, "Failed to start camera background thread", err)
            }
        }
        bgHandler
    }

    private fun postToBg(action: () -> Unit) {
        val handler = ensureThread()
        if (handler != null) {
            handler.post {
                runCatching { action() }.onFailure { err ->
                    Log.w(tag, "Background camera action ignored: ${err.message}", err)
                }
            }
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

    /**
     * Coalesced live update for manual ISO / shutter drags so hardware registers update cleanly
     * without flooding setRepeatingRequest on every touch event.
     */
    fun previewManualExposure(autoEnabled: Boolean, iso: Int, shutterNs: Long) {
        currentSettings = currentSettings.copy(
            autoExposureEnabled = autoEnabled,
            manualIso = iso.coerceIn(50, 3200),
            manualShutterNs = shutterNs.coerceIn(100_000L, 4_000_000_000L),
        )
        if (_telemetry.value.status == CameraStatus.PREVIEWING) {
            applySettingsToPreview()
        }
    }

    /**
     * Coalesced live update for manual WB / Tint drags so hardware AWB/gains match the GPU preview.
     */
    fun previewManualWhiteBalance(autoEnabled: Boolean, kelvin: Int, tint: Float) {
        currentSettings = currentSettings.copy(
            autoWhiteBalanceEnabled = autoEnabled,
            whiteBalanceKelvin = kelvin.coerceIn(2500, 9000),
            whiteBalanceTint = tint.coerceIn(-50f, 50f),
        )
        if (_telemetry.value.status == CameraStatus.PREVIEWING) {
            applySettingsToPreview()
        }
    }

    @SuppressLint("MissingPermission")
    fun openCamera(surfaceTexture: SurfaceTexture, settings: SensorSettings) {
        val cm = cameraManager
        if (cm == null) {
            _telemetry.value = _telemetry.value.copy(
                status = CameraStatus.NO_RAW_SUPPORT,
                lastError = "Camera service unavailable on this device.",
            )
            return
        }

        // Deduplicate back-to-back calls for the exact same SurfaceTexture while opening/previewing
        synchronized(stateLock) {
            val st = _telemetry.value.status
            if (activeSurfaceTexture === surfaceTexture &&
                (st == CameraStatus.OPENING || st == CameraStatus.PREVIEWING || st == CameraStatus.CAPTURING_BURST)
            ) {
                currentSettings = settings
                return
            }
        }

        currentSettings = settings
        val handler = ensureThread()
        if (handler == null) {
            _telemetry.value = _telemetry.value.copy(
                status = CameraStatus.ERROR,
                lastError = "Unable to start camera thread.",
            )
            return
        }

        val gen = synchronized(stateLock) {
            closeCameraLocked()
            activeSurfaceTexture = surfaceTexture
            _telemetry.value = _telemetry.value.copy(status = CameraStatus.OPENING, lastError = null)
            ++openGeneration
        }

        // Perform all Camera2 metadata lookup, ImageReader allocation, and openCamera on bgHandler
        // so the UI thread stays responsive and races with closeCamera() are eliminated.
        handler.post {
            try {
                openCameraOnBg(gen, cm, handler, surfaceTexture, settings)
            } catch (t: Throwable) {
                Log.e(tag, "openCamera failed", t)
                synchronized(stateLock) {
                    if (openGeneration == gen) {
                        closeCameraLocked()
                        _telemetry.value = _telemetry.value.copy(
                            status = CameraStatus.ERROR,
                            lastError = t.message ?: "Unable to open camera (${t.javaClass.simpleName}).",
                        )
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraOnBg(
        gen: Long,
        cm: CameraManager,
        handler: Handler,
        surfaceTexture: SurfaceTexture,
        settings: SensorSettings,
    ) {
        if (openGeneration != gen) return

        val ids = runCatching { cm.cameraIdList }.getOrNull().orEmpty()
        if (ids.isEmpty()) {
            _telemetry.value = _telemetry.value.copy(
                status = CameraStatus.NO_RAW_SUPPORT,
                lastError = "No hardware Camera2 device detected.",
            )
            return
        }

        val targetId = ids.firstOrNull { id ->
            runCatching {
                cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == lensFacing
            }.getOrDefault(false)
        } ?: ids.first()

        val chars = runCatching { cm.getCameraCharacteristics(targetId) }.getOrNull()
        if (chars == null) {
            _telemetry.value = _telemetry.value.copy(
                status = CameraStatus.ERROR,
                lastError = "Failed to read characteristics for camera $targetId",
            )
            return
        }
        if (openGeneration != gen) return

        currentCharacteristics = chars
        sensorOrientationDeg = runCatching {
            chars.get(CameraCharacteristics.SENSOR_ORIENTATION)
        }.getOrNull() ?: 90
        activeMinFocusDistance = runCatching {
            chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
        }.getOrNull()?.takeIf { it.isFinite() && it >= 0f } ?: 0f
        activeMaxZoom = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 4.0f
            } else {
                chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f
            }
        }.getOrNull()?.takeIf { it.isFinite() }?.coerceAtLeast(1.0f) ?: 4.0f
        currentZoomRatio = 1.0f
        afAeLocked = false
        activeMeteringRect = null
        _telemetry.value = _telemetry.value.copy(
            liveZoomRatio = 1.0f,
            maxZoomRatio = activeMaxZoom,
            minFocusDistance = activeMinFocusDistance,
            afAeLocked = false,
        )

        val map = runCatching {
            chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        }.getOrNull()
        val rawSensorSizes = runCatching {
            map?.getOutputSizes(ImageFormat.RAW_SENSOR)
        }.getOrNull()?.filter { it.width > 0 && it.height > 0 }
        val raw12Sizes = runCatching {
            map?.getOutputSizes(ImageFormat.RAW12)
        }.getOrNull()?.filter { it.width > 0 && it.height > 0 }
        val caps = runCatching {
            chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        }.getOrNull() ?: IntArray(0)
        val hasRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)

        val formatAndSize = when {
            !rawSensorSizes.isNullOrEmpty() -> {
                ImageFormat.RAW_SENSOR to rawSensorSizes.maxBy { it.width.toLong() * it.height.toLong() }
            }
            !raw12Sizes.isNullOrEmpty() -> {
                ImageFormat.RAW12 to raw12Sizes.maxBy { it.width.toLong() * it.height.toLong() }
            }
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

        val previewSizes = runCatching {
            map?.getOutputSizes(SurfaceTexture::class.java)
        }.getOrNull()?.filter { it.width > 0 && it.height > 0 }
        val chosenPreview = previewSizes?.firstOrNull { it.width in 960..1920 }
            ?: previewSizes?.firstOrNull()
            ?: Size(1280, 720)

        val pSurf = runCatching {
            surfaceTexture.setDefaultBufferSize(chosenPreview.width, chosenPreview.height)
            Surface(surfaceTexture)
        }.getOrNull()
        if (pSurf == null || !pSurf.isValid) {
            runCatching { pSurf?.release() }
            _telemetry.value = _telemetry.value.copy(
                status = CameraStatus.ERROR,
                lastError = "Preview surface became unavailable.",
            )
            return
        }

        var createdReader: ImageReader? = null
        var rawAllocError: String? = null
        if (hasRaw && formatAndSize != null) {
            val fmt = formatAndSize.first
            val sz = formatAndSize.second
            currentFormat = fmt
            currentRawSize = sz
            // Keep ImageReader buffer lean so 12MP-50MP sensors never blow DMA-BUF / ION memory.
            // Frames are drained continuously via onImageAvailableListener during bursts.
            val candidateCounts = listOf(4, 3, 2)
            for (maxImages in candidateCounts) {
                val attempt = runCatching {
                    ImageReader.newInstance(sz.width, sz.height, fmt, maxImages)
                }
                val r = attempt.getOrNull()
                if (r != null) {
                    createdReader = r
                    break
                } else {
                    rawAllocError = attempt.exceptionOrNull()?.message
                    Log.w(tag, "ImageReader alloc failed (${sz.width}x${sz.height}, max=$maxImages): $rawAllocError")
                }
            }
            if (createdReader != null) {
                _telemetry.value = _telemetry.value.copy(
                    cameraId = targetId,
                    lensFacing = lensFacing,
                    rawFormatLabel = if (fmt == ImageFormat.RAW12) "RAW12" else "RAW_SENSOR",
                    rawResolutionLabel = "${sz.width}×${sz.height}",
                )
            } else {
                _telemetry.value = _telemetry.value.copy(
                    cameraId = targetId,
                    lensFacing = lensFacing,
                    rawFormatLabel = "Preview Only",
                    rawResolutionLabel = "${chosenPreview.width}×${chosenPreview.height}",
                    lastError = rawAllocError ?: "Device rejected RAW buffer allocation; opened preview only.",
                )
            }
        }

        synchronized(stateLock) {
            if (openGeneration != gen) {
                runCatching { createdReader?.close() }
                runCatching { pSurf.release() }
                return
            }
            previewSurface = pSurf
            rawReader = createdReader
        }

        runCatching {
            cm.openCamera(targetId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    val active = synchronized(stateLock) {
                        if (openGeneration != gen) {
                            false
                        } else {
                            cameraDevice = device
                            true
                        }
                    }
                    if (!active) {
                        runCatching { device.close() }
                        return
                    }
                    val includeRaw = hasRaw && rawReader != null
                    createSession(gen, device, includeRaw, allowPreviewFallback = true)
                }

                override fun onDisconnected(device: CameraDevice) {
                    runCatching { device.close() }
                    synchronized(stateLock) {
                        if (openGeneration == gen) {
                            closeCameraLocked()
                            _telemetry.value = _telemetry.value.copy(
                                status = CameraStatus.IDLE,
                                lastError = null,
                            )
                        }
                    }
                }

                override fun onError(device: CameraDevice, error: Int) {
                    runCatching { device.close() }
                    synchronized(stateLock) {
                        if (openGeneration == gen) {
                            closeCameraLocked()
                            _telemetry.value = _telemetry.value.copy(
                                status = CameraStatus.ERROR,
                                lastError = "Camera2 error code $error",
                            )
                        }
                    }
                }
            }, handler)
        }.onFailure { err ->
            synchronized(stateLock) {
                if (openGeneration == gen) {
                    closeCameraLocked()
                    _telemetry.value = _telemetry.value.copy(
                        status = CameraStatus.ERROR,
                        lastError = err.message ?: "Unable to open camera.",
                    )
                }
            }
        }
    }

    fun switchLens(surfaceTexture: SurfaceTexture, settings: SensorSettings) {
        synchronized(stateLock) {
            activeSurfaceTexture = null
            lensFacing = if (lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
        }
        openCamera(surfaceTexture, settings)
    }

    @Suppress("DEPRECATION")
    private fun createSession(
        gen: Long,
        device: CameraDevice,
        includeRaw: Boolean,
        allowPreviewFallback: Boolean,
    ) {
        val (pSurf, reader) = synchronized(stateLock) {
            if (openGeneration != gen) return
            previewSurface to rawReader
        }
        if (pSurf == null || !pSurf.isValid) {
            _telemetry.value = _telemetry.value.copy(
                status = CameraStatus.ERROR,
                lastError = "Preview surface is invalid.",
            )
            return
        }
        val rawSurface = if (includeRaw && reader != null) {
            runCatching { reader.surface }.getOrNull()?.takeIf { it.isValid }
        } else {
            null
        }
        val useRaw = rawSurface != null
        val targets = if (useRaw) listOf(pSurf, rawSurface!!) else listOf(pSurf)
        val handler = ensureThread() ?: return

        runCatching {
            device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    val active = synchronized(stateLock) {
                        if (openGeneration != gen) {
                            false
                        } else {
                            captureSession = session
                            true
                        }
                    }
                    if (!active) {
                        runCatching { session.close() }
                        return
                    }
                    startPreview(gen, device, session, hasRawTarget = useRaw)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (openGeneration != gen) return
                    if (useRaw && allowPreviewFallback) {
                        Log.w(tag, "RAW+Preview session rejected by HAL; falling back to preview-only.")
                        synchronized(stateLock) {
                            runCatching { rawReader?.close() }
                            rawReader = null
                        }
                        _telemetry.value = _telemetry.value.copy(
                            rawFormatLabel = "Preview Only",
                            lastError = "This camera rejected simultaneous RAW stream; running preview only.",
                        )
                        createSession(gen, device, includeRaw = false, allowPreviewFallback = false)
                    } else {
                        _telemetry.value = _telemetry.value.copy(
                            status = CameraStatus.ERROR,
                            lastError = "CaptureSession configuration failed.",
                        )
                    }
                }
            }, handler)
        }.onFailure { err ->
            Log.e(tag, "createCaptureSession failed (useRaw=$useRaw)", err)
            if (useRaw && allowPreviewFallback && openGeneration == gen) {
                synchronized(stateLock) {
                    runCatching { rawReader?.close() }
                    rawReader = null
                }
                _telemetry.value = _telemetry.value.copy(
                    rawFormatLabel = "Preview Only",
                    lastError = err.message ?: "RAW stream unsupported; running preview only.",
                )
                createSession(gen, device, includeRaw = false, allowPreviewFallback = false)
            } else if (openGeneration == gen) {
                _telemetry.value = _telemetry.value.copy(
                    status = CameraStatus.ERROR,
                    lastError = err.message ?: "Failed to create camera session.",
                )
            }
        }
    }

    private fun startPreview(
        gen: Long,
        device: CameraDevice,
        session: CameraCaptureSession,
        hasRawTarget: Boolean = (rawReader != null),
    ) {
        val (pSurf, reader) = synchronized(stateLock) {
            if (openGeneration != gen) return
            previewSurface to rawReader
        }
        if (pSurf == null || !pSurf.isValid) return

        val handler = ensureThread() ?: return
        val tapRawStream = hasRawTarget && liveRawPreviewEnabled && reader != null && !isCapturing

        val reqBuilder = runCatching {
            device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        }.getOrElse { err ->
            Log.e(tag, "createCaptureRequest failed", err)
            if (openGeneration == gen) {
                _telemetry.value = _telemetry.value.copy(
                    status = CameraStatus.ERROR,
                    lastError = err.message ?: "Failed to build preview request.",
                )
            }
            return
        }

        val addedPreview = runCatching { reqBuilder.addTarget(pSurf) }.isSuccess
        if (!addedPreview) return

        var rawAttached = false
        if (tapRawStream && reader != null) {
            rawAttached = runCatching {
                val rs = reader.surface
                if (rs.isValid) {
                    reqBuilder.addTarget(rs)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
        }

        runCatching { applyFocusToBuilder(reqBuilder, currentSettings) }
        runCatching { applyExposureAndWb(reqBuilder, currentSettings, chars = currentCharacteristics) }
        activeMeteringRect?.let { mr ->
            if (currentSettings.autoFocusEnabled) {
                runCatching { reqBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(mr)) }
            }
            if (currentSettings.autoExposureEnabled) {
                runCatching { reqBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(mr)) }
            }
        }
        if (afAeLocked) {
            runCatching { reqBuilder.set(CaptureRequest.CONTROL_AE_LOCK, true) }
        }
        runCatching { applyZoomToBuilder(reqBuilder, currentZoomRatio) }

        if (rawAttached && reader != null) {
            attachLiveRawPreviewListener(reader)
        } else if (!isCapturing && reader != null) {
            runCatching { reader.setOnImageAvailableListener(null, handler) }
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
                        if (openGeneration != gen) return
                        runCatching {
                            val resExp = result.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME)
                            val resIso = result.get(TotalCaptureResult.SENSOR_SENSITIVITY)
                            val resTs = result.get(TotalCaptureResult.SENSOR_TIMESTAMP)
                            if (resExp != null) lastExposureNs = resExp
                            if (resIso != null) lastIso = resIso
                            if (resTs != null && resIso != null && resExp != null) {
                                synchronized(frameMetaLock) {
                                    val idx = frameMetaHead
                                    frameMetaTs[idx] = resTs
                                    frameMetaIso[idx] = resIso
                                    frameMetaExp[idx] = resExp
                                    frameMetaHead = (idx + 1) % frameMetaTs.size
                                }
                            }
                            runCatching { result.get(TotalCaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) }
                                .getOrNull()
                                ?.let { boost ->
                                    if (boost >= 100) {
                                        lastPostRawBoost = boost.coerceIn(100, 400)
                                    }
                                }
                            result.get(TotalCaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.let { pts ->
                                if (pts.size >= 3) {
                                    val r = pts[0].toFloat()
                                    val g = pts[1].toFloat()
                                    val b = pts[2].toFloat()
                                    if (r.isFinite() && g.isFinite() && b.isFinite() &&
                                        r > 0.05f && g > 0.05f && b > 0.05f
                                    ) {
                                        lastNeutral = floatArrayOf(r, g, b)
                                    }
                                }
                            }
                            _telemetry.value = _telemetry.value.copy(
                                liveExposureNs = lastExposureNs,
                                liveIso = lastIso,
                                livePostRawGain = (lastPostRawBoost / 100f).coerceIn(1.0f, 4.0f),
                            )
                        }
                    }
                },
                handler,
            )
        }.onFailure { err ->
            Log.w(tag, "setRepeatingRequest failed: ${err.message}", err)
            if (openGeneration == gen) {
                _telemetry.value = _telemetry.value.copy(
                    status = CameraStatus.ERROR,
                    lastError = err.message ?: "Preview stream interrupted.",
                )
            }
        }
    }

    private fun applySettingsToPreview() {
        val h = bgHandler ?: return
        h.removeCallbacks(previewUpdateRunnable)
        h.post(previewUpdateRunnable)
    }

    private fun applyFocusToBuilder(builder: CaptureRequest.Builder, settings: SensorSettings) {
        if (settings.autoFocusEnabled || activeMinFocusDistance <= 0f) {
            runCatching {
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    if (afAeLocked) CaptureRequest.CONTROL_AF_MODE_AUTO
                    else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                )
            }
        } else {
            runCatching { builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF) }
            // normalized 0f -> infinity (0 diopters), 1f -> closest macro (activeMinFocusDistance)
            val diopters = (settings.manualFocusNormalized.coerceIn(0f, 1f) * activeMinFocusDistance)
            runCatching { builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters) }
        }
    }

    private fun applyExposureAndWb(
        builder: CaptureRequest.Builder,
        settings: SensorSettings,
        chars: CameraCharacteristics?,
    ) {
        runCatching { builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO) }
        runCatching { builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED) }
        runCatching { builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO) }

        if (settings.autoExposureEnabled) {
            runCatching { builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON) }
            runCatching { builder.set(CaptureRequest.CONTROL_AE_LOCK, afAeLocked) }
            // Allow Vivo/MediaTek AE to drop FPS in dim light instead of capping shutter at 1/30s
            runCatching {
                val fpsRanges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                val bestLowLightRange = fpsRanges
                    ?.filter { it.upper >= 30 }
                    ?.minWithOrNull(compareBy<android.util.Range<Int>>({ it.lower }, { -it.upper }))
                    ?: fpsRanges?.maxByOrNull { it.upper - it.lower }
                if (bestLowLightRange != null) {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, bestLowLightRange)
                }
            }
            val evRange = runCatching { chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) }.getOrNull()
            val evStep = runCatching { chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() }.getOrNull() ?: 0f
            if (evRange != null && evStep > 0.001f) {
                val steps = (settings.evBias / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)
                runCatching { builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps) }
            }
        } else {
            runCatching { builder.set(CaptureRequest.CONTROL_AE_LOCK, false) }
            runCatching { builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF) }
            val expRange = runCatching { chars?.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) }.getOrNull()
            val isoRange = runCatching { chars?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) }.getOrNull()
            val evMult = 2.0.pow(settings.evBias.toDouble())
            val rawExp = (settings.manualShutterNs * evMult).toLong()
            val exp = if (expRange != null) rawExp.coerceIn(expRange.lower, expRange.upper) else rawExp
            val manualIso = settings.manualIso.coerceIn(50, 3200)
            val iso = if (isoRange != null) manualIso.coerceIn(isoRange.lower, isoRange.upper.coerceAtMost(3200))
            else manualIso
            runCatching { builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp) }
            runCatching { builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso) }
        }

        if (settings.autoWhiteBalanceEnabled) {
            runCatching { builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO) }
        } else {
            val wb = ColorScience.kelvinTintToWbGains(settings.whiteBalanceKelvin, settings.whiteBalanceTint)
            runCatching { builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF) }
            runCatching { builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX) }
            runCatching {
                builder.set(
                    CaptureRequest.COLOR_CORRECTION_GAINS,
                    RggbChannelVector(wb[0], 1.0f, 1.0f, wb[2]),
                )
            }
        }
    }

    /**
     * Triggers tap-to-focus & AE metering at normalized viewfinder coordinates [0..1, 0..1].
     * Optionally locks AF/AE immediately.
     */
    fun triggerFocusAt(normX: Float, normY: Float, lockAeAf: Boolean = false) {
        val chars = currentCharacteristics ?: return
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurf = previewSurface ?: return
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        val nx = normX.coerceIn(0f, 1f)
        val ny = normY.coerceIn(0f, 1f)
        val isFront = (lensFacing == CameraCharacteristics.LENS_FACING_FRONT)
        val mx = if (isFront) 1f - nx else nx
        val (sx, sy) = when (sensorOrientationDeg) {
            90 -> ny to (1f - mx)
            180 -> (1f - mx) to (1f - ny)
            270 -> (1f - ny) to mx
            else -> mx to ny
        }
        val boxW = (activeArray.width() * 0.14f).toInt().coerceAtLeast(32)
        val boxH = (activeArray.height() * 0.14f).toInt().coerceAtLeast(32)
        val cx = (activeArray.left + sx * activeArray.width()).toInt()
        val cy = (activeArray.top + sy * activeArray.height()).toInt()
        val left = (cx - boxW / 2).coerceIn(activeArray.left, activeArray.right - boxW)
        val top = (cy - boxH / 2).coerceIn(activeArray.top, activeArray.bottom - boxH)
        val rect = MeteringRectangle(left, top, boxW, boxH, MeteringRectangle.METERING_WEIGHT_MAX)

        activeMeteringRect = rect
        afAeLocked = lockAeAf
        _telemetry.value = _telemetry.value.copy(afAeLocked = lockAeAf)

        postToBg {
            val (gen, curDevice, curSession, curSurf) = synchronized(stateLock) {
                if (cameraDevice !== device || captureSession !== session || previewSurface !== pSurf) return@postToBg
                arrayOf<Any?>(openGeneration, cameraDevice, captureSession, previewSurface)
            }
            val g = gen as Long
            val d = curDevice as? CameraDevice ?: return@postToBg
            val s = curSession as? CameraCaptureSession ?: return@postToBg
            val surf = curSurf as? Surface ?: return@postToBg
            if (!surf.isValid || openGeneration != g) return@postToBg
            runCatching {
                val triggerBuilder = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(surf)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                    if (currentSettings.autoExposureEnabled) {
                        set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                    }
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    applyExposureAndWb(this, currentSettings, chars)
                    applyZoomToBuilder(this, currentZoomRatio)
                }
                s.capture(triggerBuilder.build(), null, ensureThread())
                if (openGeneration == g) {
                    startPreview(g, d, s, hasRawTarget = (rawReader != null))
                }
            }
        }
    }

    fun setAfAeLocked(locked: Boolean) {
        afAeLocked = locked
        if (!locked) activeMeteringRect = null
        _telemetry.value = _telemetry.value.copy(afAeLocked = locked)
        applySettingsToPreview()
    }

    /**
     * Streams throttled single-channel real RAW Bayer frames directly into the GPU GLSL shader
     * (when GPU icon is active). Uses even-pixel stride ONLY for viewport display — full DNG
     * captures remain 100% untouched full-resolution zero pixel binning!
     */
    private fun attachLiveRawPreviewListener(reader: ImageReader) {
        val chars = currentCharacteristics ?: return
        val handler = ensureThread() ?: return
        var cachedMeta: RawBurstMetadata? = null
        var cachedMetaW = -1
        var cachedMetaH = -1
        var cachedCamTo709: FloatArray? = null
        var cachedWbKey = ""
        runCatching {
            reader.setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    if (isCapturing || !liveRawPreviewEnabled) return@setOnImageAvailableListener
                    val cb = liveRawCallback ?: return@setOnImageAvailableListener
                    val now = System.currentTimeMillis()
                    val minIntervalMs = if (com.example.gl.GpuRawExportEngine.isRendering) 220L else 45L
                    if (now - lastLiveRawPushMs < minIntervalMs) return@setOnImageAvailableListener
                    lastLiveRawPushMs = now

                    val planes = img.planes
                    if (planes.isEmpty()) return@setOnImageAvailableListener
                    val plane = planes[0]
                    val buf = plane.buffer
                    val srcW = img.width
                    val srcH = img.height
                    if (srcW < 4 || srcH < 4) return@setOnImageAvailableListener
                    val rowStride = plane.rowStride
                    val isRaw12 = (img.format == ImageFormat.RAW12)
                    var step = 1
                    while ((srcW / step) > 1280 || (srcH / step) > 960) step *= 2
                    val outW = ((srcW / step) / 2) * 2
                    val outH = ((srcH / step) / 2) * 2
                    if (outW < 2 || outH < 2) return@setOnImageAvailableListener
                    val neededBytes = outW * outH * 2
                    val packed = acquireLiveRawBuffer(neededBytes)

                    val bufLimit = buf.limit()
                    val basePos = buf.position()

                    if (isRaw12) {
                        for (dy in 0 until outH step 2) {
                            val sy0 = dy * step
                            val sy1 = (sy0 + 1).coerceAtMost(srcH - 1)
                            val sRow0 = basePos + sy0 * rowStride
                            val sRow1 = basePos + sy1 * rowStride
                            val dRow0 = dy * outW * 2
                            val dRow1 = (dy + 1) * outW * 2
                            for (dx in 0 until outW step 2) {
                                val sx0 = dx * step
                                val sx1 = (sx0 + 1).coerceAtMost(srcW - 1)
                                val dOff = dx * 2

                                val bi00 = sRow0 + (sx0 shr 1) * 3
                                val dn00 = if (bi00 >= 0 && bi00 + 2 < bufLimit) {
                                    val b0 = buf.get(bi00).toInt() and 0xFF
                                    val b1 = buf.get(bi00 + 1).toInt() and 0xFF
                                    val b2 = buf.get(bi00 + 2).toInt() and 0xFF
                                    if ((sx0 and 1) == 0) (b0 shl 4) or (b2 and 0x0F) else (b1 shl 4) or ((b2 ushr 4) and 0x0F)
                                } else 0
                                packed[dRow0 + dOff] = (dn00 and 0xFF).toByte()
                                packed[dRow0 + dOff + 1] = ((dn00 ushr 8) and 0xFF).toByte()

                                val bi10 = sRow0 + (sx1 shr 1) * 3
                                val dn10 = if (bi10 >= 0 && bi10 + 2 < bufLimit) {
                                    val b0 = buf.get(bi10).toInt() and 0xFF
                                    val b1 = buf.get(bi10 + 1).toInt() and 0xFF
                                    val b2 = buf.get(bi10 + 2).toInt() and 0xFF
                                    if ((sx1 and 1) == 0) (b0 shl 4) or (b2 and 0x0F) else (b1 shl 4) or ((b2 ushr 4) and 0x0F)
                                } else 0
                                packed[dRow0 + dOff + 2] = (dn10 and 0xFF).toByte()
                                packed[dRow0 + dOff + 3] = ((dn10 ushr 8) and 0xFF).toByte()

                                val bi01 = sRow1 + (sx0 shr 1) * 3
                                val dn01 = if (bi01 >= 0 && bi01 + 2 < bufLimit) {
                                    val b0 = buf.get(bi01).toInt() and 0xFF
                                    val b1 = buf.get(bi01 + 1).toInt() and 0xFF
                                    val b2 = buf.get(bi01 + 2).toInt() and 0xFF
                                    if ((sx0 and 1) == 0) (b0 shl 4) or (b2 and 0x0F) else (b1 shl 4) or ((b2 ushr 4) and 0x0F)
                                } else 0
                                packed[dRow1 + dOff] = (dn01 and 0xFF).toByte()
                                packed[dRow1 + dOff + 1] = ((dn01 ushr 8) and 0xFF).toByte()

                                val bi11 = sRow1 + (sx1 shr 1) * 3
                                val dn11 = if (bi11 >= 0 && bi11 + 2 < bufLimit) {
                                    val b0 = buf.get(bi11).toInt() and 0xFF
                                    val b1 = buf.get(bi11 + 1).toInt() and 0xFF
                                    val b2 = buf.get(bi11 + 2).toInt() and 0xFF
                                    if ((sx1 and 1) == 0) (b0 shl 4) or (b2 and 0x0F) else (b1 shl 4) or ((b2 ushr 4) and 0x0F)
                                } else 0
                                packed[dRow1 + dOff + 2] = (dn11 and 0xFF).toByte()
                                packed[dRow1 + dOff + 3] = ((dn11 ushr 8) and 0xFF).toByte()
                            }
                        }
                    } else {
                        for (dy in 0 until outH step 2) {
                            val sy0 = dy * step
                            val sy1 = (sy0 + 1).coerceAtMost(srcH - 1)
                            val sRow0 = basePos + sy0 * rowStride
                            val sRow1 = basePos + sy1 * rowStride
                            val dRow0 = dy * outW * 2
                            val dRow1 = (dy + 1) * outW * 2
                            for (dx in 0 until outW step 2) {
                                val sx0 = dx * step
                                val sx1 = (sx0 + 1).coerceAtMost(srcW - 1)
                                val dOff = dx * 2

                                val bi00 = sRow0 + (sx0 shl 1)
                                if (bi00 >= 0 && bi00 + 1 < bufLimit) {
                                    packed[dRow0 + dOff] = buf.get(bi00)
                                    packed[dRow0 + dOff + 1] = buf.get(bi00 + 1)
                                }
                                val bi10 = sRow0 + (sx1 shl 1)
                                if (bi10 >= 0 && bi10 + 1 < bufLimit) {
                                    packed[dRow0 + dOff + 2] = buf.get(bi10)
                                    packed[dRow0 + dOff + 3] = buf.get(bi10 + 1)
                                }
                                val bi01 = sRow1 + (sx0 shl 1)
                                if (bi01 >= 0 && bi01 + 1 < bufLimit) {
                                    packed[dRow1 + dOff] = buf.get(bi01)
                                    packed[dRow1 + dOff + 1] = buf.get(bi01 + 1)
                                }
                                val bi11 = sRow1 + (sx1 shl 1)
                                if (bi11 >= 0 && bi11 + 1 < bufLimit) {
                                    packed[dRow1 + dOff + 2] = buf.get(bi11)
                                    packed[dRow1 + dOff + 3] = buf.get(bi11 + 1)
                                }
                            }
                        }
                    }

                    val s = currentSettings
                    val existingMeta = cachedMeta
                    val meta: RawBurstMetadata = if (existingMeta != null && cachedMetaW == srcW && cachedMetaH == srcH) {
                        existingMeta
                    } else {
                        extractMetadata(chars, null, srcW, srcH, s).also {
                            cachedMeta = it
                            cachedMetaW = srcW
                            cachedMetaH = srcH
                            cachedCamTo709 = null
                        }
                    }
                    val wb = if (s.autoWhiteBalanceEnabled) {
                        ColorScience.safeWbGainsFromNeutral(lastNeutral)
                    } else {
                        ColorScience.kelvinTintToWbGains(s.whiteBalanceKelvin, s.whiteBalanceTint)
                    }
                    val wbKey = "${((wb[0] * 100f).toInt())}:${((wb[1] * 100f).toInt())}:${((wb[2] * 100f).toInt())}"
                    val existingMat = cachedCamTo709
                    val camTo709: FloatArray = if (existingMat != null && cachedWbKey == wbKey) {
                        existingMat
                    } else {
                        ColorScience.buildUniversalCameraToRec709Matrix(
                            colorMatrix1 = meta.colorMatrix1,
                            colorMatrix2 = meta.colorMatrix2,
                            forwardMatrix1 = meta.forwardMatrix1,
                            forwardMatrix2 = meta.forwardMatrix2,
                            illuminant1 = meta.calibrationIlluminant1,
                            illuminant2 = meta.calibrationIlluminant2,
                            wbGains = wb,
                        ).also {
                            cachedCamTo709 = it
                            cachedWbKey = wbKey
                        }
                    }

                    if (currentSettings.histogramEnabled) {
                        _liveHistogram.value = computeLiveRawHistogram(
                            rg8 = packed,
                            width = outW,
                            height = outH,
                            cfa = meta.cfaPattern,
                            bl = meta.blackLevel,
                            wl = meta.whiteLevel,
                        )
                    }

                    val imgTs = img.timestamp
                    var frameIso = lastIso
                    var frameExpNs = lastExposureNs
                    synchronized(frameMetaLock) {
                        for (i in frameMetaTs.indices) {
                            if (frameMetaTs[i] == imgTs && frameMetaIso[i] > 0 && frameMetaExp[i] > 0L) {
                                frameIso = frameMetaIso[i]
                                frameExpNs = frameMetaExp[i]
                                break
                            }
                        }
                    }
                    val isoRange = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) }.getOrNull()
                    val expRange = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) }.getOrNull()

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
                            frameIso = frameIso,
                            frameExposureNs = frameExpNs,
                            isoMin = isoRange?.lower ?: 50,
                            isoMax = (isoRange?.upper ?: 3200).coerceAtMost(3200),
                            expMinNs = expRange?.lower ?: 100_000L,
                            expMaxNs = expRange?.upper ?: 1_000_000_000L,
                            colorMeta = com.example.gl.LiveRawColorMeta(
                                colorMatrix1 = meta.colorMatrix1,
                                colorMatrix2 = meta.colorMatrix2,
                                forwardMatrix1 = meta.forwardMatrix1,
                                forwardMatrix2 = meta.forwardMatrix2,
                                illuminant1 = meta.calibrationIlluminant1,
                                illuminant2 = meta.calibrationIlluminant2,
                            ),
                        ),
                    )
                } catch (t: Throwable) {
                    Log.w(tag, "Live RAW preview frame skipped: ${t.message}")
                } finally {
                    runCatching { img.close() }
                }
            }, handler)
        }
    }

    private val liveRawRing = arrayOfNulls<ByteArray>(3)
    private var liveRawRingIdx = 0

    private fun acquireLiveRawBuffer(size: Int): ByteArray {
        val slot = liveRawRingIdx
        liveRawRingIdx = (liveRawRingIdx + 1) % liveRawRing.size
        val existing = liveRawRing[slot]
        if (existing != null && existing.size == size) return existing
        return ByteArray(size).also { liveRawRing[slot] = it }
    }

    fun setZoomRatio(ratio: Float) {
        val clamped = ratio.coerceIn(1.0f, activeMaxZoom)
        currentZoomRatio = clamped
        _telemetry.value = _telemetry.value.copy(liveZoomRatio = clamped)
        applySettingsToPreview()
    }

    private fun applyZoomToBuilder(builder: CaptureRequest.Builder, zoom: Float) {
        val clamped = zoom.coerceIn(1.0f, activeMaxZoom)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            runCatching { builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped) }
        } else {
            val activeArray = runCatching {
                currentCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            }.getOrNull() ?: return
            val cropW = (activeArray.width() / clamped).toInt().coerceAtLeast(1)
            val cropH = (activeArray.height() / clamped).toInt().coerceAtLeast(1)
            val left = (activeArray.width() - cropW) / 2
            val top = (activeArray.height() - cropH) / 2
            runCatching {
                builder.set(
                    CaptureRequest.SCALER_CROP_REGION,
                    android.graphics.Rect(left, top, left + cropW, top + cropH),
                )
            }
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

        val handler = ensureThread()
            ?: return Result.failure(IllegalStateException("Camera background thread unavailable."))
        isCapturing = true
        val reqBuilder = runCatching {
            device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                applyExposureAndWb(this, settings, chars)
                runCatching {
                    set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                }
                runCatching { set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF) }
                runCatching { set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF) }
                applyZoomToBuilder(this, currentZoomRatio)
            }
        }.getOrElse { err ->
            isCapturing = false
            return Result.failure(err)
        }
        injectCustomVendorTag(reqBuilder, settings)

        val frameDeferred = CompletableDeferred<CapturedRawFrame>()
        val resultDeferred = CompletableDeferred<TotalCaptureResult>()

        _telemetry.value = _telemetry.value.copy(
            status = CameraStatus.CAPTURING_BURST,
            burstCapturedCount = 0,
            burstTargetCount = 1,
        )

        // Drain stale queued live-preview frames before arming single-shot capture listener
        runCatching {
            while (true) {
                val stale = reader.acquireLatestImage() ?: break
                stale.close()
            }
        }

        val listenerOk = runCatching {
            reader.setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val planes = img.planes
                    if (planes.isEmpty()) return@setOnImageAvailableListener
                    val plane = planes[0]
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
                } catch (t: Throwable) {
                    Log.w(tag, "RAW photo read failed: ${t.message}")
                    if (!frameDeferred.isCompleted) {
                        frameDeferred.completeExceptionally(t)
                    }
                } finally {
                    runCatching { img.close() }
                }
            }, handler)
        }.isSuccess
        if (!listenerOk) {
            isCapturing = false
            return Result.failure(IllegalStateException("RAW reader closed before capture."))
        }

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
                handler,
            )
            val frame = withTimeoutOrNull(8_000L) { frameDeferred.await() }
                ?: error("Timed out waiting for RAW photo frame.")
            val result = withTimeoutOrNull(3_000L) { resultDeferred.await() }
            isCapturing = false
            runCatching { reader.setOnImageAvailableListener(null, handler) }
            _telemetry.value = _telemetry.value.copy(status = CameraStatus.PREVIEWING)
            applySettingsToPreview()

            val meta = extractMetadata(chars, result, frame.width, frame.height, settings)
            val adjusted = frame.copy(
                exposureTimeNs = runCatching { result?.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME) }.getOrNull() ?: lastExposureNs,
                iso = runCatching { result?.get(TotalCaptureResult.SENSOR_SENSITIVITY) }.getOrNull() ?: lastIso,
            )
            adjusted to meta
        }.onFailure {
            isCapturing = false
            runCatching { reader.setOnImageAvailableListener(null, handler) }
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
        val evMultBias = 2.0.pow(settings.evBias.toDouble())
        val baseExp = ((if (settings.autoExposureEnabled) lastExposureNs else settings.manualShutterNs) * evMultBias)
            .toLong()
            .coerceIn(100_000L, 1_000_000_000L)
        val baseIso = (if (settings.autoExposureEnabled) lastIso else settings.manualIso.coerceIn(50, 3200))
            .coerceIn(50, 12800)
        val handler = ensureThread()
            ?: return Result.failure(IllegalStateException("Camera background thread unavailable."))
        val isoRange = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) }.getOrNull()
        val expRange = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) }.getOrNull()

        isCapturing = true
        val requests = ArrayList<CaptureRequest>(n)
        val frameEvs = ArrayList<Pair<Long, Int>>(n)
        val evOffsets = FloatArray(n)

        val buildOk = runCatching {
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
                    runCatching { set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF) }
                    if (settings.autoWhiteBalanceEnabled) {
                        runCatching { set(CaptureRequest.CONTROL_AWB_LOCK, true) }
                    } else {
                        val wb = ColorScience.kelvinTintToWbGains(settings.whiteBalanceKelvin, settings.whiteBalanceTint)
                        runCatching { set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF) }
                        runCatching { set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX) }
                        runCatching { set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(wb[0], 1.0f, 1.0f, wb[2])) }
                    }
                    runCatching { set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExp) }
                    runCatching { set(CaptureRequest.SENSOR_SENSITIVITY, targetIso) }
                    runCatching { set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON) }
                    runCatching { set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF) }
                    runCatching { set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF) }
                    applyZoomToBuilder(this, currentZoomRatio)
                }
                injectCustomVendorTag(b, settings)
                requests += b.build()
            }
        }
        if (buildOk.isFailure) {
            isCapturing = false
            return Result.failure(buildOk.exceptionOrNull() ?: IllegalStateException("Failed to build burst requests."))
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

        // Drain stale queued live-preview frames before arming burst listener
        runCatching {
            while (true) {
                val stale = reader.acquireLatestImage() ?: break
                stale.close()
            }
        }

        val listenerOk = runCatching {
            reader.setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val planes = img.planes
                    if (planes.isEmpty()) return@setOnImageAvailableListener
                    val plane = planes[0]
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
                } catch (t: Throwable) {
                    Log.w(tag, "RAW burst frame read failed: ${t.message}")
                    if (t is OutOfMemoryError) {
                        deferred.complete(Unit)
                    }
                } finally {
                    runCatching { img.close() }
                }
            }, handler)
        }.isSuccess
        if (!listenerOk) {
            isCapturing = false
            return Result.failure(IllegalStateException("RAW reader closed before burst."))
        }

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
                handler,
            )
            // Scale timeout cleanly for larger bursts (up to 30 frames)
            val timeoutMs = (10_000L + n * 650L).coerceAtMost(35_000L)
            withTimeoutOrNull(timeoutMs) { deferred.await() }
            isCapturing = false
            runCatching { reader.setOnImageAvailableListener(null, handler) }
            _telemetry.value = _telemetry.value.copy(status = CameraStatus.PREVIEWING)
            applySettingsToPreview()

            check(capturedFrames.isNotEmpty()) { "Timed out waiting for RAW burst frames." }
            val refResult = results.getOrNull(results.size / 2) ?: results.firstOrNull()
            val refFrame = capturedFrames.getOrNull(capturedFrames.size / 2) ?: capturedFrames.first()
            val meta = extractMetadata(chars, refResult, refFrame.width, refFrame.height, settings)
            capturedFrames.toList() to meta
        }.onFailure {
            isCapturing = false
            runCatching { reader.setOnImageAvailableListener(null, handler) }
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
        val reportedBl = runCatching {
            chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p ->
                val arr = IntArray(4)
                p.copyTo(arr, 0)
                FloatArray(4) { arr[it].toFloat() }
            }
        }.getOrNull() ?: floatArrayOf(64f, 64f, 64f, 64f)

        val wl = (if (settings.whiteLevelMode == OverrideMode.MANUAL) {
            settings.whiteLevel.toFloat()
        } else {
            (runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) }.getOrNull() ?: 4095).toFloat()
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

        val cfa = when (runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) }.getOrNull()) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> 1
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> 2
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> 3
            else -> 0
        }

        val cm1 = runCatching {
            chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.let { t ->
                FloatArray(9) { i -> t.getElement(i % 3, i / 3).toFloat() }.takeIf { m ->
                    m.all { it.isFinite() }
                }
            }
        }.getOrNull() ?: floatArrayOf(
            0.6722f, -0.0635f, -0.0963f,
            -0.4287f, 1.2460f, 0.2028f,
            -0.0908f, 0.2162f, 0.5668f,
        )
        val cm2 = runCatching {
            chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)?.let { t ->
                FloatArray(9) { i -> t.getElement(i % 3, i / 3).toFloat() }.takeIf { m ->
                    m.all { it.isFinite() }
                }
            }
        }.getOrNull()
        val fm1 = runCatching {
            chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)?.let { t ->
                FloatArray(9) { i -> t.getElement(i % 3, i / 3).toFloat() }.takeIf { m ->
                    m.all { it.isFinite() }
                }
            }
        }.getOrNull()
        val fm2 = runCatching {
            chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)?.let { t ->
                FloatArray(9) { i -> t.getElement(i % 3, i / 3).toFloat() }.takeIf { m ->
                    m.all { it.isFinite() }
                }
            }
        }.getOrNull()
        val illum1 = runCatching { chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) }.getOrNull() ?: 21
        val illum2 = runCatching { chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() }.getOrNull() ?: 17

        val neutral = if (!settings.autoWhiteBalanceEnabled) {
            val wb = ColorScience.kelvinTintToWbGains(settings.whiteBalanceKelvin, settings.whiteBalanceTint)
            floatArrayOf(1f / wb[0].coerceAtLeast(0.1f), 1f, 1f / wb[2].coerceAtLeast(0.1f))
        } else {
            val rawPts = runCatching { result?.get(TotalCaptureResult.SENSOR_NEUTRAL_COLOR_POINT) }.getOrNull()
            if (rawPts != null && rawPts.size >= 3) {
                val r = runCatching { rawPts[0].toFloat() }.getOrDefault(0f)
                val g = runCatching { rawPts[1].toFloat() }.getOrDefault(0f)
                val b = runCatching { rawPts[2].toFloat() }.getOrDefault(0f)
                if (r.isFinite() && g.isFinite() && b.isFinite() && r > 0.05f && g > 0.05f && b > 0.05f) {
                    floatArrayOf(r, g, b)
                } else {
                    lastNeutral.copyOf(3)
                }
            } else {
                lastNeutral.copyOf(3)
            }
        }

        val lscData = runCatching {
            result?.get(TotalCaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { map ->
                val rows = map.rowCount
                val cols = map.columnCount
                if (rows >= 2 && cols >= 2) {
                    val gains = FloatArray(rows * cols * 4)
                    map.copyGainFactors(gains, 0)
                    LensShadingData(rows = rows, cols = cols, gains = gains)
                } else null
            }
        }.getOrNull()

        val noiseModel = runCatching {
            result?.get(TotalCaptureResult.SENSOR_NOISE_PROFILE)?.let { pairs ->
                if (pairs.isNotEmpty()) {
                    var sSum = 0.0
                    var oSum = 0.0
                    var count = 0
                    for (p in pairs) {
                        val s = p.first
                        val o = p.second
                        if (s.isFinite() && o.isFinite() && s >= 0.0 && o >= 0.0) {
                            sSum += s
                            oSum += o
                            count++
                        }
                    }
                    if (count > 0 && (sSum > 0.0 || oSum > 0.0)) {
                        com.example.raw.SensorNoiseModel(
                            shotScale = (sSum / count).toFloat().coerceIn(1e-7f, 0.08f),
                            readOffset = (oSum / count).toFloat().coerceIn(1e-8f, 0.05f),
                            isCalibratedFromCamera = true,
                        )
                    } else null
                } else null
            }
        }.getOrNull() ?: com.example.raw.SensorNoiseModel.forIsoFallback(lastIso)

        val postRawBoost = runCatching {
            result?.get(TotalCaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)
        }.getOrNull()?.takeIf { it >= 100 }?.coerceIn(100, 400) ?: lastPostRawBoost.coerceIn(100, 400)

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
            calibrationIlluminant1 = illum1,
            calibrationIlluminant2 = illum2,
            forwardMatrix1 = fm1,
            forwardMatrix2 = fm2,
            cameraModel = android.os.Build.MODEL ?: "Android RAW",
            exposureTimeNs = lastExposureNs,
            iso = lastIso,
            isSyntheticTestFrame = false,
            lensShading = lscData,
            noiseModel = noiseModel,
            postRawSensitivityBoost = postRawBoost,
        )
    }

    private fun computeLiveRawHistogram(
        rg8: ByteArray,
        width: Int,
        height: Int,
        cfa: Int,
        bl: FloatArray,
        wl: Float,
    ): LiveHistogramData {
        val bins = 32
        val luma = FloatArray(bins)
        val rH = FloatArray(bins)
        val gH = FloatArray(bins)
        val bH = FloatArray(bins)
        var clipped = 0
        var total = 0
        val step = 6
        for (y in 0 until height step step) {
            for (x in 0 until width step step) {
                val o = (y * width + x) * 2
                if (o + 1 >= rg8.size) continue
                val dn = (rg8[o].toInt() and 0xFF) or ((rg8[o + 1].toInt() and 0xFF) shl 8)
                val phase = ((y and 1) shl 1) or (x and 1)
                val ch = when (cfa) {
                    1 -> phase xor 1
                    2 -> phase xor 2
                    3 -> phase xor 3
                    else -> phase
                }
                val norm = ((dn - bl[ch]) / (wl - bl[ch]).coerceAtLeast(1f)).coerceIn(0f, 1f)
                val disp = Math.pow(norm.toDouble(), 0.45).toFloat().coerceIn(0f, 1f)
                val bin = (disp * (bins - 1)).toInt().coerceIn(0, bins - 1)
                luma[bin] += 1f
                when (ch) {
                    0 -> rH[bin] += 1f
                    3 -> bH[bin] += 1f
                    else -> gH[bin] += 1f
                }
                if (norm >= 0.985f) clipped++
                total++
            }
        }
        val maxL = luma.maxOrNull()?.coerceAtLeast(1f) ?: 1f
        val maxC = maxOf(rH.maxOrNull() ?: 1f, gH.maxOrNull() ?: 1f, bH.maxOrNull() ?: 1f).coerceAtLeast(1f)
        for (i in 0 until bins) {
            luma[i] /= maxL
            rH[i] /= maxC
            gH[i] /= maxC
            bH[i] /= maxC
        }
        return LiveHistogramData(
            luma = luma,
            r = rH,
            g = gH,
            b = bH,
            highlightClipPercent = if (total > 0) (clipped * 100f / total) else 0f,
        )
    }

    private fun rawBlClamped(bl: FloatArray, wl: Float): FloatArray {
        val maxBl = (wl - 1f).coerceAtLeast(0f)
        return FloatArray(4) { i ->
            val v = bl.getOrElse(i) { 64f }
            if (v.isFinite()) v.coerceIn(0f, maxBl) else 64f.coerceIn(0f, maxBl)
        }
    }

    private fun closeCameraLocked() {
        openGeneration++
        isCapturing = false
        activeSurfaceTexture = null
        val oldSession = captureSession
        val oldDevice = cameraDevice
        val oldReader = rawReader
        val oldSurface = previewSurface
        captureSession = null
        cameraDevice = null
        rawReader = null
        previewSurface = null
        runCatching { oldSession?.close() }
        runCatching { oldDevice?.close() }
        runCatching { oldReader?.close() }
        runCatching { oldSurface?.release() }
    }

    fun closeCamera() {
        synchronized(stateLock) {
            closeCameraLocked()
            val cur = _telemetry.value
            if (cur.status == CameraStatus.OPENING || cur.status == CameraStatus.PREVIEWING) {
                _telemetry.value = cur.copy(status = CameraStatus.IDLE)
            }
        }
    }

    fun release() {
        closeCamera()
        synchronized(stateLock) {
            runCatching { bgThread?.quitSafely() }
            bgThread = null
            bgHandler = null
        }
    }
}
