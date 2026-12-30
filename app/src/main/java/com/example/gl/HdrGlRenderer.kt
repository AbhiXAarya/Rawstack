package com.example.gl

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import com.example.color.CubeLut3D
import com.example.color.DcpProfile
import com.example.raw.StackedHdrResult
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

data class HdrRenderParams(
    val hdrIntensity: Float = 0.78f,
    val exposureEv: Float = 0.0f,
    val shadowLift: Float = 0.18f,
    val highlightRecovery: Float = 0.35f,
    val toneMapperId: Int = 0, // 0=AgX, 1=AgX Punchy, 2=ACES, 3=DCP Curve, 4=Linear
    val dcpStrength: Float = 0.85f,
    val lutStrength: Float = 1.0f,
    val splitCompareEnabled: Boolean = false,
    val splitPosition: Float = 0.5f, // 0..1 across width
    val showBeforeOnly: Boolean = false,
    val showClippingZebra: Boolean = false,
    val showDeghostOverlay: Boolean = false,
)

/**
 * Real-Time OpenGL ES 3.2 / GLSL #version 300 es HDR Preview Renderer.
 * Uploads merged 32-bit float linear radiance into `GL_RGBA16F` and evaluates
 * AgX, AgX Punchy, ACES Filmic, Adobe `.dcp` ColorMatrix/ProfileToneCurve, and
 * trilinear `.cube` 3D LUT grading at 60 FPS.
 */
class HdrGlRenderer : GLSurfaceView.Renderer {

    private val tag = "HdrGlRenderer"

    @Volatile
    var params: HdrRenderParams = HdrRenderParams()

    @Volatile
    private var pendingStacked: StackedHdrResult? = null
    private val stackedDirty = AtomicBoolean(false)

    @Volatile
    private var pendingDcp: DcpProfile? = null
    private val dcpDirty = AtomicBoolean(false)

    @Volatile
    private var pendingLut: CubeLut3D? = null
    private val lutDirty = AtomicBoolean(false)

    private var program = 0
    private var vao = 0
    private var texHdr = 0
    private var texBase = 0
    private var texMask = 0
    private var texDcpCurve = 0
    private var texCubeLut = 0

    private var imgAspect = 1.5f
    private var viewWidth = 1
    private var viewHeight = 1
    private var hasImage = false
    private var hasDcp = false
    private var hasLut = false
    private var lutSize = 2
    private var lutDomainMin = floatArrayOf(0f, 0f, 0f)
    private var lutDomainMax = floatArrayOf(1f, 1f, 1f)
    private var dcpMatrix = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f,
    )
    private var startTimeNs = System.nanoTime()

    // Uniform locations
    private var uHdrTexLoc = -1
    private var uBaseTexLoc = -1
    private var uMaskTexLoc = -1
    private var uDcpCurveLoc = -1
    private var uCubeLutLoc = -1
    private var uHdrIntensityLoc = -1
    private var uExposureEvLoc = -1
    private var uShadowLiftLoc = -1
    private var uHighlightRecoveryLoc = -1
    private var uToneMapperLoc = -1
    private var uHasDcpLoc = -1
    private var uDcpStrengthLoc = -1
    private var uDcpMatLoc = -1
    private var uHasLutLoc = -1
    private var uLutStrengthLoc = -1
    private var uLutSizeLoc = -1
    private var uLutMinLoc = -1
    private var uLutMaxLoc = -1
    private var uSplitEnabledLoc = -1
    private var uSplitPosLoc = -1
    private var uShowBeforeLoc = -1
    private var uShowClippingLoc = -1
    private var uShowDeghostLoc = -1
    private var uScaleLoc = -1
    private var uTimeLoc = -1
    private var uHasImageLoc = -1

    fun setStackedResult(result: StackedHdrResult?) {
        pendingStacked = result
        stackedDirty.set(true)
    }

    fun setDcpProfile(profile: DcpProfile?) {
        pendingDcp = profile
        dcpDirty.set(true)
    }

    fun setCubeLut(lut: CubeLut3D?) {
        pendingLut = lut
        lutDirty.set(true)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.039f, 0.047f, 0.059f, 1f)
        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) {
            Log.e(tag, "Failed to compile HDR OpenGL ES shader program.")
            return
        }

        // Fullscreen quad (x, y, u, v) with top-left UV orientation matching row-major buffers
        val quadData = floatArrayOf(
            -1f, -1f, 0f, 1f,
             1f, -1f, 1f, 1f,
            -1f,  1f, 0f, 0f,
             1f,  1f, 1f, 0f,
        )
        val vb: FloatBuffer = ByteBuffer.allocateDirect(quadData.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(quadData)
        vb.position(0)

        val vaoIds = IntArray(1)
        val vboIds = IntArray(1)
        GLES30.glGenVertexArrays(1, vaoIds, 0)
        GLES30.glGenBuffers(1, vboIds, 0)
        vao = vaoIds[0]
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboIds[0])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quadData.size * 4, vb, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)

        val textures = IntArray(5)
        GLES30.glGenTextures(5, textures, 0)
        texHdr = textures[0]
        texBase = textures[1]
        texMask = textures[2]
        texDcpCurve = textures[3]
        texCubeLut = textures[4]

        configure2DTexture(texHdr, GLES30.GL_LINEAR)
        configure2DTexture(texBase, GLES30.GL_LINEAR)
        configure2DTexture(texMask, GLES30.GL_LINEAR)
        configure2DTexture(texDcpCurve, GLES30.GL_LINEAR)
        configure3DTexture(texCubeLut)

        // Bind default identity curve and 2x2x2 LUT so samplers are always complete
        uploadIdentityCurve()
        uploadLutTexture(null)

        cacheUniforms()
        // Re-upload any data that arrived before GL surface creation
        if (pendingStacked != null) stackedDirty.set(true)
        if (pendingDcp != null) dcpDirty.set(true)
        if (pendingLut != null) lutDirty.set(true)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (program == 0) return

        if (stackedDirty.compareAndSet(true, false)) {
            uploadStackedTextures(pendingStacked)
        }
        if (dcpDirty.compareAndSet(true, false)) {
            uploadDcp(pendingDcp)
        }
        if (lutDirty.compareAndSet(true, false)) {
            uploadLutTexture(pendingLut)
        }

        val p = params
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val scaleX: Float
        val scaleY: Float
        if (imgAspect > viewAspect) {
            scaleX = 1f
            scaleY = viewAspect / imgAspect
        } else {
            scaleX = imgAspect / viewAspect
            scaleY = 1f
        }

        GLES30.glUseProgram(program)
        GLES30.glBindVertexArray(vao)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texHdr)
        GLES30.glUniform1i(uHdrTexLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texBase)
        GLES30.glUniform1i(uBaseTexLoc, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texMask)
        GLES30.glUniform1i(uMaskTexLoc, 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texDcpCurve)
        GLES30.glUniform1i(uDcpCurveLoc, 3)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texCubeLut)
        GLES30.glUniform1i(uCubeLutLoc, 4)

        GLES30.glUniform1f(uHdrIntensityLoc, p.hdrIntensity)
        GLES30.glUniform1f(uExposureEvLoc, p.exposureEv)
        GLES30.glUniform1f(uShadowLiftLoc, p.shadowLift)
        GLES30.glUniform1f(uHighlightRecoveryLoc, p.highlightRecovery)
        GLES30.glUniform1i(uToneMapperLoc, p.toneMapperId)
        GLES30.glUniform1i(uHasDcpLoc, if (hasDcp) 1 else 0)
        GLES30.glUniform1f(uDcpStrengthLoc, p.dcpStrength)
        GLES30.glUniformMatrix3fv(uDcpMatLoc, 1, false, dcpMatrix, 0)
        GLES30.glUniform1i(uHasLutLoc, if (hasLut) 1 else 0)
        GLES30.glUniform1f(uLutStrengthLoc, p.lutStrength)
        GLES30.glUniform1f(uLutSizeLoc, lutSize.toFloat())
        GLES30.glUniform3fv(uLutMinLoc, 1, lutDomainMin, 0)
        GLES30.glUniform3fv(uLutMaxLoc, 1, lutDomainMax, 0)
        GLES30.glUniform1i(uSplitEnabledLoc, if (p.splitCompareEnabled) 1 else 0)
        GLES30.glUniform1f(uSplitPosLoc, p.splitPosition)
        GLES30.glUniform1i(uShowBeforeLoc, if (p.showBeforeOnly) 1 else 0)
        GLES30.glUniform1i(uShowClippingLoc, if (p.showClippingZebra) 1 else 0)
        GLES30.glUniform1i(uShowDeghostLoc, if (p.showDeghostOverlay) 1 else 0)
        GLES30.glUniform2f(uScaleLoc, scaleX, scaleY)
        val elapsedSec = ((System.nanoTime() - startTimeNs) / 1_000_000_000.0).toFloat()
        GLES30.glUniform1f(uTimeLoc, elapsedSec)
        GLES30.glUniform1i(uHasImageLoc, if (hasImage) 1 else 0)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    private fun uploadStackedTextures(result: StackedHdrResult?) {
        if (result == null) {
            hasImage = false
            return
        }
        val w = result.width
        val h = result.height
        imgAspect = w.toFloat() / h.toFloat()

        // Upload HDR linear radiance -> GL_RGBA16F texture (GL_FLOAT source auto-converted by driver)
        val hdrRgba = packRgbToRgbaFloat(result.linearRadianceRgb, w * h)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texHdr)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
            w, h, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, hdrRgba,
        )

        // Upload single reference frame -> GL_RGBA16F
        val baseRgba = packRgbToRgbaFloat(result.baseReferenceRgb, w * h)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texBase)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
            w, h, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, baseRgba,
        )

        // Upload de-ghosting motion mask -> GL_R8
        val maskBuf = ByteBuffer.allocateDirect(result.motionMask.size).order(ByteOrder.nativeOrder())
        maskBuf.put(result.motionMask)
        maskBuf.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texMask)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8,
            w, h, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, maskBuf,
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)

        hasImage = true
    }

    private fun packRgbToRgbaFloat(rgb: FloatArray, pixelCount: Int): FloatBuffer {
        val bb = ByteBuffer.allocateDirect(pixelCount * 16).order(ByteOrder.nativeOrder())
        val fb = bb.asFloatBuffer()
        for (i in 0 until pixelCount) {
            fb.put(rgb[i * 3 + 0])
            fb.put(rgb[i * 3 + 1])
            fb.put(rgb[i * 3 + 2])
            fb.put(1.0f)
        }
        fb.position(0)
        return fb
    }

    private fun uploadIdentityCurve() {
        val bb = ByteBuffer.allocateDirect(256 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until 256) {
            val v = i.toByte()
            bb.put(v); bb.put(v); bb.put(v); bb.put(255.toByte())
        }
        bb.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texDcpCurve)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA,
            256, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bb,
        )
    }

    private fun uploadDcp(profile: DcpProfile?) {
        if (profile == null) {
            hasDcp = false
            dcpMatrix = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            uploadIdentityCurve()
            return
        }
        // Derive a normalized column-major blend matrix from DCP ColorMatrix1 / ForwardMatrix1
        val src = profile.forwardMatrix1 ?: profile.colorMatrix1
        val m = FloatArray(9)
        for (row in 0 until 3) {
            val rowSum = src[row * 3] + src[row * 3 + 1] + src[row * 3 + 2]
            val norm = if (kotlin.math.abs(rowSum) > 0.1f) rowSum else 1f
            for (col in 0 until 3) {
                // Store column-major for GLSL mat3
                m[col * 3 + row] = src[row * 3 + col] / norm
            }
        }
        dcpMatrix = m
        val lut256 = profile.bakeToneCurveLut256()
        val bb = ByteBuffer.allocateDirect(256 * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until 256) {
            val v = (lut256[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            bb.put(v); bb.put(v); bb.put(v); bb.put(255.toByte())
        }
        bb.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texDcpCurve)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA,
            256, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bb,
        )
        hasDcp = true
    }

    private fun uploadLutTexture(lut: CubeLut3D?) {
        val active = lut ?: com.example.color.CubeLutParser.identityLut()
        hasLut = lut != null
        lutSize = active.size
        lutDomainMin = active.domainMin.copyOf(3)
        lutDomainMax = active.domainMax.copyOf(3)

        val buf = active.toDirectRgba8Buffer()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texCubeLut)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8,
            active.size, active.size, active.size, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf,
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
    }

    private fun configure2DTexture(texId: Int, filter: Int) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun configure3DTexture(texId: Int) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun cacheUniforms() {
        uHdrTexLoc = GLES30.glGetUniformLocation(program, "uHdrTex")
        uBaseTexLoc = GLES30.glGetUniformLocation(program, "uBaseTex")
        uMaskTexLoc = GLES30.glGetUniformLocation(program, "uMaskTex")
        uDcpCurveLoc = GLES30.glGetUniformLocation(program, "uDcpCurveTex")
        uCubeLutLoc = GLES30.glGetUniformLocation(program, "uCubeLutTex")
        uHdrIntensityLoc = GLES30.glGetUniformLocation(program, "uHdrIntensity")
        uExposureEvLoc = GLES30.glGetUniformLocation(program, "uExposureEv")
        uShadowLiftLoc = GLES30.glGetUniformLocation(program, "uShadowLift")
        uHighlightRecoveryLoc = GLES30.glGetUniformLocation(program, "uHighlightRecovery")
        uToneMapperLoc = GLES30.glGetUniformLocation(program, "uToneMapper")
        uHasDcpLoc = GLES30.glGetUniformLocation(program, "uHasDcp")
        uDcpStrengthLoc = GLES30.glGetUniformLocation(program, "uDcpStrength")
        uDcpMatLoc = GLES30.glGetUniformLocation(program, "uDcpMatrix")
        uHasLutLoc = GLES30.glGetUniformLocation(program, "uHasLut")
        uLutStrengthLoc = GLES30.glGetUniformLocation(program, "uLutStrength")
        uLutSizeLoc = GLES30.glGetUniformLocation(program, "uLutSize")
        uLutMinLoc = GLES30.glGetUniformLocation(program, "uLutMin")
        uLutMaxLoc = GLES30.glGetUniformLocation(program, "uLutMax")
        uSplitEnabledLoc = GLES30.glGetUniformLocation(program, "uSplitEnabled")
        uSplitPosLoc = GLES30.glGetUniformLocation(program, "uSplitPos")
        uShowBeforeLoc = GLES30.glGetUniformLocation(program, "uShowBeforeOnly")
        uShowClippingLoc = GLES30.glGetUniformLocation(program, "uShowClipping")
        uShowDeghostLoc = GLES30.glGetUniformLocation(program, "uShowDeghost")
        uScaleLoc = GLES30.glGetUniformLocation(program, "uScale")
        uTimeLoc = GLES30.glGetUniformLocation(program, "uTime")
        uHasImageLoc = GLES30.glGetUniformLocation(program, "uHasImage")
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val vShader = compileShader(GLES30.GL_VERTEX_SHADER, vs)
        val fShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fs)
        if (vShader == 0 || fShader == 0) return 0
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vShader)
        GLES30.glAttachShader(p, fShader)
        GLES30.glLinkProgram(p)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            Log.e(tag, "Program link error: ${GLES30.glGetProgramInfoLog(p)}")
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
            Log.e(tag, "Shader compile error: ${GLES30.glGetShaderInfoLog(s)}")
            GLES30.glDeleteShader(s)
            return 0
        }
        return s
    }

    companion object {
        private const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTex;
uniform vec2 uScale;
out vec2 vUv;
void main() {
    vUv = aTex;
    gl_Position = vec4(aPos * uScale, 0.0, 1.0);
}
"""

        private const val FRAGMENT_SHADER = """#version 300 es
precision highp float;
precision highp sampler3D;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uHdrTex;
uniform sampler2D uBaseTex;
uniform sampler2D uMaskTex;
uniform sampler2D uDcpCurveTex;
uniform sampler3D uCubeLutTex;

uniform float uHdrIntensity;
uniform float uExposureEv;
uniform float uShadowLift;
uniform float uHighlightRecovery;
uniform int uToneMapper;      // 0=AgX, 1=AgX Punchy, 2=ACES, 3=DCP Curve, 4=Linear, 5=Cinema, 6=Natural (HNCS), 7=Vibrant (Fujifilm)
uniform int uHasDcp;
uniform float uDcpStrength;
uniform mat3 uDcpMatrix;
uniform int uHasLut;
uniform float uLutStrength;
uniform float uLutSize;
uniform vec3 uLutMin;
uniform vec3 uLutMax;
uniform int uSplitEnabled;
uniform float uSplitPos;
uniform int uShowBeforeOnly;
uniform int uShowClipping;
uniform int uShowDeghost;
uniform float uTime;
uniform int uHasImage;

// Linear -> sRGB OETF
vec3 linearToSrgb(vec3 c) {
    vec3 clamped = clamp(c, 0.0, 1.0);
    vec3 lo = clamped * 12.92;
    vec3 hi = 1.055 * pow(clamped, vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), clamped));
}

// --- ACES Filmic (Stephen Hill AP1 RRT + ODT fit) ---
vec3 acesToneMap(vec3 color) {
    const mat3 ACESInputMat = mat3(
        0.59719, 0.07600, 0.02840,
        0.35458, 0.90834, 0.13383,
        0.04823, 0.01566, 0.83777
    );
    const mat3 ACESOutputMat = mat3(
         1.60475, -0.10208, -0.00327,
        -0.53108,  1.10813, -0.07276,
        -0.07367, -0.00605,  1.07602
    );
    color = max(color, vec3(0.0));
    float peak = max(color.r, max(color.g, color.b));
    float lPre = dot(color, vec3(0.2126, 0.7152, 0.0722));
    float gRoll = clamp((peak - 0.75) / 1.75, 0.0, 1.0);
    color = mix(color, vec3(lPre), gRoll * gRoll * 0.18);
    color = ACESInputMat * color;
    vec3 a = color * (color + 0.0245786) - 0.000090537;
    vec3 b = color * (0.983729 * color + 0.4329510) + 0.238081;
    color = a / b;
    return clamp(ACESOutputMat * color, 0.0, 1.0);
}

// --- AgX (Troy Sobotka log-domain sigmoid + optional Punchy CDL look) ---
vec3 agxDefaultContrastApprox(vec3 x) {
    vec3 x2 = x * x;
    vec3 x4 = x2 * x2;
    return + 15.5     * x4 * x2
           - 40.14    * x4 * x
           + 31.96    * x4
           - 6.868    * x2 * x
           + 0.4298   * x2
           + 0.1191   * x
           - 0.00232;
}

vec3 agxToneMap(vec3 val, bool punchy) {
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
    const float minEv = -12.47393;
    const float maxEv = 4.026069;

    val = max(val, vec3(0.0));
    val = agxInset * val;
    val = max(val, vec3(1e-10));
    val = log2(val);
    val = (val - minEv) / (maxEv - minEv);
    val = clamp(val, 0.0, 1.0);
    val = agxDefaultContrastApprox(val);

    if (punchy) {
        val = pow(max(val * 1.09, vec3(0.0)), vec3(1.24));
        float l = dot(val, vec3(0.2126, 0.7152, 0.0722));
        float ptwT = clamp((l - 0.66) / 0.32, 0.0, 1.0);
        val = max(vec3(l) + 1.36 * (val - vec3(l)), vec3(0.0));
        val = mix(val, vec3(l), ptwT * ptwT * (3.0 - 2.0 * ptwT) * 0.28);
    } else {
        val = pow(max(val * 1.06, vec3(0.0)), vec3(1.14));
        float l = dot(val, vec3(0.2126, 0.7152, 0.0722));
        float ptwT = clamp((l - 0.66) / 0.32, 0.0, 1.0);
        val = max(vec3(l) + 1.26 * (val - vec3(l)), vec3(0.0));
        val = mix(val, vec3(l), ptwT * ptwT * (3.0 - 2.0 * ptwT) * 0.28);
    }

    val = agxOutset * val;
    val = pow(max(vec3(0.0), val), vec3(2.2));
    return clamp(val, 0.0, 1.0);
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

vec3 applyDcpCurve(vec3 c) {
    vec3 n = clamp(c / (c + vec3(0.55)) * 1.45, 0.0, 1.0);
    float r = texture(uDcpCurveTex, vec2(n.r, 0.5)).r;
    float g = texture(uDcpCurveTex, vec2(n.g, 0.5)).g;
    float b = texture(uDcpCurveTex, vec2(n.b, 0.5)).b;
    return clamp(vec3(r, g, b), 0.0, 1.0);
}

void main() {
    if (uHasImage == 0) {
        fragColor = vec4(0.04, 0.05, 0.06, 1.0);
        return;
    }

    vec3 hdrLin = texture(uHdrTex, vUv).rgb;
    vec3 baseLin = texture(uBaseTex, vUv).rgb;
    float motionStatic = texture(uMaskTex, vUv).r;

    bool isBeforeSide = (uShowBeforeOnly == 1) || (uSplitEnabled == 1 && vUv.x < uSplitPos);
    vec3 linearRgb = isBeforeSide ? baseLin : mix(baseLin, hdrLin, clamp(uHdrIntensity, 0.0, 1.0));

    // Exposure EV compensation
    linearRgb *= exp2(uExposureEv);

    if (!isBeforeSide) {
        // Local shadow lift & soft highlight recovery inside linear radiance domain
        float luma = max(0.0001, dot(linearRgb, vec3(0.2126, 0.7152, 0.0722)));
        float shadowBoost = 1.0 + uShadowLift * 2.2 * exp(-luma * 4.5);
        linearRgb *= shadowBoost;

        float hiMask = smoothstep(0.65, 2.5, luma);
        float hiScale = mix(1.0, 1.0 / (1.0 + 0.55 * uHighlightRecovery * max(0.0, luma - 0.65)), hiMask);
        linearRgb *= hiScale;

        // Apply optional custom Adobe .dcp profile color matrix
        if (uHasDcp == 1) {
            vec3 dcpMapped = max(uDcpMatrix * linearRgb, vec3(0.0));
            linearRgb = mix(linearRgb, dcpMapped, clamp(uDcpStrength, 0.0, 1.0));
        }
    }

    // Tone mapping stage (output in linear display-referred [0..1])
    vec3 mappedLin;
    if (isBeforeSide) {
        mappedLin = clamp(linearRgb, 0.0, 1.0);
    } else if (uToneMapper == 0) {
        mappedLin = agxToneMap(linearRgb, false);
    } else if (uToneMapper == 1) {
        mappedLin = agxToneMap(linearRgb, true);
    } else if (uToneMapper == 2) {
        mappedLin = acesToneMap(linearRgb);
    } else if (uToneMapper == 3) {
        mappedLin = applyDcpCurve(linearRgb);
    } else if (uToneMapper == 5) {
        mappedLin = cinemaToneMap(linearRgb);
    } else if (uToneMapper == 6) {
        mappedLin = naturalToneMap(linearRgb);
    } else if (uToneMapper == 7) {
        mappedLin = vibrantToneMap(linearRgb);
    } else {
        mappedLin = clamp(linearRgb, 0.0, 1.0);
    }

    float maxPreOetf = max(mappedLin.r, max(mappedLin.g, mappedLin.b));
    vec3 displayRgb = linearToSrgb(mappedLin);

    // Apply custom Adobe .cube 3D LUT with half-texel inset to prevent edge clamping artifacts
    if (!isBeforeSide && uHasLut == 1 && uLutStrength > 0.001) {
        vec3 domSpan = max(uLutMax - uLutMin, vec3(0.0001));
        vec3 lutCoord = clamp((displayRgb - uLutMin) / domSpan, 0.0, 1.0);
        float scale = (uLutSize - 1.0) / uLutSize;
        float offset = 0.5 / uLutSize;
        vec3 graded = texture(uCubeLutTex, lutCoord * scale + offset).rgb;
        displayRgb = mix(displayRgb, graded, clamp(uLutStrength, 0.0, 1.0));
    }

    // Optional de-ghosting motion mask visualization (magenta highlights moving regions)
    if (uShowDeghost == 1 && motionStatic < 0.72) {
        float mAlpha = (1.0 - motionStatic) * 0.65;
        displayRgb = mix(displayRgb, vec3(0.95, 0.22, 0.45), mAlpha);
    }

    // Optional highlight clipping zebra indicator
    if (uShowClipping == 1 && maxPreOetf >= 0.985) {
        float stripe = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) * 0.08 - uTime * 1.4));
        displayRgb = mix(displayRgb, vec3(0.98, 0.28, 0.18), stripe * 0.85);
    }

    // Crisp hairline split-comparison divider
    if (uSplitEnabled == 1 && abs(vUv.x - uSplitPos) < 0.0028) {
        displayRgb = vec3(0.96, 0.62, 0.04); // Amber gold divider
    }

    fragColor = vec4(displayRgb, 1.0);
}
"""
    }
}
