package com.switchr.app.iconpack

import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt

enum class MaskBlendOp {
    DST_OUT,
    DST_IN,
}

data class IntBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    init {
        require(right >= left) { "right ($right) must be >= left ($left)" }
        require(bottom >= top) { "bottom ($bottom) must be >= top ($top)" }
    }

    val width: Int
        get() = right - left

    val height: Int
        get() = bottom - top
}

sealed interface IconCompositionStep {
    data class DrawIconBack(
        val drawableName: String,
        val bounds: IntBounds,
    ) : IconCompositionStep

    data object BeginIsolatedLayer : IconCompositionStep

    data class DrawBaseApp(
        val bounds: IntBounds,
    ) : IconCompositionStep

    data class ApplyIconMask(
        val drawableName: String,
        val bounds: IntBounds,
        val blendOp: MaskBlendOp,
    ) : IconCompositionStep

    data object EndIsolatedLayer : IconCompositionStep

    data class DrawIconUpon(
        val drawableName: String,
        val bounds: IntBounds,
    ) : IconCompositionStep
}

data class IconCompositionPlan(
    val targetSizePx: Int,
    val steps: List<IconCompositionStep>,
) {
    init {
        require(targetSizePx > 0) { "targetSizePx ($targetSizePx) must be > 0" }
    }
}

object MaskPolarityDetector {
    private const val CENTER_OPAQUE_ALPHA_THRESHOLD = 128

    fun detect(
        widthPx: Int,
        heightPx: Int,
        argbPixels: IntArray,
    ): MaskBlendOp {
        require(widthPx > 0 && heightPx > 0) {
            "Mask dimensions must be > 0: ${widthPx}x$heightPx"
        }
        require(argbPixels.size == widthPx * heightPx) {
            "argbPixels length (${argbPixels.size}) must equal width*height (${widthPx * heightPx})"
        }

        fun alphaAt(x: Int, y: Int): Int = (argbPixels[y * widthPx + x] ushr 24) and 0xFF

        val cornersTransparent = alphaAt(0, 0) == 0 &&
            alphaAt(widthPx - 1, 0) == 0 &&
            alphaAt(0, heightPx - 1) == 0 &&
            alphaAt(widthPx - 1, heightPx - 1) == 0
        val centerOpaque = alphaAt(widthPx / 2, heightPx / 2) >= CENTER_OPAQUE_ALPHA_THRESHOLD

        return if (cornersTransparent && centerOpaque) {
            MaskBlendOp.DST_IN
        } else {
            MaskBlendOp.DST_OUT
        }
    }
}

object IconCompositionPlanner {
    private const val FNV1A_OFFSET_BASIS = 0x811c9dc5.toInt()
    private const val FNV1A_PRIME = 0x01000193

    fun fnv1a32(input: String): Int {
        var hash = FNV1A_OFFSET_BASIS
        val bytes = input.toByteArray(StandardCharsets.UTF_8)
        for (b in bytes) {
            hash = (hash xor (b.toInt() and 0xFF)) * FNV1A_PRIME
        }
        return hash
    }

    fun selectDeterministic(
        candidates: List<String>,
        selectionKey: String,
    ): String? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates[0]
        val index = Integer.remainderUnsigned(fnv1a32(selectionKey), candidates.size)
        return candidates[index]
    }

    fun computeScaledAppBounds(
        targetSizePx: Int,
        baseWidthPx: Int,
        baseHeightPx: Int,
        scaleFactor: Float,
    ): IntBounds {
        require(targetSizePx > 0) { "targetSizePx ($targetSizePx) must be > 0" }
        require(baseWidthPx > 0 && baseHeightPx > 0) {
            "Base dimensions must be > 0: ${baseWidthPx}x$baseHeightPx"
        }
        val safeScale = if (scaleFactor.isFinite()) {
            scaleFactor.coerceIn(AppFilterDefinition.MIN_SCALE_FACTOR, AppFilterDefinition.MAX_SCALE_FACTOR)
        } else {
            AppFilterDefinition.DEFAULT_SCALE_FACTOR
        }

        val maxBox = (targetSizePx * safeScale).coerceAtLeast(1f)
        val fitScale = minOf(maxBox / baseWidthPx.toFloat(), maxBox / baseHeightPx.toFloat())
        val scaledWidth = (baseWidthPx * fitScale).roundToInt().coerceAtLeast(1)
        val scaledHeight = (baseHeightPx * fitScale).roundToInt().coerceAtLeast(1)
        val left = (targetSizePx - scaledWidth) / 2
        val top = (targetSizePx - scaledHeight) / 2
        return IntBounds(
            left = left,
            top = top,
            right = left + scaledWidth,
            bottom = top + scaledHeight,
        )
    }

    fun plan(
        packageName: String,
        appFilter: AppFilterDefinition,
        targetSizePx: Int,
        baseWidthPx: Int,
        baseHeightPx: Int,
        maskBlendOp: MaskBlendOp = MaskBlendOp.DST_OUT,
    ): IconCompositionPlan {
        require(targetSizePx > 0) { "targetSizePx ($targetSizePx) must be > 0" }
        val fullBounds = IntBounds(0, 0, targetSizePx, targetSizePx)
        val backName = selectDeterministic(appFilter.iconBacks, packageName)
        val maskName = selectDeterministic(appFilter.iconMasks, packageName)
        val uponName = selectDeterministic(appFilter.iconUpons, packageName)
        val appBounds = computeScaledAppBounds(
            targetSizePx = targetSizePx,
            baseWidthPx = baseWidthPx,
            baseHeightPx = baseHeightPx,
            scaleFactor = appFilter.scaleFactor,
        )

        val steps = ArrayList<IconCompositionStep>(6)
        if (backName != null) {
            steps += IconCompositionStep.DrawIconBack(backName, fullBounds)
        }
        steps += IconCompositionStep.BeginIsolatedLayer
        steps += IconCompositionStep.DrawBaseApp(appBounds)
        if (maskName != null) {
            steps += IconCompositionStep.ApplyIconMask(maskName, fullBounds, maskBlendOp)
        }
        steps += IconCompositionStep.EndIsolatedLayer
        if (uponName != null) {
            steps += IconCompositionStep.DrawIconUpon(uponName, fullBounds)
        }

        return IconCompositionPlan(
            targetSizePx = targetSizePx,
            steps = java.util.List.copyOf(steps),
        )
    }
}

class PureJvmArgbIconCompositor<TBitmap>(
    private val wrapBitmap: (widthPx: Int, heightPx: Int, argbPixels: IntArray) -> TBitmap,
) : IconCompositorPort<TBitmap> {

    override fun compose(
        plan: IconCompositionPlan,
        baseIcon: RawBitmapData<TBitmap>,
        iconBack: RawBitmapData<TBitmap>?,
        iconMask: RawBitmapData<TBitmap>?,
        iconUpon: RawBitmapData<TBitmap>?,
    ): RawBitmapData<TBitmap> {
        val pixels = composePixels(
            plan = plan,
            baseIcon = baseIcon,
            iconBack = iconBack,
            iconMask = iconMask,
            iconUpon = iconUpon,
        )
        val size = plan.targetSizePx
        return RawBitmapData(
            bitmap = wrapBitmap(size, size, pixels),
            widthPx = size,
            heightPx = size,
            argbPixels = pixels,
        )
    }

    companion object {
        const val MIN_VISIBLE_ALPHA: Int = 32

        fun hasVisiblePixels(
            argbPixels: IntArray,
            minAlpha: Int = MIN_VISIBLE_ALPHA,
        ): Boolean {
            for (px in argbPixels) {
                val alpha = (px ushr 24) and 0xFF
                if (alpha >= minAlpha) return true
            }
            return false
        }

        fun composePixels(
            plan: IconCompositionPlan,
            baseIcon: RawBitmapData<*>,
            iconBack: RawBitmapData<*>?,
            iconMask: RawBitmapData<*>?,
            iconUpon: RawBitmapData<*>?,
        ): IntArray {
            val size = plan.targetSizePx
            val canvas = IntArray(size * size)
            var isolatedLayer: IntArray? = null

            for (step in plan.steps) {
                when (step) {
                    is IconCompositionStep.DrawIconBack -> {
                        if (iconBack != null) {
                            drawSrcOver(
                                dst = canvas,
                                dstSize = size,
                                src = iconBack,
                                bounds = step.bounds,
                            )
                        }
                    }

                    IconCompositionStep.BeginIsolatedLayer -> {
                        isolatedLayer = IntArray(size * size)
                    }

                    is IconCompositionStep.DrawBaseApp -> {
                        drawSrcOver(
                            dst = isolatedLayer ?: canvas,
                            dstSize = size,
                            src = baseIcon,
                            bounds = step.bounds,
                        )
                    }

                    is IconCompositionStep.ApplyIconMask -> {
                        if (iconMask != null) {
                            applyMask(
                                dst = isolatedLayer ?: canvas,
                                dstSize = size,
                                mask = iconMask,
                                bounds = step.bounds,
                                blendOp = step.blendOp,
                            )
                        }
                    }

                    IconCompositionStep.EndIsolatedLayer -> {
                        val layer = isolatedLayer
                        if (layer != null) {
                            blendLayerSrcOver(dst = canvas, layer = layer)
                            isolatedLayer = null
                        }
                    }

                    is IconCompositionStep.DrawIconUpon -> {
                        if (iconUpon != null) {
                            drawSrcOver(
                                dst = canvas,
                                dstSize = size,
                                src = iconUpon,
                                bounds = step.bounds,
                            )
                        }
                    }
                }
            }
            return canvas
        }

        private fun drawSrcOver(
            dst: IntArray,
            dstSize: Int,
            src: RawBitmapData<*>,
            bounds: IntBounds,
        ) {
            if (bounds.width <= 0 || bounds.height <= 0) return
            val minX = maxOf(0, bounds.left)
            val maxX = minOf(dstSize, bounds.right)
            val minY = maxOf(0, bounds.top)
            val maxY = minOf(dstSize, bounds.bottom)
            if (minX >= maxX || minY >= maxY) return

            for (y in minY until maxY) {
                val srcY = (((y - bounds.top).toLong() * src.heightPx) / bounds.height)
                    .toInt()
                    .coerceIn(0, src.heightPx - 1)
                val dstRow = y * dstSize
                val srcRow = srcY * src.widthPx
                for (x in minX until maxX) {
                    val srcX = (((x - bounds.left).toLong() * src.widthPx) / bounds.width)
                        .toInt()
                        .coerceIn(0, src.widthPx - 1)
                    val srcPx = src.argbPixels[srcRow + srcX]
                    dst[dstRow + x] = porterDuffSrcOver(dst[dstRow + x], srcPx)
                }
            }
        }

        private fun applyMask(
            dst: IntArray,
            dstSize: Int,
            mask: RawBitmapData<*>,
            bounds: IntBounds,
            blendOp: MaskBlendOp,
        ) {
            if (bounds.width <= 0 || bounds.height <= 0) return
            val minX = maxOf(0, bounds.left)
            val maxX = minOf(dstSize, bounds.right)
            val minY = maxOf(0, bounds.top)
            val maxY = minOf(dstSize, bounds.bottom)
            if (minX >= maxX || minY >= maxY) return

            for (y in minY until maxY) {
                val srcY = (((y - bounds.top).toLong() * mask.heightPx) / bounds.height)
                    .toInt()
                    .coerceIn(0, mask.heightPx - 1)
                val dstRow = y * dstSize
                val maskRow = srcY * mask.widthPx
                for (x in minX until maxX) {
                    val srcX = (((x - bounds.left).toLong() * mask.widthPx) / bounds.width)
                        .toInt()
                        .coerceIn(0, mask.widthPx - 1)
                    val maskAlpha = (mask.argbPixels[maskRow + srcX] ushr 24) and 0xFF
                    val dstPx = dst[dstRow + x]
                    val dstAlpha = (dstPx ushr 24) and 0xFF
                    if (dstAlpha == 0) continue

                    val keepFraction = when (blendOp) {
                        MaskBlendOp.DST_OUT -> 1f - (maskAlpha / 255f)
                        MaskBlendOp.DST_IN -> maskAlpha / 255f
                    }
                    val outAlpha = (dstAlpha * keepFraction).roundToInt().coerceIn(0, 255)
                    dst[dstRow + x] = if (outAlpha == 0) {
                        0
                    } else {
                        (outAlpha shl 24) or (dstPx and 0x00FFFFFF)
                    }
                }
            }
        }

        private fun blendLayerSrcOver(
            dst: IntArray,
            layer: IntArray,
        ) {
            for (i in dst.indices) {
                val srcPx = layer[i]
                if ((srcPx ushr 24) != 0) {
                    dst[i] = porterDuffSrcOver(dst[i], srcPx)
                }
            }
        }

        private fun porterDuffSrcOver(dstPx: Int, srcPx: Int): Int {
            val srcA = (srcPx ushr 24) and 0xFF
            if (srcA == 0) return dstPx
            if (srcA == 255) return srcPx

            val dstA = (dstPx ushr 24) and 0xFF
            if (dstA == 0) return srcPx

            val sa = srcA / 255f
            val da = dstA / 255f
            val invSa = 1f - sa
            val outA = sa + da * invSa
            if (outA <= 0f) return 0

            val sr = (srcPx ushr 16) and 0xFF
            val sg = (srcPx ushr 8) and 0xFF
            val sb = srcPx and 0xFF
            val dr = (dstPx ushr 16) and 0xFF
            val dg = (dstPx ushr 8) and 0xFF
            val db = dstPx and 0xFF

            val outR = ((sr * sa + dr * da * invSa) / outA).roundToInt().coerceIn(0, 255)
            val outG = ((sg * sa + dg * da * invSa) / outA).roundToInt().coerceIn(0, 255)
            val outB = ((sb * sa + db * da * invSa) / outA).roundToInt().coerceIn(0, 255)
            val outAlphaByte = (outA * 255f).roundToInt().coerceIn(0, 255)
            return (outAlphaByte shl 24) or (outR shl 16) or (outG shl 8) or outB
        }
    }
}
