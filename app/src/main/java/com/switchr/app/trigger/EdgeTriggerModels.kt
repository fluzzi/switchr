package com.switchr.app.trigger

import com.switchr.app.model.EdgeSide

/**
 * Pure JVM screen rectangle in physical display pixels.
 */
data class ScreenRect(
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

    val isEmpty: Boolean
        get() = width == 0 || height == 0

    val area: Long
        get() = width.toLong() * height.toLong()

    fun intersect(other: ScreenRect): ScreenRect? {
        val nl = maxOf(left, other.left)
        val nt = maxOf(top, other.top)
        val nr = minOf(right, other.right)
        val nb = minOf(bottom, other.bottom)
        return if (nr > nl && nb > nt) ScreenRect(nl, nt, nr, nb) else null
    }

    fun contains(other: ScreenRect): Boolean =
        !isEmpty &&
            !other.isEmpty &&
            other.left >= left &&
            other.top >= top &&
            other.right <= right &&
            other.bottom <= bottom

    companion object {
        val EMPTY: ScreenRect = ScreenRect(0, 0, 0, 0)
    }
}

enum class ScreenOrientation {
    PORTRAIT,
    LANDSCAPE,
    ;

    companion object {
        fun fromBounds(bounds: ScreenRect): ScreenOrientation =
            if (bounds.width > bounds.height) LANDSCAPE else PORTRAIT
    }
}

/**
 * 1C: Independent behavior role per physical edge.
 */
enum class EdgeRole {
    SLIDE,
    SLIDEBAR,
    DISABLED,
}

/**
 * 1C: Controls whether pinned apps are shared across edges or scoped per edge.
 */
enum class PinnedSetBinding {
    SHARED,
    PER_EDGE,
}

enum class PinnedSetSlot {
    SHARED,
    LEFT,
    RIGHT,
}

data class EdgeBehaviorConfig(
    val role: EdgeRole = EdgeRole.SLIDE,
    val pinnedSetBinding: PinnedSetBinding = PinnedSetBinding.SHARED,
) {
    val isEnabled: Boolean
        get() = role != EdgeRole.DISABLED

    fun resolvedPinnedSlot(edge: EdgeSide): PinnedSetSlot = when (pinnedSetBinding) {
        PinnedSetBinding.SHARED -> PinnedSetSlot.SHARED
        PinnedSetBinding.PER_EDGE -> if (edge == EdgeSide.LEFT) PinnedSetSlot.LEFT else PinnedSetSlot.RIGHT
    }
}

/**
 * 5A: Granular per-package edge exclusion for apps with navigation drawers.
 */
enum class EdgeExclusionMode {
    NONE,
    LEFT_ONLY,
    RIGHT_ONLY,
    BOTH,
    ;

    fun isExcluded(edge: EdgeSide): Boolean = when (this) {
        NONE -> false
        LEFT_ONLY -> edge == EdgeSide.LEFT
        RIGHT_ONLY -> edge == EdgeSide.RIGHT
        BOTH -> true
    }
}

/**
 * 1B: Policy when software keyboard (IME) is visible on screen.
 */
enum class ImeBehavior {
    DISABLED,
    HIDE,
    TRIM_ABOVE_IME,
}

/**
 * Hybrid coexistence strategy between Switchr edge strips and AOSP SystemUI EdgeBackGestureHandler.
 */
enum class BackCoexistenceMode {
    /**
     * Unprivileged Android 12–17 mode: keeps each strip <= 200 dp tall (truncated via floor)
     * so View.setSystemGestureExclusionRects prevents EdgeBackGestureHandler pilfering 10/10 times.
     */
    STANDARD_200DP_CAP,

    /**
     * Power-user opt-in mode allowing strip heights > 200 dp (e.g. 2/3 screen height)
     * when paired with ADB back_gesture_inset_scale override or future Shizuku integration (TKT-007).
     */
    EXTENDED_ABOVE_200DP,
}

/**
 * 5B: Orientation-specific edge strip geometry profile with independent parameter validation
 * so live UI sliders and mode switches never throw on clamping combinations.
 */
data class OrientationTriggerProfile(
    val enabled: Boolean = true,
    val topOffsetFraction: Float = 0f,
    val standardHeightDp: Int = DEFAULT_STANDARD_HEIGHT_DP,
    val extendedHeightFraction: Float = TWO_THIRDS_FRACTION,
    val thicknessDp: Int = DEFAULT_THICKNESS_DP,
) {
    init {
        require(topOffsetFraction.isFinite() && topOffsetFraction in 0f..MAX_TOP_OFFSET_FRACTION) {
            "topOffsetFraction ($topOffsetFraction) must be finite and in 0f..$MAX_TOP_OFFSET_FRACTION"
        }
        require(standardHeightDp in MIN_STANDARD_HEIGHT_DP..MAX_STANDARD_HEIGHT_DP) {
            "standardHeightDp ($standardHeightDp) must be in $MIN_STANDARD_HEIGHT_DP..$MAX_STANDARD_HEIGHT_DP"
        }
        require(extendedHeightFraction.isFinite() && extendedHeightFraction in MIN_EXTENDED_HEIGHT_FRACTION..1f) {
            "extendedHeightFraction ($extendedHeightFraction) must be finite and in $MIN_EXTENDED_HEIGHT_FRACTION..1f"
        }
        require(thicknessDp in MIN_THICKNESS_DP..MAX_THICKNESS_DP) {
            "thicknessDp ($thicknessDp) must be in $MIN_THICKNESS_DP..$MAX_THICKNESS_DP"
        }
    }

    companion object {
        const val TWO_THIRDS_FRACTION: Float = 2f / 3f
        const val MIN_EXTENDED_HEIGHT_FRACTION: Float = 0.10f
        const val MAX_TOP_OFFSET_FRACTION: Float = 0.90f
        const val DEFAULT_PORTRAIT_TOP_OFFSET_FRACTION: Float = 0.22f
        const val DEFAULT_LANDSCAPE_TOP_OFFSET_FRACTION: Float = 0.0f
        const val MIN_STANDARD_HEIGHT_DP: Int = 48
        const val MAX_STANDARD_HEIGHT_DP: Int = 200
        const val DEFAULT_STANDARD_HEIGHT_DP: Int = 200
        const val DEFAULT_THICKNESS_DP: Int = 20
        const val MIN_THICKNESS_DP: Int = 8
        const val MAX_THICKNESS_DP: Int = 64
    }
}

/**
 * Immutable configuration snapshot for edge trigger strips and empirical coexistence controls.
 * Uses canonical normalization and defensive unmodifiable copying on [appExclusions].
 */
class EdgeTriggerConfig private constructor(
    val leftEdge: EdgeBehaviorConfig,
    val rightEdge: EdgeBehaviorConfig,
    val portraitProfile: OrientationTriggerProfile,
    val landscapeProfile: OrientationTriggerProfile,
    val imeBehavior: ImeBehavior,
    val imeBackGapDp: Int,
    val autoHideInFullscreen: Boolean,
    val autoPauseInLandscape: Boolean,
    val coexistenceMode: BackCoexistenceMode,
    val requestSystemGestureExclusion: Boolean,
    val diagnosticOverlayVisible: Boolean,
    val appExclusions: Map<String, EdgeExclusionMode>,
) {
    init {
        require(imeBackGapDp in 0..MAX_IME_BACK_GAP_DP) {
            "imeBackGapDp ($imeBackGapDp) must be in 0..$MAX_IME_BACK_GAP_DP"
        }
    }

    fun behaviorFor(edge: EdgeSide): EdgeBehaviorConfig =
        if (edge == EdgeSide.LEFT) leftEdge else rightEdge

    fun profileFor(orientation: ScreenOrientation): OrientationTriggerProfile =
        if (orientation == ScreenOrientation.PORTRAIT) portraitProfile else landscapeProfile

    fun exclusionForPackage(packageName: String?): EdgeExclusionMode =
        if (packageName.isNullOrEmpty()) EdgeExclusionMode.NONE else appExclusions[packageName] ?: EdgeExclusionMode.NONE

    fun copy(
        leftEdge: EdgeBehaviorConfig = this.leftEdge,
        rightEdge: EdgeBehaviorConfig = this.rightEdge,
        portraitProfile: OrientationTriggerProfile = this.portraitProfile,
        landscapeProfile: OrientationTriggerProfile = this.landscapeProfile,
        imeBehavior: ImeBehavior = this.imeBehavior,
        imeBackGapDp: Int = this.imeBackGapDp,
        autoHideInFullscreen: Boolean = this.autoHideInFullscreen,
        autoPauseInLandscape: Boolean = this.autoPauseInLandscape,
        coexistenceMode: BackCoexistenceMode = this.coexistenceMode,
        requestSystemGestureExclusion: Boolean = this.requestSystemGestureExclusion,
        diagnosticOverlayVisible: Boolean = this.diagnosticOverlayVisible,
        appExclusions: Map<String, EdgeExclusionMode> = this.appExclusions,
    ): EdgeTriggerConfig = invoke(
        leftEdge = leftEdge,
        rightEdge = rightEdge,
        portraitProfile = portraitProfile,
        landscapeProfile = landscapeProfile,
        imeBehavior = imeBehavior,
        imeBackGapDp = imeBackGapDp,
        autoHideInFullscreen = autoHideInFullscreen,
        autoPauseInLandscape = autoPauseInLandscape,
        coexistenceMode = coexistenceMode,
        requestSystemGestureExclusion = requestSystemGestureExclusion,
        diagnosticOverlayVisible = diagnosticOverlayVisible,
        appExclusions = appExclusions,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EdgeTriggerConfig) return false
        return leftEdge == other.leftEdge &&
            rightEdge == other.rightEdge &&
            portraitProfile == other.portraitProfile &&
            landscapeProfile == other.landscapeProfile &&
            imeBehavior == other.imeBehavior &&
            imeBackGapDp == other.imeBackGapDp &&
            autoHideInFullscreen == other.autoHideInFullscreen &&
            autoPauseInLandscape == other.autoPauseInLandscape &&
            coexistenceMode == other.coexistenceMode &&
            requestSystemGestureExclusion == other.requestSystemGestureExclusion &&
            diagnosticOverlayVisible == other.diagnosticOverlayVisible &&
            appExclusions == other.appExclusions
    }

    override fun hashCode(): Int {
        var result = leftEdge.hashCode()
        result = 31 * result + rightEdge.hashCode()
        result = 31 * result + portraitProfile.hashCode()
        result = 31 * result + landscapeProfile.hashCode()
        result = 31 * result + imeBehavior.hashCode()
        result = 31 * result + imeBackGapDp
        result = 31 * result + autoHideInFullscreen.hashCode()
        result = 31 * result + autoPauseInLandscape.hashCode()
        result = 31 * result + coexistenceMode.hashCode()
        result = 31 * result + requestSystemGestureExclusion.hashCode()
        result = 31 * result + diagnosticOverlayVisible.hashCode()
        result = 31 * result + appExclusions.hashCode()
        return result
    }

    override fun toString(): String =
        "EdgeTriggerConfig(leftEdge=$leftEdge, rightEdge=$rightEdge, " +
            "portraitProfile=$portraitProfile, landscapeProfile=$landscapeProfile, " +
            "imeBehavior=$imeBehavior, imeBackGapDp=$imeBackGapDp, " +
            "autoHideInFullscreen=$autoHideInFullscreen, autoPauseInLandscape=$autoPauseInLandscape, " +
            "coexistenceMode=$coexistenceMode, requestSystemGestureExclusion=$requestSystemGestureExclusion, " +
            "diagnosticOverlayVisible=$diagnosticOverlayVisible, appExclusions=$appExclusions)"

    companion object {
        const val DEFAULT_IME_BACK_GAP_DP: Int = 100
        const val MAX_IME_BACK_GAP_DP: Int = 200

        operator fun invoke(
            leftEdge: EdgeBehaviorConfig = EdgeBehaviorConfig(),
            rightEdge: EdgeBehaviorConfig = EdgeBehaviorConfig(),
            portraitProfile: OrientationTriggerProfile = OrientationTriggerProfile(
                topOffsetFraction = OrientationTriggerProfile.DEFAULT_PORTRAIT_TOP_OFFSET_FRACTION,
            ),
            landscapeProfile: OrientationTriggerProfile = OrientationTriggerProfile(
                topOffsetFraction = OrientationTriggerProfile.DEFAULT_LANDSCAPE_TOP_OFFSET_FRACTION,
            ),
            imeBehavior: ImeBehavior = ImeBehavior.TRIM_ABOVE_IME,
            imeBackGapDp: Int = DEFAULT_IME_BACK_GAP_DP,
            autoHideInFullscreen: Boolean = true,
            autoPauseInLandscape: Boolean = false,
            coexistenceMode: BackCoexistenceMode = BackCoexistenceMode.STANDARD_200DP_CAP,
            requestSystemGestureExclusion: Boolean = true,
            diagnosticOverlayVisible: Boolean = false,
            appExclusions: Map<String, EdgeExclusionMode> = emptyMap(),
        ): EdgeTriggerConfig {
            val normalizedExclusions = buildMap {
                for ((pkg, mode) in appExclusions) {
                    require(pkg.isNotBlank() && pkg == pkg.trim()) {
                        "Exclusion package key must be non-blank and trimmed: '$pkg'"
                    }
                    if (mode != EdgeExclusionMode.NONE) {
                        put(pkg, mode)
                    }
                }
            }
            return EdgeTriggerConfig(
                leftEdge = leftEdge,
                rightEdge = rightEdge,
                portraitProfile = portraitProfile,
                landscapeProfile = landscapeProfile,
                imeBehavior = imeBehavior,
                imeBackGapDp = imeBackGapDp,
                autoHideInFullscreen = autoHideInFullscreen,
                autoPauseInLandscape = autoPauseInLandscape,
                coexistenceMode = coexistenceMode,
                requestSystemGestureExclusion = requestSystemGestureExclusion,
                diagnosticOverlayVisible = diagnosticOverlayVisible,
                appExclusions = java.util.Map.copyOf(normalizedExclusions),
            )
        }
    }
}

enum class StripSuppressionReason {
    NONE,
    SERVICE_DISCONNECTED,
    INVALID_SCREEN_BOUNDS,
    ROLE_DISABLED,
    PROFILE_DISABLED,
    LANDSCAPE_AUTO_PAUSED,
    FULLSCREEN,
    EXCLUDED_APP,
    IME_HIDDEN,
    IME_TRIMMED_BELOW_MIN_HEIGHT,
    ATTACHMENT_FAILED,
}

enum class VerticalHitZone {
    TOP,
    UPPER_CENTER,
    CENTER,
}

data class EdgeSwipeRecord(
    val sequenceId: Long,
    val edge: EdgeSide,
    val role: EdgeRole,
    val touchYRatioInScreen: Float,
    val touchYRatioInStrip: Float,
    val verticalZone: VerticalHitZone,
    val inwardDeltaXPx: Float,
    val durationMs: Long,
) {
    init {
        require(sequenceId > 0L) { "sequenceId ($sequenceId) must be > 0" }
        require(touchYRatioInScreen.isFinite() && touchYRatioInScreen in 0f..1f) {
            "touchYRatioInScreen ($touchYRatioInScreen) must be in 0f..1f"
        }
        require(touchYRatioInStrip.isFinite() && touchYRatioInStrip in 0f..1f) {
            "touchYRatioInStrip ($touchYRatioInStrip) must be in 0f..1f"
        }
        require(inwardDeltaXPx.isFinite() && inwardDeltaXPx >= 0f) {
            "inwardDeltaXPx ($inwardDeltaXPx) must be finite and >= 0f"
        }
        require(durationMs >= 0L) { "durationMs ($durationMs) must be >= 0" }
    }
}

data class EdgeStripRuntimeState(
    val edge: EdgeSide,
    val role: EdgeRole = EdgeRole.SLIDE,
    val pinnedSetSlot: PinnedSetSlot = PinnedSetSlot.SHARED,
    val isVisible: Boolean = false,
    val bounds: ScreenRect = ScreenRect.EMPTY,
    val isShiftedByIme: Boolean = false,
    val effectiveHeightDp: Int = 0,
    val effectiveTopRatio: Float = 0f,
    val effectiveBottomRatio: Float = 0f,
    val suppressionReason: StripSuppressionReason = StripSuppressionReason.SERVICE_DISCONNECTED,
) {
    init {
        require(effectiveHeightDp >= 0) { "effectiveHeightDp ($effectiveHeightDp) must be >= 0" }
        require(effectiveTopRatio.isFinite() && effectiveTopRatio in 0f..1f) {
            "effectiveTopRatio ($effectiveTopRatio) must be in 0f..1f"
        }
        require(effectiveBottomRatio.isFinite() && effectiveBottomRatio in 0f..1f) {
            "effectiveBottomRatio ($effectiveBottomRatio) must be in 0f..1f"
        }
    }
}

/**
 * Immutable runtime diagnostics and swipe telemetry snapshot published to MainActivity.
 * Uses defensive unmodifiable copying on [recentSwipes].
 */
class EdgeTriggerDiagnosticsState private constructor(
    val isServiceConnected: Boolean,
    val sessionId: Long,
    val orientation: ScreenOrientation,
    val screenBounds: ScreenRect,
    val density: Float,
    val foregroundAppPackage: String?,
    val lastExternalForegroundPackage: String?,
    val activeExclusionMode: EdgeExclusionMode,
    val isImeVisible: Boolean,
    val imeBounds: ScreenRect?,
    val imeBackGapDp: Int,
    val isFullscreen: Boolean,
    val coexistenceMode: BackCoexistenceMode,
    val leftStrip: EdgeStripRuntimeState,
    val rightStrip: EdgeStripRuntimeState,
    val totalCapturedSwipes: Int,
    val leftCapturedSwipes: Int,
    val rightCapturedSwipes: Int,
    val lastSwipe: EdgeSwipeRecord?,
    val recentSwipes: List<EdgeSwipeRecord>,
) {
    init {
        require(sessionId >= 0L) { "sessionId ($sessionId) must be >= 0" }
        require(density.isFinite() && density > 0f) { "density ($density) must be finite and > 0f" }
        require(imeBackGapDp >= 0) { "imeBackGapDp ($imeBackGapDp) must be >= 0" }
        require(totalCapturedSwipes >= 0) { "totalCapturedSwipes ($totalCapturedSwipes) must be >= 0" }
        require(leftCapturedSwipes >= 0) { "leftCapturedSwipes ($leftCapturedSwipes) must be >= 0" }
        require(rightCapturedSwipes >= 0) { "rightCapturedSwipes ($rightCapturedSwipes) must be >= 0" }
    }

    fun copy(
        isServiceConnected: Boolean = this.isServiceConnected,
        sessionId: Long = this.sessionId,
        orientation: ScreenOrientation = this.orientation,
        screenBounds: ScreenRect = this.screenBounds,
        density: Float = this.density,
        foregroundAppPackage: String? = this.foregroundAppPackage,
        lastExternalForegroundPackage: String? = this.lastExternalForegroundPackage,
        activeExclusionMode: EdgeExclusionMode = this.activeExclusionMode,
        isImeVisible: Boolean = this.isImeVisible,
        imeBounds: ScreenRect? = this.imeBounds,
        imeBackGapDp: Int = this.imeBackGapDp,
        isFullscreen: Boolean = this.isFullscreen,
        coexistenceMode: BackCoexistenceMode = this.coexistenceMode,
        leftStrip: EdgeStripRuntimeState = this.leftStrip,
        rightStrip: EdgeStripRuntimeState = this.rightStrip,
        totalCapturedSwipes: Int = this.totalCapturedSwipes,
        leftCapturedSwipes: Int = this.leftCapturedSwipes,
        rightCapturedSwipes: Int = this.rightCapturedSwipes,
        lastSwipe: EdgeSwipeRecord? = this.lastSwipe,
        recentSwipes: List<EdgeSwipeRecord> = this.recentSwipes,
    ): EdgeTriggerDiagnosticsState = invoke(
        isServiceConnected = isServiceConnected,
        sessionId = sessionId,
        orientation = orientation,
        screenBounds = screenBounds,
        density = density,
        foregroundAppPackage = foregroundAppPackage,
        lastExternalForegroundPackage = lastExternalForegroundPackage,
        activeExclusionMode = activeExclusionMode,
        isImeVisible = isImeVisible,
        imeBounds = imeBounds,
        imeBackGapDp = imeBackGapDp,
        isFullscreen = isFullscreen,
        coexistenceMode = coexistenceMode,
        leftStrip = leftStrip,
        rightStrip = rightStrip,
        totalCapturedSwipes = totalCapturedSwipes,
        leftCapturedSwipes = leftCapturedSwipes,
        rightCapturedSwipes = rightCapturedSwipes,
        lastSwipe = lastSwipe,
        recentSwipes = recentSwipes,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EdgeTriggerDiagnosticsState) return false
        return isServiceConnected == other.isServiceConnected &&
            sessionId == other.sessionId &&
            orientation == other.orientation &&
            screenBounds == other.screenBounds &&
            density == other.density &&
            foregroundAppPackage == other.foregroundAppPackage &&
            lastExternalForegroundPackage == other.lastExternalForegroundPackage &&
            activeExclusionMode == other.activeExclusionMode &&
            isImeVisible == other.isImeVisible &&
            imeBounds == other.imeBounds &&
            imeBackGapDp == other.imeBackGapDp &&
            isFullscreen == other.isFullscreen &&
            coexistenceMode == other.coexistenceMode &&
            leftStrip == other.leftStrip &&
            rightStrip == other.rightStrip &&
            totalCapturedSwipes == other.totalCapturedSwipes &&
            leftCapturedSwipes == other.leftCapturedSwipes &&
            rightCapturedSwipes == other.rightCapturedSwipes &&
            lastSwipe == other.lastSwipe &&
            recentSwipes == other.recentSwipes
    }

    override fun hashCode(): Int {
        var result = isServiceConnected.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + orientation.hashCode()
        result = 31 * result + screenBounds.hashCode()
        result = 31 * result + density.hashCode()
        result = 31 * result + (foregroundAppPackage?.hashCode() ?: 0)
        result = 31 * result + (lastExternalForegroundPackage?.hashCode() ?: 0)
        result = 31 * result + activeExclusionMode.hashCode()
        result = 31 * result + isImeVisible.hashCode()
        result = 31 * result + (imeBounds?.hashCode() ?: 0)
        result = 31 * result + imeBackGapDp
        result = 31 * result + isFullscreen.hashCode()
        result = 31 * result + coexistenceMode.hashCode()
        result = 31 * result + leftStrip.hashCode()
        result = 31 * result + rightStrip.hashCode()
        result = 31 * result + totalCapturedSwipes
        result = 31 * result + leftCapturedSwipes
        result = 31 * result + rightCapturedSwipes
        result = 31 * result + (lastSwipe?.hashCode() ?: 0)
        result = 31 * result + recentSwipes.hashCode()
        return result
    }

    override fun toString(): String =
        "EdgeTriggerDiagnosticsState(isServiceConnected=$isServiceConnected, sessionId=$sessionId, " +
            "orientation=$orientation, screenBounds=$screenBounds, density=$density, " +
            "foregroundAppPackage=$foregroundAppPackage, " +
            "lastExternalForegroundPackage=$lastExternalForegroundPackage, " +
            "activeExclusionMode=$activeExclusionMode, isImeVisible=$isImeVisible, " +
            "imeBounds=$imeBounds, imeBackGapDp=$imeBackGapDp, isFullscreen=$isFullscreen, " +
            "coexistenceMode=$coexistenceMode, leftStrip=$leftStrip, rightStrip=$rightStrip, " +
            "totalCapturedSwipes=$totalCapturedSwipes, leftCapturedSwipes=$leftCapturedSwipes, " +
            "rightCapturedSwipes=$rightCapturedSwipes, lastSwipe=$lastSwipe, recentSwipes=$recentSwipes)"

    companion object {
        operator fun invoke(
            isServiceConnected: Boolean = false,
            sessionId: Long = 0L,
            orientation: ScreenOrientation = ScreenOrientation.PORTRAIT,
            screenBounds: ScreenRect = ScreenRect.EMPTY,
            density: Float = 1f,
            foregroundAppPackage: String? = null,
            lastExternalForegroundPackage: String? = null,
            activeExclusionMode: EdgeExclusionMode = EdgeExclusionMode.NONE,
            isImeVisible: Boolean = false,
            imeBounds: ScreenRect? = null,
            imeBackGapDp: Int = EdgeTriggerConfig.DEFAULT_IME_BACK_GAP_DP,
            isFullscreen: Boolean = false,
            coexistenceMode: BackCoexistenceMode = BackCoexistenceMode.STANDARD_200DP_CAP,
            leftStrip: EdgeStripRuntimeState = EdgeStripRuntimeState(edge = EdgeSide.LEFT),
            rightStrip: EdgeStripRuntimeState = EdgeStripRuntimeState(edge = EdgeSide.RIGHT),
            totalCapturedSwipes: Int = 0,
            leftCapturedSwipes: Int = 0,
            rightCapturedSwipes: Int = 0,
            lastSwipe: EdgeSwipeRecord? = null,
            recentSwipes: List<EdgeSwipeRecord> = emptyList(),
        ): EdgeTriggerDiagnosticsState = EdgeTriggerDiagnosticsState(
            isServiceConnected = isServiceConnected,
            sessionId = sessionId,
            orientation = orientation,
            screenBounds = screenBounds,
            density = density,
            foregroundAppPackage = foregroundAppPackage,
            lastExternalForegroundPackage = lastExternalForegroundPackage,
            activeExclusionMode = activeExclusionMode,
            isImeVisible = isImeVisible,
            imeBounds = imeBounds,
            imeBackGapDp = imeBackGapDp,
            isFullscreen = isFullscreen,
            coexistenceMode = coexistenceMode,
            leftStrip = leftStrip,
            rightStrip = rightStrip,
            totalCapturedSwipes = totalCapturedSwipes,
            leftCapturedSwipes = leftCapturedSwipes,
            rightCapturedSwipes = rightCapturedSwipes,
            lastSwipe = lastSwipe,
            recentSwipes = java.util.List.copyOf(recentSwipes),
        )
    }
}
