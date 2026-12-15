package com.switchr.app.iconpack

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/**
 * Built-in adaptive icon clip masks (14 Nova-style presets) plus user-defined [CUSTOM] corners.
 */
enum class IconShapePreset {
    // 4 primary presets shown directly on the icon shape card
    ROUND,
    SQUIRCLE,
    ROUNDED_SQUARE,
    FLOWER,

    // 10 secondary presets displayed in the "More" sheet
    SQUARE,
    TEARDROP,
    PEBBLE,
    VESSEL,
    PENTAGON,
    HEXAGON_FLAT,
    HEXAGON_POINTY,
    HEPTAGON,
    OCTAGON,
    CROP,

    // User-configured shape via "Custom" modal
    CUSTOM;

    val isCustom: Boolean
        get() = this == CUSTOM

    companion object {
        val PRIMARY_PRESETS: List<IconShapePreset> = listOf(
            ROUND,
            SQUIRCLE,
            ROUNDED_SQUARE,
            FLOWER,
        )

        val MORE_PRESETS: List<IconShapePreset> = listOf(
            SQUARE,
            TEARDROP,
            PEBBLE,
            VESSEL,
            PENTAGON,
            HEXAGON_FLAT,
            HEXAGON_POINTY,
            HEPTAGON,
            OCTAGON,
            CROP,
        )
    }
}

enum class CustomCornerFamily {
    ROUNDED,
    CUT,
}

data class CustomIconShapeSpec(
    val cornerFamily: CustomCornerFamily = CustomCornerFamily.ROUNDED,
    val cornersLinked: Boolean = true,
    val globalCornerSize: Float = 0.25f,
    val topLeft: Float = 0.25f,
    val topRight: Float = 0.25f,
    val bottomRight: Float = 0.25f,
    val bottomLeft: Float = 0.25f,
) {
    init {
        validateUnitFraction(globalCornerSize, "globalCornerSize")
        validateUnitFraction(topLeft, "topLeft")
        validateUnitFraction(topRight, "topRight")
        validateUnitFraction(bottomRight, "bottomRight")
        validateUnitFraction(bottomLeft, "bottomLeft")
    }

    val effectiveTopLeft: Float
        get() = if (cornersLinked) globalCornerSize else topLeft

    val effectiveTopRight: Float
        get() = if (cornersLinked) globalCornerSize else topRight

    val effectiveBottomRight: Float
        get() = if (cornersLinked) globalCornerSize else bottomRight

    val effectiveBottomLeft: Float
        get() = if (cornersLinked) globalCornerSize else bottomLeft

    fun cacheToken(): String {
        val familyCode = if (cornerFamily == CustomCornerFamily.ROUNDED) "R" else "C"
        val tl = (effectiveTopLeft * 1000f).roundToInt().coerceIn(0, 1000)
        val tr = (effectiveTopRight * 1000f).roundToInt().coerceIn(0, 1000)
        val br = (effectiveBottomRight * 1000f).roundToInt().coerceIn(0, 1000)
        val bl = (effectiveBottomLeft * 1000f).roundToInt().coerceIn(0, 1000)
        return "CUSTOM_${familyCode}_${tl}_${tr}_${br}_${bl}"
    }

    companion object {
        val DEFAULT = CustomIconShapeSpec()

        private fun validateUnitFraction(value: Float, name: String) {
            require(value.isFinite() && value in 0f..1f) {
                "$name must be finite and within 0f..1f (got $value)"
            }
        }
    }
}

data class IconShapeSpec(
    val preset: IconShapePreset = IconShapePreset.ROUND,
    val custom: CustomIconShapeSpec = CustomIconShapeSpec.DEFAULT,
) {
    val cacheToken: String
        get() = if (preset == IconShapePreset.CUSTOM) custom.cacheToken() else preset.name

    companion object {
        val DEFAULT = IconShapeSpec(
            preset = IconShapePreset.ROUND,
            custom = CustomIconShapeSpec.DEFAULT,
        )
    }
}

/**
 * Policy controlling how non-adaptive ("legacy") icons and composed icon pack bitmaps
 * are wrapped onto an adaptive plate and clipped to the selected [IconShapeSpec].
 */
enum class LegacyIconReshapeMode {
    OFF,
    AUTO,
    ALWAYS,
}

/**
 * Platform-independent normalized vector path command in [0f..1f] x [0f..1f].
 */
sealed interface NormalizedPathCommand {
    data class MoveTo(val x: Float, val y: Float) : NormalizedPathCommand

    data class LineTo(val x: Float, val y: Float) : NormalizedPathCommand

    data class CubicTo(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val x3: Float,
        val y3: Float,
    ) : NormalizedPathCommand

    data object Close : NormalizedPathCommand
}

/**
 * Pure-JVM generator of closed vector clip paths normalized in [0f..1f] x [0f..1f]
 * for all 14 adaptive icon presets and arbitrary [CustomIconShapeSpec] geometry.
 */
object IconShapeGeometryGenerator {
    private const val CIRCLE_KAPPA = 0.5522848f

    fun generateNormalizedCommands(spec: IconShapeSpec): List<NormalizedPathCommand> = when (spec.preset) {
        IconShapePreset.ROUND -> buildCircleCommands()
        IconShapePreset.SQUIRCLE -> buildPolarParametricCommands(segmentCount = 24) { theta ->
            val cosT = cos(theta.toDouble())
            val sinT = sin(theta.toDouble())
            val exp = 0.52631579 // 2 / 3.8 superellipse
            val x = 0.5 + 0.495 * sign(cosT) * Math.pow(abs(cosT), exp)
            val y = 0.5 + 0.495 * sign(sinT) * Math.pow(abs(sinT), exp)
            x.toFloat() to y.toFloat()
        }
        IconShapePreset.ROUNDED_SQUARE -> buildCornerSquareCommands(
            family = CustomCornerFamily.ROUNDED,
            tl = 0.22f,
            tr = 0.22f,
            br = 0.22f,
            bl = 0.22f,
        )
        IconShapePreset.FLOWER -> buildPolarParametricCommands(segmentCount = 48) { theta ->
            val r = 0.425 + 0.070 * cos(8.0 * theta)
            val x = 0.5 + r * cos(theta.toDouble())
            val y = 0.5 + r * sin(theta.toDouble())
            x.toFloat() to y.toFloat()
        }
        IconShapePreset.SQUARE -> buildCornerSquareCommands(
            family = CustomCornerFamily.ROUNDED,
            tl = 0.04f,
            tr = 0.04f,
            br = 0.04f,
            bl = 0.04f,
        )
        IconShapePreset.TEARDROP -> buildCornerSquareCommands(
            family = CustomCornerFamily.ROUNDED,
            tl = 0.50f,
            tr = 0.50f,
            br = 0.10f,
            bl = 0.50f,
        )
        IconShapePreset.PEBBLE -> buildPolarParametricCommands(segmentCount = 28) { theta ->
            val t = theta.toDouble()
            val r = 0.415 + 0.042 * cos(2.0 * t - 0.65) + 0.022 * sin(3.0 * t + 0.30) - 0.014 * cos(t + 0.40)
            val x = 0.5 + r * cos(t)
            val y = 0.5 + r * sin(t)
            x.toFloat() to y.toFloat()
        }
        IconShapePreset.VESSEL -> buildVesselCommands()
        IconShapePreset.PENTAGON -> buildRoundedRegularPolygonCommands(
            sides = 5,
            startAngleRad = -PI.toFloat() / 2f,
            centerY = 0.525f,
            circumradius = 0.48f,
            cornerRadius = 0.09f,
        )
        IconShapePreset.HEXAGON_FLAT -> buildRoundedRegularPolygonCommands(
            sides = 6,
            startAngleRad = 0f,
            centerY = 0.50f,
            circumradius = 0.485f,
            cornerRadius = 0.09f,
        )
        IconShapePreset.HEXAGON_POINTY -> buildRoundedRegularPolygonCommands(
            sides = 6,
            startAngleRad = -PI.toFloat() / 2f,
            centerY = 0.50f,
            circumradius = 0.485f,
            cornerRadius = 0.09f,
        )
        IconShapePreset.HEPTAGON -> buildRoundedRegularPolygonCommands(
            sides = 7,
            startAngleRad = -PI.toFloat() / 2f,
            centerY = 0.512f,
            circumradius = 0.48f,
            cornerRadius = 0.08f,
        )
        IconShapePreset.OCTAGON -> buildRoundedRegularPolygonCommands(
            sides = 8,
            startAngleRad = (-PI / 2.0 + PI / 8.0).toFloat(),
            centerY = 0.50f,
            circumradius = 0.495f,
            cornerRadius = 0.09f,
        )
        IconShapePreset.CROP -> buildCornerSquareCommands(
            family = CustomCornerFamily.CUT,
            tl = 0.21f,
            tr = 0.21f,
            br = 0.21f,
            bl = 0.21f,
        )
        IconShapePreset.CUSTOM -> {
            val c = spec.custom
            buildCornerSquareCommands(
                family = c.cornerFamily,
                tl = c.effectiveTopLeft * 0.5f,
                tr = c.effectiveTopRight * 0.5f,
                br = c.effectiveBottomRight * 0.5f,
                bl = c.effectiveBottomLeft * 0.5f,
            )
        }
    }

    private fun buildCircleCommands(): List<NormalizedPathCommand> {
        val k = 0.5f * CIRCLE_KAPPA
        return listOf(
            NormalizedPathCommand.MoveTo(0.5f, 0f),
            NormalizedPathCommand.CubicTo(0.5f + k, 0f, 1f, 0.5f - k, 1f, 0.5f),
            NormalizedPathCommand.CubicTo(1f, 0.5f + k, 0.5f + k, 1f, 0.5f, 1f),
            NormalizedPathCommand.CubicTo(0.5f - k, 1f, 0f, 0.5f + k, 0f, 0.5f),
            NormalizedPathCommand.CubicTo(0f, 0.5f - k, 0.5f - k, 0f, 0.5f, 0f),
            NormalizedPathCommand.Close,
        )
    }

    private fun buildVesselCommands(): List<NormalizedPathCommand> = listOf(
        NormalizedPathCommand.MoveTo(0.50f, 0.03f),
        NormalizedPathCommand.CubicTo(0.78f, 0.03f, 0.95f, 0.11f, 0.95f, 0.30f),
        NormalizedPathCommand.CubicTo(0.95f, 0.56f, 0.80f, 0.83f, 0.58f, 0.94f),
        NormalizedPathCommand.CubicTo(0.53f, 0.97f, 0.47f, 0.97f, 0.42f, 0.94f),
        NormalizedPathCommand.CubicTo(0.20f, 0.83f, 0.05f, 0.56f, 0.05f, 0.30f),
        NormalizedPathCommand.CubicTo(0.05f, 0.11f, 0.22f, 0.03f, 0.50f, 0.03f),
        NormalizedPathCommand.Close,
    )

    private fun buildCornerSquareCommands(
        family: CustomCornerFamily,
        tl: Float,
        tr: Float,
        br: Float,
        bl: Float,
    ): List<NormalizedPathCommand> {
        val rTl = tl.coerceIn(0f, 0.5f)
        val rTr = tr.coerceIn(0f, 0.5f)
        val rBr = br.coerceIn(0f, 0.5f)
        val rBl = bl.coerceIn(0f, 0.5f)
        val cmds = ArrayList<NormalizedPathCommand>(16)

        cmds += NormalizedPathCommand.MoveTo(rTl, 0f)
        cmds += NormalizedPathCommand.LineTo(1f - rTr, 0f)
        appendCorner(cmds, corner = Corner.TOP_RIGHT, r = rTr, family = family)

        cmds += NormalizedPathCommand.LineTo(1f, 1f - rBr)
        appendCorner(cmds, corner = Corner.BOTTOM_RIGHT, r = rBr, family = family)

        cmds += NormalizedPathCommand.LineTo(rBl, 1f)
        appendCorner(cmds, corner = Corner.BOTTOM_LEFT, r = rBl, family = family)

        cmds += NormalizedPathCommand.LineTo(0f, rTl)
        appendCorner(cmds, corner = Corner.TOP_LEFT, r = rTl, family = family)

        cmds += NormalizedPathCommand.Close
        return cmds
    }

    private enum class Corner { TOP_RIGHT, BOTTOM_RIGHT, BOTTOM_LEFT, TOP_LEFT }

    private fun appendCorner(
        out: MutableList<NormalizedPathCommand>,
        corner: Corner,
        r: Float,
        family: CustomCornerFamily,
    ) {
        if (r <= 0.0005f) return
        if (family == CustomCornerFamily.CUT) {
            when (corner) {
                Corner.TOP_RIGHT -> out += NormalizedPathCommand.LineTo(1f, r)
                Corner.BOTTOM_RIGHT -> out += NormalizedPathCommand.LineTo(1f - r, 1f)
                Corner.BOTTOM_LEFT -> out += NormalizedPathCommand.LineTo(0f, 1f - r)
                Corner.TOP_LEFT -> out += NormalizedPathCommand.LineTo(r, 0f)
            }
            return
        }
        val c = r * (1f - CIRCLE_KAPPA)
        when (corner) {
            Corner.TOP_RIGHT -> out += NormalizedPathCommand.CubicTo(1f - c, 0f, 1f, c, 1f, r)
            Corner.BOTTOM_RIGHT -> out += NormalizedPathCommand.CubicTo(1f, 1f - c, 1f - c, 1f, 1f - r, 1f)
            Corner.BOTTOM_LEFT -> out += NormalizedPathCommand.CubicTo(c, 1f, 0f, 1f - c, 0f, 1f - r)
            Corner.TOP_LEFT -> out += NormalizedPathCommand.CubicTo(0f, c, c, 0f, r, 0f)
        }
    }

    /**
     * Converts a smooth closed polar shape into C1-continuous cubic Bezier splines
     * using centered finite-difference tangents.
     */
    private fun buildPolarParametricCommands(
        segmentCount: Int,
        sampleFn: (Float) -> Pair<Float, Float>,
    ): List<NormalizedPathCommand> {
        val points = Array(segmentCount) { idx ->
            val theta = (2.0 * PI * idx / segmentCount).toFloat()
            val (px, py) = sampleFn(theta)
            px.coerceIn(0f, 1f) to py.coerceIn(0f, 1f)
        }
        val step = (2.0 * PI / segmentCount).toFloat()
        val eps = 0.002f
        val tangents = Array(segmentCount) { idx ->
            val theta = step * idx
            val (xPlus, yPlus) = sampleFn(theta + eps)
            val (xMinus, yMinus) = sampleFn(theta - eps)
            val dxDTheta = (xPlus - xMinus) / (2f * eps)
            val dyDTheta = (yPlus - yMinus) / (2f * eps)
            (dxDTheta * step / 3f) to (dyDTheta * step / 3f)
        }

        val cmds = ArrayList<NormalizedPathCommand>(segmentCount + 2)
        cmds += NormalizedPathCommand.MoveTo(points[0].first, points[0].second)
        for (i in 0 until segmentCount) {
            val next = (i + 1) % segmentCount
            val p0 = points[i]
            val p1 = points[next]
            val t0 = tangents[i]
            val t1 = tangents[next]
            cmds += NormalizedPathCommand.CubicTo(
                x1 = (p0.first + t0.first).coerceIn(0f, 1f),
                y1 = (p0.second + t0.second).coerceIn(0f, 1f),
                x2 = (p1.first - t1.first).coerceIn(0f, 1f),
                y2 = (p1.second - t1.second).coerceIn(0f, 1f),
                x3 = p1.first,
                y3 = p1.second,
            )
        }
        cmds += NormalizedPathCommand.Close
        return cmds
    }

    private fun buildRoundedRegularPolygonCommands(
        sides: Int,
        startAngleRad: Float,
        centerY: Float,
        circumradius: Float,
        cornerRadius: Float,
    ): List<NormalizedPathCommand> {
        val vertices = Array(sides) { idx ->
            val angle = startAngleRad + (2.0 * PI * idx / sides).toFloat()
            val x = (0.5f + circumradius * cos(angle.toDouble()).toFloat()).coerceIn(0f, 1f)
            val y = (centerY + circumradius * sin(angle.toDouble()).toFloat()).coerceIn(0f, 1f)
            x to y
        }
        val cmds = ArrayList<NormalizedPathCommand>(sides * 2 + 2)
        val entries = Array(sides) { 0f to 0f }
        val exits = Array(sides) { 0f to 0f }

        for (i in 0 until sides) {
            val prev = vertices[(i - 1 + sides) % sides]
            val curr = vertices[i]
            val next = vertices[(i + 1) % sides]
            val lenIn = hypot((curr.first - prev.first).toDouble(), (curr.second - prev.second).toDouble()).toFloat()
            val lenOut = hypot((next.first - curr.first).toDouble(), (next.second - curr.second).toDouble()).toFloat()
            val trimIn = minOf(cornerRadius, lenIn * 0.42f)
            val trimOut = minOf(cornerRadius, lenOut * 0.42f)
            entries[i] = (
                curr.first - (curr.first - prev.first) * (trimIn / lenIn)
                ) to (
                curr.second - (curr.second - prev.second) * (trimIn / lenIn)
                )
            exits[i] = (
                curr.first + (next.first - curr.first) * (trimOut / lenOut)
                ) to (
                curr.second + (next.second - curr.second) * (trimOut / lenOut)
                )
        }

        cmds += NormalizedPathCommand.MoveTo(entries[0].first, entries[0].second)
        for (i in 0 until sides) {
            val corner = vertices[i]
            val entry = entries[i]
            val exit = exits[i]
            // Quadratic corner converted to cubic (2/3 weight toward corner vertex)
            val c1x = entry.first + (corner.first - entry.first) * (2f / 3f)
            val c1y = entry.second + (corner.second - entry.second) * (2f / 3f)
            val c2x = exit.first + (corner.first - exit.first) * (2f / 3f)
            val c2y = exit.second + (corner.second - exit.second) * (2f / 3f)
            cmds += NormalizedPathCommand.CubicTo(c1x, c1y, c2x, c2y, exit.first, exit.second)
            val nextEntry = entries[(i + 1) % sides]
            cmds += NormalizedPathCommand.LineTo(nextEntry.first, nextEntry.second)
        }
        cmds += NormalizedPathCommand.Close
        return cmds
    }
}
