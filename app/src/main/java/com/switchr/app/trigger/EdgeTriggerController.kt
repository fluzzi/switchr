package com.switchr.app.trigger

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.annotation.RequiresApi
import com.switchr.app.model.EdgeSide

/**
 * Native 120 Hz Canvas/View edge trigger strip attached via TYPE_ACCESSIBILITY_OVERLAY.
 * Zero Jetpack Compose, zero I/O, and zero allocations in onDraw() or ACTION_MOVE.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class EdgeTriggerStripView(
    context: Context,
    private val edge: EdgeSide,
    private val onSwipeCaptured: (EdgeSwipeCapture, EdgeRole) -> Unit,
) : View(context) {

    private val gestureDetector = EdgeSwipeGestureDetector(edge = edge)
    private val exclusionRect = Rect()
    private val exclusionRectList = listOf(exclusionRect)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private var currentStripBounds: ScreenRect = ScreenRect.EMPTY
    private var currentScreenHeightPx: Int = 0
    private var currentRole: EdgeRole = EdgeRole.SLIDE
    private var currentDiagnosticVisible: Boolean = false
    private var currentRequestGestureExclusion: Boolean = true
    private var swipeThresholdPx: Float = 36f
    private var strokeWidthPx: Float = 2f

    fun applyStripState(
        stripBounds: ScreenRect,
        screenHeightPx: Int,
        role: EdgeRole,
        diagnosticVisible: Boolean,
        requestGestureExclusion: Boolean,
        density: Float,
    ) {
        val visualChanged = currentRole != role ||
            currentDiagnosticVisible != diagnosticVisible ||
            currentStripBounds != stripBounds
        currentStripBounds = stripBounds
        currentScreenHeightPx = screenHeightPx
        currentRole = role
        currentDiagnosticVisible = diagnosticVisible
        currentRequestGestureExclusion = requestGestureExclusion
        swipeThresholdPx = EdgeTriggerGeometryCalculator.dpToPx(TRIGGER_SWIPE_THRESHOLD_DP, density)
            .toFloat()
            .coerceAtLeast(1f)
        strokeWidthPx = EdgeTriggerGeometryCalculator.dpToPx(1, density).toFloat().coerceAtLeast(1f)

        updateDiagnosticPaints()
        applyGestureExclusionRects(
            widthOverride = stripBounds.width,
            heightOverride = stripBounds.height,
        )

        if (visualChanged) {
            invalidate()
        }
    }

    fun resetGestureTracking() {
        gestureDetector.reset()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyGestureExclusionRects(widthOverride = w, heightOverride = h)
    }

    override fun onDraw(canvas: Canvas) {
        if (!currentDiagnosticVisible) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRect(0f, 0f, w, h, fillPaint)
        val halfStroke = strokeWidthPx * 0.5f
        if (w > strokeWidthPx && h > strokeWidthPx) {
            canvas.drawRect(halfStroke, halfStroke, w - halfStroke, h - halfStroke, strokePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (visibility != VISIBLE && event.actionMasked == MotionEvent.ACTION_DOWN) {
            return false
        }
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> TouchAction.DOWN
            MotionEvent.ACTION_MOVE -> TouchAction.MOVE
            MotionEvent.ACTION_UP -> {
                performClick()
                TouchAction.UP
            }
            MotionEvent.ACTION_CANCEL -> TouchAction.CANCEL
            else -> return false
        }

        val capture = gestureDetector.onTouchEvent(
            action = action,
            rawX = event.rawX,
            rawY = event.rawY,
            eventTimeMs = event.eventTime,
            stripBounds = currentStripBounds,
            screenHeightPx = currentScreenHeightPx,
            triggerThresholdPx = swipeThresholdPx,
        )
        if (capture != null) {
            performHapticFeedback(HapticFeedbackConstants.GESTURE_START)
            onSwipeCaptured(capture, currentRole)
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun applyGestureExclusionRects(widthOverride: Int, heightOverride: Int) {
        val targetWidth = if (widthOverride > 0) widthOverride else width
        val targetHeight = if (heightOverride > 0) heightOverride else height
        if (visibility == VISIBLE && currentRequestGestureExclusion && targetWidth > 0 && targetHeight > 0) {
            exclusionRect.set(0, 0, targetWidth, targetHeight)
            systemGestureExclusionRects = exclusionRectList
        } else {
            systemGestureExclusionRects = emptyList()
        }
    }

    private fun updateDiagnosticPaints() {
        val (fillColor, strokeColor) = when (currentRole) {
            EdgeRole.SLIDE -> if (edge == EdgeSide.LEFT) {
                0x552979FF to 0xCC2979FF.toInt()
            } else {
                0x5500BFA5 to 0xCC00BFA5.toInt()
            }

            EdgeRole.SLIDEBAR -> if (edge == EdgeSide.LEFT) {
                0x55FF9100 to 0xCCFF9100.toInt()
            } else {
                0x55AA00FF.toInt() to 0xCCAA00FF.toInt()
            }

            EdgeRole.DISABLED -> 0x00000000 to 0x00000000
        }
        fillPaint.color = fillColor
        strokePaint.color = strokeColor
        strokePaint.strokeWidth = strokeWidthPx
    }

    private companion object {
        const val TRIGGER_SWIPE_THRESHOLD_DP: Int = 14
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object Api33PassthroughApplier {
    fun apply(service: AccessibilityService, rects: List<ScreenRect>) {
        val region = Region()
        for (rect in rects) {
            region.op(rect.left, rect.top, rect.right, rect.bottom, Region.Op.UNION)
        }
        service.setGestureDetectionPassthroughRegion(Display.DEFAULT_DISPLAY, region)
        service.setTouchExplorationPassthroughRegion(Display.DEFAULT_DISPLAY, region)
    }

    fun clear(service: AccessibilityService) {
        val empty = Region()
        service.setGestureDetectionPassthroughRegion(Display.DEFAULT_DISPLAY, empty)
        service.setTouchExplorationPassthroughRegion(Display.DEFAULT_DISPLAY, empty)
    }
}

/**
 * Android WindowManager + API 33+ passthrough implementation of [OverlayStripPlatformBridge].
 */
internal class WindowManagerEdgeTriggerController(
    private val service: AccessibilityService,
    private val onSwipeCaptured: (EdgeSwipeCapture, EdgeRole) -> Unit,
    private val onErrorLogger: (String, Exception) -> Unit,
) : OverlayStripPlatformBridge {

    private data class StripHolder(
        var view: EdgeTriggerStripView? = null,
        var params: WindowManager.LayoutParams? = null,
        var isAttached: Boolean = false,
    )

    private val windowManager: WindowManager? by lazy {
        service.getSystemService(WindowManager::class.java)
    }
    private val leftHolder = StripHolder()
    private val rightHolder = StripHolder()

    override fun applyOverlayState(
        config: EdgeTriggerConfig,
        env: WindowEnvironmentSnapshot,
        evaluation: EdgeTriggerEvaluation,
    ): OverlayApplyOutcome {
        val wm = windowManager
        val leftFailed: Boolean
        val rightFailed: Boolean
        if (wm == null) {
            leftFailed = evaluation.leftStrip.isVisible
            rightFailed = evaluation.rightStrip.isVisible
        } else {
            leftFailed = applySingleStrip(
                wm = wm,
                holder = leftHolder,
                stripEval = evaluation.leftStrip,
                screenBounds = env.screenBounds,
                density = env.density,
                config = config,
            )
            rightFailed = applySingleStrip(
                wm = wm,
                holder = rightHolder,
                stripEval = evaluation.rightStrip,
                screenBounds = env.screenBounds,
                density = env.density,
                config = config,
            )
        }

        val passthroughSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        var passthroughApplied = false
        if (passthroughSupported) {
            if (evaluation.shouldApplyPassthroughRegion) {
                try {
                    Api33PassthroughApplier.apply(service, evaluation.passthroughRects)
                    passthroughApplied = true
                } catch (e: Exception) {
                    onErrorLogger("Failed to apply Plan B passthrough regions", e)
                }
            } else {
                try {
                    Api33PassthroughApplier.clear(service)
                } catch (e: Exception) {
                    onErrorLogger("Failed to clear passthrough regions", e)
                }
            }
        }

        return OverlayApplyOutcome(
            leftAttachmentFailed = leftFailed,
            rightAttachmentFailed = rightFailed,
            passthroughApiSupported = passthroughSupported,
            passthroughApplied = passthroughApplied,
        )
    }

    override fun clearPassthroughRegions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                Api33PassthroughApplier.clear(service)
            } catch (e: Exception) {
                onErrorLogger("Failed to clear passthrough regions", e)
            }
        }
    }

    override fun detachViews() {
        detachSingleHolder(leftHolder)
        detachSingleHolder(rightHolder)
    }

    private fun applySingleStrip(
        wm: WindowManager,
        holder: StripHolder,
        stripEval: EdgeStripEvaluation,
        screenBounds: ScreenRect,
        density: Float,
        config: EdgeTriggerConfig,
    ): Boolean {
        if (!stripEval.isVisible) {
            val view = holder.view
            if (holder.isAttached && view != null) {
                view.systemGestureExclusionRects = emptyList()
                view.resetGestureTracking()
                if (view.visibility != View.GONE) {
                    view.visibility = View.GONE
                }
            }
            return false
        }

        val view = holder.view ?: EdgeTriggerStripView(
            context = service,
            edge = stripEval.edge,
            onSwipeCaptured = onSwipeCaptured,
        )
        val desiredX = stripEval.bounds.left - screenBounds.left
        val desiredY = stripEval.bounds.top - screenBounds.top
        val desiredW = stripEval.bounds.width
        val desiredH = stripEval.bounds.height

        if (!holder.isAttached) {
            val lp = createLayoutParams(stripEval.bounds, screenBounds)
            view.visibility = View.VISIBLE
            view.applyStripState(
                stripBounds = stripEval.bounds,
                screenHeightPx = screenBounds.height,
                role = stripEval.role,
                diagnosticVisible = config.diagnosticOverlayVisible,
                requestGestureExclusion = config.requestSystemGestureExclusion,
                density = density,
            )
            return try {
                wm.addView(view, lp)
                holder.view = view
                holder.params = lp
                holder.isAttached = true
                false
            } catch (e: Exception) {
                onErrorLogger("Failed to attach ${stripEval.edge} edge trigger view", e)
                holder.view = null
                holder.params = null
                holder.isAttached = false
                true
            }
        }

        val wasGone = view.visibility != View.VISIBLE
        val lp = holder.params ?: createLayoutParams(stripEval.bounds, screenBounds)
        val layoutChanged = lp.x != desiredX ||
            lp.y != desiredY ||
            lp.width != desiredW ||
            lp.height != desiredH
        lp.x = desiredX
        lp.y = desiredY
        lp.width = desiredW
        lp.height = desiredH

        if (wasGone) {
            view.visibility = View.VISIBLE
        }
        view.applyStripState(
            stripBounds = stripEval.bounds,
            screenHeightPx = screenBounds.height,
            role = stripEval.role,
            diagnosticVisible = config.diagnosticOverlayVisible,
            requestGestureExclusion = config.requestSystemGestureExclusion,
            density = density,
        )

        if (layoutChanged || wasGone) {
            return try {
                wm.updateViewLayout(view, lp)
                holder.params = lp
                false
            } catch (e: Exception) {
                onErrorLogger("Failed to update ${stripEval.edge} edge trigger layout", e)
                true
            }
        }

        return false
    }

    private fun detachSingleHolder(holder: StripHolder) {
        val view = holder.view
        val attached = holder.isAttached
        holder.view = null
        holder.params = null
        holder.isAttached = false
        if (attached && view != null) {
            try {
                view.systemGestureExclusionRects = emptyList()
                view.resetGestureTracking()
                windowManager?.removeViewImmediate(view)
            } catch (e: Exception) {
                onErrorLogger("Failed to detach edge trigger view", e)
            }
        }
    }

    @SuppressLint("RtlHardcoded")
    private fun createLayoutParams(
        bounds: ScreenRect,
        screenBounds: ScreenRect,
    ): WindowManager.LayoutParams = WindowManager.LayoutParams(
        bounds.width,
        bounds.height,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        // Physical glass edges (LEFT/RIGHT) must stay independent of RTL mirroring.
        gravity = Gravity.TOP or Gravity.LEFT
        x = bounds.left - screenBounds.left
        y = bounds.top - screenBounds.top
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        setFitInsetsTypes(0)
    }
}
