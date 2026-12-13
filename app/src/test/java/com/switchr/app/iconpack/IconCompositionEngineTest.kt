package com.switchr.app.iconpack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IconCompositionEngineTest {

    private data class TestBitmap(
        val widthPx: Int,
        val heightPx: Int,
        val pixels: IntArray,
    )

    private fun solidRaw(width: Int, height: Int, argb: Int): RawBitmapData<TestBitmap> {
        val pixels = IntArray(width * height) { argb }
        return RawBitmapData(TestBitmap(width, height, pixels), width, height, pixels)
    }

    @Test
    fun deterministicSelectionHandlesNegativeFnv1aHashesAndIntMinValueSafely() {
        val candidates = listOf("back_0", "back_1", "back_2")
        assertNull(IconCompositionPlanner.selectDeterministic(emptyList(), "com.any"))
        assertEquals("back_0", IconCompositionPlanner.selectDeterministic(listOf("back_0"), "com.any"))

        // Find keys whose signed 32-bit FNV-1a hash is negative and verify unsigned remainder never fails
        val negativeKey = (0..500)
            .map { "com.example.pkg$it" }
            .first { IconCompositionPlanner.fnv1a32(it) < 0 }
        val selected = IconCompositionPlanner.selectDeterministic(candidates, negativeKey)
        assertNotNull(selected)
        assertTrue(selected in candidates)
        assertEquals(selected, IconCompositionPlanner.selectDeterministic(candidates, negativeKey))

        // Counterexample verification for Int.MIN_VALUE modulo edge case
        assertEquals(2, Integer.remainderUnsigned(Int.MIN_VALUE, 3))
    }

    @Test
    fun computeScaledAppBoundsPreservesAspectRatioAndClampsScale() {
        // Wide 200x100 base icon inside 100x100 target with scale 0.80 -> 80x40 centered at (10, 30)
        val bounds = IconCompositionPlanner.computeScaledAppBounds(
            targetSizePx = 100,
            baseWidthPx = 200,
            baseHeightPx = 100,
            scaleFactor = 0.80f,
        )
        assertEquals(IntBounds(10, 30, 90, 70), bounds)

        // NaN / extreme scale factor safely clamped
        val nanBounds = IconCompositionPlanner.computeScaledAppBounds(100, 100, 100, Float.NaN)
        assertEquals(IntBounds(0, 0, 100, 100), nanBounds)
    }

    @Test
    fun maskPolarityDetectorDistinguishesAdwDstOutFromSilhouetteDstIn() {
        val size = 8
        // Standard ADW mask: opaque corners, transparent center -> DST_OUT
        val adwMask = IntArray(size * size) { 0xFF000000.toInt() }
        for (y in 2..5) {
            for (x in 2..5) {
                adwMask[y * size + x] = 0x00000000
            }
        }
        assertEquals(MaskBlendOp.DST_OUT, MaskPolarityDetector.detect(size, size, adwMask))

        // Silhouette mask: all 4 corners alpha == 0 and center alpha >= 128 -> DST_IN
        val silhouetteMask = IntArray(size * size) { 0x00000000 }
        for (y in 2..5) {
            for (x in 2..5) {
                silhouetteMask[y * size + x] = 0xFF000000.toInt()
            }
        }
        assertEquals(MaskBlendOp.DST_IN, MaskPolarityDetector.detect(size, size, silhouetteMask))

        // Counterexample: 3 corners transparent, 1 corner non-zero alpha -> stays DST_OUT
        val asymmetricMask = silhouetteMask.copyOf()
        asymmetricMask[size * size - 1] = 0x01000000
        assertEquals(MaskBlendOp.DST_OUT, MaskPolarityDetector.detect(size, size, asymmetricMask))
    }

    @Test
    fun isolatedLayerPreservesIconBackAndTransparentMaskGuardDetectsInvisibleOutput() {
        val size = 8
        val blueBack = solidRaw(size, size, 0xFF0000FF.toInt())
        val redApp = solidRaw(size, size, 0xFFFF0000.toInt())

        // ADW DST_OUT mask: opaque outer border (erases outer app pixels), transparent inner 4x4 (keeps app)
        val maskPixels = IntArray(size * size) { 0xFF000000.toInt() }
        for (y in 2..5) {
            for (x in 2..5) {
                maskPixels[y * size + x] = 0x00000000
            }
        }
        val maskRaw = RawBitmapData(TestBitmap(size, size, maskPixels), size, size, maskPixels)

        // Small green dot in top-left corner of iconUpon
        val uponPixels = IntArray(size * size) { 0x00000000 }
        uponPixels[0] = 0xFF00FF00.toInt()
        val uponRaw = RawBitmapData(TestBitmap(size, size, uponPixels), size, size, uponPixels)

        val filter = AppFilterDefinition(
            xmlOrigin = AppFilterXmlOrigin.ASSETS_XML,
            iconBacks = listOf("back"),
            iconMasks = listOf("mask"),
            iconUpons = listOf("upon"),
            scaleFactor = 1.0f,
        )
        val plan = IconCompositionPlanner.plan(
            packageName = "com.example.app",
            appFilter = filter,
            targetSizePx = size,
            baseWidthPx = size,
            baseHeightPx = size,
            maskBlendOp = MaskPolarityDetector.detect(size, size, maskPixels),
        )
        val compositor = PureJvmArgbIconCompositor { w, h, px -> TestBitmap(w, h, px) }
        val composed = compositor.compose(plan, redApp, blueBack, maskRaw, uponRaw)

        assertTrue(PureJvmArgbIconCompositor.hasVisiblePixels(composed.argbPixels))
        // Corner (0,0) has green iconUpon drawn over everything
        assertEquals(0xFF00FF00.toInt(), composed.argbPixels[0])
        // Outer masked pixel (1,1) keeps blue iconBack intact (isolated layer did NOT punch iconBack!)
        assertEquals(0xFF0000FF.toInt(), composed.argbPixels[1 * size + 1])
        // Center pixel (3,3) keeps red app icon intact
        assertEquals(0xFFFF0000.toInt(), composed.argbPixels[3 * size + 3])

        // Counterexample: corrupt fully opaque DST_OUT mask without back/upon produces 0 visible pixels
        val corruptOpaqueMask = solidRaw(size, size, 0xFF000000.toInt())
        val maskOnlyFilter = AppFilterDefinition(
            xmlOrigin = AppFilterXmlOrigin.ASSETS_XML,
            iconMasks = listOf("corrupt_mask"),
        )
        val corruptPlan = IconCompositionPlanner.plan(
            packageName = "com.example.app",
            appFilter = maskOnlyFilter,
            targetSizePx = size,
            baseWidthPx = size,
            baseHeightPx = size,
            maskBlendOp = MaskBlendOp.DST_OUT,
        )
        val invisible = compositor.compose(corruptPlan, redApp, null, corruptOpaqueMask, null)
        assertFalse(PureJvmArgbIconCompositor.hasVisiblePixels(invisible.argbPixels))
    }
}
