package com.example.gl

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import com.example.color.ColorScience
import com.example.color.CubeLut3D
import com.example.color.CubeLutParser
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Packed real Camera2 Bayer RAW frame delivered directly to the GPU shader for
 * real-time RAW -> Rec.709 preview when the user toggles the top-bar GPU icon.
 */
data class LiveRawColorMeta(
    val colorMatrix1: FloatArray,
    val colorMatrix2: FloatArray?,
    val forwardMatrix1: FloatArray?,
    val forwardMatrix2: FloatArray?,
    val illuminant1: Int,
    val illuminant2: Int,
)

data class LiveRawFramePacket(
    val rg8Bytes: ByteArray, // 2 bytes per pixel: R = DN & 0xFF, G = (DN >> 8) & 0xFF
    val width: Int,
    val height: Int,
    val cfaPattern: Int,
    val blackLevel: FloatArray,
    val whiteLevel: Float,
    val wbGains: FloatArray,
    val camToRec709: FloatArray, // 3x3 row-major
    val sensorOrientationDeg: Int,
    val mirrorHorizontal: Boolean,
    val frameIso: Int = 0,
    val frameExposureNs: Long = 0L,
    val isoMin: Int = 50,
    val isoMax: Int = 3200,
    val expMinNs: Long = 100_000L,
    val expMaxNs: Long = 1_000_000_000L,
    val colorMeta: LiveRawColorMeta? = null,
)

data class LiveRawPreviewParams(
    val toneMapperId: Int = 0, // 0=AgX, 2=ACES, 4=Rec.709 pure
    val lutStrength: Float = 1.0f,
    val chromaDenoiseStrength: Float = 0.0f,
    val luminanceDenoiseStrength: Float = 0.0f,
    val aspectW: Float = 4f,
    val aspectH: Float = 3f,
    val exposureGain: Float = 1.0f,
    val zebraEnabled: Boolean = false,
    val focusPeakingEnabled: Boolean = false,
    val bypassLook: Boolean = false,
    val splitRatio: Float = 0f, // 0f = full graded, 0.01..0.99 = split compare divider
    val lookContrast: Float = 0f,
    val lookSaturation: Float = 0f,
    val spektraLookId: Int = 0,
    val spektraLookStrength: Float = 0.85f,
    val spektraBypassLut: Boolean = false,
    val spektraGrainIntensity: Float = 0f,
    val spektraGrainSaturation: Float = 0.25f,
    val spektraGrainSize: Float = 1.0f,
    val spektraHalationIntensity: Float = 0f,
    val spektraHalationScale: Float = 1.2f,
    val spektraGlimmerglass: Float = 0f,
    val spektraMist: Float = 0f,
)

/**
 * Real-Time OpenGL ES 3.2 RAW Bayer -> Rec.709 Shader Renderer.
 * Unpacks exact 10/12/14/16-bit single-channel RAW values from a GL_RG8 texture
 * (100% lossless across Adreno/Mali/PowerVR), runs CFA demosaic, BlackLevel/WhiteLevel
 * linearization, highlight-safe White Balance + Tint (no pink cast), ColorMatrix -> Rec.709,
 * optional YCbCr Chroma/Luma NR, Rec.709/AgX/ACES tonemap, and 33³ .cube 3D LUT grading.
 */
class LiveRawGlRenderer(
    private val onRequestRender: () -> Unit,
) : GLSurfaceView.Renderer {

    private val tag = "LiveRawGlRenderer"

    @Volatile
    var params: LiveRawPreviewParams = LiveRawPreviewParams()

    @Volatile
    private var pendingRaw: LiveRawFramePacket? = null
    private val rawDirty = AtomicBoolean(false)

    @Volatile
    private var pendingLut: CubeLut3D? = null
    private val lutDirty = AtomicBoolean(false)

    private var program = 0
    private var vao = 0
    private var rawTexId = 0
    private var lutTexId = 0

    private var hasRaw = false
    private var rawW = 1
    private var rawH = 1
    private var cfaPattern = 0
    private var blackLevel = floatArrayOf(64f, 64f, 64f, 64f)
    private var whiteLevel = 4095f
    private var wbGains = floatArrayOf(1.6f, 1.0f, 1.5f)
    private var camTo709ColMajor = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    private var packetWbGains = floatArrayOf(1.6f, 1.0f, 1.5f)
    private var packetCamTo709ColMajor = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    private var packetFrameIso = 0
    private var packetFrameExposureNs = 0L
    private var packetIsoMin = 50
    private var packetIsoMax = 3200
    private var packetExpMinNs = 100_000L
    private var packetExpMaxNs = 1_000_000_000L
    private var packetColorMeta: LiveRawColorMeta? = null

    // Instant UI-driven overrides rendered immediately against the current GPU RAW texture
    @Volatile private var liveAutoExposure = true
    @Volatile private var liveManualIso = 100
    @Volatile private var liveManualShutterNs = 10_000_000L
    @Volatile private var liveAutoWb = true
    @Volatile private var liveWbKelvin = 5500
    @Volatile private var liveWbTint = 0f
    private val wbOverrideDirty = AtomicBoolean(false)

    private var rotationDeg = 90
    private var mirrorX = false

    private var hasLut = false
    private var lutSize = 2
    private var lutMin = floatArrayOf(0f, 0f, 0f)
    private var lutMax = floatArrayOf(1f, 1f, 1f)
    private var viewW = 1
    private var viewH = 1

    // Uniforms
    private var uRawTex = -1
    private var uLutTex = -1
    private var uHasRaw = -1
    private var uRawSize = -1
    private var uCfa = -1
    private var uBlackLevel = -1
    private var uWhiteLevel = -1
    private var uWbGains = -1
    private var uCamTo709 = -1
    private var uToneMapper = -1
    private var uHasLut = -1
    private var uLutStrength = -1
    private var uLutSize = -1
    private var uLutMin = -1
    private var uLutMax = -1
    private var uChromaNr = -1
    private var uLumaNr = -1
    private var uExposureGain = -1
    private var uRotation = -1
    private var uMirrorX = -1
    private var uCropScale = -1
    private var uZebra = -1
    private var uFocusPeaking = -1
    private var uBypassLook = -1
    private var uSplitRatio = -1
    private var uContrast = -1
    private var uSaturation = -1
    private var uSpektraLookId = -1
    private var uSpektraLookStrength = -1
    private var uSpektraBypassLut = -1
    private var uGrainIntensity = -1
    private var uGrainSat = -1
    private var uGrainSize = -1
    private var uHalationIntensity = -1
    private var uHalationScale = -1
    private var uGlimmerglass = -1
    private var uMist = -1

    fun submitRawFrame(packet: LiveRawFramePacket) {
        pendingRaw = packet
        rawDirty.set(true)
        onRequestRender()
    }

    /**
     * Immediately reflects manual ISO / Shutter speed changes on the current GPU RAW frame
     * using exact EV ratio compensation until Camera2 delivers the matching hardware frame.
     */
    fun setLiveExposure(autoExposure: Boolean, manualIso: Int, manualShutterNs: Long) {
        val clampedIso = manualIso.coerceIn(50, 3200)
        val clampedShutter = manualShutterNs.coerceIn(100_000L, 4_000_000_000L)
        if (liveAutoExposure == autoExposure &&
            liveManualIso == clampedIso &&
            liveManualShutterNs == clampedShutter
        ) return
        liveAutoExposure = autoExposure
        liveManualIso = clampedIso
        liveManualShutterNs = clampedShutter
        onRequestRender()
    }

    /**
     * Immediately applies manual WB Kelvin & Tint gains (+ color matrix) directly in the GPU shader
     * without waiting for a new Camera2 capture request or RAW frame round-trip.
     */
    fun setLiveWhiteBalance(autoWb: Boolean, kelvin: Int, tint: Float) {
        val clampedK = kelvin.coerceIn(2500, 9000)
        val clampedT = tint.coerceIn(-50f, 50f)
        if (liveAutoWb == autoWb &&
            liveWbKelvin == clampedK &&
            kotlin.math.abs(liveWbTint - clampedT) < 0.01f
        ) return
        liveAutoWb = autoWb
        liveWbKelvin = clampedK
        liveWbTint = clampedT
        wbOverrideDirty.set(true)
        onRequestRender()
    }

    fun setCubeLut(lut: CubeLut3D?) {
        pendingLut = lut
        lutDirty.set(true)
        onRequestRender()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.02f, 0.02f, 0.025f, 1f)
        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) {
            Log.e(tag, "Failed to compile RAW->Rec.709 shader program.")
            return
        }

        val quad = floatArrayOf(
            -1f, -1f, 0f, 1f,
             1f, -1f, 1f, 1f,
            -1f,  1f, 0f, 0f,
             1f,  1f, 1f, 0f,
        )
        val vb: FloatBuffer = ByteBuffer.allocateDirect(quad.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(quad)
        vb.position(0)

        val vaoIds = IntArray(1)
        val vboIds = IntArray(1)
        GLES30.glGenVertexArrays(1, vaoIds, 0)
        GLES30.glGenBuffers(1, vboIds, 0)
        vao = vaoIds[0]
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboIds[0])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, vb, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)

        val texIds = IntArray(2)
        GLES30.glGenTextures(2, texIds, 0)
        rawTexId = texIds[0]
        lutTexId = texIds[1]

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        uploadLut(pendingLut)
        cacheUniforms()
        if (pendingRaw != null) rawDirty.set(true)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width.coerceAtLeast(1)
        viewH = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewW, viewH)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (program == 0) return

        if (rawDirty.compareAndSet(true, false)) {
            pendingRaw?.let { uploadRawPacket(it) }
        }
        if (wbOverrideDirty.compareAndSet(true, false)) {
            applyWbStateOnGlThread()
        }
        if (lutDirty.compareAndSet(true, false)) {
            uploadLut(pendingLut)
        }

        val p = params
        // Compute UV crop window to keep true display aspect ratio with sensor crop
        val orientedW = if (rotationDeg == 90 || rotationDeg == 270) rawH.toFloat() else rawW.toFloat()
        val orientedH = if (rotationDeg == 90 || rotationDeg == 270) rawW.toFloat() else rawH.toFloat()
        val rawAspect = orientedW / orientedH.coerceAtLeast(1f)
        val viewAspect = viewW.toFloat() / viewH.toFloat()
        val cropX = if (rawAspect > viewAspect) viewAspect / rawAspect else 1f
        val cropY = if (rawAspect > viewAspect) 1f else rawAspect / viewAspect

        GLES30.glUseProgram(program)
        GLES30.glBindVertexArray(vao)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
        GLES30.glUniform1i(uRawTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glUniform1i(uLutTex, 1)

        GLES30.glUniform1i(uHasRaw, if (hasRaw) 1 else 0)
        GLES30.glUniform2f(uRawSize, rawW.toFloat(), rawH.toFloat())
        GLES30.glUniform1i(uCfa, cfaPattern)
        GLES30.glUniform4fv(uBlackLevel, 1, blackLevel, 0)
        GLES30.glUniform1f(uWhiteLevel, whiteLevel)
        GLES30.glUniform3fv(uWbGains, 1, wbGains, 0)
        GLES30.glUniformMatrix3fv(uCamTo709, 1, false, camTo709ColMajor, 0)
        GLES30.glUniform1i(uToneMapper, p.toneMapperId)
        GLES30.glUniform1i(uHasLut, if (hasLut) 1 else 0)
        GLES30.glUniform1f(uLutStrength, p.lutStrength)
        GLES30.glUniform1f(uLutSize, lutSize.toFloat())
        GLES30.glUniform3fv(uLutMin, 1, lutMin, 0)
        GLES30.glUniform3fv(uLutMax, 1, lutMax, 0)
        GLES30.glUniform1f(uChromaNr, p.chromaDenoiseStrength)
        GLES30.glUniform1f(uLumaNr, p.luminanceDenoiseStrength)
        var effectiveExposureGain = p.exposureGain
        if (!liveAutoExposure && packetFrameIso > 0 && packetFrameExposureNs > 0L) {
            val targetIso = liveManualIso.coerceIn(packetIsoMin, packetIsoMax.coerceAtMost(3200))
            val targetExp = liveManualShutterNs.coerceIn(packetExpMinNs, packetExpMaxNs)
            val curEv = packetFrameIso.toDouble() * packetFrameExposureNs.toDouble()
            val tgtEv = targetIso.toDouble() * targetExp.toDouble()
            if (curEv > 0.0) {
                val ratio = (tgtEv / curEv).toFloat()
                // Snap cleanly to 1.0 once the real sensor frame matches target within ~6%
                val comp = if (kotlin.math.abs(ratio - 1.0f) < 0.06f) 1.0f else ratio.coerceIn(0.0625f, 16.0f)
                effectiveExposureGain *= comp
            }
        }
        GLES30.glUniform1f(uExposureGain, effectiveExposureGain)
        GLES30.glUniform1i(uRotation, rotationDeg)
        GLES30.glUniform1i(uMirrorX, if (mirrorX) 1 else 0)
        GLES30.glUniform2f(uCropScale, cropX, cropY)
        GLES30.glUniform1i(uZebra, if (p.zebraEnabled) 1 else 0)
        GLES30.glUniform1i(uFocusPeaking, if (p.focusPeakingEnabled) 1 else 0)
        GLES30.glUniform1i(uBypassLook, if (p.bypassLook) 1 else 0)
        GLES30.glUniform1f(uSplitRatio, p.splitRatio)
        GLES30.glUniform1f(uContrast, p.lookContrast.coerceIn(-1f, 1f))
        GLES30.glUniform1f(uSaturation, p.lookSaturation.coerceIn(-1f, 1f))
        GLES30.glUniform1i(uSpektraLookId, p.spektraLookId)
        GLES30.glUniform1f(uSpektraLookStrength, p.spektraLookStrength.coerceIn(0f, 1f))
        GLES30.glUniform1i(uSpektraBypassLut, if (p.spektraBypassLut) 1 else 0)
        GLES30.glUniform1f(uGrainIntensity, p.spektraGrainIntensity.coerceIn(0f, 1f))
        GLES30.glUniform1f(uGrainSat, p.spektraGrainSaturation.coerceIn(0f, 1f))
        GLES30.glUniform1f(uGrainSize, p.spektraGrainSize.coerceIn(0.5f, 2.5f))
        GLES30.glUniform1f(uHalationIntensity, p.spektraHalationIntensity.coerceIn(0f, 1f))
        GLES30.glUniform1f(uHalationScale, p.spektraHalationScale.coerceIn(0.5f, 2.5f))
        GLES30.glUniform1f(uGlimmerglass, p.spektraGlimmerglass.coerceIn(0f, 1f))
        GLES30.glUniform1f(uMist, p.spektraMist.coerceIn(0f, 1f))

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    private var rawUploadBuffer: ByteBuffer? = null

    private fun uploadRawPacket(pkt: LiveRawFramePacket) {
        val needed = pkt.rg8Bytes.size
        if (needed < 8) return
        rawW = pkt.width.coerceAtLeast(2)
        rawH = pkt.height.coerceAtLeast(2)
        cfaPattern = pkt.cfaPattern
        blackLevel = pkt.blackLevel.copyOf(4)
        whiteLevel = pkt.whiteLevel.coerceAtLeast(255f)
        packetWbGains = pkt.wbGains.copyOf(3)
        packetFrameIso = pkt.frameIso
        packetFrameExposureNs = pkt.frameExposureNs
        packetIsoMin = pkt.isoMin.coerceAtLeast(1)
        packetIsoMax = pkt.isoMax.coerceAtLeast(packetIsoMin)
        packetExpMinNs = pkt.expMinNs.coerceAtLeast(1L)
        packetExpMaxNs = pkt.expMaxNs.coerceAtLeast(packetExpMinNs)
        pkt.colorMeta?.let { packetColorMeta = it }
        rotationDeg = pkt.sensorOrientationDeg
        mirrorX = pkt.mirrorHorizontal

        // Row-major -> GLSL column-major
        val m = if (pkt.camToRec709.size >= 9) pkt.camToRec709 else ColorScience.identity3x3()
        packetCamTo709ColMajor = floatArrayOf(
            m[0], m[3], m[6],
            m[1], m[4], m[7],
            m[2], m[5], m[8],
        )
        applyWbStateOnGlThread()

        var buf = rawUploadBuffer
        if (buf == null || buf.capacity() < needed) {
            buf = ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder())
            rawUploadBuffer = buf
        }
        buf.clear()
        buf.put(pkt.rg8Bytes, 0, needed)
        buf.flip()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG8,
            rawW, rawH, 0, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, buf,
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        hasRaw = true
    }

    private fun applyWbStateOnGlThread() {
        if (liveAutoWb) {
            wbGains = packetWbGains
            camTo709ColMajor = packetCamTo709ColMajor
            return
        }
        val wb = ColorScience.kelvinTintToWbGains(liveWbKelvin, liveWbTint)
        wbGains = wb
        val meta = packetColorMeta
        if (meta != null) {
            val m = ColorScience.buildUniversalCameraToRec709Matrix(
                colorMatrix1 = meta.colorMatrix1,
                colorMatrix2 = meta.colorMatrix2,
                forwardMatrix1 = meta.forwardMatrix1,
                forwardMatrix2 = meta.forwardMatrix2,
                illuminant1 = meta.illuminant1,
                illuminant2 = meta.illuminant2,
                wbGains = wb,
            )
            camTo709ColMajor = floatArrayOf(
                m[0], m[3], m[6],
                m[1], m[4], m[7],
                m[2], m[5], m[8],
            )
        } else {
            camTo709ColMajor = packetCamTo709ColMajor
        }
    }

    private fun uploadLut(lut: CubeLut3D?) {
        val active = lut ?: CubeLutParser.identityLut()
        hasLut = lut != null
        lutSize = active.size
        lutMin = active.domainMin.copyOf(3)
        lutMax = active.domainMax.copyOf(3)
        val buf = active.toDirectRgba8Buffer()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8,
            active.size, active.size, active.size, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf,
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
    }

    private fun cacheUniforms() {
        uRawTex = GLES30.glGetUniformLocation(program, "uRawTex")
        uLutTex = GLES30.glGetUniformLocation(program, "uCubeLutTex")
        uHasRaw = GLES30.glGetUniformLocation(program, "uHasRaw")
        uRawSize = GLES30.glGetUniformLocation(program, "uRawSize")
        uCfa = GLES30.glGetUniformLocation(program, "uCfa")
        uBlackLevel = GLES30.glGetUniformLocation(program, "uBlackLevel")
        uWhiteLevel = GLES30.glGetUniformLocation(program, "uWhiteLevel")
        uWbGains = GLES30.glGetUniformLocation(program, "uWbGains")
        uCamTo709 = GLES30.glGetUniformLocation(program, "uCamTo709")
        uToneMapper = GLES30.glGetUniformLocation(program, "uToneMapper")
        uHasLut = GLES30.glGetUniformLocation(program, "uHasLut")
        uLutStrength = GLES30.glGetUniformLocation(program, "uLutStrength")
        uLutSize = GLES30.glGetUniformLocation(program, "uLutSize")
        uLutMin = GLES30.glGetUniformLocation(program, "uLutMin")
        uLutMax = GLES30.glGetUniformLocation(program, "uLutMax")
        uChromaNr = GLES30.glGetUniformLocation(program, "uChromaNr")
        uLumaNr = GLES30.glGetUniformLocation(program, "uLumaNr")
        uExposureGain = GLES30.glGetUniformLocation(program, "uExposureGain")
        uRotation = GLES30.glGetUniformLocation(program, "uRotation")
        uMirrorX = GLES30.glGetUniformLocation(program, "uMirrorX")
        uCropScale = GLES30.glGetUniformLocation(program, "uCropScale")
        uZebra = GLES30.glGetUniformLocation(program, "uZebra")
        uFocusPeaking = GLES30.glGetUniformLocation(program, "uFocusPeaking")
        uBypassLook = GLES30.glGetUniformLocation(program, "uBypassLook")
        uSplitRatio = GLES30.glGetUniformLocation(program, "uSplitRatio")
        uContrast = GLES30.glGetUniformLocation(program, "uContrast")
        uSaturation = GLES30.glGetUniformLocation(program, "uSaturation")
        uSpektraLookId = GLES30.glGetUniformLocation(program, "uSpektraLookId")
        uSpektraLookStrength = GLES30.glGetUniformLocation(program, "uSpektraLookStrength")
        uSpektraBypassLut = GLES30.glGetUniformLocation(program, "uSpektraBypassLut")
        uGrainIntensity = GLES30.glGetUniformLocation(program, "uGrainIntensity")
        uGrainSat = GLES30.glGetUniformLocation(program, "uGrainSat")
        uGrainSize = GLES30.glGetUniformLocation(program, "uGrainSize")
        uHalationIntensity = GLES30.glGetUniformLocation(program, "uHalationIntensity")
        uHalationScale = GLES30.glGetUniformLocation(program, "uHalationScale")
        uGlimmerglass = GLES30.glGetUniformLocation(program, "uGlimmerglass")
        uMist = GLES30.glGetUniformLocation(program, "uMist")
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val vShader = compileShader(GLES30.GL_VERTEX_SHADER, vs)
        val fShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fs)
        if (vShader == 0 || fShader == 0) return 0
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vShader)
        GLES30.glAttachShader(p, fShader)
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.e(tag, "Link error: ${GLES30.glGetProgramInfoLog(p)}")
            GLES30.glDeleteProgram(p)
            return 0
        }
        return p
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.e(tag, "Compile error: ${GLES30.glGetShaderInfoLog(s)}")
            GLES30.glDeleteShader(s)
            return 0
        }
        return s
    }

    companion object {
        private const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTex;
uniform vec2 uCropScale;
uniform int uRotation;
uniform int uMirrorX;
out vec2 vRawUv;
out vec2 vScreenUv;
void main() {
    vec2 centered = (aTex - 0.5) * uCropScale + 0.5;
    if (uMirrorX == 1) centered.x = 1.0 - centered.x;
    vec2 rot;
    if (uRotation == 90) {
        rot = vec2(centered.y, 1.0 - centered.x);
    } else if (uRotation == 180) {
        rot = vec2(1.0 - centered.x, 1.0 - centered.y);
    } else if (uRotation == 270) {
        rot = vec2(1.0 - centered.y, centered.x);
    } else {
        rot = centered;
    }
    vRawUv = clamp(rot, 0.0, 1.0);
    vScreenUv = aTex;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        private const val FRAGMENT_SHADER = """#version 300 es
precision highp float;
precision highp sampler3D;

in vec2 vRawUv;
in vec2 vScreenUv;
out vec4 fragColor;

uniform sampler2D uRawTex;
uniform sampler3D uCubeLutTex;

uniform int uHasRaw;
uniform vec2 uRawSize;
uniform int uCfa; // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
uniform vec4 uBlackLevel;
uniform float uWhiteLevel;
uniform vec3 uWbGains;
uniform mat3 uCamTo709;
uniform int uToneMapper; // 0=AgX, 2=ACES, 4=Rec.709 pure, 5=Cinema, 6=Natural (HNCS), 7=Vibrant (Fujifilm)
uniform int uHasLut;
uniform float uLutStrength;
uniform float uLutSize;
uniform vec3 uLutMin;
uniform vec3 uLutMax;
uniform float uChromaNr;
uniform float uLumaNr;
uniform float uExposureGain;
uniform int uZebra;
uniform int uFocusPeaking;
uniform int uBypassLook;
uniform float uSplitRatio;
uniform float uContrast;
uniform float uSaturation;
uniform int uSpektraLookId;
uniform float uSpektraLookStrength;
uniform int uSpektraBypassLut;
uniform float uGrainIntensity;
uniform float uGrainSat;
uniform float uGrainSize;
uniform float uHalationIntensity;
uniform float uHalationScale;
uniform float uGlimmerglass;
uniform float uMist;

int cfaIdx(ivec2 p) {
    int phase = ((p.y & 1) << 1) | (p.x & 1);
    if (uCfa == 1) return phase ^ 1;
    if (uCfa == 2) return phase ^ 2;
    if (uCfa == 3) return phase ^ 3;
    return phase;
}

float fetchLin(ivec2 p) {
    ivec2 maxP = ivec2(uRawSize) - ivec2(1);
    ivec2 cp = clamp(p, ivec2(0), maxP);
    vec2 rg = texelFetch(uRawTex, cp, 0).rg;
    float dn = floor(rg.r * 255.0 + 0.5) + floor(rg.g * 255.0 + 0.5) * 256.0;
    int ch = cfaIdx(cp);
    float bl = (ch == 0) ? uBlackLevel.x : (ch == 1) ? uBlackLevel.y : (ch == 2) ? uBlackLevel.z : uBlackLevel.w;
    return clamp((dn - bl) / max(1.0, uWhiteLevel - bl), 0.0, 1.0);
}

// Edge-directed Malvar-He-Cutler / Hamilton-Adams style Bayer demosaic for crisp GPU preview
vec3 demosaicLinear(ivec2 p) {
    float c = fetchLin(p);
    float l1 = fetchLin(p + ivec2(-1, 0));
    float r1 = fetchLin(p + ivec2( 1, 0));
    float u1 = fetchLin(p + ivec2( 0, -1));
    float d1 = fetchLin(p + ivec2( 0,  1));
    float hAvg = 0.5 * (l1 + r1);
    float vAvg = 0.5 * (u1 + d1);
    float dAvg = 0.25 * (
        fetchLin(p + ivec2(-1, -1)) + fetchLin(p + ivec2(1, -1)) +
        fetchLin(p + ivec2(-1,  1)) + fetchLin(p + ivec2(1,  1))
    );

    int ch = cfaIdx(p);
    if (ch == 1) return vec3(hAvg, c, vAvg);
    if (ch == 2) return vec3(vAvg, c, hAvg);

    // At R/B site: smooth inverse-variance Hamilton-Adams directional green interpolation
    float l2 = fetchLin(p + ivec2(-2, 0));
    float r2 = fetchLin(p + ivec2( 2, 0));
    float u2 = fetchLin(p + ivec2( 0, -2));
    float d2 = fetchLin(p + ivec2( 0,  2));
    float gradH = abs(l1 - r1) + abs(2.0 * c - l2 - r2);
    float gradV = abs(u1 - d1) + abs(2.0 * c - u2 - d2);
    float gH = hAvg + 0.25 * (2.0 * c - l2 - r2);
    float gV = vAvg + 0.25 * (2.0 * c - u2 - d2);
    float wH = 1.0 / (gradH * gradH + 1e-5);
    float wV = 1.0 / (gradV * gradV + 1e-5);
    float gEdge = clamp((gH * wH + gV * wV) / (wH + wV), 0.0, 1.0);

    if (ch == 0) return vec3(c, gEdge, dAvg);
    return vec3(dAvg, gEdge, c);
}

vec3 highlightSafeWbRec709(vec3 rawRgb) {
    float rawMax = max(rawRgb.r, max(rawRgb.g, rawRgb.b));
    vec3 wb = rawRgb * uWbGains;
    if (rawMax >= 0.88) {
        float rawMin = min(rawRgb.r, min(rawRgb.g, rawRgb.b));
        float rawMid = rawRgb.r + rawRgb.g + rawRgb.b - rawMax - rawMin;
        float tMax = clamp((rawMax - 0.88) / 0.12, 0.0, 1.0);
        float sMax = tMax * tMax * (3.0 - 2.0 * tMax);
        float tMid = clamp((rawMid - 0.80) / 0.20, 0.0, 1.0);
        float sMid = tMid * tMid * (3.0 - 2.0 * tMid);
        float blend = sMax * (0.20 + 0.80 * sMid);
        float lumaW = dot(wb, vec3(0.2126, 0.7152, 0.0722));
        float target = max(wb.g, max(min(wb.r, wb.b), lumaW));
        wb = mix(wb, vec3(target), blend);
    }
    vec3 lin = uCamTo709 * wb;
    float yVal = max(0.0, dot(lin, vec3(0.2126, 0.7152, 0.0722)));
    float minC = min(lin.r, min(lin.g, lin.b));
    if (minC < 0.0) {
        if (yVal <= 1e-5) return vec3(0.0);
        float sc = clamp(yVal / (yVal - minC), 0.0, 1.0);
        lin = mix(vec3(yVal), lin, sc);
    }
    return max(lin, vec3(0.0));
}

vec3 linearToRec709(vec3 c) {
    // Display-matched sRGB transfer curve so live preview matches Studio, Thumbnails & JPEG export 1:1
    vec3 cl = clamp(c, 0.0, 1.0);
    vec3 lo = cl * 12.92;
    vec3 hi = 1.055 * pow(max(cl, vec3(1e-4)), vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), cl));
}

vec3 acesFilmic(vec3 color) {
    const mat3 ACESIn = mat3(
        0.59719, 0.07600, 0.02840,
        0.35458, 0.90834, 0.13383,
        0.04823, 0.01566, 0.83777
    );
    const mat3 ACESOut = mat3(
         1.60475, -0.10208, -0.00327,
        -0.53108,  1.10813, -0.07276,
        -0.07367, -0.00605,  1.07602
    );
    color = max(color, vec3(0.0));
    float peak = max(color.r, max(color.g, color.b));
    float lPre = dot(color, vec3(0.2126, 0.7152, 0.0722));
    float gRoll = clamp((peak - 0.75) / 1.75, 0.0, 1.0);
    color = mix(color, vec3(lPre), gRoll * gRoll * 0.18);
    color = ACESIn * color;
    vec3 a = color * (color + 0.0245786) - 0.000090537;
    vec3 b = color * (0.983729 * color + 0.4329510) + 0.238081;
    return clamp(ACESOut * (a / b), 0.0, 1.0);
}

vec3 agxCurve(vec3 x) {
    vec3 x2 = x * x;
    vec3 x4 = x2 * x2;
    return 15.5 * x4 * x2 - 40.14 * x4 * x + 31.96 * x4
         - 6.868 * x2 * x + 0.4298 * x2 + 0.1191 * x - 0.00232;
}

vec3 agxToneMap(vec3 val) {
    const mat3 agxInset = mat3(
        0.84247906, 0.04232824, 0.04237565,
        0.07843360, 0.87846864, 0.07843360,
        0.07922375, 0.07916613, 0.87914297
    );
    const mat3 agxOutset = mat3(
         1.19687900, -0.05289685, -0.05297163,
        -0.09802088,  1.15190313, -0.09804345,
        -0.09902974, -0.09896118,  1.15107368
    );
    val = agxInset * max(val, vec3(0.0));
    val = max(val, vec3(1e-10));
    val = (log2(val) - (-12.47393)) / (4.026069 - (-12.47393));
    val = agxCurve(clamp(val, 0.0, 1.0));
    // Balanced filmic AgX look with silky path-to-white highlight rolloff
    val = pow(max(val * 1.06, vec3(0.0)), vec3(1.14));
    float luma = dot(val, vec3(0.2126, 0.7152, 0.0722));
    float ptwT = clamp((luma - 0.66) / 0.32, 0.0, 1.0);
    val = max(vec3(luma) + 1.26 * (val - vec3(luma)), vec3(0.0));
    val = mix(val, vec3(luma), ptwT * ptwT * (3.0 - 2.0 * ptwT) * 0.28);
    val = agxOutset * val;
    return clamp(pow(max(val, vec3(0.0)), vec3(2.2)), 0.0, 1.0);
}

vec3 cinemaCurve3(vec3 x) {
    return clamp((x * (1.16 * x + 0.015)) / max(vec3(1e-4), x * (x + 0.46) + 0.058), 0.0, 1.0);
}

float cinemaCurve1(float x) {
    return clamp((x * (1.16 * x + 0.015)) / max(1e-4, x * (x + 0.46) + 0.058), 0.0, 1.0);
}

vec3 cinemaToneMap(vec3 col) {
    const mat3 CINEMA_HUE = mat3(
         1.045, -0.025,  0.005,
        -0.025,  1.015, -0.035,
        -0.020,  0.010,  1.030
    );
    const mat3 CINEMA_INSET = mat3(
        0.89, 0.04, 0.03,
        0.07, 0.90, 0.07,
        0.04, 0.06, 0.90
    );
    const mat3 CINEMA_OUTSET = mat3(
         1.12889, -0.04791, -0.03390,
        -0.08434,  1.12048, -0.08434,
        -0.04455, -0.07257,  1.11824
    );
    vec3 h = max(vec3(0.0), CINEMA_HUE * max(col, vec3(0.0)));
    vec3 ins = max(vec3(0.0), CINEMA_INSET * h);
    vec3 m = cinemaCurve3(ins);
    float yM = cinemaCurve1(dot(ins, vec3(0.2126, 0.7152, 0.0722)));
    float t = clamp((yM - 0.56) / 0.42, 0.0, 1.0);
    m = mix(m, vec3(yM), t * t * (3.0 - 2.0 * t) * 0.58);
    return clamp(CINEMA_OUTSET * m, 0.0, 1.0);
}

vec3 naturalCurve3(vec3 x) {
    return clamp((x * (1.08 * x + 0.018)) / max(vec3(1e-4), x * (x + 0.36) + 0.070), 0.0, 1.0);
}

float naturalCurve1(float x) {
    return clamp((x * (1.08 * x + 0.018)) / max(1e-4, x * (x + 0.36) + 0.070), 0.0, 1.0);
}

vec3 naturalToneMap(vec3 col) {
    const mat3 NATURAL_HUE = mat3(
         1.015, -0.010, -0.005,
        -0.010,  1.015, -0.010,
        -0.005, -0.005,  1.015
    );
    const mat3 NATURAL_INSET = mat3(
        0.950, 0.025, 0.025,
        0.025, 0.950, 0.025,
        0.025, 0.025, 0.950
    );
    const mat3 NATURAL_OUTSET = mat3(
         1.0540541, -0.0270270, -0.0270270,
        -0.0270270,  1.0540541, -0.0270270,
        -0.0270270, -0.0270270,  1.0540541
    );
    vec3 h = max(vec3(0.0), NATURAL_HUE * max(col, vec3(0.0)));
    vec3 ins = max(vec3(0.0), NATURAL_INSET * h);
    vec3 m = naturalCurve3(ins);
    float yM = naturalCurve1(dot(ins, vec3(0.2126, 0.7152, 0.0722)));
    float t = clamp((yM - 0.65) / 0.35, 0.0, 1.0);
    m = mix(m, vec3(yM), t * t * (3.0 - 2.0 * t) * 0.35);
    return clamp(NATURAL_OUTSET * m, 0.0, 1.0);
}

vec3 vibrantCurve3(vec3 x) {
    return clamp((x * (1.12 * x + 0.012)) / max(vec3(1e-4), x * (x + 0.38) + 0.062), 0.0, 1.0);
}

float vibrantCurve1(float x) {
    return clamp((x * (1.12 * x + 0.012)) / max(1e-4, x * (x + 0.38) + 0.062), 0.0, 1.0);
}

vec3 vibrantToneMap(vec3 col) {
    const mat3 VIBRANT_HUE = mat3(
         1.105, -0.055, -0.020,
        -0.065,  1.095, -0.085,
        -0.040, -0.040,  1.105
    );
    const mat3 VIBRANT_INSET = mat3(
        0.900, 0.040, 0.030,
        0.055, 0.910, 0.060,
        0.045, 0.050, 0.910
    );
    const mat3 VIBRANT_OUTSET = mat3(
         1.115678, -0.047191, -0.033669,
        -0.064025,  1.105605, -0.070786,
        -0.051653, -0.058414,  1.104455
    );
    vec3 h = max(vec3(0.0), VIBRANT_HUE * max(col, vec3(0.0)));
    vec3 ins = max(vec3(0.0), VIBRANT_INSET * h);
    vec3 m = vibrantCurve3(ins);
    float yM = vibrantCurve1(dot(ins, vec3(0.2126, 0.7152, 0.0722)));
    float skin = (m.r > m.g && m.g > m.b && (m.r - m.b) > 0.02)
        ? clamp(((m.r - m.b) - 0.02) / 0.32, 0.0, 1.0) : 0.0;
    float lift = 1.0 + 0.14 * (1.0 - 0.55 * skin);
    m = clamp(mix(vec3(yM), m, lift), 0.0, 1.0);
    float t = clamp((yM - 0.60) / 0.38, 0.0, 1.0);
    m = mix(m, vec3(yM), t * t * (3.0 - 2.0 * t) * 0.45);
    return clamp(VIBRANT_OUTSET * m, 0.0, 1.0);
}

void main() {
    if (uHasRaw == 0) {
        fragColor = vec4(0.03, 0.03, 0.035, 1.0);
        return;
    }

    ivec2 px = ivec2(vRawUv * uRawSize);
    vec3 rawDem = demosaicLinear(px);
    float rawPeak = max(rawDem.r, max(rawDem.g, rawDem.b));
    vec3 recLin = highlightSafeWbRec709(rawDem) * uExposureGain;

    // Optional fast live bilateral Chroma/Luminance denoise on linear Rec.709
    if (uChromaNr > 0.02 || uLumaNr > 0.02) {
        vec3 n1 = highlightSafeWbRec709(demosaicLinear(px + ivec2(2, 0))) * uExposureGain;
        vec3 n2 = highlightSafeWbRec709(demosaicLinear(px + ivec2(-2, 0))) * uExposureGain;
        vec3 n3 = highlightSafeWbRec709(demosaicLinear(px + ivec2(0, 2))) * uExposureGain;
        vec3 n4 = highlightSafeWbRec709(demosaicLinear(px + ivec2(0, -2))) * uExposureGain;

        float y0 = dot(recLin, vec3(0.2126, 0.7152, 0.0722));
        float y1 = dot(n1, vec3(0.2126, 0.7152, 0.0722));
        float y2 = dot(n2, vec3(0.2126, 0.7152, 0.0722));
        float y3 = dot(n3, vec3(0.2126, 0.7152, 0.0722));
        float y4 = dot(n4, vec3(0.2126, 0.7152, 0.0722));

        float w1 = exp(-abs(y1 - y0) * 12.0);
        float w2 = exp(-abs(y2 - y0) * 12.0);
        float w3 = exp(-abs(y3 - y0) * 12.0);
        float w4 = exp(-abs(y4 - y0) * 12.0);
        float wSum = 1.0 + w1 + w2 + w3 + w4;

        vec3 avg = (recLin + n1 * w1 + n2 * w2 + n3 * w3 + n4 * w4) / wSum;
        float yAvg = dot(avg, vec3(0.2126, 0.7152, 0.0722));
        vec3 chroma0 = recLin - vec3(y0);
        vec3 chromaAvg = avg - vec3(yAvg);
        float yOut = mix(y0, yAvg, uLumaNr * 0.8);
        vec3 cOut = mix(chroma0, chromaAvg, clamp(uChromaNr * 1.25, 0.0, 1.0));
        recLin = max(vec3(yOut) + cOut, vec3(0.0));
    }

    // Side-by-side split compare or hold-to-compare bypass
    bool useBypass = (uBypassLook == 1) || (uSplitRatio > 0.01 && vScreenUv.x < uSplitRatio);

    vec3 displayRgb;
    if (useBypass) {
        displayRgb = linearToRec709(clamp(recLin, 0.0, 1.0));
    } else {
        vec3 mapped = (uToneMapper == 7) ? vibrantToneMap(recLin)
                    : (uToneMapper == 6) ? naturalToneMap(recLin)
                    : (uToneMapper == 5) ? cinemaToneMap(recLin)
                    : (uToneMapper == 2) ? acesFilmic(recLin)
                    : (uToneMapper == 0) ? agxToneMap(recLin)
                    : clamp(recLin, 0.0, 1.0);
        displayRgb = linearToRec709(mapped);

        // Filmic ARRI/Fuji-inspired Rec.709 polish (skipped in Neutral and Natural HNCS modes)
        if (uToneMapper != 4 && uToneMapper != 6) {
            vec3 pc = clamp(displayRgb, 0.0, 1.0);
            vec3 ps = pc * pc * (3.0 - 2.0 * pc);
            displayRgb = mix(pc, ps, 0.10);
            float mxC = max(displayRgb.r, max(displayRgb.g, displayRgb.b));
            float mnC = min(displayRgb.r, min(displayRgb.g, displayRgb.b));
            float satC = mxC - mnC;
            float skinMask = (displayRgb.r > displayRgb.g && displayRgb.g > displayRgb.b && (displayRgb.r - displayRgb.b) > 0.02)
                ? clamp(((displayRgb.r - displayRgb.b) - 0.02) / 0.30, 0.0, 1.0)
                : 0.0;
            float vibAmt = 0.20 * clamp(1.0 - satC, 0.0, 1.0) * (1.0 - 0.50 * skinMask);
            float yVib = dot(displayRgb, vec3(0.2126, 0.7152, 0.0722));
            displayRgb = clamp(mix(vec3(yVib), displayRgb, 1.0 + vibAmt), 0.0, 1.0);
            displayRgb *= (1.0 - 0.085 * satC * satC * (1.0 - 0.55 * skinMask));
            float lHi = dot(displayRgb, vec3(0.2126, 0.7152, 0.0722));
            float hiT = clamp((lHi - 0.80) / 0.20, 0.0, 1.0);
            displayRgb = clamp(mix(displayRgb, vec3(lHi), hiT * hiT * (3.0 - 2.0 * hiT) * 0.24), 0.0, 1.0);
        }

        if (uSpektraBypassLut == 0 && uHasLut == 1 && uLutStrength > 0.001) {
            vec3 span = max(uLutMax - uLutMin, vec3(0.0001));
            vec3 coord = clamp((displayRgb - uLutMin) / span, 0.0, 1.0);
            float scale = (uLutSize - 1.0) / uLutSize;
            float off = 0.5 / uLutSize;
            vec3 graded = texture(uCubeLutTex, coord * scale + off).rgb;
            displayRgb = mix(displayRgb, graded, clamp(uLutStrength, 0.0, 1.0));
        }

        // Rec.709 Contrast & Saturation from 2D Look Drag Pad (matches JPEG export 1:1)
        float cGain = (uContrast >= 0.0) ? (1.0 + uContrast * 0.75) : (1.0 + uContrast * 0.55);
        displayRgb = clamp((displayRgb - 0.5) * cGain + 0.5, 0.0, 1.0);
        float y709 = dot(displayRgb, vec3(0.2126, 0.7152, 0.0722));
        displayRgb = clamp(mix(vec3(y709), displayRgb, 1.0 + uSaturation), 0.0, 1.0);

        // Native mathematical Spektra Film Look (applied after RAW->Rec.709->AgX/ACES/Neutral, zero LUTs)
        if (uSpektraLookId > 0 && uSpektraLookStrength > 0.001) {
            float toe = 0.0; float shRoll = 0.0; float con = 0.0; float sat = 1.0;
            vec3 shT = vec3(0.0); vec3 hiT = vec3(0.0); bool isMono = false;
            if (uSpektraLookId == 1) { // Vision3 500T
                toe = 0.025; shRoll = 0.16; con = 0.24; sat = 0.96;
                shT = vec3(-0.025, 0.008, 0.042); hiT = vec3(0.032, 0.012, -0.024);
            } else if (uSpektraLookId == 2) { // Vision3 250D
                toe = 0.018; shRoll = 0.14; con = 0.20; sat = 1.04;
                shT = vec3(-0.010, 0.012, 0.014); hiT = vec3(0.028, 0.016, -0.018);
            } else if (uSpektraLookId == 3) { // Portra 400
                toe = 0.032; shRoll = 0.20; con = 0.10; sat = 0.90;
                shT = vec3(0.012, 0.008, 0.018); hiT = vec3(0.036, 0.018, -0.016);
            } else if (uSpektraLookId == 4) { // Ektar 100
                toe = 0.005; shRoll = 0.10; con = 0.34; sat = 1.24;
                shT = vec3(-0.012, -0.004, 0.024); hiT = vec3(0.024, 0.004, -0.016);
            } else if (uSpektraLookId == 5) { // Provia 100F
                toe = 0.000; shRoll = 0.08; con = 0.30; sat = 1.12;
                shT = vec3(-0.018, -0.002, 0.028); hiT = vec3(-0.004, 0.006, 0.018);
            } else if (uSpektraLookId == 6) { // CineStill 800T
                toe = 0.022; shRoll = 0.15; con = 0.28; sat = 1.06;
                shT = vec3(-0.036, 0.014, 0.052); hiT = vec3(0.048, 0.010, -0.028);
            } else if (uSpektraLookId == 7) { // HP5 Plus B&W
                toe = 0.024; shRoll = 0.16; con = 0.26; sat = 0.0; isMono = true;
            }
            vec3 film = displayRgb;
            if (isMono) {
                float ml = clamp(dot(film, vec3(0.38, 0.48, 0.14)), 0.0, 1.0);
                film = vec3(ml);
            }
            vec3 fc = clamp(film, 0.0, 1.0);
            vec3 fs = fc * fc * (3.0 - 2.0 * fc);
            vec3 fCon = mix(fc, fs, con);
            vec3 fRoll = fCon * (1.0 - shRoll * fCon * fCon);
            float fSpan = max(0.5, 1.0 - shRoll);
            film = clamp(toe + clamp(fRoll / fSpan, 0.0, 1.0) * (1.0 - toe), 0.0, 1.0);
            if (!isMono) {
                float fl = dot(film, vec3(0.2126, 0.7152, 0.0722));
                film = clamp(film + shT * ((1.0 - fl) * (1.0 - fl)) + hiT * (fl * fl), 0.0, 1.0);
                float fl2 = dot(film, vec3(0.2126, 0.7152, 0.0722));
                film = clamp(mix(vec3(fl2), film, sat), 0.0, 1.0);
            }
            displayRgb = mix(displayRgb, film, uSpektraLookStrength);
        }

        // Lightweight live Spektra optical effects (skipped completely when all 0)
        if (uHalationIntensity > 0.001 || uGlimmerglass > 0.001 || uMist > 0.001) {
            float rad = max(3.0, 9.0 * uHalationScale);
            float bRad = 12.0;
            vec2 offs[8];
            offs[0] = vec2( 1.0,  0.0);
            offs[1] = vec2(-1.0,  0.0);
            offs[2] = vec2( 0.0,  1.0);
            offs[3] = vec2( 0.0, -1.0);
            offs[4] = vec2( 0.707,  0.707);
            offs[5] = vec2(-0.707,  0.707);
            offs[6] = vec2( 0.707, -0.707);
            offs[7] = vec2(-0.707, -0.707);

            float halAcc = 0.0;
            vec3 glimAcc = vec3(0.0);
            vec3 mistAcc = vec3(0.0);
            for (int i = 0; i < 8; i++) {
                if (uHalationIntensity > 0.001) {
                    vec3 sH = highlightSafeWbRec709(demosaicLinear(px + ivec2(offs[i] * rad))) * uExposureGain;
                    float lH = dot(sH, vec3(0.2126, 0.7152, 0.0722));
                    float sp = max(lH, sH.r * 0.96);
                    float mH = smoothstep(0.62, 0.98, sp);
                    halAcc += mH * mH;
                }
                if (uGlimmerglass > 0.001 || uMist > 0.001) {
                    vec3 sB = linearToRec709(clamp(highlightSafeWbRec709(demosaicLinear(px + ivec2(offs[i] * bRad))) * uExposureGain, 0.0, 1.0));
                    float lB = dot(sB, vec3(0.2126, 0.7152, 0.0722));
                    float mG = smoothstep(0.60, 0.98, lB);
                    glimAcc += sB * (mG * mG);
                    mistAcc += sB * smoothstep(0.32, 0.95, lB);
                }
            }
            if (uHalationIntensity > 0.001) {
                float hVal = (halAcc * 0.125) * uHalationIntensity * 0.95;
                vec3 hTint = clamp(vec3(hVal, hVal * 0.33, hVal * 0.06), 0.0, 1.0);
                displayRgb = 1.0 - (1.0 - displayRgb) * (1.0 - hTint);
            }
            if (uGlimmerglass > 0.001) {
                vec3 gTint = clamp((glimAcc * 0.125) * uGlimmerglass * 0.65 * vec3(1.02, 1.0, 0.96), 0.0, 1.0);
                displayRgb = 1.0 - (1.0 - displayRgb) * (1.0 - gTint);
            }
            if (uMist > 0.001) {
                float mLift = uMist * 0.032;
                displayRgb = displayRgb * (1.0 - mLift) + mLift;
                vec3 mTint = clamp((mistAcc * 0.125) * uMist * 0.50, 0.0, 1.0);
                displayRgb = 1.0 - (1.0 - displayRgb) * (1.0 - mTint);
            }
        }
        if (uGrainIntensity > 0.001) {
            float cell = max(1.0, uGrainSize * 1.4);
            vec2 gp = floor(gl_FragCoord.xy / cell);
            float nM = fract(sin(dot(gp, vec2(12.9898, 78.233))) * 43758.5453) * 2.0 - 1.0;
            float nR = fract(sin(dot(gp + vec2(17.1, 3.7), vec2(39.346, 11.135))) * 24634.6345) * 2.0 - 1.0;
            float nG = fract(sin(dot(gp + vec2(5.3, 29.4), vec2(73.156, 52.235))) * 35791.1357) * 2.0 - 1.0;
            float nB = fract(sin(dot(gp + vec2(41.7, 13.9), vec2(21.734, 88.421))) * 51827.9137) * 2.0 - 1.0;
            float lG = dot(displayRgb, vec3(0.2126, 0.7152, 0.0722));
            float env = clamp(0.28 + 0.72 * (4.0 * lG * (1.0 - lG)), 0.0, 1.0) * (1.0 - 0.55 * smoothstep(0.75, 1.0, lG));
            vec3 grainVec = mix(vec3(nM), vec3(nR, nG, nB), uGrainSat);
            displayRgb = clamp(displayRgb + grainVec * (uGrainIntensity * 0.085 * env), 0.0, 1.0);
        }
    }

    // Highlight Zebra Clipping warning (diagonal red/yellow hatch on clipped highlights)
    if (uZebra == 1 && rawPeak >= 0.98) {
        float stripe = mod(gl_FragCoord.x + gl_FragCoord.y, 12.0);
        if (stripe < 5.0) {
            displayRgb = mix(displayRgb, vec3(1.0, 0.22, 0.16), 0.78);
        }
    }

    // Real-time Sobel edge-detection Focus Peaking in yellow
    if (uFocusPeaking == 1) {
        float lL = fetchLin(px + ivec2(-2, 0));
        float lR = fetchLin(px + ivec2(2, 0));
        float lU = fetchLin(px + ivec2(0, -2));
        float lD = fetchLin(px + ivec2(0, 2));
        float gx = lR - lL;
        float gy = lD - lU;
        float edge = sqrt(gx * gx + gy * gy);
        if (edge > 0.14) {
            displayRgb = mix(displayRgb, vec3(1.0, 0.84, 0.04), clamp((edge - 0.14) * 3.5, 0.35, 0.95));
        }
    }

    // Crisp divider line during split compare
    if (uSplitRatio > 0.01 && abs(vScreenUv.x - uSplitRatio) < 0.003) {
        displayRgb = vec3(1.0, 0.84, 0.04);
    }

    fragColor = vec4(displayRgb, 1.0);
}
"""
    }
}
