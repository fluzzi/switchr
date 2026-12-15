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
    SQUARE,
    ROUNDED,
    CUT,
}

enum class CustomShapeBaseMode {
    CORNERS,
    ORGANIC_PEBBLE,
}

data class CustomIconShapeSpec(
    val cornerFamily: CustomCornerFamily = CustomCornerFamily.ROUNDED,
    val cornersLinked: Boolean = true,
    val globalCornerSize: Float = 0.25f,
    val topLeft: Float = 0.25f,
    val topRight: Float = 0.25f,
    val bottomRight: Float = 0.25f,
    val bottomLeft: Float = 0.25f,
    val topLeftFamily: CustomCornerFamily? = null,
    val topRightFamily: CustomCornerFamily? = null,
    val bottomRightFamily: CustomCornerFamily? = null,
    val bottomLeftFamily: CustomCornerFamily? = null,
    val curveTension: Float = DEFAULT_CURVE_TENSION,
    val baseMode: CustomShapeBaseMode = CustomShapeBaseMode.CORNERS,
    val organicSquash: Float = DEFAULT_ORGANIC_SQUASH,
    val organicAsymmetry: Float = DEFAULT_ORGANIC_ASYMMETRY,
    val organicRotation: Float = DEFAULT_ORGANIC_ROTATION,
) {
    init {
        validateUnitFraction(globalCornerSize, "globalCornerSize")
        validateUnitFraction(topLeft, "topLeft")
        validateUnitFraction(topRight, "topRight")
        validateUnitFraction(bottomRight, "bottomRight")
        validateUnitFraction(bottomLeft, "bottomLeft")
        validateUnitFraction(curveTension, "curveTension")
        validateUnitFraction(organicSquash, "organicSquash")
        validateUnitFraction(organicAsymmetry, "organicAsymmetry")
        validateUnitFraction(organicRotation, "organicRotation")
    }

    val effectiveTopLeftFamily: CustomCornerFamily
        get() = if (cornersLinked) cornerFamily else (topLeftFamily ?: cornerFamily)

    val effectiveTopRightFamily: CustomCornerFamily
        get() = if (cornersLinked) cornerFamily else (topRightFamily ?: cornerFamily)

    val effectiveBottomRightFamily: CustomCornerFamily
        get() = if (cornersLinked) cornerFamily else (bottomRightFamily ?: cornerFamily)

    val effectiveBottomLeftFamily: CustomCornerFamily
        get() = if (cornersLinked) cornerFamily else (bottomLeftFamily ?: cornerFamily)

    val effectiveTopLeft: Float
        get() = if (effectiveTopLeftFamily == CustomCornerFamily.SQUARE) {
            0f
        } else if (cornersLinked) {
            globalCornerSize
        } else {
            topLeft
        }

    val effectiveTopRight: Float
        get() = if (effectiveTopRightFamily == CustomCornerFamily.SQUARE) {
            0f
        } else if (cornersLinked) {
            globalCornerSize
        } else {
            topRight
        }

    val effectiveBottomRight: Float
        get() = if (effectiveBottomRightFamily == CustomCornerFamily.SQUARE) {
            0f
        } else if (cornersLinked) {
            globalCornerSize
        } else {
            bottomRight
        }

    val effectiveBottomLeft: Float
        get() = if (effectiveBottomLeftFamily == CustomCornerFamily.SQUARE) {
            0f
        } else if (cornersLinked) {
            globalCornerSize
        } else {
            bottomLeft
        }

    val hasAnyRoundedCorner: Boolean
        get() = effectiveTopLeftFamily == CustomCornerFamily.ROUNDED ||
            effectiveTopRightFamily == CustomCornerFamily.ROUNDED ||
            effectiveBottomRightFamily == CustomCornerFamily.ROUNDED ||
            effectiveBottomLeftFamily == CustomCornerFamily.ROUNDED

    fun cacheToken(): String {
        if (baseMode == CustomShapeBaseMode.ORGANIC_PEBBLE) {
            val s = quantizeUnit(organicSquash)
            val a = quantizeUnit(organicAsymmetry)
            val r = quantizeUnit(organicRotation)
            return "CUSTOM_PEBBLE_S${s}_A${a}_R${r}"
        }
        val fTl = familyCode(effectiveTopLeftFamily)
        val fTr = familyCode(effectiveTopRightFamily)
        val fBr = familyCode(effectiveBottomRightFamily)
        val fBl = familyCode(effectiveBottomLeftFamily)
        val tl = quantizeUnit(effectiveTopLeft)
        val tr = quantizeUnit(effectiveTopRight)
        val br = quantizeUnit(effectiveBottomRight)
        val bl = quantizeUnit(effectiveBottomLeft)
        val tension = quantizeUnit(curveTension)
        return "CUSTOM_${fTl}${tl}_${fTr}${tr}_${fBr}${br}_${fBl}${bl}_T${tension}"
    }

    companion object {
        const val DEFAULT_CURVE_TENSION: Float = 0.5f
        const val DEFAULT_ORGANIC_SQUASH: Float = 0.55f
        const val DEFAULT_ORGANIC_ASYMMETRY: Float = 0.55f
        const val DEFAULT_ORGANIC_ROTATION: Float = 0f

        val DEFAULT = CustomIconShapeSpec()

        fun sanitizeUnitFraction(raw: Float?, default: Float): Float =
            if (raw != null && raw.isFinite()) raw.coerceIn(0f, 1f) else default

        fun fromShape(current: IconShapeSpec): CustomIconShapeSpec = when (current.preset) {
            IconShapePreset.CUSTOM -> current.custom
            IconShapePreset.ROUND -> uniformSeed(CustomCornerFamily.ROUNDED, 1.00f, 0.50f)
            IconShapePreset.SQUIRCLE -> uniformSeed(CustomCornerFamily.ROUNDED, 0.90f, 0.88f)
            IconShapePreset.ROUNDED_SQUARE -> uniformSeed(CustomCornerFamily.ROUNDED, 0.22f, 0.50f)
            IconShapePreset.SQUARE -> uniformSeed(CustomCornerFamily.ROUNDED, 0.04f, 0.50f)
            IconShapePreset.TEARDROP -> CustomIconShapeSpec(
                cornerFamily = CustomCornerFamily.ROUNDED,
                cornersLinked = false,
                globalCornerSize = 0.50f,
                topLeft = 0.50f,
                topRight = 0.50f,
                bottomRight = 0.10f,
                bottomLeft = 0.50f,
                topLeftFamily = CustomCornerFamily.ROUNDED,
                topRightFamily = CustomCornerFamily.ROUNDED,
                bottomRightFamily = CustomCornerFamily.ROUNDED,
                bottomLeftFamily = CustomCornerFamily.ROUNDED,
                curveTension = 0.50f,
            )
            IconShapePreset.CROP -> uniformSeed(CustomCornerFamily.CUT, 0.21f, 0.50f)
            IconShapePreset.OCTAGON -> uniformSeed(CustomCornerFamily.CUT, 0.293f, 0.50f)
            IconShapePreset.PEBBLE -> CustomIconShapeSpec(
                baseMode = CustomShapeBaseMode.ORGANIC_PEBBLE,
                organicSquash = DEFAULT_ORGANIC_SQUASH,
                organicAsymmetry = DEFAULT_ORGANIC_ASYMMETRY,
                organicRotation = DEFAULT_ORGANIC_ROTATION,
            )
            IconShapePreset.VESSEL -> CustomIconShapeSpec(
                cornerFamily = CustomCornerFamily.ROUNDED,
                cornersLinked = false,
                globalCornerSize = 0.46f,
                topLeft = 0.24f,
                topRight = 0.24f,
                bottomRight = 0.68f,
                bottomLeft = 0.68f,
                topLeftFamily = CustomCornerFamily.ROUNDED,
                topRightFamily = CustomCornerFamily.ROUNDED,
                bottomRightFamily = CustomCornerFamily.ROUNDED,
                bottomLeftFamily = CustomCornerFamily.ROUNDED,
                curveTension = 0.68f,
            )
            IconShapePreset.FLOWER -> uniformSeed(CustomCornerFamily.ROUNDED, 0.42f, 0.72f)
            IconShapePreset.PENTAGON -> CustomIconShapeSpec(
                cornerFamily = CustomCornerFamily.CUT,
                cornersLinked = false,
                globalCornerSize = 0.32f,
                topLeft = 0.45f,
                topRight = 0.45f,
                bottomRight = 0.18f,
                bottomLeft = 0.18f,
                topLeftFamily = CustomCornerFamily.CUT,
                topRightFamily = CustomCornerFamily.CUT,
                bottomRightFamily = CustomCornerFamily.CUT,
                bottomLeftFamily = CustomCornerFamily.CUT,
                curveTension = 0.50f,
            )
            IconShapePreset.HEXAGON_FLAT -> CustomIconShapeSpec(
                cornerFamily = CustomCornerFamily.CUT,
                cornersLinked = false,
                globalCornerSize = 0.34f,
                topLeft = 0.34f,
                topRight = 0.34f,
                bottomRight = 0.34f,
                bottomLeft = 0.34f,
                topLeftFamily = CustomCornerFamily.CUT,
                topRightFamily = CustomCornerFamily.CUT,
                bottomRightFamily = CustomCornerFamily.CUT,
                bottomLeftFamily = CustomCornerFamily.CUT,
                curveTension = 0.50f,
            )
            IconShapePreset.HEXAGON_POINTY -> uniformSeed(CustomCornerFamily.CUT, 0.36f, 0.50f)
            IconShapePreset.HEPTAGON -> uniformSeed(CustomCornerFamily.CUT, 0.26f, 0.50f)
        }

        private fun uniformSeed(
            family: CustomCornerFamily,
            size: Float,
            tension: Float,
        ): CustomIconShapeSpec = CustomIconShapeSpec(
            cornerFamily = family,
            cornersLinked = true,
            globalCornerSize = size,
            topLeft = size,
            topRight = size,
            bottomRight = size,
            bottomLeft = size,
            curveTension = tension,
        )

        private fun familyCode(family: CustomCornerFamily): String = when (family) {
            CustomCornerFamily.SQUARE -> "S"
            CustomCornerFamily.ROUNDED -> "R"
            CustomCornerFamily.CUT -> "C"
        }

        private fun quantizeUnit(value: Float): Int =
            (value * 1000f).roundToInt().coerceIn(0, 1000)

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
    private const val MIN_CURVE_KAPPA = 0.30f
    private const val CIRCLE_KAPPA = 0.5522848f
    private const val MAX_CURVE_KAPPA = 0.95f

    internal fun kappaForTension(curveTension: Float): Float {
        val t = curveTension.coerceIn(0f, 1f)
        return if (t <= 0.5f) {
            MIN_CURVE_KAPPA + (CIRCLE_KAPPA - MIN_CURVE_KAPPA) * (t * 2f)
        } else {
            CIRCLE_KAPPA + (MAX_CURVE_KAPPA - CIRCLE_KAPPA) * ((t - 0.5f) * 2f)
        }
    }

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
            if (c.baseMode == CustomShapeBaseMode.ORGANIC_PEBBLE) {
                buildOrganicPebbleCommands(
                    squash = c.organicSquash,
                    asymmetry = c.organicAsymmetry,
                    rotation = c.organicRotation,
                )
            } else {
                buildCornerSquareCommands(
                    tlFamily = c.effectiveTopLeftFamily,
                    trFamily = c.effectiveTopRightFamily,
                    brFamily = c.effectiveBottomRightFamily,
                    blFamily = c.effectiveBottomLeftFamily,
                    tl = c.effectiveTopLeft,
                    tr = c.effectiveTopRight,
                    br = c.effectiveBottomRight,
                    bl = c.effectiveBottomLeft,
                    kappa = kappaForTension(c.curveTension),
                )
            }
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
    ): List<NormalizedPathCommand> = buildCornerSquareCommands(
        tlFamily = family,
        trFamily = family,
        brFamily = family,
        blFamily = family,
        tl = tl,
        tr = tr,
        br = br,
        bl = bl,
        kappa = CIRCLE_KAPPA,
    )

    private fun buildCornerSquareCommands(
        tlFamily: CustomCornerFamily,
        trFamily: CustomCornerFamily,
        brFamily: CustomCornerFamily,
        blFamily: CustomCornerFamily,
        tl: Float,
        tr: Float,
        br: Float,
        bl: Float,
        kappa: Float,
    ): List<NormalizedPathCommand> {
        val rawTl = if (tlFamily == CustomCornerFamily.SQUARE) 0f else tl.coerceIn(0f, 1f)
        val rawTr = if (trFamily == CustomCornerFamily.SQUARE) 0f else tr.coerceIn(0f, 1f)
        val rawBr = if (brFamily == CustomCornerFamily.SQUARE) 0f else br.coerceIn(0f, 1f)
        val rawBl = if (blFamily == CustomCornerFamily.SQUARE) 0f else bl.coerceIn(0f, 1f)
        val scale = minOf(
            1f,
            1f / maxOf(1f, rawTl + rawTr),
            1f / maxOf(1f, rawTr + rawBr),
            1f / maxOf(1f, rawBr + rawBl),
            1f / maxOf(1f, rawBl + rawTl),
        )
        val rTl = rawTl * scale
        val rTr = rawTr * scale
        val rBr = rawBr * scale
        val rBl = rawBl * scale
        val cmds = ArrayList<NormalizedPathCommand>(16)

        cmds += NormalizedPathCommand.MoveTo(rTl, 0f)
        cmds += NormalizedPathCommand.LineTo(1f - rTr, 0f)
        appendCorner(cmds, corner = Corner.TOP_RIGHT, r = rTr, family = trFamily, kappa = kappa)

        cmds += NormalizedPathCommand.LineTo(1f, 1f - rBr)
        appendCorner(cmds, corner = Corner.BOTTOM_RIGHT, r = rBr, family = brFamily, kappa = kappa)

        cmds += NormalizedPathCommand.LineTo(rBl, 1f)
        appendCorner(cmds, corner = Corner.BOTTOM_LEFT, r = rBl, family = blFamily, kappa = kappa)

        cmds += NormalizedPathCommand.LineTo(0f, rTl)
        appendCorner(cmds, corner = Corner.TOP_LEFT, r = rTl, family = tlFamily, kappa = kappa)

        cmds += NormalizedPathCommand.Close
        return cmds
    }

    private enum class Corner { TOP_RIGHT, BOTTOM_RIGHT, BOTTOM_LEFT, TOP_LEFT }

    private fun appendCorner(
        out: MutableList<NormalizedPathCommand>,
        corner: Corner,
        r: Float,
        family: CustomCornerFamily,
        kappa: Float,
    ) {
        if (r <= 0.0005f || family == CustomCornerFamily.SQUARE) return
        if (family == CustomCornerFamily.CUT) {
            when (corner) {
                Corner.TOP_RIGHT -> out += NormalizedPathCommand.LineTo(1f, r)
                Corner.BOTTOM_RIGHT -> out += NormalizedPathCommand.LineTo(1f - r, 1f)
                Corner.BOTTOM_LEFT -> out += NormalizedPathCommand.LineTo(0f, 1f - r)
                Corner.TOP_LEFT -> out += NormalizedPathCommand.LineTo(r, 0f)
            }
            return
        }
        val c = r * (1f - kappa)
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

    /**
     * Generates a C1-continuous organic pebble closed spline with analytical containment inside
     * [0f..1f] x [0f..1f] and bit-exact equivalence to [IconShapePreset.PEBBLE] at (0.55f, 0.55f, 0f).
     */
    private fun buildOrganicPebbleCommands(
        squash: Float,
        asymmetry: Float,
        rotation: Float,
    ): List<NormalizedPathCommand> {
        val s = squash.coerceIn(0f, 1f)
        val a = asymmetry.coerceIn(0f, 1f)
        val rot = rotation.coerceIn(0f, 1f)

        val squashScale = when {
            abs(s - CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH) < 1e-6f -> 1.0
            s < CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH ->
                (s / CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH).toDouble()
            else -> 1.0 + ((s - CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH) / 0.45f).toDouble() * 0.85
        }
        val asymScale = when {
            abs(a - CustomIconShapeSpec.DEFAULT_ORGANIC_ASYMMETRY) < 1e-6f -> 1.0
            a < CustomIconShapeSpec.DEFAULT_ORGANIC_ASYMMETRY ->
                (a / CustomIconShapeSpec.DEFAULT_ORGANIC_ASYMMETRY).toDouble()
            else -> 1.0 + ((a - CustomIconShapeSpec.DEFAULT_ORGANIC_ASYMMETRY) / 0.45f).toDouble() * 0.85
        }
        val baseOffset = when {
            abs(s - CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH) < 1e-6f -> 0.0
            s < CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH ->
                ((CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH - s) / CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH).toDouble() * 0.042
            else ->
                -((s - CustomIconShapeSpec.DEFAULT_ORGANIC_SQUASH) / 0.45f).toDouble() * 0.012
        }
        val baseR = 0.415 + baseOffset
        val rotRad = if (abs(rot) < 1e-6f) 0.0 else rot.toDouble() * 2.0 * PI

        fun rawRadius(theta: Double): Double {
            val pAngle = theta - rotRad
            return baseR +
                (0.042 * squashScale) * cos(2.0 * pAngle - 0.65) +
                (0.022 * asymScale) * sin(3.0 * pAngle + 0.30) -
                (0.014 * asymScale) * cos(pAngle + 0.40)
        }

        val safeHalfExtent = 0.485
        var peakHalfExtent = 0.0
        for (k in 0 until 112) {
            val thetaK = 2.0 * PI * k / 112.0
            val rK = rawRadius(thetaK)
            val hx = abs(rK * cos(thetaK))
            val hy = abs(rK * sin(thetaK))
            if (hx > peakHalfExtent) peakHalfExtent = hx
            if (hy > peakHalfExtent) peakHalfExtent = hy
        }
        val fitScale = if (peakHalfExtent <= safeHalfExtent) 1.0 else (safeHalfExtent / peakHalfExtent)

        return buildPolarParametricCommands(segmentCount = 28) { theta ->
            val t = theta.toDouble()
            val r = rawRadius(t) * fitScale
            val x = 0.5 + r * cos(t)
            val y = 0.5 + r * sin(t)
            x.toFloat() to y.toFloat()
        }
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
