package com.example.raw

/**
 * Automatic ISO-driven Noise Reduction & temporal frame-merging plan for Photo mode.
 *
 * Frame merging rules:
 *  - ISO <= 200      -> 1 frame (single shot, no merge)
 *  - ISO 201..399    -> 3 frames merged
 *  - ISO == 400      -> 4 frames merged
 *  - ISO 401..600    -> 5 frames merged
 *  - ISO 601..1000   -> 6 frames merged
 *  - ISO > 1000      -> 8 frames merged
 *
 * Denoise rules:
 *  - Luminance NR: 0% (ISO <= 400), 50% (ISO 401..1000), 100% (ISO > 1000)
 *  - Chroma NR:    always 100% (leak-free joint edge-aware YCbCr filter)
 */
data class SmartPhotoNrPlan(
    val iso: Int,
    val frameCount: Int,
    val luminanceStrength: Float,
    val chromaStrength: Float = 1.0f,
) {
    val usesTemporalMerge: Boolean get() = frameCount > 1

    fun summaryLabel(): String {
        val lumaPct = (luminanceStrength * 100f).toInt()
        val chromaPct = (chromaStrength * 100f).toInt()
        return if (usesTemporalMerge) {
            "ISO $iso · ${frameCount}F · L$lumaPct% · C$chromaPct%"
        } else {
            "ISO $iso · 1F · L$lumaPct% · C$chromaPct%"
        }
    }
}

object SmartPhotoNrPolicy {
    fun forIso(rawIso: Int): SmartPhotoNrPlan {
        val iso = rawIso.coerceAtLeast(1)
        val frames = when {
            iso <= 200 -> 1
            iso < 400 -> 3
            iso == 400 -> 4
            iso <= 600 -> 5
            iso <= 1000 -> 6
            else -> 8
        }
        val luma = when {
            iso <= 400 -> 0f
            iso <= 1000 -> 0.5f
            else -> 1.0f
        }
        return SmartPhotoNrPlan(
            iso = iso,
            frameCount = frames,
            luminanceStrength = luma,
            chromaStrength = 1.0f,
        )
    }
}
