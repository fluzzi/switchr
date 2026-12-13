package com.switchr.app.iconpack

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 2A: Pure JVM dominant accent extractor operating on ARGB_8888 pixel arrays.
 * Guarantees an opaque ARGB accent (alpha == 0xFF) even for fully transparent, pure black,
 * pure white, or monochrome inputs.
 */
object IconAccentExtractor {
    private const val HUE_BUCKETS = 36
    private const val MIN_SAMPLE_ALPHA = 64
    private const val MIN_CHROMATIC_SATURATION = 0.18f
    private const val MIN_CHROMATIC_LIGHTNESS = 0.12f
    private const val MAX_CHROMATIC_LIGHTNESS = 0.88f
    private const val OUTPUT_CHROMATIC_MIN_L = 0.30f
    private const val OUTPUT_CHROMATIC_MAX_L = 0.75f
    private const val OUTPUT_ACHROMATIC_MIN_L = 0.32f
    private const val OUTPUT_ACHROMATIC_MAX_L = 0.72f
    private const val TARGET_SAMPLE_GRID = 40

    private val FALLBACK_TONAL_PALETTE: IntArray = intArrayOf(
        0xFF3F51B5.toInt(),
        0xFF00897B.toInt(),
        0xFF1E88E5.toInt(),
        0xFF8E24AA.toInt(),
        0xFFE53935.toInt(),
        0xFFF4511E.toInt(),
        0xFF43A047.toInt(),
        0xFF00ACC1.toInt(),
        0xFF5E35B1.toInt(),
        0xFFD81B60.toInt(),
        0xFF6D4C41.toInt(),
        0xFF546E7A.toInt(),
    )

    fun extractAccentColorArgb(
        widthPx: Int,
        heightPx: Int,
        argbPixels: IntArray,
        fallbackKey: String = "",
    ): Int {
        if (widthPx <= 0 || heightPx <= 0 || argbPixels.isEmpty()) {
            return deterministicFallbackColor(fallbackKey)
        }
        val expectedPixels = widthPx.toLong() * heightPx.toLong()
        if (argbPixels.size.toLong() < expectedPixels) {
            return deterministicFallbackColor(fallbackKey)
        }

        val stride = maxOf(1, minOf(widthPx, heightPx) / TARGET_SAMPLE_GRID)
        val bucketWeight = DoubleArray(HUE_BUCKETS)
        val bucketSumR = DoubleArray(HUE_BUCKETS)
        val bucketSumG = DoubleArray(HUE_BUCKETS)
        val bucketSumB = DoubleArray(HUE_BUCKETS)

        var opaqueSampleCount = 0
        var achromaticSumR = 0.0
        var achromaticSumG = 0.0
        var achromaticSumB = 0.0
        val hsl = FloatArray(3)

        var y = 0
        while (y < heightPx) {
            val rowOffset = y * widthPx
            var x = 0
            while (x < widthPx) {
                val px = argbPixels[rowOffset + x]
                val alpha = (px ushr 24) and 0xFF
                if (alpha >= MIN_SAMPLE_ALPHA) {
                    val r = (px ushr 16) and 0xFF
                    val g = (px ushr 8) and 0xFF
                    val b = px and 0xFF
                    opaqueSampleCount++
                    achromaticSumR += r
                    achromaticSumG += g
                    achromaticSumB += b

                    rgbToHsl(r, g, b, hsl)
                    val h = hsl[0]
                    val s = hsl[1]
                    val l = hsl[2]
                    if (s >= MIN_CHROMATIC_SATURATION &&
                        l in MIN_CHROMATIC_LIGHTNESS..MAX_CHROMATIC_LIGHTNESS
                    ) {
                        val bucket = ((h / 10f).toInt()).coerceIn(0, HUE_BUCKETS - 1)
                        val weight = 1.0 + (2.0 * s) + (0.5 * (1.0 - abs(l - 0.5f) * 2.0))
                        bucketWeight[bucket] += weight
                        bucketSumR[bucket] += r * weight
                        bucketSumG[bucket] += g * weight
                        bucketSumB[bucket] += b * weight
                    }
                }
                x += stride
            }
            y += stride
        }

        if (opaqueSampleCount == 0) {
            return deterministicFallbackColor(fallbackKey)
        }

        var bestBucket = -1
        var bestWeight = 0.0
        for (i in 0 until HUE_BUCKETS) {
            if (bucketWeight[i] > bestWeight) {
                bestWeight = bucketWeight[i]
                bestBucket = i
            }
        }

        if (bestBucket >= 0 && bestWeight > 0.0) {
            val meanR = (bucketSumR[bestBucket] / bestWeight).roundToInt().coerceIn(0, 255)
            val meanG = (bucketSumG[bestBucket] / bestWeight).roundToInt().coerceIn(0, 255)
            val meanB = (bucketSumB[bestBucket] / bestWeight).roundToInt().coerceIn(0, 255)
            rgbToHsl(meanR, meanG, meanB, hsl)
            val normalizedS = maxOf(hsl[1], 0.25f)
            val normalizedL = hsl[2].coerceIn(OUTPUT_CHROMATIC_MIN_L, OUTPUT_CHROMATIC_MAX_L)
            return hslToOpaqueArgb(hsl[0], normalizedS, normalizedL)
        }

        val meanR = (achromaticSumR / opaqueSampleCount).roundToInt().coerceIn(0, 255)
        val meanG = (achromaticSumG / opaqueSampleCount).roundToInt().coerceIn(0, 255)
        val meanB = (achromaticSumB / opaqueSampleCount).roundToInt().coerceIn(0, 255)
        rgbToHsl(meanR, meanG, meanB, hsl)
        val clampedL = hsl[2].coerceIn(OUTPUT_ACHROMATIC_MIN_L, OUTPUT_ACHROMATIC_MAX_L)
        return hslToOpaqueArgb(hsl[0], hsl[1], clampedL)
    }

    fun deterministicFallbackColor(key: String): Int {
        val hash = IconCompositionPlanner.fnv1a32(key)
        val idx = Integer.remainderUnsigned(hash, FALLBACK_TONAL_PALETTE.size)
        return FALLBACK_TONAL_PALETTE[idx]
    }

    internal fun rgbToHsl(r: Int, g: Int, b: Int, out: FloatArray) {
        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f

        val max = maxOf(rf, gf, bf)
        val min = minOf(rf, gf, bf)
        val delta = max - min
        val l = (max + min) * 0.5f

        val s: Float
        val h: Float
        if (delta == 0f) {
            s = 0f
            h = 0f
        } else {
            s = if (l > 0.5f) delta / (2f - max - min) else delta / (max + min)
            val rawH = when (max) {
                rf -> ((gf - bf) / delta) + (if (gf < bf) 6f else 0f)
                gf -> ((bf - rf) / delta) + 2f
                else -> ((rf - gf) / delta) + 4f
            }
            h = (rawH * 60f).let { if (it < 0f) it + 360f else it }
        }
        out[0] = h.coerceIn(0f, 360f)
        out[1] = s.coerceIn(0f, 1f)
        out[2] = l.coerceIn(0f, 1f)
    }

    internal fun hslToOpaqueArgb(h: Float, s: Float, l: Float): Int {
        val clampedS = s.coerceIn(0f, 1f)
        val clampedL = l.coerceIn(0f, 1f)
        val c = (1f - abs(2f * clampedL - 1f)) * clampedS
        val hPrime = ((h % 360f) + 360f) % 360f / 60f
        val x = c * (1f - abs((hPrime % 2f) - 1f))
        val m = clampedL - c * 0.5f

        val (r1, g1, b1) = when {
            hPrime < 1f -> Triple(c, x, 0f)
            hPrime < 2f -> Triple(x, c, 0f)
            hPrime < 3f -> Triple(0f, c, x)
            hPrime < 4f -> Triple(0f, x, c)
            hPrime < 5f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }

        val r = ((r1 + m) * 255f).roundToInt().coerceIn(0, 255)
        val g = ((g1 + m) * 255f).roundToInt().coerceIn(0, 255)
        val b = ((b1 + m) * 255f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}
