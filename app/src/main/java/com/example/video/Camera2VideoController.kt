package com.example.video

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import com.example.color.ColorScience
import com.example.data.SensorSettings
import com.example.data.VideoBitrate
import com.example.data.VideoColorProfile
import com.example.data.VideoFps
import com.example.data.VideoResolution
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor
import kotlin.math.roundToInt

enum class VideoState {
    IDLE,
    OPENING,
    PREVIEWING,
    RECORDING,
    ERROR,
}

data class VideoTelemetry(
    val state: VideoState = VideoState.IDLE,
    val lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK,
    val activeProfileBadge: String = "HEVC",
    val isHlg10Supported: Boolean = false,
    val isTenBitActive: Boolean = false,
    val isLogCurveActive: Boolean = false,
    val recordingElapsedMs: Long = 0L,
    val actualWidth: Int = 3840,
    val actualHeight: Int = 2160,
    val actualFps: Int = 30,
    val actualBitrateMbps: Int = 80,
    val lastError: String? = null,
)

/**
 * Pure Camera2 + MediaCodec Surface Video Controller (zero GPU shaders, zero CameraX).
 *
 * Designed specifically for FULL-level Camera2 sensors (e.g. MediaTek Dimensity 7200 / Vivo T3):
 *  - Standard Mode: unlocks 10-bit P010 `DynamicRangeProfiles.HLG10` -> `HEVCProfileMain10`
 *    BT.2020 HLG (graceful fallback to 8-bit `HEVCProfileMain` if unsupported).
 *  - Log Mode: strips ISP post-processing (`CONTROL_EFFECT_MODE_OFF`, `EDGE_MODE_OFF`/`MINIMAL`,
 *    `NOISE_REDUCTION_MODE_OFF`/`MINIMAL`, `CONTROL_VIDEO_STABILIZATION_MODE_OFF`) and applies
 *    a smooth 64-point logarithmic `TONEMAP_CURVE` (`blackFloor=0.06, strength=9.0`) on the
 *    `STANDARD` ISP range so MediaTek HALs never double-curve HLG on top of Log.
 *  - Keeps hardware OIS (`LENS_OPTICAL_STABILIZATION_MODE_ON`) active and live ISO/Shutter/WB
 *    controls reactive during both preview and active recording.
 */
class Camera2VideoController(private val context: Context) {

    private val tag = "Camera2VideoController"
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private val muxerPipeline = VideoPipelineMuxer(context.applicationContext)
    private val stateLock = Any()

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var activeSurfaceTexture: SurfaceTexture? = null
    private var currentCharacteristics: CameraCharacteristics? = null
    private var currentSettings: SensorSettings = SensorSettings()
    private var lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK
    private var sensorOrientationDeg: Int = 90
    private var hasAudioPermission: Boolean = false
    private var openGeneration: Long = 0L

    private var activeZoomRatio: Float = 1.0f
    private var activeMeteringRect: MeteringRectangle? = null
    private var actualVideoSize: Size = Size(3840, 2160)
    private var actualFpsRange: Range<Int> = Range(30, 30)
    private var usingHlg10Profile: Boolean = false
    private var usingLogCurve: Boolean = false
    private var usingLogC3WideGamut: Boolean = false
    private var logC3Renderer: LogC3EncoderRenderer? = null
    private var activeRecordSurface: Surface? = null

    private val _telemetry = MutableStateFlow(VideoTelemetry())
    val telemetry: StateFlow<VideoTelemetry> = _telemetry.asStateFlow()

    private val timerTickRunnable = object : Runnable {
        override fun run() {
            if (muxerPipeline.isRecording) {
                _telemetry.value = _telemetry.value.copy(recordingElapsedMs = muxerPipeline.elapsedMs)
                bgHandler?.postDelayed(this, 250L)
            }
        }
    }

    private fun ensureThread(): Handler? = synchronized(stateLock) {
        if (bgThread == null || bgThread?.isAlive != true) {
            runCatching {
                bgThread = HandlerThread("RawStackVideoCam").also { it.start() }
                bgHandler = Handler(bgThread!!.looper)
            }.onFailure { err ->
                Log.e(tag, "Failed starting video Camera2 thread", err)
            }
        }
        bgHandler
    }

    private fun bgExecutor(): Executor = Executor { cmd ->
        ensureThread()?.post(cmd) ?: cmd.run()
    }

    @SuppressLint("MissingPermission")
    fun openVideoCamera(
        surfaceTexture: SurfaceTexture,
        settings: SensorSettings,
        audioPermissionGranted: Boolean,
    ) {
        val cm = cameraManager ?: run {
            _telemetry.value = _telemetry.value.copy(
                state = VideoState.ERROR,
                lastError = "Camera service unavailable.",
            )
            return
        }

        hasAudioPermission = audioPermissionGranted
        currentSettings = settings

        val gen = synchronized(stateLock) {
            openGeneration += 1L
            activeSurfaceTexture = surfaceTexture
            openGeneration
        }

        _telemetry.value = _telemetry.value.copy(
            state = VideoState.OPENING,
            lensFacing = lensFacing,
            lastError = null,
        )

        ensureThread()?.post {
            closeSessionAndDeviceLocked(stopRecording = true)

            val cameraId = selectCameraId(cm, lensFacing) ?: run {
                _telemetry.value = _telemetry.value.copy(
                    state = VideoState.ERROR,
                    lastError = "No suitable Camera2 video sensor found.",
                )
                return@post
            }

            val chars = runCatching { cm.getCameraCharacteristics(cameraId) }.getOrNull() ?: run {
                _telemetry.value = _telemetry.value.copy(
                    state = VideoState.ERROR,
                    lastError = "Unable to query camera characteristics.",
                )
                return@post
            }
            currentCharacteristics = chars
            sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

            val hlgSupported = isHlg10Supported(chars)
            _telemetry.value = _telemetry.value.copy(isHlg10Supported = hlgSupported)

            runCatching {
                cm.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            if (gen != openGeneration) {
                                runCatching { camera.close() }
                                return
                            }
                            synchronized(stateLock) {
                                cameraDevice = camera
                            }
                            configurePreviewSession(gen, camera, startRecordingAfter = false)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            runCatching { camera.close() }
                            if (gen == openGeneration) {
                                synchronized(stateLock) {
                                    cameraDevice = null
                                    captureSession = null
                                }
                                muxerPipeline.release()
                                _telemetry.value = _telemetry.value.copy(state = VideoState.IDLE)
                            }
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            runCatching { camera.close() }
                            if (gen == openGeneration) {
                                synchronized(stateLock) {
                                    cameraDevice = null
                                    captureSession = null
                                }
                                muxerPipeline.release()
                                _telemetry.value = _telemetry.value.copy(
                                    state = VideoState.ERROR,
                                    lastError = "Video camera error ($error).",
                                )
                            }
                        }
                    },
                    bgHandler,
                )
            }.onFailure { err ->
                _telemetry.value = _telemetry.value.copy(
                    state = VideoState.ERROR,
                    lastError = "Failed opening video camera: ${err.message}",
                )
            }
        }
    }

    /**
     * Re-applies Resolution / FPS / Bitrate / Log settings when idle (rebuilds session only if needed).
     */
    fun updateSettings(settings: SensorSettings, audioPermissionGranted: Boolean) {
        val prev = currentSettings
        currentSettings = settings
        hasAudioPermission = audioPermissionGranted

        ensureThread()?.post {
            val device = cameraDevice ?: return@post
            val gen = openGeneration
            if (muxerPipeline.isRecording) {
                // During recording only live exposure / WB / zoom updates are pushed (no session teardown)
                pushRepeatingRequest(includeRecordSurface = true)
                return@post
            }

            val needsRebuild = prev.videoResolution != settings.videoResolution ||
                prev.videoFps != settings.videoFps ||
                prev.videoLogMode != settings.videoLogMode ||
                prev.videoColorProfile != settings.videoColorProfile ||
                prev.videoBitrate != settings.videoBitrate

            if (needsRebuild) {
                configurePreviewSession(gen, device, startRecordingAfter = false)
            } else {
                pushRepeatingRequest(includeRecordSurface = false)
            }
        }
    }

    /**
     * Live manual ISO / shutter update during both preview and active recording.
     */
    fun previewManualExposure(autoEnabled: Boolean, iso: Int, shutterNs: Long) {
        currentSettings = currentSettings.copy(
            autoExposureEnabled = autoEnabled,
            manualIso = iso.coerceIn(50, 3200),
            manualShutterNs = shutterNs.coerceIn(100_000L, 4_000_000_000L),
        )
        ensureThread()?.post {
            pushRepeatingRequest(includeRecordSurface = muxerPipeline.isRecording)
        }
    }

    /**
     * Live manual white balance update during both preview and active recording.
     */
    fun previewManualWhiteBalance(autoEnabled: Boolean, kelvin: Int, tint: Float) {
        currentSettings = currentSettings.copy(
            autoWhiteBalanceEnabled = autoEnabled,
            whiteBalanceKelvin = kelvin.coerceIn(2500, 9000),
            whiteBalanceTint = tint.coerceIn(-50f, 50f),
        )
        ensureThread()?.post {
            pushRepeatingRequest(includeRecordSurface = muxerPipeline.isRecording)
        }
    }

    fun setZoomRatio(zoom: Float) {
        val chars = currentCharacteristics
        val maxZ = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 4f
        } else {
            chars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f
        }
        activeZoomRatio = zoom.coerceIn(1.0f, maxZ)
        ensureThread()?.post {
            pushRepeatingRequest(includeRecordSurface = muxerPipeline.isRecording)
        }
    }

    fun triggerFocusAt(nx: Float, ny: Float) {
        val chars = currentCharacteristics ?: return
        val activeArr = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val cx = (nx.coerceIn(0f, 1f) * activeArr.width()).toInt()
        val cy = (ny.coerceIn(0f, 1f) * activeArr.height()).toInt()
        val half = (minOf(activeArr.width(), activeArr.height()) * 0.08f).toInt().coerceAtLeast(32)
        val rect = Rect(
            (cx - half).coerceIn(0, activeArr.width() - 1),
            (cy - half).coerceIn(0, activeArr.height() - 1),
            (cx + half).coerceIn(1, activeArr.width()),
            (cy + half).coerceIn(1, activeArr.height()),
        )
        activeMeteringRect = MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)
        ensureThread()?.post {
            pushRepeatingRequest(includeRecordSurface = muxerPipeline.isRecording)
        }
    }

    fun switchLens(surfaceTexture: SurfaceTexture, settings: SensorSettings, audioPermissionGranted: Boolean) {
        if (muxerPipeline.isRecording) return
        lensFacing = if (lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        activeZoomRatio = 1.0f
        openVideoCamera(surfaceTexture, settings, audioPermissionGranted)
    }

    fun startRecording(audioPermissionGranted: Boolean, onError: (String) -> Unit = {}) {
        hasAudioPermission = audioPermissionGranted
        ensureThread()?.post {
            val device = cameraDevice ?: run {
                onError("Video camera not ready yet.")
                return@post
            }
            if (muxerPipeline.isRecording) return@post
            configurePreviewSession(openGeneration, device, startRecordingAfter = true, onStartError = onError)
        }
    }

    fun stopRecording(onSaved: (VideoSaveResult) -> Unit) {
        ensureThread()?.post {
            bgHandler?.removeCallbacks(timerTickRunnable)
            if (!muxerPipeline.isRecording) return@post
            // Release GL bridge BEFORE finalizing MediaCodec so EGL detaches cleanly
            releaseLogC3Bridge()
            val result = muxerPipeline.stopAndFinalize()
            onSaved(result)
            val device = cameraDevice
            if (device != null) {
                configurePreviewSession(openGeneration, device, startRecordingAfter = false)
            } else {
                _telemetry.value = _telemetry.value.copy(state = VideoState.IDLE, recordingElapsedMs = 0L)
            }
        }
    }

    fun closeCamera() {
        synchronized(stateLock) {
            openGeneration += 1L
        }
        val handler = bgHandler
        if (handler != null && handler.looper.thread.isAlive) {
            handler.post {
                closeSessionAndDeviceLocked(stopRecording = true)
            }
        } else {
            closeSessionAndDeviceLocked(stopRecording = true)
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

    private fun releaseLogC3Bridge() {
        activeRecordSurface = null
        val r = logC3Renderer
        logC3Renderer = null
        runCatching { r?.release() }
    }

    private fun closeSessionAndDeviceLocked(stopRecording: Boolean) {
        bgHandler?.removeCallbacks(timerTickRunnable)
        releaseLogC3Bridge()
        if (stopRecording && muxerPipeline.isRecording) {
            runCatching { muxerPipeline.stopAndFinalize() }
        } else {
            runCatching { muxerPipeline.release() }
        }
        synchronized(stateLock) {
            runCatching { captureSession?.stopRepeating() }
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { cameraDevice?.close() }
            cameraDevice = null
            runCatching { previewSurface?.release() }
            previewSurface = null
        }
        _telemetry.value = _telemetry.value.copy(
            state = VideoState.IDLE,
            recordingElapsedMs = 0L,
        )
    }

    private fun configurePreviewSession(
        gen: Long,
        device: CameraDevice,
        startRecordingAfter: Boolean,
        onStartError: (String) -> Unit = {},
    ) {
        if (gen != openGeneration) return
        val chars = currentCharacteristics ?: return
        val st = activeSurfaceTexture ?: return

        val released = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            runCatching { st.isReleased }.getOrDefault(false)
        if (released) return

        // Close any previous session before swapping surfaces
        synchronized(stateLock) {
            runCatching { captureSession?.stopRepeating() }
            runCatching { captureSession?.close() }
            captureSession = null
        }

        val targetRes = currentSettings.videoResolution
        actualVideoSize = chooseVideoSize(chars, targetRes)
        val availFps = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { it.lower to it.upper }
            .orEmpty()
        val chosenFpsPair = LogTonemapBuilder.chooseBestFpsRange(availFps, currentSettings.videoFps.fps)
        actualFpsRange = Range(chosenFpsPair.first, chosenFpsPair.second)

        val previewSize = choosePreviewSize(chars, actualVideoSize)
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        synchronized(stateLock) {
            if (previewSurface == null || previewSurface?.isValid != true) {
                previewSurface = Surface(st)
            }
        }
        val prevSurf = previewSurface ?: return

        // Profile routing:
        // - HLG10: direct 10-bit P010 HLG10 -> HEVC Main10 BT.2020 HLG (zero shaders)
        // - REC709: standard Camera2 range + normal ISP -> 8-bit HEVC Main BT.709 SDR
        // - FLAT_LOG: STANDARD ISP range + 64-pt Log TONEMAP_CURVE (no HLG double-curve)
        // - LOGC3_AWG3: 10-bit P010 HLG10 + ISP bypass -> single-pass 10-bit EGL shader (AWG3 + ARRI LogC3)
        val hlgCapable = isHlg10Supported(chars)
        val profile = currentSettings.videoColorProfile
        val wantRec709 = profile == VideoColorProfile.REC709
        val wantFlatLog = profile == VideoColorProfile.FLAT_LOG
        val wantLogC3 = profile == VideoColorProfile.LOGC3_AWG3
        val wantHlg10 = hlgCapable && (profile == VideoColorProfile.HLG10 || profile == VideoColorProfile.LOGC3_AWG3)
        usingLogCurve = wantFlatLog
        usingLogC3WideGamut = wantLogC3

        releaseLogC3Bridge()
        var recordSurface: Surface? = null
        if (startRecordingAfter) {
            val orientationHint = computeVideoOrientationHint()
            val sel = runCatching {
                muxerPipeline.prepare(
                    width = actualVideoSize.width,
                    height = actualVideoSize.height,
                    fps = currentSettings.videoFps.fps,
                    requestedBitrateBps = currentSettings.videoBitrate.bps,
                    preferTenBit = !wantRec709,
                    useHlg10Transfer = wantHlg10,
                    orientationHintDeg = orientationHint,
                    recordAudio = hasAudioPermission,
                    tagSuffix = when {
                        wantLogC3 -> "LOGC3_AWG3"
                        wantFlatLog -> "LOG"
                        wantRec709 -> "REC709"
                        wantHlg10 -> "HLG10"
                        else -> "STD"
                    },
                    wideGamutLogTag = wantLogC3,
                )
            }.onFailure { err ->
                Log.e(tag, "Failed preparing video encoder: ${err.message}", err)
                onStartError("Encoder init failed: ${err.message}")
            }.getOrNull()

            if (sel == null) {
                configurePreviewSession(gen, device, startRecordingAfter = false)
                return
            }
            val encoderSurf = muxerPipeline.inputSurface
            usingHlg10Profile = wantHlg10 && sel.isHlg10

            if (wantLogC3 && encoderSurf != null) {
                val bridge = LogC3EncoderRenderer(
                    width = actualVideoSize.width,
                    height = actualVideoSize.height,
                    inputIsHlg10 = usingHlg10Profile,
                    encoderSurface = encoderSurf,
                )
                if (bridge.initialize() && bridge.inputCameraSurface != null) {
                    logC3Renderer = bridge
                    recordSurface = bridge.inputCameraSurface
                } else {
                    Log.w(tag, "LogC3 GL bridge init failed; falling back to direct encoder surface.")
                    bridge.release()
                    muxerPipeline.release()
                    onStartError("LogC3 shader initialization failed.")
                    configurePreviewSession(gen, device, startRecordingAfter = false)
                    return
                }
            } else {
                recordSurface = encoderSurf
            }
            activeRecordSurface = recordSurface
            updateTelemetryBadge(sel, recording = false)
        } else {
            val probeSel = VideoPipelineMuxer.selectHevcEncoder(
                width = actualVideoSize.width,
                height = actualVideoSize.height,
                fps = currentSettings.videoFps.fps,
                requestedBitrateBps = currentSettings.videoBitrate.bps,
                preferTenBit = !wantRec709,
                useHlg10Transfer = wantHlg10,
            )
            usingHlg10Profile = wantHlg10 && probeSel.isHlg10
            updateTelemetryBadge(probeSel, recording = false)
        }

        val outputs = mutableListOf<OutputConfiguration>()
        val prevCfg = OutputConfiguration(prevSurf)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && usingHlg10Profile) {
            prevCfg.dynamicRangeProfile = DynamicRangeProfiles.HLG10
        }
        outputs += prevCfg

        if (recordSurface != null) {
            val recCfg = OutputConfiguration(recordSurface)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && usingHlg10Profile) {
                recCfg.dynamicRangeProfile = DynamicRangeProfiles.HLG10
            }
            outputs += recCfg
        }

        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (gen != openGeneration) {
                    runCatching { session.close() }
                    return
                }
                synchronized(stateLock) {
                    captureSession = session
                }
                if (startRecordingAfter && recordSurface != null) {
                    muxerPipeline.start()
                    _telemetry.value = _telemetry.value.copy(
                        state = VideoState.RECORDING,
                        recordingElapsedMs = 0L,
                    )
                    bgHandler?.postDelayed(timerTickRunnable, 250L)
                } else {
                    _telemetry.value = _telemetry.value.copy(state = VideoState.PREVIEWING)
                }
                pushRepeatingRequest(includeRecordSurface = (startRecordingAfter && recordSurface != null))
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                runCatching { session.close() }
                if (gen != openGeneration) return
                if (usingHlg10Profile) {
                    // Clean retry on STANDARD 8-bit SDR if HAL rejected HLG10 surface pairing
                    Log.w(tag, "HLG10 session rejected; retrying STANDARD profile.")
                    usingHlg10Profile = false
                    releaseLogC3Bridge()
                    if (startRecordingAfter) muxerPipeline.release()
                    configureSdrFallbackSession(gen, device, prevSurf, startRecordingAfter, onStartError)
                } else {
                    releaseLogC3Bridge()
                    if (startRecordingAfter) {
                        muxerPipeline.release()
                        onStartError("Camera2 could not configure video session.")
                    }
                    _telemetry.value = _telemetry.value.copy(
                        state = VideoState.ERROR,
                        lastError = "Video session configuration failed.",
                    )
                }
            }
        }

        runCatching {
            val sessionCfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                bgExecutor(),
                callback,
            )
            device.createCaptureSession(sessionCfg)
        }.onFailure { err ->
            Log.e(tag, "createCaptureSession failed: ${err.message}", err)
            releaseLogC3Bridge()
            if (startRecordingAfter) {
                muxerPipeline.release()
                onStartError("Could not start video session: ${err.message}")
            }
            _telemetry.value = _telemetry.value.copy(
                state = VideoState.ERROR,
                lastError = "Session error: ${err.message}",
            )
        }
    }

    private fun configureSdrFallbackSession(
        gen: Long,
        device: CameraDevice,
        prevSurf: Surface,
        startRecordingAfter: Boolean,
        onStartError: (String) -> Unit,
    ) {
        if (gen != openGeneration) return
        val outputs = mutableListOf(OutputConfiguration(prevSurf))
        var recordSurface: Surface? = null

        if (startRecordingAfter) {
            val sel = runCatching {
                muxerPipeline.prepare(
                    width = actualVideoSize.width,
                    height = actualVideoSize.height,
                    fps = currentSettings.videoFps.fps,
                    requestedBitrateBps = currentSettings.videoBitrate.bps,
                    preferTenBit = usingLogC3WideGamut,
                    useHlg10Transfer = false,
                    orientationHintDeg = computeVideoOrientationHint(),
                    recordAudio = hasAudioPermission,
                    tagSuffix = when {
                        usingLogC3WideGamut -> "LOGC3_AWG3_SDR"
                        usingLogCurve -> "LOG_SDR"
                        else -> "SDR"
                    },
                    wideGamutLogTag = usingLogC3WideGamut,
                )
            }.getOrNull()
            if (sel == null) {
                onStartError("Fallback SDR encoder init failed.")
                return
            }
            val encSurf = muxerPipeline.inputSurface
            if (usingLogC3WideGamut && encSurf != null) {
                val bridge = LogC3EncoderRenderer(
                    width = actualVideoSize.width,
                    height = actualVideoSize.height,
                    inputIsHlg10 = false,
                    encoderSurface = encSurf,
                )
                if (bridge.initialize() && bridge.inputCameraSurface != null) {
                    logC3Renderer = bridge
                    recordSurface = bridge.inputCameraSurface
                } else {
                    bridge.release()
                    muxerPipeline.release()
                    onStartError("Fallback LogC3 shader failed.")
                    return
                }
            } else {
                recordSurface = encSurf
            }
            activeRecordSurface = recordSurface
            outputs += OutputConfiguration(recordSurface!!)
            updateTelemetryBadge(sel, recording = false)
        }

        val sessionCfg = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            bgExecutor(),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (gen != openGeneration) return
                    synchronized(stateLock) { captureSession = session }
                    if (startRecordingAfter && recordSurface != null) {
                        muxerPipeline.start()
                        _telemetry.value = _telemetry.value.copy(state = VideoState.RECORDING, recordingElapsedMs = 0L)
                        bgHandler?.postDelayed(timerTickRunnable, 250L)
                    } else {
                        _telemetry.value = _telemetry.value.copy(state = VideoState.PREVIEWING)
                    }
                    pushRepeatingRequest(includeRecordSurface = (startRecordingAfter && recordSurface != null))
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (startRecordingAfter) {
                        muxerPipeline.release()
                        onStartError("Camera2 SDR video session failed.")
                    }
                    _telemetry.value = _telemetry.value.copy(state = VideoState.ERROR, lastError = "Video session failed.")
                }
            },
        )
        runCatching { device.createCaptureSession(sessionCfg) }
    }

    private fun pushRepeatingRequest(includeRecordSurface: Boolean) {
        val (device, session, prevSurf) = synchronized(stateLock) {
            Triple(cameraDevice, captureSession, previewSurface)
        }
        val chars = currentCharacteristics ?: return
        if (device == null || session == null || prevSurf == null || !prevSurf.isValid) return

        val builder = runCatching { device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD) }.getOrNull() ?: return
        builder.addTarget(prevSurf)
        if (includeRecordSurface) {
            (activeRecordSurface ?: muxerPipeline.inputSurface)?.takeIf { it.isValid }?.let { builder.addTarget(it) }
        }

        // Lock target FPS range ([24, 24] or [30, 30] when supported)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, actualFpsRange)

        // Keep hardware OIS active and stop EIS from fighting OIS / cropping Log footage
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        if (oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        if (eisModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) == true) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        }

        // ISP Bypass:
        //  - FLAT_LOG applies both ISP bypass AND custom 64-pt Log TONEMAP_CURVE.
        //  - LOGC3_AWG3 applies ISP bypass ONLY (no TONEMAP_CURVE so HLG10 stays clean for the LogC3 shader).
        when (currentSettings.videoColorProfile) {
            VideoColorProfile.FLAT_LOG -> applyIspBypassAndLogCurve(builder, chars, includeCustomCurve = true)
            VideoColorProfile.LOGC3_AWG3 -> applyIspBypassAndLogCurve(builder, chars, includeCustomCurve = false)
            VideoColorProfile.HLG10, VideoColorProfile.REC709 -> Unit
        }

        // Zoom ratio (API 30+ preferred)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val zRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (zRange != null) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, activeZoomRatio.coerceIn(zRange.lower, zRange.upper))
            }
        }

        // Focus mode + tap metering
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        activeMeteringRect?.let { mr ->
            if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(mr))
            }
            if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(mr))
            }
        }

        // Exposure: Auto vs Manual (clamped to <= 1 / fps so video never drops frames!)
        if (currentSettings.autoExposureEnabled) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val clampedIso = if (isoRange != null) {
                currentSettings.manualIso.coerceIn(isoRange.lower, isoRange.upper)
            } else {
                currentSettings.manualIso
            }
            val clampedExp = LogTonemapBuilder.clampManualShutterForFps(
                shutterNs = currentSettings.manualShutterNs,
                targetFps = currentSettings.videoFps.fps,
                minExposureNs = expRange?.lower ?: 100_000L,
                maxExposureNs = expRange?.upper ?: 4_000_000_000L,
            )
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampedExp)
        }

        // White Balance: Auto vs Manual Kelvin/Tint
        if (currentSettings.autoWhiteBalanceEnabled) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        } else {
            val wb = ColorScience.kelvinTintToWbGains(
                currentSettings.whiteBalanceKelvin,
                currentSettings.whiteBalanceTint,
            )
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(wb[0], 1.0f, 1.0f, wb[2]))
        }

        runCatching {
            session.setRepeatingRequest(builder.build(), null, bgHandler)
        }.onFailure { err ->
            Log.w(tag, "setRepeatingRequest ignored: ${err.message}")
        }
    }

    private fun applyIspBypassAndLogCurve(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        includeCustomCurve: Boolean = true,
    ) {
        builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)

        // Strip sharpening (OFF -> MINIMAL -> FAST fallback)
        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        if (edgeModes != null) {
            val edgeChoice = when {
                edgeModes.contains(CaptureRequest.EDGE_MODE_OFF) -> CaptureRequest.EDGE_MODE_OFF
                edgeModes.contains(CaptureRequest.EDGE_MODE_FAST) -> CaptureRequest.EDGE_MODE_FAST
                else -> null
            }
            if (edgeChoice != null) builder.set(CaptureRequest.EDGE_MODE, edgeChoice)
        }

        // Strip spatial noise reduction (OFF -> MINIMAL -> FAST fallback)
        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        if (nrModes != null) {
            val nrChoice = when {
                nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
                nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) -> CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                nrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
                else -> null
            }
            if (nrChoice != null) builder.set(CaptureRequest.NOISE_REDUCTION_MODE, nrChoice)
        }

        if (!includeCustomCurve) return

        // Apply custom 64-point logarithmic tone curve (safely capped to TONEMAP_MAX_CURVE_POINTS)
        val tonemapModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        val maxPts = chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 64
        if (tonemapModes?.contains(CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE) == true && maxPts >= 2) {
            val curve = LogTonemapBuilder.buildInterleavedCurve(
                maxCurvePoints = maxPts,
                blackFloor = LogTonemapBuilder.DEFAULT_BLACK_FLOOR,
                strength = LogTonemapBuilder.DEFAULT_STRENGTH,
            )
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            builder.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(curve, curve, curve))
        }
    }

    private fun updateTelemetryBadge(sel: VideoEncoderSelection, recording: Boolean) {
        val badge = when {
            usingLogC3WideGamut && sel.isTenBit -> "LOGC3 · AWG3 10-BIT"
            usingLogC3WideGamut -> "LOGC3 · AWG3 8-BIT"
            usingLogCurve && sel.isTenBit -> "LOG · 10-BIT"
            usingLogCurve -> "LOG · 8-BIT"
            currentSettings.videoColorProfile == VideoColorProfile.REC709 -> "REC.709 · 8-BIT"
            sel.isHlg10 -> "10-BIT HLG10"
            sel.isTenBit -> "10-BIT HEVC"
            else -> "8-BIT HEVC"
        }
        _telemetry.value = _telemetry.value.copy(
            activeProfileBadge = badge,
            isTenBitActive = sel.isTenBit,
            isLogCurveActive = usingLogCurve || usingLogC3WideGamut,
            actualWidth = sel.width,
            actualHeight = sel.height,
            actualFps = sel.fps,
            actualBitrateMbps = (sel.clampedBitrateBps / 1_000_000.0).roundToInt(),
            state = if (recording) VideoState.RECORDING else _telemetry.value.state,
        )
    }

    private fun computeVideoOrientationHint(): Int {
        // Default portrait UI hold -> orient output MP4 upright using sensor orientation
        return if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientationDeg + 180) % 360
        } else {
            sensorOrientationDeg
        }
    }

    private fun isHlg10Supported(chars: CameraCharacteristics): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val profiles = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES) ?: return false
        return profiles.supportedProfiles.contains(DynamicRangeProfiles.HLG10)
    }

    private fun selectCameraId(cm: CameraManager, facing: Int): String? {
        return runCatching {
            val ids = cm.cameraIdList
            ids.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == facing
            } ?: ids.firstOrNull()
        }.getOrNull()
    }

    private fun chooseVideoSize(chars: CameraCharacteristics, target: VideoResolution): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return Size(target.width, target.height)
        val rawSizes = map.getOutputSizes(MediaRecorder::class.java)
            ?.map { it.width to it.height }
            .orEmpty()
        if (rawSizes.isEmpty()) return Size(target.width, target.height)
        val encoderOk = VideoPipelineMuxer.buildEncoderSizeSupportPredicate(preferTenBit = true)
        val (w, h) = LogTonemapBuilder.pickBestVideoSize(
            available = rawSizes,
            targetWidth = target.width,
            targetHeight = target.height,
            isSupportedByEncoder = encoderOk,
        )
        return Size(w, h)
    }

    private fun choosePreviewSize(chars: CameraCharacteristics, videoSize: Size): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return Size(1920, 1080)
        val sizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(1280, 720)
        val targetAspect = videoSize.width.toFloat() / videoSize.height.coerceAtLeast(1).toFloat()
        val capped = sizes.filter { it.width <= 2304 && it.height <= 1920 }.ifEmpty { sizes }
        return capped.minByOrNull {
            val aspectDiff = kotlin.math.abs((it.width.toFloat() / it.height.coerceAtLeast(1).toFloat()) - targetAspect)
            // Heavily prioritize exact aspect-ratio match so Open Gate / Scope / 1:1 previews stay crisp & unstretched
            aspectDiff * 2000f + kotlin.math.abs(it.width - 1920) * 0.01f
        } ?: Size(1280, 720)
    }
}
