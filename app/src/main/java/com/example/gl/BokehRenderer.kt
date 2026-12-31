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
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Parameters driving the unified Portrait Optical Bokeh GLSL ES 3.0 shader.
 */
data class BokehRenderParams(
    val apertureFStop: Float = 2.8f,       // f/1.4 .. f/16.0
    val focusX: Float = 0.5f,              // 0..1 normalized UV
    val focusY: Float = 0.45f,             // 0..1 normalized UV
    val bokehStyle: BokehStyle = BokehStyle.CIRCLE,
    val sampleCount: Int = 36,             // 36 for live preview, 128 for final capture/review/export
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
 * Two-Pass HDR Linear Optical Bokeh OpenGL ES 3.0 Renderer.
 *
 * Pass 0 (HDR Specular Radiance Prefilter + Mipmap Pyramid):
 *  - Converts sRGB to linear and applies an inverse-tone-curve highlight energy expansion
 *    above `luma > 0.42` (restoring ~10-13x radiance to sunlit gaps in leaves, lamps, and
 *    specular glints while leaving skin tones, clothes, and shadows untouched).
 *  - Packs the refined portrait mask into alpha so Pass 1 fetches `(hdrRGB, mask)` in 1 tap.
 *  - Generates a hardware mipmap pyramid on `GL_RGBA16F` so tiny 1-2 px leaf pinpoints keep
 *    100% of their photon energy and render as solid, glowing optical orbs instead of stippled dots.
 *
 * Pass 1 (Physically-Inspired Aperture Gather + Zero-Halo Hair Compositing):
 *  - Adaptive LOD (`textureLod`) preserves tiny highlights deep in the background while
 *    dropping to `lod = 0` near the subject silhouette for crisp halo-free cutouts.
 *  - Crisp optical aperture kernels: Circle (fast-prime rim), Biotar (two-circle cat's-eye +
 *    tangential swirl + vintage soap-bubble rim), Anamorphic (2:1 vertical oval + subtle cyan
 *    specular sheen), and Hexagon (6-blade iris polygon).
 *  - Two-layer foreground-over-background alpha compositing keeps wispy hair crisp over pure
 *    blurred bokeh with zero muddy subject color bleeding outward.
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
    private var hdrProgram = 0
    private var vao = 0
    private var vbo = 0
    private var imageTexId = 0
    private var depthTexId = 0
    private var maskTexId = 0
    private var hdrTexId = 0
    private var hdrFboId = 0
    private var hdrW = 0
    private var hdrH = 0
    private var hdrReady = false
    private var hdrDirty = false
    private var hdrSupported = true
    private var maxHdrEdge = 1536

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

    // Pass 0 (HDR prefilter) uniform locations
    private var hImageTex = -1
    private var hMaskTex = -1
    private var hHasMask = -1

    // Pass 1 (bokeh gather) uniform locations
    private var uImageTex = -1
    private var uHdrTex = -1
    private var uDepthTex = -1
    private var uMaskTex = -1
    private var uHasImage = -1
    private var uHasHdr = -1
    private var uHasDepth = -1
    private var uHasMask = -1
    private var uLiveMaskOnly = -1
    private var uAperture = -1
    private var uFocusPoint = -1
    private var uBokehStyle = -1
    private var uSampleCount = -1
    private var uImageSize = -1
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
        hdrProgram = buildProgram(HDR_PREFILTER_VERT, HDR_PREFILTER_FRAG)
        hdrSupported = hdrProgram != 0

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

        val texIds = IntArray(4)
        GLES30.glGenTextures(4, texIds, 0)
        imageTexId = texIds[0]
        depthTexId = texIds[1]
        maskTexId = texIds[2]
        hdrTexId = texIds[3]

        for (i in 0..2) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[i])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }

        val fboIds = IntArray(1)
        GLES30.glGenFramebuffers(1, fboIds, 0)
        hdrFboId = fboIds[0]
        hdrW = 0
        hdrH = 0
        hdrReady = false
        hdrDirty = false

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
                    hdrDirty = true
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
                hdrDirty = true
            }
        }

        // Pass 0: Rebuild HDR-expanded RGBA16F texture + mipmap pyramid only when image or mask changed
        if (hasImage && hdrSupported && (hdrDirty || !hdrReady)) {
            buildHdrMipmapPyramid()
            hdrDirty = false
        }

        // Ensure we always render to the active surface framebuffer after Pass 0
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewW, viewH)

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

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (hdrReady) hdrTexId else imageTexId)
        GLES30.glUniform1i(uHdrTex, 3)

        GLES30.glUniform1i(uHasImage, if (hasImage) 1 else 0)
        GLES30.glUniform1i(uHasHdr, if (hdrReady) 1 else 0)
        GLES30.glUniform1i(uHasDepth, if (hasDepth) 1 else 0)
        GLES30.glUniform1i(uHasMask, if (hasMask) 1 else 0)
        GLES30.glUniform1i(uLiveMaskOnly, if (p.liveMaskOnly || !hasDepth) 1 else 0)
        GLES30.glUniform1f(uAperture, p.apertureFStop.coerceIn(1.4f, 16.0f))
        GLES30.glUniform2f(uFocusPoint, p.focusX.coerceIn(0f, 1f), p.focusY.coerceIn(0f, 1f))
        GLES30.glUniform1i(uBokehStyle, p.bokehStyle.id)
        GLES30.glUniform1i(uSampleCount, p.sampleCount.coerceIn(12, MAX_SHADER_SAMPLES))
        GLES30.glUniform2f(uImageSize, imageW.toFloat(), imageH.toFloat())
        GLES30.glUniform1f(uAspectRatio, imgAspect)
        GLES30.glUniform2f(uCropScale, cropX, cropY)
        GLES30.glUniform1i(uMirrorX, if (p.mirrorHorizontal) 1 else 0)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    private fun buildHdrMipmapPyramid() {
        val maxDim = max(imageW, imageH).coerceAtLeast(1)
        val scale = (maxHdrEdge.toFloat() / maxDim.toFloat()).coerceAtMost(1f)
        val tw = (imageW * scale).roundToInt().coerceAtLeast(16)
        val th = (imageH * scale).roundToInt().coerceAtLeast(16)

        if (tw != hdrW || th != hdrH || !hdrReady) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, hdrTexId)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D,
                0,
                GLES30.GL_RGBA16F,
                tw,
                th,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_HALF_FLOAT,
                null,
            )
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, hdrFboId)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                hdrTexId,
                0,
            )
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                Log.w(tag, "HDR RGBA16F FBO incomplete ($status); using inline HDR bokeh fallback.")
                hdrSupported = false
                hdrReady = false
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                return
            }
            hdrW = tw
            hdrH = th
        } else {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, hdrFboId)
        }

        GLES30.glViewport(0, 0, hdrW, hdrH)
        GLES30.glUseProgram(hdrProgram)
        GLES30.glBindVertexArray(vao)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, imageTexId)
        GLES30.glUniform1i(hImageTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTexId)
        GLES30.glUniform1i(hMaskTex, 1)
        GLES30.glUniform1i(hHasMask, if (hasMask) 1 else 0)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)

        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
            // Drain any stale GL error before validating mipmap generation.
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, hdrTexId)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        val err = GLES30.glGetError()
        if (err != GLES30.GL_NO_ERROR) {
            Log.w(tag, "HDR mipmap generation error ($err); falling back to inline HDR gather.")
            hdrSupported = false
            hdrReady = false
        } else {
            hdrReady = true
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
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
        if (hdrProgram != 0) {
            hImageTex = GLES30.glGetUniformLocation(hdrProgram, "uImageTex")
            hMaskTex = GLES30.glGetUniformLocation(hdrProgram, "uMaskTex")
            hHasMask = GLES30.glGetUniformLocation(hdrProgram, "uHasMask")
        }
        uImageTex = GLES30.glGetUniformLocation(program, "uImageTex")
        uHdrTex = GLES30.glGetUniformLocation(program, "uHdrTex")
        uDepthTex = GLES30.glGetUniformLocation(program, "uDepthTex")
        uMaskTex = GLES30.glGetUniformLocation(program, "uMaskTex")
        uHasImage = GLES30.glGetUniformLocation(program, "uHasImage")
        uHasHdr = GLES30.glGetUniformLocation(program, "uHasHdr")
        uHasDepth = GLES30.glGetUniformLocation(program, "uHasDepth")
        uHasMask = GLES30.glGetUniformLocation(program, "uHasMask")
        uLiveMaskOnly = GLES30.glGetUniformLocation(program, "uLiveMaskOnly")
        uAperture = GLES30.glGetUniformLocation(program, "uAperture")
        uFocusPoint = GLES30.glGetUniformLocation(program, "uFocusPoint")
        uBokehStyle = GLES30.glGetUniformLocation(program, "uBokehStyle")
        uSampleCount = GLES30.glGetUniformLocation(program, "uSampleCount")
        uImageSize = GLES30.glGetUniformLocation(program, "uImageSize")
        uAspectRatio = GLES30.glGetUniformLocation(program, "uAspectRatio")
        uCropScale = GLES30.glGetUniformLocation(program, "uCropScale")
        uMirrorX = GLES30.glGetUniformLocation(program, "uMirrorX")
    }

    fun releaseGl() {
        if (imageTexId != 0 || depthTexId != 0 || maskTexId != 0 || hdrTexId != 0) {
            GLES30.glDeleteTextures(4, intArrayOf(imageTexId, depthTexId, maskTexId, hdrTexId), 0)
            imageTexId = 0
            depthTexId = 0
            maskTexId = 0
            hdrTexId = 0
        }
        if (hdrFboId != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(hdrFboId), 0)
            hdrFboId = 0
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
        if (hdrProgram != 0) {
            GLES30.glDeleteProgram(hdrProgram)
            hdrProgram = 0
        }
        hasImage = false
        hasDepth = false
        hasMask = false
        hdrReady = false
        hdrW = 0
        hdrH = 0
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
        const val LIVE_SAMPLE_COUNT = 36
        const val CAPTURE_SAMPLE_COUNT = 128
        private const val MAX_SHADER_SAMPLES = 128

        /**
         * Renders a high-quality 128-tap HDR-mipmap optical bokeh portrait offscreen on the GPU
         * using EGL14 pbuffer + the exact same two-pass GLSL ES 3.0 shader.
         *
         * Keeps the sharp subject at full resolution (`uImageTex`) while capping the HDR gather
         * pyramid at 2048px for 4x lower VRAM and faster export with identical creamy bokeh.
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
            val renderer = BokehRenderer().apply { maxHdrEdge = 2048 }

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

        // Pass 0 vertex shader: identity mapping so hdrTexId aligns 1:1 with uImageTex & uMaskTex
        private const val HDR_PREFILTER_VERT = """#version 300 es
layout(location = 0) in vec2 aPos;
out vec2 vUv;
void main() {
    vUv = aPos * 0.5 + 0.5;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        // Pass 0 fragment shader: sRGB -> HDR Linear Radiance (restores energy in sunlit leaf pinpoints & lamps)
        private const val HDR_PREFILTER_FRAG = """#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uImageTex;
uniform sampler2D uMaskTex;
uniform int uHasMask;

vec3 srgbToLinear(vec3 c) {
    vec3 cl = clamp(c, 0.0, 1.0);
    return mix(cl / 12.92, pow((cl + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), cl));
}

vec3 expandHdrSpecular(vec3 lin) {
    float luma = dot(lin, vec3(0.2126, 0.7152, 0.0722));
    float maxC = max(lin.r, max(lin.g, lin.b));
    float peak = max(luma, maxC * 0.86);
    // Untouched below 0.42 linear (skin, foliage, clothing, shadows keep exact natural exposure)
    float t = smoothstep(0.42, 0.99, peak);
    float pinpoint = smoothstep(0.84, 1.0, peak);
    float gain = 1.0 + t * t * 6.5 + pinpoint * pinpoint * 5.0;
    return lin * gain;
}

void main() {
    vec3 rgb = texture(uImageTex, vUv).rgb;
    vec3 hdr = expandHdrSpecular(srgbToLinear(rgb));
    float mask = (uHasMask == 1) ? texture(uMaskTex, vUv).r : 0.0;
    fragColor = vec4(hdr, mask);
}
"""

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
uniform sampler2D uHdrTex;
uniform sampler2D uDepthTex;
uniform sampler2D uMaskTex;

uniform int uHasImage;
uniform int uHasHdr;
uniform int uHasDepth;
uniform int uHasMask;
uniform int uLiveMaskOnly;

uniform float uAperture;     // f/1.4 .. f/16.0
uniform vec2 uFocusPoint;    // normalized focus UV
uniform int uBokehStyle;     // 0=Circle, 1=Biotar, 2=Anamorphic, 3=Hexagon
uniform int uSampleCount;    // 36 live preview, 128 final capture/export
uniform vec2 uImageSize;     // width, height in px
uniform float uAspectRatio;  // image width / height

const float GOLDEN_ANGLE = 2.39996323;

vec3 srgbToLinear(vec3 c) {
    vec3 cl = clamp(c, 0.0, 1.0);
    return mix(cl / 12.92, pow((cl + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), cl));
}

vec3 expandHdrSpecularInline(vec3 lin) {
    float luma = dot(lin, vec3(0.2126, 0.7152, 0.0722));
    float maxC = max(lin.r, max(lin.g, lin.b));
    float peak = max(luma, maxC * 0.86);
    float t = smoothstep(0.42, 0.99, peak);
    float pinpoint = smoothstep(0.84, 1.0, peak);
    return lin * (1.0 + t * t * 6.5 + pinpoint * pinpoint * 5.0);
}

// Color-preserving soft filmic shoulder: leaves midtones untouched while smoothly
// rolling HDR bokeh orbs down into luminous [0..1] display highlights without clipping.
vec3 hdrToDisplaySrgb(vec3 hdr) {
    vec3 c = max(hdr, vec3(0.0));
    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
    if (l > 0.55) {
        float targetL = 0.55 + (l - 0.55) / (1.0 + (l - 0.55) * 0.55);
        // Very gentle path-to-white only for blazing > 1.8 specular cores
        float ptw = smoothstep(1.4, 5.5, l) * 0.22;
        c = mix(c * (targetL / max(l, 1e-4)), vec3(min(targetL, 0.99)), ptw);
    }
    vec3 cl = clamp(c, 0.0, 1.0);
    return mix(12.92 * cl, 1.055 * pow(max(cl, vec3(1e-4)), vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), cl));
}

// Signed distance to a regular 6-blade aperture hexagon (<= 1.0 inside iris)
float hexDist(vec2 p) {
    vec2 q = abs(p);
    return max(q.x * 0.8660254 + q.y * 0.5, q.y);
}

// Full-frame-inspired optical Circle-of-Confusion radius in UV Y-space
float computeMaxRadiusUv(float fStop) {
    float invF = 1.4 / clamp(fStop, 1.4, 16.0);
    float strength = pow(invF, 1.18);
    return 0.044 * strength;
}

void main() {
    if (uHasImage == 0) {
        fragColor = vec4(0.03, 0.03, 0.035, 1.0);
        return;
    }

    vec3 sharpRgb = texture(uImageTex, vUv).rgb;
    float maxRadius = computeMaxRadiusUv(uAperture);
    if (maxRadius < 0.0005 || (uHasDepth == 0 && uHasMask == 0)) {
        fragColor = vec4(sharpRgb, 1.0);
        return;
    }

    float maskVal = (uHasMask == 1) ? texture(uMaskTex, vUv).r : 0.0;

    // Strictly protect solid interior subject pixels at native sharp resolution
    if (uHasMask == 1 && maskVal > 0.97) {
        fragColor = vec4(sharpRgb, 1.0);
        return;
    }

    float depthBlurFactor = 1.0;
    float focusDepth = 1.0;
    float pxDepth = 0.0;
    if (uLiveMaskOnly == 0 && uHasDepth == 1) {
        pxDepth = texture(uDepthTex, vUv).r;
        focusDepth = texture(uDepthTex, clamp(uFocusPoint, 0.0, 1.0)).r;
        float dist = abs(pxDepth - focusDepth);
        // Smooth DSLR depth-of-field transition (wider behind focus plane)
        depthBlurFactor = smoothstep(0.04, 0.48, dist);
    }

    // Subject edge alpha for two-layer foreground-over-background hair compositing
    float subjectAlpha = (uHasMask == 1) ? smoothstep(0.06, 0.90, maskVal) : 0.0;
    float bgCoc = maxRadius * depthBlurFactor;
    if (uHasMask == 1 && maskVal > 0.06) {
        // Near hair/shoulder rims, keep background blur radius full so glowing orbs sit right behind hair
        bgCoc = max(bgCoc, maxRadius * mix(0.85, 1.0, depthBlurFactor));
    }

    if (bgCoc < 0.0005 || (subjectAlpha >= 0.995 && depthBlurFactor < 0.01)) {
        fragColor = vec4(sharpRgb, 1.0);
        return;
    }

    int samples = clamp(uSampleCount, 12, 128);
    float invSamples = 1.0 / float(samples);

    // Choose mipmap LOD matching inter-tap spacing so 1-2 px sunlit leaf pinpoints never drop out.
    // Drop smoothly to lod = 0 right near the subject edge to keep halo-free cutout boundaries.
    float cocPx = bgCoc * max(uImageSize.y, 1.0);
    float tapSpacingPx = cocPx * sqrt(3.14159265 * invSamples);
    float edgeGuard = (uHasMask == 1) ? (1.0 - smoothstep(0.0, 0.14, maskVal)) : 1.0;
    float sampleLod = (uHasHdr == 1)
        ? clamp(log2(max(1.0, tapSpacingPx * 0.78)), 0.0, 2.2) * edgeGuard
        : 0.0;

    // Frame-center geometry for ZEISS Biotar cat's-eye & tangential swirl
    vec2 fromCenter = vUv - vec2(0.5);
    float edgeDist = clamp(length(fromCenter) * 1.41421356, 0.0, 1.0);
    vec2 radialDir = (length(fromCenter) > 0.001) ? normalize(fromCenter) : vec2(1.0, 0.0);
    vec2 tangentDir = vec2(-radialDir.y, radialDir.x);

    vec3 accumHdr = vec3(0.0);
    float totalWeight = 0.0;
    vec3 rimGlow = vec3(0.0);
    float rimWeight = 0.0;

    for (int i = 0; i < 128; i++) {
        if (i >= samples) break;

        float t = (float(i) + 0.5) * invSamples;
        float r = sqrt(t);
        float theta = float(i) * GOLDEN_ANGLE;
        vec2 unit = vec2(cos(theta), sin(theta)) * r;

        float kernelWeight = 1.0;
        float rimBoost = 1.0;
        vec2 shaped = unit;

        if (uBokehStyle == 0) {
            // 0: Circle — crisp fast-prime optical disc with subtle spherical-aberration bright rim
            kernelWeight = smoothstep(1.02, 0.85, r);
            rimBoost = 1.0 + 0.18 * smoothstep(0.64, 0.90, r);
        } else if (uBokehStyle == 1) {
            // 1: Biotar — tangential swirl + true two-circle optical cat's-eye + vintage soap-bubble rim
            float catShift = edgeDist * 0.62;
            float projR = dot(unit, radialDir);
            float projT = dot(unit, tangentDir);
            // Mechanical vignetting: intersection of two offset iris circles
            vec2 c1 = vec2(projR - catShift * 0.5, projT);
            vec2 c2 = vec2(projR + catShift * 0.5, projT);
            float d1 = length(c1);
            float d2 = length(c2);
            float irisDist = max(d1, d2);
            float swirlAngle = edgeDist * 0.45 * (projR * 0.55);
            float cs = cos(swirlAngle);
            float sn = sin(swirlAngle);
            vec2 twisted = radialDir * (projR * mix(1.0, 0.82, edgeDist)) + tangentDir * (projT * mix(1.0, 1.18, edgeDist));
            shaped = mat2(cs, -sn, sn, cs) * twisted;

            kernelWeight = smoothstep(1.04, 0.86, irisDist);
            if (kernelWeight <= 0.001) continue;
            // Iconic Helios/Biotar glowing soap-bubble edge ring
            rimBoost = 1.0 + 0.42 * smoothstep(0.62, 0.92, irisDist);
        } else if (uBokehStyle == 2) {
            // 2: Anamorphic — crisp 2:1 vertical cinema oval with delicate rim
            shaped = vec2(unit.x * 0.48, unit.y * 1.08);
            kernelWeight = smoothstep(1.02, 0.85, r);
            rimBoost = 1.0 + 0.22 * smoothstep(0.64, 0.90, r);
        } else {
            // 3: Hexagon — crisp 6-blade iris polygon with subtle blade-edge ring
            float d = hexDist(unit);
            kernelWeight = smoothstep(1.01, 0.88, d);
            if (kernelWeight <= 0.001) continue;
            rimBoost = 1.0 + 0.20 * smoothstep(0.66, 0.90, d);
        }

        vec2 offsetUv = vec2(shaped.x / max(uAspectRatio, 0.1), shaped.y) * bgCoc;
        vec2 sampleUv = clamp(vUv + offsetUv, vec2(0.0), vec2(1.0));

        vec3 sHdr;
        float sMask;
        if (uHasHdr == 1) {
            vec4 tex = textureLod(uHdrTex, sampleUv, sampleLod);
            sHdr = tex.rgb;
            sMask = (uHasMask == 1) ? tex.a : 0.0;
        } else {
            sHdr = expandHdrSpecularInline(srgbToLinear(texture(uImageTex, sampleUv).rgb));
            sMask = (uHasMask == 1) ? texture(uMaskTex, sampleUv).r : 0.0;
        }

        // Strict foreground occlusion rejection: stops sharp shirt/skin/hair from bleeding halos
        float bgKeep = 1.0;
        if (uHasMask == 1 && maskVal < 0.92) {
            bgKeep = smoothstep(0.58, 0.10, sMask);
        }

        // Depth-aware bilateral guard when full depth map is present
        float depthWeight = 1.0;
        if (uLiveMaskOnly == 0 && uHasDepth == 1) {
            float sDepth = texture(uDepthTex, sampleUv).r;
            if (maskVal < 0.35) {
                float inFront = smoothstep(0.18, 0.0, (sDepth - max(pxDepth, focusDepth * 0.6)) - 0.06);
                depthWeight = mix(0.18, 1.0, inFront);
            }
        }

        float sLuma = dot(sHdr, vec3(0.2126, 0.7152, 0.0722));
        // Apply bright-rim boost predominantly to luminous orbs so midtone foliage stays silky smooth
        float orbRim = mix(1.0, rimBoost, smoothstep(0.45, 1.8, sLuma));
        float w = kernelWeight * bgKeep * depthWeight;
        if (w > 0.0001) {
            accumHdr += sHdr * (w * orbRim);
            totalWeight += w;
            // Track outer rim specular energy for ultra-subtle optical LoCA / anamorphic sheen
            if (sLuma > 1.2 && r > 0.72) {
                rimGlow += sHdr * (w * (sLuma - 1.2));
                rimWeight += w;
            }
        }
    }

    vec3 bgHdr;
    if (totalWeight > 0.001) {
        bgHdr = accumHdr / totalWeight;
        if (rimWeight > 0.001) {
            vec3 rimAvg = rimGlow / totalWeight;
            if (uBokehStyle == 2) {
                // Subtle cool-cyan cinema streak sheen on bright Anamorphic orb rims
                bgHdr += rimAvg * vec3(0.03, 0.06, 0.11);
            } else {
                // Ultra-subtle emerald/cyan longitudinal CA typical of fast behind-focus glass
                bgHdr += rimAvg * vec3(0.00, 0.025, 0.015);
            }
        }
    } else {
        bgHdr = srgbToLinear(sharpRgb);
    }

    vec3 bgRgb = hdrToDisplaySrgb(bgHdr);

    // Two-layer foreground-over-background optical composite (zero halo bleeding around hair!)
    float focusSharp = (uLiveMaskOnly == 0 && uHasDepth == 1)
        ? (1.0 - smoothstep(0.0, 0.14, depthBlurFactor))
        : 0.0;
    float sharpBlend = (uHasMask == 1) ? max(subjectAlpha, focusSharp) : focusSharp;
    vec3 finalRgb = mix(bgRgb, sharpRgb, clamp(sharpBlend, 0.0, 1.0));
    fragColor = vec4(finalRgb, 1.0);
}
"""
    }
}
