package com.example.gl

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import com.example.color.CubeLut3D
import com.example.color.CubeLutParser
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

data class LivePreviewParams(
    val gpuPreviewEnabled: Boolean = true,
    val toneMapperId: Int = 0, // 0=AgX, 2=ACES
    val lutStrength: Float = 1.0f,
    val chromaDenoiseStrength: Float = 0.0f,
    val luminanceDenoiseStrength: Float = 0.0f,
    val mirrorHorizontal: Boolean = false,
)

/**
 * Real-Time OpenGL ES 3.2 Camera2 GPU Preview Renderer.
 * Receives live camera frames as `GL_TEXTURE_EXTERNAL_OES` via `SurfaceTexture` and runs:
 *  - Optional YCbCr Chroma + Edge-Preserving Luminance denoise preview pass
 *  - Real-time AgX or ACES Filmic tone mapping
 *  - Real-time 33³ `.cube` 3D LUT trilinear grading (`GL_TEXTURE_3D`)
 * Toggling `gpuPreviewEnabled = false` bypasses grading for instant A/B inspection.
 */
class LiveCameraGlRenderer(
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit,
    private val onFrameAvailableRequest: () -> Unit,
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    private val tag = "LiveCameraGlRenderer"

    @Volatile
    var params: LivePreviewParams = LivePreviewParams()

    @Volatile
    private var pendingLut: CubeLut3D? = null
    private val lutDirty = AtomicBoolean(false)

    private var program = 0
    private var vao = 0
    private var oesTexId = 0
    private var lutTexId = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null
    private val texMatrix = FloatArray(16)
    private val frameAvailable = AtomicBoolean(false)

    private var hasLut = false
    private var lutSize = 2
    private var lutMin = floatArrayOf(0f, 0f, 0f)
    private var lutMax = floatArrayOf(1f, 1f, 1f)
    private var viewW = 1
    private var viewH = 1

    // Uniform locations
    private var uOesTex = -1
    private var uLutTex = -1
    private var uTexMatrix = -1
    private var uBypass = -1
    private var uToneMapper = -1
    private var uHasLut = -1
    private var uLutStrength = -1
    private var uLutSize = -1
    private var uLutMin = -1
    private var uLutMax = -1
    private var uChromaNr = -1
    private var uLumaNr = -1
    private var uTexelSize = -1
    private var uMirrorX = -1

    fun setCubeLut(lut: CubeLut3D?) {
        pendingLut = lut
        lutDirty.set(true)
    }

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture?) {
        frameAvailable.set(true)
        onFrameAvailableRequest()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program == 0) {
            Log.e(tag, "Failed to compile live camera GLSL shader.")
            return
        }

        val quad = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f,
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
        oesTexId = texIds[0]
        lutTexId = texIds[1]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        uploadLut(pendingLut)
        cacheUniforms()

        cameraSurfaceTexture?.release()
        val st = SurfaceTexture(oesTexId).also {
            it.setOnFrameAvailableListener(this)
        }
        cameraSurfaceTexture = st
        android.opengl.Matrix.setIdentityM(texMatrix, 0)
        onSurfaceTextureReady(st)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width.coerceAtLeast(1)
        viewH = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewW, viewH)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        if (program == 0) return

        val st = cameraSurfaceTexture
        if (st != null && frameAvailable.compareAndSet(true, false)) {
            runCatching {
                st.updateTexImage()
                st.getTransformMatrix(texMatrix)
            }
        }

        if (lutDirty.compareAndSet(true, false)) {
            uploadLut(pendingLut)
        }

        val p = params
        GLES30.glUseProgram(program)
        GLES30.glBindVertexArray(vao)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glUniform1i(uOesTex, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glUniform1i(uLutTex, 1)

        GLES30.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES30.glUniform1i(uBypass, if (p.gpuPreviewEnabled) 0 else 1)
        GLES30.glUniform1i(uToneMapper, p.toneMapperId)
        GLES30.glUniform1i(uHasLut, if (hasLut) 1 else 0)
        GLES30.glUniform1f(uLutStrength, p.lutStrength)
        GLES30.glUniform1f(uLutSize, lutSize.toFloat())
        GLES30.glUniform3fv(uLutMin, 1, lutMin, 0)
        GLES30.glUniform3fv(uLutMax, 1, lutMax, 0)
        GLES30.glUniform1f(uChromaNr, p.chromaDenoiseStrength)
        GLES30.glUniform1f(uLumaNr, p.luminanceDenoiseStrength)
        GLES30.glUniform2f(uTexelSize, 1f / viewW.toFloat(), 1f / viewH.toFloat())
        GLES30.glUniform1i(uMirrorX, if (p.mirrorHorizontal) 1 else 0)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    fun release() {
        cameraSurfaceTexture?.setOnFrameAvailableListener(null)
        cameraSurfaceTexture?.release()
        cameraSurfaceTexture = null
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
        uOesTex = GLES30.glGetUniformLocation(program, "uCameraTex")
        uLutTex = GLES30.glGetUniformLocation(program, "uCubeLutTex")
        uTexMatrix = GLES30.glGetUniformLocation(program, "uTexMatrix")
        uBypass = GLES30.glGetUniformLocation(program, "uBypass")
        uToneMapper = GLES30.glGetUniformLocation(program, "uToneMapper")
        uHasLut = GLES30.glGetUniformLocation(program, "uHasLut")
        uLutStrength = GLES30.glGetUniformLocation(program, "uLutStrength")
        uLutSize = GLES30.glGetUniformLocation(program, "uLutSize")
        uLutMin = GLES30.glGetUniformLocation(program, "uLutMin")
        uLutMax = GLES30.glGetUniformLocation(program, "uLutMax")
        uChromaNr = GLES30.glGetUniformLocation(program, "uChromaNr")
        uLumaNr = GLES30.glGetUniformLocation(program, "uLumaNr")
        uTexelSize = GLES30.glGetUniformLocation(program, "uTexelSize")
        uMirrorX = GLES30.glGetUniformLocation(program, "uMirrorX")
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
uniform mat4 uTexMatrix;
uniform int uMirrorX;
out vec2 vUv;
void main() {
    vec2 uv = aTex;
    if (uMirrorX == 1) uv.x = 1.0 - uv.x;
    vUv = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        private const val FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
precision highp sampler3D;

in vec2 vUv;
out vec4 fragColor;

uniform samplerExternalOES uCameraTex;
uniform sampler3D uCubeLutTex;

uniform int uBypass;
uniform int uToneMapper; // 0=AgX, 2=ACES
uniform int uHasLut;
uniform float uLutStrength;
uniform float uLutSize;
uniform vec3 uLutMin;
uniform vec3 uLutMax;
uniform float uChromaNr;
uniform float uLumaNr;
uniform vec2 uTexelSize;

vec3 srgbToLinear(vec3 c) {
    vec3 lo = c / 12.92;
    vec3 hi = pow((c + 0.055) / 1.055, vec3(2.4));
    return mix(lo, hi, step(vec3(0.04045), c));
}

vec3 linearToSrgb(vec3 c) {
    vec3 cl = clamp(c, 0.0, 1.0);
    vec3 lo = cl * 12.92;
    vec3 hi = 1.055 * pow(cl, vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), cl));
}

vec3 rgbToYcbcr(vec3 c) {
    float y  = dot(c, vec3(0.299, 0.587, 0.114));
    float cb = (c.b - y) * 0.564 + 0.5;
    float cr = (c.r - y) * 0.713 + 0.5;
    return vec3(y, cb, cr);
}

vec3 ycbcrToRgb(vec3 ycc) {
    float y = ycc.x;
    float cb = ycc.y - 0.5;
    float cr = ycc.z - 0.5;
    return clamp(vec3(
        y + 1.403 * cr,
        y - 0.344 * cb - 0.714 * cr,
        y + 1.773 * cb
    ), 0.0, 1.0);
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
    color = ACESIn * max(color, vec3(0.0));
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
    // Filmic AgX look: restores rich contrast & saturation while keeping mid-grey exposure balanced
    val = pow(max(val * 1.08, vec3(0.0)), vec3(1.18));
    float luma = dot(val, vec3(0.2126, 0.7152, 0.0722));
    val = max(vec3(luma) + 1.28 * (val - vec3(luma)), vec3(0.0));
    val = agxOutset * val;
    return clamp(pow(max(val, vec3(0.0)), vec3(2.2)), 0.0, 1.0);
}

void main() {
    vec3 src = texture(uCameraTex, vUv).rgb;
    if (uBypass == 1) {
        fragColor = vec4(src, 1.0);
        return;
    }

    // Fast real-time bilateral chroma / luminance denoise approximation in YCbCr
    if (uChromaNr > 0.02 || uLumaNr > 0.02) {
        vec3 c0 = rgbToYcbcr(src);
        vec2 stepUv = uTexelSize * 2.0;
        vec3 c1 = rgbToYcbcr(texture(uCameraTex, vUv + vec2( stepUv.x, 0.0)).rgb);
        vec3 c2 = rgbToYcbcr(texture(uCameraTex, vUv + vec2(-stepUv.x, 0.0)).rgb);
        vec3 c3 = rgbToYcbcr(texture(uCameraTex, vUv + vec2(0.0,  stepUv.y)).rgb);
        vec3 c4 = rgbToYcbcr(texture(uCameraTex, vUv + vec2(0.0, -stepUv.y)).rgb);

        float w1 = exp(-abs(c1.x - c0.x) * 14.0);
        float w2 = exp(-abs(c2.x - c0.x) * 14.0);
        float w3 = exp(-abs(c3.x - c0.x) * 14.0);
        float w4 = exp(-abs(c4.x - c0.x) * 14.0);
        float wSum = 1.0 + w1 + w2 + w3 + w4;

        float yAvg = (c0.x + c1.x * w1 + c2.x * w2 + c3.x * w3 + c4.x * w4) / wSum;
        vec2 uvAvg = (c0.yz + c1.yz * w1 + c2.yz * w2 + c3.yz * w3 + c4.yz * w4) / wSum;

        float yOut = mix(c0.x, yAvg, uLumaNr * 0.85);
        vec2 uvOut = mix(c0.yz, uvAvg, uChromaNr * 0.95);
        src = ycbcrToRgb(vec3(yOut, uvOut));
    }

    // Apply AgX or ACES Filmic tone mapping in linear domain
    vec3 lin = srgbToLinear(src) * 1.12;
    vec3 mappedLin = (uToneMapper == 2) ? acesFilmic(lin) : agxToneMap(lin);
    vec3 displayRgb = linearToSrgb(mappedLin);

    // Apply active 3D .cube LUT via trilinear sampler3D with half-texel inset
    if (uHasLut == 1 && uLutStrength > 0.001) {
        vec3 span = max(uLutMax - uLutMin, vec3(0.0001));
        vec3 coord = clamp((displayRgb - uLutMin) / span, 0.0, 1.0);
        float scale = (uLutSize - 1.0) / uLutSize;
        float off = 0.5 / uLutSize;
        vec3 graded = texture(uCubeLutTex, coord * scale + off).rgb;
        displayRgb = mix(displayRgb, graded, clamp(uLutStrength, 0.0, 1.0));
    }

    fragColor = vec4(displayRgb, 1.0);
}
"""
    }
}
