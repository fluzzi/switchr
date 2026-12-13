package com.switchr.app.iconpack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IconAccentExtractorTest {

    @Test
    fun extractsVibrantGlyphIgnoringDominantWhiteBackground() {
        val size = 20
        val pixels = IntArray(size * size) { 0xFFFFFFFF.toInt() }
        // 25% vibrant emerald green glyph inside 75% white background
        for (y in 5 until 15) {
            for (x in 5 until 15) {
                pixels[y * size + x] = 0xFF00C853.toInt()
            }
        }

        val accent = IconAccentExtractor.extractAccentColorArgb(size, size, pixels, "com.example.green")
        assertEquals(0xFF, (accent ushr 24) and 0xFF)
        val r = (accent ushr 16) and 0xFF
        val g = (accent ushr 8) and 0xFF
        val b = accent and 0xFF
        assertTrue("Expected green channel to dominate, rgb=($r,$g,$b)", g > r && g > b)
    }

    @Test
    fun handlesTransparentEmptyBlackWhiteAndMonochromeCounterexamplesWithOpaqueOutput() {
        // 1. Empty / zero dimension input
        val emptyColor = IconAccentExtractor.extractAccentColorArgb(0, 0, IntArray(0), "com.empty")
        assertEquals(0xFF, (emptyColor ushr 24) and 0xFF)

        // 2. 100% transparent icon
        val transparentPixels = IntArray(16 * 16) { 0x00000000 }
        val transparentColor = IconAccentExtractor.extractAccentColorArgb(
            16,
            16,
            transparentPixels,
            "com.transparent",
        )
        assertEquals(0xFF, (transparentColor ushr 24) and 0xFF)
        assertEquals(
            transparentColor,
            IconAccentExtractor.extractAccentColorArgb(16, 16, transparentPixels, "com.transparent"),
        )

        // 3. Pure black (#FF000000) clamps luminance up to >= 0.32f (#FF525252)
        val pureBlack = IntArray(8 * 8) { 0xFF000000.toInt() }
        val blackAccent = IconAccentExtractor.extractAccentColorArgb(8, 8, pureBlack, "com.black")
        assertEquals(0xFF525252.toInt(), blackAccent)
        assertEquals(0xFF, (blackAccent ushr 24) and 0xFF)

        // 4. Pure white (#FFFFFFFF) clamps luminance down to <= 0.72f (#FFB8B8B8)
        val pureWhite = IntArray(8 * 8) { 0xFFFFFFFF.toInt() }
        val whiteAccent = IconAccentExtractor.extractAccentColorArgb(8, 8, pureWhite, "com.white")
        assertEquals(0xFFB8B8B8.toInt(), whiteAccent)
        assertEquals(0xFF, (whiteAccent ushr 24) and 0xFF)

        // 5. Monochrome mid-gray preserves opaque mid-tone
        val gray = IntArray(8 * 8) { 0xFF808080.toInt() }
        val grayAccent = IconAccentExtractor.extractAccentColorArgb(8, 8, gray, "com.gray")
        assertEquals(0xFF, (grayAccent ushr 24) and 0xFF)
        val grayHsl = FloatArray(3)
        IconAccentExtractor.rgbToHsl(
            (grayAccent ushr 16) and 0xFF,
            (grayAccent ushr 8) and 0xFF,
            grayAccent and 0xFF,
            grayHsl,
        )
        assertTrue("Monochrome luminance should stay in 0.32..0.72, was ${grayHsl[2]}", grayHsl[2] in 0.31f..0.73f)
    }
}
