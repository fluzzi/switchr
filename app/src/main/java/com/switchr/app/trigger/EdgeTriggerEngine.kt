package com.switchr.app.trigger

import com.switchr.app.model.EdgeSide
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

enum class WindowKind {
    APPLICATION,
    INPUT_METHOD,
    SYSTEM,
    ACCESSIBILITY_OVERLAY,
    OTHER,
}

data class ObservedWindow(
    val id: Int,
    val kind: WindowKind,
    val bounds: ScreenRect,
    val layer: Int = 0,
    val isActive: Boolean = false,
)

data class WindowEnvironmentSnapshot(
    val screenBounds: ScreenRect,
    val density: Float,
    val foregroundAppPackage: String?,
    val isImeVisible: Boolean,
    val imeBounds: ScreenRect?,
    val isFullscreen: Boolean,
)

/**
 * Pure JVM analyzer deriving IME bounds, immersive fullscreen state, and safe foreground app package
 * strictly from window metadata without inspecting node trees.
 */
object WindowSnapshotAnalyzer {
    const val TYPE_WINDOW_STATE_CHANGED_EVENT: Int = 0x00000020
    const val TYPE_WINDOWS_CHANGED_EVENT: Int = 0x00400000
    const val SYSTEM_UI_PACKAGE: String = "com.android.systemui"
    const val MIN_IME_VISIBLE_HEIGHT_DP: Int = 64
    const val MAX_STATUS_BAR_HEIGHT_DP: Int = 72

    val DEFAULT_NON_APP_PACKAGES: Set<String> = setOf(SYSTEM_UI_PACKAGE)

    fun analyze(
        screenBounds: ScreenRect,
        density: Float,
        foregroundAppPackage: String?,
        windows: List<ObservedWindow>,
        statusBarInsetVisible: Boolean? = null,
    ): WindowEnvironmentSnapshot {
        if (screenBounds.width < 2 || screenBounds.height < 1 || !density.isFinite() || density <= 0f) {
            return WindowEnvironmentSnapshot(
                screenBounds = screenBounds,
                density = density,
                foregroundAppPackage = foregroundAppPackage,
                isImeVisible = false,
                imeBounds = null,
                isFullscreen = false,
            )
        }

        val minImeHeightPx = EdgeTriggerGeometryCalculator.dpToPx(MIN_IME_VISIBLE_HEIGHT_DP, density)
        var imeMinLeft = Int.MAX_VALUE
        var imeMinTop = Int.MAX_VALUE
        var imeMaxRight = Int.MIN_VALUE
        var imeMaxBottom = Int.MIN_VALUE
        var hasValidIme = false

        for (window in windows) {
            if (window.kind != WindowKind.INPUT_METHOD) continue
            val clamped = window.bounds.intersect(screenBounds) ?: continue
            if (clamped.height >= minImeHeightPx) {
                hasValidIme = true
                if (clamped.left < imeMinLeft) imeMinLeft = clamped.left
                if (clamped.top < imeMinTop) imeMinTop = clamped.top
                if (clamped.right > imeMaxRight) imeMaxRight = clamped.right
                if (clamped.bottom > imeMaxBottom) imeMaxBottom = clamped.bottom
            }
        }

        val imeBounds = if (hasValidIme) {
            ScreenRect(imeMinLeft, imeMinTop, imeMaxRight, imeMaxBottom)
        } else {
            null
        }

        val hasFullScreenAppWindow = windows.any { window ->
            window.kind == WindowKind.APPLICATION && window.bounds.intersect(screenBounds) == screenBounds
        }

        val maxStatusBarHeightPx = EdgeTriggerGeometryCalculator.dpToPx(MAX_STATUS_BAR_HEIGHT_DP, density)
        val effectiveStatusBarVisible = statusBarInsetVisible ?: if (windows.isEmpty()) {
            true
        } else {
            windows.any { window ->
                if (window.kind != WindowKind.SYSTEM) {
                    false
                } else {
                    val clamped = window.bounds.intersect(screenBounds)
                    clamped != null &&
                        clamped.top == screenBounds.top &&
                        clamped.width >= screenBounds.width / 2 &&
                        clamped.height in 1..maxStatusBarHeightPx
                }
            }
        }

        val isFullscreen = hasFullScreenAppWindow && !effectiveStatusBarVisible

        return WindowEnvironmentSnapshot(
            screenBounds = screenBounds,
            density = density,
            foregroundAppPackage = foregroundAppPackage,
            isImeVisible = hasValidIme,
            imeBounds = imeBounds,
            isFullscreen = isFullscreen,
        )
    }

    /**
     * Resolves foreground app package with matching-window precedence:
     * if [eventWindowId] matches an observed window, its [WindowKind] is authoritative
     * (preserving liveness when an IME package opens a real APPLICATION activity);
     * [knownNonAppPackages] applies only when no matching window is present.
     */
    fun resolveForegroundAppPackage(
        currentForegroundPackage: String?,
        eventType: Int,
        eventWindowId: Int,
        eventPackageName: String?,
        windows: List<ObservedWindow>,
        knownNonAppPackages: Set<String> = DEFAULT_NON_APP_PACKAGES,
    ): String? {
        if (eventType != TYPE_WINDOW_STATE_CHANGED_EVENT) return currentForegroundPackage

        val pkg = eventPackageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == SYSTEM_UI_PACKAGE) return currentForegroundPackage

        val matchingWindow = if (eventWindowId >= 0) {
            windows.firstOrNull { it.id == eventWindowId }
        } else {
            null
        }

        if (matchingWindow != null) {
            return if (matchingWindow.kind == WindowKind.APPLICATION) {
                pkg
            } else {
                currentForegroundPackage
            }
        }

        return if (pkg in knownNonAppPackages) {
            currentForegroundPackage
        } else {
            pkg
        }
    }
}

data class EdgeStripEvaluation(
    val edge: EdgeSide,
    val role: EdgeRole,
    val pinnedSetSlot: PinnedSetSlot,
    val isVisible: Boolean,
    val bounds: ScreenRect,
    val suppressionReason: StripSuppressionReason,
)

data class EdgeTriggerEvaluation(
    val orientation: ScreenOrientation,
    val exclusionMode: EdgeExclusionMode,
    val leftStrip: EdgeStripEvaluation,
    val rightStrip: EdgeStripEvaluation,
    val passthroughRects: List<ScreenRect>,
    val shouldApplyPassthroughRegion: Boolean,
)

/**
 * Pure JVM geometry engine computing active edge strips (2/3 upper zone),
 * IME trimming, 5A/5B/1C suppressions, and exact Plan B passthrough partitions.
 */
object EdgeTriggerGeometryCalculator {
    const val MIN_ACTIVE_STRIP_HEIGHT_DP: Int = 48

    fun dpToPx(dp: Int, density: Float): Int {
        if (dp <= 0 || !density.isFinite() || density <= 0f) return 0
        return (dp * density).roundToInt().coerceAtLeast(1)
    }

    fun evaluate(
        config: EdgeTriggerConfig,
        env: WindowEnvironmentSnapshot,
    ): EdgeTriggerEvaluation {
        val screenBounds = env.screenBounds
        val orientation = ScreenOrientation.fromBounds(screenBounds)
        val exclusionMode = config.exclusionForPackage(env.foregroundAppPackage)
        val leftBehavior = config.behaviorFor(EdgeSide.LEFT)
        val rightBehavior = config.behaviorFor(EdgeSide.RIGHT)

        if (screenBounds.width < 2 || screenBounds.height < 1 || !env.density.isFinite() || env.density <= 0f) {
            return EdgeTriggerEvaluation(
                orientation = orientation,
                exclusionMode = exclusionMode,
                leftStrip = hiddenStrip(EdgeSide.LEFT, leftBehavior, StripSuppressionReason.INVALID_SCREEN_BOUNDS),
                rightStrip = hiddenStrip(EdgeSide.RIGHT, rightBehavior, StripSuppressionReason.INVALID_SCREEN_BOUNDS),
                passthroughRects = emptyList(),
                shouldApplyPassthroughRegion = false,
            )
        }

        val profile = config.profileFor(orientation)
        val leftStrip = evaluateEdge(
            edge = EdgeSide.LEFT,
            behavior = leftBehavior,
            profile = profile,
            orientation = orientation,
            exclusionMode = exclusionMode,
            config = config,
            env = env,
        )
        val rightStrip = evaluateEdge(
            edge = EdgeSide.RIGHT,
            behavior = rightBehavior,
            profile = profile,
            orientation = orientation,
            exclusionMode = exclusionMode,
            config = config,
            env = env,
        )

        val shouldApplyPassthrough = config.coexistenceMode == BackCoexistenceMode.PLAN_B_PASSTHROUGH_CALIBRATED
        val passthroughRects = if (shouldApplyPassthrough) {
            computePassthroughRects(
                screenBounds = screenBounds,
                leftStripBounds = leftStrip.bounds.takeIf { leftStrip.isVisible },
                rightStripBounds = rightStrip.bounds.takeIf { rightStrip.isVisible },
            )
        } else {
            emptyList()
        }

        return EdgeTriggerEvaluation(
            orientation = orientation,
            exclusionMode = exclusionMode,
            leftStrip = leftStrip,
            rightStrip = rightStrip,
            passthroughRects = passthroughRects,
            shouldApplyPassthroughRegion = shouldApplyPassthrough,
        )
    }

    private fun evaluateEdge(
        edge: EdgeSide,
        behavior: EdgeBehaviorConfig,
        profile: OrientationTriggerProfile,
        orientation: ScreenOrientation,
        exclusionMode: EdgeExclusionMode,
        config: EdgeTriggerConfig,
        env: WindowEnvironmentSnapshot,
    ): EdgeStripEvaluation {
        if (!behavior.isEnabled) {
            return hiddenStrip(edge, behavior, StripSuppressionReason.ROLE_DISABLED)
        }
        if (orientation == ScreenOrientation.LANDSCAPE && config.autoPauseInLandscape) {
            return hiddenStrip(edge, behavior, StripSuppressionReason.LANDSCAPE_AUTO_PAUSED)
        }
        if (!profile.enabled) {
            return hiddenStrip(edge, behavior, StripSuppressionReason.PROFILE_DISABLED)
        }
        if (config.autoHideInFullscreen && env.isFullscreen) {
            return hiddenStrip(edge, behavior, StripSuppressionReason.FULLSCREEN)
        }
        if (exclusionMode.isExcluded(edge)) {
            return hiddenStrip(edge, behavior, StripSuppressionReason.EXCLUDED_APP)
        }
        if (config.imeBehavior == ImeBehavior.HIDE && env.isImeVisible) {
            return hiddenStrip(edge, behavior, StripSuppressionReason.IME_HIDDEN)
        }

        val screenBounds = env.screenBounds
        val l = screenBounds.left
        val t = screenBounds.top
        val r = screenBounds.right
        val b = screenBounds.bottom
        val w = screenBounds.width
        val h = screenBounds.height

        val maxHalfWidthPx = w / 2
        val widthPx = dpToPx(profile.thicknessDp, env.density).coerceIn(1, maxHalfWidthPx)
        val topPx = (t + (h * profile.topOffsetFraction).toInt()).coerceIn(t, b)
        val rawBottomPx = (t + ((profile.topOffsetFraction + profile.heightFraction) * h).toInt()).coerceIn(topPx, b)

        val extraBufferPx = if (config.coexistenceMode == BackCoexistenceMode.PLAN_B_PASSTHROUGH_CALIBRATED &&
            config.planBBottomExtraBufferDp > 0
        ) {
            dpToPx(config.planBBottomExtraBufferDp, env.density)
        } else {
            0
        }
        val effectiveBottomPx = (rawBottomPx - extraBufferPx).coerceAtLeast(topPx)

        val finalBottomPx = if (config.imeBehavior == ImeBehavior.TRIM_ABOVE_IME &&
            env.isImeVisible &&
            env.imeBounds != null
        ) {
            val trimmed = minOf(effectiveBottomPx, env.imeBounds.top).coerceIn(topPx, b)
            val minActiveHeightPx = dpToPx(MIN_ACTIVE_STRIP_HEIGHT_DP, env.density)
            if (trimmed - topPx < minActiveHeightPx) {
                return hiddenStrip(edge, behavior, StripSuppressionReason.IME_TRIMMED_BELOW_MIN_HEIGHT)
            }
            trimmed
        } else {
            if (effectiveBottomPx - topPx <= 0) {
                return hiddenStrip(edge, behavior, StripSuppressionReason.INVALID_SCREEN_BOUNDS)
            }
            effectiveBottomPx
        }

        val stripBounds = if (edge == EdgeSide.LEFT) {
            ScreenRect(l, topPx, l + widthPx, finalBottomPx)
        } else {
            ScreenRect(r - widthPx, topPx, r, finalBottomPx)
        }

        return EdgeStripEvaluation(
            edge = edge,
            role = behavior.role,
            pinnedSetSlot = behavior.resolvedPinnedSlot(edge),
            isVisible = true,
            bounds = stripBounds,
            suppressionReason = StripSuppressionReason.NONE,
        )
    }

    private fun hiddenStrip(
        edge: EdgeSide,
        behavior: EdgeBehaviorConfig,
        reason: StripSuppressionReason,
    ): EdgeStripEvaluation = EdgeStripEvaluation(
        edge = edge,
        role = behavior.role,
        pinnedSetSlot = behavior.resolvedPinnedSlot(edge),
        isVisible = false,
        bounds = ScreenRect.EMPTY,
        suppressionReason = reason,
    )

    /**
     * Exact 3-column disjoint partition of [screenBounds] minus visible strips.
     * Guarantees area conservation: area(left) + area(right) + sum(passthroughRects) == screenBounds.area.
     */
    fun computePassthroughRects(
        screenBounds: ScreenRect,
        leftStripBounds: ScreenRect?,
        rightStripBounds: ScreenRect?,
    ): List<ScreenRect> {
        if (screenBounds.width < 2 || screenBounds.height < 1) return emptyList()

        val l = screenBounds.left
        val t = screenBounds.top
        val r = screenBounds.right
        val b = screenBounds.bottom

        val visibleLeft = leftStripBounds?.takeUnless { it.isEmpty }?.intersect(screenBounds)
        val visibleRight = rightStripBounds?.takeUnless { it.isEmpty }?.intersect(screenBounds)

        val rects = ArrayList<ScreenRect>(5)

        val leftColumnEnd = visibleLeft?.right ?: l
        if (visibleLeft != null) {
            if (visibleLeft.left > l) {
                rects += ScreenRect(l, t, visibleLeft.left, b)
            }
            if (leftColumnEnd > visibleLeft.left) {
                if (visibleLeft.top > t) {
                    rects += ScreenRect(visibleLeft.left, t, leftColumnEnd, visibleLeft.top)
                }
                if (visibleLeft.bottom < b) {
                    rects += ScreenRect(visibleLeft.left, visibleLeft.bottom, leftColumnEnd, b)
                }
            }
        }

        val centerStart = leftColumnEnd
        val centerEnd = maxOf(centerStart, visibleRight?.left ?: r)
        if (centerEnd > centerStart) {
            rects += ScreenRect(centerStart, t, centerEnd, b)
        }

        if (visibleRight != null) {
            val rightStart = maxOf(centerEnd, visibleRight.left)
            val rightColEnd = visibleRight.right
            if (rightColEnd > rightStart) {
                if (visibleRight.top > t) {
                    rects += ScreenRect(rightStart, t, rightColEnd, visibleRight.top)
                }
                if (visibleRight.bottom < b) {
                    rects += ScreenRect(rightStart, visibleRight.bottom, rightColEnd, b)
                }
            }
            if (r > rightColEnd) {
                rects += ScreenRect(rightColEnd, t, r, b)
            }
        }

        return rects
    }
}

enum class TouchAction {
    DOWN,
    MOVE,
    UP,
    CANCEL,
}

data class EdgeSwipeCapture(
    val edge: EdgeSide,
    val touchYRatioInScreen: Float,
    val touchYRatioInStrip: Float,
    val verticalZone: VerticalHitZone,
    val inwardDeltaXPx: Float,
    val durationMs: Long,
)

/**
 * Zero-allocation-per-MOVE inward swipe detector for 120 Hz edge trigger views.
 */
class EdgeSwipeGestureDetector(
    val edge: EdgeSide,
) {
    private var isTracking: Boolean = false
    private var capturedInGesture: Boolean = false
    private var cancelledByDrift: Boolean = false
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var downTimeMs: Long = 0L

    fun onTouchEvent(
        action: TouchAction,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
        stripBounds: ScreenRect,
        screenHeightPx: Int,
        triggerThresholdPx: Float,
        maxDriftRatio: Float = DEFAULT_MAX_DRIFT_RATIO,
    ): EdgeSwipeCapture? {
        if (!rawX.isFinite() ||
            !rawY.isFinite() ||
            !triggerThresholdPx.isFinite() ||
            triggerThresholdPx <= 0f ||
            !maxDriftRatio.isFinite() ||
            maxDriftRatio <= 0f
        ) {
            reset()
            return null
        }

        return when (action) {
            TouchAction.DOWN -> {
                downRawX = rawX
                downRawY = rawY
                downTimeMs = eventTimeMs
                isTracking = true
                capturedInGesture = false
                cancelledByDrift = false
                null
            }

            TouchAction.MOVE -> {
                if (!isTracking ||
                    capturedInGesture ||
                    cancelledByDrift ||
                    stripBounds.isEmpty ||
                    screenHeightPx <= 0
                ) {
                    return null
                }

                val inwardDx = if (edge == EdgeSide.LEFT) rawX - downRawX else downRawX - rawX
                val absDy = abs(rawY - downRawY)
                if (!inwardDx.isFinite() || !absDy.isFinite()) {
                    reset()
                    return null
                }

                if (inwardDx < -triggerThresholdPx * 0.5f ||
                    (absDy > triggerThresholdPx * 1.5f && absDy > abs(inwardDx) * maxDriftRatio)
                ) {
                    cancelledByDrift = true
                    return null
                }

                if (inwardDx >= triggerThresholdPx && inwardDx * maxDriftRatio >= absDy) {
                    capturedInGesture = true
                    val screenRatio = (downRawY / screenHeightPx.toFloat()).coerceIn(0f, 1f)
                    val stripRatio = ((downRawY - stripBounds.top) / stripBounds.height.toFloat()).coerceIn(0f, 1f)
                    val zone = when {
                        screenRatio < ONE_THIRD -> VerticalHitZone.TOP
                        screenRatio < TWO_THIRDS -> VerticalHitZone.UPPER_CENTER
                        else -> VerticalHitZone.CENTER
                    }
                    EdgeSwipeCapture(
                        edge = edge,
                        touchYRatioInScreen = screenRatio,
                        touchYRatioInStrip = stripRatio,
                        verticalZone = zone,
                        inwardDeltaXPx = inwardDx,
                        durationMs = (eventTimeMs - downTimeMs).coerceAtLeast(0L),
                    )
                } else {
                    null
                }
            }

            TouchAction.UP,
            TouchAction.CANCEL,
            -> {
                reset()
                null
            }
        }
    }

    fun reset() {
        isTracking = false
        capturedInGesture = false
        cancelledByDrift = false
        downRawX = 0f
        downRawY = 0f
        downTimeMs = 0L
    }

    companion object {
        const val DEFAULT_MAX_DRIFT_RATIO: Float = 1.35f
        private const val ONE_THIRD: Float = 1f / 3f
        private const val TWO_THIRDS: Float = 2f / 3f
    }
}

data class StripWindowLayout(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

/**
 * Pure JVM transactional synchronizer for a single edge strip's view and window layout params.
 * Never mutates [committedParams] in-place and rolls back to GONE + cleared gesture exclusion if
 * layout update fails, guaranteeing retry via [needsLayoutSync] even on identical bounds.
 */
internal class StripOverlaySynchronizer<V : Any, LP : Any>(
    private val createView: () -> V,
    private val createLayoutParams: (StripWindowLayout) -> LP,
    private val extractLayout: (LP) -> StripWindowLayout,
    private val isViewVisible: (V) -> Boolean,
    private val setViewVisible: (V, Boolean) -> Unit,
    private val clearExclusionAndResetGesture: (V) -> Unit,
    private val addView: (V, LP) -> Unit,
    private val updateViewLayout: (V, LP) -> Unit,
    private val removeViewImmediate: (V) -> Unit,
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
) {
    var view: V? = null
        private set

    var committedParams: LP? = null
        private set

    var isAttached: Boolean = false
        private set

    var needsLayoutSync: Boolean = false
        private set

    fun sync(
        isVisible: Boolean,
        desiredLayout: StripWindowLayout?,
        edgeLabel: String = "EDGE",
        applyStripState: (V) -> Unit,
    ): Boolean {
        if (!isVisible || desiredLayout == null) {
            val attachedView = view
            if (isAttached && attachedView != null) {
                clearExclusionAndResetGesture(attachedView)
                if (isViewVisible(attachedView)) {
                    setViewVisible(attachedView, false)
                }
            }
            return false
        }

        if (!isAttached) {
            val targetView = view ?: createView()
            val candidateLp = createLayoutParams(desiredLayout)
            setViewVisible(targetView, true)
            applyStripState(targetView)
            return try {
                addView(targetView, candidateLp)
                view = targetView
                committedParams = candidateLp
                isAttached = true
                needsLayoutSync = false
                false
            } catch (e: Exception) {
                onErrorLogger("Failed to attach $edgeLabel edge trigger view", e)
                clearExclusionAndResetGesture(targetView)
                setViewVisible(targetView, false)
                view = null
                committedParams = null
                isAttached = false
                needsLayoutSync = false
                true
            }
        }

        val currentView = view ?: return true
        val wasGone = !isViewVisible(currentView)
        val currentCommitted = committedParams
        val layoutChanged = currentCommitted == null || extractLayout(currentCommitted) != desiredLayout

        if (layoutChanged || wasGone || needsLayoutSync) {
            val candidateLp = createLayoutParams(desiredLayout)
            return try {
                updateViewLayout(currentView, candidateLp)
                committedParams = candidateLp
                needsLayoutSync = false
                if (!isViewVisible(currentView)) {
                    setViewVisible(currentView, true)
                }
                applyStripState(currentView)
                false
            } catch (e: Exception) {
                onErrorLogger("Failed to update $edgeLabel edge trigger layout", e)
                needsLayoutSync = true
                clearExclusionAndResetGesture(currentView)
                if (isViewVisible(currentView)) {
                    setViewVisible(currentView, false)
                }
                true
            }
        }

        applyStripState(currentView)
        return false
    }

    fun detach(edgeLabel: String = "EDGE") {
        val attachedView = view
        val wasAttached = isAttached
        view = null
        committedParams = null
        isAttached = false
        needsLayoutSync = false
        if (wasAttached && attachedView != null) {
            try {
                clearExclusionAndResetGesture(attachedView)
                removeViewImmediate(attachedView)
            } catch (e: Exception) {
                onErrorLogger("Failed to detach $edgeLabel edge trigger view", e)
            }
        }
    }
}

/**
 * Compensating transaction for API 33+ gesture-detection and touch-exploration passthrough regions.
 */
object PassthroughRegionTransaction {
    fun apply(
        applyGestureDetection: () -> Unit,
        applyTouchExploration: () -> Unit,
        rollbackGestureDetection: () -> Unit,
    ) {
        applyGestureDetection()
        try {
            applyTouchExploration()
        } catch (primary: Throwable) {
            try {
                rollbackGestureDetection()
            } catch (rollbackError: Throwable) {
                primary.addSuppressed(rollbackError)
            }
            throw primary
        }
    }

    fun clear(
        clearGestureDetection: () -> Unit,
        clearTouchExploration: () -> Unit,
    ) {
        var firstError: Throwable? = null
        try {
            clearGestureDetection()
        } catch (e: Throwable) {
            firstError = e
        }
        try {
            clearTouchExploration()
        } catch (e: Throwable) {
            if (firstError == null) {
                firstError = e
            } else {
                firstError.addSuppressed(e)
            }
        }
        if (firstError != null) {
            throw firstError
        }
    }
}

data class OverlayApplyOutcome(
    val leftAttachmentFailed: Boolean = false,
    val rightAttachmentFailed: Boolean = false,
    val passthroughApiSupported: Boolean = false,
    val passthroughApplied: Boolean = false,
)

/**
 * Pure JVM seam separating WindowManager / API 33 passthrough side-effects from geometry and telemetry logic.
 */
interface OverlayStripPlatformBridge {
    fun applyOverlayState(
        config: EdgeTriggerConfig,
        env: WindowEnvironmentSnapshot,
        evaluation: EdgeTriggerEvaluation,
    ): OverlayApplyOutcome

    fun clearPassthroughRegions()

    fun detachViews()
}

/**
 * Coordinates live configuration, diagnostics, swipe telemetry, and monotonic session isolation
 * without retaining any Android Context, Service, or View references.
 */
internal class EdgeTriggerRuntimeHub(
    private val ownPackageName: String = DEFAULT_PACKAGE_NAME,
) {
    val configFlow: MutableStateFlow<EdgeTriggerConfig> = MutableStateFlow(EdgeTriggerConfig())
    val diagnosticsFlow: MutableStateFlow<EdgeTriggerDiagnosticsState> =
        MutableStateFlow(EdgeTriggerDiagnosticsState())
    private val swipeSequence = AtomicLong(0L)

    fun isCurrentActiveSession(sessionId: Long): Boolean {
        if (sessionId <= 0L) return false
        val current = diagnosticsFlow.value
        return current.isServiceConnected && current.sessionId == sessionId
    }

    fun onSessionConnected(
        sessionId: Long,
        passthroughApiSupported: Boolean,
    ) {
        require(sessionId > 0L) { "sessionId ($sessionId) must be > 0" }
        diagnosticsFlow.update {
            EdgeTriggerDiagnosticsState(
                isServiceConnected = true,
                sessionId = sessionId,
                isPassthroughApiSupported = passthroughApiSupported,
                coexistenceMode = configFlow.value.coexistenceMode,
            )
        }
    }

    fun updateConfig(transform: (EdgeTriggerConfig) -> EdgeTriggerConfig) {
        configFlow.update { current -> transform(current) }
    }

    fun resetConfig() {
        configFlow.value = EdgeTriggerConfig()
    }

    fun resetSwipeTelemetry() {
        diagnosticsFlow.update { current ->
            current.copy(
                totalCapturedSwipes = 0,
                leftCapturedSwipes = 0,
                rightCapturedSwipes = 0,
                lastSwipe = null,
                recentSwipes = emptyList(),
            )
        }
    }

    fun publishEvaluation(
        sessionId: Long,
        env: WindowEnvironmentSnapshot,
        config: EdgeTriggerConfig,
        evaluation: EdgeTriggerEvaluation,
        outcome: OverlayApplyOutcome,
        ownPackageName: String = this.ownPackageName,
    ) {
        diagnosticsFlow.update { current ->
            if (!current.isServiceConnected || current.sessionId != sessionId) {
                return@update current
            }
            val nextLastExternal = if (!env.foregroundAppPackage.isNullOrBlank() &&
                env.foregroundAppPackage != ownPackageName
            ) {
                env.foregroundAppPackage
            } else {
                current.lastExternalForegroundPackage
            }
            val validDensity = if (env.density.isFinite() && env.density > 0f) {
                env.density
            } else {
                current.density
            }
            current.copy(
                orientation = evaluation.orientation,
                screenBounds = env.screenBounds,
                density = validDensity,
                foregroundAppPackage = env.foregroundAppPackage,
                lastExternalForegroundPackage = nextLastExternal,
                activeExclusionMode = evaluation.exclusionMode,
                isImeVisible = env.isImeVisible,
                imeBounds = env.imeBounds,
                isFullscreen = env.isFullscreen,
                coexistenceMode = config.coexistenceMode,
                isPassthroughApiSupported = outcome.passthroughApiSupported,
                isPassthroughRegionActive = outcome.passthroughApplied,
                passthroughRects = if (outcome.passthroughApplied) evaluation.passthroughRects else emptyList(),
                leftStrip = evaluation.leftStrip.toRuntimeState(outcome.leftAttachmentFailed),
                rightStrip = evaluation.rightStrip.toRuntimeState(outcome.rightAttachmentFailed),
            )
        }
    }

    fun recordSwipe(
        sessionId: Long,
        capture: EdgeSwipeCapture,
        role: EdgeRole,
    ) {
        val snapshot = diagnosticsFlow.value
        if (!snapshot.isServiceConnected || snapshot.sessionId != sessionId) return

        val record = EdgeSwipeRecord(
            sequenceId = swipeSequence.incrementAndGet(),
            edge = capture.edge,
            role = role,
            touchYRatioInScreen = capture.touchYRatioInScreen,
            touchYRatioInStrip = capture.touchYRatioInStrip,
            verticalZone = capture.verticalZone,
            inwardDeltaXPx = capture.inwardDeltaXPx,
            durationMs = capture.durationMs,
        )

        diagnosticsFlow.update { current ->
            if (!current.isServiceConnected || current.sessionId != sessionId) {
                return@update current
            }
            val updatedRecent = buildList(minOf(MAX_RECENT_SWIPES, current.recentSwipes.size + 1)) {
                add(record)
                val limit = MAX_RECENT_SWIPES - 1
                for (i in 0 until minOf(limit, current.recentSwipes.size)) {
                    add(current.recentSwipes[i])
                }
            }
            current.copy(
                totalCapturedSwipes = current.totalCapturedSwipes + 1,
                leftCapturedSwipes = current.leftCapturedSwipes + if (capture.edge == EdgeSide.LEFT) 1 else 0,
                rightCapturedSwipes = current.rightCapturedSwipes + if (capture.edge == EdgeSide.RIGHT) 1 else 0,
                lastSwipe = record,
                recentSwipes = updatedRecent,
            )
        }
    }

    fun onSessionDisconnected(closingSessionId: Long) {
        if (closingSessionId <= 0L) return
        diagnosticsFlow.update { current ->
            if (current.sessionId == closingSessionId) {
                EdgeTriggerDiagnosticsState()
            } else {
                current
            }
        }
    }

    private fun EdgeStripEvaluation.toRuntimeState(attachmentFailed: Boolean): EdgeStripRuntimeState =
        if (attachmentFailed) {
            EdgeStripRuntimeState(
                edge = edge,
                role = role,
                pinnedSetSlot = pinnedSetSlot,
                isVisible = false,
                bounds = ScreenRect.EMPTY,
                suppressionReason = StripSuppressionReason.ATTACHMENT_FAILED,
            )
        } else {
            EdgeStripRuntimeState(
                edge = edge,
                role = role,
                pinnedSetSlot = pinnedSetSlot,
                isVisible = isVisible,
                bounds = bounds,
                suppressionReason = suppressionReason,
            )
        }

    companion object {
        const val DEFAULT_PACKAGE_NAME: String = "com.switchr.app"
        const val MAX_RECENT_SWIPES: Int = 10
    }
}

/**
 * Pure JVM coordinator tying geometry calculation, platform bridge application, and fault isolation together.
 */
internal class EdgeTriggerOverlayCoordinator(
    private val sessionId: Long,
    private val ownPackageName: String = EdgeTriggerRuntimeHub.DEFAULT_PACKAGE_NAME,
    private val runtimeHub: EdgeTriggerRuntimeHub,
    private val bridge: OverlayStripPlatformBridge,
    private val calculator: EdgeTriggerGeometryCalculator = EdgeTriggerGeometryCalculator,
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
) {
    @Volatile
    private var isTornDown: Boolean = false

    fun evaluateAndApply(
        env: WindowEnvironmentSnapshot,
        config: EdgeTriggerConfig,
    ) {
        if (isTornDown || !runtimeHub.isCurrentActiveSession(sessionId)) return

        val evaluation = calculator.evaluate(config, env)
        val outcome = try {
            bridge.applyOverlayState(config, env, evaluation)
        } catch (e: Exception) {
            onErrorLogger("Failed to apply edge trigger overlay state", e)
            OverlayApplyOutcome(
                leftAttachmentFailed = evaluation.leftStrip.isVisible,
                rightAttachmentFailed = evaluation.rightStrip.isVisible,
                passthroughApiSupported = false,
                passthroughApplied = false,
            )
        }

        runtimeHub.publishEvaluation(
            sessionId = sessionId,
            env = env,
            config = config,
            evaluation = evaluation,
            outcome = outcome,
            ownPackageName = ownPackageName,
        )
    }

    fun onSwipeCaptured(
        capture: EdgeSwipeCapture,
        role: EdgeRole,
    ) {
        if (isTornDown || !runtimeHub.isCurrentActiveSession(sessionId)) return
        runtimeHub.recordSwipe(
            sessionId = sessionId,
            capture = capture,
            role = role,
        )
    }

    fun teardown(clearPassthrough: Boolean) {
        isTornDown = true
        if (clearPassthrough) {
            try {
                bridge.clearPassthroughRegions()
            } catch (e: Exception) {
                onErrorLogger("Failed to clear passthrough regions during teardown", e)
            }
        }
        try {
            bridge.detachViews()
        } catch (e: Exception) {
            onErrorLogger("Failed to detach edge trigger overlay views during teardown", e)
        }
    }
}
