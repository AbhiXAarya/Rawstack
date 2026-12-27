package com.example.color

import kotlin.math.pow

/**
 * Ten built-in 33×33×33 (33³) cinematic & photographic 3D LUTs synthesized in exact
 * Adobe `.cube` lattice order (Red varies fastest, then Green, then Blue).
 *
 * Uses `builtin:<id>` virtual paths so they require no extra APK asset bloat,
 * persist seamlessly in DataStore & C1/C2 presets, upload straight into OpenGL
 * `GL_TEXTURE_3D`, and bake identically into Rec.709 JPEG exports.
 */
object BuiltInCubeLuts {

    const val PREFIX = "builtin:"
    const val LUT_SIZE = 33

    data class BuiltInSpec(
        val id: String,
        val title: String,
        val fileName: String,
        val transform: (r: Float, g: Float, b: Float) -> Triple<Float, Float, Float>,
    ) {
        val virtualPath: String get() = "$PREFIX$id"
    }

    val specs: List<BuiltInSpec> = listOf(
        BuiltInSpec(
            id = "kodak_2383",
            title = "Kodak 2383",
            fileName = "kodak_2383.cube",
            transform = ::kodak2383,
        ),
        BuiltInSpec(
            id = "portra_400",
            title = "Portra 400",
            fileName = "portra_400.cube",
            transform = ::portra400,
        ),
        BuiltInSpec(
            id = "teal_orange",
            title = "Teal & Orange",
            fileName = "teal_orange.cube",
            transform = ::tealOrange,
        ),
        BuiltInSpec(
            id = "fuji_classic",
            title = "Fuji Classic",
            fileName = "fuji_classic.cube",
            transform = ::fujiClassic,
        ),
        BuiltInSpec(
            id = "velvia_vivid",
            title = "Velvia Vivid",
            fileName = "velvia_vivid.cube",
            transform = ::velviaVivid,
        ),
        BuiltInSpec(
            id = "moody_matte",
            title = "Moody Matte",
            fileName = "moody_matte.cube",
            transform = ::moodyMatte,
        ),
        BuiltInSpec(
            id = "golden_hour",
            title = "Golden Hour",
            fileName = "golden_hour.cube",
            transform = ::goldenHour,
        ),
        BuiltInSpec(
            id = "cyber_night",
            title = "Cyber Night",
            fileName = "cyber_night.cube",
            transform = ::cyberNight,
        ),
        BuiltInSpec(
            id = "bleach_bypass",
            title = "Bleach Bypass",
            fileName = "bleach_bypass.cube",
            transform = ::bleachBypass,
        ),
        BuiltInSpec(
            id = "noir_bw",
            title = "Noir B&W",
            fileName = "noir_bw.cube",
            transform = ::noirBw,
        ),
    )

    fun isBuiltInPath(path: String): Boolean = path.startsWith(PREFIX)

    fun buildByPath(path: String): CubeLut3D? {
        if (!isBuiltInPath(path)) return null
        val id = path.removePrefix(PREFIX)
        val spec = specs.firstOrNull { it.id == id } ?: return null
        return buildLut(spec)
    }

    fun buildAll(): List<Pair<BuiltInSpec, CubeLut3D>> =
        specs.map { spec -> spec to buildLut(spec) }

    fun buildLut(spec: BuiltInSpec, size: Int = LUT_SIZE): CubeLut3D {
        val data = FloatArray(size * size * size * 4)
        val denom = (size - 1).coerceAtLeast(1).toFloat()
        var outIdx = 0
        // Adobe .cube order: R varies fastest, then G, then B
        for (bi in 0 until size) {
            val bIn = bi / denom
            for (gi in 0 until size) {
                val gIn = gi / denom
                for (ri in 0 until size) {
                    val rIn = ri / denom
                    val (rOut, gOut, bOut) = spec.transform(rIn, gIn, bIn)
                    data[outIdx++] = rOut.coerceIn(0f, 1f)
                    data[outIdx++] = gOut.coerceIn(0f, 1f)
                    data[outIdx++] = bOut.coerceIn(0f, 1f)
                    data[outIdx++] = 1f
                }
            }
        }
        return CubeLut3D(
            title = spec.title,
            size = size,
            domainMin = floatArrayOf(0f, 0f, 0f),
            domainMax = floatArrayOf(1f, 1f, 1f),
            rgbaFloatData = data,
            sourceFileName = spec.fileName,
        )
    }

    // ---- Shared grading helpers ----

    private fun luma(r: Float, g: Float, b: Float): Float =
        0.2126f * r + 0.7152f * g + 0.0722f * b

    private fun mix(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Subtle photographic S-curve around 0.5 with strength in 0..1. */
    private fun sCurve(x: Float, strength: Float): Float {
        val c = x.coerceIn(0f, 1f)
        val s = c * c * (3f - 2f * c)
        return mix(c, s, strength)
    }

    private fun saturate(
        r: Float,
        g: Float,
        b: Float,
        factor: Float,
    ): Triple<Float, Float, Float> {
        val y = luma(r, g, b)
        return Triple(
            (y + (r - y) * factor).coerceIn(0f, 1f),
            (y + (g - y) * factor).coerceIn(0f, 1f),
            (y + (b - y) * factor).coerceIn(0f, 1f),
        )
    }

    private fun splitTone(
        r: Float,
        g: Float,
        b: Float,
        shR: Float,
        shG: Float,
        shB: Float,
        hiR: Float,
        hiG: Float,
        hiB: Float,
    ): Triple<Float, Float, Float> {
        val y = luma(r, g, b)
        val sh = 1f - smoothstep(0.02f, 0.52f, y)
        val hi = smoothstep(0.45f, 0.96f, y)
        return Triple(
            (r + sh * shR + hi * hiR).coerceIn(0f, 1f),
            (g + sh * shG + hi * hiG).coerceIn(0f, 1f),
            (b + sh * shB + hi * hiB).coerceIn(0f, 1f),
        )
    }

    // ---- 10 Photographic / Cinema LUT Recipes ----

    // 1. Kodak 2383 — Classic motion picture print film
    private fun kodak2383(rIn: Float, gIn: Float, bIn: Float): Triple<Float, Float, Float> {
        var r = sCurve(rIn, 0.42f)
        var g = sCurve(gIn, 0.38f)
        var b = sCurve(bIn, 0.35f)
        // Print film density + gentle shoulder roll-off
        r = (r.pow(0.96f) * 0.985f + 0.012f).coerceIn(0f, 1f)
        g = (g.pow(1.00f) * 0.975f + 0.014f).coerceIn(0f, 1f)
        b = (b.pow(1.03f) * 0.950f + 0.018f).coerceIn(0f, 1f)
        // Subtle cool-teal shadows & warm golden highlights
        val (sr, sg, sb) = splitTone(r, g, b, -0.022f, 0.008f, 0.028f, 0.036f, 0.012f, -0.028f)
        return saturate(sr, sg, sb, 1.12f)
    }

    // 2. Portra 400 — Airy warm portrait film
    private fun portra400(rIn: Float, gIn: Float, bIn: Float): Triple<Float, Float, Float> {
        // Creamy lifted blacks & gentle highlight cushion
        var r = 0.042f + sCurve(rIn, 0.16f) * 0.935f
        var g = 0.038f + sCurve(gIn, 0.16f) * 0.930f
        var b = 0.044f + sCurve(bIn, 0.14f) * 0.910f
        // Warm skin-friendly midtones
        val y = luma(r, g, b)
        val mid = 1f - kotlin.math.abs(y - 0.5f) * 2f
        val midW = mid.coerceIn(0f, 1f)
        r = (r + 0.032f * midW).coerceIn(0f, 1f)
        g = (g + 0.014f * midW).coerceIn(0f, 1f)
        b = (b - 0.018f * midW).coerceIn(0f, 1f)
        val (sr, sg, sb) = splitTone(r, g, b, 0.008f, 0.004f, 0.014f, 0.026f, 0.012f, -0.014f)
        return saturate(sr, sg, sb, 0.95f)
    }

    // 3. Teal & Orange — Blockbuster complementary split-tone
    private fun tealOrange(rIn: Float, gIn: Float, bIn: Float): Triple<Float, Float, Float> {
        val r = sCurve(rIn, 0.36f)
        val g = sCurve(gIn, 0.36f)
        val b = sCurve(bIn, 0.36f)
        val (sr, sg, sb) = splitTone(r, g, b, -0.075f, 0.022f, 0.072f, 0.088f, 0.018f, -0.078f)
        // Push blues slightly toward teal, reds toward warm amber
        val tr = (sr + (sg - sb) * 0.05f).coerceIn(0f, 1f)
        val tg = (sg + (sb - sr) * 0.03f).coerceIn(0f, 1f)
        val tb = (sb - (sr - sg) * 0.04f).coerceIn(0f, 1f)
        return saturate(tr, tg, tb, 1.20f)
    }

    // 4. Fuji Classic — Documentary muted chrome
    private fun fujiClassic(rIn: Float, gIn: Float, bIn: Float): Triple<Float, Float, Float> {
        var r = 0.022f + sCurve(rIn, 0.30f) * 0.955f
        var g = 0.024f + sCurve(gIn, 0.28f) * 0.950f
        var b = 0.026f + sCurve(bIn, 0.26f) * 0.940f
        // Pull greens subtly cooler & slightly muted (classic documentary palette)
        val greenMask = ((g - (r + b) * 0.5f) * 2.2f).coerceIn(0f, 1f)
        g = (g - 0.035f * greenMask).coerceIn(0f, 1f)
        b = (b + 0.028f * greenMask).coerceIn(0f, 1f)
        val (sr, sg, sb) = splitTone(r, g, b, -0.015f, 0.006f, 0.018f, 0.018f, 0.006f, -0.014f)
        return saturate(sr, sg, sb, 0.84f)
    }

    // 5. Velvia Vivid — Punchy landscape slide film
    private fun velviaVivid(rIn: Float, gIn: Float, bIn: Float): Triple<Float, Float, Float> {
        val r = sCurve(rIn, 0.54f).pow(1.02f)
        val g = sCurve(gIn, 0.50f).pow(1.00f)
        val b = sCurve(bIn, 0.52f).pow(0.98f)
        val (sr, sg, sb) = splitTone(r, g, b, -0.010f, -0.004f, 0.018f, 0.016f, 0.004f, 0.004f)
        return saturate(sr, sg, sb, 1.42f)
    }

    // 6. Moody Matte — Faded editorial matte film
    private fun moodyMatte(rIn: Float, gIn: Float, bIn: Float): Triple<Float, Float, Float> {
        val r = 0.088f + sCurve(rIn, 0.22f) * 0.805f
        val g = 0.084f + sCurve(gIn, 0.22f) * 0.798f
        val b = 0.080f + sCurve(bIn, 0.20f) * 0.785f
        val (sr, sg, sb) = splitTone(r, g, b, 0.018f, 0.008f, -0.006f, 0.022f, 0.010f, -0.018f)
        return saturate(sr, sg, sb, 0.70f)
    }

    // 7. Golden Hour — Warm late-afternoon sunlight
    private fun goldenHour(rIn: Float, gIn: Float, bIn: Float): Triple<Float, Float, Float> {
        val r = (sCurve(rIn, 0.24f).pow(0.92f) * 1.02f).coerceIn(0f, 1f)
        val g = (sCurve(gIn, 0.22f).pow(0.98f) * 0.98f).coerceIn(0f, 1f)
        val b = (sCurve(bIn, 0.20f).pow(1.08f) * 0.89f).coerceIn(0f, 1f)
        val (sr, sg, sb) = splitTone(r, g, b, 0.014f, -0.008f, 0.022f, 0.072f, 0.032f, -0.068f)
        return saturate(sr, sg, sb, 1.16f)
    }

    // 8. Cyber Night — Neon cyan shadows & electric magenta highlights
    private fun cyberNight(rIn: Float, gIn: Float, bIn: Float): Triple<Float, Float, Float> {
        val r = sCurve(rIn, 0.44f)
        val g = sCurve(gIn, 0.40f)
        val b = sCurve(bIn, 0.42f)
        val (sr, sg, sb) = splitTone(r, g, b, -0.055f, 0.032f, 0.088f, 0.068f, -0.024f, 0.058f)
        return saturate(sr, sg, sb, 1.28f)
    }

    // 9. Bleach Bypass — Metallic high-contrast silver retention
    private fun bleachBypass(rIn: Float, gIn: Float, bIn: Float): Triple<Float, Float, Float> {
        val yIn = luma(rIn, gIn, bIn)
        // Soft-overlay self-blend like silver retention in lab processing
        fun overlay(base: Float, blend: Float): Float =
            if (base < 0.5f) 2f * base * blend else 1f - 2f * (1f - base) * (1f - blend)
        val r = mix(rIn, overlay(rIn, yIn), 0.72f)
        val g = mix(gIn, overlay(gIn, yIn), 0.72f)
        val b = mix(bIn, overlay(bIn, yIn), 0.72f)
        val (sr, sg, sb) = splitTone(r, g, b, -0.016f, -0.006f, 0.012f, -0.010f, 0.002f, 0.018f)
        return saturate(sr, sg, sb, 0.50f)
    }

    // 10. Noir B&W — Dramatic red-filtered monochrome film
    private fun noirBw(rIn: Float, gIn: Float, bIn: Float): Triple<Float, Float, Float> {
        // Red-orange filter weights deepen blue skies and give luminous skin tones
        val rawMono = (0.38f * rIn + 0.50f * gIn + 0.12f * bIn).coerceIn(0f, 1f)
        val film = (sCurve(rawMono, 0.62f).pow(1.04f) * 0.98f + 0.012f).coerceIn(0f, 1f)
        // Hairline cool-silver paper tint
        return Triple(
            (film * 0.992f).coerceIn(0f, 1f),
            film,
            (film * 1.008f).coerceIn(0f, 1f),
        )
    }
}
