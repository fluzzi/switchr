package com.switchr.app.iconpack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.abs

class IconShapeModelsTest {

    @Test
    fun primaryAndMorePresetsTotalExactFourteenAndProduceFiniteClosedPathsInUnitSquare() {
        val allPresets = IconShapePreset.PRIMARY_PRESETS + IconShapePreset.MORE_PRESETS
        assertEquals(4, IconShapePreset.PRIMARY_PRESETS.size)
        assertEquals(10, IconShapePreset.MORE_PRESETS.size)
        assertEquals(14, allPresets.toSet().size)

        for (preset in allPresets) {
            val cmds = IconShapeGeometryGenerator.generateNormalizedCommands(IconShapeSpec(preset = preset))
            assertTrue("Preset $preset should have commands", cmds.size >= 4)
            assertTrue("First command of $preset must be MoveTo", cmds.first() is NormalizedPathCommand.MoveTo)
            assertEquals("Last command of $preset must be Close", NormalizedPathCommand.Close, cmds.last())

            for (cmd in cmds) {
                when (cmd) {
                    is NormalizedPathCommand.MoveTo -> assertInUnitSquare(preset.name, cmd.x, cmd.y)
                    is NormalizedPathCommand.LineTo -> assertInUnitSquare(preset.name, cmd.x, cmd.y)
                    is NormalizedPathCommand.CubicTo -> {
                        assertInUnitSquare(preset.name, cmd.x1, cmd.y1)
                        assertInUnitSquare(preset.name, cmd.x2, cmd.y2)
                        assertInUnitSquare(preset.name, cmd.x3, cmd.y3)
                    }
                    NormalizedPathCommand.Close -> Unit
                }
            }
        }
    }

    @Test
    fun allFourteenPresetsRenderPairwiseDistinctMasksIncludingHexagonsAndTeardropAsymmetry() {
        val size = 96
        val allPresets = IconShapePreset.PRIMARY_PRESETS + IconShapePreset.MORE_PRESETS
        val masks = allPresets.associateWith { preset ->
            rasterizeMask(IconShapeGeometryGenerator.generateNormalizedCommands(IconShapeSpec(preset = preset)), size)
        }

        for (preset in allPresets) {
            val mask = masks.getValue(preset)
            assertTrue("Center pixel of $preset must be inside", mask[(size / 2) * size + (size / 2)])
            val fillRatio = mask.count { it }.toFloat() / (size * size)
            assertTrue("Fill ratio of $preset ($fillRatio) out of expected range", fillRatio in 0.45f..1.0f)
        }

        for (i in allPresets.indices) {
            for (j in i + 1 until allPresets.size) {
                val p1 = allPresets[i]
                val p2 = allPresets[j]
                val diffPixels = countDifferingPixels(masks.getValue(p1), masks.getValue(p2))
                assertTrue(
                    "Presets $p1 and $p2 should produce distinct masks (diff=$diffPixels)",
                    diffPixels >= 80,
                )
            }
        }

        // Verify HEXAGON_FLAT vs HEXAGON_POINTY orientation explicitly (flat edge at y=0.080 vs apex around y=0.0375)
        val flatMask = masks.getValue(IconShapePreset.HEXAGON_FLAT)
        val pointyMask = masks.getValue(IconShapePreset.HEXAGON_POINTY)
        assertEquals(false, flatMask[5 * size + (size / 2)])
        assertEquals(true, pointyMask[5 * size + (size / 2)])

        // Verify TEARDROP asymmetry: bottom-right corner filled further toward (1,1) than top-left
        val teardrop = masks.getValue(IconShapePreset.TEARDROP)
        val cornerOffset = 10
        assertEquals(false, teardrop[cornerOffset * size + cornerOffset])
        assertEquals(true, teardrop[(size - 1 - cornerOffset) * size + (size - 1 - cornerOffset)])
    }

    @Test
    fun customSpecValidatesFiniteBoundsAndDifferentiatesRoundedCutAndIndependentCorners() {
        val customRounded = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = CustomIconShapeSpec(
                cornerFamily = CustomCornerFamily.ROUNDED,
                cornersLinked = false,
                globalCornerSize = 0.25f,
                topLeft = 0.8f,
                topRight = 0.1f,
                bottomRight = 0.8f,
                bottomLeft = 0.1f,
            ),
        )
        val customCut = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = customRounded.custom.copy(cornerFamily = CustomCornerFamily.CUT),
        )

        assertNotEquals(customRounded.cacheToken, customCut.cacheToken)
        val maskRounded = rasterizeMask(IconShapeGeometryGenerator.generateNormalizedCommands(customRounded), 96)
        val maskCut = rasterizeMask(IconShapeGeometryGenerator.generateNormalizedCommands(customCut), 96)
        assertTrue(countDifferingPixels(maskRounded, maskCut) > 40)

        // Top-right corner is sharp (filled at offset 6, 96-7), top-left is rounded (empty at 6, 6)
        assertEquals(false, maskRounded[6 * 96 + 6])
        assertEquals(true, maskRounded[6 * 96 + (96 - 7)])

        // Counterexamples: reject NaN and out-of-range fractions
        listOf(Float.NaN, Float.POSITIVE_INFINITY, -0.01f, 1.01f).forEach { invalid ->
            try {
                CustomIconShapeSpec(topLeft = invalid)
                fail("Expected IllegalArgumentException for topLeft=$invalid")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            try {
                CustomIconShapeSpec(globalCornerSize = invalid)
                fail("Expected IllegalArgumentException for globalCornerSize=$invalid")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    private fun assertInUnitSquare(label: String, x: Float, y: Float) {
        assertTrue("$label X must be finite and in [0..1], got $x", x.isFinite() && x in 0f..1f)
        assertTrue("$label Y must be finite and in [0..1], got $y", y.isFinite() && y in 0f..1f)
    }

    private fun countDifferingPixels(a: BooleanArray, b: BooleanArray): Int {
        var diffs = 0
        for (i in a.indices) {
            if (a[i] != b[i]) diffs++
        }
        return diffs
    }

    private fun rasterizeMask(commands: List<NormalizedPathCommand>, size: Int): BooleanArray {
        val polygon = flattenToPolygon(commands)
        val result = BooleanArray(size * size)
        for (py in 0 until size) {
            val ny = (py + 0.5f) / size
            for (px in 0 until size) {
                val nx = (px + 0.5f) / size
                result[py * size + px] = isPointInPolygon(nx, ny, polygon)
            }
        }
        return result
    }

    private fun flattenToPolygon(commands: List<NormalizedPathCommand>): List<Pair<Float, Float>> {
        val pts = ArrayList<Pair<Float, Float>>(256)
        var cx = 0f
        var cy = 0f
        for (cmd in commands) {
            when (cmd) {
                is NormalizedPathCommand.MoveTo -> {
                    cx = cmd.x
                    cy = cmd.y
                    pts += cx to cy
                }
                is NormalizedPathCommand.LineTo -> {
                    cx = cmd.x
                    cy = cmd.y
                    pts += cx to cy
                }
                is NormalizedPathCommand.CubicTo -> {
                    val steps = 12
                    for (s in 1..steps) {
                        val t = s.toFloat() / steps
                        val u = 1f - t
                        val x = u * u * u * cx + 3f * u * u * t * cmd.x1 + 3f * u * t * t * cmd.x2 + t * t * t * cmd.x3
                        val y = u * u * u * cy + 3f * u * u * t * cmd.y1 + 3f * u * t * t * cmd.y2 + t * t * t * cmd.y3
                        pts += x to y
                    }
                    cx = cmd.x3
                    cy = cmd.y3
                }
                NormalizedPathCommand.Close -> Unit
            }
        }
        return pts
    }

    private fun isPointInPolygon(px: Float, py: Float, polygon: List<Pair<Float, Float>>): Boolean {
        var inside = false
        val n = polygon.size
        var j = n - 1
        for (i in 0 until n) {
            val xi = polygon[i].first
            val yi = polygon[i].second
            val xj = polygon[j].first
            val yj = polygon[j].second
            val intersects = ((yi > py) != (yj > py)) &&
                (abs(yj - yi) > 1e-7f) &&
                (px < (xj - xi) * (py - yi) / (yj - yi) + xi)
            if (intersects) inside = !inside
            j = i
        }
        return inside
    }
}
