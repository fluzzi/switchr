package com.switchr.app.render

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemIdentityKey
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherMode
import com.switchr.app.model.SwitcherRenderState
import com.switchr.app.model.WebApkIdentityResolver
import com.switchr.app.mru.AppSwitcherActionCoordinator
import com.switchr.app.mru.LaunchableAppInfo
import com.switchr.app.mru.MruListCombiner
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.SplitScreenDegradationReason
import com.switchr.app.mru.SplitScreenLaunchOutcome
import com.switchr.app.mru.SystemActionResult
import com.switchr.app.mru.SystemGlobalAction
import com.switchr.app.privileged.CloseAppResult
import com.switchr.app.privileged.LaunchAppResult
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.ShizukuDiagnosticsSnapshot
import com.switchr.app.trigger.EdgeRole
import com.switchr.app.trigger.EdgeSwipeCapture
import com.switchr.app.trigger.EdgeTriggerRuntimeHub
import com.switchr.app.trigger.ScreenRect
import com.switchr.app.trigger.SwipeTargetZone
import com.switchr.app.trigger.VerticalHitZone
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Zero-allocation analytic damped harmonic oscillator for 120 Hz spring physics.
 */
class SpringValue1D(
    initialValue: Float = 0f,
    stiffness: Float = STIFFNESS_MORPH,
    dampingRatio: Float = DAMPING_CRITICAL,
    private val valueThreshold: Float = DEFAULT_VALUE_THRESHOLD,
    private val velocityThreshold: Float = DEFAULT_VELOCITY_THRESHOLD,
) {
    init {
        require(stiffness.isFinite() && stiffness > 0f) { "stiffness ($stiffness) must be > 0" }
        require(dampingRatio.isFinite() && dampingRatio > 0f) { "dampingRatio ($dampingRatio) must be > 0" }
        require(valueThreshold.isFinite() && valueThreshold > 0f) { "valueThreshold must be > 0" }
        require(velocityThreshold.isFinite() && velocityThreshold > 0f) { "velocityThreshold must be > 0" }
    }

    var stiffness: Float = stiffness
        set(v) {
            require(v.isFinite() && v > 0f) { "stiffness ($v) must be > 0" }
            field = v
        }

    var dampingRatio: Float = dampingRatio
        set(v) {
            require(v.isFinite() && v > 0f) { "dampingRatio ($v) must be > 0" }
            field = v
        }

    var value: Float = if (initialValue.isFinite()) initialValue else 0f
        private set

    var velocity: Float = 0f
        private set

    var targetValue: Float = value
        private set

    var isActive: Boolean = false
        private set

    fun snapTo(newValue: Float) {
        val safe = if (newValue.isFinite()) newValue else 0f
        value = safe
        targetValue = safe
        velocity = 0f
        isActive = false
    }

    fun animateTo(
        target: Float,
        initialVelocity: Float? = null,
    ) {
        val safeTarget = if (target.isFinite()) target else targetValue
        targetValue = safeTarget
        if (initialVelocity != null && initialVelocity.isFinite()) {
            velocity = initialVelocity
        }
        val settled = abs(value - safeTarget) <= valueThreshold && abs(velocity) <= velocityThreshold
        if (settled) {
            value = safeTarget
            velocity = 0f
            isActive = false
        } else {
            isActive = true
        }
    }

    fun advanceByNanos(dtNanos: Long): Boolean {
        if (!isActive) return false
        if (dtNanos <= 0L) return true

        val dt = dtNanos.coerceAtMost(MAX_STEP_NANOS).toDouble() / 1_000_000_000.0
        val wn = sqrt(stiffness.toDouble())
        val zeta = dampingRatio.toDouble()
        val x0 = (value - targetValue).toDouble()
        val v0 = velocity.toDouble()

        val nextX: Double
        val nextV: Double
        val zetaDiff = zeta - 1.0
        when {
            abs(zetaDiff) <= CRITICAL_EPSILON -> {
                val e = exp(-wn * dt)
                val b = v0 + wn * x0
                nextX = e * (x0 + b * dt)
                nextV = e * (v0 - b * wn * dt)
            }

            zeta < 1.0 -> {
                val wd = wn * sqrt(1.0 - zeta * zeta)
                val e = exp(-zeta * wn * dt)
                val a = x0
                val b = (v0 + zeta * wn * x0) / wd
                val cosTerm = cos(wd * dt)
                val sinTerm = sin(wd * dt)
                nextX = e * (a * cosTerm + b * sinTerm)
                nextV = e * ((b * wd - zeta * wn * a) * cosTerm - (a * wd + zeta * wn * b) * sinTerm)
            }

            else -> {
                val s = wn * sqrt(zeta * zeta - 1.0)
                val r1 = -wn * zeta + s
                val r2 = -wn * zeta - s
                val c2 = (v0 - r1 * x0) / (r2 - r1)
                val c1 = x0 - c2
                val e1 = exp(r1 * dt)
                val e2 = exp(r2 * dt)
                nextX = c1 * e1 + c2 * e2
                nextV = c1 * r1 * e1 + c2 * r2 * e2
            }
        }

        if (!nextX.isFinite() || !nextV.isFinite()) {
            snapTo(targetValue)
            return false
        }

        val candidateVal = (targetValue.toDouble() + nextX).toFloat()
        val candidateVel = nextV.toFloat()
        if (!candidateVal.isFinite() || !candidateVel.isFinite()) {
            snapTo(targetValue)
            return false
        }

        value = candidateVal
        velocity = candidateVel

        if (abs(value - targetValue) <= valueThreshold && abs(velocity) <= velocityThreshold) {
            value = targetValue
            velocity = 0f
            isActive = false
            return false
        }
        return true
    }

    companion object {
        const val STIFFNESS_MORPH: Float = 1400f
        const val STIFFNESS_CARD_ENTRANCE: Float = 1600f
        const val STIFFNESS_MAGNIFY: Float = 2200f
        const val STIFFNESS_SNAPPY: Float = 2000f
        const val STIFFNESS_BACK_ARROW: Float = 1700f
        const val DAMPING_CRITICAL: Float = 1.0f
        const val DAMPING_LOW_BOUNCE: Float = 0.82f
        private const val DEFAULT_VALUE_THRESHOLD: Float = 0.001f
        private const val DEFAULT_VELOCITY_THRESHOLD: Float = 0.01f
        private const val MAX_STEP_NANOS: Long = 64_000_000L
        private const val CRITICAL_EPSILON: Double = 1e-6
    }
}

/**
 * Pure JVM inertial deceleration scroller mirroring android.widget.OverScroller for deterministic tests.
 */
class DeterministicInertialScroller(
    private val clock: SwitcherClock,
    private val frictionPerSecond: Float = DEFAULT_FRICTION_PER_SEC,
) : ScrollerPhysicsPort {
    private var finished: Boolean = true
    private var startY: Int = 0
    private var minY: Int = 0
    private var maxY: Int = 0
    private var initialVelocityY: Float = 0f
    private var startTimeMs: Long = 0L
    private var curY: Int = 0
    private var curVel: Float = 0f

    override val isFinished: Boolean
        get() = finished

    override val currentY: Int
        get() = curY

    override fun forceFinished(finished: Boolean) {
        this.finished = finished
        if (finished) {
            curVel = 0f
        }
    }

    override fun startFling(startY: Int, velocityY: Int, minY: Int, maxY: Int) {
        this.minY = minY
        this.maxY = maxOf(minY, maxY)
        this.startY = startY.coerceIn(this.minY, this.maxY)
        this.curY = this.startY
        this.initialVelocityY = velocityY.toFloat()
        this.curVel = this.initialVelocityY
        this.startTimeMs = clock.nowUptimeMs()
        this.finished = velocityY == 0 || this.maxY <= this.minY
    }

    override fun computeScrollOffset(): Boolean {
        if (finished) return false
        val elapsedSec = ((clock.nowUptimeMs() - startTimeMs).coerceAtLeast(0L)).toDouble() / 1000.0
        val k = frictionPerSecond.toDouble()
        val decay = exp(-k * elapsedSec)
        val displacement = (initialVelocityY.toDouble() / k) * (1.0 - decay)
        val rawY = (startY.toDouble() + displacement).roundToInt()
        val clampedY = rawY.coerceIn(minY, maxY)
        curY = clampedY
        curVel = (initialVelocityY.toDouble() * decay).toFloat()

        if ((rawY <= minY && initialVelocityY < 0f) ||
            (rawY >= maxY && initialVelocityY > 0f) ||
            abs(curVel) < STOP_VELOCITY_PX_PER_SEC
        ) {
            finished = true
            curVel = 0f
        }
        return !finished
    }

    override fun currentVelocity(): Float = curVel

    companion object {
        private const val DEFAULT_FRICTION_PER_SEC: Float = 4.2f
        private const val STOP_VELOCITY_PX_PER_SEC: Float = 25f
    }
}

/**
 * Precalculated pure JVM horizontal zone thresholds derived from the Slide card clamp limits
 * (zero allocations during ACTION_MOVE).
 */
data class SlideHorizontalZones(
    val originLimitInwardPx: Float = 0f,
    val originDetachPx: Float = 0f,
    val closeRampStartPx: Float = 0f,
    val closeDisarmPx: Float = 0f,
    val oppositeLimitInwardPx: Float = 0f,
)

/**
 * Shared pure JVM bounds of the horizontally-tracking, vertically-centered portrait Slide card.
 */
data class SlideCardBounds(
    val leftPx: Float = 0f,
    val topPx: Float = 0f,
    val rightPx: Float = 0f,
    val bottomPx: Float = 0f,
)

object SlideCardGeometryMath {
    const val CARD_WIDTH_DP: Float = 160f
    const val CARD_HEIGHT_DP: Float = 196f
    const val CARD_HORIZONTAL_MARGIN_DP: Float = 12f
    const val CARD_VERTICAL_SAFE_MARGIN_DP: Float = 48f
    const val ORIGIN_DETACH_HYSTERESIS_DP: Float = 16f
    const val CLOSE_RAMP_SPAN_DP: Float = 48f
    const val CLOSE_DISARM_HYSTERESIS_DP: Float = 12f

    fun computeHorizontalZones(
        screenBounds: ScreenRect,
        density: Float,
        cardScale: Float = SwitcherConfig.DEFAULT_SLIDE_CARD_SCALE,
    ): SlideHorizontalZones {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        val safeScale = if (cardScale.isFinite()) {
            cardScale.coerceIn(SwitcherConfig.MIN_SLIDE_CARD_SCALE, SwitcherConfig.MAX_SLIDE_CARD_SCALE)
        } else {
            SwitcherConfig.DEFAULT_SLIDE_CARD_SCALE
        }
        val w = screenBounds.width.toFloat().coerceAtLeast(1f)
        val h = screenBounds.height.toFloat().coerceAtLeast(1f)
        val horizMargin = CARD_HORIZONTAL_MARGIN_DP * safeDensity
        val vertMargin = CARD_VERTICAL_SAFE_MARGIN_DP * safeDensity
        val maxCardW = (w - 2f * horizMargin).coerceAtLeast(1f)
        val maxCardH = (h - 2f * vertMargin).coerceAtLeast(1f)
        val rawCardW = CARD_WIDTH_DP * safeScale * safeDensity
        val rawCardH = CARD_HEIGHT_DP * safeScale * safeDensity
        val fitRatio = minOf(1f, maxCardW / rawCardW, maxCardH / rawCardH)
        val effectiveCardW = rawCardW * fitRatio

        val nominalOriginLimit = horizMargin + effectiveCardW * 0.5f
        val originLimitInwardPx = minOf(nominalOriginLimit, w * 0.35f)
            .coerceAtLeast(minOf(24f * safeDensity, w * 0.20f))
        val originDetachPx = minOf(originLimitInwardPx + ORIGIN_DETACH_HYSTERESIS_DP * safeDensity, w * 0.45f)
            .coerceAtLeast(originLimitInwardPx + 1f)
        val oppositeLimitInwardPx = maxOf(w - originLimitInwardPx, originDetachPx + 24f * safeDensity)
            .coerceAtMost((w - 12f * safeDensity).coerceAtLeast(originDetachPx + 2f))
        val closeRampStartPx = maxOf(oppositeLimitInwardPx - CLOSE_RAMP_SPAN_DP * safeDensity, originDetachPx + 1f)
            .coerceAtMost(oppositeLimitInwardPx - 1f)
        val closeDisarmPx = maxOf(oppositeLimitInwardPx - CLOSE_DISARM_HYSTERESIS_DP * safeDensity, closeRampStartPx)
            .coerceAtMost(oppositeLimitInwardPx - 0.5f)
        return SlideHorizontalZones(
            originLimitInwardPx = originLimitInwardPx,
            originDetachPx = originDetachPx,
            closeRampStartPx = closeRampStartPx,
            closeDisarmPx = closeDisarmPx,
            oppositeLimitInwardPx = oppositeLimitInwardPx,
        )
    }

    @Suppress("UNUSED_PARAMETER")
    fun computeBounds(
        rawX: Float,
        anchorY: Float,
        screenBounds: ScreenRect,
        density: Float,
        cardScale: Float = SwitcherConfig.DEFAULT_SLIDE_CARD_SCALE,
    ): SlideCardBounds {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        val safeScale = if (cardScale.isFinite()) {
            cardScale.coerceIn(SwitcherConfig.MIN_SLIDE_CARD_SCALE, SwitcherConfig.MAX_SLIDE_CARD_SCALE)
        } else {
            SwitcherConfig.DEFAULT_SLIDE_CARD_SCALE
        }
        val safeRawX = if (rawX.isFinite()) rawX else (screenBounds.left + screenBounds.width * 0.5f)
        val horizMargin = CARD_HORIZONTAL_MARGIN_DP * safeDensity
        val vertMargin = CARD_VERTICAL_SAFE_MARGIN_DP * safeDensity
        val maxCardW = (screenBounds.width.toFloat() - 2f * horizMargin).coerceAtLeast(1f)
        val maxCardH = (screenBounds.height.toFloat() - 2f * vertMargin).coerceAtLeast(1f)
        val rawCardW = CARD_WIDTH_DP * safeScale * safeDensity
        val rawCardH = CARD_HEIGHT_DP * safeScale * safeDensity
        val fitRatio = minOf(1f, maxCardW / rawCardW, maxCardH / rawCardH)
        val cardW = rawCardW * fitRatio
        val cardH = rawCardH * fitRatio

        val minLeft = screenBounds.left + horizMargin
        val maxLeft = (screenBounds.right - cardW - horizMargin).coerceAtLeast(minLeft)
        val leftPx = (safeRawX - cardW * 0.5f).coerceIn(minLeft, maxLeft)
        val rightPx = leftPx + cardW

        val safeTop = (screenBounds.top + vertMargin).coerceAtMost(screenBounds.bottom.toFloat())
        val safeBottom = (screenBounds.bottom - cardH - vertMargin).coerceAtLeast(safeTop)
        val screenCenterY = screenBounds.top + screenBounds.height * 0.5f
        val topPx = (screenCenterY - cardH * 0.5f).coerceIn(safeTop, safeBottom)
        val bottomPx = topPx + cardH
        return SlideCardBounds(
            leftPx = leftPx,
            topPx = topPx,
            rightPx = rightPx,
            bottomPx = bottomPx,
        )
    }
}

/**
 * Shared pure JVM layout geometry math for 3-section finite Slidebar capsule:
 * Section A (Fixed Top Pinned Header), Section B (Finite Rotated MRU Viewport),
 * and Section C (Fixed Bottom Home Footer).
 */
object SlidebarGeometryMath {
    const val CAPSULE_EDGE_MARGIN_DP: Float = 12f
    const val CAPSULE_WIDTH_DP: Float = 76f
    const val LATCHED_CAPSULE_WIDTH_DP: Float = 216f
    const val CAPSULE_PADDING_VERTICAL_DP: Float = 10f
    const val QUICK_SEARCH_HEADER_DP: Float = 48f
    const val ITEM_SLOT_HEIGHT_DP: Float = 64f
    const val SECTION_DIVIDER_HEIGHT_DP: Float = 9f
    const val HOME_FOOTER_HEIGHT_DP: Float = 58f
    const val SCREEN_VERTICAL_SAFE_MARGIN_DP: Float = 16f
    const val MAX_CAPSULE_HEIGHT_DP: Float = 600f
    const val MAX_CAPSULE_SCREEN_HEIGHT_FRACTION: Float = 0.78f
    const val AUTO_SCROLL_EDGE_ZONE_DP: Float = 48f
    const val MAX_AUTO_SCROLL_SPEED_DP_PER_SEC: Float = 720f
    const val FADE_RAMP_DP: Float = 28f
    const val ACTIVE_ICON_ZOOM: Float = 1.18f
    const val MIN_FLING_VELOCITY_DP_PER_SEC: Float = 220f
    const val OVERSCROLL_MAX_DISTANCE_DP: Float = 120f
    const val LATCHED_TOUCH_SLOP_DP: Float = 8f

    fun positiveMod(value: Float, period: Float): Float {
        if (!value.isFinite() || !period.isFinite() || period <= 0f) return 0f
        val rem = ((value % period) + period) % period
        return if (rem >= period) 0f else rem
    }

    fun countPinnedItems(items: List<SwitcherItemModel>): Int {
        var count = 0
        for (i in 0 until items.size) {
            if (items[i].isPinned) {
                count++
            }
        }
        return count
    }

    fun computeNarrowCapsuleWidthPx(
        density: Float,
        widthScale: Float = SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE,
    ): Float {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        val safeWidthScale = if (widthScale.isFinite()) {
            widthScale.coerceIn(SwitcherConfig.MIN_SLIDEBAR_WIDTH_SCALE, SwitcherConfig.MAX_SLIDEBAR_WIDTH_SCALE)
        } else {
            SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE
        }
        return CAPSULE_WIDTH_DP * safeWidthScale * safeDensity
    }

    fun computeExpandedCapsuleWidthPx(
        screenWidthPx: Int,
        density: Float,
        widthScale: Float = SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE,
    ): Float {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        val safeWidthScale = if (widthScale.isFinite()) {
            widthScale.coerceIn(SwitcherConfig.MIN_SLIDEBAR_WIDTH_SCALE, SwitcherConfig.MAX_SLIDEBAR_WIDTH_SCALE)
        } else {
            SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE
        }
        val narrowWidthPx = computeNarrowCapsuleWidthPx(safeDensity, safeWidthScale)
        val availableWidthPx = (screenWidthPx.toFloat() - 24f * safeDensity).coerceAtLeast(narrowWidthPx)
        return minOf(LATCHED_CAPSULE_WIDTH_DP * safeWidthScale * safeDensity, availableWidthPx)
    }

    @Suppress("UNUSED_PARAMETER")
    fun computeMetrics(
        edge: EdgeSide,
        items: List<SwitcherItemModel>,
        anchorY: Float,
        bottomUpOrder: Boolean,
        screenBounds: ScreenRect,
        density: Float,
        mruAnchorItemIndex: Int = -1,
        isLatched: Boolean = false,
        showHomeFooter: Boolean = true,
        thumbAnchorEnabled: Boolean = true,
        widthScale: Float = SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE,
        maxHeightFraction: Float = SwitcherConfig.DEFAULT_SLIDEBAR_MAX_HEIGHT_FRACTION,
        itemScale: Float = SwitcherConfig.DEFAULT_SLIDEBAR_ITEM_SCALE,
        showQuickSearchHeader: Boolean = false,
    ): SlidebarLayoutMetrics {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        val safeWidthScale = if (widthScale.isFinite()) {
            widthScale.coerceIn(SwitcherConfig.MIN_SLIDEBAR_WIDTH_SCALE, SwitcherConfig.MAX_SLIDEBAR_WIDTH_SCALE)
        } else {
            SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE
        }
        val safeMaxHeightFraction = if (maxHeightFraction.isFinite()) {
            maxHeightFraction.coerceIn(
                SwitcherConfig.MIN_SLIDEBAR_MAX_HEIGHT_FRACTION,
                SwitcherConfig.MAX_SLIDEBAR_MAX_HEIGHT_FRACTION,
            )
        } else {
            SwitcherConfig.DEFAULT_SLIDEBAR_MAX_HEIGHT_FRACTION
        }
        val safeItemScale = if (itemScale.isFinite()) {
            itemScale.coerceIn(SwitcherConfig.MIN_SLIDEBAR_ITEM_SCALE, SwitcherConfig.MAX_SLIDEBAR_ITEM_SCALE)
        } else {
            SwitcherConfig.DEFAULT_SLIDEBAR_ITEM_SCALE
        }
        val itemSlotHeightPx = ITEM_SLOT_HEIGHT_DP * safeItemScale * safeDensity
        val searchHeaderHeightPx = if (showQuickSearchHeader) QUICK_SEARCH_HEADER_DP * safeItemScale * safeDensity else 0f
        val dividerHeightPx = SECTION_DIVIDER_HEIGHT_DP * safeDensity
        val paddingPx = CAPSULE_PADDING_VERTICAL_DP * safeDensity
        val homeFooterHeightPx = if (showHomeFooter) HOME_FOOTER_HEIGHT_DP * safeItemScale * safeDensity else 0f
        val narrowWidthPx = computeNarrowCapsuleWidthPx(safeDensity, safeWidthScale)
        val capsuleWidthPx = if (isLatched) {
            computeExpandedCapsuleWidthPx(screenBounds.width, safeDensity, safeWidthScale)
        } else {
            narrowWidthPx
        }
        val edgeMarginPx = CAPSULE_EDGE_MARGIN_DP * safeDensity

        val capsuleLeftPx: Float
        val capsuleRightPx: Float
        if (edge == EdgeSide.LEFT) {
            capsuleLeftPx = screenBounds.left + edgeMarginPx
            capsuleRightPx = capsuleLeftPx + capsuleWidthPx
        } else {
            capsuleRightPx = screenBounds.right - edgeMarginPx
            capsuleLeftPx = (capsuleRightPx - capsuleWidthPx).coerceAtLeast(screenBounds.left.toFloat())
        }

        val itemCount = items.size
        val pinnedCount = countPinnedItems(items)
        val mruCount = (itemCount - pinnedCount).coerceAtLeast(0)
        val pinnedItemIndices = IntArray(pinnedCount)
        val rawMruItemIndices = IntArray(mruCount)
        var pCursor = 0
        var mCursor = 0
        for (i in 0 until itemCount) {
            if (items[i].isPinned) {
                pinnedItemIndices[pCursor++] = i
            } else {
                rawMruItemIndices[mCursor++] = i
            }
        }

        val resolvedMruAnchorItemIndex: Int
        val activeLogicalPos: Int
        if (mruCount > 0) {
            var matchedLogical = -1
            for (k in 0 until mruCount) {
                if (rawMruItemIndices[k] == mruAnchorItemIndex) {
                    matchedLogical = k
                    break
                }
            }
            if (matchedLogical >= 0) {
                activeLogicalPos = matchedLogical
                resolvedMruAnchorItemIndex = mruAnchorItemIndex
            } else {
                activeLogicalPos = 0
                resolvedMruAnchorItemIndex = rawMruItemIndices[0]
            }
        } else {
            activeLogicalPos = 0
            resolvedMruAnchorItemIndex = -1
        }

        val hasDivider = pinnedCount > 0 && mruCount > 0
        val dividerH = if (hasDivider) dividerHeightPx else 0f

        val safeMarginPx = SCREEN_VERTICAL_SAFE_MARGIN_DP * safeDensity
        val rawAvailableH = (screenBounds.bottom - screenBounds.top - 2f * safeMarginPx)
            .coerceAtLeast(minOf(48f * safeDensity, screenBounds.height.toFloat().coerceAtLeast(1f)))
        val rawMinCapsuleH = if (showHomeFooter) {
            homeFooterHeightPx + searchHeaderHeightPx + paddingPx * 2f
        } else {
            minOf(
                itemSlotHeightPx + searchHeaderHeightPx + paddingPx * 2f,
                (screenBounds.height * safeMaxHeightFraction).coerceAtLeast(searchHeaderHeightPx + paddingPx * 2f),
            )
        }
        val minCapsuleHeightPx = minOf(rawMinCapsuleH, rawAvailableH)
        val safeTop = (screenBounds.top + safeMarginPx).coerceAtMost(screenBounds.bottom.toFloat())
        val safeBottom = (screenBounds.bottom - safeMarginPx).coerceAtLeast(safeTop + minCapsuleHeightPx)
        val availableScreenH = (safeBottom - safeTop).coerceAtLeast(minCapsuleHeightPx)
        val aboveDefaultSpan = (SwitcherConfig.MAX_SLIDEBAR_MAX_HEIGHT_FRACTION - MAX_CAPSULE_SCREEN_HEIGHT_FRACTION)
            .coerceAtLeast(0.01f)
        val aboveDefaultT = ((safeMaxHeightFraction - MAX_CAPSULE_SCREEN_HEIGHT_FRACTION) / aboveDefaultSpan)
            .coerceIn(0f, 1f)
        val dpHeightCapPx = MAX_CAPSULE_HEIGHT_DP * safeDensity
        val effectiveDpHeightCapPx =
            dpHeightCapPx + (availableScreenH - dpHeightCapPx).coerceAtLeast(0f) * aboveDefaultT
        val maxAllowedCapsuleH = minOf(
            effectiveDpHeightCapPx,
            availableScreenH,
            screenBounds.height * safeMaxHeightFraction,
        ).coerceAtLeast(minCapsuleHeightPx)
        val maxAppsAreaH = (maxAllowedCapsuleH - paddingPx * 2f - searchHeaderHeightPx - homeFooterHeightPx).coerceAtLeast(0f)

        val minReservedMruH = if (mruCount > 0) {
            minOf(mruCount * itemSlotHeightPx, 3f * itemSlotHeightPx, maxAppsAreaH * 0.45f)
        } else {
            0f
        }
        val maxPinnedHeaderH = if (pinnedCount == 0) {
            0f
        } else {
            (maxAppsAreaH - dividerH - minReservedMruH)
                .coerceAtLeast(minOf(itemSlotHeightPx, (maxAppsAreaH - dividerH).coerceAtLeast(0f)))
        }
        val pinnedHeaderHeightPx = minOf(pinnedCount * itemSlotHeightPx, maxPinnedHeaderH)
        val pinnedSlotHeightPx = if (pinnedCount > 0) pinnedHeaderHeightPx / pinnedCount.toFloat() else 0f

        val mruContentHeightPx = mruCount * itemSlotHeightPx
        val maxMruViewportH = (maxAppsAreaH - pinnedHeaderHeightPx - dividerH).coerceAtLeast(0f)
        val idealMruViewportH = when {
            mruCount > 0 -> mruContentHeightPx
            pinnedCount == 0 -> itemSlotHeightPx
            else -> 0f
        }
        val mruViewportHeightPx = minOf(idealMruViewportH, maxMruViewportH)
        val maxScrollPx = if (mruCount > 0) (mruContentHeightPx - mruViewportHeightPx).coerceAtLeast(0f) else 0f

        val capsuleHeightPx = (
            paddingPx * 2f +
                searchHeaderHeightPx +
                pinnedHeaderHeightPx +
                dividerH +
                mruViewportHeightPx +
                homeFooterHeightPx
            ).coerceIn(minCapsuleHeightPx, maxAllowedCapsuleH)
        val maxCapsuleTop = (safeBottom - capsuleHeightPx).coerceAtLeast(safeTop)
        val capsuleTopPx = (safeTop + (safeBottom - safeTop - capsuleHeightPx) * 0.5f).coerceIn(safeTop, maxCapsuleTop)
        val capsuleBottomPx = capsuleTopPx + capsuleHeightPx

        val searchHeaderTopPx = capsuleTopPx + paddingPx
        val searchHeaderBottomPx = searchHeaderTopPx + searchHeaderHeightPx
        val pinnedHeaderTopPx = searchHeaderBottomPx
        val pinnedHeaderBottomPx = pinnedHeaderTopPx + pinnedHeaderHeightPx
        val dividerTopPx = pinnedHeaderBottomPx
        val dividerBottomPx = dividerTopPx + dividerH
        val mruViewportTopPx = dividerBottomPx
        val mruViewportBottomPx = mruViewportTopPx + mruViewportHeightPx
        val homeFooterTopPx = (capsuleBottomPx - homeFooterHeightPx).coerceAtLeast(mruViewportBottomPx)

        val midPos: Int
        val initialScrollOffsetPx: Float
        if (mruCount == 0) {
            midPos = 0
            initialScrollOffsetPx = 0f
        } else if (!thumbAnchorEnabled) {
            midPos = if (!bottomUpOrder) activeLogicalPos else (mruCount - 1 - activeLogicalPos)
            initialScrollOffsetPx = if (!bottomUpOrder) 0f else maxScrollPx
        } else {
            val defaultMidPos = (mruCount - 1) / 2
            val safeSlotH = itemSlotHeightPx.coerceAtLeast(1f)
            val halfSlotPx = safeSlotH * 0.5f
            val rawRelY: Float
            val targetCenterRelY: Float
            if (anchorY.isFinite() && mruViewportHeightPx > 0f) {
                rawRelY = (anchorY - mruViewportTopPx).coerceIn(
                    0f,
                    (mruViewportHeightPx - 0.01f).coerceAtLeast(0f),
                )
                val minCenterRelY = minOf(halfSlotPx, mruViewportHeightPx * 0.5f)
                val maxCenterRelY = maxOf(minCenterRelY, mruViewportHeightPx - halfSlotPx)
                targetCenterRelY = (anchorY - mruViewportTopPx).coerceIn(minCenterRelY, maxCenterRelY)
            } else {
                rawRelY = (mruViewportHeightPx * 0.5f).coerceAtLeast(0f)
                targetCenterRelY = rawRelY
            }
            val minFeasiblePos = ceil(((targetCenterRelY / safeSlotH) - 0.5f - 1e-4f).toDouble()).toInt()
            val maxFeasiblePos = floor((((targetCenterRelY + maxScrollPx) / safeSlotH) - 0.5f + 1e-4f).toDouble()).toInt()
            midPos = if (minFeasiblePos <= maxFeasiblePos && maxFeasiblePos >= 0 && minFeasiblePos < mruCount) {
                val lo = minFeasiblePos.coerceIn(0, mruCount - 1)
                val hi = maxFeasiblePos.coerceIn(lo, mruCount - 1)
                defaultMidPos.coerceIn(lo, hi)
            } else {
                val defaultCenterPx = (defaultMidPos + 0.5f) * safeSlotH
                val boundaryScrollPx = if (defaultCenterPx < targetCenterRelY) 0f else maxScrollPx
                ((rawRelY + boundaryScrollPx) / safeSlotH).toInt().coerceIn(0, mruCount - 1)
            }
            initialScrollOffsetPx = ((midPos * safeSlotH + halfSlotPx) - targetCenterRelY).coerceIn(0f, maxScrollPx)
        }

        val rotatedMruItemIndices = IntArray(mruCount)
        if (thumbAnchorEnabled) {
            for (pos in 0 until mruCount) {
                val delta = pos - midPos
                val logicalIdx = if (!bottomUpOrder) {
                    ((activeLogicalPos + delta) % mruCount + mruCount) % mruCount
                } else {
                    ((activeLogicalPos - delta) % mruCount + mruCount) % mruCount
                }
                rotatedMruItemIndices[pos] = rawMruItemIndices[logicalIdx]
            }
        } else {
            for (pos in 0 until mruCount) {
                val logicalIdx = if (!bottomUpOrder) pos else (mruCount - 1 - pos)
                rotatedMruItemIndices[pos] = rawMruItemIndices[logicalIdx]
            }
        }

        val itemIndexToPinnedPos = IntArray(itemCount) { -1 }
        for (p in 0 until pinnedCount) {
            itemIndexToPinnedPos[pinnedItemIndices[p]] = p
        }
        val itemIndexToMruDisplayPos = IntArray(itemCount) { -1 }
        for (pos in 0 until mruCount) {
            itemIndexToMruDisplayPos[rotatedMruItemIndices[pos]] = pos
        }

        return SlidebarLayoutMetrics(
            capsuleLeftPx = capsuleLeftPx,
            capsuleTopPx = capsuleTopPx,
            capsuleRightPx = capsuleRightPx,
            capsuleBottomPx = capsuleBottomPx,
            searchHeaderTopPx = searchHeaderTopPx,
            searchHeaderBottomPx = searchHeaderBottomPx,
            searchHeaderHeightPx = searchHeaderHeightPx,
            pinnedHeaderTopPx = pinnedHeaderTopPx,
            pinnedHeaderBottomPx = pinnedHeaderBottomPx,
            pinnedHeaderHeightPx = pinnedHeaderHeightPx,
            pinnedSlotHeightPx = pinnedSlotHeightPx,
            dividerTopPx = dividerTopPx,
            dividerBottomPx = dividerBottomPx,
            mruViewportTopPx = mruViewportTopPx,
            mruViewportBottomPx = mruViewportBottomPx,
            mruViewportHeightPx = mruViewportHeightPx,
            mruContentHeightPx = mruContentHeightPx,
            viewportTopPx = mruViewportTopPx,
            viewportBottomPx = mruViewportBottomPx,
            homeFooterTopPx = homeFooterTopPx,
            homeFooterHeightPx = homeFooterHeightPx,
            paddingPx = paddingPx,
            itemSlotHeightPx = itemSlotHeightPx,
            dividerHeightPx = dividerHeightPx,
            pinnedCount = pinnedCount,
            mruCount = mruCount,
            hasDivider = hasDivider,
            itemCount = itemCount,
            bottomUpOrder = bottomUpOrder,
            appsContentHeightPx = mruContentHeightPx,
            viewportHeightPx = mruViewportHeightPx,
            maxScrollPx = maxScrollPx,
            density = safeDensity,
            isCircular = false,
            cycleHeightPx = 0f,
            isLatched = isLatched,
            mruAnchorItemIndex = resolvedMruAnchorItemIndex,
            midMruDisplayPos = midPos,
            initialScrollOffsetPx = initialScrollOffsetPx,
            pinnedItemIndices = pinnedItemIndices,
            rotatedMruItemIndices = rotatedMruItemIndices,
            itemIndexToPinnedPos = itemIndexToPinnedPos,
            itemIndexToMruDisplayPos = itemIndexToMruDisplayPos,
        )
    }
}

data class SlidebarLayoutMetrics(
    val capsuleLeftPx: Float = 0f,
    val capsuleTopPx: Float = 0f,
    val capsuleRightPx: Float = 0f,
    val capsuleBottomPx: Float = 0f,
    val searchHeaderTopPx: Float = 0f,
    val searchHeaderBottomPx: Float = 0f,
    val searchHeaderHeightPx: Float = 0f,
    val pinnedHeaderTopPx: Float = 0f,
    val pinnedHeaderBottomPx: Float = 0f,
    val pinnedHeaderHeightPx: Float = 0f,
    val pinnedSlotHeightPx: Float = 0f,
    val dividerTopPx: Float = 0f,
    val dividerBottomPx: Float = 0f,
    val mruViewportTopPx: Float = 0f,
    val mruViewportBottomPx: Float = 0f,
    val mruViewportHeightPx: Float = 0f,
    val mruContentHeightPx: Float = 0f,
    val viewportTopPx: Float = 0f,
    val viewportBottomPx: Float = 0f,
    val homeFooterTopPx: Float = 0f,
    val homeFooterHeightPx: Float = 0f,
    val paddingPx: Float = 0f,
    val itemSlotHeightPx: Float = 0f,
    val dividerHeightPx: Float = 0f,
    val pinnedCount: Int = 0,
    val mruCount: Int = 0,
    val hasDivider: Boolean = false,
    val itemCount: Int = 0,
    val bottomUpOrder: Boolean = false,
    val appsContentHeightPx: Float = 0f,
    val viewportHeightPx: Float = 0f,
    val maxScrollPx: Float = 0f,
    val density: Float = 1f,
    val isCircular: Boolean = false,
    val cycleHeightPx: Float = 0f,
    val isLatched: Boolean = false,
    val mruAnchorItemIndex: Int = -1,
    val midMruDisplayPos: Int = 0,
    val initialScrollOffsetPx: Float = 0f,
    val pinnedItemIndices: IntArray = IntArray(0),
    val rotatedMruItemIndices: IntArray = IntArray(0),
    val itemIndexToPinnedPos: IntArray = IntArray(0),
    val itemIndexToMruDisplayPos: IntArray = IntArray(0),
) {
    fun dividerTopInContentPx(): Float = if (hasDivider) dividerTopPx else 0f

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SlidebarLayoutMetrics) return false
        return capsuleLeftPx == other.capsuleLeftPx &&
            capsuleTopPx == other.capsuleTopPx &&
            capsuleRightPx == other.capsuleRightPx &&
            capsuleBottomPx == other.capsuleBottomPx &&
            searchHeaderTopPx == other.searchHeaderTopPx &&
            searchHeaderBottomPx == other.searchHeaderBottomPx &&
            searchHeaderHeightPx == other.searchHeaderHeightPx &&
            pinnedHeaderTopPx == other.pinnedHeaderTopPx &&
            pinnedHeaderBottomPx == other.pinnedHeaderBottomPx &&
            pinnedHeaderHeightPx == other.pinnedHeaderHeightPx &&
            pinnedSlotHeightPx == other.pinnedSlotHeightPx &&
            dividerTopPx == other.dividerTopPx &&
            dividerBottomPx == other.dividerBottomPx &&
            mruViewportTopPx == other.mruViewportTopPx &&
            mruViewportBottomPx == other.mruViewportBottomPx &&
            mruViewportHeightPx == other.mruViewportHeightPx &&
            mruContentHeightPx == other.mruContentHeightPx &&
            homeFooterTopPx == other.homeFooterTopPx &&
            homeFooterHeightPx == other.homeFooterHeightPx &&
            paddingPx == other.paddingPx &&
            itemSlotHeightPx == other.itemSlotHeightPx &&
            dividerHeightPx == other.dividerHeightPx &&
            pinnedCount == other.pinnedCount &&
            mruCount == other.mruCount &&
            hasDivider == other.hasDivider &&
            itemCount == other.itemCount &&
            bottomUpOrder == other.bottomUpOrder &&
            maxScrollPx == other.maxScrollPx &&
            density == other.density &&
            isCircular == other.isCircular &&
            cycleHeightPx == other.cycleHeightPx &&
            isLatched == other.isLatched &&
            mruAnchorItemIndex == other.mruAnchorItemIndex &&
            midMruDisplayPos == other.midMruDisplayPos &&
            initialScrollOffsetPx == other.initialScrollOffsetPx &&
            pinnedItemIndices.contentEquals(other.pinnedItemIndices) &&
            rotatedMruItemIndices.contentEquals(other.rotatedMruItemIndices) &&
            itemIndexToPinnedPos.contentEquals(other.itemIndexToPinnedPos) &&
            itemIndexToMruDisplayPos.contentEquals(other.itemIndexToMruDisplayPos)
    }

    override fun hashCode(): Int {
        var result = capsuleLeftPx.hashCode()
        result = 31 * result + capsuleTopPx.hashCode()
        result = 31 * result + capsuleRightPx.hashCode()
        result = 31 * result + capsuleBottomPx.hashCode()
        result = 31 * result + pinnedCount
        result = 31 * result + mruCount
        result = 31 * result + hasDivider.hashCode()
        result = 31 * result + bottomUpOrder.hashCode()
        result = 31 * result + isLatched.hashCode()
        result = 31 * result + mruAnchorItemIndex
        result = 31 * result + pinnedItemIndices.contentHashCode()
        result = 31 * result + rotatedMruItemIndices.contentHashCode()
        return result
    }
}

data class SlidebarPopoverRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val verticalPaddingPx: Float,
    val rowHeightPx: Float,
)

object SlidebarPopoverGeometryMath {
    const val POPOVER_WIDTH_DP: Float = 196f
    const val POPOVER_ROW_HEIGHT_DP: Float = 48f
    const val POPOVER_VERTICAL_PADDING_DP: Float = 6f
    const val POPOVER_HORIZONTAL_GAP_DP: Float = 10f
    const val POPOVER_EDGE_CLEARANCE_DP: Float = 8f

    fun computeRect(
        popover: SlidebarPopoverState,
        screenBounds: ScreenRect,
        density: Float,
    ): SlidebarPopoverRect {
        val d = if (density.isFinite() && density > 0f) density else 1f
        val clearancePx = POPOVER_EDGE_CLEARANCE_DP * d
        val minWidth = 120f * d
        val maxAvailableW = (screenBounds.width - 2f * clearancePx).coerceAtLeast(minWidth)
        val width = minOf(POPOVER_WIDTH_DP * d, maxAvailableW)
        val vPad = POPOVER_VERTICAL_PADDING_DP * d
        val rowH = POPOVER_ROW_HEIGHT_DP * d
        val totalH = vPad * 2f + rowH * SlidebarPopoverAction.entries.size
        val gap = POPOVER_HORIZONTAL_GAP_DP * d

        val rawLeft = if (popover.edge == EdgeSide.LEFT) {
            popover.capsuleRightPx + gap
        } else {
            popover.capsuleLeftPx - gap - width
        }
        val minLeft = screenBounds.left + clearancePx
        val maxLeft = (screenBounds.right - clearancePx - width).coerceAtLeast(minLeft)
        val left = rawLeft.coerceIn(minLeft, maxLeft)
        val right = left + width

        val minTop = screenBounds.top + clearancePx
        val maxTop = (screenBounds.bottom - clearancePx - totalH).coerceAtLeast(minTop)
        val top = (popover.anchorCenterYPx - totalH * 0.5f).coerceIn(minTop, maxTop)
        val bottom = top + totalH

        return SlidebarPopoverRect(
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            verticalPaddingPx = vPad,
            rowHeightPx = rowH,
        )
    }

    fun contains(
        popover: SlidebarPopoverState,
        screenBounds: ScreenRect,
        density: Float,
        x: Float,
        y: Float,
    ): Boolean {
        if (!x.isFinite() || !y.isFinite()) return false
        val r = computeRect(popover, screenBounds, density)
        return x in r.left..r.right && y in r.top..r.bottom
    }

    fun hitTestAction(
        popover: SlidebarPopoverState,
        screenBounds: ScreenRect,
        density: Float,
        x: Float,
        y: Float,
    ): SlidebarPopoverAction? {
        if (!x.isFinite() || !y.isFinite()) return null
        val r = computeRect(popover, screenBounds, density)
        if (x !in r.left..r.right || y !in r.top..r.bottom) return null
        val relY = y - (r.top + r.verticalPaddingPx)
        val actions = SlidebarPopoverAction.entries
        val rowIdx = (relY / r.rowHeightPx.coerceAtLeast(1f)).toInt().coerceIn(0, actions.lastIndex)
        return actions[rowIdx]
    }
}

sealed interface LatchedSlidebarTouchOutcome {
    data object None : LatchedSlidebarTouchOutcome
    data object DismissOutside : LatchedSlidebarTouchOutcome
    data object CommitHome : LatchedSlidebarTouchOutcome
    data class CommitItem(val index: Int) : LatchedSlidebarTouchOutcome
    data object ScrollOrFlingUpdated : LatchedSlidebarTouchOutcome
}

data class ContinuousSlidebarHit(
    val selectedIndex: Int,
    val isHomeAnchorSelected: Boolean,
)

/**
 * Pure JVM 3-section finite Slidebar viewport, inertial OverScroller fling, stretch overscroll,
 * fading edge, and bounded 48 dp extreme-zone auto-scroll engine.
 */
internal class SlidebarScrollEngine(
    private val scrollerPort: ScrollerPhysicsPort,
) {
    var metrics: SlidebarLayoutMetrics = SlidebarLayoutMetrics()
        private set

    var scrollOffsetPx: Float = 0f
        private set

    var topOverscrollPull: Float = 0f
        private set

    var bottomOverscrollPull: Float = 0f
        private set

    var isHomeAnchorSelected: Boolean = false
        private set

    var isLatchedInteractive: Boolean = false
        private set

    var autoScrollVelocityPxPerSec: Float = 0f
        private set

    private var overscrollPx: Float = 0f
    private var lastEdge: EdgeSide = EdgeSide.LEFT
    private var lastScreenBounds: ScreenRect = ScreenRect.EMPTY
    private var lastWidthScale: Float = SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE
    private var lastMaxHeightFraction: Float = SwitcherConfig.DEFAULT_SLIDEBAR_MAX_HEIGHT_FRACTION
    private var lastItemScale: Float = SwitcherConfig.DEFAULT_SLIDEBAR_ITEM_SCALE
    private var lastShowQuickSearchHeader: Boolean = false
    private var latchedDownX: Float = 0f
    private var latchedDownY: Float = 0f
    private var latchedLastMoveY: Float = 0f
    private var latchedLastMoveTimeMs: Long = 0L
    private var latchedVelocityY: Float = 0f
    private var latchedDragDistancePx: Float = 0f
    private var latchedIsDragging: Boolean = false
    private var latchedTouchActive: Boolean = false
    private var entryAnchorRawY: Float = Float.NaN
    var suppressTopAutoScrollOnEntry: Boolean = false
        private set
    var suppressBottomAutoScrollOnEntry: Boolean = false
        private set

    val maxScrollPx: Float
        get() = metrics.maxScrollPx

    val hasActiveAnimation: Boolean
        get() = autoScrollVelocityPxPerSec != 0f || !scrollerPort.isFinished

    fun reset() {
        scrollerPort.forceFinished(true)
        metrics = SlidebarLayoutMetrics()
        lastEdge = EdgeSide.LEFT
        lastScreenBounds = ScreenRect.EMPTY
        lastWidthScale = SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE
        lastMaxHeightFraction = SwitcherConfig.DEFAULT_SLIDEBAR_MAX_HEIGHT_FRACTION
        lastItemScale = SwitcherConfig.DEFAULT_SLIDEBAR_ITEM_SCALE
        lastShowQuickSearchHeader = false
        scrollOffsetPx = 0f
        overscrollPx = 0f
        topOverscrollPull = 0f
        bottomOverscrollPull = 0f
        isHomeAnchorSelected = false
        isLatchedInteractive = false
        autoScrollVelocityPxPerSec = 0f
        latchedIsDragging = false
        latchedTouchActive = false
        latchedDragDistancePx = 0f
        latchedVelocityY = 0f
        entryAnchorRawY = Float.NaN
        suppressTopAutoScrollOnEntry = false
        suppressBottomAutoScrollOnEntry = false
    }

    fun recomputeLayout(
        edge: EdgeSide,
        items: List<SwitcherItemModel>,
        anchorY: Float,
        bottomUpOrder: Boolean,
        screenBounds: ScreenRect,
        density: Float,
        resetScroll: Boolean,
        mruAnchorItemIndex: Int = -1,
        isLatched: Boolean = isLatchedInteractive,
        showHomeFooter: Boolean = true,
        thumbAnchorEnabled: Boolean = true,
        widthScale: Float = lastWidthScale,
        maxHeightFraction: Float = lastMaxHeightFraction,
        itemScale: Float = lastItemScale,
        showQuickSearchHeader: Boolean = lastShowQuickSearchHeader,
    ) {
        lastEdge = edge
        lastScreenBounds = screenBounds
        lastWidthScale = widthScale
        lastMaxHeightFraction = maxHeightFraction
        lastItemScale = itemScale
        lastShowQuickSearchHeader = showQuickSearchHeader
        val next = SlidebarGeometryMath.computeMetrics(
            edge = edge,
            items = items,
            anchorY = anchorY,
            bottomUpOrder = bottomUpOrder,
            screenBounds = screenBounds,
            density = density,
            mruAnchorItemIndex = mruAnchorItemIndex,
            isLatched = isLatched,
            showHomeFooter = showHomeFooter,
            thumbAnchorEnabled = thumbAnchorEnabled,
            widthScale = widthScale,
            maxHeightFraction = maxHeightFraction,
            itemScale = itemScale,
            showQuickSearchHeader = showQuickSearchHeader,
        )
        metrics = next
        if (resetScroll) {
            scrollerPort.forceFinished(true)
            scrollOffsetPx = next.initialScrollOffsetPx.coerceIn(0f, next.maxScrollPx)
            overscrollPx = 0f
            topOverscrollPull = 0f
            bottomOverscrollPull = 0f
            isHomeAnchorSelected = false
            autoScrollVelocityPxPerSec = 0f
            entryAnchorRawY = anchorY
            val zonePx = minOf(
                SlidebarGeometryMath.AUTO_SCROLL_EDGE_ZONE_DP * next.density,
                next.mruViewportHeightPx * 0.35f,
            )
            suppressTopAutoScrollOnEntry = zonePx > 0f &&
                next.maxScrollPx > 0f &&
                anchorY.isFinite() &&
                anchorY < (next.mruViewportTopPx + zonePx)
            suppressBottomAutoScrollOnEntry = zonePx > 0f &&
                next.maxScrollPx > 0f &&
                anchorY.isFinite() &&
                anchorY > (next.mruViewportBottomPx - zonePx)
        } else {
            scrollOffsetPx = scrollOffsetPx.coerceIn(0f, next.maxScrollPx)
            overscrollPx = 0f
            if (next.homeFooterHeightPx <= 0f) {
                isHomeAnchorSelected = false
            }
            if (next.maxScrollPx <= 0f) {
                scrollerPort.forceFinished(true)
                topOverscrollPull = 0f
                bottomOverscrollPull = 0f
                autoScrollVelocityPxPerSec = 0f
            }
        }
    }

    fun setLatchedInteractive(latched: Boolean) {
        val prevLatched = isLatchedInteractive
        isLatchedInteractive = latched
        if (latched) {
            autoScrollVelocityPxPerSec = 0f
            isHomeAnchorSelected = false
        } else {
            latchedTouchActive = false
            latchedIsDragging = false
        }
        val m = metrics
        if ((prevLatched != latched || m.isLatched != latched) && m.capsuleRightPx > m.capsuleLeftPx) {
            val d = m.density
            val narrowWidthPx = SlidebarGeometryMath.computeNarrowCapsuleWidthPx(d, lastWidthScale)
            val edgeMarginPx = SlidebarGeometryMath.CAPSULE_EDGE_MARGIN_DP * d
            val boundsLeft = lastScreenBounds.left.toFloat()
            val boundsRight = if (lastScreenBounds.width > 0) {
                lastScreenBounds.right.toFloat()
            } else {
                m.capsuleRightPx + edgeMarginPx
            }
            val boundsW = if (lastScreenBounds.width > 0) {
                lastScreenBounds.width.toFloat()
            } else {
                (boundsRight - boundsLeft).coerceAtLeast(narrowWidthPx + 24f * d)
            }
            val targetWidthPx = if (latched) {
                SlidebarGeometryMath.computeExpandedCapsuleWidthPx(
                    screenWidthPx = boundsW.roundToInt(),
                    density = d,
                    widthScale = lastWidthScale,
                )
            } else {
                narrowWidthPx
            }
            val newLeft: Float
            val newRight: Float
            if (lastEdge == EdgeSide.LEFT) {
                newLeft = boundsLeft + edgeMarginPx
                newRight = newLeft + targetWidthPx
            } else {
                newRight = boundsRight - edgeMarginPx
                newLeft = (newRight - targetWidthPx).coerceAtLeast(boundsLeft)
            }
            metrics = m.copy(
                capsuleLeftPx = newLeft,
                capsuleRightPx = newRight,
                isLatched = latched,
            )
        }
    }

    fun stopAutoScroll() {
        autoScrollVelocityPxPerSec = 0f
    }

    fun cancelTouchOnly() {
        latchedTouchActive = false
        latchedIsDragging = false
        overscrollPx = 0f
        topOverscrollPull = 0f
        bottomOverscrollPull = 0f
    }

    fun isQuickSearchHeaderHit(rawY: Float): Boolean {
        val m = metrics
        return rawY.isFinite() &&
            m.searchHeaderHeightPx > 0f &&
            rawY >= m.searchHeaderTopPx &&
            rawY <= m.searchHeaderBottomPx
    }

    fun itemCenterYPx(itemIndex: Int, fallback: Float = 0f): Float {
        val m = metrics
        if (itemIndex !in 0 until m.itemCount) return fallback
        val pinnedPos = m.itemIndexToPinnedPos.getOrNull(itemIndex) ?: -1
        if (pinnedPos >= 0) {
            return m.pinnedHeaderTopPx + (pinnedPos + 0.5f) * m.pinnedSlotHeightPx
        }
        val mruDisplayPos = m.itemIndexToMruDisplayPos.getOrNull(itemIndex) ?: -1
        if (mruDisplayPos >= 0) {
            return m.mruViewportTopPx + (mruDisplayPos + 0.5f) * m.itemSlotHeightPx - scrollOffsetPx
        }
        return fallback
    }

    fun hitTestContinuous(rawY: Float): ContinuousSlidebarHit {
        val m = metrics
        if (!rawY.isFinite()) {
            isHomeAnchorSelected = false
            return ContinuousSlidebarHit(selectedIndex = -1, isHomeAnchorSelected = false)
        }
        if (m.searchHeaderHeightPx > 0f && rawY < m.searchHeaderBottomPx) {
            isHomeAnchorSelected = false
            return ContinuousSlidebarHit(selectedIndex = -1, isHomeAnchorSelected = false)
        }
        if (m.homeFooterHeightPx > 0f && rawY >= m.homeFooterTopPx) {
            isHomeAnchorSelected = true
            return ContinuousSlidebarHit(selectedIndex = -1, isHomeAnchorSelected = true)
        }
        isHomeAnchorSelected = false
        if (m.itemCount <= 0) {
            return ContinuousSlidebarHit(selectedIndex = -1, isHomeAnchorSelected = false)
        }
        if (m.pinnedCount > 0 && (m.mruCount == 0 || rawY < m.pinnedHeaderBottomPx + m.dividerHeightPx * 0.5f)) {
            val safeSlotH = m.pinnedSlotHeightPx.coerceAtLeast(1f)
            val pinnedPos = ((rawY - m.pinnedHeaderTopPx) / safeSlotH).toInt().coerceIn(0, m.pinnedCount - 1)
            return ContinuousSlidebarHit(
                selectedIndex = m.pinnedItemIndices[pinnedPos],
                isHomeAnchorSelected = false,
            )
        }
        if (m.mruCount > 0) {
            val clampedRelY = (rawY - m.mruViewportTopPx).coerceIn(
                0f,
                (m.mruViewportHeightPx - 0.01f).coerceAtLeast(0f),
            )
            val contentY = clampedRelY + scrollOffsetPx
            val displayPos = (contentY / m.itemSlotHeightPx.coerceAtLeast(1f)).toInt().coerceIn(0, m.mruCount - 1)
            return ContinuousSlidebarHit(
                selectedIndex = m.rotatedMruItemIndices[displayPos],
                isHomeAnchorSelected = false,
            )
        }
        return ContinuousSlidebarHit(selectedIndex = -1, isHomeAnchorSelected = false)
    }

    fun updateAutoScrollVelocity(rawY: Float) {
        val m = metrics
        if (isLatchedInteractive ||
            m.maxScrollPx <= 0f ||
            m.mruViewportHeightPx <= 0f ||
            !rawY.isFinite()
        ) {
            autoScrollVelocityPxPerSec = 0f
            return
        }
        val zonePx = minOf(SlidebarGeometryMath.AUTO_SCROLL_EDGE_ZONE_DP * m.density, m.mruViewportHeightPx * 0.35f)
        if (zonePx <= 0f) {
            autoScrollVelocityPxPerSec = 0f
            return
        }
        val topZoneEnd = m.mruViewportTopPx + zonePx
        val bottomZoneStart = m.mruViewportBottomPx - zonePx
        val pushSlopPx = SwitcherStateMachine.SLIDEBAR_SCRUB_SLOP_DP * m.density
        val minIntentionalDeltaPx = 4f * m.density
        val maxSpeedPx = SlidebarGeometryMath.MAX_AUTO_SCROLL_SPEED_DP_PER_SEC * m.density

        val screenTopPx = if (lastScreenBounds.height > 0) {
            lastScreenBounds.top.toFloat()
        } else {
            minOf(0f, m.capsuleTopPx)
        }
        val screenBottomPx = if (lastScreenBounds.height > 0) {
            lastScreenBounds.bottom.toFloat()
        } else {
            maxOf(m.capsuleBottomPx, m.mruViewportBottomPx + pushSlopPx + minIntentionalDeltaPx)
        }
        val topPushTargetY = if (entryAnchorRawY.isFinite()) {
            maxOf(screenTopPx + minIntentionalDeltaPx, entryAnchorRawY - pushSlopPx)
        } else {
            Float.NaN
        }
        val bottomPushTargetY = if (entryAnchorRawY.isFinite()) {
            minOf(screenBottomPx - minIntentionalDeltaPx, entryAnchorRawY + pushSlopPx)
        } else {
            Float.NaN
        }

        if (suppressTopAutoScrollOnEntry) {
            val exitedTowardCenter = rawY >= topZoneEnd
            val pushedFurtherUp = topPushTargetY.isFinite() &&
                rawY <= topPushTargetY &&
                rawY <= entryAnchorRawY - minIntentionalDeltaPx
            if (exitedTowardCenter || pushedFurtherUp) {
                suppressTopAutoScrollOnEntry = false
            }
        }
        if (suppressBottomAutoScrollOnEntry) {
            val exitedTowardCenter = rawY <= bottomZoneStart
            val pushedFurtherDown = bottomPushTargetY.isFinite() &&
                rawY >= bottomPushTargetY &&
                rawY >= entryAnchorRawY + minIntentionalDeltaPx
            if (exitedTowardCenter || pushedFurtherDown) {
                suppressBottomAutoScrollOnEntry = false
            }
        }

        if (rawY < m.mruViewportTopPx) {
            val pushedUpAfterAboveEntry = !suppressTopAutoScrollOnEntry &&
                entryAnchorRawY.isFinite() &&
                entryAnchorRawY < m.mruViewportTopPx &&
                topPushTargetY.isFinite() &&
                rawY <= topPushTargetY &&
                rawY <= entryAnchorRawY - minIntentionalDeltaPx
            autoScrollVelocityPxPerSec = if (pushedUpAfterAboveEntry && scrollOffsetPx > 0f) {
                -maxSpeedPx
            } else {
                0f
            }
            return
        }
        if (rawY >= m.mruViewportBottomPx) {
            val pushedDownAfterBelowEntry = !suppressBottomAutoScrollOnEntry &&
                entryAnchorRawY.isFinite() &&
                entryAnchorRawY >= m.mruViewportBottomPx &&
                bottomPushTargetY.isFinite() &&
                rawY >= bottomPushTargetY &&
                rawY >= entryAnchorRawY + minIntentionalDeltaPx
            autoScrollVelocityPxPerSec = if (pushedDownAfterBelowEntry && scrollOffsetPx < m.maxScrollPx) {
                maxSpeedPx
            } else {
                0f
            }
            return
        }

        autoScrollVelocityPxPerSec = when {
            rawY < topZoneEnd -> {
                if (suppressTopAutoScrollOnEntry || scrollOffsetPx <= 0f) {
                    0f
                } else {
                    val proximity = ((topZoneEnd - rawY) / zonePx).coerceIn(0f, 1f)
                    -proximity * maxSpeedPx
                }
            }

            rawY > bottomZoneStart -> {
                if (suppressBottomAutoScrollOnEntry || scrollOffsetPx >= m.maxScrollPx) {
                    0f
                } else {
                    val proximity = ((rawY - bottomZoneStart) / zonePx).coerceIn(0f, 1f)
                    proximity * maxSpeedPx
                }
            }

            else -> 0f
        }
    }

    fun stepFrame(dtNanos: Long): Boolean {
        val m = metrics
        if (!isLatchedInteractive && autoScrollVelocityPxPerSec != 0f && m.maxScrollPx > 0f && dtNanos > 0L) {
            val dtSec = (dtNanos.coerceAtMost(64_000_000L).toDouble() / 1_000_000_000.0).toFloat()
            val prevOffset = scrollOffsetPx
            scrollOffsetPx = (scrollOffsetPx + autoScrollVelocityPxPerSec * dtSec).coerceIn(0f, m.maxScrollPx)
            if ((autoScrollVelocityPxPerSec < 0f && scrollOffsetPx <= 0f) ||
                (autoScrollVelocityPxPerSec > 0f && scrollOffsetPx >= m.maxScrollPx)
            ) {
                autoScrollVelocityPxPerSec = 0f
            }
            return scrollOffsetPx != prevOffset
        }

        if (isLatchedInteractive && !scrollerPort.isFinished) {
            val stillScrolling = scrollerPort.computeScrollOffset()
            scrollOffsetPx = if (m.maxScrollPx > 0f) {
                scrollerPort.currentY.toFloat().coerceIn(0f, m.maxScrollPx)
            } else {
                0f
            }
            return stillScrolling
        }

        return false
    }

    fun onLatchedTouch(
        action: Int,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
    ): LatchedSlidebarTouchOutcome {
        if (!rawX.isFinite() || !rawY.isFinite()) {
            return LatchedSlidebarTouchOutcome.None
        }
        val m = metrics
        val touchSlopPx = SlidebarGeometryMath.LATCHED_TOUCH_SLOP_DP * m.density
        val minFlingVelPx = SlidebarGeometryMath.MIN_FLING_VELOCITY_DP_PER_SEC * m.density
        val overscrollMaxPx = (SlidebarGeometryMath.OVERSCROLL_MAX_DISTANCE_DP * m.density).coerceAtLeast(1f)

        return when (action) {
            OverlayTouchListener.ACTION_DOWN -> {
                val insideCapsule = rawX in m.capsuleLeftPx..m.capsuleRightPx &&
                    rawY in m.capsuleTopPx..m.capsuleBottomPx
                if (!insideCapsule) {
                    latchedTouchActive = false
                    return LatchedSlidebarTouchOutcome.DismissOutside
                }
                scrollerPort.forceFinished(true)
                latchedTouchActive = true
                latchedDownX = rawX
                latchedDownY = rawY
                latchedLastMoveY = rawY
                latchedLastMoveTimeMs = eventTimeMs
                latchedVelocityY = 0f
                latchedDragDistancePx = 0f
                latchedIsDragging = false
                overscrollPx = 0f
                topOverscrollPull = 0f
                bottomOverscrollPull = 0f
                isHomeAnchorSelected = m.homeFooterHeightPx > 0f && rawY >= m.homeFooterTopPx
                LatchedSlidebarTouchOutcome.ScrollOrFlingUpdated
            }

            OverlayTouchListener.ACTION_MOVE -> {
                if (!latchedTouchActive) return LatchedSlidebarTouchOutcome.None
                val dy = rawY - latchedLastMoveY
                val dtMs = (eventTimeMs - latchedLastMoveTimeMs).coerceAtLeast(1L)
                if (dtMs > 0L) {
                    val instantVel = (dy / dtMs.toFloat()) * 1000f
                    latchedVelocityY = if (latchedVelocityY == 0f ||
                        (latchedVelocityY * instantVel < 0f) ||
                        dtMs > 100L
                    ) {
                        instantVel
                    } else {
                        latchedVelocityY * 0.45f + instantVel * 0.55f
                    }
                }
                latchedLastMoveY = rawY
                latchedLastMoveTimeMs = eventTimeMs
                latchedDragDistancePx += abs(dy)

                if (m.maxScrollPx > 0f && latchedDragDistancePx >= touchSlopPx) {
                    latchedIsDragging = true
                    isHomeAnchorSelected = false
                    val virtualNext = when {
                        overscrollPx < 0f -> overscrollPx - dy
                        overscrollPx > 0f -> m.maxScrollPx + overscrollPx - dy
                        else -> scrollOffsetPx - dy
                    }
                    when {
                        virtualNext < 0f -> {
                            scrollOffsetPx = 0f
                            overscrollPx = virtualNext.coerceAtLeast(-overscrollMaxPx)
                            topOverscrollPull = (-overscrollPx / overscrollMaxPx).coerceIn(0f, 1f)
                            bottomOverscrollPull = 0f
                        }
                        virtualNext > m.maxScrollPx -> {
                            scrollOffsetPx = m.maxScrollPx
                            overscrollPx = (virtualNext - m.maxScrollPx).coerceAtMost(overscrollMaxPx)
                            bottomOverscrollPull = (overscrollPx / overscrollMaxPx).coerceIn(0f, 1f)
                            topOverscrollPull = 0f
                        }
                        else -> {
                            scrollOffsetPx = virtualNext
                            overscrollPx = 0f
                            topOverscrollPull = 0f
                            bottomOverscrollPull = 0f
                        }
                    }
                    LatchedSlidebarTouchOutcome.ScrollOrFlingUpdated
                } else {
                    isHomeAnchorSelected = m.homeFooterHeightPx > 0f &&
                        rawY >= m.homeFooterTopPx &&
                        rawY <= m.capsuleBottomPx
                    LatchedSlidebarTouchOutcome.None
                }
            }

            OverlayTouchListener.ACTION_UP -> {
                if (!latchedTouchActive) return LatchedSlidebarTouchOutcome.None
                latchedTouchActive = false
                overscrollPx = 0f
                topOverscrollPull = 0f
                bottomOverscrollPull = 0f

                if (latchedIsDragging) {
                    latchedIsDragging = false
                    val freshVelocityY = if ((eventTimeMs - latchedLastMoveTimeMs) > 100L) 0f else latchedVelocityY
                    if (m.maxScrollPx > 0f && abs(freshVelocityY) >= minFlingVelPx) {
                        scrollerPort.startFling(
                            startY = scrollOffsetPx.roundToInt(),
                            velocityY = (-freshVelocityY).roundToInt(),
                            minY = 0,
                            maxY = m.maxScrollPx.roundToInt(),
                        )
                    }
                    return LatchedSlidebarTouchOutcome.ScrollOrFlingUpdated
                }

                val insideCapsule = rawX in m.capsuleLeftPx..m.capsuleRightPx &&
                    rawY in m.capsuleTopPx..m.capsuleBottomPx
                if (!insideCapsule) {
                    return LatchedSlidebarTouchOutcome.DismissOutside
                }
                if (m.homeFooterHeightPx > 0f && rawY >= m.homeFooterTopPx) {
                    isHomeAnchorSelected = true
                    return LatchedSlidebarTouchOutcome.CommitHome
                }
                val hit = hitTestContinuous(rawY)
                if (hit.selectedIndex >= 0) {
                    LatchedSlidebarTouchOutcome.CommitItem(hit.selectedIndex)
                } else {
                    LatchedSlidebarTouchOutcome.None
                }
            }

            OverlayTouchListener.ACTION_CANCEL -> {
                latchedTouchActive = false
                latchedIsDragging = false
                overscrollPx = 0f
                topOverscrollPull = 0f
                bottomOverscrollPull = 0f
                scrollerPort.forceFinished(true)
                LatchedSlidebarTouchOutcome.ScrollOrFlingUpdated
            }

            else -> LatchedSlidebarTouchOutcome.None
        }
    }

    fun snapshot(
        activeVerticalActionPreview: SlideVerticalAction,
        isForceCloseSupported: Boolean,
        slideCardBounds: SlideCardBounds = SlideCardBounds(),
        swipingItemIndex: Int = -1,
        swipingItemOffsetXPx: Float = 0f,
        swipingItemArmed: Boolean = false,
        popoverState: SlidebarPopoverState? = null,
        showQuickSearchButton: Boolean = false,
        isQuickSearchOpen: Boolean = false,
    ): SlidebarViewportSnapshot {
        val m = metrics
        val fadeRampPx = (SlidebarGeometryMath.FADE_RAMP_DP * m.density).coerceAtLeast(1f)
        val topFade = if (m.maxScrollPx > 0f) (scrollOffsetPx / fadeRampPx).coerceIn(0f, 1f) else 0f
        val bottomFade = if (m.maxScrollPx > 0f) ((m.maxScrollPx - scrollOffsetPx) / fadeRampPx).coerceIn(0f, 1f) else 0f
        return SlidebarViewportSnapshot(
            capsuleLeftPx = m.capsuleLeftPx,
            capsuleTopPx = m.capsuleTopPx,
            capsuleRightPx = m.capsuleRightPx,
            capsuleBottomPx = m.capsuleBottomPx,
            scrollOffsetPx = scrollOffsetPx,
            maxScrollPx = m.maxScrollPx,
            topFadeStrength = topFade,
            bottomFadeStrength = bottomFade,
            topOverscrollPull = topOverscrollPull,
            bottomOverscrollPull = bottomOverscrollPull,
            isHomeAnchorSelected = isHomeAnchorSelected,
            isLatchedInteractive = isLatchedInteractive,
            activeVerticalActionPreview = activeVerticalActionPreview,
            isForceCloseSupported = isForceCloseSupported,
            slideCardLeftPx = slideCardBounds.leftPx,
            slideCardTopPx = slideCardBounds.topPx,
            slideCardRightPx = slideCardBounds.rightPx,
            slideCardBottomPx = slideCardBounds.bottomPx,
            cycleHeightPx = 0f,
            isCircularCarousel = false,
            mruAnchorItemIndex = m.mruAnchorItemIndex,
            swipingItemIndex = swipingItemIndex,
            swipingItemOffsetXPx = swipingItemOffsetXPx,
            swipingItemArmed = swipingItemArmed,
            popoverState = popoverState,
            showQuickSearchButton = showQuickSearchButton,
            isQuickSearchOpen = isQuickSearchOpen,
        )
    }
}

data class DelegatedBackStepOutcome(
    val visualState: DelegatedBackVisualState = DelegatedBackVisualState(),
    val emitBackTick: Boolean = false,
    val commitBack: Boolean = false,
    val cancelled: Boolean = false,
    val inwardDeltaXPx: Float = 0f,
    val durationMs: Long = 0L,
)

/**
 * Pure JVM tracker for delegated Back edge gestures (EXTENDED_ABOVE_200DP),
 * driving an elastic 0..1 wave/arrow with hysteresis and LRA tick strictly prior to GLOBAL_ACTION_BACK.
 */
class DelegatedBackGestureTracker {
    private var isTracking: Boolean = false
    private var activeEdge: EdgeSide = EdgeSide.LEFT
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var downTimeMs: Long = 0L
    private var density: Float = 1f
    private var peakInwardDx: Float = 0f
    private var isArmed: Boolean = false
    private var tickEmittedInGesture: Boolean = false
    private var cancelledByDrift: Boolean = false

    fun onDown(
        edge: EdgeSide,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
        density: Float,
    ): DelegatedBackStepOutcome {
        if (!rawX.isFinite() || !rawY.isFinite()) {
            reset()
            return DelegatedBackStepOutcome(cancelled = true)
        }
        activeEdge = edge
        downRawX = rawX
        downRawY = rawY
        downTimeMs = eventTimeMs
        this.density = if (density.isFinite() && density > 0f) density else 1f
        peakInwardDx = 0f
        isArmed = false
        tickEmittedInGesture = false
        cancelledByDrift = false
        isTracking = true
        return DelegatedBackStepOutcome(
            visualState = DelegatedBackVisualState(
                isActive = true,
                edge = edge,
                anchorY = rawY,
                progress = 0f,
                isArmed = false,
            ),
        )
    }

    fun onMove(
        rawX: Float,
        rawY: Float,
    ): DelegatedBackStepOutcome {
        if (!isTracking || !rawX.isFinite() || !rawY.isFinite()) {
            return DelegatedBackStepOutcome()
        }
        if (cancelledByDrift) {
            return DelegatedBackStepOutcome(
                visualState = DelegatedBackVisualState(
                    isActive = false,
                    edge = activeEdge,
                    anchorY = downRawY,
                    progress = 0f,
                    isArmed = false,
                ),
            )
        }

        val inwardDx = if (activeEdge == EdgeSide.LEFT) rawX - downRawX else downRawX - rawX
        val absDy = abs(rawY - downRawY)
        peakInwardDx = maxOf(peakInwardDx, inwardDx)

        val slopPx = BACK_SLOP_DP * density
        val commitPx = BACK_COMMIT_DP * density
        val quickFlickMinPx = BACK_QUICK_FLICK_MIN_DP * density

        if (inwardDx < -slopPx ||
            (inwardDx < quickFlickMinPx && absDy > quickFlickMinPx * 1.5f && absDy > abs(inwardDx) * BACK_MAX_DRIFT_RATIO)
        ) {
            cancelledByDrift = true
            isArmed = false
            return DelegatedBackStepOutcome(
                visualState = DelegatedBackVisualState(
                    isActive = false,
                    edge = activeEdge,
                    anchorY = downRawY,
                    progress = 0f,
                    isArmed = false,
                ),
                cancelled = true,
                inwardDeltaXPx = inwardDx.coerceAtLeast(0f),
            )
        }

        val span = (commitPx - slopPx).coerceAtLeast(1f)
        val progress = ((inwardDx - slopPx) / span).coerceIn(0f, 1f)
        var emitTick = false

        if (progress >= 1.0f) {
            if (!isArmed && !tickEmittedInGesture) {
                emitTick = true
                tickEmittedInGesture = true
            }
            isArmed = true
        } else if (progress < BACK_DISARM_HYSTERESIS_PROGRESS) {
            isArmed = false
            tickEmittedInGesture = false
        }

        return DelegatedBackStepOutcome(
            visualState = DelegatedBackVisualState(
                isActive = true,
                edge = activeEdge,
                anchorY = downRawY,
                progress = progress,
                isArmed = isArmed,
            ),
            emitBackTick = emitTick,
            inwardDeltaXPx = inwardDx.coerceAtLeast(0f),
        )
    }

    fun onUp(
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
    ): DelegatedBackStepOutcome {
        if (!isTracking) {
            return DelegatedBackStepOutcome()
        }
        val safeRawX = if (rawX.isFinite()) rawX else downRawX
        val inwardDx = if (activeEdge == EdgeSide.LEFT) safeRawX - downRawX else downRawX - safeRawX
        val durationMs = (eventTimeMs - downTimeMs).coerceAtLeast(0L)
        val slopPx = BACK_SLOP_DP * density
        val quickFlickMinPx = BACK_QUICK_FLICK_MIN_DP * density

        val quickFlickValid = !cancelledByDrift &&
            inwardDx >= quickFlickMinPx &&
            durationMs <= BACK_QUICK_FLICK_MAX_MS &&
            inwardDx >= peakInwardDx - slopPx
        val commit = !cancelledByDrift && (isArmed || quickFlickValid)
        val emitTickBeforeCommit = commit && !tickEmittedInGesture
        val edge = activeEdge
        val anchorY = downRawY
        reset()

        return DelegatedBackStepOutcome(
            visualState = DelegatedBackVisualState(
                isActive = false,
                edge = edge,
                anchorY = anchorY,
                progress = 0f,
                isArmed = false,
            ),
            emitBackTick = emitTickBeforeCommit,
            commitBack = commit,
            cancelled = !commit,
            inwardDeltaXPx = inwardDx.coerceAtLeast(0f),
            durationMs = durationMs,
        )
    }

    fun onCancel(): DelegatedBackStepOutcome {
        if (!isTracking) return DelegatedBackStepOutcome()
        val edge = activeEdge
        val anchorY = downRawY
        reset()
        return DelegatedBackStepOutcome(
            visualState = DelegatedBackVisualState(
                isActive = false,
                edge = edge,
                anchorY = anchorY,
                progress = 0f,
                isArmed = false,
            ),
            cancelled = true,
        )
    }

    fun reset() {
        isTracking = false
        peakInwardDx = 0f
        isArmed = false
        tickEmittedInGesture = false
        cancelledByDrift = false
    }

    companion object {
        const val BACK_SLOP_DP: Float = 8f
        const val BACK_COMMIT_DP: Float = 48f
        const val BACK_QUICK_FLICK_MIN_DP: Float = 16f
        const val BACK_QUICK_FLICK_MAX_MS: Long = 160L
        const val BACK_DISARM_HYSTERESIS_PROGRESS: Float = 0.72f
        const val BACK_MAX_DRIFT_RATIO: Float = 1.35f
    }
}

enum class TelemetryCounterKind {
    QUICK_FLIP,
    SLIDE,
    SLIDEBAR,
    CLOSE_ATTEMPT,
    LIVE_SWITCH,
    LIVE_ROLLBACK,
    DIAGONAL_BACK,
    DIAGONAL_BACK_CANCEL,
}

data class GestureDownTracePayload(
    val edge: EdgeSide,
    val role: EdgeRole,
    val tier1Foreground: String?,
    val tier2ShizukuTopTask: String?,
    val snapshotForeground: String?,
    val effectiveForeground: String?,
    val originIsHome: Boolean,
    val quickSwitchIsStale: Boolean,
    val top4Items: List<String>,
    val selectedIndex: Int,
    val offeredPackage: String?,
)

sealed interface GestureEndTraceOutcome {
    fun formatToken(): String

    data class Commit(val packageName: String) : GestureEndTraceOutcome {
        override fun formatToken(): String = "COMMIT($packageName)"
    }

    data class QuickFlip(val packageName: String) : GestureEndTraceOutcome {
        override fun formatToken(): String = "QUICK_FLIP($packageName)"
    }

    data object Cancel : GestureEndTraceOutcome {
        override fun formatToken(): String = "CANCEL"
    }

    data object DismissOutside : GestureEndTraceOutcome {
        override fun formatToken(): String = "DISMISS_OUTSIDE"
    }

    data class CloseApp(val packageName: String) : GestureEndTraceOutcome {
        override fun formatToken(): String = "CLOSE_APP($packageName)"
    }

    data class GlobalAction(val action: SystemGlobalAction) : GestureEndTraceOutcome {
        override fun formatToken(): String = "GLOBAL_ACTION(${action.name})"
    }
}

interface SwitcherGestureTraceSink {
    val isEnabled: Boolean

    fun onGestureDown(payload: GestureDownTracePayload)

    fun onGestureEnd(
        edge: EdgeSide,
        role: EdgeRole,
        outcome: GestureEndTraceOutcome,
    )
}

private fun SwitcherItemModel.traceTargetToken(): String {
    val primary = primaryProfileKey.toDiagnosticToken()
    val secondary = secondaryProfileKey?.toDiagnosticToken()
    return if (secondary != null) "$primary+$secondary" else primary
}

/**
 * Pure JVM deterministic gesture state machine for Switcher edge gestures:
 * IDLE -> EDGE_TRACKING -> SLIDE_ACTIVE <-> SHUFFLE_BUMP -> EDGE_DWELL -> SLIDEBAR_OPEN -> COMMIT / CANCEL.
 */
class SwitcherStateMachine(
    private val clock: SwitcherClock,
    private val timerScheduler: GestureTimerScheduler,
    private val frameClockDriver: FrameClockDriver,
    private val hapticPerformer: HapticCuePerformer,
    private val scrollerPort: ScrollerPhysicsPort,
    private val ownPackageName: String = "com.switchr.app",
    private val liveForegroundPackageProvider: () -> String? = { null },
    private val isForceCloseSupported: () -> Boolean = { false },
    private val onRenderStateChanged: (SwitcherRenderState, SlidebarViewportSnapshot) -> Unit = { _, _ -> },
    private val onQuickFlipFeedback: (EdgeSide, SwitcherItemModel) -> Unit = { _, _ -> },
    private val onCommitAction: (SwitcherCommitAction) -> Unit = {},
    private val onCancelRollback: (originForegroundPackage: String?, originIsHome: Boolean, hadLiveSwitch: Boolean) -> Unit = { _, _, _ -> },
    private val onLiveSwitchTrigger: (SwitcherItemModel) -> Boolean = { false },
    private val onTelemetryChanged: (
        phase: SwitcherGesturePhase,
        mode: SwitcherMode,
        isLatched: Boolean,
        counterKind: TelemetryCounterKind?,
    ) -> Unit = { _, _, _, _ -> },
    private val debugTier1Provider: () -> String? = { null },
    private val debugTier2Provider: () -> String? = { null },
    private val gestureTraceSink: SwitcherGestureTraceSink? = null,
    private val liveOriginIsHomeProvider: () -> Boolean = { false },
    private val liveForegroundAppProvider: (() -> AppProfileKey?)? = null,
    private val onCancelRollbackApp: ((originForegroundApp: AppProfileKey?, originIsHome: Boolean, hadLiveSwitch: Boolean) -> Unit)? = null,
    private val onCloseUnsupportedFeedback: (EdgeSide, SwitcherItemModel) -> Unit = { _, _ -> },
    private val liveVisibleForegroundAppsProvider: (() -> Set<AppProfileKey>)? = null,
    private val onDelegatedBackVisualChanged: (DelegatedBackVisualState, Float?) -> Unit = { _, _ -> },
    private val liveOriginIsUnresolvedExternalAppProvider: () -> Boolean = { false },
) {
    private enum class LatchedPointerMode {
        NONE,
        UNDECIDED,
        SCROLL_Y,
        SWIPE_X,
        QUICK_SEARCH_HEADER,
        POPOVER_ACTIVE,
    }

    private val slidebarScrollEngine = SlidebarScrollEngine(scrollerPort)
    private val morphSpring = SpringValue1D(
        initialValue = 0f,
        stiffness = SpringValue1D.STIFFNESS_MORPH,
        dampingRatio = SpringValue1D.DAMPING_CRITICAL,
    )
    private val closeSpring = SpringValue1D(
        initialValue = 0f,
        stiffness = SpringValue1D.STIFFNESS_MORPH,
        dampingRatio = SpringValue1D.DAMPING_CRITICAL,
    )
    private val swipeReturnSpring = SpringValue1D(
        initialValue = 0f,
        stiffness = SpringValue1D.STIFFNESS_MORPH,
        dampingRatio = SpringValue1D.DAMPING_CRITICAL,
    )

    var phase: SwitcherGesturePhase = SwitcherGesturePhase.IDLE
        private set

    var mode: SwitcherMode = SwitcherMode.HIDDEN
        private set

    var selectedIndex: Int = -1
        private set

    var gestureItems: List<SwitcherItemModel> = emptyList()
        private set

    val isLatchedInteractive: Boolean
        get() = slidebarScrollEngine.isLatchedInteractive

    val isGestureActive: Boolean
        get() = phase != SwitcherGesturePhase.IDLE

    private var activeConfig: SwitcherConfig = SwitcherConfig()
    private var activeEdge: EdgeSide = EdgeSide.LEFT
    private var activeRole: EdgeRole = EdgeRole.SLIDE
    private var screenBounds: ScreenRect = ScreenRect.EMPTY
    private var density: Float = 1f
    private var horizontalZones: SlideHorizontalZones = SlideHorizontalZones()

    private var originForegroundPackage: String? = null
    private var originForegroundApp: AppProfileKey? = null
    private var originVisibleSplitApps: Set<AppProfileKey> = emptySet()
    private var originIsHome: Boolean = false

    val activeOriginForegroundApp: AppProfileKey?
        get() = originForegroundApp?.takeIf { !originIsHome }
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var downTimeMs: Long = 0L
    private var lastRawX: Float = 0f
    private var lastRawY: Float = 0f
    private var dwellAnchorX: Float = 0f
    private var dwellAnchorY: Float = 0f
    private var slidebarAnchorRawY: Float = Float.NaN

    private var cachedTanDiagonalMinAngle: Float =
        tan(Math.toRadians(SwitcherConfig.DEFAULT_DIAGONAL_MIN_ANGLE_DEG.toDouble())).toFloat()
    private var cachedTanDiagonalDisambigLow: Float =
        tan(
            Math.toRadians(
                (SwitcherConfig.DEFAULT_DIAGONAL_MIN_ANGLE_DEG - DIAGONAL_DISAMBIG_BAND_DEG).toDouble(),
            ),
        ).toFloat()
    private var isDiagonalBackTracking: Boolean = false
    private var isDiagonalBackArmed: Boolean = false
    private var diagonalTickEmitted: Boolean = false
    private var diagonalCancelledByReverse: Boolean = false
    private var diagonalDisarmedByHysteresis: Boolean = false
    private var horizontalTrackingLocked: Boolean = false
    private var quickFlipHoldScheduled: Boolean = false
    private var peakDiagonalDistPx: Float = 0f
    private var lastDiagonalBackProgress: Float = 0f
    private var ignoreRemainingEdgeTouchStream: Boolean = false

    val isIgnoringRemainingEdgeTouchStream: Boolean
        get() = ignoreRemainingEdgeTouchStream

    private var shuffleCount: Int = 0
    private var peakInwardDx: Float = 0f
    private var hasClearedOriginLimit: Boolean = false
    private var isPinnedAtOriginLimit: Boolean = false
    private var wallContactRearmed: Boolean = false
    private var pendingShuffleOnDetach: Boolean = false
    private var wasInCloseRamp: Boolean = false
    private var closeThresholdArmed: Boolean = false
    private var closeHapticFired: Boolean = false
    private var armedVerticalAction: SlideVerticalAction = SlideVerticalAction.NONE
    private var verticalHapticArmedUp: Boolean = false
    private var verticalHapticArmedDown: Boolean = false
    private var verticalAnchorY: Float = 0f
    private var swipeUpArmed: Boolean = false
    private var swipeDownArmed: Boolean = false
    private var verticalGuardOriginY: Float = 0f
    private var verticalDownOriginGuarded: Boolean = false

    private var hasExecutedLiveSwitch: Boolean = false
    private var lastLiveSwitchedApp: AppProfileKey? = null
    private var hasScrubbedInSlidebar: Boolean = false
    private var searchHeaderHighlighted: Boolean = false
    private var latchedPointerMode: LatchedPointerMode = LatchedPointerMode.NONE
    private var downHitIndex: Int = -1
    private var downHitIdentity: SwitcherItemIdentityKey? = null
    private var downHitRawX: Float = 0f
    private var downHitRawY: Float = 0f
    private var swipingItemIndex: Int = -1
    private var swipingItemIdentity: SwitcherItemIdentityKey? = null
    private var swipingItemOffsetXPx: Float = 0f
    private var swipingItemArmed: Boolean = false
    private var swipeReturning: Boolean = false
    var popoverState: SlidebarPopoverState? = null
        private set
    private var popoverDownAction: SlidebarPopoverAction? = null
    private var popoverDownInside: Boolean = false
    private var popoverOpenedDuringCurrentTouch: Boolean = false
    var isQuickSearchOpen: Boolean = false
        private set

    private var ownFrameClockActive: Boolean = false
    private var lastFrameTimeNanos: Long = 0L
    private val frameTickCallback = FrameTickCallback { frameTimeNanos ->
        handleFrameTick(frameTimeNanos)
    }

    fun onEdgeTouchDown(
        edge: EdgeSide,
        role: EdgeRole,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
        screenBounds: ScreenRect,
        density: Float,
        mruSnapshot: MruRuntimeSnapshot,
        homePackages: Set<String>,
        config: SwitcherConfig,
    ) {
        ignoreRemainingEdgeTouchStream = false
        if (role == EdgeRole.DISABLED ||
            screenBounds.width < 2 ||
            screenBounds.height < 2 ||
            !rawX.isFinite() ||
            !rawY.isFinite()
        ) {
            return
        }

        if (phase != SwitcherGesturePhase.IDLE) {
            cancelActiveGesture(
                counter = null,
                endOutcome = GestureEndTraceOutcome.Cancel,
                animateBackArrowReturn = false,
            )
        }

        activeConfig = config
        updateDiagonalTanCache()
        activeEdge = edge
        activeRole = role
        this.screenBounds = screenBounds
        this.density = if (density.isFinite() && density > 0f) density else 1f
        horizontalZones = SlideCardGeometryMath.computeHorizontalZones(
            screenBounds = screenBounds,
            density = this.density,
            cardScale = config.slideCardScale,
        )

        val rawLiveApp = liveForegroundAppProvider?.invoke()
            ?: liveForegroundPackageProvider()?.trim()?.takeIf {
                it.isNotEmpty() && !it.contains('@') && it.none(Char::isWhitespace)
            }?.let { AppProfileKey(it, AppProfileKey.PERSONAL_USER_ID) }
        val confirmedLiveHome = rawLiveApp == null && liveOriginIsHomeProvider()
        val confirmedLiveUnknownExternal = rawLiveApp == null &&
            !confirmedLiveHome &&
            liveOriginIsUnresolvedExternalAppProvider()
        val snapshotApp = mruSnapshot.currentExternalForegroundApp
        val snapshotIsWebApk = snapshotApp != null &&
            WebApkIdentityResolver.isWebApkPackage(snapshotApp.packageName)
        val snapshotFg = snapshotApp?.packageName
        val effectiveApp = when {
            confirmedLiveHome -> null
            confirmedLiveUnknownExternal -> if (snapshotIsWebApk) snapshotApp else null
            else -> rawLiveApp ?: snapshotApp
        }
        val effectiveFg = effectiveApp?.packageName
        val effectiveIsHome = confirmedLiveHome ||
            (effectiveFg != null && (effectiveFg == ownPackageName || effectiveFg in homePackages))
        val snapshotVisibleSplitApps = mruSnapshot.visibleSplitForegroundApps
        val rawLiveVisibleSplitApps = if (effectiveIsHome) {
            emptySet()
        } else if (liveVisibleForegroundAppsProvider != null) {
            liveVisibleForegroundAppsProvider.invoke()
        } else {
            snapshotVisibleSplitApps
        }
        val effectiveVisibleSplitApps = if (effectiveIsHome || rawLiveVisibleSplitApps.size < 2) {
            emptySet()
        } else if (effectiveApp != null && effectiveApp !in rawLiveVisibleSplitApps) {
            val combined = LinkedHashSet<AppProfileKey>(1 + rawLiveVisibleSplitApps.size)
            combined.add(effectiveApp)
            combined.addAll(rawLiveVisibleSplitApps)
            java.util.Collections.unmodifiableSet(combined)
        } else {
            rawLiveVisibleSplitApps
        }
        val newestChrono = mruSnapshot.mruHistory.firstOrNull()
        val chronoOrder = mruSnapshot.mruHistory.map { it.profileKey }
        val reconciledItems = MruListCombiner.reconcileItemsForLiveForeground(
            snapshotItems = mruSnapshot.itemsForEdge(edge),
            snapshotForegroundPackage = snapshotFg,
            mostRecentChronologicalPackage = newestChrono?.packageName,
            effectiveForegroundPackage = effectiveFg,
            ownPackageName = ownPackageName,
            homePackages = homePackages,
            snapshotForegroundUserId = snapshotApp?.userId ?: AppProfileKey.PERSONAL_USER_ID,
            mostRecentChronologicalUserId = newestChrono?.userId ?: AppProfileKey.PERSONAL_USER_ID,
            effectiveForegroundUserId = effectiveApp?.userId ?: AppProfileKey.PERSONAL_USER_ID,
            additionalVisibleForegroundApps = effectiveVisibleSplitApps,
            chronologicalMruOrder = chronoOrder,
            snapshotAdditionalVisibleApps = snapshotVisibleSplitApps,
        )
        gestureItems = reconciledItems
        originForegroundApp = effectiveApp
        originForegroundPackage = effectiveFg
        originVisibleSplitApps = effectiveVisibleSplitApps
        originIsHome = effectiveIsHome
        val quickSwitchIsStale = confirmedLiveHome ||
            (confirmedLiveUnknownExternal && effectiveApp != snapshotApp) ||
            (rawLiveApp != null && rawLiveApp != snapshotApp) ||
            (effectiveVisibleSplitApps != snapshotVisibleSplitApps)
        val effectiveQuickSwitchTarget = if (quickSwitchIsStale) {
            val liveTargetKey = MruListCombiner.resolveLiveQuickSwitchTargetKey(
                mruEntries = mruSnapshot.mruHistory,
                effectiveForegroundPackage = if (originIsHome) null else effectiveFg,
                blacklistedPackages = mruSnapshot.blacklistedPackages,
                ownPackageName = ownPackageName,
                homePackages = homePackages,
                effectiveForegroundUserId = effectiveApp?.userId ?: AppProfileKey.PERSONAL_USER_ID,
                additionalVisibleForegroundApps = effectiveVisibleSplitApps,
            )
            if (liveTargetKey != null) {
                reconciledItems.firstOrNull { !it.isAppPair && it.primaryProfileKey == liveTargetKey }
            } else {
                null
            }
        } else {
            mruSnapshot.quickSwitchTarget
        }
        selectedIndex = resolveInitialSelectedIndex(
            items = reconciledItems,
            originForegroundPackage = originForegroundPackage,
            quickSwitchTarget = effectiveQuickSwitchTarget,
            originIsHome = originIsHome,
            originForegroundUserId = effectiveApp?.userId ?: AppProfileKey.PERSONAL_USER_ID,
            visibleForegroundApps = effectiveVisibleSplitApps,
        )

        val sink = gestureTraceSink
        if (config.debugTracingEnabled && sink != null && sink.isEnabled) {
            val topLimit = minOf(4, reconciledItems.size)
            val top4 = ArrayList<String>(topLimit)
            for (i in 0 until topLimit) {
                val entryItem = reconciledItems[i]
                val prefix = if (entryItem.isPinned) "pin:" else "mru:"
                top4.add(prefix + entryItem.traceTargetToken())
            }
            sink.onGestureDown(
                GestureDownTracePayload(
                    edge = edge,
                    role = role,
                    tier1Foreground = debugTier1Provider(),
                    tier2ShizukuTopTask = debugTier2Provider(),
                    snapshotForeground = snapshotApp?.toDiagnosticToken(),
                    effectiveForeground = effectiveApp?.toDiagnosticToken(),
                    originIsHome = originIsHome,
                    quickSwitchIsStale = quickSwitchIsStale,
                    top4Items = top4,
                    selectedIndex = selectedIndex,
                    offeredPackage = reconciledItems.getOrNull(selectedIndex)?.traceTargetToken(),
                ),
            )
        }

        downRawX = rawX
        downRawY = rawY
        downTimeMs = eventTimeMs
        lastRawX = rawX
        lastRawY = rawY
        dwellAnchorX = rawX
        dwellAnchorY = rawY
        slidebarAnchorRawY = Float.NaN

        isDiagonalBackTracking = false
        isDiagonalBackArmed = false
        diagonalTickEmitted = false
        diagonalCancelledByReverse = false
        diagonalDisarmedByHysteresis = false
        horizontalTrackingLocked = false
        quickFlipHoldScheduled = false
        peakDiagonalDistPx = 0f
        lastDiagonalBackProgress = 0f
        shuffleCount = 0
        peakInwardDx = 0f
        hasClearedOriginLimit = false
        isPinnedAtOriginLimit = false
        wallContactRearmed = false
        pendingShuffleOnDetach = false
        wasInCloseRamp = false
        closeThresholdArmed = false
        closeHapticFired = false
        armedVerticalAction = SlideVerticalAction.NONE
        reanchorVerticalAxis(rawY)
        hasExecutedLiveSwitch = false
        lastLiveSwitchedApp = null
        hasScrubbedInSlidebar = false

        morphSpring.snapTo(0f)
        closeSpring.snapTo(0f)
        slidebarScrollEngine.reset()

        phase = SwitcherGesturePhase.EDGE_TRACKING
        mode = SwitcherMode.HIDDEN
        onTelemetryChanged(phase, mode, false, null)
    }

    fun onEdgeTouchMove(
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
    ) {
        if (ignoreRemainingEdgeTouchStream) return
        if (!rawX.isFinite() || !rawY.isFinite()) return
        if (phase == SwitcherGesturePhase.IDLE ||
            phase == SwitcherGesturePhase.COMMIT ||
            phase == SwitcherGesturePhase.CANCEL
        ) {
            return
        }
        if (phase == SwitcherGesturePhase.SLIDEBAR_OPEN && slidebarScrollEngine.isLatchedInteractive) {
            return
        }

        lastRawX = rawX
        lastRawY = rawY
        val inwardDx = computeInwardDx(rawX)
        val inwardFromEdge = computeInwardFromEdge(rawX)
        val dy = rawY - downRawY
        val absDy = abs(dy)
        peakInwardDx = maxOf(peakInwardDx, inwardDx)

        when (phase) {
            SwitcherGesturePhase.EDGE_TRACKING -> {
                if (isDiagonalBackTracking) {
                    updateDiagonalBackTrackingMove(inwardDx = inwardDx, rawY = rawY)
                    return
                }

                val activationPx = dpToPx(ACTIVATION_THRESHOLD_DP)
                if (inwardDx < -activationPx * 0.5f) {
                    cancelActiveGesture(counter = null)
                    return
                }

                val diagonalEligible = isDiagonalDownEligible()
                val driftRatioLimit = if (diagonalEligible && dy >= 0f && horizontalTrackingLocked) {
                    maxOf(MAX_DRIFT_RATIO, cachedTanDiagonalMinAngle)
                } else {
                    MAX_DRIFT_RATIO
                }
                if ((dy < 0f || !diagonalEligible || horizontalTrackingLocked) &&
                    absDy > activationPx * 1.5f &&
                    absDy > abs(inwardDx) * driftRatioLimit
                ) {
                    cancelActiveGesture(counter = null)
                    return
                }
                if (!diagonalEligible || horizontalTrackingLocked) {
                    handleHorizontalEdgeTrackingMove(inwardDx, rawX, rawY, eventTimeMs)
                    return
                }

                val rSquared = inwardDx * inwardDx + dy * dy
                val classifyR = dpToPx(DIAGONAL_CLASSIFY_RADIUS_DP)
                val disambigR = dpToPx(DIAGONAL_DISAMBIG_RADIUS_DP)
                if (dy > dpToPx(2f)) {
                    if (rSquared < classifyR * classifyR) {
                        if (inwardDx >= activationPx) {
                            scheduleQuickFlipHoldOnce(
                                maxOf(downTimeMs + QUICK_FLIP_MAX_DURATION_MS + 1L, eventTimeMs + 32L),
                            )
                        }
                        return
                    }
                    if (inwardDx <= 0f || inwardDx < dy * COT_MAX_ANGLE_82_DEG) {
                        cancelActiveGesture(counter = null)
                        return
                    }
                    if (inwardDx < dpToPx(DIAGONAL_MIN_INWARD_DX_DP)) {
                        return
                    }
                    if (dy >= inwardDx * cachedTanDiagonalMinAngle) {
                        isDiagonalBackTracking = true
                        quickFlipHoldScheduled = false
                        timerScheduler.cancel(TimerToken.QUICK_FLIP_HOLD)
                        updateDiagonalBackTrackingMove(inwardDx = inwardDx, rawY = rawY)
                        return
                    }
                    if (dy >= inwardDx * cachedTanDiagonalDisambigLow && rSquared < disambigR * disambigR) {
                        if (inwardDx >= activationPx) {
                            scheduleQuickFlipHoldOnce(
                                maxOf(downTimeMs + QUICK_FLIP_MAX_DURATION_MS + 1L, eventTimeMs + 32L),
                            )
                        }
                        return
                    }
                    horizontalTrackingLocked = true
                    handleHorizontalEdgeTrackingMove(inwardDx, rawX, rawY, eventTimeMs)
                    return
                } else {
                    if (rSquared >= disambigR * disambigR) {
                        horizontalTrackingLocked = true
                    }
                    handleHorizontalEdgeTrackingMove(inwardDx, rawX, rawY, eventTimeMs)
                    return
                }
            }

            SwitcherGesturePhase.SLIDE_ACTIVE,
            SwitcherGesturePhase.SHUFFLE_BUMP,
            SwitcherGesturePhase.EDGE_DWELL,
            -> {
                val zones = horizontalZones
                val isAtOriginLimit = inwardFromEdge <= zones.originLimitInwardPx

                if (hasClearedOriginLimit && isAtOriginLimit) {
                    if (wallContactRearmed) {
                        wallContactRearmed = false
                        pendingShuffleOnDetach = true
                    }

                    if (!isPinnedAtOriginLimit) {
                        isPinnedAtOriginLimit = true
                        timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
                        armedVerticalAction = SlideVerticalAction.NONE
                        closeThresholdArmed = false
                        closeHapticFired = false
                        closeSpring.snapTo(0f)
                        wasInCloseRamp = false
                        morphSpring.snapTo(0f)
                        if (phase == SwitcherGesturePhase.SHUFFLE_BUMP) {
                            phase = SwitcherGesturePhase.SLIDE_ACTIVE
                            mode = SwitcherMode.SLIDE
                        }
                        dwellAnchorX = rawX
                        dwellAnchorY = rawY
                        reanchorVerticalAxis(rawY)
                        scheduleDwellTimers(eventTimeMs)
                    } else {
                        val dwellSlopPx = dpToPx(DWELL_MOVEMENT_SLOP_DP)
                        if (abs(rawY - dwellAnchorY) > dwellSlopPx) {
                            dwellAnchorY = rawY
                            if (phase == SwitcherGesturePhase.EDGE_DWELL) {
                                phase = SwitcherGesturePhase.SLIDE_ACTIVE
                                mode = SwitcherMode.SLIDE
                                morphSpring.snapTo(0f)
                                if (!closeSpring.isActive && !slidebarScrollEngine.hasActiveAnimation) {
                                    stopFrameClock()
                                }
                            } else if (phase == SwitcherGesturePhase.SHUFFLE_BUMP) {
                                phase = SwitcherGesturePhase.SLIDE_ACTIVE
                            }
                            scheduleDwellTimers(eventTimeMs)
                        }
                    }
                    publishRenderAndTelemetry(counter = null)
                    return
                }

                var justLeftOriginPin = false
                var justTriggeredDetachShuffle = false
                if (isPinnedAtOriginLimit && !isAtOriginLimit) {
                    isPinnedAtOriginLimit = false
                    justLeftOriginPin = true
                    timerScheduler.cancel(TimerToken.EDGE_DWELL_START)
                    timerScheduler.cancel(TimerToken.EDGE_DWELL_COMPLETE)
                    reanchorVerticalAxis(rawY)
                    if (phase == SwitcherGesturePhase.EDGE_DWELL || morphSpring.value > 0f || morphSpring.isActive) {
                        phase = SwitcherGesturePhase.SLIDE_ACTIVE
                        mode = SwitcherMode.SLIDE
                        morphSpring.snapTo(0f)
                        if (!closeSpring.isActive && !slidebarScrollEngine.hasActiveAnimation) {
                            stopFrameClock()
                        }
                    } else if (phase == SwitcherGesturePhase.SHUFFLE_BUMP) {
                        phase = SwitcherGesturePhase.SLIDE_ACTIVE
                    }
                } else if (phase == SwitcherGesturePhase.SHUFFLE_BUMP && !isAtOriginLimit) {
                    phase = SwitcherGesturePhase.SLIDE_ACTIVE
                }

                // 2C Opposite-edge close ramp: 48 dp ramp before card opposite clamp limit
                val closeSpan = (zones.oppositeLimitInwardPx - zones.closeRampStartPx).coerceAtLeast(1f)
                val closeTarget = ((inwardFromEdge - zones.closeRampStartPx) / closeSpan).coerceIn(0f, 1f)

                if (closeTarget > 0f) {
                    if (!hasClearedOriginLimit && inwardFromEdge >= zones.originDetachPx) {
                        hasClearedOriginLimit = true
                    }
                    wasInCloseRamp = true
                    wallContactRearmed = false
                    pendingShuffleOnDetach = false
                    armedVerticalAction = SlideVerticalAction.NONE
                    reanchorVerticalAxis(rawY)
                    timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
                    closeSpring.snapTo(closeTarget)
                    if (inwardFromEdge >= zones.oppositeLimitInwardPx) {
                        closeThresholdArmed = true
                        if (!closeHapticFired) {
                            closeHapticFired = true
                            hapticPerformer.performHaptic(SwitcherHapticCue.CLOSE_THRESHOLD_THUD)
                        }
                    } else if (inwardFromEdge < zones.closeDisarmPx) {
                        closeThresholdArmed = false
                        closeHapticFired = false
                    }
                    publishRenderAndTelemetry(counter = null)
                    return
                }

                closeThresholdArmed = false
                closeHapticFired = false
                closeSpring.snapTo(0f)
                val retreatedFromCloseRamp = wasInCloseRamp
                if (wasInCloseRamp) {
                    wasInCloseRamp = false
                }

                if (pendingShuffleOnDetach) {
                    pendingShuffleOnDetach = false
                    shuffleCount++
                    if (gestureItems.isNotEmpty()) {
                        selectedIndex = (selectedIndex + 1) % gestureItems.size
                    }
                    phase = SwitcherGesturePhase.SHUFFLE_BUMP
                    mode = SwitcherMode.SLIDE
                    hapticPerformer.performHaptic(SwitcherHapticCue.SHUFFLE_LOW_TICK)
                    justTriggeredDetachShuffle = true
                }

                if (inwardFromEdge >= zones.originDetachPx) {
                    hasClearedOriginLimit = true
                    wallContactRearmed = true
                }

                // Relative ΔY Swipe Up (default 96 dp, 16 dp disarm hysteresis) and 1/5 bottom Swipe Down.
                syncVerticalActionForMove(
                    rawY = rawY,
                    eventTimeMs = eventTimeMs,
                    forceLiveSwitchReschedule = justLeftOriginPin || retreatedFromCloseRamp || justTriggeredDetachShuffle,
                )

                publishRenderAndTelemetry(counter = null)
            }

            SwitcherGesturePhase.SLIDEBAR_OPEN -> {
                val scrubSlopPx = dpToPx(SLIDEBAR_SCRUB_SLOP_DP)
                if (!hasScrubbedInSlidebar) {
                    val anchorY = if (slidebarAnchorRawY.isFinite()) slidebarAnchorRawY else downRawY
                    if (abs(rawY - anchorY) < scrubSlopPx) {
                        slidebarScrollEngine.stopAutoScroll()
                        if (!morphSpring.isActive &&
                            !closeSpring.isActive &&
                            !swipeReturning &&
                            !slidebarScrollEngine.hasActiveAnimation
                        ) {
                            stopFrameClock()
                        }
                        publishRenderAndTelemetry(counter = null)
                        return
                    }
                    hasScrubbedInSlidebar = true
                }
                val prevIndex = selectedIndex
                val prevHome = slidebarScrollEngine.isHomeAnchorSelected
                val hitQuickSearch = activeConfig.slidebarQuickSearchEnabled &&
                    slidebarScrollEngine.isQuickSearchHeaderHit(rawY)
                if (hitQuickSearch) {
                    searchHeaderHighlighted = true
                    selectedIndex = -1
                    timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
                    slidebarScrollEngine.stopAutoScroll()
                } else {
                    searchHeaderHighlighted = false
                    val hit = slidebarScrollEngine.hitTestContinuous(rawY)
                    selectedIndex = hit.selectedIndex
                    if (selectedIndex != prevIndex || hit.isHomeAnchorSelected != prevHome) {
                        hapticPerformer.performHaptic(SwitcherHapticCue.SLIDEBAR_ITEM_TICK)
                        scheduleLiveSwitchIfEligible(eventTimeMs)
                    }
                    slidebarScrollEngine.updateAutoScrollVelocity(rawY)
                }
                if (slidebarScrollEngine.autoScrollVelocityPxPerSec != 0f) {
                    ensureFrameClockRunning()
                } else if (!morphSpring.isActive &&
                    !closeSpring.isActive &&
                    !swipeReturning &&
                    !slidebarScrollEngine.hasActiveAnimation
                ) {
                    stopFrameClock()
                }
                publishRenderAndTelemetry(counter = null)
            }

            SwitcherGesturePhase.IDLE,
            SwitcherGesturePhase.COMMIT,
            SwitcherGesturePhase.CANCEL,
            -> Unit
        }
    }

    fun onEdgeTouchUp(
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
    ) {
        if (ignoreRemainingEdgeTouchStream) {
            ignoreRemainingEdgeTouchStream = false
            return
        }
        if (phase == SwitcherGesturePhase.IDLE ||
            phase == SwitcherGesturePhase.COMMIT ||
            phase == SwitcherGesturePhase.CANCEL
        ) {
            return
        }
        if (phase == SwitcherGesturePhase.SLIDEBAR_OPEN && slidebarScrollEngine.isLatchedInteractive) {
            return
        }

        val safeRawX = if (rawX.isFinite()) rawX else lastRawX
        val safeRawY = if (rawY.isFinite()) rawY else lastRawY
        lastRawX = safeRawX
        lastRawY = safeRawY

        when (phase) {
            SwitcherGesturePhase.EDGE_TRACKING -> {
                val inwardDx = computeInwardDx(safeRawX)
                val dy = safeRawY - downRawY
                val posInward = inwardDx.coerceAtLeast(0f)
                val posDy = dy.coerceAtLeast(0f)
                val diagDistPx = hypot(posInward, posDy)
                val durationMs = (eventTimeMs - downTimeMs).coerceAtLeast(0L)
                val diagonalEligible = isDiagonalDownEligible()
                val inEligibleDiagonalSectorOnUp = diagonalEligible &&
                    !horizontalTrackingLocked &&
                    inwardDx >= maxOf(dpToPx(DIAGONAL_MIN_INWARD_DX_DP), posDy * COT_MAX_ANGLE_82_DEG) &&
                    posDy >= posInward * cachedTanDiagonalMinAngle

                if (isDiagonalBackTracking || inEligibleDiagonalSectorOnUp) {
                    val effectivePeakDiagPx = maxOf(peakDiagonalDistPx, diagDistPx)
                    val quickDiagonalFlickValid = !diagonalCancelledByReverse &&
                        !diagonalDisarmedByHysteresis &&
                        inwardDx >= maxOf(dpToPx(DIAGONAL_MIN_INWARD_DX_DP), posDy * COT_MAX_ANGLE_82_DEG) &&
                        (posDy >= posInward * cachedTanDiagonalMinAngle ||
                            (isDiagonalBackTracking &&
                                safeRawY >= screenBounds.bottom - dpToPx(DIAGONAL_BOTTOM_CHIN_SLIDE_BAND_DP))) &&
                        diagDistPx >= dpToPx(DIAGONAL_QUICK_FLICK_MIN_DP) &&
                        durationMs <= DIAGONAL_QUICK_FLICK_MAX_MS &&
                        diagDistPx >= effectivePeakDiagPx - dpToPx(8f)
                    val shouldCommitDiagonal = !diagonalCancelledByReverse &&
                        (isDiagonalBackArmed || quickDiagonalFlickValid)
                    val savedEdge = activeEdge
                    val savedAnchorY = downRawY
                    val savedProgress = lastDiagonalBackProgress
                    val wasTrackingDiagonal = isDiagonalBackTracking
                    val globalAction = activeConfig.diagonalDownAction.toSystemGlobalActionOrNull()

                    if (shouldCommitDiagonal && globalAction != null) {
                        if (!diagonalTickEmitted) {
                            hapticPerformer.performHaptic(SwitcherHapticCue.DELEGATED_BACK_TICK)
                        }
                        timerScheduler.cancelAll()
                        stopFrameClock()
                        phase = SwitcherGesturePhase.COMMIT
                        onCommitAction(SwitcherCommitAction.GlobalAction(globalAction))
                        onTelemetryChanged(
                            phase,
                            SwitcherMode.HIDDEN,
                            false,
                            TelemetryCounterKind.DIAGONAL_BACK,
                        )
                        emitGestureEnd(GestureEndTraceOutcome.GlobalAction(globalAction))
                        resetToIdle()
                        if (wasTrackingDiagonal || savedProgress > 0f) {
                            onDelegatedBackVisualChanged(
                                DelegatedBackVisualState(
                                    isActive = false,
                                    edge = savedEdge,
                                    anchorY = savedAnchorY,
                                    progress = 0f,
                                    isArmed = false,
                                ),
                                savedProgress,
                            )
                        }
                    } else {
                        cancelActiveGesture(
                            counter = if (wasTrackingDiagonal) TelemetryCounterKind.DIAGONAL_BACK_CANCEL else null,
                            animateBackArrowReturn = true,
                        )
                    }
                } else {
                    val quickFlipMinPx = dpToPx(QUICK_FLIP_MIN_INWARD_DP)
                    val target = resolveQuickFlipTarget()
                    val blockedByDiagonalVector = diagonalEligible &&
                        !horizontalTrackingLocked &&
                        posDy >= posInward * cachedTanDiagonalMinAngle
                    if (!blockedByDiagonalVector &&
                        activeRole == EdgeRole.SLIDE &&
                        activeConfig.quickFlipEnabled &&
                        shuffleCount == 0 &&
                        !isPinnedAtOriginLimit &&
                        !hasClearedOriginLimit &&
                        !pendingShuffleOnDetach &&
                        inwardDx >= quickFlipMinPx &&
                        durationMs <= QUICK_FLIP_MAX_DURATION_MS &&
                        target != null
                    ) {
                        timerScheduler.cancelAll()
                        stopFrameClock()
                        phase = SwitcherGesturePhase.COMMIT
                        hapticPerformer.performHaptic(SwitcherHapticCue.QUICK_FLIP_TICK)
                        onQuickFlipFeedback(activeEdge, target)
                        onCommitAction(SwitcherCommitAction.QuickFlip(activeEdge, target))
                        onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.QUICK_FLIP)
                        emitGestureEnd(GestureEndTraceOutcome.QuickFlip(target.traceTargetToken()))
                        resetToIdle()
                    } else {
                        cancelActiveGesture(counter = null)
                    }
                }
            }

            SwitcherGesturePhase.SLIDE_ACTIVE,
            SwitcherGesturePhase.SHUFFLE_BUMP,
            SwitcherGesturePhase.EDGE_DWELL,
            -> {
                if (isPinnedAtOriginLimit ||
                    pendingShuffleOnDetach ||
                    (hasClearedOriginLimit && computeInwardFromEdge(safeRawX) <= horizontalZones.originLimitInwardPx)
                ) {
                    cancelActiveGesture(
                        counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
                    )
                    return
                }

                if (closeThresholdArmed || closeSpring.value >= 1.0f) {
                    val target = gestureItems.getOrNull(selectedIndex)
                    if (target != null) {
                        timerScheduler.cancelAll()
                        stopFrameClock()
                        phase = SwitcherGesturePhase.COMMIT
                        hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                        onCommitAction(SwitcherCommitAction.CloseItem(activeEdge, target))
                        onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.CLOSE_ATTEMPT)
                        emitGestureEnd(GestureEndTraceOutcome.CloseApp(target.traceTargetToken()))
                        resetToIdle()
                    } else {
                        cancelActiveGesture(
                            counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
                        )
                    }
                    return
                }

                val finalVerticalAction = if (closeSpring.value > 0f) {
                    SlideVerticalAction.NONE
                } else {
                    updateSwipeUpArmState(safeRawY)
                    updateVerticalOriginGuard(safeRawY)
                    updateSwipeDownArmState(safeRawY)
                    resolveSpatialVerticalAction()
                }

                if (finalVerticalAction == SlideVerticalAction.CANCEL) {
                    cancelActiveGesture(
                        counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
                    )
                    return
                }
                if (finalVerticalAction == SlideVerticalAction.OPEN_SLIDEBAR) {
                    armedVerticalAction = SlideVerticalAction.NONE
                    enterSlidebarOpen(rawY = safeRawY, eventTimeMs = eventTimeMs, latched = true)
                    ignoreRemainingEdgeTouchStream = false
                    return
                }
                val globalAction = finalVerticalAction.toSystemGlobalActionOrNull()
                if (globalAction != null) {
                    timerScheduler.cancelAll()
                    stopFrameClock()
                    phase = SwitcherGesturePhase.COMMIT
                    hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                    onCommitAction(SwitcherCommitAction.GlobalAction(globalAction))
                    onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDE)
                    emitGestureEnd(GestureEndTraceOutcome.GlobalAction(globalAction))
                    resetToIdle()
                    return
                }

                val target = gestureItems.getOrNull(selectedIndex)
                if (target != null) {
                    timerScheduler.cancelAll()
                    stopFrameClock()
                    phase = SwitcherGesturePhase.COMMIT
                    hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                    val alreadyLive = !target.isAppPair && target.primaryProfileKey == lastLiveSwitchedApp
                    onCommitAction(SwitcherCommitAction.LaunchItem(target, alreadyLiveSwitched = alreadyLive))
                    onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDE)
                    emitGestureEnd(GestureEndTraceOutcome.Commit(target.traceTargetToken()))
                    resetToIdle()
                } else {
                    cancelActiveGesture(
                        counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
                    )
                }
            }

            SwitcherGesturePhase.SLIDEBAR_OPEN -> {
                slidebarScrollEngine.stopAutoScroll()
                val inwardFromEdge = computeInwardFromEdge(safeRawX)
                val neutralDetachPx = dpToPx(SLIDEBAR_NEUTRAL_DETACH_DP)
                if (activeConfig.slidebarQuickSearchEnabled &&
                    slidebarScrollEngine.isQuickSearchHeaderHit(safeRawY) &&
                    inwardFromEdge <= neutralDetachPx
                ) {
                    openQuickSearchInLatchedSlidebar()
                    return
                }
                searchHeaderHighlighted = false
                if (!hasScrubbedInSlidebar || inwardFromEdge > neutralDetachPx) {
                    timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
                    slidebarScrollEngine.setLatchedInteractive(true)
                    publishRenderAndTelemetry(counter = null)
                    return
                }

                if (slidebarScrollEngine.isHomeAnchorSelected) {
                    timerScheduler.cancelAll()
                    stopFrameClock()
                    phase = SwitcherGesturePhase.COMMIT
                    hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                    onCommitAction(SwitcherCommitAction.GlobalAction(SystemGlobalAction.HOME))
                    onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDEBAR)
                    emitGestureEnd(GestureEndTraceOutcome.GlobalAction(SystemGlobalAction.HOME))
                    resetToIdle()
                    return
                }

                val target = gestureItems.getOrNull(selectedIndex)
                if (target != null) {
                    timerScheduler.cancelAll()
                    stopFrameClock()
                    phase = SwitcherGesturePhase.COMMIT
                    hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                    val alreadyLive = !target.isAppPair && target.primaryProfileKey == lastLiveSwitchedApp
                    onCommitAction(SwitcherCommitAction.LaunchItem(target, alreadyLiveSwitched = alreadyLive))
                    onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDEBAR)
                    emitGestureEnd(GestureEndTraceOutcome.Commit(target.traceTargetToken()))
                    resetToIdle()
                } else {
                    cancelActiveGesture(
                        counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
                    )
                }
            }

            SwitcherGesturePhase.IDLE,
            SwitcherGesturePhase.COMMIT,
            SwitcherGesturePhase.CANCEL,
            -> Unit
        }
    }

    fun onEdgeTouchCancel() {
        if (ignoreRemainingEdgeTouchStream) {
            ignoreRemainingEdgeTouchStream = false
            return
        }
        if (phase == SwitcherGesturePhase.IDLE) return
        if (phase == SwitcherGesturePhase.SLIDEBAR_OPEN && slidebarScrollEngine.isLatchedInteractive) return
        val wasTrackingDiagonal = isDiagonalBackTracking
        cancelActiveGesture(
            counter = when {
                wasTrackingDiagonal -> TelemetryCounterKind.DIAGONAL_BACK_CANCEL
                hasExecutedLiveSwitch -> TelemetryCounterKind.LIVE_ROLLBACK
                else -> null
            },
            animateBackArrowReturn = wasTrackingDiagonal,
        )
    }

    fun onLatchedOverlayTouch(
        action: Int,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
    ): Boolean {
        if (phase != SwitcherGesturePhase.SLIDEBAR_OPEN || !slidebarScrollEngine.isLatchedInteractive) {
            return false
        }
        if (isQuickSearchOpen) {
            if (action == OverlayTouchListener.ACTION_DOWN) {
                onQuickSearchDismissed()
            }
            return true
        }
        val activePopover = popoverState
        if (activePopover != null) {
            if (popoverOpenedDuringCurrentTouch) {
                when (action) {
                    OverlayTouchListener.ACTION_MOVE -> return true
                    OverlayTouchListener.ACTION_UP,
                    OverlayTouchListener.ACTION_CANCEL -> {
                        popoverOpenedDuringCurrentTouch = false
                        popoverDownAction = null
                        popoverDownInside = false
                        return true
                    }
                    OverlayTouchListener.ACTION_DOWN -> {
                        popoverOpenedDuringCurrentTouch = false
                    }
                }
            }
            when (action) {
                OverlayTouchListener.ACTION_DOWN -> {
                    popoverDownAction = SlidebarPopoverGeometryMath.hitTestAction(
                        activePopover,
                        screenBounds,
                        density,
                        rawX,
                        rawY,
                    )
                    popoverDownInside = SlidebarPopoverGeometryMath.contains(
                        activePopover,
                        screenBounds,
                        density,
                        rawX,
                        rawY,
                    )
                }
                OverlayTouchListener.ACTION_UP -> {
                    val upAction = SlidebarPopoverGeometryMath.hitTestAction(
                        activePopover,
                        screenBounds,
                        density,
                        rawX,
                        rawY,
                    )
                    val downAct = popoverDownAction
                    val downInside = popoverDownInside
                    popoverDownAction = null
                    popoverDownInside = false
                    if (downAct != null && upAction == downAct) {
                        onPopoverActionSelected(upAction)
                    } else if (!downInside) {
                        dismissPopoverOnly()
                    }
                }
                OverlayTouchListener.ACTION_CANCEL -> {
                    popoverDownAction = null
                    popoverDownInside = false
                    dismissPopoverOnly()
                }
            }
            return true
        }

        val m = slidebarScrollEngine.metrics
        when (action) {
            OverlayTouchListener.ACTION_DOWN -> {
                val insideCapsule = rawX.isFinite() &&
                    rawY.isFinite() &&
                    rawX in m.capsuleLeftPx..m.capsuleRightPx &&
                    rawY in m.capsuleTopPx..m.capsuleBottomPx
                if (!insideCapsule) {
                    cancelActiveGesture(
                        counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
                        endOutcome = GestureEndTraceOutcome.DismissOutside,
                    )
                    return true
                }
                swipeReturning = false
                swipeReturnSpring.snapTo(0f)
                swipingItemIndex = -1
                swipingItemIdentity = null
                swipingItemOffsetXPx = 0f
                swipingItemArmed = false

                if (activeConfig.slidebarQuickSearchEnabled && slidebarScrollEngine.isQuickSearchHeaderHit(rawY)) {
                    latchedPointerMode = LatchedPointerMode.QUICK_SEARCH_HEADER
                    downHitIndex = -1
                    downHitIdentity = null
                    downHitRawX = rawX
                    downHitRawY = rawY
                    slidebarScrollEngine.onLatchedTouch(action, rawX, rawY, eventTimeMs)
                    publishRenderAndTelemetry(counter = null)
                    return true
                }
                if (m.homeFooterHeightPx > 0f && rawY >= m.homeFooterTopPx) {
                    latchedPointerMode = LatchedPointerMode.SCROLL_Y
                    downHitIndex = -1
                    downHitIdentity = null
                    slidebarScrollEngine.onLatchedTouch(action, rawX, rawY, eventTimeMs)
                    publishRenderAndTelemetry(counter = null)
                    return true
                }
                val hit = slidebarScrollEngine.hitTestContinuous(rawY)
                downHitIndex = hit.selectedIndex
                downHitIdentity = gestureItems.getOrNull(downHitIndex)?.identityKey()
                downHitRawX = rawX
                downHitRawY = rawY
                latchedPointerMode = LatchedPointerMode.UNDECIDED
                slidebarScrollEngine.onLatchedTouch(action, rawX, rawY, eventTimeMs)
                if (downHitIdentity != null) {
                    timerScheduler.scheduleAt(
                        TimerToken.SLIDEBAR_LONG_PRESS,
                        eventTimeMs + SLIDEBAR_LONG_PRESS_MS,
                    )
                }
                publishRenderAndTelemetry(counter = null)
            }

            OverlayTouchListener.ACTION_MOVE -> {
                if (!rawX.isFinite() || !rawY.isFinite()) return true
                val dx = rawX - downHitRawX
                val dy = rawY - downHitRawY
                val slopPx = dpToPx(SLIDEBAR_GESTURE_SLOP_DP)
                if (hypot(dx, dy) > slopPx) {
                    timerScheduler.cancel(TimerToken.SLIDEBAR_LONG_PRESS)
                }
                when (latchedPointerMode) {
                    LatchedPointerMode.QUICK_SEARCH_HEADER -> {
                        if (m.maxScrollPx > 0f && abs(dy) >= slopPx) {
                            latchedPointerMode = LatchedPointerMode.SCROLL_Y
                            handleLatchedScrollOutcome(slidebarScrollEngine.onLatchedTouch(action, rawX, rawY, eventTimeMs))
                        }
                    }

                    LatchedPointerMode.UNDECIDED -> {
                        val outwardDx = if (activeEdge == EdgeSide.LEFT) dx else -dx
                        if (downHitIdentity != null &&
                            outwardDx > slopPx &&
                            abs(dx) > abs(dy) * SLIDEBAR_HORIZONTAL_DOMINANCE_RATIO
                        ) {
                            latchedPointerMode = LatchedPointerMode.SWIPE_X
                            timerScheduler.cancel(TimerToken.SLIDEBAR_LONG_PRESS)
                            slidebarScrollEngine.cancelTouchOnly()
                            swipingItemIndex = downHitIndex
                            swipingItemIdentity = downHitIdentity
                            val clampedOutward = outwardDx.coerceAtLeast(0f)
                            swipingItemOffsetXPx = if (activeEdge == EdgeSide.LEFT) clampedOutward else -clampedOutward
                            updateSlidebarSwipeArmState(clampedOutward)
                            publishRenderAndTelemetry(counter = null)
                        } else if (abs(dy) >= slopPx && abs(dy) >= abs(dx)) {
                            latchedPointerMode = LatchedPointerMode.SCROLL_Y
                            timerScheduler.cancel(TimerToken.SLIDEBAR_LONG_PRESS)
                            handleLatchedScrollOutcome(slidebarScrollEngine.onLatchedTouch(action, rawX, rawY, eventTimeMs))
                        }
                    }

                    LatchedPointerMode.SWIPE_X -> {
                        val outwardDx = if (activeEdge == EdgeSide.LEFT) dx else -dx
                        val clampedOutward = outwardDx.coerceAtLeast(0f)
                        swipingItemOffsetXPx = if (activeEdge == EdgeSide.LEFT) clampedOutward else -clampedOutward
                        updateSlidebarSwipeArmState(clampedOutward)
                        publishRenderAndTelemetry(counter = null)
                    }

                    LatchedPointerMode.SCROLL_Y -> {
                        handleLatchedScrollOutcome(slidebarScrollEngine.onLatchedTouch(action, rawX, rawY, eventTimeMs))
                    }

                    LatchedPointerMode.NONE,
                    LatchedPointerMode.POPOVER_ACTIVE,
                    -> Unit
                }
            }

            OverlayTouchListener.ACTION_UP -> {
                timerScheduler.cancel(TimerToken.SLIDEBAR_LONG_PRESS)
                val modeAtUp = latchedPointerMode
                latchedPointerMode = LatchedPointerMode.NONE
                when (modeAtUp) {
                    LatchedPointerMode.QUICK_SEARCH_HEADER -> {
                        slidebarScrollEngine.cancelTouchOnly()
                        downHitIndex = -1
                        downHitIdentity = null
                        val insideCapsule = rawX.isFinite() &&
                            rawY.isFinite() &&
                            rawX in m.capsuleLeftPx..m.capsuleRightPx &&
                            rawY in m.capsuleTopPx..m.capsuleBottomPx
                        if (!insideCapsule) {
                            cancelActiveGesture(
                                counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
                                endOutcome = GestureEndTraceOutcome.DismissOutside,
                            )
                        } else if (activeConfig.slidebarQuickSearchEnabled &&
                            slidebarScrollEngine.isQuickSearchHeaderHit(rawY)
                        ) {
                            openQuickSearchInLatchedSlidebar()
                        } else {
                            publishRenderAndTelemetry(counter = null)
                        }
                    }

                    LatchedPointerMode.SWIPE_X -> {
                        val target = swipingItemIdentity?.let { id ->
                            gestureItems.firstOrNull { it.identityKey() == id }
                        } ?: gestureItems.getOrNull(swipingItemIndex)
                        val wasArmed = swipingItemArmed
                        downHitIndex = -1
                        downHitIdentity = null
                        if (wasArmed && target != null) {
                            when {
                                isForceCloseSupported() -> {
                                    swipingItemIndex = -1
                                    swipingItemIdentity = null
                                    swipingItemOffsetXPx = 0f
                                    swipingItemArmed = false
                                    swipeReturning = false
                                    hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                                    onCommitAction(SwitcherCommitAction.CloseSlidebarItem(activeEdge, target))
                                    publishRenderAndTelemetry(counter = TelemetryCounterKind.CLOSE_ATTEMPT)
                                }
                                !target.isPinned -> {
                                    swipingItemIndex = -1
                                    swipingItemIdentity = null
                                    swipingItemOffsetXPx = 0f
                                    swipingItemArmed = false
                                    swipeReturning = false
                                    hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                                    onCommitAction(SwitcherCommitAction.RemoveSlidebarMruItem(target))
                                    publishRenderAndTelemetry(counter = null)
                                }
                                else -> {
                                    swipingItemArmed = false
                                    onCloseUnsupportedFeedback(activeEdge, target)
                                    startSwipeReturnSpring()
                                    publishRenderAndTelemetry(counter = null)
                                }
                            }
                        } else {
                            swipingItemArmed = false
                            startSwipeReturnSpring()
                            publishRenderAndTelemetry(counter = null)
                        }
                    }

                    LatchedPointerMode.UNDECIDED,
                    LatchedPointerMode.SCROLL_Y,
                    -> {
                        downHitIndex = -1
                        downHitIdentity = null
                        handleLatchedScrollOutcome(slidebarScrollEngine.onLatchedTouch(action, rawX, rawY, eventTimeMs))
                    }

                    LatchedPointerMode.NONE,
                    LatchedPointerMode.POPOVER_ACTIVE,
                    -> {
                        downHitIndex = -1
                        downHitIdentity = null
                    }
                }
            }

            OverlayTouchListener.ACTION_CANCEL -> {
                timerScheduler.cancel(TimerToken.SLIDEBAR_LONG_PRESS)
                downHitIndex = -1
                downHitIdentity = null
                latchedPointerMode = LatchedPointerMode.NONE
                swipingItemArmed = false
                if (swipingItemIndex >= 0) {
                    startSwipeReturnSpring()
                }
                handleLatchedScrollOutcome(slidebarScrollEngine.onLatchedTouch(action, rawX, rawY, eventTimeMs))
            }
        }
        return true
    }

    private fun handleLatchedScrollOutcome(outcome: LatchedSlidebarTouchOutcome) {
        when (outcome) {
            LatchedSlidebarTouchOutcome.None -> Unit

            LatchedSlidebarTouchOutcome.DismissOutside -> {
                cancelActiveGesture(
                    counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
                    endOutcome = GestureEndTraceOutcome.DismissOutside,
                )
            }

            LatchedSlidebarTouchOutcome.CommitHome -> {
                timerScheduler.cancelAll()
                stopFrameClock()
                phase = SwitcherGesturePhase.COMMIT
                hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                onRenderStateChanged(SwitcherRenderState(), SlidebarViewportSnapshot())
                onCommitAction(SwitcherCommitAction.GlobalAction(SystemGlobalAction.HOME))
                onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDEBAR)
                emitGestureEnd(GestureEndTraceOutcome.GlobalAction(SystemGlobalAction.HOME))
                resetToIdle()
            }

            is LatchedSlidebarTouchOutcome.CommitItem -> {
                val target = gestureItems.getOrNull(outcome.index)
                if (target != null) {
                    selectedIndex = outcome.index
                    timerScheduler.cancelAll()
                    stopFrameClock()
                    phase = SwitcherGesturePhase.COMMIT
                    hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                    val alreadyLive = !target.isAppPair && target.primaryProfileKey == lastLiveSwitchedApp
                    onRenderStateChanged(SwitcherRenderState(), SlidebarViewportSnapshot())
                    onCommitAction(SwitcherCommitAction.LaunchItem(target, alreadyLiveSwitched = alreadyLive))
                    onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDEBAR)
                    emitGestureEnd(GestureEndTraceOutcome.Commit(target.traceTargetToken()))
                    resetToIdle()
                }
            }

            LatchedSlidebarTouchOutcome.ScrollOrFlingUpdated -> {
                if (!scrollerPort.isFinished) {
                    ensureFrameClockRunning()
                }
                publishRenderAndTelemetry(counter = null)
            }
        }
    }

    private fun updateSlidebarSwipeArmState(outwardDxPx: Float) {
        val armPx = dpToPx(SLIDEBAR_SWIPE_DISMISS_THRESHOLD_DP)
        val disarmPx = (armPx - dpToPx(SLIDEBAR_SWIPE_DISARM_HYSTERESIS_DP)).coerceAtLeast(dpToPx(8f))
        if (!swipingItemArmed) {
            if (outwardDxPx >= armPx) {
                swipingItemArmed = true
                hapticPerformer.performHaptic(SwitcherHapticCue.SLIDEBAR_SWIPE_CLOSE_ARM)
            }
        } else if (outwardDxPx < disarmPx) {
            swipingItemArmed = false
        }
    }

    private fun startSwipeReturnSpring() {
        if (abs(swipingItemOffsetXPx) <= 0.5f) {
            swipingItemIndex = -1
            swipingItemIdentity = null
            swipingItemOffsetXPx = 0f
            swipingItemArmed = false
            swipeReturning = false
            swipeReturnSpring.snapTo(0f)
            return
        }
        swipeReturning = true
        swipeReturnSpring.snapTo(swipingItemOffsetXPx)
        swipeReturnSpring.animateTo(0f)
        ensureFrameClockRunning()
    }

    private fun openQuickSearchInLatchedSlidebar() {
        timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
        timerScheduler.cancel(TimerToken.SLIDEBAR_LONG_PRESS)
        slidebarScrollEngine.stopAutoScroll()
        slidebarScrollEngine.setLatchedInteractive(true)
        popoverState = null
        popoverDownAction = null
        popoverDownInside = false
        popoverOpenedDuringCurrentTouch = false
        searchHeaderHighlighted = false
        isQuickSearchOpen = true
        selectedIndex = -1
        hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
        publishRenderAndTelemetry(counter = null)
    }

    fun onPopoverActionSelected(action: SlidebarPopoverAction) {
        val pop = popoverState ?: return
        val target = gestureItems.firstOrNull { it.identityKey() == pop.targetIdentity } ?: pop.targetItem
        when (action) {
            SlidebarPopoverAction.TOGGLE_PIN -> {
                popoverState = null
                popoverDownAction = null
                popoverDownInside = false
                popoverOpenedDuringCurrentTouch = false
                if (latchedPointerMode == LatchedPointerMode.POPOVER_ACTIVE) {
                    latchedPointerMode = LatchedPointerMode.NONE
                }
                hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                onCommitAction(SwitcherCommitAction.TogglePinItem(pop.edge, target))
                publishRenderAndTelemetry(counter = null)
            }

            SlidebarPopoverAction.OPEN_SPLIT_SCREEN -> {
                val originFg = originForegroundApp?.takeIf { !originIsHome }
                timerScheduler.cancelAll()
                stopFrameClock()
                popoverState = null
                popoverOpenedDuringCurrentTouch = false
                phase = SwitcherGesturePhase.COMMIT
                hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                onRenderStateChanged(SwitcherRenderState(), SlidebarViewportSnapshot())
                onCommitAction(
                    SwitcherCommitAction.OpenItemInSplitScreen(
                        targetItem = target,
                        originForegroundApp = originFg,
                    ),
                )
                onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDEBAR)
                emitGestureEnd(GestureEndTraceOutcome.Commit(target.traceTargetToken()))
                resetToIdle()
            }

            SlidebarPopoverAction.APP_INFO -> {
                timerScheduler.cancelAll()
                stopFrameClock()
                popoverState = null
                popoverOpenedDuringCurrentTouch = false
                phase = SwitcherGesturePhase.COMMIT
                hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                onRenderStateChanged(SwitcherRenderState(), SlidebarViewportSnapshot())
                onCommitAction(SwitcherCommitAction.OpenAppInfo(target))
                onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDEBAR)
                emitGestureEnd(GestureEndTraceOutcome.Commit(target.traceTargetToken()))
                resetToIdle()
            }
        }
    }

    fun dismissPopoverOnly(): Boolean {
        if (popoverState == null) return false
        popoverState = null
        popoverDownAction = null
        popoverDownInside = false
        popoverOpenedDuringCurrentTouch = false
        if (latchedPointerMode == LatchedPointerMode.POPOVER_ACTIVE) {
            latchedPointerMode = LatchedPointerMode.NONE
        }
        publishRenderAndTelemetry(counter = null)
        return true
    }

    fun onQuickSearchAppCommitted(item: SwitcherItemModel) {
        if (phase != SwitcherGesturePhase.SLIDEBAR_OPEN || !isQuickSearchOpen) return
        timerScheduler.cancelAll()
        stopFrameClock()
        isQuickSearchOpen = false
        popoverState = null
        popoverOpenedDuringCurrentTouch = false
        phase = SwitcherGesturePhase.COMMIT
        hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
        onRenderStateChanged(SwitcherRenderState(), SlidebarViewportSnapshot())
        onCommitAction(SwitcherCommitAction.LaunchQuickSearchApp(item))
        onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDEBAR)
        emitGestureEnd(GestureEndTraceOutcome.Commit(item.traceTargetToken()))
        resetToIdle()
    }

    fun onQuickSearchDismissed(): Boolean {
        if (!isQuickSearchOpen && phase != SwitcherGesturePhase.SLIDEBAR_OPEN) return false
        isQuickSearchOpen = false
        cancelActiveGesture(
            counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
            endOutcome = GestureEndTraceOutcome.Cancel,
        )
        return true
    }

    fun onOverlayBackPressed(): Boolean {
        if (isQuickSearchOpen) {
            return onQuickSearchDismissed()
        }
        if (popoverState != null) {
            return dismissPopoverOnly()
        }
        if (phase == SwitcherGesturePhase.SLIDEBAR_OPEN && slidebarScrollEngine.isLatchedInteractive) {
            cancelActiveGesture(
                counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
                endOutcome = GestureEndTraceOutcome.Cancel,
            )
            return true
        }
        return false
    }

    fun onTimerTick(
        token: TimerToken,
        uptimeMs: Long,
    ) {
        when (token) {
            TimerToken.QUICK_FLIP_HOLD -> {
                quickFlipHoldScheduled = false
                if (phase != SwitcherGesturePhase.EDGE_TRACKING || isDiagonalBackTracking) {
                    return
                }
                val activationPx = dpToPx(ACTIVATION_THRESHOLD_DP)
                val inwardDx = computeInwardDx(lastRawX)
                if (peakInwardDx < activationPx || inwardDx < activationPx) {
                    return
                }
                val posDy = (lastRawY - downRawY).coerceAtLeast(0f)
                if (isDiagonalDownEligible() &&
                    !horizontalTrackingLocked &&
                    inwardDx >= maxOf(dpToPx(DIAGONAL_MIN_INWARD_DX_DP), posDy * COT_MAX_ANGLE_82_DEG) &&
                    posDy >= inwardDx * cachedTanDiagonalMinAngle
                ) {
                    isDiagonalBackTracking = true
                    updateDiagonalBackTrackingMove(inwardDx = inwardDx, rawY = lastRawY)
                    return
                }
                horizontalTrackingLocked = true
                if (activeRole == EdgeRole.SLIDEBAR) {
                    enterSlidebarOpen(
                        rawY = lastRawY,
                        eventTimeMs = uptimeMs,
                        latched = activeConfig.slidebarOpenDirectlyExpanded,
                    )
                } else {
                    enterSlideActive(rawX = lastRawX, rawY = lastRawY, eventTimeMs = uptimeMs)
                }
            }

            TimerToken.EDGE_DWELL_START -> {
                if ((phase == SwitcherGesturePhase.SLIDE_ACTIVE || phase == SwitcherGesturePhase.SHUFFLE_BUMP) &&
                    hasClearedOriginLimit &&
                    isPinnedAtOriginLimit &&
                    computeInwardFromEdge(lastRawX) <= horizontalZones.originLimitInwardPx &&
                    closeSpring.value == 0f &&
                    armedVerticalAction == SlideVerticalAction.NONE
                ) {
                    phase = SwitcherGesturePhase.EDGE_DWELL
                    mode = SwitcherMode.SLIDE
                    morphSpring.snapTo(0f)
                    publishRenderAndTelemetry(counter = null)
                }
            }

            TimerToken.EDGE_DWELL_COMPLETE -> {
                if ((phase == SwitcherGesturePhase.SLIDE_ACTIVE ||
                        phase == SwitcherGesturePhase.SHUFFLE_BUMP ||
                        phase == SwitcherGesturePhase.EDGE_DWELL) &&
                    hasClearedOriginLimit &&
                    isPinnedAtOriginLimit &&
                    computeInwardFromEdge(lastRawX) <= horizontalZones.originLimitInwardPx &&
                    closeSpring.value == 0f &&
                    armedVerticalAction == SlideVerticalAction.NONE
                ) {
                    isPinnedAtOriginLimit = false
                    wallContactRearmed = false
                    pendingShuffleOnDetach = false
                    enterSlidebarOpen(
                        rawY = lastRawY,
                        eventTimeMs = uptimeMs,
                        latched = activeConfig.slidebarOpenDirectlyExpanded,
                    )
                }
            }

            TimerToken.LIVE_SWITCH_DEBOUNCE -> {
                if (activeConfig.liveSwitchingEnabled &&
                    !isQuickSearchOpen &&
                    (phase == SwitcherGesturePhase.SLIDE_ACTIVE ||
                        phase == SwitcherGesturePhase.SHUFFLE_BUMP ||
                        phase == SwitcherGesturePhase.EDGE_DWELL ||
                        phase == SwitcherGesturePhase.SLIDEBAR_OPEN) &&
                    !slidebarScrollEngine.isLatchedInteractive &&
                    closeSpring.value == 0f &&
                    armedVerticalAction == SlideVerticalAction.NONE &&
                    !slidebarScrollEngine.isHomeAnchorSelected
                ) {
                    val candidate = gestureItems.getOrNull(selectedIndex) ?: return
                    if (!candidate.isAppPair && candidate.primaryProfileKey != lastLiveSwitchedApp) {
                        if (onLiveSwitchTrigger(candidate)) {
                            hasExecutedLiveSwitch = true
                            lastLiveSwitchedApp = candidate.primaryProfileKey
                            onTelemetryChanged(phase, mode, false, TelemetryCounterKind.LIVE_SWITCH)
                        }
                    }
                }
            }

            TimerToken.SLIDEBAR_LONG_PRESS -> {
                val downId = downHitIdentity ?: return
                if (phase == SwitcherGesturePhase.SLIDEBAR_OPEN &&
                    slidebarScrollEngine.isLatchedInteractive &&
                    !isQuickSearchOpen &&
                    popoverState == null &&
                    latchedPointerMode == LatchedPointerMode.UNDECIDED
                ) {
                    val idx = gestureItems.indexOfFirst { it.identityKey() == downId }
                    if (idx >= 0) {
                        val targetItem = gestureItems[idx]
                        val centerY = slidebarScrollEngine.itemCenterYPx(idx, fallback = downHitRawY)
                        popoverState = SlidebarPopoverState(
                            edge = activeEdge,
                            itemIndex = idx,
                            targetItem = targetItem,
                            targetIdentity = downId,
                            anchorCenterYPx = centerY,
                            capsuleLeftPx = slidebarScrollEngine.metrics.capsuleLeftPx,
                            capsuleRightPx = slidebarScrollEngine.metrics.capsuleRightPx,
                        )
                        latchedPointerMode = LatchedPointerMode.POPOVER_ACTIVE
                        popoverOpenedDuringCurrentTouch = true
                        downHitIdentity = null
                        downHitIndex = -1
                        slidebarScrollEngine.cancelTouchOnly()
                        hapticPerformer.performHaptic(SwitcherHapticCue.SLIDEBAR_LONG_PRESS_TICK)
                        publishRenderAndTelemetry(counter = null)
                    }
                }
            }
        }
    }

    /**
     * Safely updates items when Slidebar is latched interactive (e.g. package uninstalled mid-browse)
     * while keeping gestureItems frozen during active mid-air drags to prevent Live Switching feedback loops.
     */
    fun onMruSnapshotUpdated(snapshot: MruRuntimeSnapshot) {
        if (phase != SwitcherGesturePhase.SLIDEBAR_OPEN || !slidebarScrollEngine.isLatchedInteractive) {
            return
        }
        val prevSelectedIdentity = gestureItems.getOrNull(selectedIndex)?.identityKey()
        val prevAnchorIdentity = gestureItems.getOrNull(slidebarScrollEngine.metrics.mruAnchorItemIndex)?.identityKey()
        val updatedItems = snapshot.itemsForEdge(activeEdge)
        gestureItems = updatedItems
        selectedIndex = when {
            updatedItems.isEmpty() -> -1
            prevSelectedIdentity != null -> {
                val keptIdx = updatedItems.indexOfFirst { it.identityKey() == prevSelectedIdentity }
                if (keptIdx >= 0) keptIdx else selectedIndex.coerceIn(0, updatedItems.lastIndex)
            }
            selectedIndex < 0 -> -1
            else -> selectedIndex.coerceIn(0, updatedItems.lastIndex)
        }
        val remappedMruAnchor = when {
            updatedItems.isEmpty() -> -1
            prevAnchorIdentity != null -> {
                val keptMru = updatedItems.indexOfFirst { !it.isPinned && it.identityKey() == prevAnchorIdentity }
                if (keptMru >= 0) keptMru else updatedItems.indexOfFirst { !it.isPinned }
            }
            else -> updatedItems.indexOfFirst { !it.isPinned }
        }
        val resolvedBarAnchorY = if (slidebarAnchorRawY.isFinite()) slidebarAnchorRawY else downRawY
        slidebarScrollEngine.recomputeLayout(
            edge = activeEdge,
            items = updatedItems,
            anchorY = resolvedBarAnchorY,
            bottomUpOrder = activeConfig.bottomUpOrder,
            screenBounds = screenBounds,
            density = density,
            resetScroll = false,
            mruAnchorItemIndex = remappedMruAnchor,
            isLatched = slidebarScrollEngine.isLatchedInteractive,
            showHomeFooter = activeConfig.slidebarHomeButtonEnabled,
            thumbAnchorEnabled = activeConfig.thumbAnchorEnabled,
            widthScale = activeConfig.slidebarWidthScale,
            maxHeightFraction = activeConfig.slidebarMaxHeightFraction,
            itemScale = activeConfig.slidebarItemScale,
            showQuickSearchHeader = activeConfig.slidebarQuickSearchEnabled,
        )

        downHitIdentity?.let { id ->
            val remappedDown = updatedItems.indexOfFirst { it.identityKey() == id }
            if (remappedDown >= 0) {
                downHitIndex = remappedDown
            } else {
                timerScheduler.cancel(TimerToken.SLIDEBAR_LONG_PRESS)
                downHitIdentity = null
                downHitIndex = -1
                if (latchedPointerMode == LatchedPointerMode.UNDECIDED) {
                    latchedPointerMode = LatchedPointerMode.NONE
                }
            }
        }

        swipingItemIdentity?.let { id ->
            val remappedSwipe = updatedItems.indexOfFirst { it.identityKey() == id }
            if (remappedSwipe >= 0) {
                swipingItemIndex = remappedSwipe
            } else {
                swipingItemIdentity = null
                swipingItemIndex = -1
                swipingItemOffsetXPx = 0f
                swipingItemArmed = false
                swipeReturning = false
                swipeReturnSpring.snapTo(0f)
                if (latchedPointerMode == LatchedPointerMode.SWIPE_X) {
                    latchedPointerMode = LatchedPointerMode.NONE
                }
            }
        }

        popoverState?.let { pop ->
            val remappedPopoverIdx = updatedItems.indexOfFirst { it.identityKey() == pop.targetIdentity }
            if (remappedPopoverIdx >= 0) {
                val centerY = slidebarScrollEngine.itemCenterYPx(remappedPopoverIdx, fallback = pop.anchorCenterYPx)
                popoverState = pop.copy(
                    itemIndex = remappedPopoverIdx,
                    targetItem = updatedItems[remappedPopoverIdx],
                    anchorCenterYPx = centerY,
                    capsuleLeftPx = slidebarScrollEngine.metrics.capsuleLeftPx,
                    capsuleRightPx = slidebarScrollEngine.metrics.capsuleRightPx,
                )
            } else {
                popoverState = null
                popoverDownAction = null
                popoverDownInside = false
                popoverOpenedDuringCurrentTouch = false
                if (latchedPointerMode == LatchedPointerMode.POPOVER_ACTIVE) {
                    latchedPointerMode = LatchedPointerMode.NONE
                }
            }
        }

        publishRenderAndTelemetry(counter = null)
    }

    fun onConfigUpdated(config: SwitcherConfig) {
        val wasLiveEnabled = activeConfig.liveSwitchingEnabled
        val prevBottomUp = activeConfig.bottomUpOrder
        val prevThumbAnchor = activeConfig.thumbAnchorEnabled
        val prevCardScale = activeConfig.slideCardScale
        val prevWidthScale = activeConfig.slidebarWidthScale
        val prevMaxHeightFraction = activeConfig.slidebarMaxHeightFraction
        val prevItemScale = activeConfig.slidebarItemScale
        val prevTextScale = activeConfig.slidebarTextScale
        val prevSlideTextScale = activeConfig.slideTextScale
        val prevSlideIconScale = activeConfig.slideIconScale
        val prevSwipeUpThresholdDp = activeConfig.swipeUpThresholdDp
        val prevSwipeUpAction = activeConfig.swipeUpAction
        val prevSwipeDownAction = activeConfig.swipeDownAction
        val prevSwipeDownThresholdDp = activeConfig.swipeDownThresholdDp
        val prevShowQuickSearch = activeConfig.slidebarQuickSearchEnabled
        activeConfig = config
        updateDiagonalTanCache()
        if (!config.slidebarQuickSearchEnabled) {
            isQuickSearchOpen = false
            searchHeaderHighlighted = false
        }
        if (config.slideCardScale != prevCardScale && screenBounds.width >= 2 && screenBounds.height >= 2) {
            horizontalZones = SlideCardGeometryMath.computeHorizontalZones(
                screenBounds = screenBounds,
                density = density,
                cardScale = config.slideCardScale,
            )
        }
        if (wasLiveEnabled && !config.liveSwitchingEnabled) {
            timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
        } else if (!wasLiveEnabled &&
            config.liveSwitchingEnabled &&
            (phase == SwitcherGesturePhase.SLIDE_ACTIVE ||
                phase == SwitcherGesturePhase.SHUFFLE_BUMP ||
                phase == SwitcherGesturePhase.EDGE_DWELL ||
                phase == SwitcherGesturePhase.SLIDEBAR_OPEN) &&
            !slidebarScrollEngine.isLatchedInteractive &&
            closeSpring.value == 0f &&
            armedVerticalAction == SlideVerticalAction.NONE
        ) {
            scheduleLiveSwitchIfEligible(clock.nowUptimeMs())
        }
        if (phase == SwitcherGesturePhase.SLIDEBAR_OPEN) {
            val layoutOrderChanged = prevBottomUp != config.bottomUpOrder ||
                prevThumbAnchor != config.thumbAnchorEnabled
            val scaleChanged = prevWidthScale != config.slidebarWidthScale ||
                prevMaxHeightFraction != config.slidebarMaxHeightFraction ||
                prevItemScale != config.slidebarItemScale ||
                prevTextScale != config.slidebarTextScale
            val resolvedBarAnchorY = if (slidebarAnchorRawY.isFinite()) slidebarAnchorRawY else downRawY
            slidebarScrollEngine.recomputeLayout(
                edge = activeEdge,
                items = gestureItems,
                anchorY = resolvedBarAnchorY,
                bottomUpOrder = config.bottomUpOrder,
                screenBounds = screenBounds,
                density = density,
                resetScroll = layoutOrderChanged,
                mruAnchorItemIndex = slidebarScrollEngine.metrics.mruAnchorItemIndex,
                isLatched = slidebarScrollEngine.isLatchedInteractive,
                showHomeFooter = config.slidebarHomeButtonEnabled,
                thumbAnchorEnabled = config.thumbAnchorEnabled,
                widthScale = config.slidebarWidthScale,
                maxHeightFraction = config.slidebarMaxHeightFraction,
                itemScale = config.slidebarItemScale,
                showQuickSearchHeader = config.slidebarQuickSearchEnabled,
            )
            if (layoutOrderChanged || scaleChanged || prevShowQuickSearch != config.slidebarQuickSearchEnabled || true) {
                publishRenderAndTelemetry(counter = null)
            }
        } else if (phase == SwitcherGesturePhase.EDGE_TRACKING && isDiagonalBackTracking) {
            if (!isDiagonalDownEligible()) {
                cancelActiveGesture(
                    counter = TelemetryCounterKind.DIAGONAL_BACK_CANCEL,
                    animateBackArrowReturn = false,
                )
            } else {
                updateDiagonalBackTrackingMove(inwardDx = computeInwardDx(lastRawX), rawY = lastRawY)
            }
        } else if (phase != SwitcherGesturePhase.IDLE) {
            val verticalPrefsChanged = config.swipeUpThresholdDp != prevSwipeUpThresholdDp ||
                config.swipeUpAction != prevSwipeUpAction ||
                config.swipeDownAction != prevSwipeDownAction ||
                config.swipeDownThresholdDp != prevSwipeDownThresholdDp
            val slideAppearanceChanged = config.slideCardScale != prevCardScale ||
                config.slideIconScale != prevSlideIconScale ||
                config.slideTextScale != prevSlideTextScale
            var republished = false
            if (verticalPrefsChanged &&
                (phase == SwitcherGesturePhase.SLIDE_ACTIVE ||
                    phase == SwitcherGesturePhase.SHUFFLE_BUMP ||
                    phase == SwitcherGesturePhase.EDGE_DWELL) &&
                !isPinnedAtOriginLimit &&
                closeSpring.value == 0f
            ) {
                syncVerticalActionForMove(
                    rawY = lastRawY,
                    eventTimeMs = clock.nowUptimeMs(),
                    forceLiveSwitchReschedule = false,
                )
                publishRenderAndTelemetry(counter = null)
                republished = true
            }
            if (!republished && slideAppearanceChanged) {
                publishRenderAndTelemetry(counter = null)
            }
        }
    }

    fun onExternalCancel() {
        if (phase == SwitcherGesturePhase.IDLE) return
        val wasTrackingDiagonal = isDiagonalBackTracking
        cancelActiveGesture(
            counter = when {
                wasTrackingDiagonal -> TelemetryCounterKind.DIAGONAL_BACK_CANCEL
                hasExecutedLiveSwitch -> TelemetryCounterKind.LIVE_ROLLBACK
                else -> null
            },
            animateBackArrowReturn = false,
        )
    }

    private fun handleFrameTick(frameTimeNanos: Long) {
        val dtNanos = if (lastFrameTimeNanos <= 0L) {
            DEFAULT_FRAME_NANOS
        } else {
            (frameTimeNanos - lastFrameTimeNanos).coerceAtLeast(0L)
        }
        lastFrameTimeNanos = frameTimeNanos

        val morphRunning = morphSpring.advanceByNanos(dtNanos)
        val closeRunning = closeSpring.advanceByNanos(dtNanos)
        val swipeReturnRunning = if (swipeReturning) {
            val running = swipeReturnSpring.advanceByNanos(dtNanos)
            swipingItemOffsetXPx = if (running) swipeReturnSpring.value else 0f
            if (!running) {
                swipeReturning = false
                swipingItemIndex = -1
                swipingItemIdentity = null
                swipingItemOffsetXPx = 0f
                swipingItemArmed = false
            }
            running
        } else {
            false
        }
        val scrollChanged = slidebarScrollEngine.stepFrame(dtNanos)

        if (phase == SwitcherGesturePhase.SLIDEBAR_OPEN &&
            !slidebarScrollEngine.isLatchedInteractive &&
            scrollChanged
        ) {
            val prevIndex = selectedIndex
            val prevHome = slidebarScrollEngine.isHomeAnchorSelected
            val hit = slidebarScrollEngine.hitTestContinuous(lastRawY)
            selectedIndex = hit.selectedIndex
            if (selectedIndex != prevIndex || hit.isHomeAnchorSelected != prevHome) {
                hapticPerformer.performHaptic(SwitcherHapticCue.SLIDEBAR_ITEM_TICK)
                scheduleLiveSwitchIfEligible(clock.nowUptimeMs())
            }
        }

        if (phase != SwitcherGesturePhase.IDLE) {
            publishRenderAndTelemetry(counter = null)
        }

        val stillNeedsFrames = morphRunning ||
            closeRunning ||
            swipeReturnRunning ||
            slidebarScrollEngine.hasActiveAnimation
        if (!stillNeedsFrames) {
            stopFrameClock()
        }
    }

    private fun enterSlideActive(
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
    ) {
        quickFlipHoldScheduled = false
        timerScheduler.cancel(TimerToken.QUICK_FLIP_HOLD)
        phase = SwitcherGesturePhase.SLIDE_ACTIVE
        mode = SwitcherMode.SLIDE
        morphSpring.snapTo(0f)
        dwellAnchorX = rawX
        dwellAnchorY = rawY
        hapticPerformer.performHaptic(SwitcherHapticCue.SLIDE_ACTIVATE_TICK)

        val inwardFromEdge = computeInwardFromEdge(rawX)
        isPinnedAtOriginLimit = false
        pendingShuffleOnDetach = false
        if (inwardFromEdge >= horizontalZones.originDetachPx) {
            hasClearedOriginLimit = true
            wallContactRearmed = true
        } else {
            hasClearedOriginLimit = false
            wallContactRearmed = false
        }
        timerScheduler.cancel(TimerToken.EDGE_DWELL_START)
        timerScheduler.cancel(TimerToken.EDGE_DWELL_COMPLETE)

        val closeSpan = (horizontalZones.oppositeLimitInwardPx - horizontalZones.closeRampStartPx).coerceAtLeast(1f)
        val closeTarget = ((inwardFromEdge - horizontalZones.closeRampStartPx) / closeSpan).coerceIn(0f, 1f)
        if (closeTarget > 0f) {
            timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
        } else {
            syncVerticalActionForMove(
                rawY = rawY,
                eventTimeMs = eventTimeMs,
                forceLiveSwitchReschedule = true,
            )
        }
        publishRenderAndTelemetry(counter = null)
    }

    private fun enterSlidebarOpen(
        rawY: Float,
        eventTimeMs: Long,
        latched: Boolean,
    ) {
        quickFlipHoldScheduled = false
        timerScheduler.cancel(TimerToken.QUICK_FLIP_HOLD)
        timerScheduler.cancel(TimerToken.EDGE_DWELL_START)
        timerScheduler.cancel(TimerToken.EDGE_DWELL_COMPLETE)
        if (latched) {
            timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
        }
        pendingShuffleOnDetach = false
        phase = SwitcherGesturePhase.SLIDEBAR_OPEN
        mode = SwitcherMode.SLIDEBAR
        morphSpring.snapTo(1f)
        closeSpring.snapTo(0f)
        val resolvedAnchorY = if (rawY.isFinite()) rawY else downRawY
        slidebarAnchorRawY = resolvedAnchorY
        hasScrubbedInSlidebar = false
        ignoreRemainingEdgeTouchStream = latched
        slidebarScrollEngine.recomputeLayout(
            edge = activeEdge,
            items = gestureItems,
            anchorY = resolvedAnchorY,
            bottomUpOrder = activeConfig.bottomUpOrder,
            screenBounds = screenBounds,
            density = density,
            resetScroll = true,
            mruAnchorItemIndex = resolveMruAnchorItemIndex(gestureItems, selectedIndex),
            isLatched = latched,
            showHomeFooter = activeConfig.slidebarHomeButtonEnabled,
            thumbAnchorEnabled = activeConfig.thumbAnchorEnabled,
            widthScale = activeConfig.slidebarWidthScale,
            maxHeightFraction = activeConfig.slidebarMaxHeightFraction,
            itemScale = activeConfig.slidebarItemScale,
            showQuickSearchHeader = activeConfig.slidebarQuickSearchEnabled,
        )
        slidebarScrollEngine.setLatchedInteractive(latched)
        stopFrameClock()
        hapticPerformer.performHaptic(SwitcherHapticCue.DWELL_SLIDEBAR_CLICK)
        if (!latched) {
            scheduleLiveSwitchIfEligible(eventTimeMs)
        }
        publishRenderAndTelemetry(counter = null)
    }

    private fun emitGestureEnd(outcome: GestureEndTraceOutcome) {
        val sink = gestureTraceSink
        if (activeConfig.debugTracingEnabled && sink != null && sink.isEnabled) {
            sink.onGestureEnd(activeEdge, activeRole, outcome)
        }
    }

    private fun cancelActiveGesture(
        counter: TelemetryCounterKind?,
        endOutcome: GestureEndTraceOutcome = GestureEndTraceOutcome.Cancel,
        animateBackArrowReturn: Boolean = false,
    ) {
        timerScheduler.cancelAll()
        stopFrameClock()
        val wasTrackingDiagonal = isDiagonalBackTracking
        val savedDiagEdge = activeEdge
        val savedDiagAnchorY = downRawY
        val savedDiagProgress = lastDiagonalBackProgress
        val savedOriginApp = originForegroundApp
        val savedOriginPkg = originForegroundPackage
        val savedOriginHome = originIsHome
        val hadLive = hasExecutedLiveSwitch
        phase = SwitcherGesturePhase.CANCEL
        onCancelRollback(savedOriginPkg, savedOriginHome, hadLive)
        onCancelRollbackApp?.invoke(savedOriginApp, savedOriginHome, hadLive)
        onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, counter)
        emitGestureEnd(endOutcome)
        resetToIdle()
        if (wasTrackingDiagonal || savedDiagProgress > 0f) {
            onDelegatedBackVisualChanged(
                DelegatedBackVisualState(
                    isActive = false,
                    edge = savedDiagEdge,
                    anchorY = savedDiagAnchorY,
                    progress = 0f,
                    isArmed = false,
                ),
                if (animateBackArrowReturn) savedDiagProgress else null,
            )
        }
    }

    private fun resetToIdle() {
        timerScheduler.cancelAll()
        stopFrameClock()
        phase = SwitcherGesturePhase.IDLE
        mode = SwitcherMode.HIDDEN
        selectedIndex = -1
        gestureItems = emptyList()
        originForegroundPackage = null
        originForegroundApp = null
        originVisibleSplitApps = emptySet()
        originIsHome = false
        slidebarAnchorRawY = Float.NaN
        isDiagonalBackTracking = false
        isDiagonalBackArmed = false
        diagonalTickEmitted = false
        diagonalCancelledByReverse = false
        diagonalDisarmedByHysteresis = false
        horizontalTrackingLocked = false
        quickFlipHoldScheduled = false
        peakDiagonalDistPx = 0f
        lastDiagonalBackProgress = 0f
        shuffleCount = 0
        peakInwardDx = 0f
        hasClearedOriginLimit = false
        isPinnedAtOriginLimit = false
        wallContactRearmed = false
        pendingShuffleOnDetach = false
        wasInCloseRamp = false
        closeThresholdArmed = false
        closeHapticFired = false
        armedVerticalAction = SlideVerticalAction.NONE
        verticalHapticArmedUp = false
        verticalHapticArmedDown = false
        verticalAnchorY = 0f
        swipeUpArmed = false
        swipeDownArmed = false
        verticalGuardOriginY = 0f
        verticalDownOriginGuarded = false
        hasExecutedLiveSwitch = false
        lastLiveSwitchedApp = null
        hasScrubbedInSlidebar = false
        searchHeaderHighlighted = false
        latchedPointerMode = LatchedPointerMode.NONE
        downHitIndex = -1
        downHitIdentity = null
        swipingItemIndex = -1
        swipingItemIdentity = null
        swipingItemOffsetXPx = 0f
        swipingItemArmed = false
        swipeReturning = false
        popoverState = null
        popoverDownAction = null
        popoverDownInside = false
        popoverOpenedDuringCurrentTouch = false
        isQuickSearchOpen = false
        morphSpring.snapTo(0f)
        closeSpring.snapTo(0f)
        swipeReturnSpring.snapTo(0f)
        slidebarScrollEngine.reset()
        onRenderStateChanged(SwitcherRenderState(), SlidebarViewportSnapshot())
        onTelemetryChanged(SwitcherGesturePhase.IDLE, SwitcherMode.HIDDEN, false, null)
    }

    private fun scheduleDwellTimers(baseUptimeMs: Long) {
        val completeMs = activeConfig.slidebarDwellMs
        val startMs = minOf(DWELL_START_MS, completeMs - 40L).coerceAtLeast(40L)
        timerScheduler.scheduleAt(TimerToken.EDGE_DWELL_START, baseUptimeMs + startMs)
        timerScheduler.scheduleAt(TimerToken.EDGE_DWELL_COMPLETE, baseUptimeMs + completeMs)
    }

    private fun scheduleLiveSwitchIfEligible(baseUptimeMs: Long) {
        if (!activeConfig.liveSwitchingEnabled) {
            timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
            return
        }
        if (slidebarScrollEngine.isHomeAnchorSelected || selectedIndex !in gestureItems.indices) {
            timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
            return
        }
        timerScheduler.scheduleAt(TimerToken.LIVE_SWITCH_DEBOUNCE, baseUptimeMs + LIVE_SWITCH_DEBOUNCE_MS)
    }

    private fun ensureFrameClockRunning() {
        if (!ownFrameClockActive || !frameClockDriver.isRunning) {
            ownFrameClockActive = true
            lastFrameTimeNanos = 0L
            frameClockDriver.start(frameTickCallback)
        }
    }

    private fun stopFrameClock() {
        ownFrameClockActive = false
        lastFrameTimeNanos = 0L
        frameClockDriver.stop()
    }

    private fun publishRenderAndTelemetry(counter: TelemetryCounterKind?) {
        val safeSelected = when {
            gestureItems.isEmpty() -> -1
            selectedIndex == -1 -> -1
            else -> selectedIndex.coerceIn(0, gestureItems.lastIndex)
        }
        val safeMorph = morphSpring.value.let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
        val safeClose = closeSpring.value.let { if (it.isFinite()) it.coerceIn(0f, 1f) else 0f }
        val effectiveAnchorY = if (mode == SwitcherMode.SLIDEBAR || mode == SwitcherMode.MORPHING_TO_SLIDEBAR) {
            if (slidebarAnchorRawY.isFinite()) {
                slidebarAnchorRawY
            } else if (downRawY.isFinite()) {
                downRawY
            } else {
                0f
            }
        } else {
            if (downRawY.isFinite()) downRawY else 0f
        }
        val renderState = SwitcherRenderState(
            mode = mode,
            activeEdge = activeEdge,
            items = gestureItems,
            selectedIndex = safeSelected,
            anchorY = effectiveAnchorY,
            bottomUpOrder = activeConfig.bottomUpOrder,
            morphProgress = safeMorph,
            closeGestureProgress = safeClose,
        )
        val cardBounds = SlideCardGeometryMath.computeBounds(
            rawX = lastRawX,
            anchorY = downRawY,
            screenBounds = screenBounds,
            density = density,
            cardScale = activeConfig.slideCardScale,
        )
        val viewport = slidebarScrollEngine.snapshot(
            activeVerticalActionPreview = armedVerticalAction,
            isForceCloseSupported = isForceCloseSupported(),
            slideCardBounds = cardBounds,
            swipingItemIndex = swipingItemIndex,
            swipingItemOffsetXPx = swipingItemOffsetXPx,
            swipingItemArmed = swipingItemArmed,
            popoverState = popoverState,
            showQuickSearchButton = activeConfig.slidebarQuickSearchEnabled,
            isQuickSearchOpen = isQuickSearchOpen,
        )
        onRenderStateChanged(renderState, viewport)
        onTelemetryChanged(phase, mode, slidebarScrollEngine.isLatchedInteractive, counter)
    }

    private fun bottomZoneTopPx(): Float =
        screenBounds.bottom - screenBounds.height * VERTICAL_DOWN_SCREEN_FRACTION

    private fun computeEffectiveSwipeUpThresholdPx(): Float {
        val thresholdPx = dpToPx(activeConfig.swipeUpThresholdDp)
        val physicallyReachablePx = maxOf(
            dpToPx(SWIPE_UP_MIN_REACHABLE_DP),
            verticalAnchorY - (screenBounds.top + dpToPx(SWIPE_UP_TOP_CLEARANCE_DP)),
        )
        return minOf(thresholdPx, physicallyReachablePx)
    }

    private fun computeSwipeUpDisarmThresholdPx(): Float =
        (computeEffectiveSwipeUpThresholdPx() - dpToPx(SWIPE_UP_DISARM_HYSTERESIS_DP))
            .coerceAtLeast(dpToPx(SWIPE_UP_MIN_DISARM_FLOOR_DP))

    private fun reanchorVerticalAxis(rawY: Float) {
        verticalAnchorY = rawY
        swipeUpArmed = false
        swipeDownArmed = false
        verticalHapticArmedUp = false
        verticalHapticArmedDown = false
        verticalDownOriginGuarded = rawY > bottomZoneTopPx()
        verticalGuardOriginY = rawY
    }

    private fun computeEffectiveSwipeDownThresholdPx(): Float {
        val thresholdPx = dpToPx(activeConfig.swipeDownThresholdDp)
        val physicallyReachablePx =
            ((screenBounds.bottom.toFloat() - dpToPx(SWIPE_DOWN_BOTTOM_CLEARANCE_DP)) - verticalAnchorY)
                .coerceAtLeast(dpToPx(SWIPE_DOWN_MIN_REACHABLE_DP))
        return minOf(thresholdPx, physicallyReachablePx)
    }

    private fun computeSwipeDownDisarmThresholdPx(): Float =
        (computeEffectiveSwipeDownThresholdPx() - dpToPx(SWIPE_DOWN_DISARM_HYSTERESIS_DP))
            .coerceAtLeast(dpToPx(SWIPE_DOWN_MIN_DISARM_FLOOR_DP))

    private fun updateSwipeUpArmState(rawY: Float) {
        if (!rawY.isFinite()) return
        val upDeltaPx = verticalAnchorY - rawY
        val effectiveThresholdPx = computeEffectiveSwipeUpThresholdPx()
        val disarmThresholdPx = computeSwipeUpDisarmThresholdPx()
        if (!swipeUpArmed) {
            if (upDeltaPx >= effectiveThresholdPx) {
                swipeUpArmed = true
            }
        } else if (upDeltaPx < disarmThresholdPx) {
            swipeUpArmed = false
            verticalHapticArmedUp = false
        }
    }

    private fun computeReachableBottomOriginPushPx(): Float = minOf(
        dpToPx(VERTICAL_ORIGIN_GUARD_PUSH_DP),
        ((screenBounds.bottom - dpToPx(SWIPE_DOWN_BOTTOM_CLEARANCE_DP)) - verticalGuardOriginY)
            .coerceAtLeast(dpToPx(SWIPE_DOWN_MIN_REACHABLE_DP)),
    )

    private fun updateVerticalOriginGuard(rawY: Float) {
        if (!rawY.isFinite() || !verticalDownOriginGuarded) return
        val bottomBoundary = bottomZoneTopPx()
        val effectiveDownPushPx = computeReachableBottomOriginPushPx()
        val disarmY = verticalAnchorY - computeSwipeUpDisarmThresholdPx()
        val hasAmpleNeutralAboveBottomZone =
            (bottomBoundary - disarmY) >= dpToPx(SWIPE_UP_MIN_NEUTRAL_GAP_ABOVE_BOTTOM_DP)
        val unlockedByNeutralEntry =
            (!swipeUpArmed || activeConfig.swipeUpAction == SlideVerticalAction.NONE) &&
                hasAmpleNeutralAboveBottomZone &&
                rawY <= (bottomBoundary - dpToPx(SWIPE_UP_MIN_NEUTRAL_GAP_ABOVE_BOTTOM_DP))
        val unlockedByDownwardPush = (rawY - verticalGuardOriginY) >= effectiveDownPushPx
        val unlockedByFullDownSwipe = (rawY - verticalAnchorY) >= dpToPx(activeConfig.swipeDownThresholdDp)
        if (unlockedByNeutralEntry || unlockedByDownwardPush || unlockedByFullDownSwipe) {
            verticalDownOriginGuarded = false
        }
    }

    private fun updateSwipeDownArmState(rawY: Float) {
        if (!rawY.isFinite()) return
        if (activeConfig.swipeDownAction == SlideVerticalAction.NONE ||
            (swipeUpArmed && activeConfig.swipeUpAction != SlideVerticalAction.NONE)
        ) {
            swipeDownArmed = false
            verticalHapticArmedDown = false
            return
        }
        if (verticalDownOriginGuarded) {
            swipeDownArmed = false
            verticalHapticArmedDown = false
            return
        }
        val downDeltaPx = rawY - verticalAnchorY
        val effectiveThresholdPx = computeEffectiveSwipeDownThresholdPx()
        val disarmThresholdPx = computeSwipeDownDisarmThresholdPx()
        if (!swipeDownArmed) {
            if (downDeltaPx >= effectiveThresholdPx) {
                swipeDownArmed = true
            }
        } else if (downDeltaPx < disarmThresholdPx) {
            swipeDownArmed = false
            verticalHapticArmedDown = false
        }
    }

    private fun syncVerticalActionForMove(
        rawY: Float,
        eventTimeMs: Long,
        forceLiveSwitchReschedule: Boolean,
    ) {
        updateSwipeUpArmState(rawY)
        updateVerticalOriginGuard(rawY)
        updateSwipeDownArmState(rawY)
        val candidateAction = resolveSpatialVerticalAction()
        if (candidateAction != armedVerticalAction) {
            armedVerticalAction = candidateAction
            if (candidateAction != SlideVerticalAction.NONE) {
                timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
                if (swipeUpArmed &&
                    activeConfig.swipeUpAction != SlideVerticalAction.NONE &&
                    !verticalHapticArmedUp
                ) {
                    verticalHapticArmedUp = true
                    hapticPerformer.performHaptic(SwitcherHapticCue.DIRECTIONAL_ARM_TICK)
                } else if (swipeDownArmed &&
                    !verticalDownOriginGuarded &&
                    activeConfig.swipeDownAction != SlideVerticalAction.NONE &&
                    !verticalHapticArmedDown
                ) {
                    verticalHapticArmedDown = true
                    hapticPerformer.performHaptic(SwitcherHapticCue.DIRECTIONAL_ARM_TICK)
                }
            } else {
                scheduleLiveSwitchIfEligible(eventTimeMs)
            }
        } else if (forceLiveSwitchReschedule && candidateAction == SlideVerticalAction.NONE) {
            scheduleLiveSwitchIfEligible(eventTimeMs)
        }
    }

    private fun resolveSpatialVerticalAction(): SlideVerticalAction = when {
        swipeUpArmed && activeConfig.swipeUpAction != SlideVerticalAction.NONE ->
            activeConfig.swipeUpAction
        swipeDownArmed &&
            !verticalDownOriginGuarded &&
            activeConfig.swipeDownAction != SlideVerticalAction.NONE ->
            activeConfig.swipeDownAction
        else -> SlideVerticalAction.NONE
    }

    private fun resolveQuickFlipTarget(): SwitcherItemModel? {
        val candidate = gestureItems.getOrNull(selectedIndex) ?: return null
        if (!candidate.isAppPair && candidate.primaryProfileKey == originForegroundApp) {
            return null
        }
        return candidate
    }

    private fun updateDiagonalTanCache() {
        val minAngleDeg = activeConfig.diagonalMinAngleDeg.toDouble()
        cachedTanDiagonalMinAngle = tan(Math.toRadians(minAngleDeg)).toFloat()
        val disambigLowDeg = (activeConfig.diagonalMinAngleDeg - DIAGONAL_DISAMBIG_BAND_DEG)
            .coerceAtLeast(15f)
            .toDouble()
        cachedTanDiagonalDisambigLow = tan(Math.toRadians(disambigLowDeg)).toFloat()
    }

    private fun isDiagonalDownEligible(): Boolean =
        activeConfig.diagonalDownAction != EdgeDiagonalAction.NONE &&
            (activeRole == EdgeRole.SLIDE ||
                (activeRole == EdgeRole.SLIDEBAR && activeConfig.diagonalGestureApplyOnSlidebarEdge))

    private fun scheduleQuickFlipHoldOnce(
        deadlineUptimeMs: Long = downTimeMs + QUICK_FLIP_MAX_DURATION_MS + 1L,
    ) {
        if (!quickFlipHoldScheduled) {
            quickFlipHoldScheduled = true
            timerScheduler.scheduleAt(TimerToken.QUICK_FLIP_HOLD, deadlineUptimeMs)
        }
    }

    private fun handleHorizontalEdgeTrackingMove(
        inwardDx: Float,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
    ) {
        val activationPx = dpToPx(ACTIVATION_THRESHOLD_DP)
        if (inwardDx < activationPx) {
            return
        }
        if (activeRole == EdgeRole.SLIDEBAR) {
            enterSlidebarOpen(
                rawY = rawY,
                eventTimeMs = eventTimeMs,
                latched = activeConfig.slidebarOpenDirectlyExpanded,
            )
            return
        }

        val quickFlipTarget = resolveQuickFlipTarget()
        val quickFlipEligible = activeConfig.quickFlipEnabled &&
            shuffleCount == 0 &&
            quickFlipTarget != null
        val elapsedMs = (eventTimeMs - downTimeMs).coerceAtLeast(0L)
        val immediateSlidePx = dpToPx(IMMEDIATE_SLIDE_EXPAND_DP)

        if (quickFlipEligible &&
            elapsedMs <= QUICK_FLIP_MAX_DURATION_MS &&
            inwardDx < immediateSlidePx
        ) {
            scheduleQuickFlipHoldOnce(downTimeMs + QUICK_FLIP_MAX_DURATION_MS + 1L)
        } else {
            enterSlideActive(rawX = rawX, rawY = rawY, eventTimeMs = eventTimeMs)
        }
    }

    private fun updateDiagonalBackTrackingMove(
        inwardDx: Float,
        rawY: Float,
    ) {
        val dy = rawY - downRawY
        if (inwardDx < -dpToPx(4f) || dy < -dpToPx(8f)) {
            diagonalCancelledByReverse = true
            isDiagonalBackArmed = false
            lastDiagonalBackProgress = 0f
            onDelegatedBackVisualChanged(
                DelegatedBackVisualState(
                    isActive = false,
                    edge = activeEdge,
                    anchorY = downRawY,
                    progress = 0f,
                    isArmed = false,
                ),
                null,
            )
            return
        }
        if (diagonalCancelledByReverse) {
            onDelegatedBackVisualChanged(
                DelegatedBackVisualState(
                    isActive = false,
                    edge = activeEdge,
                    anchorY = downRawY,
                    progress = 0f,
                    isArmed = false,
                ),
                null,
            )
            return
        }

        val posInward = inwardDx.coerceAtLeast(0f)
        val posDy = dy.coerceAtLeast(0f)
        val diagDistPx = hypot(posInward, posDy)
        peakDiagonalDistPx = maxOf(peakDiagonalDistPx, diagDistPx)
        val nominalCommitPx = dpToPx(activeConfig.diagonalBackCommitDistanceDp)
        val availBottomSpanPx = ((screenBounds.bottom.toFloat() - dpToPx(DIAGONAL_BOTTOM_CLEARANCE_DP)) - downRawY)
            .coerceAtLeast(dpToPx(12f))
        val bottomReachableCommitPx = (availBottomSpanPx * 1.45f)
            .coerceAtLeast(dpToPx(DIAGONAL_MIN_REACHABLE_COMMIT_DP))
        val effectiveCommitPx = minOf(nominalCommitPx, bottomReachableCommitPx)
            .coerceAtLeast(dpToPx(DIAGONAL_CLASSIFY_RADIUS_DP + 8f))
        val slopPx = dpToPx(DIAGONAL_PROGRESS_SLOP_DP)
        val rawProgress = ((diagDistPx - slopPx) / (effectiveCommitPx - slopPx).coerceAtLeast(1f)).coerceIn(0f, 1f)

        val nearBottomChin = rawY >= (screenBounds.bottom.toFloat() - dpToPx(DIAGONAL_BOTTOM_CHIN_SLIDE_BAND_DP))
        val angleFactor = if (nearBottomChin || isDiagonalBackArmed) {
            1f
        } else {
            val fullFloorDy = posInward * cachedTanDiagonalDisambigLow
            val zeroFloorDy = fullFloorDy * 0.5f
            when {
                posDy >= fullFloorDy -> 1f
                posDy <= zeroFloorDy -> 0f
                else -> ((posDy - zeroFloorDy) / (fullFloorDy - zeroFloorDy).coerceAtLeast(0.001f)).coerceIn(0f, 1f)
            }
        }
        val progress = (rawProgress * angleFactor).coerceIn(0f, 1f)
        lastDiagonalBackProgress = progress

        if (progress >= 1.0f) {
            if (!isDiagonalBackArmed && !diagonalTickEmitted) {
                diagonalTickEmitted = true
                hapticPerformer.performHaptic(SwitcherHapticCue.DELEGATED_BACK_TICK)
            }
            isDiagonalBackArmed = true
            diagonalDisarmedByHysteresis = false
        } else if (isDiagonalBackArmed && progress < DIAGONAL_DISARM_HYSTERESIS_PROGRESS) {
            isDiagonalBackArmed = false
            diagonalTickEmitted = false
            diagonalDisarmedByHysteresis = true
        }

        onDelegatedBackVisualChanged(
            DelegatedBackVisualState(
                isActive = true,
                edge = activeEdge,
                anchorY = downRawY,
                progress = progress,
                isArmed = isDiagonalBackArmed,
            ),
            null,
        )
    }

    private fun computeInwardDx(rawX: Float): Float =
        if (activeEdge == EdgeSide.LEFT) rawX - downRawX else downRawX - rawX

    private fun computeInwardFromEdge(rawX: Float): Float =
        if (activeEdge == EdgeSide.LEFT) rawX - screenBounds.left else screenBounds.right - rawX

    private fun dpToPx(dp: Float): Float = dp * density

    companion object {
        const val ACTIVATION_THRESHOLD_DP: Float = 14f
        const val QUICK_FLIP_MIN_INWARD_DP: Float = 18f
        const val QUICK_FLIP_MAX_DURATION_MS: Long = 80L
        const val IMMEDIATE_SLIDE_EXPAND_DP: Float = 96f
        const val DWELL_MOVEMENT_SLOP_DP: Float = 12f
        const val DWELL_START_MS: Long = 140L
        const val DWELL_COMPLETE_MS: Long = 320L
        const val DWELL_PRE_MORPH_TARGET: Float = 0.38f
        const val LIVE_SWITCH_DEBOUNCE_MS: Long = 110L
        const val SWIPE_UP_DISARM_HYSTERESIS_DP: Float = 16f
        const val SWIPE_UP_MIN_REACHABLE_DP: Float = 24f
        const val SWIPE_UP_TOP_CLEARANCE_DP: Float = 16f
        const val SWIPE_UP_MIN_DISARM_FLOOR_DP: Float = 8f
        const val SWIPE_UP_MIN_NEUTRAL_GAP_ABOVE_BOTTOM_DP: Float = 24f
        const val SWIPE_DOWN_DISARM_HYSTERESIS_DP: Float = 20f
        const val SWIPE_DOWN_MIN_DISARM_FLOOR_DP: Float = 12f
        const val SWIPE_DOWN_BOTTOM_CLEARANCE_DP: Float = 12f
        const val SWIPE_DOWN_MIN_REACHABLE_DP: Float = 16f
        const val VERTICAL_DOWN_SCREEN_FRACTION: Float = 0.20f
        const val VERTICAL_ORIGIN_GUARD_PUSH_DP: Float = 48f
        const val VERTICAL_HAPTIC_REARM_MARGIN_DP: Float = 6f
        const val SLIDEBAR_SCRUB_SLOP_DP: Float = 16f
        const val SLIDEBAR_NEUTRAL_DETACH_DP: Float = 180f
        const val SLIDEBAR_LONG_PRESS_MS: Long = 420L
        const val SLIDEBAR_GESTURE_SLOP_DP: Float = 8f
        const val SLIDEBAR_SWIPE_DISMISS_THRESHOLD_DP: Float = 56f
        const val SLIDEBAR_SWIPE_DISARM_HYSTERESIS_DP: Float = 10f
        const val SLIDEBAR_HORIZONTAL_DOMINANCE_RATIO: Float = 1.25f
        const val DIAGONAL_CLASSIFY_RADIUS_DP: Float = 18f
        const val DIAGONAL_DISAMBIG_RADIUS_DP: Float = 24f
        const val DIAGONAL_DISAMBIG_BAND_DEG: Float = 6f
        const val DIAGONAL_MAX_ANGLE_DEG: Float = 82f
        const val COT_MAX_ANGLE_82_DEG: Float = 0.14054083f
        const val DIAGONAL_MIN_INWARD_DX_DP: Float = 6f
        const val DIAGONAL_PROGRESS_SLOP_DP: Float = 10f
        const val DIAGONAL_MIN_REACHABLE_COMMIT_DP: Float = 28f
        const val DIAGONAL_BOTTOM_CLEARANCE_DP: Float = 8f
        const val DIAGONAL_BOTTOM_CHIN_SLIDE_BAND_DP: Float = 24f
        const val DIAGONAL_DISARM_HYSTERESIS_PROGRESS: Float = 0.72f
        const val DIAGONAL_QUICK_FLICK_MIN_DP: Float = 24f
        const val DIAGONAL_QUICK_FLICK_MAX_MS: Long = 160L
        private const val MAX_DRIFT_RATIO: Float = 1.35f
        private const val DEFAULT_FRAME_NANOS: Long = 8_333_333L

        fun resolveMruAnchorItemIndex(
            items: List<SwitcherItemModel>,
            selectedIdx: Int,
        ): Int {
            if (selectedIdx in items.indices && !items[selectedIdx].isPinned) {
                return selectedIdx
            }
            return items.indexOfFirst { !it.isPinned }
        }

        fun resolveInitialSelectedIndex(
            items: List<SwitcherItemModel>,
            originForegroundPackage: String?,
            quickSwitchTarget: SwitcherItemModel?,
            originIsHome: Boolean = false,
            originForegroundUserId: Int = AppProfileKey.PERSONAL_USER_ID,
            visibleForegroundApps: Set<AppProfileKey> = emptySet(),
        ): Int {
            if (items.isEmpty()) return -1
            if (items.size == 1) return 0
            val activeFgApp = if (!originIsHome) {
                originForegroundPackage
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && !it.contains('@') && it.none(Char::isWhitespace) && originForegroundUserId >= 0 }
                    ?.let { AppProfileKey(it, originForegroundUserId) }
            } else {
                null
            }
            val allVisible = if (originIsHome) {
                emptySet()
            } else {
                LinkedHashSet<AppProfileKey>(1 + visibleForegroundApps.size).apply {
                    if (activeFgApp != null) add(activeFgApp)
                    for (app in visibleForegroundApps) {
                        if (app.userId >= 0) add(app)
                    }
                }
            }
            if (allVisible.size >= 2) {
                fun isSameVisiblePair(item: SwitcherItemModel): Boolean {
                    if (!item.isAppPair || allVisible.size != 2) return false
                    val sec = item.secondaryProfileKey ?: return false
                    return item.primaryProfileKey in allVisible && sec in allVisible
                }
                if (quickSwitchTarget != null) {
                    val splitQuickIdx = items.indexOfFirst {
                        !it.isAppPair &&
                            it.primaryProfileKey == quickSwitchTarget.primaryProfileKey &&
                            it.primaryProfileKey !in allVisible
                    }
                    if (splitQuickIdx >= 0) return splitQuickIdx
                }
                val firstSplitUnpinned = items.indexOfFirst {
                    !it.isPinned && !it.isAppPair && it.primaryProfileKey !in allVisible
                }
                if (firstSplitUnpinned >= 0) return firstSplitUnpinned
                val firstAnyOutsideSplit = items.indexOfFirst { item ->
                    if (item.isAppPair) {
                        !isSameVisiblePair(item)
                    } else {
                        item.primaryProfileKey !in allVisible
                    }
                }
                if (firstAnyOutsideSplit >= 0) return firstAnyOutsideSplit
            }
            if (quickSwitchTarget != null) {
                val exactIdx = items.indexOfFirst {
                    !it.isAppPair &&
                        it.primaryProfileKey == quickSwitchTarget.primaryProfileKey &&
                        (activeFgApp == null || it.primaryProfileKey != activeFgApp)
                }
                if (exactIdx >= 0) return exactIdx
            }
            val firstUnpinnedEligible = items.indexOfFirst {
                !it.isPinned &&
                    !it.isAppPair &&
                    (activeFgApp == null || it.primaryProfileKey != activeFgApp)
            }
            if (firstUnpinnedEligible >= 0) return firstUnpinnedEligible
            if (activeFgApp != null) {
                val firstEligible = items.indexOfFirst { it.isAppPair || it.primaryProfileKey != activeFgApp }
                if (firstEligible >= 0) return firstEligible
            } else if (!originForegroundPackage.isNullOrEmpty()) {
                val originCandidate = originForegroundPackage
                    .trim()
                    .takeIf { it.isNotEmpty() && !it.contains('@') && it.none(Char::isWhitespace) && originForegroundUserId >= 0 }
                    ?.let { AppProfileKey(it, originForegroundUserId) }
                val firstOther = if (originCandidate != null) {
                    items.indexOfFirst { it.primaryProfileKey != originCandidate }
                } else {
                    items.indexOfFirst { it.packageName != originForegroundPackage }
                }
                if (firstOther >= 0) return firstOther
            }
            return 0
        }
    }
}

/**
 * Pure JVM snapshot hub exposed by SwitchrAccessibilityService.companion without retaining
 * Context, Service, View, Repository, or Bitmap references.
 */
open class SwitcherRuntimeHub(
    private val onConfigChanged: (SwitcherConfig) -> Unit = {},
) {
    val configFlow: MutableStateFlow<SwitcherConfig> = MutableStateFlow(SwitcherConfig())
    val telemetryFlow: MutableStateFlow<SwitcherTelemetryState> = MutableStateFlow(SwitcherTelemetryState())
    val privilegedCapabilityFlow: MutableStateFlow<PrivilegedCapabilityState> =
        MutableStateFlow(PrivilegedCapabilityState.StandardOnly)
    val shizukuDiagnosticsFlow: MutableStateFlow<ShizukuDiagnosticsSnapshot> =
        MutableStateFlow(ShizukuDiagnosticsSnapshot())

    fun publishConfig(config: SwitcherConfig) {
        configFlow.value = config
        onConfigChanged(config)
    }

    fun publishPrivilegedCapability(state: PrivilegedCapabilityState) {
        privilegedCapabilityFlow.value = state
    }

    fun publishShizukuDiagnostics(snapshot: ShizukuDiagnosticsSnapshot) {
        shizukuDiagnosticsFlow.value = snapshot
    }

    fun publishPersistenceHealth(isHydrated: Boolean, isPersistenceDegraded: Boolean) {
        telemetryFlow.update { current ->
            current.copy(
                isHydrated = isHydrated,
                isPersistenceDegraded = isPersistenceDegraded,
            )
        }
    }

    fun publishTelemetry(telemetry: SwitcherTelemetryState) {
        telemetryFlow.value = telemetry
    }

    open fun updateTelemetry(transform: (SwitcherTelemetryState) -> SwitcherTelemetryState) {
        telemetryFlow.update(transform)
    }

    fun resetTelemetryCounts() {
        telemetryFlow.update { current ->
            SwitcherTelemetryState(
                isHydrated = current.isHydrated,
                isPersistenceDegraded = current.isPersistenceDegraded,
                activePhase = current.activePhase,
                activeMode = current.activeMode,
                isSlidebarLatched = current.isSlidebarLatched,
            )
        }
    }
}

/**
 * Mutex-serialized repository for [SwitcherConfig] enforcing hydration-before-write and
 * atomic rollback on persistence errors.
 */
class SwitcherConfigRepository(
    private val persistence: SwitcherConfigPersistenceStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onConfigPublished: (SwitcherConfig) -> Unit = {},
    private val onPersistenceHealthChanged: (isHydrated: Boolean, isDegraded: Boolean) -> Unit = { _, _ -> },
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
) {
    private val stateMutex = Mutex()
    private val mutableState = MutableStateFlow(SwitcherConfig())
    val state: StateFlow<SwitcherConfig> = mutableState.asStateFlow()

    private var isHydrated: Boolean = false
    private var isPersistenceDegraded: Boolean = false
    private var committedConfig: SwitcherConfig = SwitcherConfig()
    private var lastPersistenceError: String? = null

    suspend fun hydrate(): SwitcherConfig = withContext(ioDispatcher) {
        stateMutex.withLock {
            ensureHydratedLocked()
            committedConfig
        }
    }

    suspend fun updateConfig(
        transform: (SwitcherConfig) -> SwitcherConfig,
    ): SwitcherConfigMutationResult = withContext(ioDispatcher) {
        stateMutex.withLock {
            if (!ensureHydratedLocked()) {
                return@withLock SwitcherConfigMutationResult.PersistenceFailed(
                    lastPersistenceError ?: "hydration_read_failed",
                )
            }
            val candidate = transform(committedConfig)
            if (candidate == committedConfig && !isPersistenceDegraded) {
                onConfigPublished(committedConfig)
                return@withLock SwitcherConfigMutationResult.Committed
            }
            return@withLock try {
                persistence.writeConfig(candidate)
                committedConfig = candidate
                mutableState.value = candidate
                isPersistenceDegraded = false
                lastPersistenceError = null
                onConfigPublished(candidate)
                onPersistenceHealthChanged(true, false)
                SwitcherConfigMutationResult.Committed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e.message ?: e.javaClass.simpleName
                onErrorLogger("SwitcherConfig persistence failed; rolled back in-memory state", e)
                lastPersistenceError = reason
                SwitcherConfigMutationResult.PersistenceFailed(reason)
            }
        }
    }

    suspend fun resetConfig(): SwitcherConfigMutationResult =
        updateConfig { SwitcherConfig() }

    private suspend fun ensureHydratedLocked(): Boolean {
        if (isHydrated) return true
        return try {
            val diskConfig = persistence.readConfig()
            committedConfig = diskConfig
            mutableState.value = diskConfig
            isHydrated = true
            isPersistenceDegraded = false
            lastPersistenceError = null
            onConfigPublished(diskConfig)
            onPersistenceHealthChanged(true, false)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            onErrorLogger("Failed reading SwitcherConfig DataStore", e)
            isPersistenceDegraded = true
            lastPersistenceError = reason
            onPersistenceHealthChanged(false, true)
            false
        }
    }
}

/**
 * Seam for dispatching outgoing launch/close/global-action work off the 120 Hz UI thread while
 * preserving strict FIFO execution order (LiveSwitch -> CancelRollback / GlobalAction / Commit).
 */
fun interface SwitcherActionExecutor {
    fun enqueue(task: () -> Unit): Boolean

    companion object {
        val INLINE: SwitcherActionExecutor = SwitcherActionExecutor { task ->
            task()
            true
        }
    }
}

/**
 * Pure JVM session-scoped coordinator uniting SwitcherStateMachine, DelegatedBackGestureTracker,
 * SwitcherRenderer, AppSwitcherActionCoordinator, and telemetry hubs.
 */
internal class SwitcherSessionCoordinator(
    private val sessionId: Long,
    private val isSessionActive: (Long) -> Boolean,
    private val renderer: SwitcherRenderer,
    private val actionCoordinator: AppSwitcherActionCoordinator,
    private val triggerRuntimeHub: EdgeTriggerRuntimeHub,
    private val switcherRuntimeHub: SwitcherRuntimeHub,
    private val clock: SwitcherClock,
    private val timerScheduler: GestureTimerScheduler,
    private val frameClockDriver: FrameClockDriver,
    private val hapticPerformer: HapticCuePerformer,
    private val scrollerPort: ScrollerPhysicsPort,
    private val onDelegatedBack: () -> Boolean,
    private val mruSnapshotProvider: () -> MruRuntimeSnapshot,
    private val homePackagesProvider: () -> Set<String>,
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
    private val actionExecutor: SwitcherActionExecutor = SwitcherActionExecutor.INLINE,
    private val uiThreadPoster: (() -> Unit) -> Unit = { it() },
    private val ownPackageName: String = "com.switchr.app",
    private val liveForegroundPackageProvider: () -> String? = { null },
    private val onGestureStarted: () -> Unit = {},
    private val onItemClosed: (SwitcherItemModel) -> Unit = {},
    private val debugTier1Provider: () -> String? = { null },
    private val debugTier2Provider: () -> String? = { null },
    private val gestureTraceSink: SwitcherGestureTraceSink? = null,
    private val liveOriginIsHomeProvider: () -> Boolean = { false },
    private val onLaunchAttemptConfirmed: (
        primaryPackage: String,
        secondaryPackage: String?,
        attemptStartedAtUptimeMs: Long,
    ) -> Unit = { _, _, _ -> },
    private val onGlobalHomeConfirmed: (attemptStartedAtUptimeMs: Long) -> Unit = {},
    private val liveForegroundAppProvider: (() -> AppProfileKey?)? = null,
    private val onLaunchAttemptConfirmedApp: ((
        primaryApp: AppProfileKey,
        secondaryApp: AppProfileKey?,
        attemptStartedAtUptimeMs: Long,
    ) -> Unit)? = null,
    private val isSplitScreenActiveProvider: () -> Boolean = { false },
    private val onTogglePinItem: (EdgeSide, SwitcherItemModel) -> Unit = { _, _ -> },
    private val onRemoveMruItem: (SwitcherItemModel) -> Unit = {},
    private val onOpenAppInfo: (SwitcherItemModel) -> Unit = {},
    private val onSplitScreenLaunchResult: (SplitScreenLaunchOutcome) -> Unit = {},
    private val liveVisibleForegroundAppsProvider: (() -> Set<AppProfileKey>)? = null,
    private val onSplitScreenLaunchResultDetailed: ((
        outcome: SplitScreenLaunchOutcome,
        primaryApp: AppProfileKey,
        secondaryApp: AppProfileKey?,
        originApp: AppProfileKey?,
    ) -> Unit)? = null,
    private val onLaunchAttemptConfirmedWithOriginApp: ((
        primaryApp: AppProfileKey,
        secondaryApp: AppProfileKey?,
        originApp: AppProfileKey?,
        attemptStartedAtUptimeMs: Long,
        isConfirmedSplitEntry: Boolean,
    ) -> Unit)? = null,
    private val liveOriginIsUnresolvedExternalAppProvider: () -> Boolean = { false },
) {
    private val gestureGeneration = AtomicLong(0L)
    @Volatile
    private var confirmedLiveSwitchedGenApp: Pair<Long, AppProfileKey>? = null
    private val backTracker = DelegatedBackGestureTracker()
    private val backArrowSpring = SpringValue1D(
        initialValue = 0f,
        stiffness = SpringValue1D.STIFFNESS_BACK_ARROW,
        dampingRatio = SpringValue1D.DAMPING_CRITICAL,
    )
    private var backSpringFrameClockActive: Boolean = false
    private var lastBackFrameNanos: Long = 0L
    private var backSpringEdge: EdgeSide = EdgeSide.LEFT
    private var backSpringAnchorY: Float = 0f
    private val backSpringCallback = FrameTickCallback { frameTimeNanos ->
        if (!backSpringFrameClockActive) return@FrameTickCallback
        val dt = if (lastBackFrameNanos <= 0L) {
            8_333_333L
        } else {
            (frameTimeNanos - lastBackFrameNanos).coerceAtLeast(0L)
        }
        lastBackFrameNanos = frameTimeNanos
        val running = backArrowSpring.advanceByNanos(dt)
        renderer.renderDelegatedBack(
            DelegatedBackVisualState(
                isActive = running,
                edge = backSpringEdge,
                anchorY = backSpringAnchorY,
                progress = backArrowSpring.value.coerceIn(0f, 1f),
                isArmed = false,
            ),
        )
        if (!running) {
            stopBackArrowFrameClock()
        }
    }

    private fun stopBackArrowFrameClock() {
        if (backSpringFrameClockActive) {
            backSpringFrameClockActive = false
            lastBackFrameNanos = 0L
            frameClockDriver.stop()
        } else {
            lastBackFrameNanos = 0L
        }
    }

    private val stateMachine = SwitcherStateMachine(
        clock = clock,
        timerScheduler = timerScheduler,
        frameClockDriver = frameClockDriver,
        hapticPerformer = hapticPerformer,
        scrollerPort = scrollerPort,
        ownPackageName = ownPackageName,
        liveForegroundPackageProvider = liveForegroundPackageProvider,
        isForceCloseSupported = { actionCoordinator.isForceCloseSupported },
        onRenderStateChanged = { renderState, viewport ->
            renderer.renderFrame(renderState, viewport)
            val latched = renderState.mode == SwitcherMode.SLIDEBAR && viewport.isLatchedInteractive
            renderer.setOverlayInteractive(latched)
        },
        onQuickFlipFeedback = { edge, targetItem ->
            renderer.triggerQuickFlipFeedback(edge, targetItem)
        },
        onCommitAction = { action ->
            executeCommitAction(action)
        },
        onCancelRollbackApp = { originApp, originIsHome, hadLiveSwitch ->
            if (hadLiveSwitch) {
                executeCancelRollback(originApp, originIsHome)
            }
        },
        onLiveSwitchTrigger = { item ->
            executeLiveSwitch(item)
        },
        onTelemetryChanged = { phase, mode, isLatched, counter ->
            publishTelemetry(phase, mode, isLatched, counter)
        },
        debugTier1Provider = debugTier1Provider,
        debugTier2Provider = debugTier2Provider,
        gestureTraceSink = gestureTraceSink,
        liveOriginIsHomeProvider = liveOriginIsHomeProvider,
        liveForegroundAppProvider = liveForegroundAppProvider,
        onCloseUnsupportedFeedback = { edge, targetItem ->
            renderer.triggerCloseUnsupportedFeedback(edge, targetItem)
        },
        liveVisibleForegroundAppsProvider = liveVisibleForegroundAppsProvider,
        onDelegatedBackVisualChanged = { visualState, returnFromProgress ->
            if (!isTornDown) {
                if (returnFromProgress != null) {
                    backSpringEdge = visualState.edge
                    backSpringAnchorY = visualState.anchorY
                    startBackArrowReturnAnimation(returnFromProgress)
                } else if (visualState.isActive) {
                    stopBackArrowFrameClock()
                    backSpringEdge = visualState.edge
                    backSpringAnchorY = visualState.anchorY
                    backArrowSpring.snapTo(visualState.progress)
                    renderer.renderDelegatedBack(visualState)
                } else {
                    stopBackArrowFrameClock()
                    backArrowSpring.snapTo(0f)
                    renderer.renderDelegatedBack(visualState)
                }
            }
        },
        liveOriginIsUnresolvedExternalAppProvider = liveOriginIsUnresolvedExternalAppProvider,
    )

    private var ignoreCurrentEdgeStreamUntilUp: Boolean = false

    private var activeTargetZone: SwipeTargetZone? = null
    private var activeBackRole: EdgeRole = EdgeRole.SLIDE
    private var activeBackDownY: Float = 0f
    private var activeBackZoneTop: Int = 0
    private var activeBackZoneHeight: Int = 0
    private var activeBackScreenHeight: Int = 0
    private var activeSwitcherEdge: EdgeSide = EdgeSide.LEFT
    private var activeSwitcherRole: EdgeRole = EdgeRole.SLIDE
    private var activeSwitcherDownX: Float = 0f
    private var activeSwitcherDownY: Float = 0f
    private var activeSwitcherDownTimeMs: Long = 0L
    private var activeSwitcherLastRawX: Float = 0f
    private var activeSwitcherBounds: ScreenRect = ScreenRect.EMPTY
    private var activeSwitcherScreenHeight: Int = 0
    @Volatile
    private var currentConfig: SwitcherConfig = switcherRuntimeHub.configFlow.value
    private var lastObservedScreenBounds: ScreenRect = ScreenRect.EMPTY
    private var lastTelemetryPhase: SwitcherGesturePhase = SwitcherGesturePhase.IDLE
    private var lastTelemetryMode: SwitcherMode = SwitcherMode.HIDDEN
    private var lastTelemetryLatched: Boolean = false
    @Volatile
    private var isTornDown: Boolean = false

    private val overlayTouchListener = OverlayTouchListener { action, rawX, rawY, eventTimeMs ->
        if (isTornDown || !isSessionStillValid()) return@OverlayTouchListener false
        stateMachine.onLatchedOverlayTouch(action, rawX, rawY, eventTimeMs)
    }

    init {
        renderer.applyVisualConfig(currentConfig)
        renderer.setOverlayTouchListener(overlayTouchListener)
        renderer.updateLaunchableAppsCatalog(mruSnapshotProvider().launchableApps)
        renderer.setQuickSearchCallbacks(
            onAppSelected = { item ->
                if (!isTornDown && isSessionStillValid()) {
                    stateMachine.onQuickSearchAppCommitted(item)
                }
            },
            onDismissRequested = {
                if (!isTornDown && isSessionStillValid()) {
                    stateMachine.onQuickSearchDismissed()
                }
            },
        )
    }

    val isGestureActive: Boolean
        get() = stateMachine.isGestureActive || activeTargetZone != null

    val isQuickSearchOpen: Boolean
        get() = stateMachine.isQuickSearchOpen

    fun onOverlayBackPressed(): Boolean {
        if (isTornDown || !isSessionStillValid()) return false
        return stateMachine.onOverlayBackPressed()
    }

    fun onEdgeTouch(
        edge: EdgeSide,
        role: EdgeRole,
        action: Int,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
        switchrBounds: ScreenRect,
        delegatedBackZones: List<ScreenRect>,
        screenBounds: ScreenRect,
        density: Float,
    ): Boolean {
        if (isTornDown || !isSessionStillValid()) return false

        if (action == OverlayTouchListener.ACTION_DOWN) {
            ignoreCurrentEdgeStreamUntilUp = false
            val resolvedZone = resolveDownZone(rawY, switchrBounds, delegatedBackZones)
            if (resolvedZone == null) {
                activeTargetZone = null
                return false
            }
            activeTargetZone = resolvedZone.zone
            activeBackRole = role
            lastObservedScreenBounds = screenBounds

            if (resolvedZone.zone == SwipeTargetZone.DELEGATED_BACK) {
                if (stateMachine.isGestureActive) {
                    stateMachine.onExternalCancel()
                }
                stopBackArrowFrameClock()
                activeBackDownY = rawY
                activeBackZoneTop = resolvedZone.zoneTop
                activeBackZoneHeight = resolvedZone.zoneHeight
                activeBackScreenHeight = screenBounds.height
                backSpringEdge = edge
                backSpringAnchorY = rawY
                val outcome = backTracker.onDown(edge, rawX, rawY, eventTimeMs, density)
                renderer.renderDelegatedBack(outcome.visualState)
                return true
            }

            stopBackArrowFrameClock()
            backArrowSpring.snapTo(0f)
            backTracker.reset()
            renderer.renderDelegatedBack(DelegatedBackVisualState())
            activeSwitcherEdge = edge
            activeSwitcherRole = role
            activeSwitcherDownX = rawX
            activeSwitcherDownY = rawY
            activeSwitcherLastRawX = rawX
            activeSwitcherDownTimeMs = eventTimeMs
            activeSwitcherBounds = switchrBounds
            activeSwitcherScreenHeight = screenBounds.height
            gestureGeneration.incrementAndGet()
            onGestureStarted()
            stateMachine.onEdgeTouchDown(
                edge = edge,
                role = role,
                rawX = rawX,
                rawY = rawY,
                eventTimeMs = eventTimeMs,
                screenBounds = screenBounds,
                density = density,
                mruSnapshot = mruSnapshotProvider(),
                homePackages = homePackagesProvider(),
                config = currentConfig,
            )
            return true
        }

        if (ignoreCurrentEdgeStreamUntilUp) {
            when (action) {
                OverlayTouchListener.ACTION_MOVE -> return true
                OverlayTouchListener.ACTION_UP -> {
                    ignoreCurrentEdgeStreamUntilUp = false
                    activeTargetZone = null
                    stateMachine.onEdgeTouchUp(rawX, rawY, eventTimeMs)
                    return true
                }
                OverlayTouchListener.ACTION_CANCEL -> {
                    ignoreCurrentEdgeStreamUntilUp = false
                    activeTargetZone = null
                    stateMachine.onEdgeTouchCancel()
                    return true
                }
            }
        }

        val zone = activeTargetZone ?: return false
        return when (zone) {
            SwipeTargetZone.DELEGATED_BACK -> handleDelegatedBackStream(edge, action, rawX, rawY, eventTimeMs)
            SwipeTargetZone.SWITCHER -> {
                when (action) {
                    OverlayTouchListener.ACTION_MOVE -> {
                        if (rawX.isFinite()) activeSwitcherLastRawX = rawX
                        stateMachine.onEdgeTouchMove(rawX, rawY, eventTimeMs)
                        if (stateMachine.isIgnoringRemainingEdgeTouchStream) {
                            ignoreCurrentEdgeStreamUntilUp = true
                            activeTargetZone = null
                        }
                    }
                    OverlayTouchListener.ACTION_UP -> {
                        if (rawX.isFinite()) activeSwitcherLastRawX = rawX
                        activeTargetZone = null
                        stateMachine.onEdgeTouchUp(rawX, rawY, eventTimeMs)
                    }
                    OverlayTouchListener.ACTION_CANCEL -> {
                        activeTargetZone = null
                        stateMachine.onEdgeTouchCancel()
                    }
                }
                true
            }
        }
    }

    fun onTimerTick(token: TimerToken, uptimeMs: Long) {
        if (isTornDown || !isSessionStillValid()) return
        stateMachine.onTimerTick(token, uptimeMs)
        if (stateMachine.isIgnoringRemainingEdgeTouchStream) {
            ignoreCurrentEdgeStreamUntilUp = true
            activeTargetZone = null
        }
    }

    fun onMruSnapshotUpdated(snapshot: MruRuntimeSnapshot) {
        if (isTornDown || !isSessionStillValid()) return
        renderer.updateLaunchableAppsCatalog(snapshot.launchableApps)
        stateMachine.onMruSnapshotUpdated(snapshot)
    }

    fun onSwitcherConfigUpdated(config: SwitcherConfig) {
        currentConfig = config
        if (isTornDown || !isSessionStillValid()) return
        renderer.applyVisualConfig(config)
        stateMachine.onConfigUpdated(config)
    }

    fun onEnvironmentChanged(screenBounds: ScreenRect, suppressedByFullscreen: Boolean) {
        if (isTornDown || !isSessionStillValid()) return
        val boundsChanged = !lastObservedScreenBounds.isEmpty &&
            !screenBounds.isEmpty &&
            screenBounds != lastObservedScreenBounds
        lastObservedScreenBounds = screenBounds
        if (boundsChanged || suppressedByFullscreen) {
            cancelAllActive()
        }
    }

    fun cancelAllActive() {
        ignoreCurrentEdgeStreamUntilUp = false
        activeTargetZone = null
        stopBackArrowFrameClock()
        backTracker.reset()
        backArrowSpring.snapTo(0f)
        renderer.renderDelegatedBack(DelegatedBackVisualState())
        stateMachine.onExternalCancel()
    }

    fun teardown() {
        isTornDown = true
        ignoreCurrentEdgeStreamUntilUp = false
        activeTargetZone = null
        backSpringFrameClockActive = false
        timerScheduler.cancelAll()
        frameClockDriver.stop()
        backTracker.reset()
        backArrowSpring.snapTo(0f)
        stateMachine.onExternalCancel()
        lastTelemetryPhase = SwitcherGesturePhase.IDLE
        lastTelemetryMode = SwitcherMode.HIDDEN
        lastTelemetryLatched = false
        renderer.setQuickSearchCallbacks(onAppSelected = {}, onDismissRequested = {})
        renderer.setOverlayTouchListener(null)
        renderer.setOverlayInteractive(false)
        renderer.dismiss()
    }

    private fun handleDelegatedBackStream(
        edge: EdgeSide,
        action: Int,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
    ): Boolean {
        when (action) {
            OverlayTouchListener.ACTION_MOVE -> {
                val outcome = backTracker.onMove(rawX, rawY)
                if (outcome.emitBackTick) {
                    hapticPerformer.performHaptic(SwitcherHapticCue.DELEGATED_BACK_TICK)
                }
                backArrowSpring.snapTo(outcome.visualState.progress)
                renderer.renderDelegatedBack(outcome.visualState)
            }

            OverlayTouchListener.ACTION_UP -> {
                activeTargetZone = null
                val startProgress = backArrowSpring.value
                val outcome = backTracker.onUp(rawX, rawY, eventTimeMs)
                if (outcome.commitBack) {
                    if (outcome.emitBackTick) {
                        hapticPerformer.performHaptic(SwitcherHapticCue.DELEGATED_BACK_TICK)
                    }
                    if (isSessionStillValid()) {
                        try {
                            onDelegatedBack()
                        } catch (e: Exception) {
                            onErrorLogger("Delegated back failed", e)
                        }
                        val screenRatio = if (activeBackScreenHeight > 0) {
                            (activeBackDownY / activeBackScreenHeight.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0.5f
                        }
                        val zoneRatio = if (activeBackZoneHeight > 0) {
                            ((activeBackDownY - activeBackZoneTop) / activeBackZoneHeight.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0.5f
                        }
                        val vZone = when {
                            screenRatio < 1f / 3f -> VerticalHitZone.TOP
                            screenRatio < 2f / 3f -> VerticalHitZone.UPPER_CENTER
                            else -> VerticalHitZone.CENTER
                        }
                        triggerRuntimeHub.recordSwipe(
                            sessionId = sessionId,
                            capture = EdgeSwipeCapture(
                                edge = edge,
                                targetZone = SwipeTargetZone.DELEGATED_BACK,
                                touchYRatioInScreen = screenRatio,
                                touchYRatioInStrip = zoneRatio,
                                verticalZone = vZone,
                                inwardDeltaXPx = outcome.inwardDeltaXPx,
                                durationMs = outcome.durationMs,
                            ),
                            role = activeBackRole,
                        )
                    }
                    switcherRuntimeHub.updateTelemetry {
                        it.copy(
                            delegatedBackCommits = it.delegatedBackCommits + 1,
                            lastActionSummary = "DELEGATED_BACK(${edge.name})",
                        )
                    }
                } else {
                    switcherRuntimeHub.updateTelemetry {
                        it.copy(
                            delegatedBackCancels = it.delegatedBackCancels + 1,
                            lastActionSummary = "DELEGATED_BACK_CANCEL(${edge.name})",
                        )
                    }
                }
                startBackArrowReturnAnimation(startProgress)
            }

            OverlayTouchListener.ACTION_CANCEL -> {
                activeTargetZone = null
                val startProgress = backArrowSpring.value
                backTracker.onCancel()
                switcherRuntimeHub.updateTelemetry {
                    it.copy(
                        delegatedBackCancels = it.delegatedBackCancels + 1,
                        lastActionSummary = "DELEGATED_BACK_CANCEL(${edge.name})",
                    )
                }
                startBackArrowReturnAnimation(startProgress)
            }
        }
        return true
    }

    private fun startBackArrowReturnAnimation(startProgress: Float) {
        if (startProgress <= 0.01f) {
            backArrowSpring.snapTo(0f)
            renderer.renderDelegatedBack(DelegatedBackVisualState())
            return
        }
        backArrowSpring.snapTo(startProgress)
        backArrowSpring.animateTo(0f)
        if (!frameClockDriver.isRunning) {
            backSpringFrameClockActive = true
            lastBackFrameNanos = 0L
            frameClockDriver.start(backSpringCallback)
        } else {
            backArrowSpring.snapTo(0f)
            renderer.renderDelegatedBack(DelegatedBackVisualState())
        }
    }

    private fun notifyLaunchAttemptConfirmed(
        primary: AppProfileKey,
        secondary: AppProfileKey?,
        attemptUptimeMs: Long,
        originApp: AppProfileKey? = null,
        isConfirmedSplitEntry: Boolean = false,
    ) {
        val originAware = onLaunchAttemptConfirmedWithOriginApp
        if (originAware != null) {
            originAware(primary, secondary, originApp, attemptUptimeMs, isConfirmedSplitEntry)
            return
        }
        val appCallback = onLaunchAttemptConfirmedApp
        if (appCallback != null) {
            appCallback(primary, secondary, attemptUptimeMs)
        } else {
            onLaunchAttemptConfirmed(primary.packageName, secondary?.packageName, attemptUptimeMs)
        }
    }

    private fun executeLiveSwitch(item: SwitcherItemModel): Boolean {
        if (isTornDown || !isSessionStillValid()) return false
        val gen = gestureGeneration.get()
        val transitionMode = currentConfig.appLaunchTransitionMode
        if (actionExecutor === SwitcherActionExecutor.INLINE) {
            return try {
                val res = actionCoordinator.switchToItem(item, transitionMode)
                val launched = res is LaunchAppResult.Launched
                if (launched && !item.isAppPair) {
                    confirmedLiveSwitchedGenApp = gen to item.primaryProfileKey
                }
                launched
            } catch (e: Exception) {
                onErrorLogger("Live switch failed for ${item.primaryProfileKey.toDiagnosticToken()}", e)
                false
            }
        }
        return actionExecutor.enqueue {
            if (isTornDown || !isSessionStillValid()) return@enqueue
            try {
                val res = actionCoordinator.switchToItem(item, transitionMode)
                if (res is LaunchAppResult.Launched && !item.isAppPair) {
                    confirmedLiveSwitchedGenApp = gen to item.primaryProfileKey
                }
            } catch (e: Exception) {
                onErrorLogger("Live switch failed for ${item.primaryProfileKey.toDiagnosticToken()}", e)
            }
        }
    }

    private fun executeCancelRollback(originForegroundApp: AppProfileKey?, originIsHome: Boolean) {
        if (isTornDown || !isSessionStillValid()) return
        val transitionMode = currentConfig.appLaunchTransitionMode
        val replacedByRollback = confirmedLiveSwitchedGenApp?.second?.takeIf { it != originForegroundApp }
        actionExecutor.enqueue {
            if (isTornDown || !isSessionStillValid()) return@enqueue
            val attemptUptimeMs = clock.nowUptimeMs()
            try {
                if (originIsHome) {
                    val res = actionCoordinator.performSystemAction(SystemGlobalAction.HOME)
                    if (res is SystemActionResult.Performed) {
                        onGlobalHomeConfirmed(attemptUptimeMs)
                    }
                } else if (originForegroundApp != null) {
                    val res = actionCoordinator.switchToApp(
                        packageName = originForegroundApp.packageName,
                        transitionMode = transitionMode,
                        userId = originForegroundApp.userId,
                    )
                    if (res is LaunchAppResult.Launched) {
                        notifyLaunchAttemptConfirmed(
                            primary = originForegroundApp,
                            secondary = null,
                            attemptUptimeMs = attemptUptimeMs,
                            originApp = replacedByRollback,
                        )
                    }
                }
            } catch (e: Exception) {
                onErrorLogger("Live switch cancel rollback failed", e)
            }
        }
    }

    private fun executeCommitAction(action: SwitcherCommitAction) {
        if (isTornDown || !isSessionStillValid()) return
        val closesOverlay = when (action) {
            SwitcherCommitAction.None,
            is SwitcherCommitAction.CloseSlidebarItem,
            is SwitcherCommitAction.RemoveSlidebarMruItem,
            is SwitcherCommitAction.TogglePinItem,
            -> false

            is SwitcherCommitAction.QuickFlip,
            is SwitcherCommitAction.LaunchItem,
            is SwitcherCommitAction.CloseItem,
            is SwitcherCommitAction.OpenItemInSplitScreen,
            is SwitcherCommitAction.OpenAppInfo,
            is SwitcherCommitAction.LaunchQuickSearchApp,
            is SwitcherCommitAction.GlobalAction,
            -> true
        }
        if (closesOverlay) {
            renderer.setOverlayInteractive(false)
        }
        if (action != SwitcherCommitAction.None) {
            recordSwitcherCommitSwipe()
        }
        val gen = gestureGeneration.get()
        val transitionMode = currentConfig.appLaunchTransitionMode
        val gestureOriginApp = stateMachine.activeOriginForegroundApp
        when (action) {
            SwitcherCommitAction.None -> Unit

            is SwitcherCommitAction.QuickFlip -> {
                actionExecutor.enqueue {
                    if (isTornDown || !isSessionStillValid()) return@enqueue
                    val attemptUptimeMs = clock.nowUptimeMs()
                    try {
                        if (action.targetItem.isAppPair) {
                            val splitOutcome = actionCoordinator.launchAppPairInSplitScreen(
                                item = action.targetItem,
                                isAlreadyMultiWindow = isSplitScreenActiveProvider(),
                                transitionMode = transitionMode,
                            )
                            handleSplitScreenLaunchOutcome(
                                targetItem = action.targetItem,
                                splitOutcome = splitOutcome,
                                attemptUptimeMs = attemptUptimeMs,
                                originApp = gestureOriginApp,
                            )
                        } else if (actionCoordinator.switchToItem(action.targetItem, transitionMode) is LaunchAppResult.Launched) {
                            notifyLaunchAttemptConfirmed(
                                primary = action.targetItem.primaryProfileKey,
                                secondary = null,
                                attemptUptimeMs = attemptUptimeMs,
                                originApp = gestureOriginApp,
                            )
                        }
                    } catch (e: Exception) {
                        onErrorLogger("QuickFlip launch failed for ${action.targetItem.primaryProfileKey.toDiagnosticToken()}", e)
                    }
                    recordSummary("QUICK_FLIP -> ${action.targetItem.primaryProfileKey.toDiagnosticToken()}")
                }
            }

            is SwitcherCommitAction.LaunchItem -> {
                val commitAtUptimeMs = clock.nowUptimeMs()
                actionExecutor.enqueue {
                    if (isTornDown || !isSessionStillValid()) return@enqueue
                    val alreadyConfirmed = action.alreadyLiveSwitched &&
                        !action.item.isAppPair &&
                        confirmedLiveSwitchedGenApp == (gen to action.item.primaryProfileKey)
                    if (!alreadyConfirmed) {
                        val attemptUptimeMs = clock.nowUptimeMs()
                        try {
                            if (action.item.isAppPair) {
                                val splitOutcome = actionCoordinator.launchAppPairInSplitScreen(
                                    item = action.item,
                                    isAlreadyMultiWindow = isSplitScreenActiveProvider(),
                                    transitionMode = transitionMode,
                                )
                                handleSplitScreenLaunchOutcome(
                                    targetItem = action.item,
                                    splitOutcome = splitOutcome,
                                    attemptUptimeMs = attemptUptimeMs,
                                    originApp = gestureOriginApp,
                                )
                            } else if (actionCoordinator.switchToItem(action.item, transitionMode) is LaunchAppResult.Launched) {
                                notifyLaunchAttemptConfirmed(
                                    primary = action.item.primaryProfileKey,
                                    secondary = null,
                                    attemptUptimeMs = attemptUptimeMs,
                                    originApp = gestureOriginApp,
                                )
                            }
                        } catch (e: Exception) {
                            onErrorLogger("LaunchItem failed for ${action.item.primaryProfileKey.toDiagnosticToken()}", e)
                        }
                    } else {
                        notifyLaunchAttemptConfirmed(
                            primary = action.item.primaryProfileKey,
                            secondary = null,
                            attemptUptimeMs = commitAtUptimeMs,
                            originApp = gestureOriginApp,
                        )
                    }
                    recordSummary(
                        if (alreadyConfirmed) {
                            "COMMIT_LIVE -> ${action.item.primaryProfileKey.toDiagnosticToken()}"
                        } else {
                            "COMMIT -> ${action.item.primaryProfileKey.toDiagnosticToken()}"
                        },
                    )
                }
            }

            is SwitcherCommitAction.CloseItem -> {
                actionExecutor.enqueue {
                    if (isTornDown || !isSessionStillValid()) return@enqueue
                    val closeResult = try {
                        actionCoordinator.closeItem(action.targetItem)
                    } catch (e: Exception) {
                        onErrorLogger("CloseItem failed for ${action.targetItem.primaryProfileKey.toDiagnosticToken()}", e)
                        CloseAppResult.FailedSafe(action.targetItem.packageName, e.javaClass.simpleName)
                    }
                    if (closeResult is CloseAppResult.UnsupportedInStandardMode) {
                        uiThreadPoster {
                            if (!isTornDown && isSessionStillValid()) {
                                renderer.triggerCloseUnsupportedFeedback(action.edge, action.targetItem)
                            }
                        }
                    } else if (closeResult is CloseAppResult.Closed) {
                        onItemClosed(action.targetItem)
                    }
                    recordSummary("CLOSE_APP(${action.targetItem.primaryProfileKey.toDiagnosticToken()}) -> ${closeResult.javaClass.simpleName}")
                }
            }

            is SwitcherCommitAction.CloseSlidebarItem -> {
                actionExecutor.enqueue {
                    if (isTornDown || !isSessionStillValid()) return@enqueue
                    val closeResult = try {
                        actionCoordinator.closeItem(action.targetItem)
                    } catch (e: Exception) {
                        onErrorLogger("CloseSlidebarItem failed for ${action.targetItem.primaryProfileKey.toDiagnosticToken()}", e)
                        CloseAppResult.FailedSafe(action.targetItem.packageName, e.javaClass.simpleName)
                    }
                    if (closeResult is CloseAppResult.UnsupportedInStandardMode) {
                        uiThreadPoster {
                            if (!isTornDown && isSessionStillValid()) {
                                renderer.triggerCloseUnsupportedFeedback(action.edge, action.targetItem)
                            }
                        }
                    } else if (closeResult is CloseAppResult.Closed) {
                        onItemClosed(action.targetItem)
                    }
                    recordSummary("CLOSE_SLIDEBAR_APP(${action.targetItem.primaryProfileKey.toDiagnosticToken()}) -> ${closeResult.javaClass.simpleName}")
                }
            }

            is SwitcherCommitAction.RemoveSlidebarMruItem -> {
                onRemoveMruItem(action.targetItem)
                recordSummary("REMOVE_SLIDEBAR_MRU(${action.targetItem.primaryProfileKey.toDiagnosticToken()})")
            }

            is SwitcherCommitAction.TogglePinItem -> {
                onTogglePinItem(action.edge, action.targetItem)
                recordSummary("TOGGLE_PIN(${action.edge.name}:${action.targetItem.primaryProfileKey.toDiagnosticToken()})")
            }

            is SwitcherCommitAction.OpenItemInSplitScreen -> {
                actionExecutor.enqueue {
                    if (isTornDown || !isSessionStillValid()) return@enqueue
                    val attemptUptimeMs = clock.nowUptimeMs()
                    val splitOutcome = try {
                        if (action.targetItem.isAppPair) {
                            actionCoordinator.launchAppPairInSplitScreen(
                                item = action.targetItem,
                                isAlreadyMultiWindow = isSplitScreenActiveProvider(),
                                transitionMode = transitionMode,
                            )
                        } else {
                            actionCoordinator.launchSingleAppInSplitScreen(
                                packageName = action.targetItem.packageName,
                                isAlreadyMultiWindow = isSplitScreenActiveProvider(),
                                transitionMode = transitionMode,
                                userId = action.targetItem.userId,
                                activityName = action.targetItem.activityName,
                                originPackageName = action.originForegroundApp?.packageName,
                                originUserId = action.originForegroundApp?.userId ?: AppProfileKey.PERSONAL_USER_ID,
                            )
                        }
                    } catch (e: Exception) {
                        onErrorLogger("OpenItemInSplitScreen failed for ${action.targetItem.primaryProfileKey.toDiagnosticToken()}", e)
                        null
                    }
                    if (splitOutcome != null) {
                        handleSplitScreenLaunchOutcome(
                            targetItem = action.targetItem,
                            splitOutcome = splitOutcome,
                            attemptUptimeMs = attemptUptimeMs,
                            originApp = action.originForegroundApp ?: gestureOriginApp,
                        )
                    }
                    recordSummary("SPLIT_SCREEN(${action.targetItem.primaryProfileKey.toDiagnosticToken()}) -> ${splitOutcome?.degradationReason?.name}")
                }
            }

            is SwitcherCommitAction.OpenAppInfo -> {
                onOpenAppInfo(action.targetItem)
                recordSummary("APP_INFO(${action.targetItem.primaryProfileKey.toDiagnosticToken()})")
            }

            is SwitcherCommitAction.LaunchQuickSearchApp -> {
                actionExecutor.enqueue {
                    if (isTornDown || !isSessionStillValid()) return@enqueue
                    val attemptUptimeMs = clock.nowUptimeMs()
                    val launchRes = try {
                        actionCoordinator.switchToItem(action.targetItem, transitionMode)
                    } catch (e: Exception) {
                        onErrorLogger("QuickSearch launch failed for ${action.targetItem.primaryProfileKey.toDiagnosticToken()}", e)
                        null
                    }
                    if (launchRes is LaunchAppResult.Launched) {
                        notifyLaunchAttemptConfirmed(
                            primary = action.targetItem.primaryProfileKey,
                            secondary = action.targetItem.secondaryProfileKey,
                            attemptUptimeMs = attemptUptimeMs,
                            originApp = gestureOriginApp,
                        )
                    }
                    recordSummary("QUICK_SEARCH -> ${action.targetItem.primaryProfileKey.toDiagnosticToken()}")
                }
            }

            is SwitcherCommitAction.GlobalAction -> {
                actionExecutor.enqueue {
                    if (isTornDown || !isSessionStillValid()) return@enqueue
                    val attemptUptimeMs = clock.nowUptimeMs()
                    val res = try {
                        actionCoordinator.performSystemAction(action.action)
                    } catch (e: Exception) {
                        onErrorLogger("GlobalAction ${action.action.name} failed", e)
                        SystemActionResult.UnsupportedOrRejected(action.action)
                    }
                    if (action.action == SystemGlobalAction.HOME && res is SystemActionResult.Performed) {
                        onGlobalHomeConfirmed(attemptUptimeMs)
                    }
                    val suffix = if (res is SystemActionResult.Performed) "OK" else res.javaClass.simpleName
                    recordSummary("GLOBAL(${action.action.name}) -> $suffix")
                }
            }
        }
    }

    private fun recordSwitcherCommitSwipe() {
        val screenRatio = if (activeSwitcherScreenHeight > 0) {
            (activeSwitcherDownY / activeSwitcherScreenHeight.toFloat()).coerceIn(0f, 1f)
        } else {
            0.5f
        }
        val stripRatio = if (!activeSwitcherBounds.isEmpty && activeSwitcherBounds.height > 0) {
            ((activeSwitcherDownY - activeSwitcherBounds.top) / activeSwitcherBounds.height.toFloat()).coerceIn(0f, 1f)
        } else {
            0.5f
        }
        val vZone = when {
            screenRatio < 1f / 3f -> VerticalHitZone.TOP
            screenRatio < 2f / 3f -> VerticalHitZone.UPPER_CENTER
            else -> VerticalHitZone.CENTER
        }
        val inwardDx = if (activeSwitcherEdge == EdgeSide.LEFT) {
            (activeSwitcherLastRawX - activeSwitcherDownX).coerceAtLeast(0f)
        } else {
            (activeSwitcherDownX - activeSwitcherLastRawX).coerceAtLeast(0f)
        }
        val durationMs = (clock.nowUptimeMs() - activeSwitcherDownTimeMs).coerceAtLeast(0L)
        triggerRuntimeHub.recordSwipe(
            sessionId = sessionId,
            capture = EdgeSwipeCapture(
                edge = activeSwitcherEdge,
                targetZone = SwipeTargetZone.SWITCHER,
                touchYRatioInScreen = screenRatio,
                touchYRatioInStrip = stripRatio,
                verticalZone = vZone,
                inwardDeltaXPx = inwardDx,
                durationMs = durationMs,
            ),
            role = activeSwitcherRole,
        )
    }

    private fun handleSplitScreenLaunchOutcome(
        targetItem: SwitcherItemModel,
        splitOutcome: SplitScreenLaunchOutcome,
        attemptUptimeMs: Long,
        originApp: AppProfileKey? = null,
    ) {
        onSplitScreenLaunchResult(splitOutcome)
        onSplitScreenLaunchResultDetailed?.invoke(
            splitOutcome,
            targetItem.primaryProfileKey,
            targetItem.secondaryProfileKey,
            originApp,
        )
        if (splitOutcome.degradationReason == SplitScreenDegradationReason.TOGGLE_SPLIT_REJECTED_FROM_FULLSCREEN) {
            uiThreadPoster {
                if (!isTornDown && isSessionStillValid()) {
                    renderer.triggerSplitScreenUnsupportedFeedback(targetItem)
                }
            }
        }
        if (splitOutcome.primaryResult is LaunchAppResult.Launched) {
            val confirmedSecondary = targetItem.secondaryProfileKey?.takeIf {
                splitOutcome.secondaryResult is LaunchAppResult.Launched && splitOutcome.splitEntryConfirmed
            }
            notifyLaunchAttemptConfirmed(
                primary = targetItem.primaryProfileKey,
                secondary = confirmedSecondary,
                attemptUptimeMs = attemptUptimeMs,
                originApp = originApp,
                isConfirmedSplitEntry = splitOutcome.splitEntryConfirmed,
            )
        }
    }

    private fun recordSummary(summary: String) {
        switcherRuntimeHub.updateTelemetry { it.copy(lastActionSummary = summary) }
    }

    private fun publishTelemetry(
        phase: SwitcherGesturePhase,
        mode: SwitcherMode,
        isLatched: Boolean,
        counter: TelemetryCounterKind?,
    ) {
        if (counter == null &&
            phase == lastTelemetryPhase &&
            mode == lastTelemetryMode &&
            isLatched == lastTelemetryLatched
        ) {
            return
        }
        lastTelemetryPhase = phase
        lastTelemetryMode = mode
        lastTelemetryLatched = isLatched
        switcherRuntimeHub.updateTelemetry { current ->
            current.copy(
                activePhase = phase,
                activeMode = mode,
                isSlidebarLatched = isLatched,
                quickFlipCommits = current.quickFlipCommits +
                    if (counter == TelemetryCounterKind.QUICK_FLIP) 1 else 0,
                slideCommits = current.slideCommits +
                    if (counter == TelemetryCounterKind.SLIDE) 1 else 0,
                slidebarCommits = current.slidebarCommits +
                    if (counter == TelemetryCounterKind.SLIDEBAR) 1 else 0,
                closeAttempts = current.closeAttempts +
                    if (counter == TelemetryCounterKind.CLOSE_ATTEMPT) 1 else 0,
                liveSwitchesExecuted = current.liveSwitchesExecuted +
                    if (counter == TelemetryCounterKind.LIVE_SWITCH) 1 else 0,
                liveRollbacksExecuted = current.liveRollbacksExecuted +
                    if (counter == TelemetryCounterKind.LIVE_ROLLBACK) 1 else 0,
                delegatedBackCommits = current.delegatedBackCommits +
                    if (counter == TelemetryCounterKind.DIAGONAL_BACK) 1 else 0,
                delegatedBackCancels = current.delegatedBackCancels +
                    if (counter == TelemetryCounterKind.DIAGONAL_BACK_CANCEL) 1 else 0,
                lastActionSummary = when (counter) {
                    TelemetryCounterKind.DIAGONAL_BACK -> "DIAGONAL_BACK(${activeSwitcherEdge.name})"
                    TelemetryCounterKind.DIAGONAL_BACK_CANCEL -> "DIAGONAL_BACK_CANCEL(${activeSwitcherEdge.name})"
                    else -> current.lastActionSummary
                },
            )
        }
    }

    private fun isSessionStillValid(): Boolean =
        sessionId > 0L && isSessionActive(sessionId)

    private data class ResolvedZoneHit(
        val zone: SwipeTargetZone,
        val zoneTop: Int,
        val zoneHeight: Int,
    )

    private fun resolveDownZone(
        rawY: Float,
        switchrBounds: ScreenRect,
        delegatedBackZones: List<ScreenRect>,
    ): ResolvedZoneHit? {
        if (!rawY.isFinite()) return null
        var hasBackBelow = false
        for (i in 0 until delegatedBackZones.size) {
            val z = delegatedBackZones[i]
            if (!z.isEmpty && !switchrBounds.isEmpty && z.top >= switchrBounds.bottom) {
                hasBackBelow = true
                break
            }
        }
        val inSwitcher = !switchrBounds.isEmpty &&
            rawY >= switchrBounds.top.toFloat() &&
            if (hasBackBelow) rawY < switchrBounds.bottom.toFloat() else rawY <= switchrBounds.bottom.toFloat()
        if (inSwitcher) {
            return ResolvedZoneHit(
                zone = SwipeTargetZone.SWITCHER,
                zoneTop = switchrBounds.top,
                zoneHeight = switchrBounds.height,
            )
        }
        for (i in 0 until delegatedBackZones.size) {
            val z = delegatedBackZones[i]
            if (!z.isEmpty && rawY >= z.top.toFloat() && rawY <= z.bottom.toFloat()) {
                return ResolvedZoneHit(
                    zone = SwipeTargetZone.DELEGATED_BACK,
                    zoneTop = z.top,
                    zoneHeight = z.height,
                )
            }
        }
        return null
    }
}
