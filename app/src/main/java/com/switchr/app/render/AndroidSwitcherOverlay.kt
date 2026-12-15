package com.switchr.app.render

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.TextPaint
import android.text.TextUtils
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EdgeEffect
import android.widget.OverScroller
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.switchr.app.iconpack.IconPackRepository
import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherMode
import com.switchr.app.model.SwitcherRenderState
import com.switchr.app.privileged.AppLaunchTransitionMode
import com.switchr.app.service.SwitchrAccessibilityService
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Android OverScroller implementation of [ScrollerPhysicsPort].
 */
internal class AndroidOverScrollerAdapter(
    context: Context,
) : ScrollerPhysicsPort {
    private val scroller = OverScroller(context)

    override val isFinished: Boolean
        get() = scroller.isFinished

    override val currentY: Int
        get() = scroller.currY

    override fun forceFinished(finished: Boolean) {
        scroller.forceFinished(finished)
    }

    override fun startFling(startY: Int, velocityY: Int, minY: Int, maxY: Int) {
        scroller.fling(0, startY, 0, velocityY, 0, 0, minY, maxOf(minY, maxY))
    }

    override fun computeScrollOffset(): Boolean = scroller.computeScrollOffset()

    override fun currentVelocity(): Float = scroller.currVelocity
}

internal interface ChoreographerSchedulerPort {
    fun postFrameCallback(callback: Choreographer.FrameCallback)
    fun removeFrameCallback(callback: Choreographer.FrameCallback)
}

internal class AndroidChoreographerSchedulerPort : ChoreographerSchedulerPort {
    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }

    override fun postFrameCallback(callback: Choreographer.FrameCallback) {
        choreographer.postFrameCallback(callback)
    }

    override fun removeFrameCallback(callback: Choreographer.FrameCallback) {
        choreographer.removeFrameCallback(callback)
    }
}

/**
 * Zero-allocation 120 Hz [FrameClockDriver] backed by [Choreographer].
 */
internal class ChoreographerFrameClockDriver(
    private val scheduler: ChoreographerSchedulerPort = AndroidChoreographerSchedulerPort(),
) : FrameClockDriver {
    private var activeCallback: FrameTickCallback? = null
    private var isFrameScheduled: Boolean = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            isFrameScheduled = false
            val cb = activeCallback ?: return
            try {
                cb.onFrame(frameTimeNanos)
            } catch (t: Throwable) {
                activeCallback = null
                isFrameScheduled = false
                scheduler.removeFrameCallback(this)
                throw t
            }
            if (activeCallback != null && !isFrameScheduled) {
                isFrameScheduled = true
                scheduler.postFrameCallback(this)
            }
        }
    }

    override val isRunning: Boolean
        get() = activeCallback != null

    override fun start(callback: FrameTickCallback) {
        activeCallback = callback
        if (!isFrameScheduled) {
            isFrameScheduled = true
            scheduler.postFrameCallback(frameCallback)
        }
    }

    override fun stop() {
        activeCallback = null
        if (isFrameScheduled) {
            isFrameScheduled = false
        }
        scheduler.removeFrameCallback(frameCallback)
    }
}

/**
 * Zero-allocation [GestureTimerScheduler] using pre-allocated Runnables on a main-looper Handler.
 */
internal class HandlerGestureTimerScheduler(
    looper: Looper,
    private val onTimerTick: (TimerToken, Long) -> Unit,
) : GestureTimerScheduler {
    private val handler = Handler(looper)
    private val tokenRunnables: Array<Runnable> = Array(TimerToken.entries.size) { idx ->
        val token = TimerToken.entries[idx]
        Runnable {
            onTimerTick(token, SystemClock.uptimeMillis())
        }
    }

    override fun scheduleAt(token: TimerToken, uptimeMs: Long) {
        val runnable = tokenRunnables[token.ordinal]
        handler.removeCallbacks(runnable)
        handler.postAtTime(runnable, uptimeMs)
    }

    override fun cancel(token: TimerToken) {
        handler.removeCallbacks(tokenRunnables[token.ordinal])
    }

    override fun cancelAll() {
        for (i in 0 until tokenRunnables.size) {
            handler.removeCallbacks(tokenRunnables[i])
        }
    }
}

/**
 * Pixel 9 LRA haptic performer pre-building [VibrationEffect.Composition] instances once
 * for zero-allocation haptic feedback during 120 Hz edge gestures.
 */
internal class AndroidLraHapticsPerformer(
    context: Context,
) : HapticCuePerformer {
    private val vibrator: Vibrator? = runCatching {
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    }.getOrNull()

    private val effectsByCue: Array<VibrationEffect?> = Array(SwitcherHapticCue.entries.size) { idx ->
        buildEffectForCue(SwitcherHapticCue.entries[idx])
    }

    @SuppressLint("MissingPermission")
    override fun performHaptic(cue: SwitcherHapticCue) {
        val vib = vibrator ?: return
        val effect = effectsByCue[cue.ordinal] ?: return
        runCatching {
            if (vib.hasVibrator()) {
                vib.vibrate(effect)
            }
        }
    }

    private fun buildEffectForCue(cue: SwitcherHapticCue): VibrationEffect? {
        val vib = vibrator ?: return null
        val (primitiveId, scale, fallbackPredefined) = when (cue) {
            SwitcherHapticCue.QUICK_FLIP_TICK ->
                Triple(VibrationEffect.Composition.PRIMITIVE_TICK, 0.85f, VibrationEffect.EFFECT_TICK)
            SwitcherHapticCue.SLIDE_ACTIVATE_TICK ->
                Triple(VibrationEffect.Composition.PRIMITIVE_TICK, 0.75f, VibrationEffect.EFFECT_TICK)
            SwitcherHapticCue.DIRECTIONAL_ARM_TICK ->
                Triple(VibrationEffect.Composition.PRIMITIVE_TICK, 0.80f, VibrationEffect.EFFECT_TICK)
            SwitcherHapticCue.DELEGATED_BACK_TICK ->
                Triple(VibrationEffect.Composition.PRIMITIVE_TICK, 0.90f, VibrationEffect.EFFECT_TICK)
            SwitcherHapticCue.SHUFFLE_LOW_TICK ->
                Triple(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.65f, VibrationEffect.EFFECT_TICK)
            SwitcherHapticCue.SLIDEBAR_ITEM_TICK ->
                Triple(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.60f, VibrationEffect.EFFECT_TICK)
            SwitcherHapticCue.DWELL_SLIDEBAR_CLICK ->
                Triple(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.85f, VibrationEffect.EFFECT_CLICK)
            SwitcherHapticCue.COMMIT_CLICK ->
                Triple(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.85f, VibrationEffect.EFFECT_CLICK)
            SwitcherHapticCue.CLOSE_THRESHOLD_THUD ->
                Triple(VibrationEffect.Composition.PRIMITIVE_THUD, 0.95f, VibrationEffect.EFFECT_HEAVY_CLICK)
        }

        val supported = runCatching { vib.areAllPrimitivesSupported(primitiveId) }.getOrDefault(false)
        if (supported) {
            return runCatching {
                VibrationEffect.startComposition()
                    .addPrimitive(primitiveId, scale)
                    .compose()
            }.getOrNull()
        }

        if (primitiveId == VibrationEffect.Composition.PRIMITIVE_LOW_TICK) {
            val tickSupported = runCatching {
                vib.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK)
            }.getOrDefault(false)
            if (tickSupported) {
                return runCatching {
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, scale)
                        .compose()
                }.getOrNull()
            }
        }

        return runCatching { VibrationEffect.createPredefined(fallbackPredefined) }.getOrNull()
    }
}

object SwitcherPreferencesCodec {
    val KEY_SLIDE_PRESET: Preferences.Key<String> = stringPreferencesKey("slide_preset_v1")
    val KEY_SWIPE_DOWN_ACTION: Preferences.Key<String> = stringPreferencesKey("swipe_down_action_v1")
    val KEY_SWIPE_UP_ACTION: Preferences.Key<String> = stringPreferencesKey("swipe_up_action_v1")
    val KEY_LIVE_SWITCHING: Preferences.Key<Boolean> = booleanPreferencesKey("live_switching_enabled_v1")
    val KEY_BOTTOM_UP_ORDER: Preferences.Key<Boolean> = booleanPreferencesKey("bottom_up_order_v1")
    val KEY_QUICK_FLIP: Preferences.Key<Boolean> = booleanPreferencesKey("quick_flip_enabled_v1")
    val KEY_OVERLAY_OPACITY: Preferences.Key<Float> = floatPreferencesKey("overlay_opacity_v1")
    val KEY_SLIDEBAR_DWELL_MS: Preferences.Key<Long> = longPreferencesKey("slidebar_dwell_ms_v1")
    val KEY_DYNAMIC_APP_ACCENT: Preferences.Key<Boolean> = booleanPreferencesKey("dynamic_app_accent_v1")
    val KEY_SLIDEBAR_TRANSITION_ANIM: Preferences.Key<Boolean> = booleanPreferencesKey("slidebar_transition_anim_v1")
    val KEY_SLIDEBAR_HOME_BUTTON: Preferences.Key<Boolean> = booleanPreferencesKey("slidebar_home_button_v1")
    val KEY_THUMB_ANCHOR_ENABLED: Preferences.Key<Boolean> = booleanPreferencesKey("thumb_anchor_enabled_v1")
    val KEY_SLIDE_CARD_SCALE: Preferences.Key<Float> = floatPreferencesKey("slide_card_scale_v1")
    val KEY_SLIDE_ICON_SCALE: Preferences.Key<Float> = floatPreferencesKey("slide_icon_scale_v1")
    val KEY_SLIDE_TEXT_SCALE: Preferences.Key<Float> = floatPreferencesKey("slide_text_scale_v1")
    val KEY_SLIDEBAR_WIDTH_SCALE: Preferences.Key<Float> = floatPreferencesKey("slidebar_width_scale_v1")
    val KEY_SLIDEBAR_MAX_HEIGHT_FRACTION: Preferences.Key<Float> = floatPreferencesKey("slidebar_max_height_fraction_v1")
    val KEY_SLIDEBAR_ITEM_SCALE: Preferences.Key<Float> = floatPreferencesKey("slidebar_item_scale_v1")
    val KEY_SLIDEBAR_TEXT_SCALE: Preferences.Key<Float> = floatPreferencesKey("slidebar_text_scale_v1")
    val KEY_SWIPE_UP_THRESHOLD_DP: Preferences.Key<Float> = floatPreferencesKey("swipe_up_threshold_dp_v1")
    val KEY_SWIPE_DOWN_THRESHOLD_DP: Preferences.Key<Float> =
        floatPreferencesKey("swipe_down_threshold_dp_v1")
    val KEY_APP_LAUNCH_TRANSITION_MODE: Preferences.Key<String> =
        stringPreferencesKey("app_launch_transition_mode_v1")
    val KEY_DEBUG_TRACING_ENABLED: Preferences.Key<Boolean> =
        booleanPreferencesKey("debug_tracing_enabled_v1")

    private fun decodeBoundedFloat(
        prefs: Preferences,
        key: Preferences.Key<Float>,
        min: Float,
        max: Float,
        default: Float,
    ): Float {
        val raw = prefs[key]
        return if (raw != null && raw.isFinite()) raw.coerceIn(min, max) else default
    }

    fun decodeConfig(prefs: Preferences): SwitcherConfig {
        val presetToken = prefs[KEY_SLIDE_PRESET]?.trim().orEmpty()
        val preset = SlideVisualPreset.entries.firstOrNull { it.name == presetToken }
            ?: SlideVisualPreset.MATERIAL_YOU_TONAL

        val downToken = prefs[KEY_SWIPE_DOWN_ACTION]?.trim().orEmpty()
        val downAction = SlideVerticalAction.entries.firstOrNull { it.name == downToken }
            ?: SlideVerticalAction.HOME

        val upToken = prefs[KEY_SWIPE_UP_ACTION]?.trim().orEmpty()
        val upAction = SlideVerticalAction.entries.firstOrNull { it.name == upToken }
            ?: SlideVerticalAction.CANCEL

        val overlayOpacity = decodeBoundedFloat(
            prefs,
            KEY_OVERLAY_OPACITY,
            SwitcherConfig.MIN_OVERLAY_OPACITY,
            SwitcherConfig.MAX_OVERLAY_OPACITY,
            SwitcherConfig.DEFAULT_OVERLAY_OPACITY,
        )

        val slidebarDwellMs = (prefs[KEY_SLIDEBAR_DWELL_MS] ?: SwitcherConfig.DEFAULT_SLIDEBAR_DWELL_MS)
            .coerceIn(SwitcherConfig.MIN_SLIDEBAR_DWELL_MS, SwitcherConfig.MAX_SLIDEBAR_DWELL_MS)

        val transitionMode =
            AppLaunchTransitionMode.fromStorageName(prefs[KEY_APP_LAUNCH_TRANSITION_MODE])

        return SwitcherConfig(
            slidePreset = preset,
            swipeDownAction = downAction,
            swipeUpAction = upAction,
            liveSwitchingEnabled = prefs[KEY_LIVE_SWITCHING] ?: false,
            bottomUpOrder = prefs[KEY_BOTTOM_UP_ORDER] ?: false,
            quickFlipEnabled = prefs[KEY_QUICK_FLIP] ?: true,
            overlayOpacity = overlayOpacity,
            slidebarDwellMs = slidebarDwellMs,
            dynamicAppAccentEnabled = prefs[KEY_DYNAMIC_APP_ACCENT] ?: true,
            slidebarTransitionAnimationEnabled = prefs[KEY_SLIDEBAR_TRANSITION_ANIM] ?: true,
            slidebarHomeButtonEnabled = prefs[KEY_SLIDEBAR_HOME_BUTTON] ?: true,
            thumbAnchorEnabled = prefs[KEY_THUMB_ANCHOR_ENABLED] ?: true,
            slideCardScale = decodeBoundedFloat(
                prefs,
                KEY_SLIDE_CARD_SCALE,
                SwitcherConfig.MIN_SLIDE_CARD_SCALE,
                SwitcherConfig.MAX_SLIDE_CARD_SCALE,
                SwitcherConfig.DEFAULT_SLIDE_CARD_SCALE,
            ),
            slideIconScale = decodeBoundedFloat(
                prefs,
                KEY_SLIDE_ICON_SCALE,
                SwitcherConfig.MIN_SLIDE_ICON_SCALE,
                SwitcherConfig.MAX_SLIDE_ICON_SCALE,
                SwitcherConfig.DEFAULT_SLIDE_ICON_SCALE,
            ),
            slideTextScale = decodeBoundedFloat(
                prefs,
                KEY_SLIDE_TEXT_SCALE,
                SwitcherConfig.MIN_SLIDE_TEXT_SCALE,
                SwitcherConfig.MAX_SLIDE_TEXT_SCALE,
                SwitcherConfig.DEFAULT_SLIDE_TEXT_SCALE,
            ),
            slidebarWidthScale = decodeBoundedFloat(
                prefs,
                KEY_SLIDEBAR_WIDTH_SCALE,
                SwitcherConfig.MIN_SLIDEBAR_WIDTH_SCALE,
                SwitcherConfig.MAX_SLIDEBAR_WIDTH_SCALE,
                SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE,
            ),
            slidebarMaxHeightFraction = decodeBoundedFloat(
                prefs,
                KEY_SLIDEBAR_MAX_HEIGHT_FRACTION,
                SwitcherConfig.MIN_SLIDEBAR_MAX_HEIGHT_FRACTION,
                SwitcherConfig.MAX_SLIDEBAR_MAX_HEIGHT_FRACTION,
                SwitcherConfig.DEFAULT_SLIDEBAR_MAX_HEIGHT_FRACTION,
            ),
            slidebarItemScale = decodeBoundedFloat(
                prefs,
                KEY_SLIDEBAR_ITEM_SCALE,
                SwitcherConfig.MIN_SLIDEBAR_ITEM_SCALE,
                SwitcherConfig.MAX_SLIDEBAR_ITEM_SCALE,
                SwitcherConfig.DEFAULT_SLIDEBAR_ITEM_SCALE,
            ),
            slidebarTextScale = decodeBoundedFloat(
                prefs,
                KEY_SLIDEBAR_TEXT_SCALE,
                SwitcherConfig.MIN_SLIDEBAR_TEXT_SCALE,
                SwitcherConfig.MAX_SLIDEBAR_TEXT_SCALE,
                SwitcherConfig.DEFAULT_SLIDEBAR_TEXT_SCALE,
            ),
            swipeUpThresholdDp = decodeBoundedFloat(
                prefs,
                KEY_SWIPE_UP_THRESHOLD_DP,
                SwitcherConfig.MIN_SWIPE_UP_THRESHOLD_DP,
                SwitcherConfig.MAX_SWIPE_UP_THRESHOLD_DP,
                SwitcherConfig.DEFAULT_SWIPE_UP_THRESHOLD_DP,
            ),
            appLaunchTransitionMode = transitionMode,
            debugTracingEnabled = prefs[KEY_DEBUG_TRACING_ENABLED] ?: false,
            swipeDownThresholdDp = decodeBoundedFloat(
                prefs,
                KEY_SWIPE_DOWN_THRESHOLD_DP,
                SwitcherConfig.MIN_SWIPE_DOWN_THRESHOLD_DP,
                SwitcherConfig.MAX_SWIPE_DOWN_THRESHOLD_DP,
                SwitcherConfig.DEFAULT_SWIPE_DOWN_THRESHOLD_DP,
            ),
        )
    }

    fun writeConfig(prefs: MutablePreferences, config: SwitcherConfig) {
        prefs[KEY_SLIDE_PRESET] = config.slidePreset.name
        prefs[KEY_SWIPE_DOWN_ACTION] = config.swipeDownAction.name
        prefs[KEY_SWIPE_UP_ACTION] = config.swipeUpAction.name
        prefs[KEY_LIVE_SWITCHING] = config.liveSwitchingEnabled
        prefs[KEY_BOTTOM_UP_ORDER] = config.bottomUpOrder
        prefs[KEY_QUICK_FLIP] = config.quickFlipEnabled
        prefs[KEY_OVERLAY_OPACITY] = config.overlayOpacity
        prefs[KEY_SLIDEBAR_DWELL_MS] = config.slidebarDwellMs
        prefs[KEY_DYNAMIC_APP_ACCENT] = config.dynamicAppAccentEnabled
        prefs[KEY_SLIDEBAR_TRANSITION_ANIM] = config.slidebarTransitionAnimationEnabled
        prefs[KEY_SLIDEBAR_HOME_BUTTON] = config.slidebarHomeButtonEnabled
        prefs[KEY_THUMB_ANCHOR_ENABLED] = config.thumbAnchorEnabled
        prefs[KEY_SLIDE_CARD_SCALE] = config.slideCardScale
        prefs[KEY_SLIDE_ICON_SCALE] = config.slideIconScale
        prefs[KEY_SLIDE_TEXT_SCALE] = config.slideTextScale
        prefs[KEY_SLIDEBAR_WIDTH_SCALE] = config.slidebarWidthScale
        prefs[KEY_SLIDEBAR_MAX_HEIGHT_FRACTION] = config.slidebarMaxHeightFraction
        prefs[KEY_SLIDEBAR_ITEM_SCALE] = config.slidebarItemScale
        prefs[KEY_SLIDEBAR_TEXT_SCALE] = config.slidebarTextScale
        prefs[KEY_SWIPE_UP_THRESHOLD_DP] = config.swipeUpThresholdDp
        prefs[KEY_SWIPE_DOWN_THRESHOLD_DP] = config.swipeDownThresholdDp
        prefs[KEY_APP_LAUNCH_TRANSITION_MODE] = config.appLaunchTransitionMode.name
        prefs[KEY_DEBUG_TRACING_ENABLED] = config.debugTracingEnabled
    }
}

class DataStoreSwitcherConfigPersistence(
    private val dataStore: DataStore<Preferences>,
) : SwitcherConfigPersistenceStore {
    override suspend fun readConfig(): SwitcherConfig {
        val prefs = dataStore.data.first()
        return SwitcherPreferencesCodec.decodeConfig(prefs)
    }

    override suspend fun writeConfig(config: SwitcherConfig) {
        dataStore.edit { prefs ->
            SwitcherPreferencesCodec.writeConfig(prefs, config)
        }
    }
}

fun createFileBackedSwitcherConfigDataStore(
    file: File,
    scope: CoroutineScope,
): DataStore<Preferences> = PreferenceDataStoreFactory.create(
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
    scope = scope,
    produceFile = {
        file.parentFile?.mkdirs()
        file
    },
)

/**
 * Process-wide singleton providing the single SwitcherConfig DataStore and [SwitcherConfigRepository].
 * Publishes unidirectionally to [SwitchrAccessibilityService.switcherRuntimeHub] without retaining
 * Context or View references in the service companion.
 */
object SwitchrSwitcherConfigStoreProvider {
    private const val TAG = "SwitchrSwitcherStore"
    private const val DATASTORE_DIR = "datastore"
    private const val DATASTORE_FILE_NAME = "switchr_switcher_config.preferences_pb"

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var sharedDataStore: DataStore<Preferences>? = null

    @Volatile
    private var sharedRepository: SwitcherConfigRepository? = null

    fun getOrCreateRepository(context: Context): SwitcherConfigRepository {
        sharedRepository?.let { return it }
        return synchronized(this) {
            sharedRepository?.let { return it }
            val appContext = context.applicationContext ?: context
            val file = File(File(appContext.filesDir, DATASTORE_DIR), DATASTORE_FILE_NAME)
            val dataStore = sharedDataStore ?: createFileBackedSwitcherConfigDataStore(
                file = file,
                scope = repoScope,
            ).also { sharedDataStore = it }

            val repository = SwitcherConfigRepository(
                persistence = DataStoreSwitcherConfigPersistence(dataStore),
                ioDispatcher = Dispatchers.IO,
                onConfigPublished = { cfg ->
                    SwitchrAccessibilityService.switcherRuntimeHub.publishConfig(cfg)
                },
                onPersistenceHealthChanged = { hydrated, degraded ->
                    SwitchrAccessibilityService.switcherRuntimeHub.publishPersistenceHealth(
                        isHydrated = hydrated,
                        isPersistenceDegraded = degraded,
                    )
                },
                onErrorLogger = { message, error ->
                    android.util.Log.e(TAG, message, error)
                },
            )
            sharedRepository = repository
            repository
        }
    }
}

/**
 * Native 120 Hz View/Canvas overlay rendering Slide (3 presets), Slidebar (1D/inercia/stretch/auto-scroll),
 * 1A Quick Flip flash, 2B morphing, 2C close progress + unsupported hint, and Delegated Back elastic arrow.
 * Zero Jetpack Compose, zero UI-thread I/O, and zero allocations in onDraw() or onTouchEvent().
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class SwitcherOverlayView(
    context: Context,
    private val iconPackRepoProvider: () -> IconPackRepository<Bitmap>?,
    private val coroutineScope: CoroutineScope,
    private val onVisualEffectsIdle: () -> Unit,
) : View(context) {

    private val density: Float
        get() = resources.displayMetrics.density.let { if (it.isFinite() && it > 0f) it else 1f }

    private var renderState: SwitcherRenderState = SwitcherRenderState()
    private var viewportState: SlidebarViewportSnapshot = SlidebarViewportSnapshot()
    private var visualConfig: SwitcherConfig = SwitcherConfig()
    private var delegatedBackState: DelegatedBackVisualState = DelegatedBackVisualState()
    private var overlayTouchListener: OverlayTouchListener? = null
    private var lastIconPackGeneration: Long = -1L

    // Pre-allocated item render buffers (0 allocations in onDraw)
    private val primaryBitmaps = arrayOfNulls<Bitmap>(MAX_RENDER_ITEMS)
    private val secondaryBitmaps = arrayOfNulls<Bitmap>(MAX_RENDER_ITEMS)
    private val ellipsizedLabels = Array(MAX_RENDER_ITEMS) { "" }
    private val pillEllipsizedLabels = Array(MAX_RENDER_ITEMS) { "" }
    private val latchedEllipsizedLabels = Array(MAX_RENDER_ITEMS) { "" }
    private var latchedHomeLabel: String = LABEL_HOME
    private val monogramChars = CharArray(MAX_RENDER_ITEMS) { ' ' }
    private val secondaryMonogramChars = CharArray(MAX_RENDER_ITEMS) { ' ' }
    private val itemAccentColors = IntArray(MAX_RENDER_ITEMS) { DEFAULT_ACCENT_COLOR }
    private val itemZoomSprings = Array(MAX_RENDER_ITEMS) {
        SpringValue1D(
            initialValue = 1f,
            stiffness = SpringValue1D.STIFFNESS_MAGNIFY,
            dampingRatio = SpringValue1D.DAMPING_CRITICAL,
        )
    }
    private val slidebarEntranceSpring = SpringValue1D(
        initialValue = 1f,
        stiffness = SpringValue1D.STIFFNESS_SNAPPY,
        dampingRatio = SpringValue1D.DAMPING_CRITICAL,
    )
    private val slidebarExpandSpring = SpringValue1D(
        initialValue = 0f,
        stiffness = SpringValue1D.STIFFNESS_SNAPPY,
        dampingRatio = SpringValue1D.DAMPING_CRITICAL,
    )
    private val requestedPrewarmKeys = HashSet<AppProfileKey>(MAX_RENDER_ITEMS)

    // Pre-allocated geometry & paths
    private val cardRectF = RectF()
    private val slideRectF = RectF()
    private val slidebarRectF = RectF()
    private val pillRectF = RectF()
    private val iconDstRectF = RectF()
    private val clipRectF = RectF()
    private val bitmapSrcRect = Rect()
    private val badgeRectF = RectF()
    private val dstInXfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    private var cachedSlidebarMetrics: SlidebarLayoutMetrics = SlidebarLayoutMetrics()
    private var lastMetricsEdge: EdgeSide? = null
    private var lastMetricsItems: List<SwitcherItemModel>? = null
    private var lastMetricsAnchorY: Float = Float.NaN
    private var lastMetricsBottomUp: Boolean = false
    private var lastMetricsWidth: Int = -1
    private var lastMetricsHeight: Int = -1
    private var lastMetricsDensity: Float = -1f
    private var lastMetricsMruAnchorItemIndex: Int = -1
    private var lastMetricsLatched: Boolean = false
    private var lastMetricsShowHomeFooter: Boolean = true
    private var lastMetricsThumbAnchorEnabled: Boolean = true
    private var lastMetricsWidthScale: Float = SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE
    private var lastMetricsMaxHeightFraction: Float = SwitcherConfig.DEFAULT_SLIDEBAR_MAX_HEIGHT_FRACTION
    private var lastMetricsItemScale: Float = SwitcherConfig.DEFAULT_SLIDEBAR_ITEM_SCALE
    private var frostedHaloIconScale: Float = -1f
    private val backWavePath = Path()
    private val chevronPath = Path()
    private val closeGlyphPath = Path()
    private val homeGlyphPath = Path()
    private val cardClipPath = Path()

    // Pre-allocated paints
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val pillTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        isFakeBoldText = true
    }
    private val latchedRowTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        isFakeBoldText = false
    }
    private val monogramPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val badgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        color = Color.WHITE
    }
    private val fadeMaskPaint = Paint()

    // Cached shaders & GPU Frosted RenderNode (never rebuilt inside onDraw)
    private val frostedHaloNode = RenderNode("SlideFrostedHalo")
    private var frostedHaloRecordedPkg: String? = null
    private var frostedHaloRecordedUserId: Int = AppProfileKey.PERSONAL_USER_ID
    private var frostedHaloRecordedBitmap: Bitmap? = null
    private var frostedHaloRecordedAccent: Int = 0
    private var frostedHaloSizePx: Int = 0
    private var frostedBlurRadiusPx: Float = 0f

    private val glassSpecularMatrix = Matrix()
    private var cachedGlassSpecularShader: LinearGradient? = null
    private var cachedGlassSpecularAccent: Int = 0
    private var cachedGlassSpecularDarkMode: Boolean = false
    private var cachedTopFadeShader: LinearGradient? = null
    private var cachedBottomFadeShader: LinearGradient? = null
    private var lastFadeViewportTop: Float = -1f
    private var lastFadeViewportBottom: Float = -1f
    private var lastFadeRampPx: Float = -1f
    private var lastEdgeEffectWidth: Int = -1

    // Android 12+ stretch overscroll EdgeEffects
    private val topEdgeEffect = EdgeEffect(context)
    private val bottomEdgeEffect = EdgeEffect(context)
    private var lastTopOverscrollPull: Float = 0f
    private var lastBottomOverscrollPull: Float = 0f

    // Transient 120 Hz effect timers (1A quick flip flash, 2C unsupported toast)
    private var quickFlipFlashStartMs: Long = 0L
    private var quickFlipFlashEdge: EdgeSide = EdgeSide.LEFT
    private var quickFlipFlashAnchorY: Float = 0f
    private var quickFlipFlashAccent: Int = DEFAULT_ACCENT_COLOR
    private var closeUnsupportedStartMs: Long = 0L
    private var closeUnsupportedLabel: String = ""

    // Cached Material You palette resolved outside onDraw
    private var isDarkMode: Boolean = false
    private var sysSurfaceColor: Int = 0xFFF3F6FC.toInt()
    private var sysSurfaceContainerHigh: Int = 0xFFE8EDF5.toInt()
    private var sysOnSurface: Int = 0xFF1A1C1E.toInt()
    private var sysOnSurfaceVariant: Int = 0xFF44474E.toInt()
    private var sysPrimary: Int = 0xFF0061A4.toInt()
    private var sysPrimaryContainer: Int = 0xFFD1E4FF.toInt()
    private var sysOnPrimaryContainer: Int = 0xFF001D36.toInt()
    private var sysErrorContainer: Int = 0xFFFFDAD6.toInt()
    private var sysOnErrorContainer: Int = 0xFF410002.toInt()
    private var sysOutlineVariant: Int = 0xFFC4C6D0.toInt()

    // Dedicated lightweight Choreographer driver for local view animations (zoom, quick flip, toast)
    private val choreographer: Choreographer by lazy { Choreographer.getInstance() }
    private var localAnimRunning: Boolean = false
    private var localFrameScheduled: Boolean = false
    private var lastLocalFrameNanos: Long = 0L
    private val localFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            localFrameScheduled = false
            if (!localAnimRunning) return
            val dtNanos = if (lastLocalFrameNanos <= 0L) 8_333_333L else (frameTimeNanos - lastLocalFrameNanos).coerceAtLeast(0L)
            lastLocalFrameNanos = frameTimeNanos

            var anyActive = false
            if (slidebarEntranceSpring.advanceByNanos(dtNanos)) {
                anyActive = true
            }
            if (slidebarExpandSpring.advanceByNanos(dtNanos)) {
                anyActive = true
            }
            val count = minOf(renderState.items.size, MAX_RENDER_ITEMS)
            for (i in 0 until count) {
                if (itemZoomSprings[i].advanceByNanos(dtNanos)) {
                    anyActive = true
                }
            }
            val nowMs = SystemClock.uptimeMillis()
            if (quickFlipFlashStartMs > 0L) {
                if (nowMs - quickFlipFlashStartMs < QUICK_FLIP_FLASH_DURATION_MS) {
                    anyActive = true
                } else {
                    quickFlipFlashStartMs = 0L
                }
            }
            if (closeUnsupportedStartMs > 0L) {
                if (nowMs - closeUnsupportedStartMs < CLOSE_UNSUPPORTED_DURATION_MS) {
                    anyActive = true
                } else {
                    closeUnsupportedStartMs = 0L
                }
            }

            invalidate()
            if (anyActive) {
                if (localAnimRunning && !localFrameScheduled) {
                    localFrameScheduled = true
                    choreographer.postFrameCallback(this)
                }
            } else {
                localAnimRunning = false
                lastLocalFrameNanos = 0L
                if (!hasActiveVisuals()) {
                    onVisualEffectsIdle()
                }
            }
        }
    }

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        refreshThemePalette()
    }

    fun hasActiveVisuals(): Boolean {
        val nowMs = SystemClock.uptimeMillis()
        val flashActive = quickFlipFlashStartMs > 0L && (nowMs - quickFlipFlashStartMs) < QUICK_FLIP_FLASH_DURATION_MS
        val toastActive = closeUnsupportedStartMs > 0L && (nowMs - closeUnsupportedStartMs) < CLOSE_UNSUPPORTED_DURATION_MS
        return renderState.mode != SwitcherMode.HIDDEN ||
            delegatedBackState.isActive ||
            delegatedBackState.progress > 0.005f ||
            flashActive ||
            toastActive
    }

    fun setOverlayTouchListener(listener: OverlayTouchListener?) {
        overlayTouchListener = listener
    }

    fun applyVisualConfig(config: SwitcherConfig) {
        val prev = visualConfig
        if (prev != config) {
            visualConfig = config
            val scalesChanged = prev.slideCardScale != config.slideCardScale ||
                prev.slideTextScale != config.slideTextScale ||
                prev.slidebarWidthScale != config.slidebarWidthScale ||
                prev.slidebarMaxHeightFraction != config.slidebarMaxHeightFraction ||
                prev.slidebarItemScale != config.slidebarItemScale ||
                prev.slidebarTextScale != config.slidebarTextScale
            if (prev.dynamicAppAccentEnabled != config.dynamicAppAccentEnabled && renderState.items.isNotEmpty()) {
                refreshMemoryIcons(renderState.items, minOf(renderState.items.size, MAX_RENDER_ITEMS))
            }
            if (scalesChanged && renderState.items.isNotEmpty()) {
                recomputeAllEllipsizedLabels(renderState.items, minOf(renderState.items.size, MAX_RENDER_ITEMS))
            }
            if (prev.slidebarHomeButtonEnabled != config.slidebarHomeButtonEnabled ||
                prev.thumbAnchorEnabled != config.thumbAnchorEnabled ||
                prev.slidebarWidthScale != config.slidebarWidthScale ||
                prev.slidebarMaxHeightFraction != config.slidebarMaxHeightFraction ||
                prev.slidebarItemScale != config.slidebarItemScale
            ) {
                recomputeCachedSlidebarMetricsIfNeeded(renderState)
            }
            if (!config.slidebarTransitionAnimationEnabled && renderState.mode == SwitcherMode.SLIDEBAR) {
                slidebarEntranceSpring.snapTo(1f)
                slidebarExpandSpring.snapTo(if (viewportState.isLatchedInteractive) 1f else 0f)
            }
            syncFrostedHaloNodeIfNeeded()
            syncGlassSpecularShaderIfNeeded()
            invalidate()
        }
    }

    fun refreshThemePalette() {
        val nightMask = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val sysNight = runCatching {
            Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }.getOrDefault(Configuration.UI_MODE_NIGHT_NO)
        isDarkMode = nightMask == Configuration.UI_MODE_NIGHT_YES ||
            (nightMask == Configuration.UI_MODE_NIGHT_UNDEFINED && sysNight == Configuration.UI_MODE_NIGHT_YES)

        if (isDarkMode) {
            sysSurfaceColor = resolveSysColor(android.R.color.system_neutral1_900, 0xFF1A1C1E.toInt())
            sysSurfaceContainerHigh = resolveSysColor(android.R.color.system_neutral1_800, 0xFF282A2F.toInt())
            sysOnSurface = resolveSysColor(android.R.color.system_neutral1_100, 0xFFE2E2E6.toInt())
            sysOnSurfaceVariant = resolveSysColor(android.R.color.system_neutral2_200, 0xFFC4C6D0.toInt())
            sysPrimary = resolveSysColor(android.R.color.system_accent1_200, 0xFF9ECAFF.toInt())
            sysPrimaryContainer = resolveSysColor(android.R.color.system_accent1_700, 0xFF00497D.toInt())
            sysOnPrimaryContainer = resolveSysColor(android.R.color.system_accent1_100, 0xFFD1E4FF.toInt())
            sysErrorContainer = 0xFF93000A.toInt()
            sysOnErrorContainer = 0xFFFFDAD6.toInt()
            sysOutlineVariant = resolveSysColor(android.R.color.system_neutral2_700, 0xFF44474E.toInt())
        } else {
            sysSurfaceColor = resolveSysColor(android.R.color.system_neutral1_50, 0xFFF8F9FF.toInt())
            sysSurfaceContainerHigh = resolveSysColor(android.R.color.system_neutral1_100, 0xFFE9EEF6.toInt())
            sysOnSurface = resolveSysColor(android.R.color.system_neutral1_900, 0xFF1A1C1E.toInt())
            sysOnSurfaceVariant = resolveSysColor(android.R.color.system_neutral2_700, 0xFF44474E.toInt())
            sysPrimary = resolveSysColor(android.R.color.system_accent1_600, 0xFF0061A4.toInt())
            sysPrimaryContainer = resolveSysColor(android.R.color.system_accent1_100, 0xFFD1E4FF.toInt())
            sysOnPrimaryContainer = resolveSysColor(android.R.color.system_accent1_900, 0xFF001D36.toInt())
            sysErrorContainer = 0xFFFFDAD6.toInt()
            sysOnErrorContainer = 0xFF410002.toInt()
            sysOutlineVariant = resolveSysColor(android.R.color.system_neutral2_200, 0xFFC4C6D0.toInt())
        }
        syncFrostedHaloNodeIfNeeded()
        syncGlassSpecularShaderIfNeeded()
        invalidate()
    }

    fun render(state: SwitcherRenderState) {
        applyRenderState(state)
        applyViewportEffects(viewportState)
        invalidate()
    }

    fun renderFrame(
        state: SwitcherRenderState,
        viewport: SlidebarViewportSnapshot,
    ) {
        viewportState = viewport
        applyRenderState(state)
        applyViewportEffects(viewport)
        invalidate()
    }

    fun setSlidebarViewportState(viewport: SlidebarViewportSnapshot) {
        viewportState = viewport
        recomputeCachedSlidebarMetricsIfNeeded(renderState)
        applyViewportEffects(viewport)
        invalidate()
    }

    private fun applyRenderState(state: SwitcherRenderState) {
        val prevItems = renderState.items
        val prevMode = renderState.mode
        renderState = state

        val count = minOf(state.items.size, MAX_RENDER_ITEMS)
        val itemsChanged = prevItems !== state.items && prevItems != state.items
        if (itemsChanged || (prevMode == SwitcherMode.HIDDEN && state.mode != SwitcherMode.HIDDEN)) {
            syncEllipsizedLabelsAndBitmaps(state.items, count)
        } else {
            refreshMemoryIcons(state.items, count)
        }

        if (state.mode == SwitcherMode.SLIDEBAR || state.mode == SwitcherMode.MORPHING_TO_SLIDEBAR) {
            recomputeCachedSlidebarMetricsIfNeeded(state)
            var zoomAnimStarted = false
            val homeSel = viewportState.isHomeAnchorSelected
            for (i in 0 until count) {
                val targetZoom = if (!homeSel && i == state.selectedIndex) {
                    SlidebarGeometryMath.ACTIVE_ICON_ZOOM
                } else {
                    1f
                }
                if (prevMode == SwitcherMode.HIDDEN) {
                    itemZoomSprings[i].snapTo(targetZoom)
                } else {
                    itemZoomSprings[i].animateTo(targetZoom)
                    if (itemZoomSprings[i].isActive) {
                        zoomAnimStarted = true
                    }
                }
            }
            if (zoomAnimStarted) {
                startLocalAnimations()
            }
        }

        if (prevMode != SwitcherMode.SLIDEBAR && state.mode == SwitcherMode.SLIDEBAR) {
            if (visualConfig.slidebarTransitionAnimationEnabled) {
                slidebarEntranceSpring.snapTo(0f)
                slidebarEntranceSpring.animateTo(1f)
                startLocalAnimations()
            } else {
                slidebarEntranceSpring.snapTo(1f)
            }
        } else if (state.mode == SwitcherMode.HIDDEN) {
            slidebarEntranceSpring.snapTo(0f)
            slidebarExpandSpring.snapTo(0f)
        }

        syncFrostedHaloNodeIfNeeded()
        syncGlassSpecularShaderIfNeeded()
    }

    private fun applyViewportEffects(viewport: SlidebarViewportSnapshot) {
        val d = density
        val fadeRampPx = (SlidebarGeometryMath.FADE_RAMP_DP * d).coerceAtLeast(1f)
        val m = cachedSlidebarMetrics
        val rawCapW = if (viewport.capsuleRightPx > viewport.capsuleLeftPx) {
            viewport.capsuleRightPx - viewport.capsuleLeftPx
        } else {
            m.capsuleRightPx - m.capsuleLeftPx
        }
        val capW = rawCapW.roundToInt().coerceAtLeast(1)
        val vpTop: Float
        val vpBottom: Float
        if (m.capsuleRightPx > m.capsuleLeftPx && m.mruViewportBottomPx >= m.mruViewportTopPx) {
            vpTop = m.mruViewportTopPx
            vpBottom = m.mruViewportBottomPx
        } else {
            val footerH = if (visualConfig.slidebarHomeButtonEnabled) {
                SlidebarGeometryMath.HOME_FOOTER_HEIGHT_DP * d
            } else {
                0f
            }
            vpTop = viewport.capsuleTopPx + SlidebarGeometryMath.CAPSULE_PADDING_VERTICAL_DP * d
            vpBottom = (viewport.capsuleBottomPx - footerH -
                SlidebarGeometryMath.CAPSULE_PADDING_VERTICAL_DP * d).coerceAtLeast(vpTop)
        }
        val vpH = (vpBottom - vpTop).roundToInt().coerceAtLeast(1)

        val fadeBoundsChanged = abs(vpTop - lastFadeViewportTop) > 0.5f ||
            abs(vpBottom - lastFadeViewportBottom) > 0.5f ||
            abs(fadeRampPx - lastFadeRampPx) > 0.5f
        if (fadeBoundsChanged) {
            lastFadeViewportTop = vpTop
            lastFadeViewportBottom = vpBottom
            lastFadeRampPx = fadeRampPx
            cachedTopFadeShader = LinearGradient(
                0f,
                vpTop,
                0f,
                vpTop + fadeRampPx,
                0x00000000,
                0xFF000000.toInt(),
                Shader.TileMode.CLAMP,
            )
            cachedBottomFadeShader = LinearGradient(
                0f,
                (vpBottom - fadeRampPx).coerceAtLeast(vpTop),
                0f,
                vpBottom,
                0xFF000000.toInt(),
                0x00000000,
                Shader.TileMode.CLAMP,
            )
        }
        if (fadeBoundsChanged || capW != lastEdgeEffectWidth) {
            lastEdgeEffectWidth = capW
            topEdgeEffect.setSize(capW, vpH)
            bottomEdgeEffect.setSize(capW, vpH)
        }

        if (viewport.topOverscrollPull > 0f) {
            val delta = (viewport.topOverscrollPull - lastTopOverscrollPull).coerceAtLeast(0.01f)
            topEdgeEffect.onPullDistance(delta * 0.35f, 0.5f)
        } else if (lastTopOverscrollPull > 0f && !topEdgeEffect.isFinished) {
            topEdgeEffect.onRelease()
        }
        lastTopOverscrollPull = viewport.topOverscrollPull

        if (viewport.bottomOverscrollPull > 0f) {
            val delta = (viewport.bottomOverscrollPull - lastBottomOverscrollPull).coerceAtLeast(0.01f)
            bottomEdgeEffect.onPullDistance(delta * 0.35f, 0.5f)
        } else if (lastBottomOverscrollPull > 0f && !bottomEdgeEffect.isFinished) {
            bottomEdgeEffect.onRelease()
        }
        lastBottomOverscrollPull = viewport.bottomOverscrollPull

        if (renderState.mode == SwitcherMode.SLIDEBAR) {
            val targetExpand = if (viewport.isLatchedInteractive) 1f else 0f
            if (visualConfig.slidebarTransitionAnimationEnabled) {
                slidebarExpandSpring.animateTo(targetExpand)
                if (slidebarExpandSpring.isActive) {
                    startLocalAnimations()
                }
            } else {
                slidebarExpandSpring.snapTo(targetExpand)
            }
        } else if (renderState.mode == SwitcherMode.HIDDEN) {
            slidebarExpandSpring.snapTo(0f)
        }

        if (viewport.isHomeAnchorSelected) {
            val count = minOf(renderState.items.size, MAX_RENDER_ITEMS)
            for (i in 0 until count) {
                itemZoomSprings[i].animateTo(1f)
            }
            startLocalAnimations()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            if ((w != oldw || h != oldh) && renderState.items.isNotEmpty()) {
                recomputeAllEllipsizedLabels(renderState.items, minOf(renderState.items.size, MAX_RENDER_ITEMS))
            }
            if (renderState.mode != SwitcherMode.HIDDEN && renderState.mode != SwitcherMode.SLIDE) {
                recomputeCachedSlidebarMetricsIfNeeded(renderState)
            }
            syncFrostedHaloNodeIfNeeded()
        }
    }

    private fun recomputeCachedSlidebarMetricsIfNeeded(state: SwitcherRenderState) {
        if (state.mode == SwitcherMode.SLIDE || state.mode == SwitcherMode.HIDDEN) return
        val w = if (width > 0) width else resources.displayMetrics.widthPixels.coerceAtLeast(2)
        val h = if (height > 0) height else resources.displayMetrics.heightPixels.coerceAtLeast(2)
        val d = density
        val mruAnchor = viewportState.mruAnchorItemIndex
        val isLatched = viewportState.isLatchedInteractive
        val showHomeFooter = visualConfig.slidebarHomeButtonEnabled
        val thumbAnchorEnabled = visualConfig.thumbAnchorEnabled
        val widthScale = visualConfig.slidebarWidthScale
        val maxHeightFraction = visualConfig.slidebarMaxHeightFraction
        val itemScale = visualConfig.slidebarItemScale
        val sameInputs = lastMetricsEdge == state.activeEdge &&
            lastMetricsItems === state.items &&
            lastMetricsAnchorY == state.anchorY &&
            lastMetricsBottomUp == state.bottomUpOrder &&
            lastMetricsWidth == w &&
            lastMetricsHeight == h &&
            lastMetricsDensity == d &&
            lastMetricsMruAnchorItemIndex == mruAnchor &&
            lastMetricsLatched == isLatched &&
            lastMetricsShowHomeFooter == showHomeFooter &&
            lastMetricsThumbAnchorEnabled == thumbAnchorEnabled &&
            lastMetricsWidthScale == widthScale &&
            lastMetricsMaxHeightFraction == maxHeightFraction &&
            lastMetricsItemScale == itemScale
        if (sameInputs) return

        lastMetricsEdge = state.activeEdge
        lastMetricsItems = state.items
        lastMetricsAnchorY = state.anchorY
        lastMetricsBottomUp = state.bottomUpOrder
        lastMetricsWidth = w
        lastMetricsHeight = h
        lastMetricsDensity = d
        lastMetricsMruAnchorItemIndex = mruAnchor
        lastMetricsLatched = isLatched
        lastMetricsShowHomeFooter = showHomeFooter
        lastMetricsThumbAnchorEnabled = thumbAnchorEnabled
        lastMetricsWidthScale = widthScale
        lastMetricsMaxHeightFraction = maxHeightFraction
        lastMetricsItemScale = itemScale

        cachedSlidebarMetrics = SlidebarGeometryMath.computeMetrics(
            edge = state.activeEdge,
            items = state.items,
            anchorY = state.anchorY,
            bottomUpOrder = state.bottomUpOrder,
            screenBounds = com.switchr.app.trigger.ScreenRect(0, 0, w, h),
            density = d,
            mruAnchorItemIndex = mruAnchor,
            isLatched = isLatched,
            showHomeFooter = showHomeFooter,
            thumbAnchorEnabled = thumbAnchorEnabled,
            widthScale = widthScale,
            maxHeightFraction = maxHeightFraction,
            itemScale = itemScale,
        )
    }

    fun renderDelegatedBack(state: DelegatedBackVisualState) {
        delegatedBackState = state
        invalidate()
    }

    fun triggerQuickFlipFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) {
        quickFlipFlashStartMs = SystemClock.uptimeMillis()
        quickFlipFlashEdge = edge
        quickFlipFlashAnchorY = if (height > 0) height * 0.45f else 900f
        quickFlipFlashAccent = if (visualConfig.dynamicAppAccentEnabled) {
            val cachedAccent = iconPackRepoProvider()
                ?.peekMemoryIcon(targetItem.packageName, targetItem.activityName, targetItem.userId)
                ?.accentColorArgb
            targetItem.accentColorArgb ?: cachedAccent ?: sysPrimary
        } else {
            sysPrimary
        }
        startLocalAnimations()
        invalidate()
    }

    fun triggerCloseUnsupportedFeedback(targetItem: SwitcherItemModel) {
        closeUnsupportedStartMs = SystemClock.uptimeMillis()
        closeUnsupportedLabel = "${targetItem.label}: Force-close requires Shizuku (TKT-007)"
        startLocalAnimations()
        invalidate()
    }

    fun onIconPackGenerationChanged(generation: Long) {
        if (generation == lastIconPackGeneration) return
        lastIconPackGeneration = generation
        requestedPrewarmKeys.clear()
        val items = renderState.items
        if (items.isNotEmpty()) {
            refreshMemoryIcons(items, minOf(items.size, MAX_RENDER_ITEMS))
            syncFrostedHaloNodeIfNeeded()
            syncGlassSpecularShaderIfNeeded()
            invalidate()
        }
    }

    fun clearTransientState() {
        renderState = SwitcherRenderState()
        viewportState = SlidebarViewportSnapshot()
        delegatedBackState = DelegatedBackVisualState()
        quickFlipFlashStartMs = 0L
        closeUnsupportedStartMs = 0L
        slidebarEntranceSpring.snapTo(1f)
        slidebarExpandSpring.snapTo(0f)
        localAnimRunning = false
        localFrameScheduled = false
        lastLocalFrameNanos = 0L
        choreographer.removeFrameCallback(localFrameCallback)
        for (i in 0 until MAX_RENDER_ITEMS) {
            primaryBitmaps[i] = null
            secondaryBitmaps[i] = null
            ellipsizedLabels[i] = ""
            pillEllipsizedLabels[i] = ""
            latchedEllipsizedLabels[i] = ""
            monogramChars[i] = ' '
            secondaryMonogramChars[i] = ' '
            itemZoomSprings[i].snapTo(1f)
        }
        latchedHomeLabel = LABEL_HOME
        requestedPrewarmKeys.clear()
        frostedHaloRecordedBitmap = null
        frostedHaloRecordedPkg = null
        frostedHaloRecordedUserId = AppProfileKey.PERSONAL_USER_ID
        frostedHaloIconScale = -1f
        lastMetricsEdge = null
        lastMetricsItems = null
        lastMetricsAnchorY = Float.NaN
        lastMetricsBottomUp = false
        lastMetricsWidth = -1
        lastMetricsHeight = -1
        lastMetricsDensity = -1f
        lastMetricsMruAnchorItemIndex = -1
        lastMetricsLatched = false
        lastMetricsShowHomeFooter = true
        lastMetricsThumbAnchorEnabled = true
        lastMetricsWidthScale = SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE
        lastMetricsMaxHeightFraction = SwitcherConfig.DEFAULT_SLIDEBAR_MAX_HEIGHT_FRACTION
        lastMetricsItemScale = SwitcherConfig.DEFAULT_SLIDEBAR_ITEM_SCALE
        lastEdgeEffectWidth = -1
        topEdgeEffect.finish()
        bottomEdgeEffect.finish()
        lastTopOverscrollPull = 0f
        lastBottomOverscrollPull = 0f
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val listener = overlayTouchListener ?: return false
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> OverlayTouchListener.ACTION_DOWN
            MotionEvent.ACTION_MOVE -> OverlayTouchListener.ACTION_MOVE
            MotionEvent.ACTION_UP -> {
                performClick()
                OverlayTouchListener.ACTION_UP
            }
            MotionEvent.ACTION_CANCEL -> OverlayTouchListener.ACTION_CANCEL
            else -> return false
        }
        return listener.onOverlayTouch(action, event.rawX, event.rawY, event.eventTime)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val d = density

        // 1. Delegated Back Elastic Wave + Chevron
        val back = delegatedBackState
        if (back.isActive || back.progress > 0.005f) {
            drawDelegatedBackArrow(canvas, w, h, d, back)
        }

        // 2. 1A Quick Flip edge flash
        if (quickFlipFlashStartMs > 0L) {
            val elapsed = (SystemClock.uptimeMillis() - quickFlipFlashStartMs).coerceAtLeast(0L)
            if (elapsed < QUICK_FLIP_FLASH_DURATION_MS) {
                val frac = 1f - (elapsed.toFloat() / QUICK_FLIP_FLASH_DURATION_MS.toFloat())
                drawQuickFlipFlash(canvas, w, d, frac)
            }
        }

        // 3. Slide / Morphing / Slidebar
        val state = renderState
        val configOpacity = visualConfig.overlayOpacity.coerceIn(
            SwitcherConfig.MIN_OVERLAY_OPACITY,
            SwitcherConfig.MAX_OVERLAY_OPACITY,
        )
        when (state.mode) {
            SwitcherMode.HIDDEN -> Unit
            SwitcherMode.SLIDE -> drawSlideCard(canvas, w, h, d, state, morph = 0f)
            SwitcherMode.MORPHING_TO_SLIDEBAR -> drawMorphingTransition(canvas, w, h, d, state)
            SwitcherMode.SLIDEBAR -> {
                val entrance = if (visualConfig.slidebarTransitionAnimationEnabled) {
                    slidebarEntranceSpring.value.coerceIn(0f, 1f)
                } else {
                    1f
                }
                val slideOffsetPx = (1f - entrance) * 20f * d *
                    (if (state.activeEdge == EdgeSide.LEFT) -1f else 1f)
                val slideSave = canvas.save()
                canvas.translate(slideOffsetPx, 0f)
                drawSlidebarCapsule(canvas, w, h, d, state, alphaFraction = entrance * configOpacity)
                canvas.restoreToCount(slideSave)
            }
        }

        // 4. 2C Unsupported force-close pill (non-blocking)
        if (closeUnsupportedStartMs > 0L) {
            val elapsed = (SystemClock.uptimeMillis() - closeUnsupportedStartMs).coerceAtLeast(0L)
            if (elapsed < CLOSE_UNSUPPORTED_DURATION_MS) {
                val fadeOut = if (elapsed > CLOSE_UNSUPPORTED_DURATION_MS - 300L) {
                    ((CLOSE_UNSUPPORTED_DURATION_MS - elapsed).toFloat() / 300f).coerceIn(0f, 1f)
                } else {
                    1f
                }
                drawCloseUnsupportedBanner(canvas, w, h, d, fadeOut)
            }
        }
    }

    private fun drawDelegatedBackArrow(
        canvas: Canvas,
        screenW: Float,
        screenH: Float,
        d: Float,
        back: DelegatedBackVisualState,
    ) {
        val p = back.progress.coerceIn(0f, 1f)
        val cy = back.anchorY.coerceIn(72f * d, (screenH - 72f * d).coerceAtLeast(72f * d))
        val maxPull = 38f * d * p
        val halfHeight = (56f + 16f * p) * d
        val isLeft = back.edge == EdgeSide.LEFT
        val baseX = if (isLeft) 0f else screenW
        val dir = if (isLeft) 1f else -1f

        backWavePath.rewind()
        backWavePath.moveTo(baseX, cy - halfHeight)
        backWavePath.cubicTo(
            baseX,
            cy - halfHeight * 0.45f,
            baseX + dir * maxPull,
            cy - halfHeight * 0.30f,
            baseX + dir * maxPull,
            cy,
        )
        backWavePath.cubicTo(
            baseX + dir * maxPull,
            cy + halfHeight * 0.30f,
            baseX,
            cy + halfHeight * 0.45f,
            baseX,
            cy + halfHeight,
        )
        backWavePath.close()

        fillPaint.color = if (back.isArmed) sysPrimaryContainer else sysSurfaceContainerHigh
        fillPaint.alpha = (160 + (75 * p)).roundToInt().coerceIn(0, 240)
        canvas.drawPath(backWavePath, fillPaint)
        fillPaint.alpha = 255

        if (p > 0.12f) {
            val chevronSize = (6f + 4f * p) * d
            val centerX = baseX + dir * (maxPull * 0.48f)
            chevronPath.rewind()
            chevronPath.moveTo(centerX + dir * chevronSize * 0.55f, cy - chevronSize)
            chevronPath.lineTo(centerX - dir * chevronSize * 0.55f, cy)
            chevronPath.lineTo(centerX + dir * chevronSize * 0.55f, cy + chevronSize)

            glyphPaint.color = if (back.isArmed) sysOnPrimaryContainer else sysOnSurface
            glyphPaint.strokeWidth = 2.4f * d
            glyphPaint.alpha = (p * 255f).roundToInt().coerceIn(0, 255)
            canvas.drawPath(chevronPath, glyphPaint)
            glyphPaint.alpha = 255
        }
    }

    private fun drawQuickFlipFlash(
        canvas: Canvas,
        screenW: Float,
        d: Float,
        frac: Float,
    ) {
        val radius = 54f * d * (1.25f - 0.25f * frac)
        val cx = if (quickFlipFlashEdge == EdgeSide.LEFT) 0f else screenW
        val cy = quickFlipFlashAnchorY
        fillPaint.color = quickFlipFlashAccent
        fillPaint.alpha = (frac * frac * 170f).roundToInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, radius, fillPaint)
        fillPaint.alpha = 255
    }

    private fun computeSlideCardBounds(
        screenW: Float,
        screenH: Float,
        d: Float,
        state: SwitcherRenderState,
        outRect: RectF,
    ) {
        val vp = viewportState
        if (vp.slideCardRightPx > vp.slideCardLeftPx && vp.slideCardBottomPx > vp.slideCardTopPx) {
            outRect.set(vp.slideCardLeftPx, vp.slideCardTopPx, vp.slideCardRightPx, vp.slideCardBottomPx)
            return
        }
        val horizMargin = SlideCardGeometryMath.CARD_HORIZONTAL_MARGIN_DP * d
        val vertMargin = SlideCardGeometryMath.CARD_VERTICAL_SAFE_MARGIN_DP * d
        val maxCardW = (screenW - 2f * horizMargin).coerceAtLeast(1f)
        val maxCardH = (screenH - 2f * vertMargin).coerceAtLeast(1f)
        val rawCardW = SlideCardGeometryMath.CARD_WIDTH_DP * visualConfig.slideCardScale * d
        val rawCardH = SlideCardGeometryMath.CARD_HEIGHT_DP * visualConfig.slideCardScale * d
        val fitRatio = minOf(1f, maxCardW / rawCardW, maxCardH / rawCardH)
        val cardW = rawCardW * fitRatio
        val cardH = rawCardH * fitRatio
        val edgeOffset = 68f * d
        val left = if (state.activeEdge == EdgeSide.LEFT) {
            edgeOffset.coerceAtMost(((screenW - cardW) * 0.5f).coerceAtLeast(horizMargin))
        } else {
            (screenW - edgeOffset - cardW).coerceAtLeast(((screenW - cardW) * 0.5f).coerceAtMost(screenW - horizMargin - cardW))
        }
        val safeTop = vertMargin.coerceAtMost(screenH)
        val safeBottom = (screenH - cardH - vertMargin).coerceAtLeast(safeTop)
        val top = (screenH * 0.5f - cardH * 0.5f).coerceIn(safeTop, safeBottom)
        outRect.set(left, top, left + cardW, top + cardH)
    }

    private fun drawMorphingTransition(
        canvas: Canvas,
        screenW: Float,
        screenH: Float,
        d: Float,
        state: SwitcherRenderState,
    ) {
        val m = state.morphProgress.coerceIn(0f, 1f)
        val op = visualConfig.overlayOpacity.coerceIn(
            SwitcherConfig.MIN_OVERLAY_OPACITY,
            SwitcherConfig.MAX_OVERLAY_OPACITY,
        )
        if (m < 0.5f) {
            drawSlideCard(canvas, screenW, screenH, d, state, morph = m)
        } else {
            drawSlidebarCapsule(
                canvas,
                screenW,
                screenH,
                d,
                state,
                alphaFraction = ((m - 0.35f) / 0.65f).coerceIn(0f, 1f) * op,
            )
        }
    }

    private fun drawSlideCard(
        canvas: Canvas,
        screenW: Float,
        screenH: Float,
        d: Float,
        state: SwitcherRenderState,
        morph: Float,
    ) {
        computeSlideCardBounds(screenW, screenH, d, state, slideRectF)
        val vp = viewportState
        if (morph > 0.001f && vp.capsuleRightPx > vp.capsuleLeftPx) {
            slidebarRectF.set(vp.capsuleLeftPx, vp.capsuleTopPx, vp.capsuleRightPx, vp.capsuleBottomPx)
            cardRectF.set(
                lerp(slideRectF.left, slidebarRectF.left, morph),
                lerp(slideRectF.top, slidebarRectF.top, morph),
                lerp(slideRectF.right, slidebarRectF.right, morph),
                lerp(slideRectF.bottom, slidebarRectF.bottom, morph),
            )
        } else {
            cardRectF.set(slideRectF)
        }

        val op = visualConfig.overlayOpacity.coerceIn(
            SwitcherConfig.MIN_OVERLAY_OPACITY,
            SwitcherConfig.MAX_OVERLAY_OPACITY,
        )
        val effCardScale = (cardRectF.height() / (SlideCardGeometryMath.CARD_HEIGHT_DP * d)).coerceIn(0.4f, 1.5f)
        val closeP = state.closeGestureProgress.coerceIn(0f, 1f)
        val idx = state.selectedIndex
        val item = state.items.getOrNull(idx)
        val accent = if (idx in 0 until MAX_RENDER_ITEMS && item != null) itemAccentColors[idx] else sysPrimary
        val cardRadius = (28f * effCardScale * d).coerceIn(14f * d, 36f * d)
        val preset = visualConfig.slidePreset

        // Card background & border by preset (Pure Icon uses box only during close or morph)
        if (preset != SlideVisualPreset.PURE_ICON || closeP > 0.05f || morph > 0.05f) {
            val baseBg = when (preset) {
                SlideVisualPreset.MATERIAL_YOU_TONAL -> sysSurfaceContainerHigh
                SlideVisualPreset.FROSTED_GLASS -> {
                    val alpha = if (isDarkMode) 0xB8 else 0xC4
                    (sysSurfaceColor and 0x00FFFFFF) or (alpha shl 24)
                }
                SlideVisualPreset.PURE_ICON -> sysSurfaceContainerHigh
            }
            val blendedBg = blendArgb(baseBg, sysErrorContainer, closeP)
            fillPaint.color = blendedBg
            if (preset == SlideVisualPreset.PURE_ICON) {
                fillPaint.alpha = (maxOf(closeP, morph) * 235f * op).roundToInt().coerceIn(0, 255)
            } else {
                val baseAlpha = (blendedBg ushr 24) and 0xFF
                fillPaint.alpha = (baseAlpha * op).roundToInt().coerceIn(0, 255)
            }
            canvas.drawRoundRect(cardRectF, cardRadius, cardRadius, fillPaint)
            fillPaint.alpha = 255

            if (preset == SlideVisualPreset.FROSTED_GLASS) {
                cardClipPath.rewind()
                cardClipPath.addRoundRect(cardRectF, cardRadius, cardRadius, Path.Direction.CW)
                val clipSave = canvas.save()
                canvas.clipPath(cardClipPath)
                if (canvas.isHardwareAccelerated && frostedHaloSizePx > 0) {
                    val hx = cardRectF.centerX() - frostedHaloSizePx * 0.5f
                    val hy = cardRectF.centerY() - frostedHaloSizePx * 0.5f
                    frostedHaloNode.alpha = op
                    val haloSave = canvas.save()
                    canvas.translate(hx, hy)
                    canvas.drawRenderNode(frostedHaloNode)
                    canvas.restoreToCount(haloSave)
                } else {
                    fillPaint.color = accent
                    fillPaint.alpha = (46f * op).roundToInt().coerceIn(0, 255)
                    canvas.drawCircle(
                        cardRectF.centerX(),
                        cardRectF.centerY() - 10f * effCardScale * d,
                        52f * effCardScale * d,
                        fillPaint,
                    )
                    fillPaint.alpha = 255
                }
                canvas.restoreToCount(clipSave)

                val specShader = cachedGlassSpecularShader
                if (specShader != null) {
                    glassSpecularMatrix.reset()
                    glassSpecularMatrix.setScale(
                        cardRectF.width().coerceAtLeast(1f),
                        cardRectF.height().coerceAtLeast(1f),
                    )
                    glassSpecularMatrix.postTranslate(cardRectF.left, cardRectF.top)
                    specShader.setLocalMatrix(glassSpecularMatrix)
                    strokePaint.shader = specShader
                    strokePaint.alpha = (255f * op).roundToInt().coerceIn(0, 255)
                    strokePaint.strokeWidth = 1.5f * d
                    canvas.drawRoundRect(cardRectF, cardRadius, cardRadius, strokePaint)
                    strokePaint.shader = null
                    strokePaint.alpha = 255
                }
            } else if (preset == SlideVisualPreset.MATERIAL_YOU_TONAL) {
                strokePaint.color = blendArgb(accent, sysOnErrorContainer, closeP)
                strokePaint.alpha = (110f * op).roundToInt().coerceIn(0, 255)
                strokePaint.strokeWidth = 1.25f * d
                canvas.drawRoundRect(cardRectF, cardRadius, cardRadius, strokePaint)
                strokePaint.alpha = 255
            }
        } else {
            // Pure Icon soft radial glow behind floating icon
            fillPaint.color = accent
            fillPaint.alpha = (48f * op).roundToInt().coerceIn(0, 255)
            canvas.drawCircle(
                cardRectF.centerX(),
                cardRectF.centerY() - 10f * effCardScale * d,
                52f * effCardScale * d,
                fillPaint,
            )
            fillPaint.alpha = 255
        }

        val contentAlpha = ((1f - morph * 0.85f) * op).coerceIn(0f, 1f)
        if (contentAlpha <= 0.02f) return

        // 4-dot MRU position indicator at top of Slide
        val dotCount = minOf(4, state.items.size.coerceAtLeast(1))
        val activeDot = if (idx >= 0) idx % dotCount else 0
        val dotSpacing = 12f * effCardScale * d
        val dotsStartX = cardRectF.centerX() - (dotCount - 1) * dotSpacing * 0.5f
        val dotsY = cardRectF.top + 18f * effCardScale * d
        for (dotIdx in 0 until dotCount) {
            val isActiveDot = dotIdx == activeDot && idx >= 0
            dotPaint.color = if (isActiveDot) blendArgb(accent, sysOnErrorContainer, closeP) else sysOutlineVariant
            dotPaint.alpha = ((if (isActiveDot) 240 else 140) * contentAlpha).roundToInt()
            canvas.drawCircle(
                dotsStartX + dotIdx * dotSpacing,
                dotsY,
                (if (isActiveDot) 3.8f else 2.6f) * effCardScale * d,
                dotPaint,
            )
        }
        dotPaint.alpha = 255

        // Title dimensions computed before icon placement so icon/text never overlap on small cards
        val previewAction = vp.activeVerticalActionPreview
        titlePaint.textSize = 15f * effCardScale * visualConfig.slideTextScale * d
        val labelY = cardRectF.bottom - (20f * effCardScale + 4f * visualConfig.slideTextScale * effCardScale) * d
        val dotsClearBottom = dotsY + 8f * effCardScale * d
        val labelClearTop = labelY + titlePaint.ascent() - 6f * d
        val maxNonOverlapIconSize = (labelClearTop - dotsClearBottom).coerceAtLeast(20f * d)

        // Icon or Close X glyph clamped inside [dotsClearBottom .. labelClearTop]
        val baseIconSize = if (preset == SlideVisualPreset.PURE_ICON) 80f * d else 72f * d
        val iconSize = minOf(baseIconSize * effCardScale * visualConfig.slideIconScale, maxNonOverlapIconSize)
        val iconCx = cardRectF.centerX()
        val iconCy = (dotsClearBottom + labelClearTop) * 0.5f
        if (closeP >= 0.55f) {
            val xHalf = (iconSize * 0.25f).coerceAtLeast(10f * d)
            closeGlyphPath.rewind()
            closeGlyphPath.moveTo(iconCx - xHalf, iconCy - xHalf)
            closeGlyphPath.lineTo(iconCx + xHalf, iconCy + xHalf)
            closeGlyphPath.moveTo(iconCx + xHalf, iconCy - xHalf)
            closeGlyphPath.lineTo(iconCx - xHalf, iconCy + xHalf)
            glyphPaint.color = sysOnErrorContainer
            glyphPaint.strokeWidth = 4.5f * d
            glyphPaint.alpha = (255f * contentAlpha).roundToInt()
            canvas.drawPath(closeGlyphPath, glyphPaint)
            glyphPaint.alpha = 255
        } else if (item != null && idx in 0 until MAX_RENDER_ITEMS) {
            drawItemIcon(canvas, idx, item, iconCx, iconCy, iconSize, d, contentAlpha)
        } else {
            dotPaint.color = sysOutlineVariant
            canvas.drawCircle(iconCx, iconCy, minOf(24f * effCardScale * d, iconSize * 0.42f), dotPaint)
        }

        // App title or directional action preview
        val labelText = when {
            closeP >= 0.55f -> if (vp.isForceCloseSupported) LABEL_CLOSE_APP else LABEL_CLOSE_REQUIRES_SHIZUKU
            previewAction != SlideVerticalAction.NONE -> verticalActionLabel(previewAction)
            idx in 0 until MAX_RENDER_ITEMS && item != null -> ellipsizedLabels[idx]
            else -> LABEL_NO_RECENT_APPS
        }
        val hasVerticalPreview = previewAction != SlideVerticalAction.NONE && closeP < 0.55f
        if ((preset == SlideVisualPreset.PURE_ICON && closeP <= 0.05f) || hasVerticalPreview) {
            val textW = titlePaint.measureText(labelText)
            val pillHalfW = (textW * 0.5f + 12f * d).coerceAtMost(cardRectF.width() * 0.9f)
            val pillTop = (labelY + titlePaint.ascent() - 4f * d).coerceAtLeast(dotsClearBottom)
            val pillBottom = (labelY + titlePaint.descent() + 5f * d).coerceAtMost(cardRectF.bottom - 4f * d)
            pillRectF.set(iconCx - pillHalfW, pillTop, iconCx + pillHalfW, pillBottom)
            fillPaint.color = when {
                hasVerticalPreview && previewAction == SlideVerticalAction.CANCEL -> sysErrorContainer
                hasVerticalPreview -> sysPrimaryContainer
                else -> sysSurfaceContainerHigh
            }
            fillPaint.alpha = (225f * contentAlpha).roundToInt()
            canvas.drawRoundRect(pillRectF, 13f * d, 13f * d, fillPaint)
            fillPaint.alpha = 255
        }
        titlePaint.color = when {
            closeP >= 0.55f -> sysOnErrorContainer
            hasVerticalPreview && previewAction == SlideVerticalAction.CANCEL -> sysOnErrorContainer
            hasVerticalPreview -> sysOnPrimaryContainer
            else -> sysOnSurface
        }
        titlePaint.alpha = (255f * contentAlpha).roundToInt()
        canvas.drawText(labelText, iconCx, labelY, titlePaint)
        titlePaint.alpha = 255
    }

    private fun drawSlidebarCapsule(
        canvas: Canvas,
        screenW: Float,
        screenH: Float,
        d: Float,
        state: SwitcherRenderState,
        alphaFraction: Float,
    ) {
        val vp = viewportState
        if (vp.capsuleRightPx <= vp.capsuleLeftPx || vp.capsuleBottomPx <= vp.capsuleTopPx) return

        val items = state.items
        val metrics = cachedSlidebarMetrics

        val expand = slidebarExpandSpring.value.coerceIn(0f, 1f)
        val itemScale = visualConfig.slidebarItemScale
        val narrowW = SlidebarGeometryMath.computeNarrowCapsuleWidthPx(d, visualConfig.slidebarWidthScale)
        val expandedW = SlidebarGeometryMath.computeExpandedCapsuleWidthPx(
            screenWidthPx = screenW.roundToInt(),
            density = d,
            widthScale = visualConfig.slidebarWidthScale,
        )
        val visualW = lerp(narrowW, expandedW, expand)
        val isLeftEdge = state.activeEdge == EdgeSide.LEFT
        val visualLeft: Float
        val visualRight: Float
        val iconCx: Float
        if (isLeftEdge) {
            visualLeft = vp.capsuleLeftPx
            visualRight = visualLeft + visualW
            iconCx = visualLeft + narrowW * 0.5f
        } else {
            visualRight = vp.capsuleRightPx
            visualLeft = (visualRight - visualW).coerceAtLeast(0f)
            iconCx = visualRight - narrowW * 0.5f
        }
        val labelAlpha = ((expand - 0.25f) / 0.75f).coerceIn(0f, 1f) * alphaFraction
        val pillAlpha = (1f - expand * 2.5f).coerceIn(0f, 1f) * alphaFraction
        val showRowLabels = labelAlpha > 0.01f
        val rowTextX = if (isLeftEdge) {
            visualLeft + narrowW + 2f * d
        } else {
            visualRight - narrowW - 2f * d
        }
        latchedRowTextPaint.textSize = 14f * visualConfig.slidebarTextScale * d
        latchedRowTextPaint.textAlign = if (isLeftEdge) Paint.Align.LEFT else Paint.Align.RIGHT
        val rowTextBaselineOffset = -(latchedRowTextPaint.ascent() + latchedRowTextPaint.descent()) * 0.5f

        cardRectF.set(visualLeft, vp.capsuleTopPx, visualRight, vp.capsuleBottomPx)
        val capsuleRadius = 28f * d
        val alphaInt = (240f * alphaFraction).roundToInt().coerceIn(0, 255)

        fillPaint.color = sysSurfaceColor
        fillPaint.alpha = alphaInt
        canvas.drawRoundRect(cardRectF, capsuleRadius, capsuleRadius, fillPaint)
        fillPaint.alpha = 255

        strokePaint.color = sysOutlineVariant
        strokePaint.alpha = (160f * alphaFraction).roundToInt().coerceIn(0, 255)
        strokePaint.strokeWidth = 1f * d
        canvas.drawRoundRect(cardRectF, capsuleRadius, capsuleRadius, strokePaint)
        strokePaint.alpha = 255

        val count = minOf(items.size, MAX_RENDER_ITEMS)
        var selectedCenterY = Float.NaN

        // Section A: Fixed Top Pinned Header (never scrolls or fades)
        if (metrics.pinnedCount > 0 && metrics.pinnedHeaderHeightPx > 0f) {
            val pinnedSlotH = metrics.pinnedSlotHeightPx
            val pinnedIconSize = minOf(44f * itemScale * d, pinnedSlotH * 0.70f, narrowW * 0.68f)
            val pinnedHighlightR = minOf(25f * itemScale * d, pinnedSlotH * 0.45f, narrowW * 0.42f)
            val pinnedSave = canvas.save()
            clipRectF.set(
                visualLeft,
                metrics.pinnedHeaderTopPx,
                visualRight,
                metrics.pinnedHeaderBottomPx,
            )
            canvas.clipRect(clipRectF)
            val pinnedArr = metrics.pinnedItemIndices
            for (p in 0 until minOf(metrics.pinnedCount, pinnedArr.size)) {
                val itemIdx = pinnedArr[p]
                if (itemIdx !in 0 until count) continue
                val cy = metrics.pinnedHeaderTopPx + (p + 0.5f) * pinnedSlotH
                val isSel = !vp.isHomeAnchorSelected && itemIdx == state.selectedIndex
                if (showRowLabels && isSel) {
                    val rowHalfH = minOf(24f * itemScale * d, pinnedSlotH * 0.44f)
                    pillRectF.set(visualLeft + 8f * d, cy - rowHalfH, visualRight - 8f * d, cy + rowHalfH)
                    fillPaint.color = itemAccentColors[itemIdx]
                    fillPaint.alpha = (34f * labelAlpha).roundToInt().coerceIn(0, 255)
                    canvas.drawRoundRect(pillRectF, 14f * d, 14f * d, fillPaint)
                    fillPaint.alpha = 255
                }
                drawSlidebarSlot(
                    canvas = canvas,
                    index = itemIdx,
                    item = items[itemIdx],
                    capsuleCx = iconCx,
                    iconCy = cy,
                    baseIconSizePx = pinnedIconSize,
                    highlightRadiusPx = pinnedHighlightR,
                    isSelected = isSel,
                    d = d,
                    alphaFraction = alphaFraction,
                )
                if (showRowLabels) {
                    drawSlidebarRowLabel(
                        canvas = canvas,
                        text = latchedEllipsizedLabels[itemIdx],
                        textX = rowTextX,
                        baselineY = cy + rowTextBaselineOffset,
                        isSelected = isSel,
                        labelAlpha = labelAlpha,
                    )
                }
                if (isSel) {
                    selectedCenterY = cy
                }
            }
            canvas.restoreToCount(pinnedSave)
        }

        // Fixed Divider between Section A and Section B
        if (metrics.hasDivider) {
            val divY = (metrics.dividerTopPx + metrics.dividerBottomPx) * 0.5f
            dividerPaint.color = sysOutlineVariant
            dividerPaint.strokeWidth = 1f * d
            dividerPaint.alpha = (180f * alphaFraction).roundToInt()
            canvas.drawLine(visualLeft + 14f * d, divY, visualRight - 14f * d, divY, dividerPaint)
            dividerPaint.alpha = 255
        }

        // Section B: Finite Rotated MRU Viewport with fading edges and stretch overscroll
        val mruVpTop = metrics.mruViewportTopPx
        val mruVpBottom = metrics.mruViewportBottomPx
        if (metrics.mruCount > 0 && mruVpBottom > mruVpTop) {
            val hasFade = vp.topFadeStrength > 0.01f || vp.bottomFadeStrength > 0.01f
            val layerSave = if (hasFade) {
                canvas.saveLayer(visualLeft, mruVpTop, visualRight, mruVpBottom, null)
            } else {
                val s = canvas.save()
                clipRectF.set(visualLeft, mruVpTop, visualRight, mruVpBottom)
                canvas.clipRect(clipRectF)
                s
            }

            val mruSlotH = metrics.itemSlotHeightPx
            val mruIconSize = minOf(44f * itemScale * d, mruSlotH * 0.70f, narrowW * 0.68f)
            val mruHighlightR = minOf(25f * itemScale * d, mruSlotH * 0.45f, narrowW * 0.42f)
            val mruArr = metrics.rotatedMruItemIndices
            for (pos in 0 until minOf(metrics.mruCount, mruArr.size)) {
                val itemIdx = mruArr[pos]
                if (itemIdx !in 0 until count) continue
                val slotTop = mruVpTop + pos * mruSlotH - vp.scrollOffsetPx
                val slotBottom = slotTop + mruSlotH
                if (slotBottom <= mruVpTop - 4f * d || slotTop >= mruVpBottom + 4f * d) {
                    continue
                }
                val cy = (slotTop + slotBottom) * 0.5f
                val isSel = !vp.isHomeAnchorSelected && itemIdx == state.selectedIndex
                if (showRowLabels && isSel) {
                    val rowHalfH = minOf(24f * itemScale * d, mruSlotH * 0.44f)
                    pillRectF.set(visualLeft + 8f * d, cy - rowHalfH, visualRight - 8f * d, cy + rowHalfH)
                    fillPaint.color = itemAccentColors[itemIdx]
                    fillPaint.alpha = (34f * labelAlpha).roundToInt().coerceIn(0, 255)
                    canvas.drawRoundRect(pillRectF, 14f * d, 14f * d, fillPaint)
                    fillPaint.alpha = 255
                }
                drawSlidebarSlot(
                    canvas = canvas,
                    index = itemIdx,
                    item = items[itemIdx],
                    capsuleCx = iconCx,
                    iconCy = cy,
                    baseIconSizePx = mruIconSize,
                    highlightRadiusPx = mruHighlightR,
                    isSelected = isSel,
                    d = d,
                    alphaFraction = alphaFraction,
                )
                if (showRowLabels) {
                    drawSlidebarRowLabel(
                        canvas = canvas,
                        text = latchedEllipsizedLabels[itemIdx],
                        textX = rowTextX,
                        baselineY = cy + rowTextBaselineOffset,
                        isSelected = isSel,
                        labelAlpha = labelAlpha,
                    )
                }
                if (isSel) {
                    selectedCenterY = cy
                }
            }

            if (hasFade) {
                val fadeRampPx = SlidebarGeometryMath.FADE_RAMP_DP * d
                fadeMaskPaint.xfermode = dstInXfermode
                if (vp.topFadeStrength > 0.01f && cachedTopFadeShader != null) {
                    fadeMaskPaint.shader = cachedTopFadeShader
                    fadeMaskPaint.alpha = (vp.topFadeStrength * 255f).roundToInt().coerceIn(0, 255)
                    canvas.drawRect(visualLeft, mruVpTop, visualRight, (mruVpTop + fadeRampPx).coerceAtMost(mruVpBottom), fadeMaskPaint)
                }
                if (vp.bottomFadeStrength > 0.01f && cachedBottomFadeShader != null) {
                    fadeMaskPaint.shader = cachedBottomFadeShader
                    fadeMaskPaint.alpha = (vp.bottomFadeStrength * 255f).roundToInt().coerceIn(0, 255)
                    canvas.drawRect(visualLeft, (mruVpBottom - fadeRampPx).coerceAtLeast(mruVpTop), visualRight, mruVpBottom, fadeMaskPaint)
                }
                fadeMaskPaint.shader = null
                fadeMaskPaint.xfermode = null
            }

            var needsEdgeAnim = false
            if (!topEdgeEffect.isFinished) {
                val s = canvas.save()
                canvas.translate(visualLeft, mruVpTop)
                if (topEdgeEffect.draw(canvas)) {
                    needsEdgeAnim = true
                }
                canvas.restoreToCount(s)
            }
            if (!bottomEdgeEffect.isFinished) {
                val s = canvas.save()
                canvas.translate(visualRight, mruVpBottom)
                canvas.rotate(180f)
                if (bottomEdgeEffect.draw(canvas)) {
                    needsEdgeAnim = true
                }
                canvas.restoreToCount(s)
            }

            canvas.restoreToCount(layerSave)
            if (needsEdgeAnim) {
                postInvalidateOnAnimation()
            }
        }

        // Lateral floating name pill for selected item (crossfades out cleanly as capsule expands)
        if (pillAlpha > 0.01f && !vp.isHomeAnchorSelected && state.selectedIndex in 0 until count && !selectedCenterY.isNaN()) {
            val pillMinY = metrics.pinnedHeaderTopPx
            val pillMaxY = maxOf(pillMinY, metrics.mruViewportBottomPx)
            drawLateralNamePill(
                canvas = canvas,
                edge = state.activeEdge,
                capsuleLeft = visualLeft,
                capsuleRight = visualRight,
                screenW = screenW,
                centerY = selectedCenterY.coerceIn(pillMinY, pillMaxY),
                text = pillEllipsizedLabels[state.selectedIndex],
                d = d,
                alphaFraction = pillAlpha,
            )
        }

        // Section C: Fixed Home anchor at bottom of Slidebar
        if (metrics.homeFooterHeightPx > 0f) {
            val homeTop = metrics.homeFooterTopPx
            dividerPaint.color = sysOutlineVariant
            dividerPaint.strokeWidth = 1f * d
            dividerPaint.alpha = (160f * alphaFraction).roundToInt()
            canvas.drawLine(visualLeft + 12f * d, homeTop, visualRight - 12f * d, homeTop, dividerPaint)
            dividerPaint.alpha = 255

            val homeCy = (homeTop + vp.capsuleBottomPx) * 0.5f
            val homeHighlightR = minOf(21f * itemScale * d, metrics.homeFooterHeightPx * 0.40f, narrowW * 0.38f)
            val homeIconR = minOf(10.5f * itemScale * d, metrics.homeFooterHeightPx * 0.22f, narrowW * 0.20f)
            val homeSave = canvas.save()
            clipRectF.set(visualLeft, homeTop, visualRight, vp.capsuleBottomPx)
            canvas.clipRect(clipRectF)
            if (vp.isHomeAnchorSelected) {
                if (showRowLabels) {
                    pillRectF.set(
                        visualLeft + 8f * d,
                        homeCy - homeHighlightR,
                        visualRight - 8f * d,
                        homeCy + homeHighlightR,
                    )
                    fillPaint.color = sysPrimaryContainer
                    fillPaint.alpha = (180f * labelAlpha).roundToInt().coerceIn(0, 255)
                    canvas.drawRoundRect(pillRectF, 14f * d, 14f * d, fillPaint)
                    fillPaint.alpha = 255
                }
                fillPaint.color = sysPrimaryContainer
                fillPaint.alpha = (220f * alphaFraction).roundToInt()
                canvas.drawCircle(iconCx, homeCy, homeHighlightR, fillPaint)
                fillPaint.alpha = 255
            }
            drawHomeIcon(
                canvas = canvas,
                cx = iconCx,
                cy = homeCy,
                radius = homeIconR,
                color = if (vp.isHomeAnchorSelected) sysOnPrimaryContainer else sysOnSurface,
                d = d,
                alphaFraction = alphaFraction,
            )
            if (showRowLabels) {
                drawSlidebarRowLabel(
                    canvas = canvas,
                    text = latchedHomeLabel,
                    textX = rowTextX,
                    baselineY = homeCy + rowTextBaselineOffset,
                    isSelected = vp.isHomeAnchorSelected,
                    labelAlpha = labelAlpha,
                )
            }
            canvas.restoreToCount(homeSave)

            if (vp.isHomeAnchorSelected && pillAlpha > 0.01f) {
                drawLateralNamePill(
                    canvas = canvas,
                    edge = state.activeEdge,
                    capsuleLeft = visualLeft,
                    capsuleRight = visualRight,
                    screenW = screenW,
                    centerY = homeCy,
                    text = LABEL_HOME,
                    d = d,
                    alphaFraction = pillAlpha,
                )
            }
        }
    }

    private fun drawSlidebarRowLabel(
        canvas: Canvas,
        text: String,
        textX: Float,
        baselineY: Float,
        isSelected: Boolean,
        labelAlpha: Float,
    ) {
        if (text.isEmpty() || labelAlpha <= 0.01f) return
        latchedRowTextPaint.isFakeBoldText = isSelected
        latchedRowTextPaint.color = if (isSelected) sysPrimary else sysOnSurface
        latchedRowTextPaint.alpha = ((if (isSelected) 255f else 220f) * labelAlpha).roundToInt().coerceIn(0, 255)
        canvas.drawText(text, textX, baselineY, latchedRowTextPaint)
        latchedRowTextPaint.alpha = 255
    }

    private fun drawSlidebarSlot(
        canvas: Canvas,
        index: Int,
        item: SwitcherItemModel,
        capsuleCx: Float,
        iconCy: Float,
        baseIconSizePx: Float,
        highlightRadiusPx: Float,
        isSelected: Boolean,
        d: Float,
        alphaFraction: Float,
    ) {
        val zoom = itemZoomSprings[index].value.coerceIn(1f, 1.3f)
        if (isSelected) {
            fillPaint.color = itemAccentColors[index]
            fillPaint.alpha = (46f * alphaFraction).roundToInt()
            canvas.drawCircle(capsuleCx, iconCy, highlightRadiusPx * zoom, fillPaint)
            fillPaint.alpha = 255
        }
        drawItemIcon(canvas, index, item, capsuleCx, iconCy, baseIconSizePx * zoom, d, alphaFraction)
    }

    private fun drawItemIcon(
        canvas: Canvas,
        index: Int,
        item: SwitcherItemModel,
        cx: Float,
        cy: Float,
        sizePx: Float,
        d: Float,
        alphaFraction: Float,
    ) {
        val half = sizePx * 0.5f
        val primaryBmp = primaryBitmaps[index]
        val secondaryBmp = secondaryBitmaps[index]

        if (item.isAppPair) {
            val miniSize = sizePx * 0.62f
            val miniHalf = miniSize * 0.5f
            val shift = sizePx * 0.22f
            drawSingleBitmapOrMonogram(
                canvas = canvas,
                bmp = primaryBmp,
                fallbackChar = monogramChars[index],
                accentColor = itemAccentColors[index],
                cx = cx - shift,
                cy = cy - shift * 0.6f,
                halfSize = miniHalf,
                d = d,
                alphaFraction = alphaFraction,
            )
            drawSingleBitmapOrMonogram(
                canvas = canvas,
                bmp = secondaryBmp,
                fallbackChar = secondaryMonogramChars[index],
                accentColor = itemAccentColors[index],
                cx = cx + shift,
                cy = cy + shift * 0.6f,
                halfSize = miniHalf,
                d = d,
                alphaFraction = alphaFraction,
            )
        } else {
            drawSingleBitmapOrMonogram(
                canvas = canvas,
                bmp = primaryBmp,
                fallbackChar = monogramChars[index],
                accentColor = itemAccentColors[index],
                cx = cx,
                cy = cy,
                halfSize = half,
                d = d,
                alphaFraction = alphaFraction,
            )
        }

        // 2E Unread badge (zero-allocation static table lookup)
        if (item.unreadBadgeCount > 0) {
            val badgeIdx = item.unreadBadgeCount.coerceAtMost(BADGE_LABELS.lastIndex)
            val badgeText = BADGE_LABELS[badgeIdx]
            val bx = cx + half * 0.72f
            val by = cy - half * 0.72f
            val badgeR = 7.5f * d
            badgeRectF.set(bx - badgeR, by - badgeR, bx + badgeR, by + badgeR)
            badgeBgPaint.color = 0xFFD93025.toInt()
            badgeBgPaint.alpha = (255f * alphaFraction).roundToInt()
            canvas.drawRoundRect(badgeRectF, badgeR, badgeR, badgeBgPaint)
            badgeTextPaint.textSize = 9f * d
            badgeTextPaint.alpha = (255f * alphaFraction).roundToInt()
            canvas.drawText(badgeText, bx, by + 3.2f * d, badgeTextPaint)
        }

        // 4B Live-in-memory indicator dot
        if (item.isRunningInMemory) {
            dotPaint.color = 0xFF34A853.toInt()
            dotPaint.alpha = (255f * alphaFraction).roundToInt()
            canvas.drawCircle(cx + half * 0.72f, cy + half * 0.72f, 3.2f * d, dotPaint)
            dotPaint.alpha = 255
        }
    }

    private fun drawSingleBitmapOrMonogram(
        canvas: Canvas,
        bmp: Bitmap?,
        fallbackChar: Char,
        accentColor: Int,
        cx: Float,
        cy: Float,
        halfSize: Float,
        d: Float,
        alphaFraction: Float,
    ) {
        if (bmp != null && !bmp.isRecycled) {
            bitmapSrcRect.set(0, 0, bmp.width, bmp.height)
            iconDstRectF.set(cx - halfSize, cy - halfSize, cx + halfSize, cy + halfSize)
            bitmapPaint.alpha = (255f * alphaFraction).roundToInt().coerceIn(0, 255)
            canvas.drawBitmap(bmp, bitmapSrcRect, iconDstRectF, bitmapPaint)
            bitmapPaint.alpha = 255
        } else {
            fillPaint.color = accentColor
            fillPaint.alpha = (210f * alphaFraction).roundToInt()
            canvas.drawCircle(cx, cy, halfSize * 0.92f, fillPaint)
            fillPaint.alpha = 255
            monogramPaint.color = Color.WHITE
            monogramPaint.textSize = halfSize * 0.95f
            monogramPaint.alpha = (255f * alphaFraction).roundToInt()
            monogramCharsBuf[0] = fallbackChar
            canvas.drawText(monogramCharsBuf, 0, 1, cx, cy + halfSize * 0.34f, monogramPaint)
        }
    }

    private fun drawLateralNamePill(
        canvas: Canvas,
        edge: EdgeSide,
        capsuleLeft: Float,
        capsuleRight: Float,
        screenW: Float,
        centerY: Float,
        text: String,
        d: Float,
        alphaFraction: Float,
    ) {
        if (text.isEmpty()) return
        pillTextPaint.textSize = 14.5f * visualConfig.slidebarTextScale * d
        val padH = 14f * d
        val gap = 12f * d
        val maxAvailTextW = if (edge == EdgeSide.LEFT) {
            (screenW - capsuleRight - gap - padH * 2f - 8f * d).coerceAtLeast(48f * d)
        } else {
            (capsuleLeft - gap - padH * 2f - 8f * d).coerceAtLeast(48f * d)
        }
        val textW = pillTextPaint.measureText(text)
            .coerceAtMost(minOf(200f * visualConfig.slidebarTextScale * d, maxAvailTextW))
        val pillW = textW + padH * 2f
        val pillH = maxOf(34f * d, (pillTextPaint.descent() - pillTextPaint.ascent()) + 14f * d)

        val left: Float
        val right: Float
        if (edge == EdgeSide.LEFT) {
            left = capsuleRight + gap
            right = left + pillW
        } else {
            right = capsuleLeft - gap
            left = right - pillW
        }
        pillRectF.set(left, centerY - pillH * 0.5f, right, centerY + pillH * 0.5f)
        fillPaint.color = sysSurfaceContainerHigh
        fillPaint.alpha = (238f * alphaFraction).roundToInt()
        canvas.drawRoundRect(pillRectF, pillH * 0.5f, pillH * 0.5f, fillPaint)
        fillPaint.alpha = 255

        strokePaint.color = sysOutlineVariant
        strokePaint.alpha = (160f * alphaFraction).roundToInt()
        strokePaint.strokeWidth = 1f * d
        canvas.drawRoundRect(pillRectF, pillH * 0.5f, pillH * 0.5f, strokePaint)
        strokePaint.alpha = 255

        pillTextPaint.color = sysOnSurface
        pillTextPaint.alpha = (255f * alphaFraction).roundToInt()
        val pillBaselineOffset = -(pillTextPaint.ascent() + pillTextPaint.descent()) * 0.5f
        canvas.drawText(text, left + padH, centerY + pillBaselineOffset, pillTextPaint)
        pillTextPaint.alpha = 255
    }

    private fun drawHomeIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        color: Int,
        d: Float,
        alphaFraction: Float,
    ) {
        homeGlyphPath.rewind()
        homeGlyphPath.moveTo(cx - radius, cy - radius * 0.1f)
        homeGlyphPath.lineTo(cx, cy - radius)
        homeGlyphPath.lineTo(cx + radius, cy - radius * 0.1f)
        homeGlyphPath.lineTo(cx + radius * 0.72f, cy - radius * 0.1f)
        homeGlyphPath.lineTo(cx + radius * 0.72f, cy + radius * 0.85f)
        homeGlyphPath.lineTo(cx - radius * 0.72f, cy + radius * 0.85f)
        homeGlyphPath.lineTo(cx - radius * 0.72f, cy - radius * 0.1f)
        homeGlyphPath.close()

        glyphPaint.color = color
        glyphPaint.strokeWidth = 1.9f * d
        glyphPaint.alpha = (255f * alphaFraction).roundToInt()
        canvas.drawPath(homeGlyphPath, glyphPaint)
        glyphPaint.alpha = 255
    }

    private fun drawCloseUnsupportedBanner(
        canvas: Canvas,
        screenW: Float,
        screenH: Float,
        d: Float,
        alphaFraction: Float,
    ) {
        if (closeUnsupportedLabel.isEmpty()) return
        titlePaint.textSize = 12f * d
        val textW = titlePaint.measureText(closeUnsupportedLabel).coerceAtMost(screenW - 48f * d)
        val pillW = textW + 28f * d
        val pillH = 34f * d
        val cx = screenW * 0.5f
        val cy = (screenH - 96f * d).coerceAtLeast(64f * d)
        pillRectF.set(cx - pillW * 0.5f, cy - pillH * 0.5f, cx + pillW * 0.5f, cy + pillH * 0.5f)
        fillPaint.color = sysSurfaceContainerHigh
        fillPaint.alpha = (238f * alphaFraction).roundToInt()
        canvas.drawRoundRect(pillRectF, 17f * d, 17f * d, fillPaint)
        fillPaint.alpha = 255
        titlePaint.color = sysOnSurface
        titlePaint.alpha = (255f * alphaFraction).roundToInt()
        canvas.drawText(closeUnsupportedLabel, cx, cy + 4f * d, titlePaint)
        titlePaint.alpha = 255
    }

    private fun syncEllipsizedLabelsAndBitmaps(items: List<SwitcherItemModel>, count: Int) {
        recomputeAllEllipsizedLabels(items, count)
        for (i in 0 until MAX_RENDER_ITEMS) {
            if (i < count) {
                val item = items[i]
                monogramChars[i] = item.label.trim().firstOrNull()?.uppercaseChar() ?: 'A'
                secondaryMonogramChars[i] = item.secondaryPackageName?.trim()?.firstOrNull()?.uppercaseChar() ?: 'A'
            } else {
                primaryBitmaps[i] = null
                secondaryBitmaps[i] = null
                monogramChars[i] = ' '
                secondaryMonogramChars[i] = ' '
            }
        }
        refreshMemoryIcons(items, count)
    }

    private fun recomputeAllEllipsizedLabels(items: List<SwitcherItemModel>, count: Int) {
        val d = density
        val viewW = if (width > 0) {
            width.toFloat()
        } else {
            resources.displayMetrics.widthPixels.toFloat().coerceAtLeast(2f)
        }
        val viewH = if (height > 0) {
            height.toFloat()
        } else {
            resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(2f)
        }
        val fittedBounds = SlideCardGeometryMath.computeBounds(
            rawX = viewW * 0.5f,
            anchorY = viewH * 0.5f,
            screenBounds = com.switchr.app.trigger.ScreenRect(0, 0, viewW.roundToInt(), viewH.roundToInt()),
            density = d,
            cardScale = visualConfig.slideCardScale,
        )
        val effCardScale = ((fittedBounds.bottomPx - fittedBounds.topPx) /
            (SlideCardGeometryMath.CARD_HEIGHT_DP * d)).coerceIn(0.4f, 1.5f)

        titlePaint.textSize = 15f * effCardScale * visualConfig.slideTextScale * d
        val maxSlideLabelWidth = ((fittedBounds.rightPx - fittedBounds.leftPx) - 24f * d).coerceAtLeast(36f * d)

        val narrowW = SlidebarGeometryMath.computeNarrowCapsuleWidthPx(d, visualConfig.slidebarWidthScale)
        val expandedW = SlidebarGeometryMath.computeExpandedCapsuleWidthPx(
            screenWidthPx = viewW.roundToInt(),
            density = d,
            widthScale = visualConfig.slidebarWidthScale,
        )
        val latchedMaxTextWidth = (expandedW - narrowW - 16f * d).coerceAtLeast(48f * d)
        latchedRowTextPaint.textSize = 14f * visualConfig.slidebarTextScale * d
        latchedHomeLabel = TextUtils.ellipsize(
            LABEL_HOME,
            latchedRowTextPaint,
            latchedMaxTextWidth,
            TextUtils.TruncateAt.END,
        ).toString()

        pillTextPaint.textSize = 14.5f * visualConfig.slidebarTextScale * d
        val maxPillTextW = minOf(
            200f * visualConfig.slidebarTextScale * d,
            (viewW - narrowW - 56f * d).coerceAtLeast(48f * d),
        )

        for (i in 0 until MAX_RENDER_ITEMS) {
            if (i < count) {
                val label = items[i].label
                ellipsizedLabels[i] = TextUtils.ellipsize(
                    label,
                    titlePaint,
                    maxSlideLabelWidth,
                    TextUtils.TruncateAt.END,
                ).toString()
                latchedEllipsizedLabels[i] = TextUtils.ellipsize(
                    label,
                    latchedRowTextPaint,
                    latchedMaxTextWidth,
                    TextUtils.TruncateAt.END,
                ).toString()
                pillEllipsizedLabels[i] = TextUtils.ellipsize(
                    label,
                    pillTextPaint,
                    maxPillTextW,
                    TextUtils.TruncateAt.END,
                ).toString()
            } else {
                ellipsizedLabels[i] = ""
                latchedEllipsizedLabels[i] = ""
                pillEllipsizedLabels[i] = ""
            }
        }
    }

    private fun refreshMemoryIcons(items: List<SwitcherItemModel>, count: Int) {
        val repo = iconPackRepoProvider()
        for (i in 0 until count) {
            val item = items[i]
            val cachedPrimary = repo?.peekMemoryIcon(item.packageName, item.activityName, item.userId)
            primaryBitmaps[i] = cachedPrimary?.bitmap
            itemAccentColors[i] = if (visualConfig.dynamicAppAccentEnabled) {
                item.accentColorArgb ?: cachedPrimary?.accentColorArgb ?: sysPrimary
            } else {
                sysPrimary
            }
            if (cachedPrimary == null && repo != null && requestedPrewarmKeys.add(item.primaryProfileKey)) {
                coroutineScope.launch {
                    val resolved = runCatching {
                        repo.resolveAppIcon(item.packageName, item.activityName, item.userId)
                    }.getOrNull()
                    if (resolved != null) {
                        refreshMemoryIcons(renderState.items, minOf(renderState.items.size, MAX_RENDER_ITEMS))
                        syncFrostedHaloNodeIfNeeded()
                        syncGlassSpecularShaderIfNeeded()
                        invalidate()
                    }
                }
            }

            val secKey = item.secondaryProfileKey
            if (secKey != null) {
                val cachedSec = repo?.peekMemoryIcon(secKey.packageName, null, secKey.userId)
                secondaryBitmaps[i] = cachedSec?.bitmap
                if (cachedSec == null && repo != null && requestedPrewarmKeys.add(secKey)) {
                    coroutineScope.launch {
                        val resolved = runCatching {
                            repo.resolveAppIcon(secKey.packageName, null, secKey.userId)
                        }.getOrNull()
                        if (resolved != null) {
                            refreshMemoryIcons(renderState.items, minOf(renderState.items.size, MAX_RENDER_ITEMS))
                            invalidate()
                        }
                    }
                }
            } else {
                secondaryBitmaps[i] = null
            }
        }
        syncGlassSpecularShaderIfNeeded()
    }

    private fun syncFrostedHaloNodeIfNeeded() {
        if (visualConfig.slidePreset != SlideVisualPreset.FROSTED_GLASS) return
        val state = renderState
        val idx = state.selectedIndex
        val item = state.items.getOrNull(idx) ?: return
        val bmp = if (idx in 0 until MAX_RENDER_ITEMS) primaryBitmaps[idx] else null
        val accent = if (idx in 0 until MAX_RENDER_ITEMS) itemAccentColors[idx] else sysPrimary
        val viewW = if (width > 0) width else resources.displayMetrics.widthPixels.coerceAtLeast(2)
        val viewH = if (height > 0) height else resources.displayMetrics.heightPixels.coerceAtLeast(2)
        val fittedBounds = SlideCardGeometryMath.computeBounds(
            rawX = viewW * 0.5f,
            anchorY = viewH * 0.5f,
            screenBounds = com.switchr.app.trigger.ScreenRect(0, 0, viewW, viewH),
            density = density,
            cardScale = visualConfig.slideCardScale,
        )
        val effCardScale = ((fittedBounds.bottomPx - fittedBounds.topPx) /
            (SlideCardGeometryMath.CARD_HEIGHT_DP * density)).coerceIn(0.4f, 1.5f)
        val sizePx = (164f * effCardScale * density).roundToInt().coerceAtLeast(64)
        val blurPx = (24f * effCardScale * density).coerceIn(4f, 64f)
        val iconScale = visualConfig.slideIconScale

        if (frostedHaloRecordedPkg == item.packageName &&
            frostedHaloRecordedUserId == item.userId &&
            frostedHaloRecordedBitmap === bmp &&
            frostedHaloRecordedAccent == accent &&
            frostedHaloSizePx == sizePx &&
            frostedBlurRadiusPx == blurPx &&
            frostedHaloIconScale == iconScale
        ) {
            return
        }
        frostedHaloRecordedPkg = item.packageName
        frostedHaloRecordedUserId = item.userId
        frostedHaloRecordedBitmap = bmp
        frostedHaloRecordedAccent = accent
        frostedHaloSizePx = sizePx
        frostedBlurRadiusPx = blurPx
        frostedHaloIconScale = iconScale

        frostedHaloNode.setPosition(0, 0, sizePx, sizePx)
        frostedHaloNode.setRenderEffect(
            RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP),
        )
        val rec = frostedHaloNode.beginRecording(sizePx, sizePx)
        val half = sizePx * 0.5f
        val haloHalfExtent = (42f * effCardScale * iconScale * density).coerceAtMost(sizePx * 0.44f)
        if (bmp != null && !bmp.isRecycled) {
            bitmapSrcRect.set(0, 0, bmp.width, bmp.height)
            iconDstRectF.set(
                half - haloHalfExtent,
                half - haloHalfExtent,
                half + haloHalfExtent,
                half + haloHalfExtent,
            )
            bitmapPaint.alpha = 185
            rec.drawBitmap(bmp, bitmapSrcRect, iconDstRectF, bitmapPaint)
            bitmapPaint.alpha = 255
        } else {
            fillPaint.color = accent
            fillPaint.alpha = 160
            rec.drawCircle(half, half, haloHalfExtent, fillPaint)
            fillPaint.alpha = 255
        }
        frostedHaloNode.endRecording()
    }

    private fun syncGlassSpecularShaderIfNeeded() {
        if (visualConfig.slidePreset != SlideVisualPreset.FROSTED_GLASS) return
        val idx = renderState.selectedIndex
        val item = renderState.items.getOrNull(idx)
        val accent = if (idx in 0 until MAX_RENDER_ITEMS && item != null) itemAccentColors[idx] else sysPrimary
        updateGlassSpecularUnitShaderIfNeeded(accent)
    }

    private fun updateGlassSpecularUnitShaderIfNeeded(accent: Int) {
        if (cachedGlassSpecularShader != null &&
            cachedGlassSpecularAccent == accent &&
            cachedGlassSpecularDarkMode == isDarkMode
        ) {
            return
        }
        cachedGlassSpecularAccent = accent
        cachedGlassSpecularDarkMode = isDarkMode
        val tintedAccent = (accent and 0x00FFFFFF) or 0xCC000000.toInt()
        val midGlass = if (isDarkMode) 0x55FFFFFF else 0x88FFFFFF.toInt()
        val subtleEdge = (accent and 0x00FFFFFF) or 0x33000000
        cachedGlassSpecularShader = LinearGradient(
            0f,
            0f,
            1f,
            1f,
            intArrayOf(midGlass, tintedAccent, subtleEdge),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    private fun startLocalAnimations() {
        if (!localAnimRunning) {
            localAnimRunning = true
            lastLocalFrameNanos = 0L
        }
        if (!localFrameScheduled) {
            localFrameScheduled = true
            choreographer.postFrameCallback(localFrameCallback)
        }
    }

    private fun resolveSysColor(resId: Int, fallback: Int): Int =
        runCatching { context.getColor(resId) }.getOrDefault(fallback)

    private fun verticalActionLabel(action: SlideVerticalAction): String = when (action) {
        SlideVerticalAction.NONE -> ""
        SlideVerticalAction.CANCEL -> LABEL_CANCEL
        SlideVerticalAction.HOME -> LABEL_HOME
        SlideVerticalAction.BACK -> LABEL_BACK
        SlideVerticalAction.RECENTS -> LABEL_RECENTS
        SlideVerticalAction.OPEN_SLIDEBAR -> LABEL_OPEN_SLIDEBAR
        SlideVerticalAction.LOCK_SCREEN -> LABEL_LOCK_SCREEN
    }

    private val monogramCharsBuf = CharArray(1)

    private companion object {
        const val MAX_RENDER_ITEMS: Int = 64
        const val DEFAULT_ACCENT_COLOR: Int = 0xFF0061A4.toInt()
        const val QUICK_FLIP_FLASH_DURATION_MS: Long = 180L
        const val CLOSE_UNSUPPORTED_DURATION_MS: Long = 1400L

        const val LABEL_CANCEL = "Cancel"
        const val LABEL_HOME = "Home"
        const val LABEL_BACK = "Back"
        const val LABEL_RECENTS = "Recents"
        const val LABEL_OPEN_SLIDEBAR = "Slidebar"
        const val LABEL_LOCK_SCREEN = "Lock"
        const val LABEL_CLOSE_APP = "Close App"
        const val LABEL_CLOSE_REQUIRES_SHIZUKU = "Needs Shizuku"
        const val LABEL_NO_RECENT_APPS = "No Recent Apps"

        val BADGE_LABELS: Array<String> = arrayOf(
            "", "1", "2", "3", "4", "5", "6", "7", "8", "9", "9+",
        )

        fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        fun blendArgb(from: Int, to: Int, fraction: Float): Int {
            val t = fraction.coerceIn(0f, 1f)
            val inv = 1f - t
            val a = ((from ushr 24) and 0xFF) * inv + ((to ushr 24) and 0xFF) * t
            val r = ((from ushr 16) and 0xFF) * inv + ((to ushr 16) and 0xFF) * t
            val g = ((from ushr 8) and 0xFF) * inv + ((to ushr 8) and 0xFF) * t
            val b = (from and 0xFF) * inv + (to and 0xFF) * t
            return (a.roundToInt().coerceIn(0, 255) shl 24) or
                (r.roundToInt().coerceIn(0, 255) shl 16) or
                (g.roundToInt().coerceIn(0, 255) shl 8) or
                b.roundToInt().coerceIn(0, 255)
        }
    }
}

/**
 * Hardware-accelerated TYPE_ACCESSIBILITY_OVERLAY implementation of [SwitcherRenderer]
 * enforcing fail-closed FLAG_NOT_TOUCHABLE semantics whenever Slidebar is not latched interactive.
 */
internal class AndroidWindowSwitcherRenderer(
    private val service: AccessibilityService,
    private val iconPackRepoProvider: () -> IconPackRepository<Bitmap>?,
    private val coroutineScope: CoroutineScope,
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
) : SwitcherRenderer {

    private val windowManager: WindowManager? by lazy {
        service.getSystemService(WindowManager::class.java)
    }

    private val overlayView: SwitcherOverlayView = SwitcherOverlayView(
        context = service,
        iconPackRepoProvider = iconPackRepoProvider,
        coroutineScope = coroutineScope,
        onVisualEffectsIdle = { syncWindowVisibilityAndAttachment() },
    )

    @Volatile
    override var currentState: SwitcherRenderState = SwitcherRenderState()
        private set

    private var committedParams: WindowManager.LayoutParams? = null
    private var isAttached: Boolean = false
    private var isInteractive: Boolean = false

    override fun render(state: SwitcherRenderState) {
        currentState = state
        overlayView.render(state)
        syncWindowVisibilityAndAttachment()
    }

    override fun renderFrame(
        state: SwitcherRenderState,
        viewport: SlidebarViewportSnapshot,
    ) {
        currentState = state
        overlayView.renderFrame(state, viewport)
        syncWindowVisibilityAndAttachment()
    }

    override fun triggerQuickFlipFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) {
        overlayView.triggerQuickFlipFeedback(edge, targetItem)
        syncWindowVisibilityAndAttachment()
    }

    override fun applyVisualConfig(config: SwitcherConfig) {
        overlayView.applyVisualConfig(config)
    }

    override fun setSlidebarViewportState(viewport: SlidebarViewportSnapshot) {
        overlayView.setSlidebarViewportState(viewport)
    }

    override fun renderDelegatedBack(state: DelegatedBackVisualState) {
        overlayView.renderDelegatedBack(state)
        syncWindowVisibilityAndAttachment()
    }

    override fun triggerCloseUnsupportedFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) {
        overlayView.triggerCloseUnsupportedFeedback(targetItem)
        syncWindowVisibilityAndAttachment()
    }

    override fun setOverlayInteractive(interactive: Boolean) {
        if (isInteractive == interactive && (!interactive || isAttached)) {
            return
        }
        val wm = windowManager ?: run {
            isInteractive = false
            return
        }
        if (!isAttached) {
            if (!interactive) {
                isInteractive = false
                return
            }
            val candidate = createLayoutParams(interactive = true)
            overlayView.visibility = View.VISIBLE
            try {
                wm.addView(overlayView, candidate)
                committedParams = candidate
                isAttached = true
                isInteractive = true
            } catch (e: Exception) {
                onErrorLogger("Failed adding interactive SwitcherOverlayView", e)
                failClosedDetach(wm)
            }
            return
        }

        val candidate = createLayoutParams(interactive = interactive)
        try {
            wm.updateViewLayout(overlayView, candidate)
            committedParams = candidate
            isInteractive = interactive
        } catch (e: Exception) {
            onErrorLogger("Failed updating SwitcherOverlayView touchability ($interactive)", e)
            if (!interactive) {
                failClosedDetach(wm)
            }
        }
    }

    override fun setOverlayTouchListener(listener: OverlayTouchListener?) {
        overlayView.setOverlayTouchListener(listener)
    }

    override fun dismiss() {
        currentState = SwitcherRenderState()
        setOverlayInteractive(false)
        overlayView.clearTransientState()
        syncWindowVisibilityAndAttachment()
    }

    fun onIconPackGenerationChanged(generation: Long) {
        overlayView.onIconPackGenerationChanged(generation)
    }

    fun onConfigurationChanged() {
        overlayView.refreshThemePalette()
    }

    fun teardown() {
        overlayView.setOverlayTouchListener(null)
        currentState = SwitcherRenderState()
        isInteractive = false
        overlayView.clearTransientState()
        val wm = windowManager
        if (wm != null) {
            failClosedDetach(wm)
        } else {
            isAttached = false
            committedParams = null
        }
    }

    private fun syncWindowVisibilityAndAttachment() {
        val wm = windowManager ?: return
        val needsVisible = overlayView.hasActiveVisuals()
        if (!needsVisible) {
            if (isInteractive) {
                setOverlayInteractive(false)
            }
            if (isAttached && overlayView.visibility != View.GONE) {
                overlayView.visibility = View.GONE
            }
            return
        }

        if (!isAttached) {
            val candidate = createLayoutParams(interactive = isInteractive)
            overlayView.visibility = View.VISIBLE
            try {
                wm.addView(overlayView, candidate)
                committedParams = candidate
                isAttached = true
            } catch (e: Exception) {
                onErrorLogger("Failed attaching SwitcherOverlayView", e)
                failClosedDetach(wm)
            }
        } else if (overlayView.visibility != View.VISIBLE) {
            overlayView.visibility = View.VISIBLE
        }
    }

    private fun failClosedDetach(wm: WindowManager) {
        overlayView.visibility = View.GONE
        if (isAttached) {
            runCatching { wm.removeViewImmediate(overlayView) }
        }
        isAttached = false
        committedParams = null
        isInteractive = false
    }

    @SuppressLint("RtlHardcoded")
    private fun createLayoutParams(interactive: Boolean): WindowManager.LayoutParams {
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        val flags = if (interactive) {
            baseFlags
        } else {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
        }
    }
}
