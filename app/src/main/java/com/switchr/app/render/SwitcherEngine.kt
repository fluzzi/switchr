package com.switchr.app.render

import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherMode
import com.switchr.app.model.SwitcherRenderState
import com.switchr.app.mru.AppSwitcherActionCoordinator
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.SystemActionResult
import com.switchr.app.mru.SystemGlobalAction
import com.switchr.app.privileged.CloseAppResult
import com.switchr.app.privileged.LaunchAppResult
import com.switchr.app.trigger.EdgeRole
import com.switchr.app.trigger.EdgeSwipeCapture
import com.switchr.app.trigger.EdgeTriggerRuntimeHub
import com.switchr.app.trigger.ScreenRect
import com.switchr.app.trigger.SwipeTargetZone
import com.switchr.app.trigger.VerticalHitZone
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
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
 * Shared pure JVM bounds of the horizontally-tracking, vertically-locked Slide card.
 */
data class SlideCardBounds(
    val leftPx: Float = 0f,
    val topPx: Float = 0f,
    val rightPx: Float = 0f,
    val bottomPx: Float = 0f,
)

object SlideCardGeometryMath {
    const val CARD_WIDTH_DP: Float = 148f
    const val CARD_HEIGHT_DP: Float = 160f
    const val CARD_HORIZONTAL_MARGIN_DP: Float = 12f
    const val CARD_VERTICAL_SAFE_MARGIN_DP: Float = 48f

    fun computeBounds(
        rawX: Float,
        anchorY: Float,
        screenBounds: ScreenRect,
        density: Float,
    ): SlideCardBounds {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        val safeRawX = if (rawX.isFinite()) rawX else (screenBounds.left + screenBounds.width * 0.5f)
        val safeAnchorY = if (anchorY.isFinite()) anchorY else (screenBounds.top + screenBounds.height * 0.5f)
        val cardW = CARD_WIDTH_DP * safeDensity
        val cardH = CARD_HEIGHT_DP * safeDensity
        val horizMargin = CARD_HORIZONTAL_MARGIN_DP * safeDensity
        val vertMargin = CARD_VERTICAL_SAFE_MARGIN_DP * safeDensity

        val minLeft = screenBounds.left + horizMargin
        val maxLeft = (screenBounds.right - cardW - horizMargin).coerceAtLeast(minLeft)
        val leftPx = (safeRawX - cardW * 0.5f).coerceIn(minLeft, maxLeft)
        val rightPx = leftPx + cardW

        val safeTop = (screenBounds.top + vertMargin).coerceAtMost(screenBounds.bottom.toFloat())
        val safeBottom = (screenBounds.bottom - cardH - vertMargin).coerceAtLeast(safeTop)
        val topPx = (safeAnchorY - cardH * 0.5f).coerceIn(safeTop, safeBottom)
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
 * Shared pure JVM layout geometry math for middle-anchored circular Slidebar capsule,
 * item slots, dual ring dividers, and fixed Home anchor.
 */
object SlidebarGeometryMath {
    const val CAPSULE_EDGE_MARGIN_DP: Float = 12f
    const val CAPSULE_WIDTH_DP: Float = 64f
    const val CAPSULE_PADDING_VERTICAL_DP: Float = 10f
    const val ITEM_SLOT_HEIGHT_DP: Float = 56f
    const val SECTION_DIVIDER_HEIGHT_DP: Float = 9f
    const val HOME_FOOTER_HEIGHT_DP: Float = 52f
    const val SCREEN_VERTICAL_SAFE_MARGIN_DP: Float = 16f
    const val MAX_CAPSULE_HEIGHT_DP: Float = 520f
    const val MAX_CAPSULE_SCREEN_HEIGHT_FRACTION: Float = 0.72f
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

    fun computeMetrics(
        edge: EdgeSide,
        items: List<SwitcherItemModel>,
        anchorY: Float,
        bottomUpOrder: Boolean,
        screenBounds: ScreenRect,
        density: Float,
    ): SlidebarLayoutMetrics {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        val safeAnchorY = if (anchorY.isFinite()) anchorY else (screenBounds.top + screenBounds.height * 0.5f)
        val itemSlotHeightPx = ITEM_SLOT_HEIGHT_DP * safeDensity
        val dividerHeightPx = SECTION_DIVIDER_HEIGHT_DP * safeDensity
        val paddingPx = CAPSULE_PADDING_VERTICAL_DP * safeDensity
        val homeFooterHeightPx = HOME_FOOTER_HEIGHT_DP * safeDensity
        val capsuleWidthPx = CAPSULE_WIDTH_DP * safeDensity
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

        val isCircular = items.size >= 2
        val pinnedCount = countPinnedItems(items)
        val hasDivider = isCircular && pinnedCount > 0 && pinnedCount < items.size
        val dividerCount = if (hasDivider) 2 else 0
        val cycleHeightPx = when {
            items.isEmpty() -> 0f
            !isCircular -> itemSlotHeightPx
            else -> items.size * itemSlotHeightPx + dividerCount * dividerHeightPx
        }
        val appsContentHeightPx = cycleHeightPx

        val safeMarginPx = SCREEN_VERTICAL_SAFE_MARGIN_DP * safeDensity
        val minCapsuleHeightPx = homeFooterHeightPx + paddingPx * 2f
        val safeTop = (screenBounds.top + safeMarginPx).coerceAtMost(screenBounds.bottom.toFloat())
        val safeBottom = (screenBounds.bottom - safeMarginPx).coerceAtLeast(safeTop + minCapsuleHeightPx)
        val availableScreenH = (safeBottom - safeTop).coerceAtLeast(minCapsuleHeightPx)
        val maxAllowedCapsuleH = minOf(
            MAX_CAPSULE_HEIGHT_DP * safeDensity,
            availableScreenH,
            screenBounds.height * MAX_CAPSULE_SCREEN_HEIGHT_FRACTION,
        ).coerceAtLeast(minCapsuleHeightPx)

        val idealAppsAreaPx = if (items.size <= 1) itemSlotHeightPx else cycleHeightPx
        val idealCapsuleH = paddingPx * 2f + idealAppsAreaPx + homeFooterHeightPx
        val capsuleHeightPx = minOf(idealCapsuleH, maxAllowedCapsuleH).coerceAtLeast(minCapsuleHeightPx)
        val viewportHeightPx = (capsuleHeightPx - paddingPx * 2f - homeFooterHeightPx).coerceAtLeast(0f)
        val maxScrollPx = if (isCircular) (cycleHeightPx - viewportHeightPx).coerceAtLeast(0f) else 0f

        val desiredTop = safeAnchorY - (paddingPx + viewportHeightPx * 0.5f)
        val maxCapsuleTop = (safeBottom - capsuleHeightPx).coerceAtLeast(safeTop)
        val capsuleTopPx = desiredTop.coerceIn(safeTop, maxCapsuleTop)
        val capsuleBottomPx = capsuleTopPx + capsuleHeightPx
        val viewportTopPx = capsuleTopPx + paddingPx
        val viewportBottomPx = (capsuleBottomPx - homeFooterHeightPx - paddingPx).coerceAtLeast(viewportTopPx)
        val homeFooterTopPx = (capsuleBottomPx - homeFooterHeightPx).coerceAtLeast(viewportBottomPx)

        return SlidebarLayoutMetrics(
            capsuleLeftPx = capsuleLeftPx,
            capsuleTopPx = capsuleTopPx,
            capsuleRightPx = capsuleRightPx,
            capsuleBottomPx = capsuleBottomPx,
            viewportTopPx = viewportTopPx,
            viewportBottomPx = viewportBottomPx,
            homeFooterTopPx = homeFooterTopPx,
            homeFooterHeightPx = homeFooterHeightPx,
            paddingPx = paddingPx,
            itemSlotHeightPx = itemSlotHeightPx,
            dividerHeightPx = dividerHeightPx,
            pinnedCount = pinnedCount,
            hasDivider = hasDivider,
            itemCount = items.size,
            bottomUpOrder = bottomUpOrder,
            appsContentHeightPx = appsContentHeightPx,
            viewportHeightPx = viewportHeightPx,
            maxScrollPx = maxScrollPx,
            density = safeDensity,
            isCircular = isCircular,
            cycleHeightPx = cycleHeightPx,
        )
    }
}

data class SlidebarLayoutMetrics(
    val capsuleLeftPx: Float = 0f,
    val capsuleTopPx: Float = 0f,
    val capsuleRightPx: Float = 0f,
    val capsuleBottomPx: Float = 0f,
    val viewportTopPx: Float = 0f,
    val viewportBottomPx: Float = 0f,
    val homeFooterTopPx: Float = 0f,
    val homeFooterHeightPx: Float = 0f,
    val paddingPx: Float = 0f,
    val itemSlotHeightPx: Float = 0f,
    val dividerHeightPx: Float = 0f,
    val pinnedCount: Int = 0,
    val hasDivider: Boolean = false,
    val itemCount: Int = 0,
    val bottomUpOrder: Boolean = false,
    val appsContentHeightPx: Float = 0f,
    val viewportHeightPx: Float = 0f,
    val maxScrollPx: Float = 0f,
    val density: Float = 1f,
    val isCircular: Boolean = false,
    val cycleHeightPx: Float = 0f,
) {
    fun slotTopInCyclePx(index: Int): Float {
        if (index !in 0 until itemCount) return 0f
        if (!isCircular) return 0f
        return if (!bottomUpOrder) {
            val dividerOffset = if (hasDivider && index >= pinnedCount) dividerHeightPx else 0f
            index * itemSlotHeightPx + dividerOffset
        } else {
            val dividerOffset = when {
                hasDivider && index >= pinnedCount -> 2f * dividerHeightPx
                hasDivider -> dividerHeightPx
                else -> 0f
            }
            cycleHeightPx - (index + 1) * itemSlotHeightPx - dividerOffset
        }
    }

    fun slotTopInContentPx(index: Int): Float = slotTopInCyclePx(index)

    fun divider0TopInCyclePx(): Float {
        if (!hasDivider) return 0f
        return if (!bottomUpOrder) {
            pinnedCount * itemSlotHeightPx
        } else {
            (itemCount - pinnedCount) * itemSlotHeightPx
        }
    }

    fun divider1TopInCyclePx(): Float {
        if (!hasDivider) return 0f
        return itemCount * itemSlotHeightPx + dividerHeightPx
    }

    fun dividerTopInContentPx(): Float = divider0TopInCyclePx()

    fun indexAtCycleY(cycleY: Float): Int {
        if (itemCount <= 0) return -1
        if (!isCircular || cycleHeightPx <= 0f) return 0
        val y = SlidebarGeometryMath.positiveMod(cycleY, cycleHeightPx)
        return if (!bottomUpOrder) {
            if (!hasDivider) {
                (y / itemSlotHeightPx).toInt().coerceIn(0, itemCount - 1)
            } else {
                val div0Start = pinnedCount * itemSlotHeightPx
                val div0End = div0Start + dividerHeightPx
                val div1Start = itemCount * itemSlotHeightPx + dividerHeightPx
                when {
                    y < div0Start ->
                        (y / itemSlotHeightPx).toInt().coerceIn(0, (pinnedCount - 1).coerceAtLeast(0))
                    y < div0End ->
                        if (y < div0Start + dividerHeightPx * 0.5f) {
                            (pinnedCount - 1).coerceAtLeast(0)
                        } else {
                            pinnedCount.coerceAtMost(itemCount - 1)
                        }
                    y < div1Start ->
                        (pinnedCount + ((y - div0End) / itemSlotHeightPx).toInt())
                            .coerceIn(pinnedCount, itemCount - 1)
                    else ->
                        if (y < div1Start + dividerHeightPx * 0.5f) {
                            itemCount - 1
                        } else {
                            0
                        }
                }
            }
        } else {
            if (!hasDivider) {
                val slotFromTop = (y / itemSlotHeightPx).toInt().coerceIn(0, itemCount - 1)
                (itemCount - 1 - slotFromTop).coerceIn(0, itemCount - 1)
            } else {
                val mruCount = itemCount - pinnedCount
                val div0Start = mruCount * itemSlotHeightPx
                val div0End = div0Start + dividerHeightPx
                val div1Start = itemCount * itemSlotHeightPx + dividerHeightPx
                when {
                    y < div0Start -> {
                        val offset = (y / itemSlotHeightPx).toInt().coerceIn(0, (mruCount - 1).coerceAtLeast(0))
                        (itemCount - 1 - offset).coerceIn(pinnedCount, itemCount - 1)
                    }
                    y < div0End ->
                        if (y < div0Start + dividerHeightPx * 0.5f) {
                            pinnedCount.coerceAtMost(itemCount - 1)
                        } else {
                            (pinnedCount - 1).coerceAtLeast(0)
                        }
                    y < div1Start -> {
                        val offset = ((y - div0End) / itemSlotHeightPx).toInt()
                            .coerceIn(0, (pinnedCount - 1).coerceAtLeast(0))
                        (pinnedCount - 1 - offset).coerceIn(0, (pinnedCount - 1).coerceAtLeast(0))
                    }
                    else ->
                        if (y < div1Start + dividerHeightPx * 0.5f) {
                            0
                        } else {
                            itemCount - 1
                        }
                }
            }
        }
    }

    fun indexAtContentY(contentY: Float): Int = indexAtCycleY(contentY)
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
 * Pure JVM Slidebar viewport, inertial fling, stretch overscroll, fading edge,
 * and continuous 48 dp extreme-zone auto-scroll engine.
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

    private var latchedDownX: Float = 0f
    private var latchedDownY: Float = 0f
    private var latchedLastMoveY: Float = 0f
    private var latchedLastMoveTimeMs: Long = 0L
    private var latchedVelocityY: Float = 0f
    private var latchedDragDistancePx: Float = 0f
    private var latchedIsDragging: Boolean = false
    private var latchedTouchActive: Boolean = false
    private var lastFlingScrollerY: Int = 0

    val maxScrollPx: Float
        get() = metrics.maxScrollPx

    val hasActiveAnimation: Boolean
        get() = autoScrollVelocityPxPerSec != 0f || !scrollerPort.isFinished

    fun reset() {
        scrollerPort.forceFinished(true)
        metrics = SlidebarLayoutMetrics()
        scrollOffsetPx = 0f
        topOverscrollPull = 0f
        bottomOverscrollPull = 0f
        isHomeAnchorSelected = false
        isLatchedInteractive = false
        autoScrollVelocityPxPerSec = 0f
        latchedIsDragging = false
        latchedTouchActive = false
        latchedDragDistancePx = 0f
        latchedVelocityY = 0f
        lastFlingScrollerY = 0
    }

    fun recomputeLayout(
        edge: EdgeSide,
        items: List<SwitcherItemModel>,
        anchorY: Float,
        bottomUpOrder: Boolean,
        screenBounds: ScreenRect,
        density: Float,
        resetScroll: Boolean,
        initialSelectedIndex: Int = 0,
    ) {
        val next = SlidebarGeometryMath.computeMetrics(
            edge = edge,
            items = items,
            anchorY = anchorY,
            bottomUpOrder = bottomUpOrder,
            screenBounds = screenBounds,
            density = density,
        )
        metrics = next
        if (resetScroll) {
            scrollerPort.forceFinished(true)
            lastFlingScrollerY = 0
            scrollOffsetPx = if (next.isCircular && next.cycleHeightPx > 0f) {
                val targetIdx = if (initialSelectedIndex in 0 until next.itemCount) initialSelectedIndex else 0
                val targetCenterInCycle = next.slotTopInCyclePx(targetIdx) + next.itemSlotHeightPx * 0.5f
                SlidebarGeometryMath.positiveMod(targetCenterInCycle - next.viewportHeightPx * 0.5f, next.cycleHeightPx)
            } else {
                0f
            }
            topOverscrollPull = 0f
            bottomOverscrollPull = 0f
            isHomeAnchorSelected = false
            autoScrollVelocityPxPerSec = 0f
        } else {
            if (next.isCircular && next.cycleHeightPx > 0f) {
                scrollOffsetPx = SlidebarGeometryMath.positiveMod(scrollOffsetPx, next.cycleHeightPx)
            } else {
                scrollOffsetPx = 0f
                scrollerPort.forceFinished(true)
                lastFlingScrollerY = 0
                topOverscrollPull = 0f
                bottomOverscrollPull = 0f
                autoScrollVelocityPxPerSec = 0f
            }
        }
    }

    fun setLatchedInteractive(latched: Boolean) {
        isLatchedInteractive = latched
        if (latched) {
            autoScrollVelocityPxPerSec = 0f
            isHomeAnchorSelected = false
        } else {
            latchedTouchActive = false
            latchedIsDragging = false
        }
    }

    fun stopAutoScroll() {
        autoScrollVelocityPxPerSec = 0f
    }

    fun hitTestContinuous(rawY: Float): ContinuousSlidebarHit {
        val m = metrics
        if (!rawY.isFinite()) {
            isHomeAnchorSelected = false
            return ContinuousSlidebarHit(selectedIndex = -1, isHomeAnchorSelected = false)
        }
        if (rawY >= m.homeFooterTopPx) {
            isHomeAnchorSelected = true
            return ContinuousSlidebarHit(selectedIndex = -1, isHomeAnchorSelected = true)
        }
        isHomeAnchorSelected = false
        if (m.itemCount <= 0) {
            return ContinuousSlidebarHit(selectedIndex = -1, isHomeAnchorSelected = false)
        }
        if (!m.isCircular || m.cycleHeightPx <= 0f) {
            return ContinuousSlidebarHit(selectedIndex = 0, isHomeAnchorSelected = false)
        }
        val clampedViewportY = rawY.coerceIn(m.viewportTopPx, m.viewportBottomPx)
        val cycleY = SlidebarGeometryMath.positiveMod(clampedViewportY - m.viewportTopPx + scrollOffsetPx, m.cycleHeightPx)
        val idx = m.indexAtCycleY(cycleY)
        return ContinuousSlidebarHit(selectedIndex = idx, isHomeAnchorSelected = false)
    }

    fun updateAutoScrollVelocity(rawY: Float) {
        val m = metrics
        if (isLatchedInteractive || !m.isCircular || m.cycleHeightPx <= 0f || !rawY.isFinite()) {
            autoScrollVelocityPxPerSec = 0f
            return
        }
        if (rawY >= m.homeFooterTopPx) {
            autoScrollVelocityPxPerSec = 0f
            return
        }
        val zonePx = SlidebarGeometryMath.AUTO_SCROLL_EDGE_ZONE_DP * m.density
        val maxSpeedPx = SlidebarGeometryMath.MAX_AUTO_SCROLL_SPEED_DP_PER_SEC * m.density
        val topZoneEnd = m.viewportTopPx + zonePx
        val bottomZoneStart = (m.viewportBottomPx - zonePx)
            .coerceAtLeast(m.viewportTopPx + minOf(zonePx, m.viewportHeightPx * 0.5f))

        autoScrollVelocityPxPerSec = when {
            rawY < topZoneEnd -> {
                val proximity = ((topZoneEnd - rawY) / zonePx).coerceIn(0f, 1f)
                -proximity * maxSpeedPx
            }

            rawY > bottomZoneStart -> {
                val proximity = ((rawY - bottomZoneStart) / zonePx).coerceIn(0f, 1f)
                proximity * maxSpeedPx
            }

            else -> 0f
        }
    }

    fun stepFrame(dtNanos: Long): Boolean {
        val m = metrics
        if (!isLatchedInteractive && autoScrollVelocityPxPerSec != 0f && m.isCircular && m.cycleHeightPx > 0f && dtNanos > 0L) {
            val dtSec = (dtNanos.coerceAtMost(64_000_000L).toDouble() / 1_000_000_000.0).toFloat()
            val prevOffset = scrollOffsetPx
            scrollOffsetPx = SlidebarGeometryMath.positiveMod(
                scrollOffsetPx + autoScrollVelocityPxPerSec * dtSec,
                m.cycleHeightPx,
            )
            return scrollOffsetPx != prevOffset || autoScrollVelocityPxPerSec != 0f
        }

        if (isLatchedInteractive && !scrollerPort.isFinished) {
            val stillScrolling = scrollerPort.computeScrollOffset()
            if (m.isCircular && m.cycleHeightPx > 0f) {
                val curY = scrollerPort.currentY
                val delta = (curY - lastFlingScrollerY).toFloat()
                lastFlingScrollerY = curY
                scrollOffsetPx = SlidebarGeometryMath.positiveMod(scrollOffsetPx + delta, m.cycleHeightPx)
            } else {
                scrollOffsetPx = 0f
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

        return when (action) {
            OverlayTouchListener.ACTION_DOWN -> {
                val insideCapsule = rawX in m.capsuleLeftPx..m.capsuleRightPx &&
                    rawY in m.capsuleTopPx..m.capsuleBottomPx
                if (!insideCapsule) {
                    latchedTouchActive = false
                    return LatchedSlidebarTouchOutcome.DismissOutside
                }
                scrollerPort.forceFinished(true)
                lastFlingScrollerY = 0
                latchedTouchActive = true
                latchedDownX = rawX
                latchedDownY = rawY
                latchedLastMoveY = rawY
                latchedLastMoveTimeMs = eventTimeMs
                latchedVelocityY = 0f
                latchedDragDistancePx = 0f
                latchedIsDragging = false
                topOverscrollPull = 0f
                bottomOverscrollPull = 0f
                isHomeAnchorSelected = rawY >= m.homeFooterTopPx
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

                if (m.isCircular && m.cycleHeightPx > 0f && latchedDragDistancePx >= touchSlopPx) {
                    latchedIsDragging = true
                    isHomeAnchorSelected = false
                    scrollOffsetPx = SlidebarGeometryMath.positiveMod(scrollOffsetPx - dy, m.cycleHeightPx)
                    topOverscrollPull = 0f
                    bottomOverscrollPull = 0f
                    LatchedSlidebarTouchOutcome.ScrollOrFlingUpdated
                } else {
                    isHomeAnchorSelected = rawY >= m.homeFooterTopPx && rawY <= m.capsuleBottomPx
                    LatchedSlidebarTouchOutcome.None
                }
            }

            OverlayTouchListener.ACTION_UP -> {
                if (!latchedTouchActive) return LatchedSlidebarTouchOutcome.None
                latchedTouchActive = false
                topOverscrollPull = 0f
                bottomOverscrollPull = 0f

                if (latchedIsDragging) {
                    latchedIsDragging = false
                    val freshVelocityY = if ((eventTimeMs - latchedLastMoveTimeMs) > 100L) 0f else latchedVelocityY
                    if (m.isCircular && m.cycleHeightPx > 0f && abs(freshVelocityY) >= minFlingVelPx) {
                        lastFlingScrollerY = 0
                        scrollerPort.startFling(
                            startY = 0,
                            velocityY = (-freshVelocityY).roundToInt(),
                            minY = -1_000_000,
                            maxY = 1_000_000,
                        )
                    }
                    return LatchedSlidebarTouchOutcome.ScrollOrFlingUpdated
                }

                val insideCapsule = rawX in m.capsuleLeftPx..m.capsuleRightPx &&
                    rawY in m.capsuleTopPx..m.capsuleBottomPx
                if (!insideCapsule) {
                    return LatchedSlidebarTouchOutcome.DismissOutside
                }
                if (rawY >= m.homeFooterTopPx) {
                    isHomeAnchorSelected = true
                    return LatchedSlidebarTouchOutcome.CommitHome
                }
                if (m.itemCount <= 0) {
                    return LatchedSlidebarTouchOutcome.None
                }
                if (!m.isCircular || m.cycleHeightPx <= 0f) {
                    return LatchedSlidebarTouchOutcome.CommitItem(0)
                }
                val clampedViewportY = rawY.coerceIn(m.viewportTopPx, m.viewportBottomPx)
                val cycleY = SlidebarGeometryMath.positiveMod(clampedViewportY - m.viewportTopPx + scrollOffsetPx, m.cycleHeightPx)
                val idx = m.indexAtCycleY(cycleY)
                if (idx >= 0) {
                    LatchedSlidebarTouchOutcome.CommitItem(idx)
                } else {
                    LatchedSlidebarTouchOutcome.None
                }
            }

            OverlayTouchListener.ACTION_CANCEL -> {
                latchedTouchActive = false
                latchedIsDragging = false
                topOverscrollPull = 0f
                bottomOverscrollPull = 0f
                scrollerPort.forceFinished(true)
                lastFlingScrollerY = 0
                LatchedSlidebarTouchOutcome.ScrollOrFlingUpdated
            }

            else -> LatchedSlidebarTouchOutcome.None
        }
    }

    fun snapshot(
        activeVerticalActionPreview: SlideVerticalAction,
        isForceCloseSupported: Boolean,
        slideCardBounds: SlideCardBounds = SlideCardBounds(),
    ): SlidebarViewportSnapshot {
        val m = metrics
        val topFade: Float
        val bottomFade: Float
        when {
            !m.isCircular -> {
                topFade = 0f
                bottomFade = 0f
            }
            m.cycleHeightPx > m.viewportHeightPx + 0.5f -> {
                topFade = 1f
                bottomFade = 1f
            }
            else -> {
                topFade = 0.55f
                bottomFade = 0.55f
            }
        }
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
            cycleHeightPx = m.cycleHeightPx,
            isCircularCarousel = m.isCircular,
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
) {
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

    private var originForegroundPackage: String? = null
    private var originIsHome: Boolean = false
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var downTimeMs: Long = 0L
    private var lastRawX: Float = 0f
    private var lastRawY: Float = 0f
    private var dwellAnchorX: Float = 0f
    private var dwellAnchorY: Float = 0f
    private var slidebarAnchorRawY: Float = 0f

    private var shuffleCount: Int = 0
    private var peakInwardDx: Float = 0f
    private var isInOriginEdgeZone: Boolean = false
    private var hasClearedOriginZone: Boolean = false
    private var originBounceArmed: Boolean = false
    private var wasInCloseRamp: Boolean = false
    private var closeThresholdArmed: Boolean = false
    private var closeHapticFired: Boolean = false
    private var armedVerticalAction: SlideVerticalAction = SlideVerticalAction.NONE
    private var verticalHapticArmedUp: Boolean = false
    private var verticalHapticArmedDown: Boolean = false

    private var hasExecutedLiveSwitch: Boolean = false
    private var lastLiveSwitchedPackage: String? = null
    private var hasScrubbedInSlidebar: Boolean = false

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
        if (role == EdgeRole.DISABLED ||
            screenBounds.width < 2 ||
            screenBounds.height < 2 ||
            !rawX.isFinite() ||
            !rawY.isFinite()
        ) {
            return
        }

        if (phase != SwitcherGesturePhase.IDLE) {
            cancelActiveGesture(counter = null)
        }

        activeConfig = config
        activeEdge = edge
        activeRole = role
        this.screenBounds = screenBounds
        this.density = if (density.isFinite() && density > 0f) density else 1f

        val snapshotItems = mruSnapshot.itemsForEdge(edge)
        gestureItems = snapshotItems
        originForegroundPackage = mruSnapshot.currentExternalForegroundPackage
        originIsHome = originForegroundPackage != null && originForegroundPackage in homePackages
        selectedIndex = resolveInitialSelectedIndex(
            items = snapshotItems,
            originForegroundPackage = originForegroundPackage,
            quickSwitchTarget = mruSnapshot.quickSwitchTarget,
        )

        downRawX = rawX
        downRawY = rawY
        downTimeMs = eventTimeMs
        lastRawX = rawX
        lastRawY = rawY
        dwellAnchorX = rawX
        dwellAnchorY = rawY
        slidebarAnchorRawY = rawY

        shuffleCount = 0
        peakInwardDx = 0f
        isInOriginEdgeZone = false
        hasClearedOriginZone = false
        originBounceArmed = false
        wasInCloseRamp = false
        closeThresholdArmed = false
        closeHapticFired = false
        armedVerticalAction = SlideVerticalAction.NONE
        verticalHapticArmedUp = false
        verticalHapticArmedDown = false
        hasExecutedLiveSwitch = false
        lastLiveSwitchedPackage = null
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
                val activationPx = dpToPx(ACTIVATION_THRESHOLD_DP)
                if (inwardDx < -activationPx * 0.5f ||
                    (absDy > activationPx * 1.5f && absDy > abs(inwardDx) * MAX_DRIFT_RATIO)
                ) {
                    cancelActiveGesture(counter = null)
                    return
                }

                if (inwardDx >= activationPx) {
                    if (activeRole == EdgeRole.SLIDEBAR) {
                        enterSlidebarOpen(rawY = rawY, eventTimeMs = eventTimeMs, latched = false)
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
                        timerScheduler.scheduleAt(
                            TimerToken.QUICK_FLIP_HOLD,
                            downTimeMs + QUICK_FLIP_MAX_DURATION_MS + 1L,
                        )
                    } else {
                        enterSlideActive(rawX = rawX, rawY = rawY, eventTimeMs = eventTimeMs)
                    }
                }
            }

            SwitcherGesturePhase.SLIDE_ACTIVE,
            SwitcherGesturePhase.SHUFFLE_BUMP,
            SwitcherGesturePhase.EDGE_DWELL,
            -> {
                val originZonePx = dpToPx(ORIGIN_EDGE_ZONE_DP)
                val bounceExitPx = dpToPx(ORIGIN_BOUNCE_EXIT_DP)

                // Origin edge zone: exclusively handles dwell-to-Slidebar, bounce-shuffle arming,
                // and quick-release cancellation (never triggers mid-screen).
                if (inwardFromEdge <= originZonePx) {
                    if (!isInOriginEdgeZone) {
                        isInOriginEdgeZone = true
                        if (hasClearedOriginZone) {
                            originBounceArmed = true
                        }
                        timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
                        armedVerticalAction = SlideVerticalAction.NONE
                        verticalHapticArmedUp = false
                        verticalHapticArmedDown = false
                        closeThresholdArmed = false
                        closeHapticFired = false
                        closeSpring.snapTo(0f)
                        wasInCloseRamp = false
                        dwellAnchorX = rawX
                        dwellAnchorY = rawY
                        scheduleDwellTimers(eventTimeMs)
                    } else {
                        val dwellSlopPx = dpToPx(DWELL_MOVEMENT_SLOP_DP)
                        val dxAnchor = rawX - dwellAnchorX
                        val dyAnchor = rawY - dwellAnchorY
                        if (dxAnchor * dxAnchor + dyAnchor * dyAnchor > dwellSlopPx * dwellSlopPx) {
                            dwellAnchorX = rawX
                            dwellAnchorY = rawY
                            if (phase == SwitcherGesturePhase.EDGE_DWELL) {
                                phase = SwitcherGesturePhase.SLIDE_ACTIVE
                                mode = SwitcherMode.SLIDE
                                morphSpring.animateTo(0f)
                                ensureFrameClockRunning()
                            } else if (phase == SwitcherGesturePhase.SHUFFLE_BUMP) {
                                phase = SwitcherGesturePhase.SLIDE_ACTIVE
                            }
                            scheduleDwellTimers(eventTimeMs)
                        }
                    }
                    publishRenderAndTelemetry(counter = null)
                    return
                }

                // Outside origin edge zone: cancel any pending dwell and clear EDGE_DWELL pre-morph.
                var justLeftOriginZone = false
                if (isInOriginEdgeZone) {
                    isInOriginEdgeZone = false
                    hasClearedOriginZone = true
                    justLeftOriginZone = true
                    timerScheduler.cancel(TimerToken.EDGE_DWELL_START)
                    timerScheduler.cancel(TimerToken.EDGE_DWELL_COMPLETE)
                    if (phase == SwitcherGesturePhase.EDGE_DWELL || morphSpring.value > 0f) {
                        phase = SwitcherGesturePhase.SLIDE_ACTIVE
                        mode = SwitcherMode.SLIDE
                        morphSpring.snapTo(0f)
                        stopFrameClock()
                    }
                }

                // 2C Opposite-edge close ramp: starts at 78% of screen width and commits strictly at <= 28 dp from opposite edge.
                val screenWidthPx = screenBounds.width.toFloat().coerceAtLeast(1f)
                val commitInwardPx = (screenWidthPx - dpToPx(OPPOSITE_EDGE_CLOSE_ZONE_DP))
                    .coerceAtLeast(screenWidthPx * CLOSE_COMMIT_FRACTION)
                val rampStartPx = minOf(
                    screenWidthPx * CLOSE_RAMP_START_FRACTION,
                    (commitInwardPx - dpToPx(24f)).coerceAtLeast(dpToPx(48f)),
                )
                val closeSpan = (commitInwardPx - rampStartPx).coerceAtLeast(1f)
                val closeTarget = ((inwardFromEdge - rampStartPx) / closeSpan).coerceIn(0f, 1f)

                if (closeTarget > 0f) {
                    wasInCloseRamp = true
                    originBounceArmed = false
                    armedVerticalAction = SlideVerticalAction.NONE
                    verticalHapticArmedUp = false
                    verticalHapticArmedDown = false
                    timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
                    closeSpring.snapTo(closeTarget)
                    if (closeTarget >= 1.0f) {
                        closeThresholdArmed = true
                        if (!closeHapticFired) {
                            closeHapticFired = true
                            hapticPerformer.performHaptic(SwitcherHapticCue.CLOSE_THRESHOLD_THUD)
                        }
                    } else if (closeTarget < CLOSE_DISARM_HYSTERESIS) {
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
                    originBounceArmed = false
                }

                // Origin-edge Alt-Tab shuffle bounce: triggers strictly upon leaving origin zone >= 40 dp after re-entry.
                var didShuffleThisEvent = false
                if (originBounceArmed && inwardFromEdge >= bounceExitPx) {
                    originBounceArmed = false
                    didShuffleThisEvent = true
                    shuffleCount++
                    if (gestureItems.isNotEmpty()) {
                        selectedIndex = (selectedIndex + 1) % gestureItems.size
                    }
                    phase = SwitcherGesturePhase.SHUFFLE_BUMP
                    mode = SwitcherMode.SLIDE
                    morphSpring.snapTo(0f)
                    hapticPerformer.performHaptic(SwitcherHapticCue.SHUFFLE_LOW_TICK)
                    scheduleLiveSwitchIfEligible(eventTimeMs)
                } else if (phase == SwitcherGesturePhase.SHUFFLE_BUMP) {
                    phase = SwitcherGesturePhase.SLIDE_ACTIVE
                }

                // Spatial vertical actions strictly above/below the vertically-locked Slide square.
                val cardBounds = SlideCardGeometryMath.computeBounds(rawX, downRawY, screenBounds, density)
                val rearmMarginPx = dpToPx(VERTICAL_HAPTIC_REARM_MARGIN_DP)
                if (rawY >= cardBounds.topPx + rearmMarginPx) {
                    verticalHapticArmedUp = false
                }
                if (rawY <= cardBounds.bottomPx - rearmMarginPx) {
                    verticalHapticArmedDown = false
                }

                val candidateAction = resolveSpatialVerticalAction(cardBounds, rawY)
                if (candidateAction != armedVerticalAction) {
                    armedVerticalAction = candidateAction
                    if (candidateAction != SlideVerticalAction.NONE) {
                        timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
                        if (rawY < cardBounds.topPx && !verticalHapticArmedUp) {
                            verticalHapticArmedUp = true
                            hapticPerformer.performHaptic(SwitcherHapticCue.DIRECTIONAL_ARM_TICK)
                        } else if (rawY > cardBounds.bottomPx && !verticalHapticArmedDown) {
                            verticalHapticArmedDown = true
                            hapticPerformer.performHaptic(SwitcherHapticCue.DIRECTIONAL_ARM_TICK)
                        }
                    } else if (!didShuffleThisEvent) {
                        scheduleLiveSwitchIfEligible(eventTimeMs)
                    }
                } else if ((justLeftOriginZone || retreatedFromCloseRamp) &&
                    !didShuffleThisEvent &&
                    candidateAction == SlideVerticalAction.NONE
                ) {
                    scheduleLiveSwitchIfEligible(eventTimeMs)
                }

                publishRenderAndTelemetry(counter = null)
            }

            SwitcherGesturePhase.SLIDEBAR_OPEN -> {
                val scrubSlopPx = dpToPx(SLIDEBAR_SCRUB_SLOP_DP)
                if (!hasScrubbedInSlidebar && abs(rawY - slidebarAnchorRawY) >= scrubSlopPx) {
                    hasScrubbedInSlidebar = true
                }
                val prevIndex = selectedIndex
                val prevHome = slidebarScrollEngine.isHomeAnchorSelected
                val hit = slidebarScrollEngine.hitTestContinuous(rawY)
                selectedIndex = hit.selectedIndex
                if (selectedIndex != prevIndex || hit.isHomeAnchorSelected != prevHome) {
                    hapticPerformer.performHaptic(SwitcherHapticCue.SLIDEBAR_ITEM_TICK)
                    scheduleLiveSwitchIfEligible(eventTimeMs)
                }
                slidebarScrollEngine.updateAutoScrollVelocity(rawY)
                if (slidebarScrollEngine.autoScrollVelocityPxPerSec != 0f) {
                    ensureFrameClockRunning()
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
                val durationMs = (eventTimeMs - downTimeMs).coerceAtLeast(0L)
                val quickFlipMinPx = dpToPx(QUICK_FLIP_MIN_INWARD_DP)
                val target = resolveQuickFlipTarget()
                if (activeRole == EdgeRole.SLIDE &&
                    activeConfig.quickFlipEnabled &&
                    shuffleCount == 0 &&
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
                    resetToIdle()
                } else {
                    cancelActiveGesture(counter = null)
                }
            }

            SwitcherGesturePhase.SLIDE_ACTIVE,
            SwitcherGesturePhase.SHUFFLE_BUMP,
            SwitcherGesturePhase.EDGE_DWELL,
            -> {
                val originZonePx = dpToPx(ORIGIN_EDGE_ZONE_DP)
                if (computeInwardFromEdge(safeRawX) <= originZonePx) {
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
                    val cardBounds = SlideCardGeometryMath.computeBounds(safeRawX, downRawY, screenBounds, density)
                    resolveSpatialVerticalAction(cardBounds, safeRawY)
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
                    resetToIdle()
                    return
                }

                val target = gestureItems.getOrNull(selectedIndex)
                if (target != null) {
                    timerScheduler.cancelAll()
                    stopFrameClock()
                    phase = SwitcherGesturePhase.COMMIT
                    hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                    val alreadyLive = !target.isAppPair && target.packageName == lastLiveSwitchedPackage
                    onCommitAction(SwitcherCommitAction.LaunchItem(target, alreadyLiveSwitched = alreadyLive))
                    onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDE)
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
                    resetToIdle()
                    return
                }

                val target = gestureItems.getOrNull(selectedIndex)
                if (target != null) {
                    timerScheduler.cancelAll()
                    stopFrameClock()
                    phase = SwitcherGesturePhase.COMMIT
                    hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                    val alreadyLive = !target.isAppPair && target.packageName == lastLiveSwitchedPackage
                    onCommitAction(SwitcherCommitAction.LaunchItem(target, alreadyLiveSwitched = alreadyLive))
                    onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDEBAR)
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
        if (phase == SwitcherGesturePhase.IDLE) return
        if (phase == SwitcherGesturePhase.SLIDEBAR_OPEN && slidebarScrollEngine.isLatchedInteractive) return
        cancelActiveGesture(
            counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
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
        val outcome = slidebarScrollEngine.onLatchedTouch(action, rawX, rawY, eventTimeMs)
        when (outcome) {
            LatchedSlidebarTouchOutcome.None -> Unit

            LatchedSlidebarTouchOutcome.DismissOutside -> {
                cancelActiveGesture(
                    counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
                )
            }

            LatchedSlidebarTouchOutcome.CommitHome -> {
                timerScheduler.cancelAll()
                stopFrameClock()
                phase = SwitcherGesturePhase.COMMIT
                hapticPerformer.performHaptic(SwitcherHapticCue.COMMIT_CLICK)
                onCommitAction(SwitcherCommitAction.GlobalAction(SystemGlobalAction.HOME))
                onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDEBAR)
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
                    val alreadyLive = !target.isAppPair && target.packageName == lastLiveSwitchedPackage
                    onCommitAction(SwitcherCommitAction.LaunchItem(target, alreadyLiveSwitched = alreadyLive))
                    onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, TelemetryCounterKind.SLIDEBAR)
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
        return true
    }

    fun onTimerTick(
        token: TimerToken,
        uptimeMs: Long,
    ) {
        when (token) {
            TimerToken.QUICK_FLIP_HOLD -> {
                val activationPx = dpToPx(ACTIVATION_THRESHOLD_DP)
                if (phase == SwitcherGesturePhase.EDGE_TRACKING &&
                    peakInwardDx >= activationPx &&
                    computeInwardDx(lastRawX) >= activationPx
                ) {
                    enterSlideActive(rawX = lastRawX, rawY = lastRawY, eventTimeMs = uptimeMs)
                }
            }

            TimerToken.EDGE_DWELL_START -> {
                val originZonePx = dpToPx(ORIGIN_EDGE_ZONE_DP)
                if ((phase == SwitcherGesturePhase.SLIDE_ACTIVE || phase == SwitcherGesturePhase.SHUFFLE_BUMP) &&
                    isInOriginEdgeZone &&
                    computeInwardFromEdge(lastRawX) <= originZonePx &&
                    closeSpring.value == 0f &&
                    armedVerticalAction == SlideVerticalAction.NONE
                ) {
                    phase = SwitcherGesturePhase.EDGE_DWELL
                    mode = SwitcherMode.MORPHING_TO_SLIDEBAR
                    slidebarScrollEngine.recomputeLayout(
                        edge = activeEdge,
                        items = gestureItems,
                        anchorY = downRawY,
                        bottomUpOrder = activeConfig.bottomUpOrder,
                        screenBounds = screenBounds,
                        density = density,
                        resetScroll = true,
                        initialSelectedIndex = selectedIndex,
                    )
                    morphSpring.snapTo(maxOf(morphSpring.value, 0.08f))
                    morphSpring.animateTo(1f)
                    ensureFrameClockRunning()
                    publishRenderAndTelemetry(counter = null)
                }
            }

            TimerToken.EDGE_DWELL_COMPLETE -> {
                val originZonePx = dpToPx(ORIGIN_EDGE_ZONE_DP)
                if ((phase == SwitcherGesturePhase.SLIDE_ACTIVE ||
                        phase == SwitcherGesturePhase.SHUFFLE_BUMP ||
                        phase == SwitcherGesturePhase.EDGE_DWELL) &&
                    isInOriginEdgeZone &&
                    computeInwardFromEdge(lastRawX) <= originZonePx &&
                    closeSpring.value == 0f &&
                    armedVerticalAction == SlideVerticalAction.NONE
                ) {
                    originBounceArmed = false
                    enterSlidebarOpen(rawY = lastRawY, eventTimeMs = uptimeMs, latched = false)
                }
            }

            TimerToken.LIVE_SWITCH_DEBOUNCE -> {
                if (activeConfig.liveSwitchingEnabled &&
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
                    if (!candidate.isAppPair && candidate.packageName != lastLiveSwitchedPackage) {
                        if (onLiveSwitchTrigger(candidate)) {
                            hasExecutedLiveSwitch = true
                            lastLiveSwitchedPackage = candidate.packageName
                            onTelemetryChanged(phase, mode, false, TelemetryCounterKind.LIVE_SWITCH)
                        }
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
        val prevPkg = gestureItems.getOrNull(selectedIndex)?.packageName
        val updatedItems = snapshot.itemsForEdge(activeEdge)
        gestureItems = updatedItems
        selectedIndex = when {
            updatedItems.isEmpty() -> -1
            prevPkg != null -> {
                val keptIdx = updatedItems.indexOfFirst { it.packageName == prevPkg }
                if (keptIdx >= 0) keptIdx else selectedIndex.coerceIn(0, updatedItems.lastIndex)
            }
            selectedIndex < 0 -> -1
            else -> selectedIndex.coerceIn(0, updatedItems.lastIndex)
        }
        slidebarScrollEngine.recomputeLayout(
            edge = activeEdge,
            items = updatedItems,
            anchorY = downRawY,
            bottomUpOrder = activeConfig.bottomUpOrder,
            screenBounds = screenBounds,
            density = density,
            resetScroll = false,
            initialSelectedIndex = selectedIndex,
        )
        publishRenderAndTelemetry(counter = null)
    }

    fun onConfigUpdated(config: SwitcherConfig) {
        val wasLiveEnabled = activeConfig.liveSwitchingEnabled
        val prevBottomUp = activeConfig.bottomUpOrder
        activeConfig = config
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
            slidebarScrollEngine.recomputeLayout(
                edge = activeEdge,
                items = gestureItems,
                anchorY = downRawY,
                bottomUpOrder = config.bottomUpOrder,
                screenBounds = screenBounds,
                density = density,
                resetScroll = prevBottomUp != config.bottomUpOrder,
                initialSelectedIndex = selectedIndex,
            )
            publishRenderAndTelemetry(counter = null)
        }
    }

    fun onExternalCancel() {
        if (phase == SwitcherGesturePhase.IDLE) return
        cancelActiveGesture(
            counter = if (hasExecutedLiveSwitch) TelemetryCounterKind.LIVE_ROLLBACK else null,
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

        val stillNeedsFrames = morphRunning || closeRunning || slidebarScrollEngine.hasActiveAnimation
        if (!stillNeedsFrames) {
            stopFrameClock()
        }
    }

    private fun enterSlideActive(
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
    ) {
        timerScheduler.cancel(TimerToken.QUICK_FLIP_HOLD)
        phase = SwitcherGesturePhase.SLIDE_ACTIVE
        mode = SwitcherMode.SLIDE
        morphSpring.snapTo(0f)
        dwellAnchorX = rawX
        dwellAnchorY = rawY
        hapticPerformer.performHaptic(SwitcherHapticCue.SLIDE_ACTIVATE_TICK)

        val inwardFromEdge = computeInwardFromEdge(rawX)
        val originZonePx = dpToPx(ORIGIN_EDGE_ZONE_DP)
        if (inwardFromEdge > originZonePx) {
            isInOriginEdgeZone = false
            hasClearedOriginZone = true
            originBounceArmed = false
            timerScheduler.cancel(TimerToken.EDGE_DWELL_START)
            timerScheduler.cancel(TimerToken.EDGE_DWELL_COMPLETE)
            scheduleLiveSwitchIfEligible(eventTimeMs)
        } else {
            isInOriginEdgeZone = true
            hasClearedOriginZone = false
            originBounceArmed = false
            timerScheduler.cancel(TimerToken.LIVE_SWITCH_DEBOUNCE)
            scheduleDwellTimers(eventTimeMs)
        }
        publishRenderAndTelemetry(counter = null)
    }

    private fun enterSlidebarOpen(
        rawY: Float,
        eventTimeMs: Long,
        latched: Boolean,
    ) {
        timerScheduler.cancel(TimerToken.QUICK_FLIP_HOLD)
        timerScheduler.cancel(TimerToken.EDGE_DWELL_START)
        timerScheduler.cancel(TimerToken.EDGE_DWELL_COMPLETE)
        phase = SwitcherGesturePhase.SLIDEBAR_OPEN
        mode = SwitcherMode.SLIDEBAR
        morphSpring.snapTo(1f)
        slidebarAnchorRawY = rawY
        hasScrubbedInSlidebar = false
        slidebarScrollEngine.recomputeLayout(
            edge = activeEdge,
            items = gestureItems,
            anchorY = downRawY,
            bottomUpOrder = activeConfig.bottomUpOrder,
            screenBounds = screenBounds,
            density = density,
            resetScroll = true,
            initialSelectedIndex = selectedIndex,
        )
        slidebarScrollEngine.setLatchedInteractive(latched)
        hapticPerformer.performHaptic(SwitcherHapticCue.DWELL_SLIDEBAR_CLICK)
        if (!latched) {
            scheduleLiveSwitchIfEligible(eventTimeMs)
        }
        publishRenderAndTelemetry(counter = null)
    }

    private fun cancelActiveGesture(counter: TelemetryCounterKind?) {
        timerScheduler.cancelAll()
        stopFrameClock()
        val savedOriginPkg = originForegroundPackage
        val savedOriginHome = originIsHome
        val hadLive = hasExecutedLiveSwitch
        phase = SwitcherGesturePhase.CANCEL
        if (hadLive) {
            onCancelRollback(savedOriginPkg, savedOriginHome, true)
        } else {
            onCancelRollback(savedOriginPkg, savedOriginHome, false)
        }
        onTelemetryChanged(phase, SwitcherMode.HIDDEN, false, counter)
        resetToIdle()
    }

    private fun resetToIdle() {
        timerScheduler.cancelAll()
        stopFrameClock()
        phase = SwitcherGesturePhase.IDLE
        mode = SwitcherMode.HIDDEN
        selectedIndex = -1
        gestureItems = emptyList()
        originForegroundPackage = null
        originIsHome = false
        shuffleCount = 0
        peakInwardDx = 0f
        isInOriginEdgeZone = false
        hasClearedOriginZone = false
        originBounceArmed = false
        wasInCloseRamp = false
        closeThresholdArmed = false
        closeHapticFired = false
        armedVerticalAction = SlideVerticalAction.NONE
        verticalHapticArmedUp = false
        verticalHapticArmedDown = false
        hasExecutedLiveSwitch = false
        lastLiveSwitchedPackage = null
        hasScrubbedInSlidebar = false
        morphSpring.snapTo(0f)
        closeSpring.snapTo(0f)
        slidebarScrollEngine.reset()
        onRenderStateChanged(SwitcherRenderState(), SlidebarViewportSnapshot())
        onTelemetryChanged(SwitcherGesturePhase.IDLE, SwitcherMode.HIDDEN, false, null)
    }

    private fun scheduleDwellTimers(baseUptimeMs: Long) {
        timerScheduler.scheduleAt(TimerToken.EDGE_DWELL_START, baseUptimeMs + DWELL_START_MS)
        timerScheduler.scheduleAt(TimerToken.EDGE_DWELL_COMPLETE, baseUptimeMs + DWELL_COMPLETE_MS)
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
        val renderState = SwitcherRenderState(
            mode = mode,
            activeEdge = activeEdge,
            items = gestureItems,
            selectedIndex = safeSelected,
            anchorY = if (downRawY.isFinite()) downRawY else 0f,
            bottomUpOrder = activeConfig.bottomUpOrder,
            morphProgress = safeMorph,
            closeGestureProgress = safeClose,
        )
        val cardBounds = SlideCardGeometryMath.computeBounds(lastRawX, downRawY, screenBounds, density)
        val viewport = slidebarScrollEngine.snapshot(
            activeVerticalActionPreview = armedVerticalAction,
            isForceCloseSupported = isForceCloseSupported(),
            slideCardBounds = cardBounds,
        )
        onRenderStateChanged(renderState, viewport)
        onTelemetryChanged(phase, mode, slidebarScrollEngine.isLatchedInteractive, counter)
    }

    private fun resolveSpatialVerticalAction(
        cardBounds: SlideCardBounds,
        rawY: Float,
    ): SlideVerticalAction = when {
        rawY < cardBounds.topPx && activeConfig.swipeUpAction != SlideVerticalAction.NONE ->
            activeConfig.swipeUpAction
        rawY > cardBounds.bottomPx && activeConfig.swipeDownAction != SlideVerticalAction.NONE ->
            activeConfig.swipeDownAction
        else -> SlideVerticalAction.NONE
    }

    private fun resolveQuickFlipTarget(): SwitcherItemModel? {
        val candidate = gestureItems.getOrNull(selectedIndex) ?: return null
        return candidate.takeIf { it.isAppPair || it.packageName != originForegroundPackage }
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
        const val ORIGIN_EDGE_ZONE_DP: Float = 24f
        const val ORIGIN_BOUNCE_EXIT_DP: Float = 40f
        const val DWELL_MOVEMENT_SLOP_DP: Float = 12f
        const val DWELL_START_MS: Long = 140L
        const val DWELL_COMPLETE_MS: Long = 320L
        const val LIVE_SWITCH_DEBOUNCE_MS: Long = 110L
        const val CLOSE_RAMP_START_FRACTION: Float = 0.78f
        const val CLOSE_COMMIT_FRACTION: Float = 0.92f
        const val OPPOSITE_EDGE_CLOSE_ZONE_DP: Float = 28f
        const val CLOSE_DISARM_HYSTERESIS: Float = 0.85f
        const val VERTICAL_HAPTIC_REARM_MARGIN_DP: Float = 6f
        const val SLIDEBAR_SCRUB_SLOP_DP: Float = 16f
        const val SLIDEBAR_NEUTRAL_DETACH_DP: Float = 180f
        private const val MAX_DRIFT_RATIO: Float = 1.35f
        private const val DEFAULT_FRAME_NANOS: Long = 8_333_333L

        fun resolveInitialSelectedIndex(
            items: List<SwitcherItemModel>,
            originForegroundPackage: String?,
            quickSwitchTarget: SwitcherItemModel?,
        ): Int {
            if (items.isEmpty()) return -1
            if (items.size == 1) return 0
            if (quickSwitchTarget != null) {
                val exactIdx = items.indexOfFirst {
                    !it.isAppPair && it.packageName == quickSwitchTarget.packageName
                }
                if (exactIdx >= 0) return exactIdx
            }
            if (!originForegroundPackage.isNullOrEmpty()) {
                val firstOther = items.indexOfFirst { it.packageName != originForegroundPackage }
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
open class SwitcherRuntimeHub {
    val configFlow: MutableStateFlow<SwitcherConfig> = MutableStateFlow(SwitcherConfig())
    val telemetryFlow: MutableStateFlow<SwitcherTelemetryState> = MutableStateFlow(SwitcherTelemetryState())

    fun publishConfig(config: SwitcherConfig) {
        configFlow.value = config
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
) {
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
        onCancelRollback = { originPkg, originIsHome, hadLiveSwitch ->
            if (hadLiveSwitch) {
                executeCancelRollback(originPkg, originIsHome)
            }
        },
        onLiveSwitchTrigger = { item ->
            executeLiveSwitch(item)
        },
        onTelemetryChanged = { phase, mode, isLatched, counter ->
            publishTelemetry(phase, mode, isLatched, counter)
        },
    )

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
    }

    val isGestureActive: Boolean
        get() = stateMachine.isGestureActive || activeTargetZone != null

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

        val zone = activeTargetZone ?: return false
        return when (zone) {
            SwipeTargetZone.DELEGATED_BACK -> handleDelegatedBackStream(edge, action, rawX, rawY, eventTimeMs)
            SwipeTargetZone.SWITCHER -> {
                when (action) {
                    OverlayTouchListener.ACTION_MOVE -> {
                        if (rawX.isFinite()) activeSwitcherLastRawX = rawX
                        stateMachine.onEdgeTouchMove(rawX, rawY, eventTimeMs)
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
    }

    fun onMruSnapshotUpdated(snapshot: MruRuntimeSnapshot) {
        if (isTornDown || !isSessionStillValid()) return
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
        activeTargetZone = null
        stopBackArrowFrameClock()
        backTracker.reset()
        backArrowSpring.snapTo(0f)
        renderer.renderDelegatedBack(DelegatedBackVisualState())
        stateMachine.onExternalCancel()
    }

    fun teardown() {
        isTornDown = true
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

    private fun executeLiveSwitch(item: SwitcherItemModel): Boolean {
        if (isTornDown || !isSessionStillValid()) return false
        return try {
            val res = actionCoordinator.switchToItem(item)
            res is LaunchAppResult.Launched
        } catch (e: Exception) {
            onErrorLogger("Live switch failed for ${item.packageName}", e)
            false
        }
    }

    private fun executeCancelRollback(originForegroundPackage: String?, originIsHome: Boolean) {
        if (isTornDown || !isSessionStillValid()) return
        try {
            if (originIsHome) {
                actionCoordinator.performSystemAction(SystemGlobalAction.HOME)
            } else if (!originForegroundPackage.isNullOrBlank()) {
                actionCoordinator.switchToApp(originForegroundPackage)
            }
        } catch (e: Exception) {
            onErrorLogger("Live switch cancel rollback failed", e)
        }
    }

    private fun executeCommitAction(action: SwitcherCommitAction) {
        if (isTornDown || !isSessionStillValid()) return
        renderer.setOverlayInteractive(false)
        if (action != SwitcherCommitAction.None) {
            recordSwitcherCommitSwipe()
        }
        when (action) {
            SwitcherCommitAction.None -> Unit

            is SwitcherCommitAction.QuickFlip -> {
                try {
                    actionCoordinator.switchToItem(action.targetItem)
                } catch (e: Exception) {
                    onErrorLogger("QuickFlip launch failed for ${action.targetItem.packageName}", e)
                }
                recordSummary("QUICK_FLIP -> ${action.targetItem.packageName}")
            }

            is SwitcherCommitAction.LaunchItem -> {
                if (!action.alreadyLiveSwitched) {
                    try {
                        actionCoordinator.switchToItem(action.item)
                    } catch (e: Exception) {
                        onErrorLogger("LaunchItem failed for ${action.item.packageName}", e)
                    }
                }
                recordSummary(
                    if (action.alreadyLiveSwitched) {
                        "COMMIT_LIVE -> ${action.item.packageName}"
                    } else {
                        "COMMIT -> ${action.item.packageName}"
                    },
                )
            }

            is SwitcherCommitAction.CloseItem -> {
                val closeResult = actionCoordinator.closeItem(action.targetItem)
                if (closeResult is CloseAppResult.UnsupportedInStandardMode) {
                    renderer.triggerCloseUnsupportedFeedback(action.edge, action.targetItem)
                }
                recordSummary("CLOSE_APP(${action.targetItem.packageName}) -> ${closeResult.javaClass.simpleName}")
            }

            is SwitcherCommitAction.GlobalAction -> {
                val res = actionCoordinator.performSystemAction(action.action)
                val suffix = if (res is SystemActionResult.Performed) "OK" else res.javaClass.simpleName
                recordSummary("GLOBAL(${action.action.name}) -> $suffix")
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
