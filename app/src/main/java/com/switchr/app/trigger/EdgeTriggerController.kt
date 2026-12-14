package com.switchr.app.trigger

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.switchr.app.model.EdgeSide
import com.switchr.app.render.OverlayTouchListener
import com.switchr.app.service.SwitchrAccessibilityService
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Process-wide singleton providing the single EdgeTrigger DataStore and [EdgeTriggerConfigRepository].
 * Publishes unidirectionally to [SwitchrAccessibilityService.runtimeHub] without retaining Context
 * or View references in the service companion.
 */
object SwitchrEdgeTriggerStoreProvider {
    private const val TAG = "SwitchrEdgeTriggerStore"
    private const val DATASTORE_DIR = "datastore"
    private const val DATASTORE_FILE_NAME = "switchr_edge_triggers.preferences_pb"

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var sharedDataStore: DataStore<Preferences>? = null

    @Volatile
    private var sharedRepository: EdgeTriggerConfigRepository? = null

    fun getOrCreateRepository(context: Context): EdgeTriggerConfigRepository {
        sharedRepository?.let { return it }
        return synchronized(this) {
            sharedRepository?.let { return it }
            val appContext = context.applicationContext ?: context
            val file = File(File(appContext.filesDir, DATASTORE_DIR), DATASTORE_FILE_NAME)
            val dataStore = sharedDataStore ?: createFileBackedEdgeTriggerDataStore(
                file = file,
                scope = repoScope,
            ).also { sharedDataStore = it }

            val repository = EdgeTriggerConfigRepository(
                persistence = DataStoreEdgeTriggerPersistence(dataStore),
                ioDispatcher = Dispatchers.IO,
                currentHubConfigProvider = { SwitchrAccessibilityService.runtimeHub.configFlow.value },
                onStatePublished = { persisted ->
                    SwitchrAccessibilityService.runtimeHub.applyTriggerSettings(persisted)
                },
                onPersistenceSnapshotPublished = { snapshot ->
                    SwitchrAccessibilityService.runtimeHub.publishPersistenceSnapshot(snapshot)
                },
                onErrorLogger = { message, error ->
                    Log.e(TAG, message, error)
                },
            )
            sharedRepository = repository
            repository
        }
    }
}

/**
 * Zero-boxing high-frequency touch stream callback for 120 Hz edge trigger windows.
 */
fun interface EdgeTouchStreamListener {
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
    ): Boolean
}

/**
 * Native 120 Hz Canvas/View edge trigger strip attached via TYPE_ACCESSIBILITY_OVERLAY.
 * Supports unified split SWITCHER + DELEGATED_BACK zones with zero native toolkit leakage, zero I/O,
 * and zero object allocations in onDraw() or ACTION_MOVE.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class EdgeTriggerStripView(
    context: Context,
    private val edge: EdgeSide,
    private val onSwipeCaptured: (EdgeSwipeCapture, EdgeRole) -> Unit,
    private val touchStreamListener: EdgeTouchStreamListener? = null,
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
    private val backFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x44FF5252
    }
    private val backStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xCCFF5252.toInt()
    }
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFFFFFFF.toInt()
    }

    private var currentSwitchrBounds: ScreenRect = ScreenRect.EMPTY
    private var currentWindowBounds: ScreenRect = ScreenRect.EMPTY
    private var currentDelegatedBackZones: List<ScreenRect> = emptyList()
    private var currentScreenBounds: ScreenRect = ScreenRect.EMPTY
    private var currentScreenHeightPx: Int = 0
    private var currentDensity: Float = 1f
    private var currentRole: EdgeRole = EdgeRole.SLIDE
    private var currentDiagnosticVisible: Boolean = false
    private var currentRequestGestureExclusion: Boolean = true
    private var swipeThresholdPx: Float = 36f
    private var strokeWidthPx: Float = 2f

    private var hasLocalSwitchr: Boolean = false
    private var localSwitchrTop: Float = 0f
    private var localSwitchrBottom: Float = 0f
    private var backZoneCount: Int = 0
    private val backZoneTops = FloatArray(2)
    private val backZoneBottoms = FloatArray(2)

    fun applyStripState(
        switchrBounds: ScreenRect,
        windowBounds: ScreenRect,
        delegatedBackZones: List<ScreenRect>,
        screenBounds: ScreenRect,
        role: EdgeRole,
        diagnosticVisible: Boolean,
        requestGestureExclusion: Boolean,
        density: Float,
    ) {
        val visualChanged = currentRole != role ||
            currentDiagnosticVisible != diagnosticVisible ||
            currentSwitchrBounds != switchrBounds ||
            currentWindowBounds != windowBounds ||
            currentDelegatedBackZones != delegatedBackZones

        currentSwitchrBounds = switchrBounds
        currentWindowBounds = windowBounds
        currentDelegatedBackZones = java.util.List.copyOf(delegatedBackZones)
        currentScreenBounds = screenBounds
        currentScreenHeightPx = screenBounds.height
        currentDensity = if (density.isFinite() && density > 0f) density else 1f
        currentRole = role
        currentDiagnosticVisible = diagnosticVisible
        currentRequestGestureExclusion = requestGestureExclusion
        swipeThresholdPx = EdgeTriggerGeometryCalculator.dpToPx(TRIGGER_SWIPE_THRESHOLD_DP, density)
            .toFloat()
            .coerceAtLeast(1f)
        strokeWidthPx = EdgeTriggerGeometryCalculator.dpToPx(1, density).toFloat().coerceAtLeast(1f)

        val winTop = windowBounds.top.toFloat()
        hasLocalSwitchr = !switchrBounds.isEmpty && !windowBounds.isEmpty
        if (hasLocalSwitchr) {
            localSwitchrTop = (switchrBounds.top - winTop).coerceAtLeast(0f)
            localSwitchrBottom = (switchrBounds.bottom - winTop).coerceAtLeast(localSwitchrTop)
        } else {
            localSwitchrTop = 0f
            localSwitchrBottom = 0f
        }

        val count = minOf(delegatedBackZones.size, backZoneTops.size)
        backZoneCount = count
        for (i in 0 until count) {
            val z = delegatedBackZones[i]
            val zTop = (z.top - winTop).coerceAtLeast(0f)
            val zBottom = (z.bottom - winTop).coerceAtLeast(zTop)
            backZoneTops[i] = zTop
            backZoneBottoms[i] = zBottom
        }

        updateDiagnosticPaints()
        applyGestureExclusionRects(
            widthOverride = windowBounds.width,
            heightOverride = windowBounds.height,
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
        val halfStroke = strokeWidthPx * 0.5f

        for (i in 0 until backZoneCount) {
            val zTop = backZoneTops[i]
            val zBottom = backZoneBottoms[i].coerceAtMost(h)
            if (zBottom > zTop) {
                canvas.drawRect(0f, zTop, w, zBottom, backFillPaint)
                if (w > strokeWidthPx && zBottom - zTop > strokeWidthPx) {
                    canvas.drawRect(
                        halfStroke,
                        zTop + halfStroke,
                        w - halfStroke,
                        zBottom - halfStroke,
                        backStrokePaint,
                    )
                }
            }
        }

        if (hasLocalSwitchr) {
            val sTop = localSwitchrTop
            val sBottom = localSwitchrBottom.coerceAtMost(h)
            if (sBottom > sTop) {
                canvas.drawRect(0f, sTop, w, sBottom, fillPaint)
                if (w > strokeWidthPx && sBottom - sTop > strokeWidthPx) {
                    canvas.drawRect(
                        halfStroke,
                        sTop + halfStroke,
                        w - halfStroke,
                        sBottom - halfStroke,
                        strokePaint,
                    )
                }
                if (sTop > 0f) {
                    canvas.drawLine(0f, sTop, w, sTop, dividerPaint)
                }
                if (sBottom < h) {
                    canvas.drawLine(0f, sBottom, w, sBottom, dividerPaint)
                }
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (visibility != VISIBLE && event.actionMasked == MotionEvent.ACTION_DOWN) {
            return false
        }
        val streamListener = touchStreamListener
        if (streamListener != null) {
            val streamAction = when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> OverlayTouchListener.ACTION_DOWN
                MotionEvent.ACTION_MOVE -> OverlayTouchListener.ACTION_MOVE
                MotionEvent.ACTION_UP -> {
                    performClick()
                    OverlayTouchListener.ACTION_UP
                }
                MotionEvent.ACTION_CANCEL -> OverlayTouchListener.ACTION_CANCEL
                else -> return false
            }
            return streamListener.onEdgeTouch(
                edge = edge,
                role = currentRole,
                action = streamAction,
                rawX = event.rawX,
                rawY = event.rawY,
                eventTimeMs = event.eventTime,
                switchrBounds = currentSwitchrBounds,
                delegatedBackZones = currentDelegatedBackZones,
                screenBounds = currentScreenBounds,
                density = currentDensity,
            )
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
            stripBounds = currentSwitchrBounds,
            delegatedBackZones = currentDelegatedBackZones,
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
        if (visibility == VISIBLE &&
            currentRequestGestureExclusion &&
            targetWidth > 0 &&
            targetHeight > 0 &&
            !currentSwitchrBounds.isEmpty &&
            !currentWindowBounds.isEmpty
        ) {
            val exclTop = (currentSwitchrBounds.top - currentWindowBounds.top).coerceIn(0, targetHeight)
            val exclBottom = (currentSwitchrBounds.bottom - currentWindowBounds.top).coerceIn(exclTop, targetHeight)
            if (exclBottom > exclTop) {
                exclusionRect.set(0, exclTop, targetWidth, exclBottom)
                systemGestureExclusionRects = exclusionRectList
            } else {
                systemGestureExclusionRects = emptyList()
            }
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
        backStrokePaint.strokeWidth = strokeWidthPx
        dividerPaint.strokeWidth = strokeWidthPx * 1.5f
    }

    private companion object {
        const val TRIGGER_SWIPE_THRESHOLD_DP: Int = 14
    }
}

/**
 * Android WindowManager implementation of [OverlayStripPlatformBridge] delegating transactional
 * view/layout synchronization to [StripOverlaySynchronizer].
 */
internal class WindowManagerEdgeTriggerController(
    private val service: AccessibilityService,
    private val onSwipeCaptured: (EdgeSwipeCapture, EdgeRole) -> Unit,
    private val onErrorLogger: (String, Exception) -> Unit,
    private val touchStreamListener: EdgeTouchStreamListener? = null,
) : OverlayStripPlatformBridge {

    private val windowManager: WindowManager? by lazy {
        service.getSystemService(WindowManager::class.java)
    }
    private val leftSynchronizer = createSynchronizer(EdgeSide.LEFT)
    private val rightSynchronizer = createSynchronizer(EdgeSide.RIGHT)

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
            leftFailed = syncStrip(
                synchronizer = leftSynchronizer,
                stripEval = evaluation.leftStrip,
                screenBounds = env.screenBounds,
                density = env.density,
                config = config,
            )
            rightFailed = syncStrip(
                synchronizer = rightSynchronizer,
                stripEval = evaluation.rightStrip,
                screenBounds = env.screenBounds,
                density = env.density,
                config = config,
            )
        }

        return OverlayApplyOutcome(
            leftAttachmentFailed = leftFailed,
            rightAttachmentFailed = rightFailed,
        )
    }

    override fun detachViews() {
        leftSynchronizer.detach(EdgeSide.LEFT.name)
        rightSynchronizer.detach(EdgeSide.RIGHT.name)
    }

    private fun createSynchronizer(
        edge: EdgeSide,
    ): StripOverlaySynchronizer<EdgeTriggerStripView, WindowManager.LayoutParams> =
        StripOverlaySynchronizer(
            createView = {
                EdgeTriggerStripView(
                    context = service,
                    edge = edge,
                    onSwipeCaptured = onSwipeCaptured,
                    touchStreamListener = touchStreamListener,
                )
            },
            createLayoutParams = ::createLayoutParams,
            extractLayout = { lp ->
                StripWindowLayout(
                    x = lp.x,
                    y = lp.y,
                    width = lp.width,
                    height = lp.height,
                )
            },
            isViewVisible = { view -> view.visibility == View.VISIBLE },
            setViewVisible = { view, visible ->
                view.visibility = if (visible) View.VISIBLE else View.GONE
            },
            clearExclusionAndResetGesture = { view ->
                view.systemGestureExclusionRects = emptyList()
                view.resetGestureTracking()
            },
            addView = { view, lp ->
                val wm = windowManager ?: throw IllegalStateException("WindowManager unavailable")
                wm.addView(view, lp)
            },
            updateViewLayout = { view, lp ->
                val wm = windowManager ?: throw IllegalStateException("WindowManager unavailable")
                wm.updateViewLayout(view, lp)
            },
            removeViewImmediate = { view ->
                windowManager?.removeViewImmediate(view)
            },
            onErrorLogger = onErrorLogger,
        )

    private fun syncStrip(
        synchronizer: StripOverlaySynchronizer<EdgeTriggerStripView, WindowManager.LayoutParams>,
        stripEval: EdgeStripEvaluation,
        screenBounds: ScreenRect,
        density: Float,
        config: EdgeTriggerConfig,
    ): Boolean {
        val hasWindow = stripEval.isVisible && !stripEval.windowBounds.isEmpty
        val desiredLayout = if (hasWindow) {
            StripWindowLayout(
                x = stripEval.windowBounds.left - screenBounds.left,
                y = stripEval.windowBounds.top - screenBounds.top,
                width = stripEval.windowBounds.width,
                height = stripEval.windowBounds.height,
            )
        } else {
            null
        }
        return synchronizer.sync(
            isVisible = hasWindow,
            desiredLayout = desiredLayout,
            edgeLabel = stripEval.edge.name,
            applyStripState = { view ->
                view.applyStripState(
                    switchrBounds = stripEval.bounds,
                    windowBounds = stripEval.windowBounds,
                    delegatedBackZones = stripEval.delegatedBackZones,
                    screenBounds = screenBounds,
                    role = stripEval.role,
                    diagnosticVisible = config.diagnosticOverlayVisible,
                    requestGestureExclusion = config.requestSystemGestureExclusion,
                    density = density,
                )
            },
        )
    }

    @SuppressLint("RtlHardcoded")
    private fun createLayoutParams(layout: StripWindowLayout): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            layout.width,
            layout.height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // Physical glass edges (LEFT/RIGHT) must stay independent of RTL mirroring.
            gravity = Gravity.TOP or Gravity.LEFT
            x = layout.x
            y = layout.y
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
        }
}
