package com.example.gl

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.Log
import com.example.data.BokehStyle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig as KhronosEGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.roundToInt

/**
 * Parameters driving the unified Portrait Optical Bokeh GLSL ES 3.0 shader.
 */
data class BokehRenderParams(
    val apertureFStop: Float = 2.8f,       // f/1.4 .. f/16.0
    val focusX: Float = 0.5f,              // 0..1 normalized UV
    val focusY: Float = 0.45f,             // 0..1 normalized UV
    val bokehStyle: BokehStyle = BokehStyle.CIRCLE,
    val sampleCount: Int = 20,             // 20 for live preview, 64 for final capture/review/export
    val liveMaskOnly: Boolean = false,     // true in Stage A live preview (no DA3-SMALL)
    val mirrorHorizontal: Boolean = false, // true for front selfie camera
)

/**
 * Reusable cached GPU input bundle so changing Aperture, Focus Point, or Bokeh Style
 * on the post-capture review screen re-renders at 60 FPS without re-uploading or
 * re-running DA3-SMALL / ML Kit.
 */
data class BokehFrameData(
    val imageBitmap: Bitmap,
    val depthData: FloatArray? = null,
    val depthWidth: Int = 0,
    val depthHeight: Int = 0,
    val maskData: FloatArray? = null,
    val maskWidth: Int = 0,
    val maskHeight: Int = 0,
)

/**
 * Multi-Lens Optical Bokeh OpenGL ES 3.0 Renderer.
 *
 * Uses a single unified GLSL ES 3.0 fragment shader supporting:
 *  - `uImageTex`, `uDepthTex`, `uMaskTex`, `uAperture`, `uFocusPoint`,
 *    `uBokehStyle` (0=Circle, 1=Biotar, 2=Anamorphic, 3=Hexagon),
 *    and `uSampleCount` (20 live preview / 64 final capture & export).
 *  - **Hybrid Edge & Hair Fusion:** Subject stays razor-sharp when mask > 0.85,
 *    stray hair feathers smoothly over 0.15..0.85, and DA3-SMALL depth drives
 *    progressive background blur while preventing subject-to-background color bleed.
 *  - **Natural Color Preservation:** Averages raw RGB values directly with zero
 *    artificial highlight boosting or luminance clamping.
 *  - **Four Optical Lens Kernels:** Circle, ZEISS Biotar tangential swirl + cat's-eye
 *    vignetting, Anamorphic vertical 2:1 oval, and 6-blade Hexagon iris.
 */
class BokehRenderer(
    private val onRequestRender: () -> Unit = {},
) : GLSurfaceView.Renderer {

    private val tag = "BokehRenderer"

    @Volatile
    var params: BokehRenderParams = BokehRenderParams()

    @Volatile
    private var pendingImage: Bitmap? = null
    private val imageDirty = AtomicBoolean(false)

    @Volatile
    private var pendingDepth: Triple<FloatArray, Int, Int>? = null
    private val depthDirty = AtomicBoolean(false)

    @Volatile
    private var pendingMask: Triple<FloatArray, Int, Int>? = null
    private val maskDirty = AtomicBoolean(false)

    private var program = 0
    private var vao = 0
    private var vbo = 0
    private var imageTexId = 0
    private var depthTexId = 0
    private var maskTexId = 0

    private var hasImage = false
    private var hasDepth = false
    private var hasMask = false
    private var imageW = 1
    private var imageH = 1
    private var viewW = 1
    private var viewH = 1

    // Reusable direct upload buffers (avoid native churn in live loop)
    private var depthUploadBuf: ByteBuffer? = null
    private var maskUploadBuf: ByteBuffer? = null
    private var depthScratchBytes = ByteArray(0)
    private var maskScratchBytes = ByteArray(0)

    // Uniform locations
    private var uImageTex = -1
    private var uDepthTex = -1
    private var uMaskTex = -1
    private var uHasImage = -1
    private var uHasDepth = -1
    private var uHasMask = -1
    private var uLiveMaskOnly = -1
    private var uAperture = -1
    private var uFocusPoint = -1
    private var uBokehStyle = -1
    private var uSampleCount = -1
    private var uTexelSize = -1
    private var uAspectRatio = -1
    private var uCropScale = -1
    private var uMirrorX = -1

    /** Uploads and caches image, depth, and mask textures in GPU memory for instant 60 FPS editing. */
    fun submitFullFrame(frame: BokehFrameData) {
        pendingImage = frame.imageBitmap
        imageDirty.set(true)
        if (frame.depthData != null && frame.depthWidth > 0 && frame.depthHeight > 0) {
            pendingDepth = Triple(frame.depthData, frame.depthWidth, frame.depthHeight)
            depthDirty.set(true)
        }
        if (frame.maskData != null && frame.maskWidth > 0 && frame.maskHeight > 0) {
            pendingMask = Triple(frame.maskData, frame.maskWidth, frame.maskHeight)
            maskDirty.set(true)
        }
        onRequestRender()
    }

    /** Updates only the live camera RGB image (Stage A). */
    fun submitLiveImage(bitmap: Bitmap) {
        pendingImage = bitmap
        imageDirty.set(true)
        onRequestRender()
    }

    /** Updates only the live ML Kit selfie mask (Stage A). */
    fun submitLiveMask(maskData: FloatArray, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || maskData.isEmpty()) return
        pendingMask = Triple(maskData, width, height)
        maskDirty.set(true)
        onRequestRender()
    }

    /** Triggers an immediate GPU redraw with updated `params` without touching cached textures. */
    fun updateParams(next: BokehRenderParams) {
        params = next
        onRequestRender()
    }

    override fun onSurfaceCreated(gl: GL10?, config: KhronosEGLConfig?) {
        initGlObjects()
        if (pendingImage != null) imageDirty.set(true)
        if (pendingDepth != null) depthDirty.set(true)
        if (pendingMask != null) maskDirty.set(true)
    }

    private fun initGlObjects() {
        GLES30.glClearColor(0.02f, 0.02f, 0.025f, 1f)
        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) {
            Log.e(tag, "Failed to link Portrait Bokeh GLSL ES 3.0 program.")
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
        vbo = vboIds[0]
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, vb, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)

        val texIds = IntArray(3)
        GLES30.glGenTextures(3, texIds, 0)
        imageTexId = texIds[0]
        depthTexId = texIds[1]
        maskTexId = texIds[2]

        for (id in texIds) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }

        cacheUniforms()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width.coerceAtLeast(1)
        viewH = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewW, viewH)
    }

    override fun onDrawFrame(gl: GL10?) {
        drawCurrent(flipYForOffscreen = false)
    }

    private fun drawCurrent(flipYForOffscreen: Boolean) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (program == 0) return

        if (imageDirty.compareAndSet(true, false)) {
            pendingImage?.let { bmp ->
                if (!bmp.isRecycled) {
                    uploadImageTexture(bmp)
                }
            }
        }
        if (depthDirty.compareAndSet(true, false)) {
            pendingDepth?.let { (data, w, h) ->
                uploadSingleChannelR8(depthTexId, data, w, h, isDepth = true)
                hasDepth = true
            }
        }
        if (maskDirty.compareAndSet(true, false)) {
            pendingMask?.let { (data, w, h) ->
                uploadSingleChannelR8(maskTexId, data, w, h, isDepth = false)
                hasMask = true
            }
        }

        val p = params
        val imgAspect = imageW.toFloat() / imageH.coerceAtLeast(1).toFloat()
        val viewAspect = viewW.toFloat() / viewH.coerceAtLeast(1).toFloat()
        val cropX: Float
        val cropY: Float
        if (flipYForOffscreen) {
            cropX = 1f
            cropY = -1f
        } else {
            cropX = if (imgAspect > viewAspect) viewAspect / imgAspect else 1f
            cropY = if (imgAspect > viewAspect) 1f else imgAspect / viewAspect
        }

        GLES30.glUseProgram(program)
        GLES30.glBindVertexArray(vao)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, imageTexId)
        GLES30.glUniform1i(uImageTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthTexId)
        GLES30.glUniform1i(uDepthTex, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTexId)
        GLES30.glUniform1i(uMaskTex, 2)

        GLES30.glUniform1i(uHasImage, if (hasImage) 1 else 0)
        GLES30.glUniform1i(uHasDepth, if (hasDepth) 1 else 0)
        GLES30.glUniform1i(uHasMask, if (hasMask) 1 else 0)
        GLES30.glUniform1i(uLiveMaskOnly, if (p.liveMaskOnly || !hasDepth) 1 else 0)
        GLES30.glUniform1f(uAperture, p.apertureFStop.coerceIn(1.4f, 16.0f))
        GLES30.glUniform2f(uFocusPoint, p.focusX.coerceIn(0f, 1f), p.focusY.coerceIn(0f, 1f))
        GLES30.glUniform1i(uBokehStyle, p.bokehStyle.id)
        GLES30.glUniform1i(uSampleCount, p.sampleCount.coerceIn(8, 96))
        GLES30.glUniform2f(uTexelSize, 1f / imageW.coerceAtLeast(1), 1f / imageH.coerceAtLeast(1))
        GLES30.glUniform1f(uAspectRatio, imgAspect)
        GLES30.glUniform2f(uCropScale, cropX, cropY)
        GLES30.glUniform1i(uMirrorX, if (p.mirrorHorizontal) 1 else 0)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    private fun uploadImageTexture(bmp: Bitmap) {
        imageW = bmp.width.coerceAtLeast(1)
        imageH = bmp.height.coerceAtLeast(1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, imageTexId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        hasImage = true
    }

    private fun uploadSingleChannelR8(
        texId: Int,
        data: FloatArray,
        width: Int,
        height: Int,
        isDepth: Boolean,
    ) {
        val count = width * height
        if (count <= 0 || data.size < count) return

        val bytes = if (isDepth) {
            if (depthScratchBytes.size != count) depthScratchBytes = ByteArray(count)
            depthScratchBytes
        } else {
            if (maskScratchBytes.size != count) maskScratchBytes = ByteArray(count)
            maskScratchBytes
        }

        for (i in 0 until count) {
            val v = data[i].coerceIn(0f, 1f)
            bytes[i] = (v * 255f).roundToInt().coerceIn(0, 255).toByte()
        }

        var directBuf = if (isDepth) depthUploadBuf else maskUploadBuf
        if (directBuf == null || directBuf.capacity() < count) {
            directBuf = ByteBuffer.allocateDirect(count).order(ByteOrder.nativeOrder())
            if (isDepth) depthUploadBuf = directBuf else maskUploadBuf = directBuf
        }
        directBuf.clear()
        directBuf.put(bytes, 0, count)
        directBuf.flip()

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_R8,
            width,
            height,
            0,
            GLES30.GL_RED,
            GLES30.GL_UNSIGNED_BYTE,
            directBuf,
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
    }

    private fun cacheUniforms() {
        uImageTex = GLES30.glGetUniformLocation(program, "uImageTex")
        uDepthTex = GLES30.glGetUniformLocation(program, "uDepthTex")
        uMaskTex = GLES30.glGetUniformLocation(program, "uMaskTex")
        uHasImage = GLES30.glGetUniformLocation(program, "uHasImage")
        uHasDepth = GLES30.glGetUniformLocation(program, "uHasDepth")
        uHasMask = GLES30.glGetUniformLocation(program, "uHasMask")
        uLiveMaskOnly = GLES30.glGetUniformLocation(program, "uLiveMaskOnly")
        uAperture = GLES30.glGetUniformLocation(program, "uAperture")
        uFocusPoint = GLES30.glGetUniformLocation(program, "uFocusPoint")
        uBokehStyle = GLES30.glGetUniformLocation(program, "uBokehStyle")
        uSampleCount = GLES30.glGetUniformLocation(program, "uSampleCount")
        uTexelSize = GLES30.glGetUniformLocation(program, "uTexelSize")
        uAspectRatio = GLES30.glGetUniformLocation(program, "uAspectRatio")
        uCropScale = GLES30.glGetUniformLocation(program, "uCropScale")
        uMirrorX = GLES30.glGetUniformLocation(program, "uMirrorX")
    }

    fun releaseGl() {
        if (imageTexId != 0 || depthTexId != 0 || maskTexId != 0) {
            GLES30.glDeleteTextures(3, intArrayOf(imageTexId, depthTexId, maskTexId), 0)
            imageTexId = 0
            depthTexId = 0
            maskTexId = 0
        }
        if (vbo != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(vbo), 0)
            vbo = 0
        }
        if (vao != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
            vao = 0
        }
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
        hasImage = false
        hasDepth = false
        hasMask = false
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
        GLES30.glDeleteShader(vShader)
        GLES30.glDeleteShader(fShader)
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
        const val LIVE_SAMPLE_COUNT = 20
        const val CAPTURE_SAMPLE_COUNT = 96

        /**
         * Renders a high-quality 64-tap portrait bokeh frame offscreen on the GPU
         * using EGL14 pbuffer + the exact same unified GLSL ES 3.0 shader.
         */
        fun renderOffscreen(
            frame: BokehFrameData,
            params: BokehRenderParams,
        ): Bitmap {
            val w = frame.imageBitmap.width.coerceAtLeast(1)
            val h = frame.imageBitmap.height.coerceAtLeast(1)

            var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
            var context: EGLContext = EGL14.EGL_NO_CONTEXT
            var surface: EGLSurface = EGL14.EGL_NO_SURFACE
            val renderer = BokehRenderer()

            try {
                display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                check(display != EGL14.EGL_NO_DISPLAY) { "EGL display unavailable." }
                val version = IntArray(2)
                check(EGL14.eglInitialize(display, version, 0, version, 1)) { "EGL initialize failed." }

                val configAttribs = intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE,
                )
                val configs = arrayOfNulls<EGLConfig>(1)
                val numConfigs = IntArray(1)
                check(EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
                    "No matching EGL config for offscreen bokeh render."
                }
                val cfg = configs[0]!!

                val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
                context = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
                check(context != EGL14.EGL_NO_CONTEXT) { "Failed to create OpenGL ES 3.0 EGL context." }

                val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE)
                surface = EGL14.eglCreatePbufferSurface(display, cfg, pbufferAttribs, 0)
                check(surface != EGL14.EGL_NO_SURFACE) { "Failed to create EGL pbuffer surface." }

                check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent failed." }

                renderer.initGlObjects()
                renderer.viewW = w
                renderer.viewH = h
                GLES30.glViewport(0, 0, w, h)
                renderer.params = params.copy(sampleCount = CAPTURE_SAMPLE_COUNT, liveMaskOnly = false)
                renderer.submitFullFrame(frame)
                renderer.drawCurrent(flipYForOffscreen = true)
                GLES30.glFinish()

                val pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
                GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
                pixels.rewind()

                val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                out.copyPixelsFromBuffer(pixels)
                return out
            } finally {
                runCatching { renderer.releaseGl() }
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
            }
        }

        private const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aTex;

uniform vec2 uCropScale;
uniform int uMirrorX;

out vec2 vUv;

void main() {
    vec2 centered = (aTex - 0.5) * uCropScale + 0.5;
    if (uMirrorX == 1) {
        centered.x = 1.0 - centered.x;
    }
    vUv = clamp(centered, 0.0, 1.0);
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        private const val FRAGMENT_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uImageTex;
uniform sampler2D uDepthTex;
uniform sampler2D uMaskTex;

uniform int uHasImage;
uniform int uHasDepth;
uniform int uHasMask;
uniform int uLiveMaskOnly;

uniform float uAperture;     // f/1.4 .. f/16.0
uniform vec2 uFocusPoint;    // normalized focus UV
uniform int uBokehStyle;     // 0=Circle, 1=Biotar, 2=Anamorphic, 3=Hexagon
uniform int uSampleCount;    // 20 live preview, 64 final capture/export
uniform vec2 uTexelSize;     // 1/width, 1/height
uniform float uAspectRatio;  // image width / height

const float GOLDEN_ANGLE = 2.39996323;

vec3 toLinear(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(2.2));
}

vec3 toSrgb(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(1.0 / 2.2));
}

// Signed distance to a regular 6-blade aperture hexagon (<= 1.0 inside iris)
float hexMask(vec2 p) {
    vec2 q = abs(p);
    float d = max(q.x * 0.8660254 + q.y * 0.5, q.y);
    return smoothstep(1.02, 0.82, d);
}

// Computes optical Circle-of-Confusion radius in UV Y-space from f-stop (1.4..16)
float computeMaxRadiusUv(float fStop) {
    float invF = (1.4 / clamp(fStop, 1.4, 16.0));
    float strength = pow(invF, 1.15);
    return 0.028 * strength;
}

void main() {
    if (uHasImage == 0) {
        fragColor = vec4(0.03, 0.03, 0.035, 1.0);
        return;
    }

    // Raw RGB sample — zero artificial highlight boosting or luminance clamping
    vec3 sharpRgb = texture(uImageTex, vUv).rgb;

    float maxRadius = computeMaxRadiusUv(uAperture);
    if (maxRadius < 0.0005 || (uHasDepth == 0 && uHasMask == 0)) {
        fragColor = vec4(sharpRgb, 1.0);
        return;
    }

    float maskVal = (uHasMask == 1) ? texture(uMaskTex, vUv).r : 0.0;

    // Smooth RGB-edge-refined subject protection: only skip strictly interior subject pixels
    // so thin edge/hair/clothing transitions feather seamlessly with zero jagged cutout teeth.
    if (uHasMask == 1 && maskVal > 0.96) {
        fragColor = vec4(sharpRgb, 1.0);
        return;
    }

    float hairFeather = (uHasMask == 1) ? smoothstep(0.95, 0.12, maskVal) : 1.0;

    float depthBlurFactor = 1.0;
    float focusDepth = 1.0;
    if (uLiveMaskOnly == 0 && uHasDepth == 1) {
        float pxDepth = texture(uDepthTex, vUv).r;
        focusDepth = texture(uDepthTex, clamp(uFocusPoint, 0.0, 1.0)).r;
        float dist = abs(pxDepth - focusDepth);
        // Smooth optical depth-of-field falloff (avoids abrupt cardboard-cutout wall)
        depthBlurFactor = smoothstep(0.03, 0.55, dist);
    }

    float coc = maxRadius * mix(0.35, 1.0, hairFeather) * depthBlurFactor;
    if (coc < 0.0005 || hairFeather <= 0.001) {
        fragColor = vec4(sharpRgb, 1.0);
        return;
    }

    int samples = clamp(uSampleCount, 8, 96);
    float invSamples = 1.0 / float(samples);

    // Frame-center vector for ZEISS Biotar tangential swirl & cat's-eye vignetting
    vec2 fromCenter = vUv - vec2(0.5);
    float edgeDist = clamp(length(fromCenter) * 1.41421356, 0.0, 1.0);
    vec2 radialDir = (length(fromCenter) > 0.001) ? normalize(fromCenter) : vec2(1.0, 0.0);
    vec2 tangentDir = vec2(-radialDir.y, radialDir.x);

    vec3 sharpLin = toLinear(sharpRgb);
    float centerWeight = (maskVal < 0.25) ? 0.35 : 0.75;
    vec3 accumLin = sharpLin * centerWeight;
    float totalWeight = centerWeight;

    for (int i = 0; i < 96; i++) {
        if (i >= samples) break;

        float t = (float(i) + 0.5) * invSamples;
        float r = sqrt(t);
        float theta = float(i) * GOLDEN_ANGLE;
        vec2 unit = vec2(cos(theta), sin(theta)) * r;

        float kernelWeight = 1.0;
        vec2 shaped = unit;

        if (uBokehStyle == 0) {
            // 0: Circle — uniform circular disc with soft optical edge falloff
            kernelWeight = smoothstep(1.02, 0.68, r);
        } else if (uBokehStyle == 1) {
            // 1: Biotar — creamy tangential swirl + cat's-eye compression scaled by center distance
            float radComp = mix(1.0, 0.48, edgeDist * edgeDist);
            float tangStretch = mix(1.0, 1.32, edgeDist);
            float projR = dot(unit, radialDir);
            float projT = dot(unit, tangentDir);
            float swirlAngle = edgeDist * 0.40 * (projR * 0.5);
            float cs = cos(swirlAngle);
            float sn = sin(swirlAngle);
            vec2 twisted = radialDir * (projR * radComp) + tangentDir * (projT * tangStretch);
            shaped = mat2(cs, -sn, sn, cs) * twisted;

            float catEye = length(vec2(projR / radComp, projT / tangStretch));
            kernelWeight = smoothstep(1.16, 0.62, catEye);
        } else if (uBokehStyle == 2) {
            // 2: Anamorphic — vertical 2:1 oval sampling kernel for cinematic bokeh
            shaped = vec2(unit.x * 0.52, unit.y * 1.04);
            kernelWeight = smoothstep(1.02, 0.66, r);
        } else {
            // 3: Hexagon — 6-sided regular polygon mimicking a 6-blade iris
            kernelWeight = hexMask(unit);
            if (kernelWeight <= 0.001) continue;
        }

        vec2 offsetUv = vec2(shaped.x / max(uAspectRatio, 0.1), shaped.y) * coc;
        vec2 sampleUv = clamp(vUv + offsetUv, vec2(0.0), vec2(1.0));

        vec3 sRgb = texture(uImageTex, sampleUv).rgb;
        float sMask = (uHasMask == 1) ? texture(uMaskTex, sampleUv).r : 0.0;

        // Prevent sharp foreground subject color from bleeding outward into background halos
        float bgKeep = 1.0;
        if (uHasMask == 1 && maskVal < 0.45) {
            bgKeep = smoothstep(0.88, 0.32, sMask);
            // Soft RGB-similarity guard along clothing/foliage rims stops halo ghosting
            float rgbDist = length(sRgb - sharpRgb);
            bgKeep *= mix(1.0, 0.55, smoothstep(0.28, 0.65, rgbDist) * sMask);
        }

        // Depth-aware bilateral rejection when full DA3-SMALL depth map is present
        float depthWeight = 1.0;
        if (uLiveMaskOnly == 0 && uHasDepth == 1) {
            float sDepth = texture(uDepthTex, sampleUv).r;
            float closerThanFocus = smoothstep(0.18, 0.0, (sDepth - focusDepth) - 0.05);
            if (maskVal < 0.30) {
                depthWeight = mix(0.20, 1.0, closerThanFocus);
            }
        }

        float w = kernelWeight * bgKeep * depthWeight;
        if (w > 0.0001) {
            accumLin += toLinear(sRgb) * w;
            totalWeight += w;
        }
    }

    vec3 blurredRgb = toSrgb(accumLin / max(totalWeight, 0.0001));

    // Seamless transition preserving untouched subject exposure & hair detail
    float blend = clamp(hairFeather * depthBlurFactor, 0.0, 1.0);
    vec3 finalRgb = mix(sharpRgb, blurredRgb, blend);
    fragColor = vec4(finalRgb, 1.0);
}
"""
    }
}
