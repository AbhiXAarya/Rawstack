package com.example.raw

import android.graphics.Bitmap
import com.example.data.SensorSettings
import com.example.data.SpektraFilmLook
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightweight, Spektrafilm-inspired optical emulation processor applied only to
 * exported 8-bit Rec.709 JPEG bitmaps (DNG stays 100% untouched RAW).
 *
 * Pipeline (zero `.cube` LUTs used during Spektra):
 *   `RAW → Rec.709 → (AgX | ACES | Neutral) → Spektra Film Look → Halation → Bloom → Grain`
 *
 * Zero-cost fast path: returns immediately when no Spektra look or effect is active.
 */
object SpektraEffectsProcessor {

    fun isActive(settings: SensorSettings): Boolean =
        settings.spektraEnabled && (
            (settings.spektraFilmLook != SpektraFilmLook.NONE && settings.spektraLookStrength > 0.001f) ||
                settings.spektraGrainIntensity > 0.001f ||
                settings.spektraHalationIntensity > 0.001f ||
                settings.spektraGlimmerglass > 0.001f ||
                settings.spektraMist > 0.001f
            )

    /** Strictly disables `.cube` 3D LUTs whenever Spektra is enabled with any active look or effect. */
    fun shouldBypassCubeLut(settings: SensorSettings): Boolean = isActive(settings)

    /**
     * Applies active Spektra effects in-place onto a mutable ARGB_8888 [bitmap].
     * If [bitmap] is immutable, returns a mutable copy with effects applied.
     */
    fun applyToBitmap(bitmap: Bitmap, settings: SensorSettings): Bitmap {
        if (!isActive(settings)) return bitmap
        val w = bitmap.width
        val h = bitmap.height
        if (w < 8 || h < 8) return bitmap

        val target = if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: return bitmap
        }

        val look = settings.spektraFilmLook
        val lookAmt = if (look != SpektraFilmLook.NONE) settings.spektraLookStrength.coerceIn(0f, 1f) else 0f
        val halAmt = settings.spektraHalationIntensity.coerceIn(0f, 1f)
        val halScale = settings.spektraHalationScale.coerceIn(0.5f, 2.5f)
        val glimAmt = settings.spektraGlimmerglass.coerceIn(0f, 1f)
        val mistAmt = settings.spektraMist.coerceIn(0f, 1f)
        val grainAmt = settings.spektraGrainIntensity.coerceIn(0f, 1f)
        val grainSat = settings.spektraGrainSaturation.coerceIn(0f, 1f)
        val grainSize = settings.spektraGrainSize.coerceIn(0.5f, 2.5f)

        val pixels = IntArray(w * h)
        target.getPixels(pixels, 0, w, 0, 0, w, h)

        // Apply Spektra Film Look curve first so Halation/Bloom/Grain react to the film stock response
        if (lookAmt > 0.001f) {
            ParallelExec.parallelRows(h) { yStart, yEnd ->
                for (y in yStart until yEnd) {
                    val rowOff = y * w
                    for (x in 0 until w) {
                        val idx = rowOff + x
                        val argb = pixels[idx]
                        val r0 = ((argb ushr 16) and 0xFF) * (1f / 255f)
                        val g0 = ((argb ushr 8) and 0xFF) * (1f / 255f)
                        val b0 = (argb and 0xFF) * (1f / 255f)

                        var r = r0
                        var g = g0
                        var b = b0
                        if (look.mono) {
                            // Classic red-weighted panchromatic silver-gelatin response
                            val lum = (0.38f * r + 0.48f * g + 0.14f * b).coerceIn(0f, 1f)
                            r = lum; g = lum; b = lum
                        }

                        // H&D toe lift, S-curve contrast, and gentle shoulder roll-off
                        r = applyFilmTone(r, look)
                        g = applyFilmTone(g, look)
                        b = applyFilmTone(b, look)

                        if (!look.mono) {
                            val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                            val shW = (1f - lum) * (1f - lum)
                            val hiW = lum * lum
                            r = (r + look.shadowR * shW + look.highR * hiW).coerceIn(0f, 1f)
                            g = (g + look.shadowG * shW + look.highG * hiW).coerceIn(0f, 1f)
                            b = (b + look.shadowB * shW + look.highB * hiW).coerceIn(0f, 1f)
                            val l2 = 0.2126f * r + 0.7152f * g + 0.0722f * b
                            r = (l2 + (r - l2) * look.saturation).coerceIn(0f, 1f)
                            g = (l2 + (g - l2) * look.saturation).coerceIn(0f, 1f)
                            b = (l2 + (b - l2) * look.saturation).coerceIn(0f, 1f)
                        }

                        val rf = (r0 + (r - r0) * lookAmt).coerceIn(0f, 1f)
                        val gf = (g0 + (g - g0) * lookAmt).coerceIn(0f, 1f)
                        val bf = (b0 + (b - b0) * lookAmt).coerceIn(0f, 1f)
                        pixels[idx] = (argb and 0xFF000000.toInt()) or
                            ((rf * 255f).roundToInt() shl 16) or
                            ((gf * 255f).roundToInt() shl 8) or
                            (bf * 255f).roundToInt()
                    }
                }
            }
        }

        val needHalation = halAmt > 0.001f
        val needGlimmer = glimAmt > 0.001f
        val needMist = mistAmt > 0.001f

        // Downsampled 1/4-res buffers for Halation & Glimmerglass (16× fewer pixels to blur!)
        var halMap: FloatArray? = null
        var halW = 0
        var halH = 0
        var glimMap: FloatArray? = null
        var glimW = 0
        var glimH = 0
        var mistMap: FloatArray? = null
        var mistW = 0
        var mistH = 0

        if (needHalation || needGlimmer) {
            val dw = (w / 4).coerceAtLeast(4)
            val dh = (h / 4).coerceAtLeast(4)
            val baseHal = if (needHalation) FloatArray(dw * dh) else null
            val baseGlim = if (needGlimmer) FloatArray(dw * dh * 3) else null

            ParallelExec.parallelRows(dh) { yStart, yEnd ->
                for (dy in yStart until yEnd) {
                    val sy0 = (dy * 4).coerceAtMost(h - 1)
                    val sy1 = (sy0 + 2).coerceAtMost(h - 1)
                    val dstRow = dy * dw
                    for (dx in 0 until dw) {
                        val sx0 = (dx * 4).coerceAtMost(w - 1)
                        val sx1 = (sx0 + 2).coerceAtMost(w - 1)

                        // Fast 2×2 tap average in each 4×4 block
                        val p0 = pixels[sy0 * w + sx0]
                        val p1 = pixels[sy0 * w + sx1]
                        val p2 = pixels[sy1 * w + sx0]
                        val p3 = pixels[sy1 * w + sx1]
                        val r = (((p0 ushr 16) and 0xFF) + ((p1 ushr 16) and 0xFF) +
                            ((p2 ushr 16) and 0xFF) + ((p3 ushr 16) and 0xFF)) * (0.25f / 255f)
                        val g = (((p0 ushr 8) and 0xFF) + ((p1 ushr 8) and 0xFF) +
                            ((p2 ushr 8) and 0xFF) + ((p3 ushr 8) and 0xFF)) * (0.25f / 255f)
                        val b = ((p0 and 0xFF) + (p1 and 0xFF) +
                            (p2 and 0xFF) + (p3 and 0xFF)) * (0.25f / 255f)

                        val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                        val di = dstRow + dx

                        if (baseHal != null) {
                            // Red-biased anti-halation threshold (strong around clipped specular lights)
                            val spec = max(luma, r * 0.96f)
                            val mask = smoothstep(0.66f, 0.98f, spec)
                            baseHal[di] = mask * mask * (0.65f + 0.35f * r)
                        }
                        if (baseGlim != null) {
                            // Glimmerglass: crisp high-key pearlescent specular bloom
                            val mask = smoothstep(0.62f, 1.0f, luma)
                            val weight = mask * mask
                            val o = di * 3
                            baseGlim[o] = r * weight
                            baseGlim[o + 1] = g * weight
                            baseGlim[o + 2] = b * weight
                        }
                    }
                }
            }

            if (baseHal != null) {
                val radius = (max(2, (min(dw, dh) * 0.011f * halScale).roundToInt())).coerceIn(2, 24)
                blurSingleChannelSeparable(baseHal, dw, dh, radius, passes = 2)
                halMap = baseHal
                halW = dw
                halH = dh
            }
            if (baseGlim != null) {
                val radius = (max(2, (min(dw, dh) * 0.013f).roundToInt())).coerceIn(2, 20)
                blurRgbSeparable(baseGlim, dw, dh, radius, passes = 2)
                glimMap = baseGlim
                glimW = dw
                glimH = dh
            }
        }

        // Eighth-res buffer for broader atmospheric Mist veil
        if (needMist) {
            val mw = (w / 8).coerceAtLeast(4)
            val mh = (h / 8).coerceAtLeast(4)
            val baseMist = FloatArray(mw * mh * 3)

            ParallelExec.parallelRows(mh) { yStart, yEnd ->
                for (dy in yStart until yEnd) {
                    val sy0 = (dy * 8).coerceAtMost(h - 1)
                    val sy1 = (sy0 + 4).coerceAtMost(h - 1)
                    val dstRow = dy * mw
                    for (dx in 0 until mw) {
                        val sx0 = (dx * 8).coerceAtMost(w - 1)
                        val sx1 = (sx0 + 4).coerceAtMost(w - 1)

                        val p0 = pixels[sy0 * w + sx0]
                        val p1 = pixels[sy0 * w + sx1]
                        val p2 = pixels[sy1 * w + sx0]
                        val p3 = pixels[sy1 * w + sx1]
                        val r = (((p0 ushr 16) and 0xFF) + ((p1 ushr 16) and 0xFF) +
                            ((p2 ushr 16) and 0xFF) + ((p3 ushr 16) and 0xFF)) * (0.25f / 255f)
                        val g = (((p0 ushr 8) and 0xFF) + ((p1 ushr 8) and 0xFF) +
                            ((p2 ushr 8) and 0xFF) + ((p3 ushr 8) and 0xFF)) * (0.25f / 255f)
                        val b = ((p0 and 0xFF) + (p1 and 0xFF) +
                            (p2 and 0xFF) + (p3 and 0xFF)) * (0.25f / 255f)

                        val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                        // Mist starts blooming softer/lower than Glimmerglass for dreamy atmosphere
                        val mask = smoothstep(0.32f, 0.96f, luma)
                        val o = (dstRow + dx) * 3
                        baseMist[o] = r * mask
                        baseMist[o + 1] = g * mask
                        baseMist[o + 2] = b * mask
                    }
                }
            }

            val radius = (max(3, (min(mw, mh) * 0.030f).roundToInt())).coerceIn(3, 28)
            blurRgbSeparable(baseMist, mw, mh, radius, passes = 2)
            mistMap = baseMist
            mistW = mw
            mistH = mh
        }

        // Composite Halation + Glimmerglass + Mist + RMS-weighted Film Grain in parallel
        val grainCell = max(1, (grainSize * (min(w, h) / 1400f).coerceAtLeast(1f)).roundToInt())
        val grainAmp = grainAmt * 0.085f
        val halGain = halAmt * 0.95f
        val glimGain = glimAmt * 0.62f
        val mistGain = mistAmt * 0.50f
        val mistLift = mistAmt * 0.032f

        val hMap = halMap
        val gMap = glimMap
        val mMap = mistMap

        ParallelExec.parallelRows(h) { yStart, yEnd ->
            val halScaleX = if (halW > 1) (halW - 1).toFloat() / (w - 1).coerceAtLeast(1) else 0f
            val halScaleY = if (halH > 1) (halH - 1).toFloat() / (h - 1).coerceAtLeast(1) else 0f
            val glimScaleX = if (glimW > 1) (glimW - 1).toFloat() / (w - 1).coerceAtLeast(1) else 0f
            val glimScaleY = if (glimH > 1) (glimH - 1).toFloat() / (h - 1).coerceAtLeast(1) else 0f
            val mistScaleX = if (mistW > 1) (mistW - 1).toFloat() / (w - 1).coerceAtLeast(1) else 0f
            val mistScaleY = if (mistH > 1) (mistH - 1).toFloat() / (h - 1).coerceAtLeast(1) else 0f

            for (y in yStart until yEnd) {
                val rowOff = y * w
                val gy = y / grainCell
                val hfy = y * halScaleY
                val gfy = y * glimScaleY
                val mfy = y * mistScaleY

                for (x in 0 until w) {
                    val idx = rowOff + x
                    val argb = pixels[idx]
                    var r = ((argb ushr 16) and 0xFF) * (1f / 255f)
                    var g = ((argb ushr 8) and 0xFF) * (1f / 255f)
                    var b = (argb and 0xFF) * (1f / 255f)

                    // 1. Halation — red-orange scatter behind emulsion (screen blend)
                    if (hMap != null) {
                        val hVal = sampleBilinear1(hMap, halW, halH, x * halScaleX, hfy) * halGain
                        if (hVal > 0.0005f) {
                            val hr = (hVal * 1.00f).coerceIn(0f, 1f)
                            val hg = (hVal * 0.33f).coerceIn(0f, 1f)
                            val hb = (hVal * 0.06f).coerceIn(0f, 1f)
                            r = 1f - (1f - r) * (1f - hr)
                            g = 1f - (1f - g) * (1f - hg)
                            b = 1f - (1f - b) * (1f - hb)
                        }
                    }

                    // 2. Glimmerglass — pearlescent specular diffusion glow
                    if (gMap != null) {
                        val gx = x * glimScaleX
                        val gr = sampleBilinearRgb(gMap, glimW, glimH, gx, gfy, 0) * glimGain
                        val gg = sampleBilinearRgb(gMap, glimW, glimH, gx, gfy, 1) * glimGain
                        val gb = sampleBilinearRgb(gMap, glimW, glimH, gx, gfy, 2) * glimGain
                        // Slight pearlescent warmth without shifting midtone contrast
                        r = 1f - (1f - r) * (1f - (gr * 1.02f).coerceIn(0f, 1f))
                        g = 1f - (1f - g) * (1f - (gg * 1.00f).coerceIn(0f, 1f))
                        b = 1f - (1f - b) * (1f - (gb * 0.96f).coerceIn(0f, 1f))
                    }

                    // 3. Mist — atmospheric highlight veil + subtle shadow black-lift
                    if (mMap != null) {
                        val mx = x * mistScaleX
                        val mr = sampleBilinearRgb(mMap, mistW, mistH, mx, mfy, 0) * mistGain
                        val mg = sampleBilinearRgb(mMap, mistW, mistH, mx, mfy, 1) * mistGain
                        val mb = sampleBilinearRgb(mMap, mistW, mistH, mx, mfy, 2) * mistGain
                        r = r * (1f - mistLift) + mistLift
                        g = g * (1f - mistLift) + mistLift
                        b = b * (1f - mistLift) + mistLift
                        r = 1f - (1f - r) * (1f - mr.coerceIn(0f, 1f))
                        g = 1f - (1f - g) * (1f - mg.coerceIn(0f, 1f))
                        b = 1f - (1f - b) * (1f - mb.coerceIn(0f, 1f))
                    }

                    // 4. Film Grain — RMS-weighted silver halide / dye-cloud grain
                    if (grainAmt > 0.001f) {
                        val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                        // Bell-shaped RMS curve: peaks in mid-shadows/midtones, quiet in clipped highs & pure blacks
                        val env = (0.28f + 0.72f * (4f * luma * (1f - luma))).coerceIn(0f, 1f) *
                            (1f - 0.55f * smoothstep(0.75f, 1.0f, luma))
                        val gx = x / grainCell
                        val nMono = hashSigned(gx, gy, 0x9E3779B9.toInt())
                        val delta = grainAmp * env
                        if (grainSat > 0.001f) {
                            val nR = hashSigned(gx, gy, 0x85EBCA6B.toInt())
                            val nG = hashSigned(gx, gy, 0xC2B2AE35.toInt())
                            val nB = hashSigned(gx, gy, 0x27D4EB2F.toInt())
                            r += (nMono + (nR - nMono) * grainSat) * delta
                            g += (nMono + (nG - nMono) * grainSat) * delta
                            b += (nMono + (nB - nMono) * grainSat) * delta
                        } else {
                            val gOff = nMono * delta
                            r += gOff
                            g += gOff
                            b += gOff
                        }
                    }

                    val ri = (r * 255f).roundToInt().coerceIn(0, 255)
                    val gi = (g * 255f).roundToInt().coerceIn(0, 255)
                    val bi = (b * 255f).roundToInt().coerceIn(0, 255)
                    pixels[idx] = (argb and 0xFF000000.toInt()) or (ri shl 16) or (gi shl 8) or bi
                }
            }
        }

        target.setPixels(pixels, 0, w, 0, 0, w, h)
        return target
    }

    private fun applyFilmTone(v: Float, look: SpektraFilmLook): Float {
        val c = v.coerceIn(0f, 1f)
        val s = c * c * (3f - 2f * c)
        val contrasted = c + (s - c) * look.contrast
        val rolled = contrasted * (1f - look.shoulderRolloff * contrasted * contrasted)
        val span = (1f - look.shoulderRolloff).coerceAtLeast(0.5f)
        val norm = (rolled / span).coerceIn(0f, 1f)
        return (look.toeLift + norm * (1f - look.toeLift)).coerceIn(0f, 1f)
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Fast deterministic triangle-distributed hash in [-1, 1] (organic bell-shaped grain, no banding). */
    private fun hashSigned(x: Int, y: Int, seed: Int): Float {
        var h1 = x * 374761393 + y * 668265263 + seed
        h1 = (h1 xor (h1 ushr 13)) * 1274126177
        h1 = h1 xor (h1 ushr 16)
        var h2 = h1 * 1597334677 + 1013904223
        h2 = h2 xor (h2 ushr 15)
        val u1 = (h1 and 0xFFFF) * (1f / 65535f)
        val u2 = (h2 and 0xFFFF) * (1f / 65535f)
        return (u1 + u2) - 1f
    }

    private fun sampleBilinear1(buf: FloatArray, w: Int, h: Int, fx: Float, fy: Float): Float {
        val x0 = fx.toInt().coerceIn(0, w - 1)
        val y0 = fy.toInt().coerceIn(0, h - 1)
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = (fx - x0).coerceIn(0f, 1f)
        val ty = (fy - y0).coerceIn(0f, 1f)
        val r0 = y0 * w
        val r1 = y1 * w
        val top = buf[r0 + x0] + (buf[r0 + x1] - buf[r0 + x0]) * tx
        val bot = buf[r1 + x0] + (buf[r1 + x1] - buf[r1 + x0]) * tx
        return top + (bot - top) * ty
    }

    private fun sampleBilinearRgb(buf: FloatArray, w: Int, h: Int, fx: Float, fy: Float, c: Int): Float {
        val x0 = fx.toInt().coerceIn(0, w - 1)
        val y0 = fy.toInt().coerceIn(0, h - 1)
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = (fx - x0).coerceIn(0f, 1f)
        val ty = (fy - y0).coerceIn(0f, 1f)
        val i00 = (y0 * w + x0) * 3 + c
        val i10 = (y0 * w + x1) * 3 + c
        val i01 = (y1 * w + x0) * 3 + c
        val i11 = (y1 * w + x1) * 3 + c
        val top = buf[i00] + (buf[i10] - buf[i00]) * tx
        val bot = buf[i01] + (buf[i11] - buf[i01]) * tx
        return top + (bot - top) * ty
    }

    private fun blurSingleChannelSeparable(data: FloatArray, w: Int, h: Int, radius: Int, passes: Int) {
        val tmp = FloatArray(w * h)
        val inv = 1f / (radius * 2 + 1).toFloat()
        repeat(passes) {
            // Horizontal sliding-window box blur
            for (y in 0 until h) {
                val row = y * w
                var sum = data[row] * (radius + 1)
                for (i in 1..radius) sum += data[row + min(w - 1, i)]
                for (x in 0 until w) {
                    tmp[row + x] = sum * inv
                    val addX = min(w - 1, x + radius + 1)
                    val subX = max(0, x - radius)
                    sum += data[row + addX] - data[row + subX]
                }
            }
            // Vertical sliding-window box blur
            for (x in 0 until w) {
                var sum = tmp[x] * (radius + 1)
                for (i in 1..radius) sum += tmp[min(h - 1, i) * w + x]
                for (y in 0 until h) {
                    data[y * w + x] = sum * inv
                    val addY = min(h - 1, y + radius + 1)
                    val subY = max(0, y - radius)
                    sum += tmp[addY * w + x] - tmp[subY * w + x]
                }
            }
        }
    }

    private fun blurRgbSeparable(data: FloatArray, w: Int, h: Int, radius: Int, passes: Int) {
        val tmp = FloatArray(w * h * 3)
        val inv = 1f / (radius * 2 + 1).toFloat()
        repeat(passes) {
            for (y in 0 until h) {
                val row = y * w * 3
                var sr = data[row] * (radius + 1)
                var sg = data[row + 1] * (radius + 1)
                var sb = data[row + 2] * (radius + 1)
                for (i in 1..radius) {
                    val o = row + min(w - 1, i) * 3
                    sr += data[o]
                    sg += data[o + 1]
                    sb += data[o + 2]
                }
                for (x in 0 until w) {
                    val dst = row + x * 3
                    tmp[dst] = sr * inv
                    tmp[dst + 1] = sg * inv
                    tmp[dst + 2] = sb * inv
                    val a = row + min(w - 1, x + radius + 1) * 3
                    val s = row + max(0, x - radius) * 3
                    sr += data[a] - data[s]
                    sg += data[a + 1] - data[s + 1]
                    sb += data[a + 2] - data[s + 2]
                }
            }
            for (x in 0 until w) {
                val col = x * 3
                var sr = tmp[col] * (radius + 1)
                var sg = tmp[col + 1] * (radius + 1)
                var sb = tmp[col + 2] * (radius + 1)
                for (i in 1..radius) {
                    val o = min(h - 1, i) * w * 3 + col
                    sr += tmp[o]
                    sg += tmp[o + 1]
                    sb += tmp[o + 2]
                }
                for (y in 0 until h) {
                    val dst = y * w * 3 + col
                    data[dst] = sr * inv
                    data[dst + 1] = sg * inv
                    data[dst + 2] = sb * inv
                    val a = min(h - 1, y + radius + 1) * w * 3 + col
                    val s = max(0, y - radius) * w * 3 + col
                    sr += tmp[a] - tmp[s]
                    sg += tmp[a + 1] - tmp[s + 1]
                    sb += tmp[a + 2] - tmp[s + 2]
                }
            }
        }
    }
}
