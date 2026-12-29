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
        gEst = (dh < dv * 0.85) ? gH : ((dv < dh * 0.85) ? gV : 0.5 * (gH + gV));
        gEst = clamp(gEst, 0.0, 1.0);
    }
    fragColor = vec4(c, gEst, 0.0, 1.0);
}
"""

    // Pass 1: Color-difference (R-G, B-G) + highlight-safe WB + 3x3 Camera->Rec.709 + postRawGain -> (Y, Cb, Cr)
    private const val FRAG_PASS1_LINEAR_YCC = """#version 300 es
precision highp float;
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
        float bg = 0.25 * ((a.r - a.g) + (b.r - b.g) + (c.r - c.g) + (d.r - d.g));
        bRaw = max(0.0, g0 + bg);
    } else if (ch == 3) {
        bRaw = center.r;
        vec2 a = rgAt(p + ivec2(-1,-1));
        vec2 b = rgAt(p + ivec2( 1,-1));
        vec2 c = rgAt(p + ivec2(-1, 1));
        vec2 d = rgAt(p + ivec2( 1, 1));
        float rg = 0.25 * ((a.r - a.g) + (b.r - b.g) + (c.r - c.g) + (d.r - d.g));
        rRaw = max(0.0, g0 + rg);
    } else if (ch == 1) {
        vec2 l = rgAt(p + ivec2(-1, 0));
        vec2 r = rgAt(p + ivec2( 1, 0));
        vec2 u = rgAt(p + ivec2( 0,-1));
        vec2 d = rgAt(p + ivec2( 0, 1));
        rRaw = max(0.0, g0 + 0.5 * ((l.r - l.g) + (r.r - r.g)));
        bRaw = max(0.0, g0 + 0.5 * ((u.r - u.g) + (d.r - d.g)));
    } else {
        vec2 l = rgAt(p + ivec2(-1, 0));
        vec2 r = rgAt(p + ivec2( 1, 0));
        vec2 u = rgAt(p + ivec2( 0,-1));
        vec2 d = rgAt(p + ivec2( 0, 1));
        bRaw = max(0.0, g0 + 0.5 * ((l.r - l.g) + (r.r - r.g)));
        rRaw = max(0.0, g0 + 0.5 * ((u.r - u.g) + (d.r - d.g)));
    }

    float rawMax = max(rRaw, max(g0, bRaw));
    vec3 w = vec3(rRaw, g0, bRaw) * uWb;
    if (rawMax >= 0.88) {
        float t = clamp((rawMax - 0.88) / 0.12, 0.0, 1.0);
        float blend = t * t * (3.0 - 2.0 * t);
        float peak = max(w.g, min(w.r, w.b));
        w = mix(w, vec3(peak), blend);
    }
    vec3 lin = max(vec3(0.0), (uCamTo709 * w) * uPostRawGain);
    float yVal = dot(lin, vec3(0.2126, 0.7152, 0.0722));
    fragColor = vec4(yVal, lin.b - yVal, lin.r - yVal, 1.0);
}
"""

    // Pass 2: Half-res downsample + 3x3 Chroma Median pre-pass
    private const val FRAG_PASS2_HALF_MED = """#version 300 es
precision highp float;
uniform sampler2D uYcc;
uniform ivec2 uFullSize;
out vec4 fragColor;

vec3 fetchHalf(ivec2 hp) {
    ivec2 maxH = (uFullSize - ivec2(1)) / 2;
    ivec2 chp = clamp(hp, ivec2(0), maxH);
    ivec2 fp = chp * 2;
    ivec2 maxF = uFullSize - ivec2(1);
    vec3 a = texelFetch(uYcc, min(fp, maxF), 0).rgb;
    vec3 b = texelFetch(uYcc, min(fp + ivec2(1, 0), maxF), 0).rgb;
    vec3 c = texelFetch(uYcc, min(fp + ivec2(0, 1), maxF), 0).rgb;
    vec3 d = texelFetch(uYcc, min(fp + ivec2(1, 1), maxF), 0).rgb;
    return 0.25 * (a + b + c + d);
}

float med9(float v[9]) {
    for (int i = 1; i < 9; i++) {
        float key = v[i];
        int j = i - 1;
        while (j >= 0 && v[j] > key) {
            v[j + 1] = v[j];
            j--;
        }
        v[j + 1] = key;
    }
    return v[4];
}

void main() {
    ivec2 hp = ivec2(gl_FragCoord.xy);
    float y0 = 0.0;
    float cb[9];
    float cr[9];
    int k = 0;
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            vec3 s = fetchHalf(hp + ivec2(dx, dy));
            if (dx == 0 && dy == 0) y0 = s.r;
            cb[k] = s.g;
            cr[k] = s.b;
            k++;
        }
    }
    fragColor = vec4(y0, med9(cb), med9(cr), 1.0);
}
"""

    // Pass 3/4: Joint-luma edge-stopping Chroma NR on half-res
    private const val FRAG_PASS3_CHROMA_NR = """#version 300 es
precision highp float;
uniform sampler2D uHalfYcc;
uniform ivec2 uHalfSize;
uniform int uStep;
uniform float uStrength;
out vec4 fragColor;

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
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
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            if (dx == 0 && dy == 0) continue;
            ivec2 np = clamp(p + ivec2(dx, dy) * uStep, ivec2(0), uHalfSize - ivec2(1));
            vec3 sn = texelFetch(uHalfYcc, np, 0).rgb;
            float dY = abs(sn.r - y0);
            if (dY > lHard) continue;
            float dC = abs(sn.g - cb0) + abs(sn.b - cr0);
            float sw = (dx == 0 || dy == 0) ? 1.0 : 0.7;
            float wt = sw / (1.0 + dY * dY * invL2 + dC * dC * invC2);
            cbSum += sn.g * wt;
            crSum += sn.b * wt;
            wSum += wt;
        }
    }
    float cbOut = mix(cb0, cbSum / wSum, blend);
    float crOut = mix(cr0, crSum / wSum, blend);
    fragColor = vec4(y0, cbOut, crOut, 1.0);
}
"""

    // Pass 5: Anscombe VST Luma NR + Super-Res detail + luma-aware chroma upsample + AgX/ACES + LUT + Look
    private const val FRAG_PASS5_FINAL = """#version 300 es
precision highp float;
uniform sampler2D uYcc;
uniform sampler2D uHalfChroma;
uniform sampler3D uLut3d;
uniform ivec2 uSize;
uniform ivec2 uHalfSize;
uniform float uInvShot;
uniform float uEffShot;
uniform float uVstAlpha;
uniform float uLumaNr;
uniform int uChromaEnabled;
uniform float uSharpenAmt;
uniform int uToneMode; // 0=AgX, 1=ACES, 2=Linear, 3=AgX Punchy
uniform int uUseLut;
uniform float uLutMix;
uniform float uLutSize;
uniform vec3 uLutMin;
uniform vec3 uLutMax;
uniform float uContrastGain;
uniform float uSatGain;
out vec4 fragColor;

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

float toVst(float y) {
    return 2.0 * sqrt(max(0.0, y * uInvShot + uVstAlpha));
}

float fromVst(float z) {
    return max(0.0, ((z * 0.5) * (z * 0.5) - uVstAlpha) * uEffShot);
}

vec3 agxCurve(vec3 x) {
    vec3 x2 = x * x;
    vec3 x4 = x2 * x2;
    return 15.5 * x4 * x2 - 40.14 * x4 * x + 31.96 * x4
         - 6.868 * x2 * x + 0.4298 * x2 + 0.1191 * x - 0.00232;
}

vec3 mapTone(vec3 col) {
    vec3 c = max(vec3(0.0), col);
    if (uToneMode == 1) {
        vec3 ac = ACES_IN * c;
        vec3 a = ac * (ac + 0.0245786) - 0.000090537;
        vec3 b = ac * (0.983729 * ac + 0.4329510) + 0.238081;
        return clamp(ACES_OUT * (a / max(vec3(0.0001), b)), 0.0, 1.0);
    }
    if (uToneMode == 2) {
        return clamp(c, 0.0, 1.0);
    }
    // Exact Troy Sobotka AgX / AgX Punchy matching LiveRawGlRenderer & HdrGlRenderer 1:1
    vec3 agx = AGX_INSET * c;
    agx = clamp((log2(max(agx, vec3(1e-10))) - (-12.47393)) / (4.026069 - (-12.47393)), 0.0, 1.0);
    agx = agxCurve(agx);
    bool punchy = (uToneMode == 3);
    float slope = punchy ? 1.10 : 1.08;
    float pwr = punchy ? 1.30 : 1.18;
    float sat = punchy ? 1.40 : 1.28;
    agx = pow(max(vec3(0.0), agx * slope), vec3(pwr));
    float l = dot(agx, vec3(0.2126, 0.7152, 0.0722));
    agx = max(vec3(0.0), vec3(l) + sat * (agx - vec3(l)));
    agx = AGX_OUTSET * agx;
    return pow(clamp(agx, 0.0, 1.0), vec3(2.2));
}

vec3 rec709Oetf(vec3 lin) {
    vec3 c = clamp(lin, 0.0, 1.0);
    return mix(4.5 * c, 1.099 * pow(max(c, vec3(1e-6)), vec3(0.45)) - 0.099, step(vec3(0.018), c));
}

float lumaAt(ivec2 p) {
    return texelFetch(uYcc, clamp(p, ivec2(0), uSize - ivec2(1)), 0).r;
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec3 ycc = texelFetch(uYcc, p, 0).rgb;
    float yRef = ycc.r;
    float yOut = yRef;

    // Anscombe VST full-res edge-preserving Luminance NR
    if (uLumaNr > 0.01) {
        float z0 = toVst(yRef);
        float sigZ = 1.65 + uLumaNr * 1.45;
        float invSig2 = 1.0 / (sigZ * sigZ);
        float hardCut = sigZ * 2.4;
        float blendL = clamp(uLumaNr * 0.90, 0.0, 0.92);
        float sum = z0 * 2.0;
        float wSum = 2.0;
        float zn; float d; float wt;
        zn = toVst(lumaAt(p + ivec2(-1, 0))); d = abs(zn - z0); if (d <= hardCut) { wt = 1.0  / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        zn = toVst(lumaAt(p + ivec2( 1, 0))); d = abs(zn - z0); if (d <= hardCut) { wt = 1.0  / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        zn = toVst(lumaAt(p + ivec2( 0,-1))); d = abs(zn - z0); if (d <= hardCut) { wt = 1.0  / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        zn = toVst(lumaAt(p + ivec2( 0, 1))); d = abs(zn - z0); if (d <= hardCut) { wt = 1.0  / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        zn = toVst(lumaAt(p + ivec2(-1,-1))); d = abs(zn - z0); if (d <= hardCut) { wt = 0.7  / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        zn = toVst(lumaAt(p + ivec2( 1,-1))); d = abs(zn - z0); if (d <= hardCut) { wt = 0.7  / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        zn = toVst(lumaAt(p + ivec2(-1, 1))); d = abs(zn - z0); if (d <= hardCut) { wt = 0.7  / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        zn = toVst(lumaAt(p + ivec2( 1, 1))); d = abs(zn - z0); if (d <= hardCut) { wt = 0.7  / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        zn = toVst(lumaAt(p + ivec2(-2, 0))); d = abs(zn - z0); if (d <= hardCut) { wt = 0.45 / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        zn = toVst(lumaAt(p + ivec2( 2, 0))); d = abs(zn - z0); if (d <= hardCut) { wt = 0.45 / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        zn = toVst(lumaAt(p + ivec2( 0,-2))); d = abs(zn - z0); if (d <= hardCut) { wt = 0.45 / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        zn = toVst(lumaAt(p + ivec2( 0, 2))); d = abs(zn - z0); if (d <= hardCut) { wt = 0.45 / (1.0 + d * d * invSig2); sum += zn * wt; wSum += wt; }
        float zFlt = mix(z0, sum / wSum, blendL);
        yOut = fromVst(zFlt);
    }

    // Subtle Super-Res micro-detail boost on multi-frame stacks
    if (uSharpenAmt > 0.001) {
        float blur = 0.25 * (lumaAt(p + ivec2(-1,0)) + lumaAt(p + ivec2(1,0)) + lumaAt(p + ivec2(0,-1)) + lumaAt(p + ivec2(0,1)));
        float detail = yRef - blur;
        if (abs(detail) > 0.008 && abs(detail) < 0.22) {
            yOut = max(0.0, yOut + detail * uSharpenAmt);
        }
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
        float lTol = 0.030 + 0.055 * max(0.0, yRef);
        float w00 = 1.0 / (1.0 + abs(s00.r - yRef) / lTol);
        float w10 = 1.0 / (1.0 + abs(s10.r - yRef) / lTol);
        float w01 = 1.0 / (1.0 + abs(s01.r - yRef) / lTol);
        float w11 = 1.0 / (1.0 + abs(s11.r - yRef) / lTol);
        float invW = 1.0 / (w00 + w10 + w01 + w11);
        cbOut = (s00.g * w00 + s10.g * w10 + s01.g * w01 + s11.g * w11) * invW;
        crOut = (s00.b * w00 + s10.b * w10 + s01.b * w01 + s11.b * w11) * invW;
    }

    // Exact luminance-preserving gamut clamp (zero shadow lift!)
    float gDelta = -(0.2126 * crOut + 0.0722 * cbOut) / 0.7152;
    float lr = yOut + crOut;
    float lb = yOut + cbOut;
    float lg = yOut + gDelta;
    if (lr < 0.0 || lg < 0.0 || lb < 0.0) {
        float sc = (yOut > 1e-6) ? 1.0 : 0.0;
        if (yOut > 1e-6) {
            if (lr < 0.0 && crOut < -1e-6) sc = min(sc, -yOut / crOut);
            if (lb < 0.0 && cbOut < -1e-6) sc = min(sc, -yOut / cbOut);
            if (lg < 0.0 && gDelta < -1e-6) sc = min(sc, -yOut / gDelta);
            sc = clamp(sc, 0.0, 1.0);
        }
        cbOut *= sc;
        crOut *= sc;
        lr = max(0.0, yOut + crOut);
        lb = max(0.0, yOut + cbOut);
        lg = max(0.0, yOut - (0.2126 * crOut + 0.0722 * cbOut) / 0.7152);
    }

    vec3 rgb = rec709Oetf(mapTone(vec3(lr, lg, lb)));

    // Punchy vivid look (skipped in Neutral mode for pure RAW -> Rec.709)
    if (uToneMode != 2) {
        vec3 sCurve = rgb * rgb * (3.0 - 2.0 * rgb);
        rgb = mix(rgb, sCurve, 0.18);
        float mx = max(rgb.r, max(rgb.g, rgb.b));
        float mn = min(rgb.r, min(rgb.g, rgb.b));
        float skin = (rgb.r > rgb.g && rgb.g > rgb.b && (rgb.r - rgb.b) > 0.02)
            ? clamp(((rgb.r - rgb.b) - 0.02) / 0.30, 0.0, 1.0) : 0.0;
        float vGain = 1.0 + 0.22 * clamp(1.0 - (mx - mn), 0.0, 1.0) * (1.0 - 0.45 * skin);
        float lV = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
        rgb = clamp(vec3(lV) + (rgb - vec3(lV)) * vGain, 0.0, 1.0);
    }

    // Optional hardware-trilinear 3D .cube LUT
    if (uUseLut != 0) {
        vec3 span = max(vec3(0.0001), uLutMax - uLutMin);
        vec3 norm = clamp((rgb - uLutMin) / span, 0.0, 1.0);
        vec3 uvw = (norm * (uLutSize - 1.0) + 0.5) / uLutSize;
        vec3 graded = clamp(texture(uLut3d, uvw).rgb, 0.0, 1.0);
        rgb = mix(rgb, graded, uLutMix);
    }

    // 2D Look Drag Pad Contrast & Saturation
    rgb = clamp((rgb - vec3(0.5)) * uContrastGain + vec3(0.5), 0.0, 1.0);
    float lC = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    rgb = clamp(vec3(lC) + (rgb - vec3(lC)) * uSatGain, 0.0, 1.0);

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
        val progIds = IntArray(5)
        val texIds = IntArray(7)
        val fboIds = IntArray(6)
        val lutTexId = IntArray(1)
        var maxTexSize = 0
        var cachedW = 0
        var cachedH = 0
        var cachedHw = 0
        var cachedHh = 0

        var bayerBuf: ByteBuffer? = null
        var outBuf: ByteBuffer? = null
        var lutBuf: ByteBuffer? = null
        var dummyLutBuf: ByteBuffer? = null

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

            progIds[0] = buildProgram(VERT_SRC, FRAG_PASS0_GREEN)
            progIds[1] = buildProgram(VERT_SRC, FRAG_PASS1_LINEAR_YCC)
            progIds[2] = buildProgram(VERT_SRC, FRAG_PASS2_HALF_MED)
            progIds[3] = buildProgram(VERT_SRC, FRAG_PASS3_CHROMA_NR)
            progIds[4] = buildProgram(VERT_SRC, FRAG_PASS5_FINAL)
            if (progIds.any { it == 0 }) return false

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

            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)

            initialized = true
            return true
        }

        fun ensureTargets(w: Int, h: Int): Boolean {
            if (cachedW == w && cachedH == h) return true
            val hw = (w + 1) / 2
            val hh = (h + 1) / 2

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texIds[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG8, w, h, 0, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, null)

            val rgTex = setupFboTex(texIds[1], fboIds[0], w, h, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
            val yccTex = setupFboTex(texIds[2], fboIds[1], w, h, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
            val halfMedTex = setupFboTex(texIds[3], fboIds[2], hw, hh, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
            val halfStep1Tex = setupFboTex(texIds[4], fboIds[3], hw, hh, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
            val halfFinalTex = setupFboTex(texIds[5], fboIds[4], hw, hh, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT)
            val outTex = setupFboTex(texIds[6], fboIds[5], w, h, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE)
            if (rgTex == 0 || yccTex == 0 || halfMedTex == 0 || halfStep1Tex == 0 || halfFinalTex == 0 || outTex == 0) {
                cachedW = 0
                cachedH = 0
                return false
            }

            cachedW = w
            cachedH = h
            cachedHw = hw
            cachedHh = hh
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
            cachedHw = 0
            cachedHh = 0
            maxTexSize = 0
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

    fun renderFullRes(
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
    ): Bitmap? {
        val w = stacked.bayerWidth
        val h = stacked.bayerHeight
        val bayer = stacked.bayer12Bit
        if (w < 8 || h < 8 || bayer.size < w * h) return null

        return try {
            glExecutor.submit<Bitmap?> {
                renderOnGlThread(stacked, settings, activeLut) ?: run {
                    // Retry once with a fresh EGL context in case of context loss / resize quirk
                    session.destroy()
                    renderOnGlThread(stacked, settings, activeLut)
                }
            }.get()
        } catch (t: Throwable) {
            Log.w(TAG, "GPU raw export unavailable (${t.javaClass.simpleName}: ${t.message}), using CPU ISP")
            null
        }
    }

    private fun renderOnGlThread(
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
    ): Bitmap? {
        val w = stacked.bayerWidth
        val h = stacked.bayerHeight
        val bayer = stacked.bayer12Bit

        return try {
            if (!session.ensureContext()) return null
            if (max(w, h) > session.maxTexSize) return null
            if (!session.ensureTargets(w, h)) return null
            val hw = session.cachedHw
            val hh = session.cachedHh

            // Upload raw 16-bit LE Bayer into pre-allocated GL_RG8 texture via glTexSubImage2D
            val bayerBuf = session.ensureBayerBuf(w * h * 2)
            bayerBuf.asShortBuffer().put(bayer, 0, w * h)
            bayerBuf.position(0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[0])
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, bayerBuf)

            // Upload 3D LUT (or 1x1 dummy) into reused GL_TEXTURE_3D
            val lutMix = settings.lutStrength.coerceIn(0f, 1f)
            val useLut = activeLut != null && lutMix > 0.001f
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, session.lutTexId[0])
            if (useLut && activeLut != null) {
                val n = activeLut.size
                val lutData = activeLut.rgbaFloatData
                val byteCount = n * n * n * 4
                val lutBytes = session.ensureLutBuf(byteCount)
                for (i in 0 until byteCount) {
                    lutBytes.put((lutData[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte())
                }
                lutBytes.position(0)
                GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, n, n, n, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, lutBytes)
            } else {
                val dummy = session.dummyLutBuf ?: ByteBuffer.allocateDirect(4).apply {
                    put(byteArrayOf(0, 0, 0, -1))
                    position(0)
                }.also { session.dummyLutBuf = it }
                dummy.position(0)
                GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, 1, 1, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, dummy)
            }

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
                ToneMapperMode.AGX, ToneMapperMode.DCP_CURVE -> 0
            }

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
            GLES30.glUniform4f(
                session.p0InvSpan,
                1f / (wl - bl[0]).coerceAtLeast(1f),
                1f / (wl - bl[1]).coerceAtLeast(1f),
                1f / (wl - bl[2]).coerceAtLeast(1f),
                1f / (wl - bl[3]).coerceAtLeast(1f),
            )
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

            if (chromaOn) {
                // Pass 2: Half-res 3x3 Chroma Median
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[2])
                GLES30.glViewport(0, 0, hw, hh)
                GLES30.glUseProgram(session.progIds[2])
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[2])
                GLES30.glUniform1i(session.p2Ycc, 0)
                GLES30.glUniform2i(session.p2FullSize, w, h)
                drawQuad()

                // Pass 3: Joint-luma edge-stopping Chroma NR (step 1)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[3])
                GLES30.glViewport(0, 0, hw, hh)
                GLES30.glUseProgram(session.progIds[3])
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[3])
                GLES30.glUniform1i(session.p3HalfYcc, 0)
                GLES30.glUniform2i(session.p3HalfSize, hw, hh)
                GLES30.glUniform1i(session.p3Step, 1)
                GLES30.glUniform1f(session.p3Strength, chromaAmt)
                drawQuad()

                // Pass 4: Joint-luma edge-stopping Chroma NR (step 3)
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[4])
                GLES30.glViewport(0, 0, hw, hh)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[4])
                GLES30.glUniform1i(session.p3Step, 3)
                drawQuad()
            }

            // Pass 5: Final composite -> RGBA8
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, session.fboIds[5])
            GLES30.glViewport(0, 0, w, h)
            GLES30.glUseProgram(session.progIds[4])
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, session.texIds[2])
            GLES30.glUniform1i(session.p4Ycc, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (chromaOn) session.texIds[5] else session.texIds[2])
            GLES30.glUniform1i(session.p4HalfChroma, 1)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, session.lutTexId[0])
            GLES30.glUniform1i(session.p4Lut3d, 2)
            if (useLut && activeLut != null) {
                GLES30.glUniform1f(session.p4LutSize, activeLut.size.toFloat())
                GLES30.glUniform3f(session.p4LutMin, activeLut.domainMin[0], activeLut.domainMin[1], activeLut.domainMin[2])
                GLES30.glUniform3f(session.p4LutMax, activeLut.domainMax[0], activeLut.domainMax[1], activeLut.domainMax[2])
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
            drawQuad()

            val glErr = GLES30.glGetError()
            if (glErr != GLES30.GL_NO_ERROR) {
                Log.w(TAG, "GL error during render: $glErr — resetting GL cache")
                return null
            }

            val outBuf = session.ensureOutBuf(w * h * 4)
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, outBuf)
            outBuf.position(0)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(outBuf)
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
    ): Int {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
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
