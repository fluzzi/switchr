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

        // Counterexamples: reject NaN and out-of-range fractions (including curveTension)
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
            try {
                CustomIconShapeSpec(curveTension = invalid)
                fail("Expected IllegalArgumentException for curveTension=$invalid")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun customShapeSeedsFromAllPresetsAndSupportsFullEdgePerCornerFamiliesAndCurveTension() {
        val allPresets = IconShapePreset.PRIMARY_PRESETS + IconShapePreset.MORE_PRESETS
        assertEquals(14, allPresets.size)
        for (preset in allPresets) {
            val seeded = CustomIconShapeSpec.fromShape(IconShapeSpec(preset = preset))
            assertTrue(seeded.cacheToken().startsWith("CUSTOM_"))
            val cmds = IconShapeGeometryGenerator.generateNormalizedCommands(
                IconShapeSpec(preset = IconShapePreset.CUSTOM, custom = seeded),
            )
            assertEquals(NormalizedPathCommand.Close, cmds.last())
            for (cmd in cmds) {
                when (cmd) {
                    is NormalizedPathCommand.MoveTo -> assertInUnitSquare("$preset:MoveTo", cmd.x, cmd.y)
                    is NormalizedPathCommand.LineTo -> assertInUnitSquare("$preset:LineTo", cmd.x, cmd.y)
                    is NormalizedPathCommand.CubicTo -> {
                        assertInUnitSquare("$preset:c1", cmd.x1, cmd.y1)
                        assertInUnitSquare("$preset:c2", cmd.x2, cmd.y2)
                        assertInUnitSquare("$preset:end", cmd.x3, cmd.y3)
                    }
                    NormalizedPathCommand.Close -> Unit
                }
            }
        }

        val customSample = CustomIconShapeSpec(
            cornerFamily = CustomCornerFamily.CUT,
            cornersLinked = false,
            globalCornerSize = 0.50f,
            topLeft = 0.90f,
            topRight = 0.10f,
            bottomRight = 0.90f,
            bottomLeft = 0.10f,
            topLeftFamily = CustomCornerFamily.ROUNDED,
            topRightFamily = CustomCornerFamily.SQUARE,
            bottomRightFamily = CustomCornerFamily.ROUNDED,
            bottomLeftFamily = CustomCornerFamily.CUT,
            curveTension = 0.85f,
        )
        assertEquals(
            customSample,
            CustomIconShapeSpec.fromShape(IconShapeSpec(preset = IconShapePreset.CUSTOM, custom = customSample)),
        )

        // Full-edge 0f..1f leaf: TL=1.0 ROUNDED, TR=SQUARE (effective 0), BR=1.0 ROUNDED, BL=SQUARE
        val fullLeafSpec = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = CustomIconShapeSpec(
                cornersLinked = false,
                topLeft = 1.0f,
                topRight = 0.8f, // Ignored because SQUARE forces 0f!
                bottomRight = 1.0f,
                bottomLeft = 0.8f,
                topLeftFamily = CustomCornerFamily.ROUNDED,
                topRightFamily = CustomCornerFamily.SQUARE,
                bottomRightFamily = CustomCornerFamily.ROUNDED,
                bottomLeftFamily = CustomCornerFamily.SQUARE,
                curveTension = 0.5f,
            ),
        )
        val halfLeafSpec = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = fullLeafSpec.custom.copy(topLeft = 0.5f, bottomRight = 0.5f),
        )
        val maskFullLeaf = rasterizeMask(IconShapeGeometryGenerator.generateNormalizedCommands(fullLeafSpec), 96)
        val maskHalfLeaf = rasterizeMask(IconShapeGeometryGenerator.generateNormalizedCommands(halfLeafSpec), 96)
        assertEquals(0f, fullLeafSpec.custom.effectiveTopRight, 0.0001f)
        assertEquals(true, maskFullLeaf[9 * 96 + 86]) // Near sharp top-right leaf tip (0.90, 0.10)
        assertEquals(false, maskFullLeaf[6 * 96 + 6]) // Top-left deeply carved out
        assertTrue(
            "Expected full-edge leaf to differ substantially from 50% capped leaf",
            countDifferingPixels(maskFullLeaf, maskHalfLeaf) > 1000,
        )

        // Uniform 100% ROUNDED auto-scales adjacent edges to radius 0.5f -> exact circle
        val customRoundMask = rasterizeMask(
            IconShapeGeometryGenerator.generateNormalizedCommands(
                IconShapeSpec(
                    preset = IconShapePreset.CUSTOM,
                    custom = CustomIconShapeSpec.fromShape(IconShapeSpec(preset = IconShapePreset.ROUND)),
                ),
            ),
            96,
        )
        val presetRoundMask = rasterizeMask(
            IconShapeGeometryGenerator.generateNormalizedCommands(IconShapeSpec(preset = IconShapePreset.ROUND)),
            96,
        )
        assertTrue(countDifferingPixels(customRoundMask, presetRoundMask) <= 1)

        // Curve tension affects both cacheToken and rasterized curvature
        val lowTension = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = CustomIconShapeSpec(
                cornerFamily = CustomCornerFamily.ROUNDED,
                cornersLinked = true,
                globalCornerSize = 0.55f,
                curveTension = 0.05f,
            ),
        )
        val highTension = IconShapeSpec(
            preset = IconShapePreset.CUSTOM,
            custom = lowTension.custom.copy(curveTension = 0.95f),
        )
        assertTrue(lowTension.cacheToken != highTension.cacheToken)
        val lowMask = rasterizeMask(IconShapeGeometryGenerator.generateNormalizedCommands(lowTension), 96)
        val highMask = rasterizeMask(IconShapeGeometryGenerator.generateNormalizedCommands(highTension), 96)
        assertTrue(
            "Expected different Bezier curveTension to change rasterized shape",
            countDifferingPixels(lowMask, highMask) > 80,
        )
    }

    @Test
    fun customOrganicPebbleMatchesPresetPebbleExactCommandByCommandAtDefaultParams() {
        val seeded = CustomIconShapeSpec.fromShape(IconShapeSpec(preset = IconShapePreset.PEBBLE))
        assertEquals(CustomShapeBaseMode.ORGANIC_PEBBLE, seeded.baseMode)
        assertEquals(CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH, seeded.organicSquash, 0.0001f)
        assertEquals(CustomIconShapeSpec.DEFAULT_ORGANIC_ASYMMETRY, seeded.organicAsymmetry, 0.0001f)
        assertEquals(CustomIconShapeSpec.DEFAULT_ORGANIC_ROTATION, seeded.organicRotation, 0.0001f)

        val presetCmds = IconShapeGeometryGenerator.generateNormalizedCommands(
            IconShapeSpec(preset = IconShapePreset.PEBBLE),
        )
        val customPebbleCmds = IconShapeGeometryGenerator.generateNormalizedCommands(
            IconShapeSpec(preset = IconShapePreset.CUSTOM, custom = seeded),
        )
        assertEquals(presetCmds, customPebbleCmds)
    }

    @Test
    fun customOrganicPebbleUnsquashingIncreasesFillAndFullGridStaysStrictlyInsideUnitBounds() {
        val neutral = CustomIconShapeSpec.fromShape(IconShapeSpec(preset = IconShapePreset.PEBBLE))
        val unSquashed = neutral.copy(organicSquash = 0f, organicAsymmetry = 0f)
        val highSquash = neutral.copy(organicSquash = 1f)

        val neutralCmds = IconShapeGeometryGenerator.generateNormalizedCommands(
            IconShapeSpec(preset = IconShapePreset.CUSTOM, custom = neutral),
        )
        val unSquashedCmds = IconShapeGeometryGenerator.generateNormalizedCommands(
            IconShapeSpec(preset = IconShapePreset.CUSTOM, custom = unSquashed),
        )
        val highSquashCmds = IconShapeGeometryGenerator.generateNormalizedCommands(
            IconShapeSpec(preset = IconShapePreset.CUSTOM, custom = highSquash),
        )

        val neutralMask = rasterizeMask(neutralCmds, 96)
        val unSquashedMask = rasterizeMask(unSquashedCmds, 96)
        val highSquashMask = rasterizeMask(highSquashCmds, 96)
        assertTrue(
            "Reducing squash to 0f must compensate base radius so shape becomes rounder and fuller",
            unSquashedMask.count { it } > neutralMask.count { it },
        )
        assertTrue(
            "Increasing squash to 1f must noticeably alter pebble geometry",
            countDifferingPixels(neutralMask, highSquashMask) > 80,
        )

        val rotatedMask = rasterizeMask(
            IconShapeGeometryGenerator.generateNormalizedCommands(
                IconShapeSpec(
                    preset = IconShapePreset.CUSTOM,
                    custom = neutral.copy(organicRotation = 0.25f),
                ),
            ),
            96,
        )
        assertTrue(
            "Rotating organic pebble must produce a distinct orientation",
            countDifferingPixels(neutralMask, rotatedMask) > 80,
        )

        val sweep = listOf(0f, 0.25f, 0.55f, 0.85f, 1f)
        for (s in sweep) {
            for (a in sweep) {
                for (r in sweep) {
                    val cmds = IconShapeGeometryGenerator.generateNormalizedCommands(
                        IconShapeSpec(
                            preset = IconShapePreset.CUSTOM,
                            custom = CustomIconShapeSpec(
                                baseMode = CustomShapeBaseMode.ORGANIC_PEBBLE,
                                organicSquash = s,
                                organicAsymmetry = a,
                                organicRotation = r,
                            ),
                        ),
                    )
                    assertTrue(cmds.first() is NormalizedPathCommand.MoveTo)
                    assertEquals(NormalizedPathCommand.Close, cmds.last())
                    for (cmd in cmds) {
                        when (cmd) {
                            is NormalizedPathCommand.MoveTo -> {
                                assertStrictlyInside("s=$s,a=$a,r=$r MoveTo", cmd.x, cmd.y)
                            }
                            is NormalizedPathCommand.LineTo -> {
                                assertStrictlyInside("s=$s,a=$a,r=$r LineTo", cmd.x, cmd.y)
                            }
                            is NormalizedPathCommand.CubicTo -> {
                                assertStrictlyInside("s=$s,a=$a,r=$r c1", cmd.x1, cmd.y1)
                                assertStrictlyInside("s=$s,a=$a,r=$r c2", cmd.x2, cmd.y2)
                                assertStrictlyInside("s=$s,a=$a,r=$r p", cmd.x3, cmd.y3)
                            }
                            NormalizedPathCommand.Close -> Unit
                        }
                    }
                }
            }
        }
    }

    @Test
    fun customOrganicPebbleRejectsNonFiniteAndOutOfRangeFractions() {
        val invalidSpecs = listOf(
            { CustomIconShapeSpec(baseMode = CustomShapeBaseMode.ORGANIC_PEBBLE, organicSquash = Float.NaN) },
            { CustomIconShapeSpec(baseMode = CustomShapeBaseMode.ORGANIC_PEBBLE, organicSquash = -0.01f) },
            { CustomIconShapeSpec(baseMode = CustomShapeBaseMode.ORGANIC_PEBBLE, organicAsymmetry = 1.01f) },
            { CustomIconShapeSpec(baseMode = CustomShapeBaseMode.ORGANIC_PEBBLE, organicRotation = Float.POSITIVE_INFINITY) },
            { CustomIconShapeSpec(baseMode = CustomShapeBaseMode.ORGANIC_PEBBLE, organicRotation = -0.05f) },
        )
        for (ctor in invalidSpecs) {
            try {
                ctor()
                fail("Expected IllegalArgumentException for invalid organic pebble parameter")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    private fun assertStrictlyInside(label: String, x: Float, y: Float) {
        assertTrue("$label X must be strictly inside bounds (no flat clip), got $x", x in 0.004f..0.996f)
        assertTrue("$label Y must be strictly inside bounds (no flat clip), got $y", y in 0.004f..0.996f)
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
