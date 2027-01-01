package com.example.video

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

/**
 * Pure Kotlin math helpers for Camera2 10-bit / Log hardware video recording:
 *  - Custom logarithmic `TONEMAP_CURVE` builder (`blackFloor = 0.06f`, `strength = 9.0f`)
 *    matching Camera2 `[x0, y0, x1, y1, ...]` interleaved layout, safely capped to
 *    `TONEMAP_MAX_CURVE_POINTS`.
 *  - Frame-rate-safe manual shutter clamping (`exposure <= 1 / fps`) so recording never drops frames.
 *  - Target FPS range picker (`[24, 24]` / `[30, 30]` with graceful closest fallback).
 *  - Recording timer formatting (`MM:SS`).
 */
object LogTonemapBuilder {

    const val DEFAULT_BLACK_FLOOR = 0.06f
    const val DEFAULT_STRENGTH = 9.0f
    const val TARGET_CURVE_POINTS = 64

    /**
     * Evaluates `y = blackFloor + (1 - blackFloor) * (ln(1 + strength * x) / ln(1 + strength))`
     * clamped safely to `[0.0, 1.0]`.
     */
    fun evalLogCurve(
        x: Float,
        blackFloor: Float = DEFAULT_BLACK_FLOOR,
        strength: Float = DEFAULT_STRENGTH,
    ): Float {
        val xc = x.coerceIn(0f, 1f)
        val bf = blackFloor.coerceIn(0f, 0.45f)
        val s = strength.coerceAtLeast(0.01f)
        val denom = ln(1.0 + s.toDouble())
        val norm = if (denom > 1e-9) (ln(1.0 + s.toDouble() * xc.toDouble()) / denom) else xc.toDouble()
        return (bf + (1f - bf) * norm.toFloat()).coerceIn(0f, 1f)
    }

    /**
     * Builds an interleaved `[x0, y0, x1, y1, ...]` curve array of `min(64, maxCurvePoints)` pairs
     * (at least 2 pairs) suitable for `TonemapCurve(r, g, b)`.
     */
    fun buildInterleavedCurve(
        maxCurvePoints: Int = TARGET_CURVE_POINTS,
        blackFloor: Float = DEFAULT_BLACK_FLOOR,
        strength: Float = DEFAULT_STRENGTH,
    ): FloatArray {
        val count = min(TARGET_CURVE_POINTS, maxCurvePoints.coerceAtLeast(2))
        val out = FloatArray(count * 2)
        val invMax = 1f / (count - 1).toFloat()
        for (i in 0 until count) {
            val x = if (i == count - 1) 1f else i * invMax
            val y = if (i == count - 1) 1f else evalLogCurve(x, blackFloor, strength)
            out[i * 2] = x
            out[i * 2 + 1] = y
        }
        return out
    }

    /**
     * Clamps manual shutter time so a single frame exposure never exceeds the target frame period
     * (`1 / targetFps`), preventing dropped frames in 24 fps or 30 fps hardware video capture.
     */
    fun clampManualShutterForFps(
        shutterNs: Long,
        targetFps: Int,
        minExposureNs: Long = 100_000L,
        maxExposureNs: Long = 4_000_000_000L,
    ): Long {
        val fps = targetFps.coerceIn(1, 240)
        val framePeriodNs = 1_000_000_000L / fps.toLong()
        val effectiveMax = min(maxExposureNs.coerceAtLeast(minExposureNs), framePeriodNs)
        val effectiveMin = min(minExposureNs.coerceAtLeast(1L), effectiveMax)
        return shutterNs.coerceIn(effectiveMin, effectiveMax)
    }

    /**
     * Selects an exact locked `[targetFps, targetFps]` AE FPS range when available,
     * otherwise picks the tightest range containing `targetFps` (or closest upper bound).
     */
    fun chooseBestFpsRange(
        available: List<Pair<Int, Int>>,
        targetFps: Int,
    ): Pair<Int, Int> {
        if (available.isEmpty()) return targetFps to targetFps
        // 1. Exact locked range [24, 24] or [30, 30]
        available.firstOrNull { it.first == targetFps && it.second == targetFps }?.let { return it }
        // 2. Fixed-max range ending at targetFps, preferring highest lower bound (tightest window)
        available
            .filter { it.second == targetFps && it.first <= targetFps }
            .maxByOrNull { it.first }
            ?.let { return it }
        // 3. Any range containing targetFps, preferring smallest span then closest upper bound
        available
            .filter { targetFps in it.first..it.second }
            .minWithOrNull(
                compareBy<Pair<Int, Int>> { it.second - it.first }
                    .thenBy { abs(it.second - targetFps) },
            )
            ?.let { return it }
        // 4. Closest available range by upper bound then span
        return available.minWithOrNull(
            compareBy<Pair<Int, Int>> { abs(it.second - targetFps) }
                .thenBy { it.second - it.first },
        ) ?: (targetFps to targetFps)
    }

    /**
     * Formats elapsed milliseconds as `MM:SS` (or `H:MM:SS` for >= 1 hour).
     */
    fun formatRecordingTime(elapsedMs: Long): String {
        val totalSec = (elapsedMs.coerceAtLeast(0L) / 1000L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            "%d:%02d:%02d".format(hours, mins, secs)
        } else {
            "%02d:%02d".format(mins, secs)
        }
    }

    /**
     * Picks the best available Camera2 video size preserving the target aspect ratio
     * (fixing front-camera fallbacks where a larger 4:3 size would otherwise beat 16:9).
     * Filters by hardware encoder size support when provided.
     */
    fun pickBestVideoSize(
        available: List<Pair<Int, Int>>,
        targetWidth: Int,
        targetHeight: Int,
        isSupportedByEncoder: ((Int, Int) -> Boolean)? = null,
    ): Pair<Int, Int> {
        if (available.isEmpty()) return targetWidth to targetHeight
        val candidates = if (isSupportedByEncoder != null) {
            available.filter { isSupportedByEncoder(it.first, it.second) }.ifEmpty { available }
        } else {
            available
        }

        // 1. Exact native match
        candidates.firstOrNull { it.first == targetWidth && it.second == targetHeight }?.let { return it }

        val targetRatio = targetWidth.toFloat() / targetHeight.coerceAtLeast(1).toFloat()
        val targetArea = targetWidth.toLong() * targetHeight.toLong()

        fun ratioDiff(sz: Pair<Int, Int>): Float {
            val r = sz.first.toFloat() / sz.second.coerceAtLeast(1).toFloat()
            return abs(r - targetRatio)
        }

        // 2. Same aspect ratio (within 0.06 tolerance) not exceeding requested dimensions
        val sameRatioUnder = candidates.filter {
            ratioDiff(it) <= 0.06f && it.first <= targetWidth && it.second <= targetHeight
        }
        sameRatioUnder.maxByOrNull { it.first.toLong() * it.second.toLong() }?.let { return it }

        // 3. Same aspect ratio (any size, preferring largest <= closest to target area)
        val sameRatioAny = candidates.filter { ratioDiff(it) <= 0.06f }
        sameRatioAny.minByOrNull { abs(it.first.toLong() * it.second.toLong() - targetArea) }?.let { return it }

        // 4. Close cinema aspect ratio (within 0.15 tolerance) preferring highest resolution up to target
        val closeRatio = candidates.filter { ratioDiff(it) <= 0.15f }
        if (closeRatio.isNotEmpty()) {
            val under = closeRatio.filter { it.first <= targetWidth && it.second <= targetHeight }
            return (under.ifEmpty { closeRatio }).maxByOrNull { it.first.toLong() * it.second.toLong() }!!
        }

        // 5. Fallback: closest overall aspect ratio, tie-broken by area closest to target
        return candidates.minWithOrNull(
            compareBy<Pair<Int, Int>> { ratioDiff(it) }
                .thenBy { abs(it.first.toLong() * it.second.toLong() - targetArea) },
        ) ?: (targetWidth to targetHeight)
    }

    /**
     * Returns the display width/height aspect ratio for an unstretched video preview.
     * In portrait handheld hold, a landscape sensor buffer (e.g. 3968×1664) is rotated 90°
     * so its rendered aspect ratio is `height / width` (~0.419f).
     */
    fun computePreviewFitAspect(
        videoWidth: Int,
        videoHeight: Int,
        portraitHold: Boolean = true,
    ): Float {
        val w = videoWidth.coerceAtLeast(1).toFloat()
        val h = videoHeight.coerceAtLeast(1).toFloat()
        val shortSide = min(w, h)
        val longSide = maxOf(w, h)
        return if (portraitHold) shortSide / longSide else longSide / shortSide
    }
}
