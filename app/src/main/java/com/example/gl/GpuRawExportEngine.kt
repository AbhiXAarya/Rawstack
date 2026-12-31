package com.example.gl

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log
import com.example.color.ColorScience
import com.example.color.CubeLut3D
import com.example.data.SensorSettings
import com.example.data.ToneMapperMode
import com.example.raw.SensorNoiseModel
import com.example.raw.StackedHdrResult
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Offscreen OpenGL ES 3.0 FP16 GPU ISP Accelerator (targets Mali-G610 MC4 on Vivo T3 / Dimensity 7200).
 *
 * Executes the full linear RAW-to-Rec.709 pipeline in hardware FP16:
 *  - Pass 0: Hamilton-Adams Laplacian-corrected Green reconstruction.
 *  - Pass 1: Color-difference (R-G, B-G) demosaic + Highlight-safe WB + Camera->Rec.709 3x3 + postRawGain.
 *  - Pass 2: Half-res (4:2:0) 3x3 Chroma Median pre-pass.
 *  - Pass 3/4: 2-scale joint-luma edge-stopping Chroma NR (step=1, step=3).
 *  - Pass 5: Full-res Anscombe VST Luma NR + Super-Res micro-detail boost + luma-aware Chroma upsample
 *            + exact gamut clamp + 1:1 Troy Sobotka AgX/ACES/Linear + Rec.709 OETF + Punchy Look
 *            + hardware-trilinear 3D .cube LUT + 2D Contrast/Saturation -> RGBA8 Bitmap.
 *
 * Returns `null` cleanly on headless JVMs or unsupported drivers so callers fall back to `LinearIspPipeline`.
 */
object GpuRawExportEngine {

    private const val TAG = "GpuRawExport"

    private const val VERT_SRC = """#version 300 es
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

    // Pass 0: Unpack 16-bit LE Bayer from RG8 + Hamilton-Adams edge-directed Green
    private const val FRAG_PASS0_GREEN = """#version 300 es
precision highp float;
uniform sampler2D uBayer;
uniform ivec2 uSize;
uniform int uCfa;
uniform vec4 uBlack;
uniform vec4 uInvSpan;
out vec4 fragColor;

float normAt(ivec2 p) {
    ivec2 cp = clamp(p, ivec2(0), uSize - ivec2(1));
    vec2 rg = texelFetch(uBayer, cp, 0).rg;
    float raw = rg.r * 255.0 + rg.g * 65280.0;
    int ch = (((cp.y & 1) << 1) | (cp.x & 1)) ^ uCfa;
    float bl = (ch == 0) ? uBlack.x : ((ch == 1) ? uBlack.y : ((ch == 2) ? uBlack.z : uBlack.w));
    float inv = (ch == 0) ? uInvSpan.x : ((ch == 1) ? uInvSpan.y : ((ch == 2) ? uInvSpan.z : uInvSpan.w));
    return max(0.0, (raw - bl) * inv);
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    int ch = (((p.y & 1) << 1) | (p.x & 1)) ^ uCfa;
    float c = normAt(p);
    float gEst = c;
    if (ch == 0 || ch == 3) {
        float gL = normAt(p + ivec2(-1, 0));
        float gR = normAt(p + ivec2( 1, 0));
        float gU = normAt(p + ivec2( 0,-1));
        float gD = normAt(p + ivec2( 0, 1));
        float cL2 = normAt(p + ivec2(-2, 0));
        float cR2 = normAt(p + ivec2( 2, 0));
        float cU2 = normAt(p + ivec2( 0,-2));
        float cD2 = normAt(p + ivec2( 0, 2));
        float dh = abs(gL - gR) + abs(2.0 * c - cL2 - cR2);
        float dv = abs(gU - gD) + abs(2.0 * c - cU2 - cD2);
        float gH = 0.5 * (gL + gR) + 0.25 * (2.0 * c - cL2 - cR2);
        float gV = 0.5 * (gU + gD) + 0.25 * (2.0 * c - cU2 - cD2);
        float wH = 1.0 / (dh * dh + 1e-5);
        float wV = 1.0 / (dv * dv + 1e-5);
        gEst = clamp((gH * wH + gV * wV) / (wH + wV), 0.0, 1.0);
    }
    fragColor = vec4(c, gEst, 0.0, 1.0);
}
"""

    // Pass 1: Color-difference (R-G, B-G) + highlight-safe WB + 3x3 Camera->Rec.709 + postRawGain -> (Y, Cb, Cr)
    private const val FRAG_PASS1_LINEAR_YCC = """#version 300 es
precision mediump float;
precision highp int;
uniform sampler2D uRG;
uniform ivec2 uSize;
uniform int uCfa;
uniform vec3 uWb;
uniform mat3 uCamTo709;
uniform float uPostRawGain;
out vec4 fragColor;

vec2 rgAt(ivec2 p) {
    return texelFetch(uRG, clamp(p, ivec2(0), uSize - ivec2(1)), 0).rg;
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    int ch = (((p.y & 1) << 1) | (p.x & 1)) ^ uCfa;
    vec2 center = rgAt(p);
    float g0 = center.g;
    float rRaw = g0;
    float bRaw = g0;
    if (ch == 0) {
        rRaw = center.r;
        vec2 a = rgAt(p + ivec2(-1,-1));
        vec2 b = rgAt(p + ivec2( 1,-1));
        vec2 c = rgAt(p + ivec2(-1, 1));
        vec2 d = rgAt(p + ivec2( 1, 1));
        float wa = max(0.05, 1.0 - abs(a.g - g0) * 8.0);
        float wb = max(0.05, 1.0 - abs(b.g - g0) * 8.0);
        float wc = max(0.05, 1.0 - abs(c.g - g0) * 8.0);
        float wd = max(0.05, 1.0 - abs(d.g - g0) * 8.0);
        float bg = ((a.r - a.g) * wa + (b.r - b.g) * wb + (c.r - c.g) * wc + (d.r - d.g) * wd) / (wa + wb + wc + wd);
        bRaw = max(0.0, g0 + bg);
    } else if (ch == 3) {
        bRaw = center.r;
        vec2 a = rgAt(p + ivec2(-1,-1));
        vec2 b = rgAt(p + ivec2( 1,-1));
        vec2 c = rgAt(p + ivec2(-1, 1));
        vec2 d = rgAt(p + ivec2( 1, 1));
        float wa = max(0.05, 1.0 - abs(a.g - g0) * 8.0);
        float wb = max(0.05, 1.0 - abs(b.g - g0) * 8.0);
        float wc = max(0.05, 1.0 - abs(c.g - g0) * 8.0);
        float wd = max(0.05, 1.0 - abs(d.g - g0) * 8.0);
        float rg = ((a.r - a.g) * wa + (b.r - b.g) * wb + (c.r - c.g) * wc + (d.r - d.g) * wd) / (wa + wb + wc + wd);
        rRaw = max(0.0, g0 + rg);
    } else if (ch == 1) {
        vec2 l = rgAt(p + ivec2(-1, 0));
        vec2 r = rgAt(p + ivec2( 1, 0));
        vec2 u = rgAt(p + ivec2( 0,-1));
        vec2 d = rgAt(p + ivec2( 0, 1));
        float wl = max(0.05, 1.0 - abs(l.g - g0) * 8.0);
        float wr = max(0.05, 1.0 - abs(r.g - g0) * 8.0);
        float wu = max(0.05, 1.0 - abs(u.g - g0) * 8.0);
        float wd = max(0.05, 1.0 - abs(d.g - g0) * 8.0);
        rRaw = max(0.0, g0 + ((l.r - l.g) * wl + (r.r - r.g) * wr) / (wl + wr));
        bRaw = max(0.0, g0 + ((u.r - u.g) * wu + (d.r - d.g) * wd) / (wu + wd));
    } else {
        vec2 l = rgAt(p + ivec2(-1, 0));
        vec2 r = rgAt(p + ivec2( 1, 0));
        vec2 u = rgAt(p + ivec2( 0,-1));
        vec2 d = rgAt(p + ivec2( 0, 1));
        float wl = max(0.05, 1.0 - abs(l.g - g0) * 8.0);
        float wr = max(0.05, 1.0 - abs(r.g - g0) * 8.0);
        float wu = max(0.05, 1.0 - abs(u.g - g0) * 8.0);
        float wd = max(0.05, 1.0 - abs(d.g - g0) * 8.0);
        bRaw = max(0.0, g0 + ((l.r - l.g) * wl + (r.r - r.g) * wr) / (wl + wr));
        rRaw = max(0.0, g0 + ((u.r - u.g) * wu + (d.r - d.g) * wd) / (wu + wd));
    }

    // 2-channel luminance-anchored highlight reconstruction (preserves sunset/sky gradients)
    float rawMax = max(rRaw, max(g0, bRaw));
    vec3 w = vec3(rRaw, g0, bRaw) * uWb;
    if (rawMax >= 0.88) {
        float rawMin = min(rRaw, min(g0, bRaw));
        float rawMid = rRaw + g0 + bRaw - rawMax - rawMin;
        float tMax = clamp((rawMax - 0.88) / 0.12, 0.0, 1.0);
        float sMax = tMax * tMax * (3.0 - 2.0 * tMax);
        float tMid = clamp((rawMid - 0.80) / 0.20, 0.0, 1.0);
        float sMid = tMid * tMid * (3.0 - 2.0 * tMid);
        float blend = sMax * (0.20 + 0.80 * sMid);
        float lumaW = dot(w, vec3(0.2126, 0.7152, 0.0722));
        float target = max(w.g, max(min(w.r, w.b), lumaW));
        w = mix(w, vec3(target), blend);
    }

    // Constant-hue luminance-preserving radial gamut compression (stops negative primary hue twists)
    vec3 lin = (uCamTo709 * w) * uPostRawGain;
    float yVal = max(0.0, dot(lin, vec3(0.2126, 0.7152, 0.0722)));
    float minC = min(lin.r, min(lin.g, lin.b));
    if (minC < 0.0) {
        if (yVal <= 1e-5) {
            lin = vec3(0.0);
        } else {
            float sc = clamp(yVal / (yVal - minC), 0.0, 1.0);
            lin = max(vec3(0.0), mix(vec3(yVal), lin, sc));
        }
    }
    fragColor = vec4(yVal, lin.b - yVal, lin.r - yVal, 1.0);
}
"""

    // Pass 2: Half-res downsample (hardware 2x2 bilinear) + register-only 3x3 Chroma Median pre-pass
    private const val FRAG_PASS2_HALF_MED = """#version 300 es
precision mediump float;
precision highp int;
uniform sampler2D uYcc;
uniform ivec2 uFullSize;
out vec4 fragColor;

vec3 fetchHalf(ivec2 hp) {
    ivec2 maxH = (uFullSize - ivec2(1)) / 2;
    ivec2 chp = clamp(hp, ivec2(0), maxH);
    highp vec2 uv = (vec2(chp * 2) + 1.0) / vec2(uFullSize);
    return texture(uYcc, uv).rgb;
}

void sort2(inout float a, inout float b) {
    float t = min(a, b);
    b = max(a, b);
    a = t;
}

float med5(float a, float b, float c, float d, float e) {
    // 5-tap cross median (7 swaps vs 19 for med9 — cuts Pass 2 ALU & memory by ~45%)
    sort2(a, b); sort2(d, e);
    sort2(a, c); sort2(b, c);
    sort2(a, d); sort2(c, d);
    sort2(b, e); sort2(b, c);
    return min(c, d);
}

void main() {
    ivec2 hp = ivec2(gl_FragCoord.xy);
    vec3 sC = fetchHalf(hp);
    vec3 sL = fetchHalf(hp + ivec2(-1,  0));
    vec3 sR = fetchHalf(hp + ivec2( 1,  0));
    vec3 sU = fetchHalf(hp + ivec2( 0, -1));
    vec3 sD = fetchHalf(hp + ivec2( 0,  1));
    float cbM = med5(sC.g, sL.g, sR.g, sU.g, sD.g);
    float crM = med5(sC.b, sL.b, sR.b, sU.b, sD.b);
    fragColor = vec4(sC.r, cbM, crM, 1.0);
}
"""

    // Pass 3/4: Unrolled branchless joint-luma edge-stopping Chroma NR on half-res (FP16 fast path on Mali-G610)
    private const val FRAG_PASS3_CHROMA_NR = """#version 300 es
precision mediump float;
precision highp int;
uniform sampler2D uHalfYcc;
uniform ivec2 uHalfSize;
uniform int uStep;
uniform float uStrength;
out vec4 fragColor;

void tap(ivec2 base, ivec2 off, ivec2 maxP, float sw, float y0, float cb0, float cr0, float lHard, float invL2, float invC2, inout float cbSum, inout float crSum, inout float wSum) {
    ivec2 np = clamp(base + off, ivec2(0), maxP);
    vec3 sn = texelFetch(uHalfYcc, np, 0).rgb;
    float dY = abs(sn.r - y0);
    float dC = abs(sn.g - cb0) + abs(sn.b - cr0);
    float wt = step(dY, lHard) * sw / (1.0 + dY * dY * invL2 + dC * dC * invC2);
    cbSum += sn.g * wt;
    crSum += sn.b * wt;
    wSum += wt;
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 maxP = uHalfSize - ivec2(1);
    vec3 c0 = texelFetch(uHalfYcc, p, 0).rgb;
    float y0 = c0.r;
    float cb0 = c0.g;
    float cr0 = c0.b;
    float lTol = 0.032 + 0.055 * max(0.0, y0);
    float lHard = lTol * 2.2;
    float invL2 = 1.0 / (lTol * lTol);
    float sigC = 0.095 + uStrength * 0.26;
    float invC2 = 1.0 / (sigC * sigC);
    float blend = clamp(uStrength * 1.15, 0.0, 1.0);

    float cbSum = cb0 * 2.0;
    float crSum = cr0 * 2.0;
    float wSum = 2.0;
    int s = uStep;
    tap(p, ivec2(-s,  0), maxP, 1.0, y0, cb0, cr0, lHard, invL2, invC2, cbSum, crSum, wSum);
    tap(p, ivec2( s,  0), maxP, 1.0, y0, cb0, cr0, lHard, invL2, invC2, cbSum, crSum, wSum);
    tap(p, ivec2( 0, -s), maxP, 1.0, y0, cb0, cr0, lHard, invL2, invC2, cbSum, crSum, wSum);
    tap(p, ivec2( 0,  s), maxP, 1.0, y0, cb0, cr0, lHard, invL2, invC2, cbSum, crSum, wSum);
    tap(p, ivec2(-s, -s), maxP, 0.7, y0, cb0, cr0, lHard, invL2, invC2, cbSum, crSum, wSum);
    tap(p, ivec2( s, -s), maxP, 0.7, y0, cb0, cr0, lHard, invL2, invC2, cbSum, crSum, wSum);
    tap(p, ivec2(-s,  s), maxP, 0.7, y0, cb0, cr0, lHard, invL2, invC2, cbSum, crSum, wSum);
    tap(p, ivec2( s,  s), maxP, 0.7, y0, cb0, cr0, lHard, invL2, invC2, cbSum, crSum, wSum);
    float invW = 1.0 / wSum;
    fragColor = vec4(y0, mix(cb0, cbSum * invW, blend), mix(cr0, crSum * invW, blend), 1.0);
}
"""

    // Shared tone mapping, sRGB transfer, filmic look, 3D LUT, 2D grade, Spektra look/grain & highp IGN dither
    private const val GLSL_COLOR_STAGE = """
const mat3 AGX_INSET = mat3(
    0.84247906, 0.04232824, 0.04237565,
    0.07843360, 0.87846864, 0.07843360,
    0.07922375, 0.07916613, 0.87914297
);
const mat3 AGX_OUTSET = mat3(
     1.19687900, -0.05289685, -0.05297163,
    -0.09802088,  1.15190313, -0.09804345,
    -0.09902974, -0.09896118,  1.15107368
);
const mat3 ACES_IN = mat3(
    0.59719, 0.07600, 0.02840,
    0.35458, 0.90834, 0.13383,
    0.04823, 0.01566, 0.83777
);
const mat3 ACES_OUT = mat3(
     1.60475, -0.10208, -0.00327,
    -0.53108,  1.10813, -0.07276,
    -0.07367, -0.00605,  1.07602
);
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

vec3 agxCurve(vec3 x) {
    vec3 x2 = x * x;
    vec3 x4 = x2 * x2;
    return 15.5 * x4 * x2 - 40.14 * x4 * x + 31.96 * x4
         - 6.868 * x2 * x + 0.4298 * x2 + 0.1191 * x - 0.00232;
}

vec3 cinemaCurve3(vec3 x) {
    return clamp((x * (1.16 * x + 0.015)) / max(vec3(1e-4), x * (x + 0.46) + 0.058), 0.0, 1.0);
}

float cinemaCurve1(float x) {
    return clamp((x * (1.16 * x + 0.015)) / max(1e-4, x * (x + 0.46) + 0.058), 0.0, 1.0);
}

vec3 naturalCurve3(vec3 x) {
    return clamp((x * (1.08 * x + 0.018)) / max(vec3(1e-4), x * (x + 0.36) + 0.070), 0.0, 1.0);
}

float naturalCurve1(float x) {
    return clamp((x * (1.08 * x + 0.018)) / max(1e-4, x * (x + 0.36) + 0.070), 0.0, 1.0);
}

vec3 vibrantCurve3(vec3 x) {
    return clamp((x * (1.12 * x + 0.012)) / max(vec3(1e-4), x * (x + 0.38) + 0.062), 0.0, 1.0);
}

float vibrantCurve1(float x) {
    return clamp((x * (1.12 * x + 0.012)) / max(1e-4, x * (x + 0.38) + 0.062), 0.0, 1.0);
}

vec3 mapTone(vec3 col) {
    vec3 c = max(vec3(0.0), col);
    if (uToneMode == 6) {
        vec3 h = max(vec3(0.0), VIBRANT_HUE * c);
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
    if (uToneMode == 5) {
        vec3 h = max(vec3(0.0), NATURAL_HUE * c);
        vec3 ins = max(vec3(0.0), NATURAL_INSET * h);
        vec3 m = naturalCurve3(ins);
        float yM = naturalCurve1(dot(ins, vec3(0.2126, 0.7152, 0.0722)));
        float t = clamp((yM - 0.65) / 0.35, 0.0, 1.0);
        m = mix(m, vec3(yM), t * t * (3.0 - 2.0 * t) * 0.35);
        return clamp(NATURAL_OUTSET * m, 0.0, 1.0);
    }
    if (uToneMode == 4) {
        vec3 h = max(vec3(0.0), CINEMA_HUE * c);
        vec3 ins = max(vec3(0.0), CINEMA_INSET * h);
        vec3 m = cinemaCurve3(ins);
        float yM = cinemaCurve1(dot(ins, vec3(0.2126, 0.7152, 0.0722)));
        float t = clamp((yM - 0.56) / 0.42, 0.0, 1.0);
        m = mix(m, vec3(yM), t * t * (3.0 - 2.0 * t) * 0.58);
        return clamp(CINEMA_OUTSET * m, 0.0, 1.0);
    }
    if (uToneMode == 1) {
        float peak = max(c.r, max(c.g, c.b));
        float lPre = dot(c, vec3(0.2126, 0.7152, 0.0722));
        float gRoll = clamp((peak - 0.75) / 1.75, 0.0, 1.0);
        c = mix(c, vec3(lPre), gRoll * gRoll * 0.18);
        vec3 ac = ACES_IN * c;
        vec3 a = ac * (ac + 0.0245786) - 0.000090537;
        vec3 b = ac * (0.983729 * ac + 0.4329510) + 0.238081;
        return clamp(ACES_OUT * (a / max(vec3(0.0001), b)), 0.0, 1.0);
    }
    if (uToneMode == 2) {
        return clamp(c, 0.0, 1.0);
    }
    vec3 agx = AGX_INSET * c;
    agx = clamp((log2(max(agx, vec3(1e-4))) - (-12.47393)) * 0.06060606, 0.0, 1.0);
    agx = agxCurve(agx);
    bool punchy = (uToneMode == 3);
    float slope = punchy ? 1.09 : 1.06;
    float pwr = punchy ? 1.24 : 1.14;
    float sat = punchy ? 1.36 : 1.26;
    agx = pow(max(vec3(0.0), agx * slope), vec3(pwr));
    float l = dot(agx, vec3(0.2126, 0.7152, 0.0722));
    float ptwT = clamp((l - 0.66) / 0.32, 0.0, 1.0);
    agx = max(vec3(0.0), vec3(l) + sat * (agx - vec3(l)));
    agx = mix(agx, vec3(l), ptwT * ptwT * (3.0 - 2.0 * ptwT) * 0.28);
    agx = AGX_OUTSET * agx;
    return pow(clamp(agx, 0.0, 1.0), vec3(2.2));
}

vec3 rec709Oetf(vec3 lin) {
    vec3 c = clamp(lin, 0.0, 1.0);
    return mix(12.92 * c, 1.055 * pow(max(c, vec3(1e-4)), vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), c));
}

vec3 finishColor(vec3 linRgb) {
    vec3 rgb = rec709Oetf(mapTone(linRgb));

    if (uToneMode != 2 && uToneMode != 5) {
        vec3 sCurve = rgb * rgb * (3.0 - 2.0 * rgb);
        rgb = mix(rgb, sCurve, 0.10);
        float mx = max(rgb.r, max(rgb.g, rgb.b));
        float mn = min(rgb.r, min(rgb.g, rgb.b));
        float sat = mx - mn;
        float skin = (rgb.r > rgb.g && rgb.g > rgb.b && (rgb.r - rgb.b) > 0.02)
            ? clamp(((rgb.r - rgb.b) - 0.02) / 0.30, 0.0, 1.0) : 0.0;
        float vGain = 1.0 + 0.20 * clamp(1.0 - sat, 0.0, 1.0) * (1.0 - 0.50 * skin);
        float lV = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
        rgb = clamp(vec3(lV) + (rgb - vec3(lV)) * vGain, 0.0, 1.0);
        rgb *= (1.0 - 0.085 * sat * sat * (1.0 - 0.55 * skin));
        float lHi = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
        float hiT = clamp((lHi - 0.80) / 0.20, 0.0, 1.0);
        rgb = clamp(mix(rgb, vec3(lHi), hiT * hiT * (3.0 - 2.0 * hiT) * 0.24), 0.0, 1.0);
    }

    if (uUseLut != 0) {
        vec3 span = max(vec3(0.0001), uLutMax - uLutMin);
        vec3 norm = clamp((rgb - uLutMin) / span, 0.0, 1.0);
        vec3 uvw = (norm * (uLutSize - 1.0) + 0.5) / uLutSize;
        vec3 graded = clamp(texture(uLut3d, uvw).rgb, 0.0, 1.0);
        rgb = mix(rgb, graded, uLutMix);
    }

    rgb = clamp((rgb - vec3(0.5)) * uContrastGain + vec3(0.5), 0.0, 1.0);
    float lC = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    rgb = clamp(vec3(lC) + (rgb - vec3(lC)) * uSatGain, 0.0, 1.0);

    if (uSpektraLookId > 0 && uSpektraLookStrength > 0.001) {
        float toe = 0.0; float shRoll = 0.0; float con = 0.0; float sat = 1.0;
        vec3 shT = vec3(0.0); vec3 hiT = vec3(0.0); bool isMono = false;
        if (uSpektraLookId == 1) {
            toe = 0.025; shRoll = 0.16; con = 0.24; sat = 0.96;
            shT = vec3(-0.025, 0.008, 0.042); hiT = vec3(0.032, 0.012, -0.024);
        } else if (uSpektraLookId == 2) {
            toe = 0.018; shRoll = 0.14; con = 0.20; sat = 1.04;
            shT = vec3(-0.010, 0.012, 0.014); hiT = vec3(0.028, 0.016, -0.018);
        } else if (uSpektraLookId == 3) {
            toe = 0.032; shRoll = 0.20; con = 0.10; sat = 0.90;
            shT = vec3(0.012, 0.008, 0.018); hiT = vec3(0.036, 0.018, -0.016);
        } else if (uSpektraLookId == 4) {
            toe = 0.005; shRoll = 0.10; con = 0.34; sat = 1.24;
            shT = vec3(-0.012, -0.004, 0.024); hiT = vec3(0.024, 0.004, -0.016);
        } else if (uSpektraLookId == 5) {
            toe = 0.000; shRoll = 0.08; con = 0.30; sat = 1.12;
            shT = vec3(-0.018, -0.002, 0.028); hiT = vec3(-0.004, 0.006, 0.018);
        } else if (uSpektraLookId == 6) {
            toe = 0.022; shRoll = 0.15; con = 0.28; sat = 1.06;
            shT = vec3(-0.036, 0.014, 0.052); hiT = vec3(0.048, 0.010, -0.028);
        } else if (uSpektraLookId == 7) {
            toe = 0.024; shRoll = 0.16; con = 0.26; sat = 0.0; isMono = true;
        }
        vec3 film = rgb;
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
        rgb = mix(rgb, film, uSpektraLookStrength);
    }

    if (uSpektraApplyGrain != 0 && uGrainIntensity > 0.001) {
        ivec2 gp = ivec2(gl_FragCoord.xy) / max(1, uGrainCell);
        float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
        float env = clamp(0.28 + 0.72 * (4.0 * luma * (1.0 - luma)), 0.0, 1.0)
                  * (1.0 - 0.55 * smoothstep(0.75, 1.0, luma));
        float delta = uGrainIntensity * 0.085 * env;
        uint hM1 = uint(gp.x) * 374761393u + uint(gp.y) * 668265263u + 0x9E3779B9u;
        hM1 = (hM1 ^ (hM1 >> 13u)) * 1274126177u; hM1 ^= (hM1 >> 16u);
        uint hM2 = hM1 * 1597334677u + 1013904223u; hM2 ^= (hM2 >> 15u);
        float nM = (float(hM1 & 0xFFFFu) + float(hM2 & 0xFFFFu)) * (1.0 / 65535.0) - 1.0;
        if (uGrainSat > 0.001) {
            uint hR1 = uint(gp.x) * 374761393u + uint(gp.y) * 668265263u + 0x85EBCA6Bu;
            hR1 = (hR1 ^ (hR1 >> 13u)) * 1274126177u; hR1 ^= (hR1 >> 16u);
            uint hR2 = hR1 * 1597334677u + 1013904223u; hR2 ^= (hR2 >> 15u);
            float nR = (float(hR1 & 0xFFFFu) + float(hR2 & 0xFFFFu)) * (1.0 / 65535.0) - 1.0;
            uint hG1 = uint(gp.x) * 374761393u + uint(gp.y) * 668265263u + 0xC2B2AE35u;
            hG1 = (hG1 ^ (hG1 >> 13u)) * 1274126177u; hG1 ^= (hG1 >> 16u);
            uint hG2 = hG1 * 1597334677u + 1013904223u; hG2 ^= (hG2 >> 15u);
            float nG = (float(hG1 & 0xFFFFu) + float(hG2 & 0xFFFFu)) * (1.0 / 65535.0) - 1.0;
            uint hB1 = uint(gp.x) * 374761393u + uint(gp.y) * 668265263u + 0x27D4EB2Fu;
            hB1 = (hB1 ^ (hB1 >> 13u)) * 1274126177u; hB1 ^= (hB1 >> 16u);
            uint hB2 = hB1 * 1597334677u + 1013904223u; hB2 ^= (hB2 >> 15u);
            float nB = (float(hB1 & 0xFFFFu) + float(hB2 & 0xFFFFu)) * (1.0 / 65535.0) - 1.0;
            rgb = clamp(rgb + mix(vec3(nM), vec3(nR, nG, nB), uGrainSat) * delta, 0.0, 1.0);
        } else {
            rgb = clamp(rgb + vec3(nM * delta), 0.0, 1.0);
        }
    }

    if (uSpektraApplyGrain == 0 || uGrainIntensity <= 0.001) {
        highp vec2 fp = gl_FragCoord.xy;
        highp float ign1 = fract(52.9829189 * fract(dot(fp, vec2(0.06711056, 0.00583715))));
        highp float ign2 = fract(52.9829189 * fract(dot(fp + vec2(17.0, 31.0), vec2(0.06711056, 0.00583715))));
        rgb = clamp(rgb + vec3(float((ign1 + ign2 - 1.0) * (1.0 / 255.0))), 0.0, 1.0);
    }

    return rgb;
}
"""

    // Pass 5: Anscombe VST Luma NR + Super-Res detail + luma-aware chroma upsample + AgX/ACES + LUT + Look
    private const val FRAG_PASS5_FINAL = """#version 300 es
precision mediump float;
precision highp int;
uniform sampler2D uYcc;
uniform sampler2D uHalfChroma;
uniform sampler3D uLut3d;
uniform ivec2 uSize;
uniform ivec2 uHalfSize;
uniform highp float uInvShot;
uniform highp float uEffShot;
uniform highp float uVstAlpha;
uniform float uLumaNr;
uniform int uChromaEnabled;
uniform float uSharpenAmt;
uniform int uToneMode; // 0=AgX, 1=ACES, 2=Linear, 3=AgX Punchy, 4=Cinema, 5=Natural (HNCS), 6=Vibrant (Fujifilm)
uniform int uUseLut;
uniform float uLutMix;
uniform float uLutSize;
uniform vec3 uLutMin;
uniform vec3 uLutMax;
uniform float uContrastGain;
uniform float uSatGain;
uniform int uSpektraLookId;
uniform float uSpektraLookStrength;
uniform int uSpektraApplyGrain;
uniform float uGrainIntensity;
uniform float uGrainSat;
uniform int uGrainCell;
out vec4 fragColor;

highp float toVst(highp float y) {
    return 2.0 * sqrt(max(0.0, y * uInvShot + uVstAlpha));
}

highp float fromVst(highp float z) {
    return max(0.0, ((z * 0.5) * (z * 0.5) - uVstAlpha) * uEffShot);
}

$GLSL_COLOR_STAGE

float lumaAt(ivec2 p) {
    return texelFetch(uYcc, clamp(p, ivec2(0), uSize - ivec2(1)), 0).r;
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec3 ycc = texelFetch(uYcc, p, 0).rgb;
    float yRef = ycc.r;
    float yOut = yRef;

    float yL = yRef; float yR = yRef; float yU = yRef; float yD = yRef;
    bool needCardinals = (uLumaNr > 0.01) || (uSharpenAmt > 0.001);
    if (needCardinals) {
        yL = lumaAt(p + ivec2(-1, 0));
        yR = lumaAt(p + ivec2( 1, 0));
        yU = lumaAt(p + ivec2( 0,-1));
        yD = lumaAt(p + ivec2( 0, 1));
    }
    if (uLumaNr > 0.01) {
        highp float z0 = toVst(yRef);
        highp float sigZ = 1.65 + uLumaNr * 1.45;
        highp float invSig2 = 1.0 / (sigZ * sigZ);
        highp float hardCut = sigZ * 2.4;
        highp float blendL = clamp(uLumaNr * 0.90, 0.0, 0.92);
        highp float sum = z0 * 2.0;
        highp float wSum = 2.0;
        highp float zn; highp float d; highp float wt;
        zn = toVst(yL); d = abs(zn - z0); wt = step(d, hardCut) / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt;
        zn = toVst(yR); d = abs(zn - z0); wt = step(d, hardCut) / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt;
        zn = toVst(yU); d = abs(zn - z0); wt = step(d, hardCut) / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt;
        zn = toVst(yD); d = abs(zn - z0); wt = step(d, hardCut) / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt;
        zn = toVst(lumaAt(p + ivec2(-1,-1))); d = abs(zn - z0); wt = step(d, hardCut) * 0.7 / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt;
        zn = toVst(lumaAt(p + ivec2( 1,-1))); d = abs(zn - z0); wt = step(d, hardCut) * 0.7 / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt;
        zn = toVst(lumaAt(p + ivec2(-1, 1))); d = abs(zn - z0); wt = step(d, hardCut) * 0.7 / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt;
        zn = toVst(lumaAt(p + ivec2( 1, 1))); d = abs(zn - z0); wt = step(d, hardCut) * 0.7 / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt;
        highp float zFlt = mix(z0, sum / wSum, blendL);
        yOut = float(fromVst(zFlt));
    }

    if (uSharpenAmt > 0.001) {
        float minY = min(yRef, min(min(yL, yR), min(yU, yD)));
        float maxY = max(yRef, max(max(yL, yR), max(yU, yD)));
        float amp = clamp(sqrt(clamp(min(minY, 1.0 - maxY) / max(maxY, 1e-3), 0.0, 1.0)), 0.0, 1.0);
        float wCas = -amp * clamp(uSharpenAmt * 0.48, 0.0, 0.18);
        float casY = (yRef + wCas * (yL + yR + yU + yD)) / (1.0 + 4.0 * wCas);
        yOut = max(0.0, yOut + (casY - yRef));
    }

    float cbOut = ycc.g;
    float crOut = ycc.b;
    if (uChromaEnabled != 0) {
        ivec2 hp0 = clamp(p / 2, ivec2(0), uHalfSize - ivec2(1));
        ivec2 hp1 = min(uHalfSize - ivec2(1), hp0 + ivec2(1));
        vec3 s00 = texelFetch(uHalfChroma, hp0, 0).rgb;
        vec3 s10 = texelFetch(uHalfChroma, ivec2(hp1.x, hp0.y), 0).rgb;
        vec3 s01 = texelFetch(uHalfChroma, ivec2(hp0.x, hp1.y), 0).rgb;
        vec3 s11 = texelFetch(uHalfChroma, hp1, 0).rgb;
        float invLTol = 1.0 / (0.030 + 0.055 * max(0.0, yRef));
        float w00 = 1.0 / (1.0 + abs(s00.r - yRef) * invLTol);
        float w10 = 1.0 / (1.0 + abs(s10.r - yRef) * invLTol);
        float w01 = 1.0 / (1.0 + abs(s01.r - yRef) * invLTol);
        float w11 = 1.0 / (1.0 + abs(s11.r - yRef) * invLTol);
        float invW = 1.0 / (w00 + w10 + w01 + w11);
        cbOut = (s00.g * w00 + s10.g * w10 + s01.g * w01 + s11.g * w11) * invW;
        crOut = (s00.b * w00 + s10.b * w10 + s01.b * w01 + s11.b * w11) * invW;
    }

    float gDelta = -(0.2972595 * crOut + 0.1009508 * cbOut);
    float lr = yOut + crOut;
    float lb = yOut + cbOut;
    float lg = yOut + gDelta;
    if (lr < 0.0 || lg < 0.0 || lb < 0.0) {
        float sc = (yOut > 1e-4) ? 1.0 : 0.0;
        if (yOut > 1e-4) {
            if (lr < 0.0 && crOut < -1e-4) sc = min(sc, -yOut / crOut);
            if (lb < 0.0 && cbOut < -1e-4) sc = min(sc, -yOut / cbOut);
            if (lg < 0.0 && gDelta < -1e-4) sc = min(sc, -yOut / gDelta);
            sc = clamp(sc, 0.0, 1.0);
        }
        cbOut *= sc;
        crOut *= sc;
        lr = max(0.0, yOut + crOut);
        lb = max(0.0, yOut + cbOut);
        lg = max(0.0, yOut - (0.2972595 * crOut + 0.1009508 * cbOut));
    }

    fragColor = vec4(finishColor(vec3(lr, lg, lb)), 1.0);
}
"""

    // Fused single-pass fast path: Bayer RG8 -> Hamilton-Adams + Highlight-safe WB + Gamut Compress
    // + Tone Map + sRGB + 3D LUT + Look/Spektra -> RGBA8 directly (eliminates ~288 MB FP16 VRAM traffic!)
    private const val FRAG_FAST_SINGLE_PASS = """#version 300 es
precision mediump float;
precision highp int;
uniform sampler2D uBayer;
uniform sampler3D uLut3d;
uniform ivec2 uSize;
uniform int uCfa;
uniform highp vec4 uBlack;
uniform highp vec4 uInvSpan;
uniform vec3 uWb;
uniform mat3 uCamTo709;
uniform float uPostRawGain;
uniform float uSharpenAmt;
uniform int uToneMode;
uniform int uUseLut;
uniform float uLutMix;
uniform float uLutSize;
uniform vec3 uLutMin;
uniform vec3 uLutMax;
uniform float uContrastGain;
uniform float uSatGain;
uniform int uSpektraLookId;
uniform float uSpektraLookStrength;
uniform int uSpektraApplyGrain;
uniform float uGrainIntensity;
uniform float uGrainSat;
uniform int uGrainCell;
out vec4 fragColor;

highp float normAt(ivec2 p) {
    ivec2 cp = clamp(p, ivec2(0), uSize - ivec2(1));
    highp vec2 rg = texelFetch(uBayer, cp, 0).rg;
    highp float raw = rg.r * 255.0 + rg.g * 65280.0;
    int ch = (((cp.y & 1) << 1) | (cp.x & 1)) ^ uCfa;
    highp float bl = (ch == 0) ? uBlack.x : ((ch == 1) ? uBlack.y : ((ch == 2) ? uBlack.z : uBlack.w));
    highp float inv = (ch == 0) ? uInvSpan.x : ((ch == 1) ? uInvSpan.y : ((ch == 2) ? uInvSpan.z : uInvSpan.w));
    return max(0.0, (raw - bl) * inv);
}

$GLSL_COLOR_STAGE

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    int ch = (((p.y & 1) << 1) | (p.x & 1)) ^ uCfa;
    float c = float(normAt(p));
    float cL = float(normAt(p + ivec2(-1, 0)));
    float cR = float(normAt(p + ivec2( 1, 0)));
    float cU = float(normAt(p + ivec2( 0,-1)));
    float cD = float(normAt(p + ivec2( 0, 1)));
    float cL2 = float(normAt(p + ivec2(-2, 0)));
    float cR2 = float(normAt(p + ivec2( 2, 0)));
    float cU2 = float(normAt(p + ivec2( 0,-2)));
    float cD2 = float(normAt(p + ivec2( 0, 2)));

    float rRaw = c;
    float g0 = c;
    float bRaw = c;
    float gL = cL; float gR = cR; float gU = cU; float gD = cD;

    if (ch == 0 || ch == 3) {
        // Variance-weighted Hamilton-Adams Green
        float dh = abs(cL - cR) + abs(2.0 * c - cL2 - cR2);
        float dv = abs(cU - cD) + abs(2.0 * c - cU2 - cD2);
        float gH = 0.5 * (cL + cR) + 0.25 * (2.0 * c - cL2 - cR2);
        float gV = 0.5 * (cU + cD) + 0.25 * (2.0 * c - cU2 - cD2);
        float wH = 1.0 / (dh * dh + 1e-5);
        float wV = 1.0 / (dv * dv + 1e-5);
        g0 = clamp((gH * wH + gV * wV) / (wH + wV), 0.0, 1.0);

        // Diagonal color-difference using already-fetched cardinal greens
        float dNW = float(normAt(p + ivec2(-1,-1)));
        float dNE = float(normAt(p + ivec2( 1,-1)));
        float dSW = float(normAt(p + ivec2(-1, 1)));
        float dSE = float(normAt(p + ivec2( 1, 1)));
        float gNW = 0.5 * (cL + cU);
        float gNE = 0.5 * (cR + cU);
        float gSW = 0.5 * (cL + cD);
        float gSE = 0.5 * (cR + cD);
        float wa = max(0.05, 1.0 - abs(gNW - g0) * 8.0);
        float wb = max(0.05, 1.0 - abs(gNE - g0) * 8.0);
        float wc = max(0.05, 1.0 - abs(gSW - g0) * 8.0);
        float wd = max(0.05, 1.0 - abs(gSE - g0) * 8.0);
        float cd = ((dNW - gNW) * wa + (dNE - gNE) * wb + (dSW - gSW) * wc + (dSE - gSE) * wd) / (wa + wb + wc + wd);
        if (ch == 0) {
            rRaw = c;
            bRaw = max(0.0, g0 + cd);
        } else {
            bRaw = c;
            rRaw = max(0.0, g0 + cd);
        }
    } else {
        // G pixel: 1D color-difference using ±2 same-channel green samples (already fetched!)
        float gAtL = 0.5 * (c + cL2);
        float gAtR = 0.5 * (c + cR2);
        float gAtU = 0.5 * (c + cU2);
        float gAtD = 0.5 * (c + cD2);
        float wl = max(0.05, 1.0 - abs(gAtL - c) * 8.0);
        float wr = max(0.05, 1.0 - abs(gAtR - c) * 8.0);
        float wu = max(0.05, 1.0 - abs(gAtU - c) * 8.0);
        float wd = max(0.05, 1.0 - abs(gAtD - c) * 8.0);
        float hCh = max(0.0, c + ((cL - gAtL) * wl + (cR - gAtR) * wr) / (wl + wr));
        float vCh = max(0.0, c + ((cU - gAtU) * wu + (cD - gAtD) * wd) / (wu + wd));
        gL = gAtL; gR = gAtR; gU = gAtU; gD = gAtD;
        if (ch == 1) { rRaw = hCh; bRaw = vCh; } else { bRaw = hCh; rRaw = vCh; }
    }

    // 2-channel luminance-anchored highlight reconstruction
    float rawMax = max(rRaw, max(g0, bRaw));
    vec3 w = vec3(rRaw, g0, bRaw) * uWb;
    if (rawMax >= 0.88) {
        float rawMin = min(rRaw, min(g0, bRaw));
        float rawMid = rRaw + g0 + bRaw - rawMax - rawMin;
        float tMax = clamp((rawMax - 0.88) / 0.12, 0.0, 1.0);
        float sMax = tMax * tMax * (3.0 - 2.0 * tMax);
        float tMid = clamp((rawMid - 0.80) / 0.20, 0.0, 1.0);
        float sMid = tMid * tMid * (3.0 - 2.0 * tMid);
        float blend = sMax * (0.20 + 0.80 * sMid);
        float lumaW = dot(w, vec3(0.2126, 0.7152, 0.0722));
        float target = max(w.g, max(min(w.r, w.b), lumaW));
        w = mix(w, vec3(target), blend);
    }

    vec3 lin = (uCamTo709 * w) * uPostRawGain;

    // Optional halo-free micro-detail boost for multi-frame shots (reuses cached green neighbors)
    if (uSharpenAmt > 0.001) {
        float gAvg = 0.25 * (gL + gR + gU + gD);
        float minG = min(g0, min(min(gL, gR), min(gU, gD)));
        float maxG = max(g0, max(max(gL, gR), max(gU, gD)));
        float amp = clamp(sqrt(clamp(min(minG, 1.0 - maxG) / max(maxG, 1e-3), 0.0, 1.0)), 0.0, 1.0);
        lin = max(vec3(0.0), lin + vec3((g0 - gAvg) * amp * clamp(uSharpenAmt * 0.65, 0.0, 0.24)));
    }

    // Constant-hue luminance-preserving radial gamut compression
    float yVal = max(0.0, dot(lin, vec3(0.2126, 0.7152, 0.0722)));
    float minC = min(lin.r, min(lin.g, lin.b));
    if (minC < 0.0) {
        if (yVal <= 1e-5) {
            lin = vec3(0.0);
        } else {
            float sc = clamp(yVal / (yVal - minC), 0.0, 1.0);
            lin = max(vec3(0.0), mix(vec3(yVal), lin, sc));
        }
    }

    fragColor = vec4(finishColor(lin), 1.0);
}
"""

    // Spektra optical pass A: 1/4-res extract packed (rgb = Glimmerglass, a = Halation)
    private const val FRAG_SPEKTRA_EXTRACT_Q = """#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uBase;
uniform int uNeedHal;
uniform int uNeedGlim;
out vec4 fragColor;
void main() {
    vec3 c = texture(uBase, vUv).rgb;
    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
    float hal = 0.0;
    if (uNeedHal != 0) {
        float spec = max(luma, c.r * 0.96);
        float mH = smoothstep(0.66, 0.98, spec);
        hal = mH * mH * (0.65 + 0.35 * c.r);
    }
    vec3 glim = vec3(0.0);
    if (uNeedGlim != 0) {
        float mG = smoothstep(0.62, 1.0, luma);
        glim = c * (mG * mG);
    }
    fragColor = vec4(glim, hal);
}
"""

    // Spektra optical pass B: separable hardware-bilinear Gaussian blur for packed (rgb=Glim, a=Hal)
    private const val FRAG_SPEKTRA_BLUR_Q = """#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uTex;
uniform vec2 uDirGlim;
uniform vec2 uDirHal;
out vec4 fragColor;
void main() {
    // 9-tap equivalent Gaussian using 5 hardware-linear taps
    vec3 g = texture(uTex, vUv).rgb * 0.227027;
    vec3 g1 = texture(uTex, vUv + uDirGlim * 1.384615).rgb + texture(uTex, vUv - uDirGlim * 1.384615).rgb;
    vec3 g2 = texture(uTex, vUv + uDirGlim * 3.230769).rgb + texture(uTex, vUv - uDirGlim * 3.230769).rgb;
    g += g1 * 0.316216 + g2 * 0.070270;

    float h = texture(uTex, vUv).a * 0.227027;
    float h1 = texture(uTex, vUv + uDirHal * 1.384615).a + texture(uTex, vUv - uDirHal * 1.384615).a;
    float h2 = texture(uTex, vUv + uDirHal * 3.230769).a + texture(uTex, vUv - uDirHal * 3.230769).a;
    h += h1 * 0.316216 + h2 * 0.070270;

    fragColor = vec4(g, h);
}
"""

    // Spektra optical pass C: 1/8-res extract Mist veil
    private const val FRAG_SPEKTRA_EXTRACT_M = """#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uBase;
out vec4 fragColor;
void main() {
    vec3 c = texture(uBase, vUv).rgb;
    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
    float m = smoothstep(0.32, 0.96, luma);
    fragColor = vec4(c * m, 1.0);
}
"""

    // Spektra optical pass D: separable hardware-bilinear Gaussian blur for Mist
    private const val FRAG_SPEKTRA_BLUR_M = """#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uTex;
uniform vec2 uDir;
out vec4 fragColor;
void main() {
    vec3 s = texture(uTex, vUv).rgb * 0.227027;
    s += (texture(uTex, vUv + uDir * 1.384615).rgb + texture(uTex, vUv - uDir * 1.384615).rgb) * 0.316216;
    s += (texture(uTex, vUv + uDir * 3.230769).rgb + texture(uTex, vUv - uDir * 3.230769).rgb) * 0.070270;
    fragColor = vec4(s, 1.0);
}
"""

    // Spektra optical pass E: composite Halation + Glimmerglass + Mist + RMS-weighted Film Grain
    private const val FRAG_SPEKTRA_COMPOSITE = """#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uBase;
uniform sampler2D uQuarter;
uniform sampler2D uEighth;
uniform float uHalGain;
uniform float uGlimGain;
uniform float uMistGain;
uniform float uMistLift;
uniform float uGrainIntensity;
uniform float uGrainSat;
uniform int uGrainCell;
out vec4 fragColor;
void main() {
    vec3 rgb = texture(uBase, vUv).rgb;
    if (uHalGain > 0.0005 || uGlimGain > 0.0005) {
        vec4 q = texture(uQuarter, vUv);
        if (uHalGain > 0.0005) {
            float hVal = q.a * uHalGain;
            vec3 hTint = clamp(vec3(hVal, hVal * 0.33, hVal * 0.06), 0.0, 1.0);
            rgb = 1.0 - (1.0 - rgb) * (1.0 - hTint);
        }
        if (uGlimGain > 0.0005) {
            vec3 gTint = clamp(q.rgb * uGlimGain * vec3(1.02, 1.0, 0.96), 0.0, 1.0);
            rgb = 1.0 - (1.0 - rgb) * (1.0 - gTint);
        }
    }
    if (uMistGain > 0.0005) {
        vec3 mTint = clamp(texture(uEighth, vUv).rgb * uMistGain, 0.0, 1.0);
        rgb = rgb * (1.0 - uMistLift) + uMistLift;
        rgb = 1.0 - (1.0 - rgb) * (1.0 - mTint);
    }
    if (uGrainIntensity > 0.001) {
        ivec2 gp = ivec2(gl_FragCoord.xy) / max(1, uGrainCell);
        float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
        float env = clamp(0.28 + 0.72 * (4.0 * luma * (1.0 - luma)), 0.0, 1.0)
                  * (1.0 - 0.55 * smoothstep(0.75, 1.0, luma));
        float delta = uGrainIntensity * 0.085 * env;
        uint hM1 = uint(gp.x) * 374761393u + uint(gp.y) * 668265263u + 0x9E3779B9u;
        hM1 = (hM1 ^ (hM1 >> 13u)) * 1274126177u; hM1 ^= (hM1 >> 16u);
        uint hM2 = hM1 * 1597334677u + 1013904223u; hM2 ^= (hM2 >> 15u);
        float nM = (float(hM1 & 0xFFFFu) + float(hM2 & 0xFFFFu)) * (1.0 / 65535.0) - 1.0;
        if (uGrainSat > 0.001) {
            uint hR1 = uint(gp.x) * 374761393u + uint(gp.y) * 668265263u + 0x85EBCA6Bu;
            hR1 = (hR1 ^ (hR1 >> 13u)) * 1274126177u; hR1 ^= (hR1 >> 16u);
            uint hR2 = hR1 * 1597334677u + 1013904223u; hR2 ^= (hR2 >> 15u);
            float nR = (float(hR1 & 0xFFFFu) + float(hR2 & 0xFFFFu)) * (1.0 / 65535.0) - 1.0;
            uint hG1 = uint(gp.x) * 374761393u + uint(gp.y) * 668265263u + 0xC2B2AE35u;
            hG1 = (hG1 ^ (hG1 >> 13u)) * 1274126177u; hG1 ^= (hG1 >> 16u);
            uint hG2 = hG1 * 1597334677u + 1013904223u; hG2 ^= (hG2 >> 15u);
            float nG = (float(hG1 & 0xFFFFu) + float(hG2 & 0xFFFFu)) * (1.0 / 65535.0) - 1.0;
            uint hB1 = uint(gp.x) * 374761393u + uint(gp.y) * 668265263u + 0x27D4EB2Fu;
            hB1 = (hB1 ^ (hB1 >> 13u)) * 1274126177u; hB1 ^= (hB1 >> 16u);
            uint hB2 = hB1 * 1597334677u + 1013904223u; hB2 ^= (hB2 >> 15u);
            float nB = (float(hB1 & 0xFFFFu) + float(hB2 & 0xFFFFu)) * (1.0 / 65535.0) - 1.0;
            rgb = clamp(rgb + mix(vec3(nM), vec3(nR, nG, nB), uGrainSat) * delta, 0.0, 1.0);
        } else {
            rgb = clamp(rgb + vec3(nM * delta), 0.0, 1.0);
        }
    }
    fragColor = vec4(rgb, 1.0);
}
"""

    private val QUAD_DATA: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f,
                ),
            )
            position(0)
        }

    private class GlExportSession {
        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        val progIds = IntArray(11) // 0..4 multi-pass ISP, 5..9 Spektra optical, 10 fused single-pass fast path
        // texIds: 0=Bayer(RG8), 1=Pass0(RG16F/RGBA16F), 2=Pass1 YCC(RGBA16F linear),
        //         3/4=Half ping-pong(RGBA16F), 5=Pass5/Fast out(RGBA8),
        //         6/7=Spektra 1/4, 8/9=Spektra 1/8, 10=Spektra out
        val texIds = IntArray(11)
        val fboIds = IntArray(10)
        val lutTexId = IntArray(1)
        var maxTexSize = 0
        var cachedW = 0
        var cachedH = 0
        var cachedMultiW = 0
        var cachedMultiH = 0
        var cachedHw = 0
        var cachedHh = 0
        var cachedSpektraW = 0
        var cachedSpektraH = 0
        var cachedQw = 0
        var cachedQh = 0
        var cachedMw = 0
        var cachedMh = 0

        var bayerBuf: ByteBuffer? = null
        var outBuf: ByteBuffer? = null
        var lutBuf: ByteBuffer? = null
        var dummyLutBuf: ByteBuffer? = null
        var uploadedLutRef: CubeLut3D? = null
        var dummyLutUploaded: Boolean = false
        var spektraProgramsReady: Boolean = false
        var spektraProgramsFailed: Boolean = false

        // Cached uniform locations per program (avoids 30+ driver string lookups per shot)
        var p0Bayer = -1; var p0Size = -1; var p0Cfa = -1; var p0Black = -1; var p0InvSpan = -1
        var p1Rg = -1; var p1Size = -1; var p1Cfa = -1; var p1Wb = -1; var p1CamTo709 = -1; var p1PostRawGain = -1
        var p2Ycc = -1; var p2FullSize = -1
        var p3HalfYcc = -1; var p3HalfSize = -1; var p3Step = -1; var p3Strength = -1
        var p4Ycc = -1; var p4HalfChroma = -1; var p4Lut3d = -1
        var p4LutSize = -1; var p4LutMin = -1; var p4LutMax = -1
        var p4Size = -1; var p4HalfSize = -1; var p4InvShot = -1; var p4EffShot = -1; var p4VstAlpha = -1
        var p4LumaNr = -1; var p4ChromaEnabled = -1; var p4SharpenAmt = -1
        var p4ToneMode = -1; var p4UseLut = -1; var p4LutMix = -1; var p4ContrastGain = -1; var p4SatGain = -1
        var p4SpektraLookId = -1; var p4SpektraLookStrength = -1
        var p4SpektraApplyGrain = -1; var p4GrainIntensity = -1; var p4GrainSat = -1; var p4GrainCell = -1
        var p5Base = -1; var p5NeedHal = -1; var p5NeedGlim = -1
        var p6Tex = -1; var p6DirGlim = -1; var p6DirHal = -1
        var p7Base = -1
        var p8Tex = -1; var p8Dir = -1
        var p9Base = -1; var p9Quarter = -1; var p9Eighth = -1
        var p9HalGain = -1; var p9GlimGain = -1; var p9MistGain = -1; var p9MistLift = -1
        var p9GrainIntensity = -1; var p9GrainSat = -1; var p9GrainCell = -1
        var pfBayer = -1; var pfLut3d = -1; var pfSize = -1; var pfCfa = -1
        var pfBlack = -1; var pfInvSpan = -1; var pfWb = -1; var pfCamTo709 = -1
        var pfPostRawGain = -1; var pfSharpenAmt = -1; var pfToneMode = -1
        var pfUseLut = -1; var pfLutMix = -1; var pfLutSize = -1; var pfLutMin = -1; var pfLutMax = -1
        var pfContrastGain = -1; var pfSatGain = -1
        var pfSpektraLookId = -1; var pfSpektraLookStrength = -1
        var pfSpektraApplyGrain = -1; var pfGrainIntensity = -1; var pfGrainSat = -1; var pfGrainCell = -1

        var initialized = false

        fun ensureContext(): Boolean {
            if (initialized && display !== EGL14.EGL_NO_DISPLAY && context !== EGL14.EGL_NO_CONTEXT) {
                return EGL14.eglGetCurrentContext() === context ||
                    EGL14.eglMakeCurrent(display, surface, surface, context)
            }
            destroy()
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display === EGL14.EGL_NO_DISPLAY) return false
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) return false

            val cfgAttribs = intArrayOf(
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numCfg = IntArray(1)
            if (!EGL14.eglChooseConfig(display, cfgAttribs, 0, configs, 0, 1, numCfg, 0) || numCfg[0] <= 0) {
                return false
            }
            val cfg = configs[0] ?: return false
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
            context = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (context === EGL14.EGL_NO_CONTEXT) return false

            val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            surface = EGL14.eglCreatePbufferSurface(display, cfg, surfAttribs, 0)
            if (surface === EGL14.EGL_NO_SURFACE) return false
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return false

            val maxTex = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            maxTexSize = maxTex[0]

            // Only compile the 5 base ISP programs eagerly; Spektra optical programs compile lazily on first use.
            progIds[0] = buildProgram(VERT_SRC, FRAG_PASS0_GREEN)
            progIds[1] = buildProgram(VERT_SRC, FRAG_PASS1_LINEAR_YCC)
            progIds[2] = buildProgram(VERT_SRC, FRAG_PASS2_HALF_MED)
            progIds[3] = buildProgram(VERT_SRC, FRAG_PASS3_CHROMA_NR)
            progIds[4] = buildProgram(VERT_SRC, FRAG_PASS5_FINAL)
            progIds[10] = buildProgram(VERT_SRC, FRAG_FAST_SINGLE_PASS) // non-fatal optional fast path
            for (i in 0..4) {
                if (progIds[i] == 0) return false
            }

            // Cache uniform locations once per EGL context lifetime
            p0Bayer = GLES30.glGetUniformLocation(progIds[0], "uBayer")
            p0Size = GLES30.glGetUniformLocation(progIds[0], "uSize")
            p0Cfa = GLES30.glGetUniformLocation(progIds[0], "uCfa")
            p0Black = GLES30.glGetUniformLocation(progIds[0], "uBlack")
            p0InvSpan = GLES30.glGetUniformLocation(progIds[0], "uInvSpan")

            p1Rg = GLES30.glGetUniformLocation(progIds[1], "uRG")
            p1Size = GLES30.glGetUniformLocation(progIds[1], "uSize")
            p1Cfa = GLES30.glGetUniformLocation(progIds[1], "uCfa")
            p1Wb = GLES30.glGetUniformLocation(progIds[1], "uWb")
            p1CamTo709 = GLES30.glGetUniformLocation(progIds[1], "uCamTo709")
            p1PostRawGain = GLES30.glGetUniformLocation(progIds[1], "uPostRawGain")

            p2Ycc = GLES30.glGetUniformLocation(progIds[2], "uYcc")
            p2FullSize = GLES30.glGetUniformLocation(progIds[2], "uFullSize")

            p3HalfYcc = GLES30.glGetUniformLocation(progIds[3], "uHalfYcc")
            p3HalfSize = GLES30.glGetUniformLocation(progIds[3], "uHalfSize")
            p3Step = GLES30.glGetUniformLocation(progIds[3], "uStep")
            p3Strength = GLES30.glGetUniformLocation(progIds[3], "uStrength")

            p4Ycc = GLES30.glGetUniformLocation(progIds[4], "uYcc")
            p4HalfChroma = GLES30.glGetUniformLocation(progIds[4], "uHalfChroma")
            p4Lut3d = GLES30.glGetUniformLocation(progIds[4], "uLut3d")
            p4LutSize = GLES30.glGetUniformLocation(progIds[4], "uLutSize")
            p4LutMin = GLES30.glGetUniformLocation(progIds[4], "uLutMin")
            p4LutMax = GLES30.glGetUniformLocation(progIds[4], "uLutMax")
            p4Size = GLES30.glGetUniformLocation(progIds[4], "uSize")
            p4HalfSize = GLES30.glGetUniformLocation(progIds[4], "uHalfSize")
            p4InvShot = GLES30.glGetUniformLocation(progIds[4], "uInvShot")
            p4EffShot = GLES30.glGetUniformLocation(progIds[4], "uEffShot")
            p4VstAlpha = GLES30.glGetUniformLocation(progIds[4], "uVstAlpha")
            p4LumaNr = GLES30.glGetUniformLocation(progIds[4], "uLumaNr")
            p4ChromaEnabled = GLES30.glGetUniformLocation(progIds[4], "uChromaEnabled")
            p4SharpenAmt = GLES30.glGetUniformLocation(progIds[4], "uSharpenAmt")
            p4ToneMode = GLES30.glGetUniformLocation(progIds[4], "uToneMode")
            p4UseLut = GLES30.glGetUniformLocation(progIds[4], "uUseLut")
            p4LutMix = GLES30.glGetUniformLocation(progIds[4], "uLutMix")
            p4ContrastGain = GLES30.glGetUniformLocation(progIds[4], "uContrastGain")
            p4SatGain = GLES30.glGetUniformLocation(progIds[4], "uSatGain")
            p4SpektraLookId = GLES30.glGetUniformLocation(progIds[4], "uSpektraLookId")
            p4SpektraLookStrength = GLES30.glGetUniformLocation(progIds[4], "uSpektraLookStrength")
            p4SpektraApplyGrain = GLES30.glGetUniformLocation(progIds[4], "uSpektraApplyGrain")
            p4GrainIntensity = GLES30.glGetUniformLocation(progIds[4], "uGrainIntensity")
            p4GrainSat = GLES30.glGetUniformLocation(progIds[4], "uGrainSat")
            p4GrainCell = GLES30.glGetUniformLocation(progIds[4], "uGrainCell")

            if (progIds[10] != 0) {
                pfBayer = GLES30.glGetUniformLocation(progIds[10], "uBayer")
                pfLut3d = GLES30.glGetUniformLocation(progIds[10], "uLut3d")
                pfSize = GLES30.glGetUniformLocation(progIds[10], "uSize")
                pfCfa = GLES30.glGetUniformLocation(progIds[10], "uCfa")
                pfBlack = GLES30.glGetUniformLocation(progIds[10], "uBlack")
                pfInvSpan = GLES30.glGetUniformLocation(progIds[10], "uInvSpan")
                pfWb = GLES30.glGetUniformLocation(progIds[10], "uWb")
                pfCamTo709 = GLES30.glGetUniformLocation(progIds[10], "uCamTo709")
                pfPostRawGain = GLES30.glGetUniformLocation(progIds[10], "uPostRawGain")
                pfSharpenAmt = GLES30.glGetUniformLocation(progIds[10], "uSharpenAmt")
                pfToneMode = GLES30.glGetUniformLocation(progIds[10], "uToneMode")
                pfUseLut = GLES30.glGetUniformLocation(progIds[10], "uUseLut")
                pfLutMix = GLES30.glGetUniformLocation(progIds[10], "uLutMix")
                pfLutSize = GLES30.glGetUniformLocation(progIds[10], "uLutSize")
                pfLutMin = GLES30.glGetUniformLocation(progIds[10], "uLutMin")
                pfLutMax = GLES30.glGetUniformLocation(progIds[10], "uLutMax")
                pfContrastGain = GLES30.glGetUniformLocation(progIds[10], "uContrastGain")
                pfSatGain = GLES30.glGetUniformLocation(progIds[10], "uSatGain")
                pfSpektraLookId = GLES30.glGetUniformLocation(progIds[10], "uSpektraLookId")
                pfSpektraLookStrength = GLES30.glGetUniformLocation(progIds[10], "uSpektraLookStrength")
                pfSpektraApplyGrain = GLES30.glGetUniformLocation(progIds[10], "uSpektraApplyGrain")
                pfGrainIntensity = GLES30.glGetUniformLocation(progIds[10], "uGrainIntensity")
                pfGrainSat = GLES30.glGetUniformLocation(progIds[10], "uGrainSat")
                pfGrainCell = GLES30.glGetUniformLocation(progIds[10], "uGrainCell")
            }

            GLES30.glGenTextures(texIds.size, texIds, 0)
            GLES30.glGenFramebuffers(fboIds.size, fboIds, 0)
            GLES30.glGenTextures(1, lutTexId, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
            dummyLutBuf = ByteBuffer.allocateDirect(4).apply { put(byteArrayOf(0, 0, 0, -1)); position(0) }
            uploadedLutRef = null
            dummyLutUploaded = false

            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)

            initialized = true
            return true
        }

        fun ensureSpektraPrograms(): Boolean {
            if (spektraProgramsReady) return true
            if (spektraProgramsFailed) return false
            progIds[5] = buildProgram(VERT_SRC, FRAG_SPEKTRA_EXTRACT_Q)
            progIds[6] = buildProgram(VERT_SRC, FRAG_SPEKTRA_BLUR_Q)
            progIds[7] = buildProgram(VERT_SRC, FRAG_SPEKTRA_EXTRACT_M)
            progIds[8] = buildProgram(VERT_SRC, FRAG_SPEKTRA_BLUR_M)
            progIds[9] = buildProgram(VERT_SRC, FRAG_SPEKTRA_COMPOSITE)
            for (i in 5..9) {
                if (progIds[i] == 0) {
                    spektraProgramsFailed = true
                    for (j in 5..9) {
                        if (progIds[j] != 0) {
                            GLES30.glDeleteProgram(progIds[j])
                            progIds[j] = 0
                        }
                    }
                    return false
                }
            }
            p5Base = GLES30.glGetUniformLocation(progIds[5], "uBase")
            p5NeedHal = GLES30.glGetUniformLocation(progIds[5], "uNeedHal")
            p5NeedGlim = GLES30.glGetUniformLocation(progIds[5], "uNeedGlim")
            p6Tex = GLES30.glGetUniformLocation(progIds[6], "uTex")
            p6DirGlim = GLES30.glGetUniformLocation(progIds[6], "uDirGlim")
            p6DirHal = GLES30.glGetUniformLocation(progIds[6], "uDirHal")
            p7Base = GLES30.glGetUniformLocation(progIds[7], "uBase")
            p8Tex = GLES30.glGetUniformLocation(progIds[8], "uTex")
            p8Dir = GLES30.glGetUniformLocation(progIds[8], "uDir")
            p9Base = GLES30.glGetUniformLocation(progIds[9], "uBase")
            p9Quarter = GLES30.glGetUniformLocation(progIds[9], "uQuarter")
            p9Eighth = GLES30.glGetUniformLocation(progIds[9], "uEighth")
            p9HalGain = GLES30.glGetUniformLocation(progIds[9], "uHalGain")
            p9GlimGain = GLES30.glGetUniformLocation(progIds[9], "uGlimGain")
            p9MistGain = GLES30.glGetUniformLocation(progIds[9], "uMistGain")
            p9MistLift = GLES30.glGetUniformLocation(progIds[9], "uMistLift")
            p9GrainIntensity = GLES30.glGetUniformLocation(progIds[9], "uGrainIntensity")
            p9GrainSat = GLES30.glGetUniformLocation(progIds[9], "uGrainSat")
            p9GrainCell = GLES30.glGetUniformLocation(progIds[9], "uGrainCell")
            spektraProgramsReady = true
            return true
        }

        fun ensureBaseTargets(w: Int, h: Int): Boolean {
            if (cachedW == w && cachedH == h) return true

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG8, w, h, 0, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, null)

            val outTex = setupFboTex(texIds[5], fboIds[4], w, h, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, linearFilter = true)
            if (outTex == 0) {
                cachedW = 0
                cachedH = 0
                return false
            }

            cachedW = w
            cachedH = h
            return true
        }

        fun ensureMultiPassTargets(w: Int, h: Int): Boolean {
            if (cachedMultiW == w && cachedMultiH == h) return true
            val hw = (w + 1) / 2
            val hh = (h + 1) / 2

            // Prefer RG16F for Pass 0 -> Pass 1 (halves memory & bandwidth vs RGBA16F); fallback if unsupported
            val rgTex = setupFboTex(texIds[1], fboIds[0], w, h, GLES30.GL_RG16F, GLES30.GL_RG, GLES30.GL_HALF_FLOAT)
                .let { if (it != 0) it else setupFboTex(texIds[1], fboIds[0], w, h, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT) }
            // GL_LINEAR on YCC enables single-tap hardware 2x2 box downsample in Pass 2 (Pass 5 uses texelFetch)
            val yccTex = setupFboTex(texIds[2], fboIds[1], w, h, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, linearFilter = true)
            val halfATex = setupFboTex(texIds[3], fboIds[2], hw, hh, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
            val halfBTex = setupFboTex(texIds[4], fboIds[3], hw, hh, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
            if (rgTex == 0 || yccTex == 0 || halfATex == 0 || halfBTex == 0) {
                cachedMultiW = 0
                cachedMultiH = 0
                return false
            }

            cachedMultiW = w
            cachedMultiH = h
            cachedHw = hw
            cachedHh = hh
            return true
        }

        fun ensureSpektraTargets(w: Int, h: Int): Boolean {
            if (cachedSpektraW == w && cachedSpektraH == h) return true
            val qw = (w / 4).coerceAtLeast(4)
            val qh = (h / 4).coerceAtLeast(4)
            val mw = (w / 8).coerceAtLeast(4)
            val mh = (h / 8).coerceAtLeast(4)
            val qa = setupFboTex(texIds[6], fboIds[5], qw, qh, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, linearFilter = true)
            val qb = setupFboTex(texIds[7], fboIds[6], qw, qh, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, linearFilter = true)
            val ma = setupFboTex(texIds[8], fboIds[7], mw, mh, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, linearFilter = true)
            val mb = setupFboTex(texIds[9], fboIds[8], mw, mh, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, linearFilter = true)
            val spOut = setupFboTex(texIds[10], fboIds[9], w, h, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, linearFilter = false)
            if (qa == 0 || qb == 0 || ma == 0 || mb == 0 || spOut == 0) {
                cachedSpektraW = 0
                cachedSpektraH = 0
                return false
            }
            cachedSpektraW = w
            cachedSpektraH = h
            cachedQw = qw
            cachedQh = qh
            cachedMw = mw
            cachedMh = mh
            return true
        }

        fun ensureBayerBuf(byteCount: Int): ByteBuffer {
            val cur = bayerBuf
            if (cur != null && cur.capacity() >= byteCount) {
                cur.clear()
                cur.limit(byteCount)
                return cur
            }
            return ByteBuffer.allocateDirect(byteCount).order(ByteOrder.LITTLE_ENDIAN).also { bayerBuf = it }
        }

        fun ensureOutBuf(byteCount: Int): ByteBuffer {
            val cur = outBuf
            if (cur != null && cur.capacity() >= byteCount) {
                cur.clear()
                cur.limit(byteCount)
                return cur
            }
            return ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder()).also { outBuf = it }
        }

        fun ensureLutBuf(byteCount: Int): ByteBuffer {
            val cur = lutBuf
            if (cur != null && cur.capacity() >= byteCount) {
                cur.clear()
                cur.limit(byteCount)
                return cur
            }
            return ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder()).also { lutBuf = it }
        }

        fun destroy() {
            if (display !== EGL14.EGL_NO_DISPLAY && context !== EGL14.EGL_NO_CONTEXT) {
                runCatching {
                    EGL14.eglMakeCurrent(display, surface, surface, context)
                    if (lutTexId[0] != 0) GLES30.glDeleteTextures(1, lutTexId, 0)
                    if (texIds.any { it != 0 }) GLES30.glDeleteTextures(texIds.size, texIds, 0)
                    if (fboIds.any { it != 0 }) GLES30.glDeleteFramebuffers(fboIds.size, fboIds, 0)
                    for (i in progIds.indices) {
                        if (progIds[i] != 0) {
                            GLES30.glDeleteProgram(progIds[i])
                            progIds[i] = 0
                        }
                    }
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
            }
            if (surface !== EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(display, surface) }
            if (context !== EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(display, context) }
            if (display !== EGL14.EGL_NO_DISPLAY) runCatching { EGL14.eglTerminate(display) }
            display = EGL14.EGL_NO_DISPLAY
            context = EGL14.EGL_NO_CONTEXT
            surface = EGL14.EGL_NO_SURFACE
            lutTexId[0] = 0
            texIds.fill(0)
            fboIds.fill(0)
            cachedW = 0
            cachedH = 0
            cachedMultiW = 0
            cachedMultiH = 0
            cachedHw = 0
            cachedHh = 0
            cachedSpektraW = 0
            cachedSpektraH = 0
            cachedQw = 0
            cachedQh = 0
            cachedMw = 0
            cachedMh = 0
            maxTexSize = 0
            uploadedLutRef = null
            dummyLutUploaded = false
            spektraProgramsReady = false
            spektraProgramsFailed = false
            initialized = false
        }
    }

    // Dedicated single-thread executor keeps EGL context permanently bound to one thread
    // (safe across Mali/Adreno drivers and avoids context create/compile overhead per shot).
    private val glExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "RawStack-GpuExport").apply { isDaemon = true }
    }
    private val session = GlExportSession()

    fun release() {
        runCatching {
            glExecutor.submit { session.destroy() }.get(2, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    @Volatile
    var lastAppliedSpektra: Boolean = false
        private set

    @Volatile
    var lastRenderRetried: Boolean = false
        private set

    @Volatile
    var lastRenderPath: String = "GPU"
        private set

    @Volatile
    var lastTimingSummary: String = ""
        private set

    private val activeExports = java.util.concurrent.atomic.AtomicInteger(0)

    val isRendering: Boolean
        get() = activeExports.get() > 0

    fun renderFullRes(
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
        reuseBitmap: Bitmap? = null,
    ): Bitmap? {
        lastAppliedSpektra = false
        lastRenderRetried = false
        val w = stacked.bayerWidth
        val h = stacked.bayerHeight
        val bayer = stacked.bayer12Bit
        if (w < 8 || h < 8 || bayer.size < w * h) return null

        activeExports.incrementAndGet()
        return try {
            glExecutor.submit<Bitmap?> {
                renderOnGlThread(stacked, settings, activeLut, isRetry = false, reuseBitmap = reuseBitmap) ?: run {
                    // Retry once with a fresh EGL context in case of context loss / resize quirk
                    lastRenderRetried = true
                    session.destroy()
                    renderOnGlThread(stacked, settings, activeLut, isRetry = true, reuseBitmap = reuseBitmap)
                }
            }.get()
        } catch (t: Throwable) {
            Log.w(TAG, "GPU raw export unavailable (${t.javaClass.simpleName}: ${t.message}), using CPU ISP")
            null
        } finally {
            activeExports.decrementAndGet()
        }
    }

    private fun renderOnGlThread(
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
        isRetry: Boolean,
        reuseBitmap: Bitmap?,
    ): Bitmap? {
        val w = stacked.bayerWidth
        val h = stacked.bayerHeight
        val bayer = stacked.bayer12Bit

        return try {
            val tStart = System.nanoTime()
            if (!session.ensureContext()) return null
            if (max(w, h) > session.maxTexSize) return null
            if (!session.ensureBaseTargets(w, h)) return null
            // Use 4-byte row alignment for even Bayer widths to hit driver DMA/NEON fast paths
            val align = if ((w and 1) == 0) 4 else 1
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, align)
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, align)
            // Drain any stale GL error flags before recording this render
            var drain = 0
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR && drain++ < 8) { /* noop */ }
            val tCtx = System.nanoTime()

            // Upload raw 16-bit LE Bayer into pre-allocated GL_RG8 texture via glTexSubImage2D
            val bayerBuf = session.ensureBayerBuf(w * h * 2)
            bayerBuf.asShortBuffer().put(bayer, 0, w * h)
            bayerBuf.position(0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[0])
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, bayerBuf)

            // Upload 3D LUT (or 1x1 dummy) only when changed; strictly bypass LUT during Spektra
            val spektraOn = com.example.raw.SpektraEffectsProcessor.isActive(settings)
            val effectiveLut = if (spektraOn) null else activeLut
            val lutMix = settings.lutStrength.coerceIn(0f, 1f)
            val useLut = effectiveLut != null && lutMix > 0.001f
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, session.lutTexId[0])
            if (useLut && effectiveLut != null) {
                if (session.uploadedLutRef !== effectiveLut) {
                    val n = effectiveLut.size
                    val lutData = effectiveLut.rgbaFloatData
                    val byteCount = n * n * n * 4
                    val lutBytes = session.ensureLutBuf(byteCount)
                    for (i in 0 until byteCount) {
                        lutBytes.put((lutData[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
                    }
                    lutBytes.position(0)
                    GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, n, n, n, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, lutBytes)
                    session.uploadedLutRef = effectiveLut
                    session.dummyLutUploaded = false
                }
            } else if (!session.dummyLutUploaded) {
                val dummy = session.dummyLutBuf ?: ByteBuffer.allocateDirect(4).apply {
                    put(byteArrayOf(0, 0, 0, -1))
                    position(0)
                }.also { session.dummyLutBuf = it }
                dummy.position(0)
                GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, 1, 1, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, dummy)
                session.uploadedLutRef = null
                session.dummyLutUploaded = true
            }
            val tUpload = System.nanoTime()

            // Prepare uniforms matching LinearIspPipeline 1:1
            val meta = stacked.metadata
            val cfa = meta.cfaPattern and 3
            val bl = meta.blackLevel
            val wl = meta.whiteLevel
            val wb = ColorScience.safeWbGainsFromNeutral(meta.asShotNeutral)
            val mRow = ColorScience.buildUniversalCameraToRec709Matrix(
                colorMatrix1 = meta.colorMatrix1,
                colorMatrix2 = meta.colorMatrix2,
                forwardMatrix1 = meta.forwardMatrix1,
                forwardMatrix2 = meta.forwardMatrix2,
                illuminant1 = meta.calibrationIlluminant1,
                illuminant2 = meta.calibrationIlluminant2,
                wbGains = wb,
            )
            val mCol = floatArrayOf(
                mRow[0], mRow[3], mRow[6],
                mRow[1], mRow[4], mRow[7],
                mRow[2], mRow[5], mRow[8],
            )
            val postRawGain = (meta.postRawSensitivityBoost / 100f).coerceIn(1.0f, 4.0f)
            val noiseModel = meta.noiseModel ?: SensorNoiseModel.forIsoFallback(meta.iso)
            val frameVarRed = 1f / sqrt(stacked.frameCount.coerceAtLeast(1).toFloat())
            val effShot = (noiseModel.shotScale * postRawGain * frameVarRed).coerceAtLeast(1e-6f)
            val effRead = (noiseModel.readOffset * postRawGain * postRawGain * frameVarRed).coerceAtLeast(1e-7f)
            val vstAlpha = (effRead / (effShot * effShot)) + 0.375f
            val lumaNr = if (settings.luminanceDenoiseEnabled && settings.luminanceDenoiseStrength > 0.01f) {
                (settings.luminanceDenoiseStrength * if (stacked.frameCount >= 3) 0.72f else 1.0f).coerceIn(0f, 1f)
            } else 0f
            val chromaOn = settings.chromaDenoiseEnabled && settings.chromaDenoiseStrength > 0.01f
            val chromaAmt = settings.chromaDenoiseStrength.coerceIn(0f, 1f)
            val sharpenAmt = if (stacked.frameCount >= 2) {
                (0.16f + 0.04f * (stacked.frameCount - 2).coerceAtMost(6)).coerceIn(0f, 0.36f)
            } else 0f
            val cClamped = settings.lookContrast.coerceIn(-1f, 1f)
            val cGain = if (cClamped >= 0f) 1f + cClamped * 0.75f else 1f + cClamped * 0.55f
            val sGain = 1f + settings.lookSaturation.coerceIn(-1f, 1f)
            val toneId = when (settings.toneMapper) {
                ToneMapperMode.ACES_FILMIC -> 1
                ToneMapperMode.LINEAR -> 2
                ToneMapperMode.AGX_PUNCHY -> 3
                ToneMapperMode.CINEMA -> 4
                ToneMapperMode.NATURAL -> 5
                ToneMapperMode.VIBRANT -> 6
                ToneMapperMode.AGX, ToneMapperMode.DCP_CURVE -> 0
            }

            val spHalAmt = if (spektraOn) settings.spektraHalationIntensity.coerceIn(0f, 1f) else 0f
            val spHalScale = settings.spektraHalationScale.coerceIn(0.5f, 2.5f)
            val spGlimAmt = if (spektraOn) settings.spektraGlimmerglass.coerceIn(0f, 1f) else 0f
            val spMistAmt = if (spektraOn) settings.spektraMist.coerceIn(0f, 1f) else 0f
            val spGrainAmt = if (spektraOn) settings.spektraGrainIntensity.coerceIn(0f, 1f) else 0f
            val spGrainSat = settings.spektraGrainSaturation.coerceIn(0f, 1f)
            val spGrainCell = max(1, (settings.spektraGrainSize.coerceIn(0.5f, 2.5f) * (minOf(w, h) / 1400f).coerceAtLeast(1f)).toInt())
            val needHal = spHalAmt > 0.001f
            val needGlim = spGlimAmt > 0.001f
            val needMist = spMistAmt > 0.001f
            val needOptical = needHal || needGlim || needMist
            val useFastSinglePass = !chromaOn && lumaNr <= 0.01f && !needOptical && session.progIds[10] != 0

            val invSpan0 = 1f / (wl - bl[0]).coerceAtLeast(1f)
            val invSpan1 = 1f / (wl - bl[1]).coerceAtLeast(1f)
            val invSpan2 = 1f / (wl - bl[2]).coerceAtLeast(1f)
            val invSpan3 = 1f / (wl - bl[3]).coerceAtLeast(1f)

            var finalFbo = session.fboIds[4]
            var spektraOnGpu = false
            var opticalReady = false

            if (useFastSinglePass) {
                spektraOnGpu = spektraOn
                val spLookId = if (spektraOnGpu) settings.spektraFilmLook.id else 0
                val spLookAmt = if (spektraOnGpu && spLookId > 0) settings.spektraLookStrength.coerceIn(0f, 1f) else 0f

                // Fused single-pass Bayer RG8 -> RGBA8 (skips Pass 0 RG16F & Pass 1 RGBA16F completely!)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[4])
                GLES30.glViewport(0, 0, w, h)
                GLES30.glUseProgram(session.progIds[10])
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[0])
                GLES30.glUniform1i(session.pfBayer, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, session.lutTexId[0])
                GLES30.glUniform1i(session.pfLut3d, 1)
                GLES30.glUniform2i(session.pfSize, w, h)
                GLES30.glUniform1i(session.pfCfa, cfa)
                GLES30.glUniform4f(session.pfBlack, bl[0], bl[1], bl[2], bl[3])
                GLES30.glUniform4f(session.pfInvSpan, invSpan0, invSpan1, invSpan2, invSpan3)
                GLES30.glUniform3f(session.pfWb, wb[0], wb[1], wb[2])
                GLES30.glUniformMatrix3fv(session.pfCamTo709, 1, false, mCol, 0)
                GLES30.glUniform1f(session.pfPostRawGain, postRawGain)
                GLES30.glUniform1f(session.pfSharpenAmt, sharpenAmt)
                GLES30.glUniform1i(session.pfToneMode, toneId)
                GLES30.glUniform1i(session.pfUseLut, if (useLut) 1 else 0)
                GLES30.glUniform1f(session.pfLutMix, lutMix)
                if (useLut && effectiveLut != null) {
                    GLES30.glUniform1f(session.pfLutSize, effectiveLut.size.toFloat())
                    GLES30.glUniform3f(session.pfLutMin, effectiveLut.domainMin[0], effectiveLut.domainMin[1], effectiveLut.domainMin[2])
                    GLES30.glUniform3f(session.pfLutMax, effectiveLut.domainMax[0], effectiveLut.domainMax[1], effectiveLut.domainMax[2])
                } else {
                    GLES30.glUniform1f(session.pfLutSize, 1f)
                    GLES30.glUniform3f(session.pfLutMin, 0f, 0f, 0f)
                    GLES30.glUniform3f(session.pfLutMax, 1f, 1f, 1f)
                }
                GLES30.glUniform1f(session.pfContrastGain, cGain)
                GLES30.glUniform1f(session.pfSatGain, sGain)
                GLES30.glUniform1i(session.pfSpektraLookId, spLookId)
                GLES30.glUniform1f(session.pfSpektraLookStrength, spLookAmt)
                GLES30.glUniform1i(session.pfSpektraApplyGrain, if (spektraOnGpu) 1 else 0)
                GLES30.glUniform1f(session.pfGrainIntensity, spGrainAmt)
                GLES30.glUniform1f(session.pfGrainSat, spGrainSat)
                GLES30.glUniform1i(session.pfGrainCell, spGrainCell)
                drawQuad()
            } else {
                if (!session.ensureMultiPassTargets(w, h)) return null
                val hw = session.cachedHw
                val hh = session.cachedHh

                // Pass 0: Hamilton-Adams Green
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[0])
                GLES30.glViewport(0, 0, w, h)
                GLES30.glUseProgram(session.progIds[0])
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[0])
                GLES30.glUniform1i(session.p0Bayer, 0)
                GLES30.glUniform2i(session.p0Size, w, h)
                GLES30.glUniform1i(session.p0Cfa, cfa)
                GLES30.glUniform4f(session.p0Black, bl[0], bl[1], bl[2], bl[3])
                GLES30.glUniform4f(session.p0InvSpan, invSpan0, invSpan1, invSpan2, invSpan3)
                drawQuad()

                // Pass 1: Color-difference demosaic -> linear YCbCr
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[1])
                GLES30.glViewport(0, 0, w, h)
                GLES30.glUseProgram(session.progIds[1])
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[1])
                GLES30.glUniform1i(session.p1Rg, 0)
                GLES30.glUniform2i(session.p1Size, w, h)
                GLES30.glUniform1i(session.p1Cfa, cfa)
                GLES30.glUniform3f(session.p1Wb, wb[0], wb[1], wb[2])
                GLES30.glUniformMatrix3fv(session.p1CamTo709, 1, false, mCol, 0)
                GLES30.glUniform1f(session.p1PostRawGain, postRawGain)
                drawQuad()

                var chromaOutTex = session.texIds[2]
                if (chromaOn) {
                    // Pass 2: Half-res 5-tap cross Chroma Median
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[2])
                    GLES30.glViewport(0, 0, hw, hh)
                    GLES30.glUseProgram(session.progIds[2])
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[2])
                    GLES30.glUniform1i(session.p2Ycc, 0)
                    GLES30.glUniform2i(session.p2FullSize, w, h)
                    drawQuad()

                    // Pass 3: Single-pass step=2 for normal NR; dual-scale step=1/3 only for heavy low-light NR
                    val twoPassChroma = chromaAmt > 0.65f
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[3])
                    GLES30.glViewport(0, 0, hw, hh)
                    GLES30.glUseProgram(session.progIds[3])
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[3])
                    GLES30.glUniform1i(session.p3HalfYcc, 0)
                    GLES30.glUniform2i(session.p3HalfSize, hw, hh)
                    GLES30.glUniform1i(session.p3Step, if (twoPassChroma) 1 else 2)
                    GLES30.glUniform1f(session.p3Strength, chromaAmt)
                    drawQuad()

                    if (twoPassChroma) {
                        // Pass 4: Second-scale Chroma NR (step 3) -> ping-pong back into fboIds[2] (texIds[3])
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[2])
                        GLES30.glViewport(0, 0, hw, hh)
                        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[4])
                        GLES30.glUniform1i(session.p3Step, 3)
                        drawQuad()
                        chromaOutTex = session.texIds[3]
                    } else {
                        chromaOutTex = session.texIds[4]
                    }
                }

                // Only compile/allocate optical passes when active; if optical shader fails, leave Spektra to CPU without double-applying look
                opticalReady = needOptical && session.ensureSpektraPrograms() && session.ensureSpektraTargets(w, h)
                spektraOnGpu = spektraOn && (!needOptical || opticalReady)
                val spLookId = if (spektraOnGpu) settings.spektraFilmLook.id else 0
                val spLookAmt = if (spektraOnGpu && spLookId > 0) settings.spektraLookStrength.coerceIn(0f, 1f) else 0f

                // Pass 5: Final composite -> RGBA8 (fboIds[4] / texIds[5])
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[4])
                GLES30.glViewport(0, 0, w, h)
                GLES30.glUseProgram(session.progIds[4])
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[2])
                GLES30.glUniform1i(session.p4Ycc, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, chromaOutTex)
                GLES30.glUniform1i(session.p4HalfChroma, 1)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, session.lutTexId[0])
                GLES30.glUniform1i(session.p4Lut3d, 2)
                if (useLut && effectiveLut != null) {
                    GLES30.glUniform1f(session.p4LutSize, effectiveLut.size.toFloat())
                    GLES30.glUniform3f(session.p4LutMin, effectiveLut.domainMin[0], effectiveLut.domainMin[1], effectiveLut.domainMin[2])
                    GLES30.glUniform3f(session.p4LutMax, effectiveLut.domainMax[0], effectiveLut.domainMax[1], effectiveLut.domainMax[2])
                } else {
                    GLES30.glUniform1f(session.p4LutSize, 1f)
                    GLES30.glUniform3f(session.p4LutMin, 0f, 0f, 0f)
                    GLES30.glUniform3f(session.p4LutMax, 1f, 1f, 1f)
                }

                GLES30.glUniform2i(session.p4Size, w, h)
                GLES30.glUniform2i(session.p4HalfSize, hw, hh)
                GLES30.glUniform1f(session.p4InvShot, 1f / effShot)
                GLES30.glUniform1f(session.p4EffShot, effShot)
                GLES30.glUniform1f(session.p4VstAlpha, vstAlpha)
                GLES30.glUniform1f(session.p4LumaNr, lumaNr)
                GLES30.glUniform1i(session.p4ChromaEnabled, if (chromaOn) 1 else 0)
                GLES30.glUniform1f(session.p4SharpenAmt, sharpenAmt)
                GLES30.glUniform1i(session.p4ToneMode, toneId)
                GLES30.glUniform1i(session.p4UseLut, if (useLut) 1 else 0)
                GLES30.glUniform1f(session.p4LutMix, lutMix)
                GLES30.glUniform1f(session.p4ContrastGain, cGain)
                GLES30.glUniform1f(session.p4SatGain, sGain)
                GLES30.glUniform1i(session.p4SpektraLookId, spLookId)
                GLES30.glUniform1f(session.p4SpektraLookStrength, spLookAmt)
                GLES30.glUniform1i(session.p4SpektraApplyGrain, if (spektraOnGpu && !needOptical) 1 else 0)
                GLES30.glUniform1f(session.p4GrainIntensity, spGrainAmt)
                GLES30.glUniform1f(session.p4GrainSat, spGrainSat)
                GLES30.glUniform1i(session.p4GrainCell, spGrainCell)
                drawQuad()

                if (opticalReady) {
                    val qw = session.cachedQw
                    val qh = session.cachedQh
                    val mw = session.cachedMw
                    val mh = session.cachedMh

                    if (needHal || needGlim) {
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[5])
                        GLES30.glViewport(0, 0, qw, qh)
                        GLES30.glUseProgram(session.progIds[5])
                        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[5])
                        GLES30.glUniform1i(session.p5Base, 0)
                        GLES30.glUniform1i(session.p5NeedHal, if (needHal) 1 else 0)
                        GLES30.glUniform1i(session.p5NeedGlim, if (needGlim) 1 else 0)
                        drawQuad()

                        val gStepX = (minOf(qw, qh) * 0.0065f).coerceIn(1f, 8f) / qw
                        val gStepY = (minOf(qw, qh) * 0.0065f).coerceIn(1f, 8f) / qh
                        val hStepX = (minOf(qw, qh) * 0.0055f * spHalScale).coerceIn(1f, 12f) / qw
                        val hStepY = (minOf(qw, qh) * 0.0055f * spHalScale).coerceIn(1f, 12f) / qh
                        GLES30.glUseProgram(session.progIds[6])
                        GLES30.glUniform1i(session.p6Tex, 0)
                        repeat(2) {
                            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[6])
                            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[6])
                            GLES30.glUniform2f(session.p6DirGlim, gStepX, 0f)
                            GLES30.glUniform2f(session.p6DirHal, hStepX, 0f)
                            drawQuad()

                            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[5])
                            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[7])
                            GLES30.glUniform2f(session.p6DirGlim, 0f, gStepY)
                            GLES30.glUniform2f(session.p6DirHal, 0f, hStepY)
                            drawQuad()
                        }
                    }

                    if (needMist) {
                        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[7])
                        GLES30.glViewport(0, 0, mw, mh)
                        GLES30.glUseProgram(session.progIds[7])
                        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[5])
                        GLES30.glUniform1i(session.p7Base, 0)
                        drawQuad()

                        val mStepX = (minOf(mw, mh) * 0.015f).coerceIn(1f, 10f) / mw
                        val mStepY = (minOf(mw, mh) * 0.015f).coerceIn(1f, 10f) / mh
                        GLES30.glUseProgram(session.progIds[8])
                        GLES30.glUniform1i(session.p8Tex, 0)
                        repeat(2) {
                            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[8])
                            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[8])
                            GLES30.glUniform2f(session.p8Dir, mStepX, 0f)
                            drawQuad()

                            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[7])
                            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[9])
                            GLES30.glUniform2f(session.p8Dir, 0f, mStepY)
                            drawQuad()
                        }
                    }

                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[9])
                    GLES30.glViewport(0, 0, w, h)
                    GLES30.glUseProgram(session.progIds[9])
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[5])
                    GLES30.glUniform1i(session.p9Base, 0)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[6])
                    GLES30.glUniform1i(session.p9Quarter, 1)
                    GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[8])
                    GLES30.glUniform1i(session.p9Eighth, 2)
                    GLES30.glUniform1f(session.p9HalGain, spHalAmt * 0.95f)
                    GLES30.glUniform1f(session.p9GlimGain, spGlimAmt * 0.62f)
                    GLES30.glUniform1f(session.p9MistGain, spMistAmt * 0.50f)
                    GLES30.glUniform1f(session.p9MistLift, spMistAmt * 0.032f)
                    GLES30.glUniform1f(session.p9GrainIntensity, spGrainAmt)
                    GLES30.glUniform1f(session.p9GrainSat, spGrainSat)
                    GLES30.glUniform1i(session.p9GrainCell, spGrainCell)
                    drawQuad()
                    finalFbo = session.fboIds[9]
                }
            }

            val tDraw = System.nanoTime()

            // Read back after all draws without a pre-readback glGetError() sync stall
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, finalFbo)
            val outBuf = session.ensureOutBuf(w * h * 4)
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, outBuf)
            val glErr = GLES30.glGetError()
            if (glErr != GLES30.GL_NO_ERROR) {
                Log.w(TAG, "GL error during render/readback: $glErr — resetting GL cache")
                return null
            }
            val tRead = System.nanoTime()

            outBuf.position(0)
            val bmp = if (
                reuseBitmap != null &&
                !reuseBitmap.isRecycled &&
                reuseBitmap.isMutable &&
                reuseBitmap.width == w &&
                reuseBitmap.height == h &&
                reuseBitmap.config == Bitmap.Config.ARGB_8888
            ) {
                reuseBitmap
            } else {
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            }
            bmp.copyPixelsFromBuffer(outBuf)
            val tCopy = System.nanoTime()
            val ctxMs = (tCtx - tStart) / 1_000_000L
            val upMs = (tUpload - tCtx) / 1_000_000L
            val drawMs = (tDraw - tUpload) / 1_000_000L
            val readMs = (tRead - tDraw) / 1_000_000L
            val copyMs = (tCopy - tRead) / 1_000_000L
            lastAppliedSpektra = spektraOnGpu
            lastRenderPath = if (useFastSinglePass) "GPU-1P" else "GPU"
            lastTimingSummary = "up ${upMs}/d ${drawMs}/r ${readMs}/c ${copyMs}"

            Log.i(
                TAG,
                "render ${w}x${h} path=$lastRenderPath ctx=${ctxMs}ms up=${upMs}ms " +
                    "draw=${drawMs}ms read=${readMs}ms copy=${copyMs}ms total=${(tCopy - tStart) / 1_000_000L}ms " +
                    "chroma=$chromaOn lumaNr=${"%.2f".format(lumaNr)} lut=$useLut spektra=$spektraOnGpu/$opticalReady retry=$isRetry",
            )
            bmp
        } catch (t: Throwable) {
            Log.w(TAG, "GPU raw export failed (${t.javaClass.simpleName}: ${t.message})")
            null
        }
    }

    private fun setupFboTex(
        texId: Int,
        fboId: Int,
        w: Int,
        h: Int,
        internalFmt: Int,
        fmt: Int,
        type: Int,
        linearFilter: Boolean = false,
    ): Int {
        val filter = if (linearFilter) GLES30.GL_LINEAR else GLES30.GL_NEAREST
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFmt, w, h, 0, fmt, type, null)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texId, 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        return if (status == GLES30.GL_FRAMEBUFFER_COMPLETE) texId else 0
    }

    private fun drawQuad() {
        QUAD_DATA.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, QUAD_DATA)
        QUAD_DATA.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, QUAD_DATA)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun buildProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        if (vs == 0 || fs == 0) return 0
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linked, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linked[0] == 0) {
            Log.w(TAG, "Program link failed: ${GLES30.glGetProgramInfoLog(prog)}")
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            Log.w(TAG, "Shader compile failed: ${GLES30.glGetShaderInfoLog(s)}")
            GLES30.glDeleteShader(s)
            return 0
        }
        return s
    }
}
