package com.example.video

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ultra-lightweight, zero-copy single-pass OpenGL ES 3.0 encoder bridge for
 * **ARRI LogC3 (V3, EI 800) + ARRI Wide Gamut 3 (AWG3)**.
 *
 * Runs strictly while recording on a dedicated GL `HandlerThread` (zero CPU copies,
 * zero blurs/multi-pass shaders):
 *   Camera2 `HLG10` P010 -> `SurfaceTexture` -> EGL 10-bit `RGBA1010102` (8-bit fallback)
 *   -> Single-pass GLSL (`inverseHLG -> white scale -> BT.2020->AWG3 3x3 -> LogC3`)
 *   -> `MediaCodec` `HEVCProfileMain10` input `Surface` with exact hardware timestamps.
 */
class LogC3EncoderRenderer(
    private val width: Int,
    private val height: Int,
    private val inputIsHlg10: Boolean,
    private val encoderSurface: Surface,
) {
    private val tag = "LogC3EncoderRenderer"
    private val released = AtomicBoolean(false)

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var oesTextureId: Int = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraSurface: Surface? = null

    private var programId: Int = 0
    private var uTexMatrixLoc: Int = -1
    private var uGamutMatrixLoc: Int = -1
    private var uIsHlgLoc: Int = -1
    private var uTexLoc: Int = -1
    private var quadVbo: FloatBuffer? = null
    private var uvVbo: FloatBuffer? = null
    private val texMatrix = FloatArray(16)

    @Volatile
    var isTenBitEgl: Boolean = false
        private set

    val inputCameraSurface: Surface?
        get() = cameraSurface

    /**
     * Initializes the EGL 10-bit (fallback 8-bit) context, shader program, and Camera2 input Surface.
     * Blocks briefly on a latch so Camera2 immediately receives a valid `Surface` for session setup.
     */
    fun initialize(): Boolean {
        val thread = HandlerThread("RawStackLogC3GL").also { it.start() }
        val handler = Handler(thread.looper)
        glThread = thread
        glHandler = handler

        val latch = CountDownLatch(1)
        var ok = false
        handler.post {
            ok = runCatching { initGlLocked() }
                .onFailure { err -> Log.e(tag, "LogC3 GL init failed: ${err.message}", err) }
                .getOrDefault(false)
            latch.countDown()
        }
        val finished = latch.await(3L, TimeUnit.SECONDS)
        if (!finished || !ok) {
            release()
            return false
        }
        return true
    }

    private fun initGlLocked(): Boolean {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) error("EGL_NO_DISPLAY")

        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) error("eglInitialize failed")

        // Prefer 10-bit RGBA1010102 recordable config for true 10-bit AWG3/LogC3 encoding; fall back cleanly to 8-bit
        val cfg10 = chooseConfig(tenBit = true)
        val chosenConfig = if (cfg10 != null) {
            isTenBitEgl = true
            cfg10
        } else {
            isTenBitEgl = false
            chooseConfig(tenBit = false) ?: error("No recordable EGLConfig found")
        }

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, chosenConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) error("eglCreateContext failed")

        val surfAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, chosenConfig, encoderSurface, surfAttribs, 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) error("eglCreateWindowSurface failed")

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            error("eglMakeCurrent failed")
        }

        // Create external OES texture fed directly by Camera2 HLG10 / SDR stream
        val texIds = IntArray(1)
        GLES30.glGenTextures(1, texIds, 0)
        oesTextureId = texIds[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTextureId).apply {
            setDefaultBufferSize(width, height)
            setOnFrameAvailableListener({ drawFrame() }, glHandler)
        }
        cameraSurfaceTexture = st
        cameraSurface = Surface(st)

        // Fullscreen quad buffers
        val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val uvs = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        quadVbo = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(quad)
            position(0)
        }
        uvVbo = ByteBuffer.allocateDirect(uvs.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(uvs)
            position(0)
        }

        programId = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        uTexMatrixLoc = GLES30.glGetUniformLocation(programId, "uTexMatrix")
        uGamutMatrixLoc = GLES30.glGetUniformLocation(programId, "uGamutMatrix")
        uIsHlgLoc = GLES30.glGetUniformLocation(programId, "uIsHlg")
        uTexLoc = GLES30.glGetUniformLocation(programId, "uCameraTex")

        Log.i(tag, "LogC3 AWG3 GL encoder ready (${width}x${height}, inputHlg10=$inputIsHlg10, egl10bit=$isTenBitEgl)")
        return true
    }

    private fun drawFrame() {
        if (released.get()) return
        val st = cameraSurfaceTexture ?: return
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglSurface == EGL14.EGL_NO_SURFACE) return

        runCatching {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
            val timestampNs = st.timestamp

            GLES30.glViewport(0, 0, width, height)
            GLES30.glUseProgram(programId)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
            GLES30.glUniform1i(uTexLoc, 0)
            GLES30.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
            val gamutMat = if (inputIsHlg10) {
                LogC3ColorSpace.BT2020_TO_AWG3_GL
            } else {
                LogC3ColorSpace.BT709_TO_AWG3_GL
            }
            GLES30.glUniformMatrix3fv(uGamutMatrixLoc, 1, false, gamutMat, 0)
            GLES30.glUniform1i(uIsHlgLoc, if (inputIsHlg10) 1 else 0)

            val aPos = GLES30.glGetAttribLocation(programId, "aPosition")
            val aUv = GLES30.glGetAttribLocation(programId, "aTexCoord")
            GLES30.glEnableVertexAttribArray(aPos)
            GLES30.glEnableVertexAttribArray(aUv)
            GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 0, quadVbo)
            GLES30.glVertexAttribPointer(aUv, 2, GLES30.GL_FLOAT, false, 0, uvVbo)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisableVertexAttribArray(aPos)
            GLES30.glDisableVertexAttribArray(aUv)

            if (timestampNs > 0L) {
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, timestampNs)
            }
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }.onFailure { err ->
            Log.w(tag, "LogC3 frame render error: ${err.message}")
        }
    }

    private fun chooseConfig(tenBit: Boolean): EGLConfig? {
        val bits = if (tenBit) 10 else 8
        val alphaBits = if (tenBit) 2 else 8
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, bits,
            EGL14.EGL_GREEN_SIZE, bits,
            EGL14.EGL_BLUE_SIZE, bits,
            EGL14.EGL_ALPHA_SIZE, alphaBits,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT or EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, num, 0) || num[0] <= 0) {
            return null
        }
        return configs[0]
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        val handler = glHandler
        val thread = glThread
        val cleanup = {
            runCatching { cameraSurfaceTexture?.setOnFrameAvailableListener(null) }
            runCatching { cameraSurface?.release() }
            cameraSurface = null
            runCatching { cameraSurfaceTexture?.release() }
            cameraSurfaceTexture = null

            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                if (programId != 0) {
                    runCatching { GLES30.glDeleteProgram(programId) }
                    programId = 0
                }
                if (oesTextureId != 0) {
                    runCatching { GLES30.glDeleteTextures(1, intArrayOf(oesTextureId), 0) }
                    oesTextureId = 0
                }
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                    eglSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                runCatching { EGL14.eglTerminate(eglDisplay) }
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
        }

        if (handler != null && thread?.isAlive == true) {
            val latch = CountDownLatch(1)
            handler.post {
                cleanup()
                latch.countDown()
            }
            latch.await(1500L, TimeUnit.MILLISECONDS)
        } else {
            cleanup()
        }
        runCatching { thread?.quitSafely() }
        glThread = null
        glHandler = null
    }

    private fun linkProgram(vSrc: String, fSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linked[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            error("Program link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            error("Shader compile failed: $log")
        }
        return shader
    }

    companion object {
        private const val VERTEX_SHADER = """#version 300 es
in vec2 aPosition;
in vec2 aTexCoord;
uniform mat4 uTexMatrix;
out vec2 vTexCoord;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"""

        // Single-pass: HLG/SDR inverse OETF -> white alignment -> 3x3 AWG3 wide gamut -> ARRI LogC3 (EI 800)
        private const val FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

in vec2 vTexCoord;
uniform samplerExternalOES uCameraTex;
uniform mat3 uGamutMatrix;
uniform int uIsHlg;
out vec4 fragColor;

float invHlg(float s) {
    float e = clamp(s, 0.0, 1.0);
    if (e <= 0.5) {
        return (e * e) / 3.0;
    }
    return (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;
}

float invSdr(float s) {
    float e = clamp(s, 0.0, 1.0);
    return (e < 0.081) ? (e / 4.5) : pow((e + 0.099) / 1.099, 1.0 / 0.45);
}

float encodeLogC3(float x) {
    float lx = max(x, 0.0);
    if (lx > 0.010591) {
        return clamp(0.247190 * (log(5.555556 * lx + 0.052272) / 2.302585092994046) + 0.385537, 0.0, 1.0);
    }
    return clamp(5.367655 * lx + 0.092809, 0.0, 1.0);
}

void main() {
    vec3 encoded = texture(uCameraTex, vTexCoord).rgb;
    vec3 lin;
    if (uIsHlg == 1) {
        // Align BT.2408 HLG diffuse white (E'=0.75) to scene-referred linear 1.0 (LogC3 ~0.571)
        lin = vec3(invHlg(encoded.r), invHlg(encoded.g), invHlg(encoded.b)) * 3.77416;
    } else {
        lin = vec3(invSdr(encoded.r), invSdr(encoded.g), invSdr(encoded.b));
    }
    // Transform into ARRI Wide Gamut 3 (AWG3)
    vec3 awg3 = max(uGamutMatrix * lin, vec3(0.0));
    // Encode with official ARRI LogC3 (V3, EI 800)
    vec3 logc3 = vec3(encodeLogC3(awg3.r), encodeLogC3(awg3.g), encodeLogC3(awg3.b));
    fragColor = vec4(logc3, 1.0);
}
"""
    }
}
