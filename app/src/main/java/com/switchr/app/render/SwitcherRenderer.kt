package com.switchr.app.render

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemIdentityKey
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherMode
import com.switchr.app.model.SwitcherRenderState
import com.switchr.app.mru.SystemGlobalAction
import com.switchr.app.privileged.AppLaunchTransitionMode

enum class SlideVisualPreset {
    MATERIAL_YOU_TONAL,
    FROSTED_GLASS,
    PURE_ICON,
}

enum class SlideVerticalAction {
    NONE,
    CANCEL,
    HOME,
    BACK,
    RECENTS,
    OPEN_SLIDEBAR,
    LOCK_SCREEN,
    ;

    fun toSystemGlobalActionOrNull(): SystemGlobalAction? = when (this) {
        NONE,
        CANCEL,
        OPEN_SLIDEBAR,
        -> null
        HOME -> SystemGlobalAction.HOME
        BACK -> SystemGlobalAction.BACK
        RECENTS -> SystemGlobalAction.RECENTS
        LOCK_SCREEN -> SystemGlobalAction.LOCK_SCREEN
    }
}

enum class EdgeDiagonalAction {
    NONE,
    BACK,
    ;

    fun toSystemGlobalActionOrNull(): SystemGlobalAction? = when (this) {
        NONE -> null
        BACK -> SystemGlobalAction.BACK
    }

    companion object {
        fun fromStorageName(
            raw: String?,
            default: EdgeDiagonalAction = BACK,
        ): EdgeDiagonalAction {
            if (raw == null) return default
            val normalized = raw.trim().uppercase(java.util.Locale.ROOT)
            if (normalized.isEmpty()) return default
            return entries.firstOrNull { it.name == normalized } ?: default
        }
    }
}

/**
 * Immutable configuration for Slide visual preset, configurable vertical Slide actions,
 * diagonal edge-down Back gesture, direct latched Slidebar mode, Live Switching,
 * 1D bottom-up Slidebar ordering, and 1A Quick Flip.
 * Opposite-edge swipe is intentionally fixed to CLOSE_APP per GEMINI.md and is not configurable.
 */
class SwitcherConfig private constructor(
    val slidePreset: SlideVisualPreset,
    val swipeDownAction: SlideVerticalAction,
    val swipeUpAction: SlideVerticalAction,
    val liveSwitchingEnabled: Boolean,
    val bottomUpOrder: Boolean,
    val quickFlipEnabled: Boolean,
    val overlayOpacity: Float,
    val slidebarDwellMs: Long,
    val dynamicAppAccentEnabled: Boolean,
    val slidebarTransitionAnimationEnabled: Boolean,
    val slidebarHomeButtonEnabled: Boolean,
    val thumbAnchorEnabled: Boolean,
    val slideCardScale: Float,
    val slideIconScale: Float,
    val slideTextScale: Float,
    val slidebarWidthScale: Float,
    val slidebarMaxHeightFraction: Float,
    val slidebarItemScale: Float,
    val slidebarTextScale: Float,
    val swipeUpThresholdDp: Float,
    val appLaunchTransitionMode: AppLaunchTransitionMode,
    val debugTracingEnabled: Boolean,
    val swipeDownThresholdDp: Float,
    val notificationBadgesEnabled: Boolean,
    val slidebarQuickSearchEnabled: Boolean,
    val diagonalDownAction: EdgeDiagonalAction,
    val diagonalMinAngleDeg: Float,
    val diagonalBackCommitDistanceDp: Float,
    val diagonalGestureApplyOnSlidebarEdge: Boolean,
    val slidebarOpenDirectlyExpanded: Boolean,
) {
    val isDiagonalDownBackEnabled: Boolean
        get() = diagonalDownAction != EdgeDiagonalAction.NONE

    init {
        require(overlayOpacity.isFinite() && overlayOpacity in MIN_OVERLAY_OPACITY..MAX_OVERLAY_OPACITY) {
            "overlayOpacity ($overlayOpacity) must be finite and in $MIN_OVERLAY_OPACITY..$MAX_OVERLAY_OPACITY"
        }
        require(slidebarDwellMs in MIN_SLIDEBAR_DWELL_MS..MAX_SLIDEBAR_DWELL_MS) {
            "slidebarDwellMs ($slidebarDwellMs) must be in $MIN_SLIDEBAR_DWELL_MS..$MAX_SLIDEBAR_DWELL_MS"
        }
        require(slideCardScale.isFinite() && slideCardScale in MIN_SLIDE_CARD_SCALE..MAX_SLIDE_CARD_SCALE) {
            "slideCardScale ($slideCardScale) must be finite and in $MIN_SLIDE_CARD_SCALE..$MAX_SLIDE_CARD_SCALE"
        }
        require(slideIconScale.isFinite() && slideIconScale in MIN_SLIDE_ICON_SCALE..MAX_SLIDE_ICON_SCALE) {
            "slideIconScale ($slideIconScale) must be finite and in $MIN_SLIDE_ICON_SCALE..$MAX_SLIDE_ICON_SCALE"
        }
        require(slideTextScale.isFinite() && slideTextScale in MIN_SLIDE_TEXT_SCALE..MAX_SLIDE_TEXT_SCALE) {
            "slideTextScale ($slideTextScale) must be finite and in $MIN_SLIDE_TEXT_SCALE..$MAX_SLIDE_TEXT_SCALE"
        }
        require(slidebarWidthScale.isFinite() && slidebarWidthScale in MIN_SLIDEBAR_WIDTH_SCALE..MAX_SLIDEBAR_WIDTH_SCALE) {
            "slidebarWidthScale ($slidebarWidthScale) must be finite and in $MIN_SLIDEBAR_WIDTH_SCALE..$MAX_SLIDEBAR_WIDTH_SCALE"
        }
        require(
            slidebarMaxHeightFraction.isFinite() &&
                slidebarMaxHeightFraction in MIN_SLIDEBAR_MAX_HEIGHT_FRACTION..MAX_SLIDEBAR_MAX_HEIGHT_FRACTION,
        ) {
            "slidebarMaxHeightFraction ($slidebarMaxHeightFraction) must be finite and in " +
                "$MIN_SLIDEBAR_MAX_HEIGHT_FRACTION..$MAX_SLIDEBAR_MAX_HEIGHT_FRACTION"
        }
        require(slidebarItemScale.isFinite() && slidebarItemScale in MIN_SLIDEBAR_ITEM_SCALE..MAX_SLIDEBAR_ITEM_SCALE) {
            "slidebarItemScale ($slidebarItemScale) must be finite and in $MIN_SLIDEBAR_ITEM_SCALE..$MAX_SLIDEBAR_ITEM_SCALE"
        }
        require(slidebarTextScale.isFinite() && slidebarTextScale in MIN_SLIDEBAR_TEXT_SCALE..MAX_SLIDEBAR_TEXT_SCALE) {
            "slidebarTextScale ($slidebarTextScale) must be finite and in $MIN_SLIDEBAR_TEXT_SCALE..$MAX_SLIDEBAR_TEXT_SCALE"
        }
        require(swipeUpThresholdDp.isFinite() && swipeUpThresholdDp in MIN_SWIPE_UP_THRESHOLD_DP..MAX_SWIPE_UP_THRESHOLD_DP) {
            "swipeUpThresholdDp ($swipeUpThresholdDp) must be finite and in " +
                "$MIN_SWIPE_UP_THRESHOLD_DP..$MAX_SWIPE_UP_THRESHOLD_DP"
        }
        require(swipeDownThresholdDp.isFinite() && swipeDownThresholdDp in MIN_SWIPE_DOWN_THRESHOLD_DP..MAX_SWIPE_DOWN_THRESHOLD_DP) {
            "swipeDownThresholdDp ($swipeDownThresholdDp) must be finite and in " +
                "$MIN_SWIPE_DOWN_THRESHOLD_DP..$MAX_SWIPE_DOWN_THRESHOLD_DP"
        }
        require(
            diagonalMinAngleDeg.isFinite() &&
                diagonalMinAngleDeg in MIN_DIAGONAL_MIN_ANGLE_DEG..MAX_DIAGONAL_MIN_ANGLE_DEG,
        ) {
            "diagonalMinAngleDeg ($diagonalMinAngleDeg) must be finite and in " +
                "$MIN_DIAGONAL_MIN_ANGLE_DEG..$MAX_DIAGONAL_MIN_ANGLE_DEG"
        }
        require(
            diagonalBackCommitDistanceDp.isFinite() &&
                diagonalBackCommitDistanceDp in MIN_DIAGONAL_COMMIT_DISTANCE_DP..MAX_DIAGONAL_COMMIT_DISTANCE_DP,
        ) {
            "diagonalBackCommitDistanceDp ($diagonalBackCommitDistanceDp) must be finite and in " +
                "$MIN_DIAGONAL_COMMIT_DISTANCE_DP..$MAX_DIAGONAL_COMMIT_DISTANCE_DP"
        }
    }

    fun copy(
        slidePreset: SlideVisualPreset = this.slidePreset,
        swipeDownAction: SlideVerticalAction = this.swipeDownAction,
        swipeUpAction: SlideVerticalAction = this.swipeUpAction,
        liveSwitchingEnabled: Boolean = this.liveSwitchingEnabled,
        bottomUpOrder: Boolean = this.bottomUpOrder,
        quickFlipEnabled: Boolean = this.quickFlipEnabled,
        overlayOpacity: Float = this.overlayOpacity,
        slidebarDwellMs: Long = this.slidebarDwellMs,
        dynamicAppAccentEnabled: Boolean = this.dynamicAppAccentEnabled,
        slidebarTransitionAnimationEnabled: Boolean = this.slidebarTransitionAnimationEnabled,
        slidebarHomeButtonEnabled: Boolean = this.slidebarHomeButtonEnabled,
        thumbAnchorEnabled: Boolean = this.thumbAnchorEnabled,
        slideCardScale: Float = this.slideCardScale,
        slideIconScale: Float = this.slideIconScale,
        slideTextScale: Float = this.slideTextScale,
        slidebarWidthScale: Float = this.slidebarWidthScale,
        slidebarMaxHeightFraction: Float = this.slidebarMaxHeightFraction,
        slidebarItemScale: Float = this.slidebarItemScale,
        slidebarTextScale: Float = this.slidebarTextScale,
        swipeUpThresholdDp: Float = this.swipeUpThresholdDp,
        appLaunchTransitionMode: AppLaunchTransitionMode = this.appLaunchTransitionMode,
        debugTracingEnabled: Boolean = this.debugTracingEnabled,
        swipeDownThresholdDp: Float = this.swipeDownThresholdDp,
        notificationBadgesEnabled: Boolean = this.notificationBadgesEnabled,
        slidebarQuickSearchEnabled: Boolean = this.slidebarQuickSearchEnabled,
        diagonalDownAction: EdgeDiagonalAction = this.diagonalDownAction,
        diagonalMinAngleDeg: Float = this.diagonalMinAngleDeg,
        diagonalBackCommitDistanceDp: Float = this.diagonalBackCommitDistanceDp,
        diagonalGestureApplyOnSlidebarEdge: Boolean = this.diagonalGestureApplyOnSlidebarEdge,
        slidebarOpenDirectlyExpanded: Boolean = this.slidebarOpenDirectlyExpanded,
    ): SwitcherConfig = invoke(
        slidePreset = slidePreset,
        swipeDownAction = swipeDownAction,
        swipeUpAction = swipeUpAction,
        liveSwitchingEnabled = liveSwitchingEnabled,
        bottomUpOrder = bottomUpOrder,
        quickFlipEnabled = quickFlipEnabled,
        overlayOpacity = overlayOpacity,
        slidebarDwellMs = slidebarDwellMs,
        dynamicAppAccentEnabled = dynamicAppAccentEnabled,
        slidebarTransitionAnimationEnabled = slidebarTransitionAnimationEnabled,
        slidebarHomeButtonEnabled = slidebarHomeButtonEnabled,
        thumbAnchorEnabled = thumbAnchorEnabled,
        slideCardScale = slideCardScale,
        slideIconScale = slideIconScale,
        slideTextScale = slideTextScale,
        slidebarWidthScale = slidebarWidthScale,
        slidebarMaxHeightFraction = slidebarMaxHeightFraction,
        slidebarItemScale = slidebarItemScale,
        slidebarTextScale = slidebarTextScale,
        swipeUpThresholdDp = swipeUpThresholdDp,
        appLaunchTransitionMode = appLaunchTransitionMode,
        debugTracingEnabled = debugTracingEnabled,
        swipeDownThresholdDp = swipeDownThresholdDp,
        notificationBadgesEnabled = notificationBadgesEnabled,
        slidebarQuickSearchEnabled = slidebarQuickSearchEnabled,
        diagonalDownAction = diagonalDownAction,
        diagonalMinAngleDeg = diagonalMinAngleDeg,
        diagonalBackCommitDistanceDp = diagonalBackCommitDistanceDp,
        diagonalGestureApplyOnSlidebarEdge = diagonalGestureApplyOnSlidebarEdge,
        slidebarOpenDirectlyExpanded = slidebarOpenDirectlyExpanded,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SwitcherConfig) return false
        return slidePreset == other.slidePreset &&
            swipeDownAction == other.swipeDownAction &&
            swipeUpAction == other.swipeUpAction &&
            liveSwitchingEnabled == other.liveSwitchingEnabled &&
            bottomUpOrder == other.bottomUpOrder &&
            quickFlipEnabled == other.quickFlipEnabled &&
            overlayOpacity == other.overlayOpacity &&
            slidebarDwellMs == other.slidebarDwellMs &&
            dynamicAppAccentEnabled == other.dynamicAppAccentEnabled &&
            slidebarTransitionAnimationEnabled == other.slidebarTransitionAnimationEnabled &&
            slidebarHomeButtonEnabled == other.slidebarHomeButtonEnabled &&
            thumbAnchorEnabled == other.thumbAnchorEnabled &&
            slideCardScale == other.slideCardScale &&
            slideIconScale == other.slideIconScale &&
            slideTextScale == other.slideTextScale &&
            slidebarWidthScale == other.slidebarWidthScale &&
            slidebarMaxHeightFraction == other.slidebarMaxHeightFraction &&
            slidebarItemScale == other.slidebarItemScale &&
            slidebarTextScale == other.slidebarTextScale &&
            swipeUpThresholdDp == other.swipeUpThresholdDp &&
            appLaunchTransitionMode == other.appLaunchTransitionMode &&
            debugTracingEnabled == other.debugTracingEnabled &&
            swipeDownThresholdDp == other.swipeDownThresholdDp &&
            notificationBadgesEnabled == other.notificationBadgesEnabled &&
            slidebarQuickSearchEnabled == other.slidebarQuickSearchEnabled &&
            diagonalDownAction == other.diagonalDownAction &&
            diagonalMinAngleDeg == other.diagonalMinAngleDeg &&
            diagonalBackCommitDistanceDp == other.diagonalBackCommitDistanceDp &&
            diagonalGestureApplyOnSlidebarEdge == other.diagonalGestureApplyOnSlidebarEdge &&
            slidebarOpenDirectlyExpanded == other.slidebarOpenDirectlyExpanded
    }

    override fun hashCode(): Int {
        var result = slidePreset.hashCode()
        result = 31 * result + swipeDownAction.hashCode()
        result = 31 * result + swipeUpAction.hashCode()
        result = 31 * result + liveSwitchingEnabled.hashCode()
        result = 31 * result + bottomUpOrder.hashCode()
        result = 31 * result + quickFlipEnabled.hashCode()
        result = 31 * result + overlayOpacity.hashCode()
        result = 31 * result + slidebarDwellMs.hashCode()
        result = 31 * result + dynamicAppAccentEnabled.hashCode()
        result = 31 * result + slidebarTransitionAnimationEnabled.hashCode()
        result = 31 * result + slidebarHomeButtonEnabled.hashCode()
        result = 31 * result + thumbAnchorEnabled.hashCode()
        result = 31 * result + slideCardScale.hashCode()
        result = 31 * result + slideIconScale.hashCode()
        result = 31 * result + slideTextScale.hashCode()
        result = 31 * result + slidebarWidthScale.hashCode()
        result = 31 * result + slidebarMaxHeightFraction.hashCode()
        result = 31 * result + slidebarItemScale.hashCode()
        result = 31 * result + slidebarTextScale.hashCode()
        result = 31 * result + swipeUpThresholdDp.hashCode()
        result = 31 * result + appLaunchTransitionMode.hashCode()
        result = 31 * result + debugTracingEnabled.hashCode()
        result = 31 * result + swipeDownThresholdDp.hashCode()
        result = 31 * result + notificationBadgesEnabled.hashCode()
        result = 31 * result + slidebarQuickSearchEnabled.hashCode()
        result = 31 * result + diagonalDownAction.hashCode()
        result = 31 * result + diagonalMinAngleDeg.hashCode()
        result = 31 * result + diagonalBackCommitDistanceDp.hashCode()
        result = 31 * result + diagonalGestureApplyOnSlidebarEdge.hashCode()
        result = 31 * result + slidebarOpenDirectlyExpanded.hashCode()
        return result
    }

    override fun toString(): String =
        "SwitcherConfig(slidePreset=$slidePreset, swipeDownAction=$swipeDownAction, " +
            "swipeUpAction=$swipeUpAction, liveSwitchingEnabled=$liveSwitchingEnabled, " +
            "bottomUpOrder=$bottomUpOrder, quickFlipEnabled=$quickFlipEnabled, " +
            "overlayOpacity=$overlayOpacity, slidebarDwellMs=$slidebarDwellMs, " +
            "dynamicAppAccentEnabled=$dynamicAppAccentEnabled, " +
            "slidebarTransitionAnimationEnabled=$slidebarTransitionAnimationEnabled, " +
            "slidebarHomeButtonEnabled=$slidebarHomeButtonEnabled, " +
            "thumbAnchorEnabled=$thumbAnchorEnabled, slideCardScale=$slideCardScale, " +
            "slideIconScale=$slideIconScale, slideTextScale=$slideTextScale, " +
            "slidebarWidthScale=$slidebarWidthScale, " +
            "slidebarMaxHeightFraction=$slidebarMaxHeightFraction, " +
            "slidebarItemScale=$slidebarItemScale, slidebarTextScale=$slidebarTextScale, " +
            "swipeUpThresholdDp=$swipeUpThresholdDp, " +
            "appLaunchTransitionMode=$appLaunchTransitionMode, " +
            "debugTracingEnabled=$debugTracingEnabled, " +
            "swipeDownThresholdDp=$swipeDownThresholdDp, " +
            "notificationBadgesEnabled=$notificationBadgesEnabled, " +
            "slidebarQuickSearchEnabled=$slidebarQuickSearchEnabled, " +
            "diagonalDownAction=$diagonalDownAction, " +
            "diagonalMinAngleDeg=$diagonalMinAngleDeg, " +
            "diagonalBackCommitDistanceDp=$diagonalBackCommitDistanceDp, " +
            "diagonalGestureApplyOnSlidebarEdge=$diagonalGestureApplyOnSlidebarEdge, " +
            "slidebarOpenDirectlyExpanded=$slidebarOpenDirectlyExpanded)"

    companion object {
        const val MIN_OVERLAY_OPACITY: Float = 0.40f
        const val MAX_OVERLAY_OPACITY: Float = 1.0f
        const val DEFAULT_OVERLAY_OPACITY: Float = 1.0f
        const val MIN_SLIDEBAR_DWELL_MS: Long = 180L
        const val MAX_SLIDEBAR_DWELL_MS: Long = 800L
        const val DEFAULT_SLIDEBAR_DWELL_MS: Long = 320L

        const val MIN_SLIDE_CARD_SCALE: Float = 0.70f
        const val MAX_SLIDE_CARD_SCALE: Float = 1.40f
        const val DEFAULT_SLIDE_CARD_SCALE: Float = 1.0f

        const val MIN_SLIDE_ICON_SCALE: Float = 0.70f
        const val MAX_SLIDE_ICON_SCALE: Float = 1.35f
        const val DEFAULT_SLIDE_ICON_SCALE: Float = 1.0f

        const val MIN_SLIDE_TEXT_SCALE: Float = 0.75f
        const val MAX_SLIDE_TEXT_SCALE: Float = 1.40f
        const val DEFAULT_SLIDE_TEXT_SCALE: Float = 1.0f

        const val MIN_SLIDEBAR_WIDTH_SCALE: Float = 0.75f
        const val MAX_SLIDEBAR_WIDTH_SCALE: Float = 1.40f
        const val DEFAULT_SLIDEBAR_WIDTH_SCALE: Float = 1.0f

        const val MIN_SLIDEBAR_MAX_HEIGHT_FRACTION: Float = 0.45f
        const val MAX_SLIDEBAR_MAX_HEIGHT_FRACTION: Float = 0.92f
        const val DEFAULT_SLIDEBAR_MAX_HEIGHT_FRACTION: Float = 0.78f

        const val MIN_SLIDEBAR_ITEM_SCALE: Float = 0.75f
        const val MAX_SLIDEBAR_ITEM_SCALE: Float = 1.35f
        const val DEFAULT_SLIDEBAR_ITEM_SCALE: Float = 1.0f

        const val MIN_SLIDEBAR_TEXT_SCALE: Float = 0.75f
        const val MAX_SLIDEBAR_TEXT_SCALE: Float = 1.40f
        const val DEFAULT_SLIDEBAR_TEXT_SCALE: Float = 1.0f

        const val MIN_SWIPE_UP_THRESHOLD_DP: Float = 64f
        const val MAX_SWIPE_UP_THRESHOLD_DP: Float = 160f
        const val DEFAULT_SWIPE_UP_THRESHOLD_DP: Float = 96f

        const val MIN_SWIPE_DOWN_THRESHOLD_DP: Float = 120f
        const val MAX_SWIPE_DOWN_THRESHOLD_DP: Float = 220f
        const val DEFAULT_SWIPE_DOWN_THRESHOLD_DP: Float = 152f

        const val MIN_DIAGONAL_MIN_ANGLE_DEG: Float = 25f
        const val MAX_DIAGONAL_MIN_ANGLE_DEG: Float = 60f
        const val DEFAULT_DIAGONAL_MIN_ANGLE_DEG: Float = 36f

        const val MIN_DIAGONAL_COMMIT_DISTANCE_DP: Float = 32f
        const val MAX_DIAGONAL_COMMIT_DISTANCE_DP: Float = 76f
        const val DEFAULT_DIAGONAL_COMMIT_DISTANCE_DP: Float = 48f

        operator fun invoke(
            slidePreset: SlideVisualPreset = SlideVisualPreset.MATERIAL_YOU_TONAL,
            swipeDownAction: SlideVerticalAction = SlideVerticalAction.HOME,
            swipeUpAction: SlideVerticalAction = SlideVerticalAction.CANCEL,
            liveSwitchingEnabled: Boolean = false,
            bottomUpOrder: Boolean = false,
            quickFlipEnabled: Boolean = true,
            overlayOpacity: Float = DEFAULT_OVERLAY_OPACITY,
            slidebarDwellMs: Long = DEFAULT_SLIDEBAR_DWELL_MS,
            dynamicAppAccentEnabled: Boolean = true,
            slidebarTransitionAnimationEnabled: Boolean = true,
            slidebarHomeButtonEnabled: Boolean = true,
            thumbAnchorEnabled: Boolean = true,
            slideCardScale: Float = DEFAULT_SLIDE_CARD_SCALE,
            slideIconScale: Float = DEFAULT_SLIDE_ICON_SCALE,
            slideTextScale: Float = DEFAULT_SLIDE_TEXT_SCALE,
            slidebarWidthScale: Float = DEFAULT_SLIDEBAR_WIDTH_SCALE,
            slidebarMaxHeightFraction: Float = DEFAULT_SLIDEBAR_MAX_HEIGHT_FRACTION,
            slidebarItemScale: Float = DEFAULT_SLIDEBAR_ITEM_SCALE,
            slidebarTextScale: Float = DEFAULT_SLIDEBAR_TEXT_SCALE,
            swipeUpThresholdDp: Float = DEFAULT_SWIPE_UP_THRESHOLD_DP,
            appLaunchTransitionMode: AppLaunchTransitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
            debugTracingEnabled: Boolean = false,
            swipeDownThresholdDp: Float = DEFAULT_SWIPE_DOWN_THRESHOLD_DP,
            notificationBadgesEnabled: Boolean = false,
            slidebarQuickSearchEnabled: Boolean = false,
            diagonalDownAction: EdgeDiagonalAction = EdgeDiagonalAction.BACK,
            diagonalMinAngleDeg: Float = DEFAULT_DIAGONAL_MIN_ANGLE_DEG,
            diagonalBackCommitDistanceDp: Float = DEFAULT_DIAGONAL_COMMIT_DISTANCE_DP,
            diagonalGestureApplyOnSlidebarEdge: Boolean = false,
            slidebarOpenDirectlyExpanded: Boolean = false,
        ): SwitcherConfig = SwitcherConfig(
            slidePreset = slidePreset,
            swipeDownAction = swipeDownAction,
            swipeUpAction = swipeUpAction,
            liveSwitchingEnabled = liveSwitchingEnabled,
            bottomUpOrder = bottomUpOrder,
            quickFlipEnabled = quickFlipEnabled,
            overlayOpacity = overlayOpacity,
            slidebarDwellMs = slidebarDwellMs,
            dynamicAppAccentEnabled = dynamicAppAccentEnabled,
            slidebarTransitionAnimationEnabled = slidebarTransitionAnimationEnabled,
            slidebarHomeButtonEnabled = slidebarHomeButtonEnabled,
            thumbAnchorEnabled = thumbAnchorEnabled,
            slideCardScale = slideCardScale,
            slideIconScale = slideIconScale,
            slideTextScale = slideTextScale,
            slidebarWidthScale = slidebarWidthScale,
            slidebarMaxHeightFraction = slidebarMaxHeightFraction,
            slidebarItemScale = slidebarItemScale,
            slidebarTextScale = slidebarTextScale,
            swipeUpThresholdDp = swipeUpThresholdDp,
            appLaunchTransitionMode = appLaunchTransitionMode,
            debugTracingEnabled = debugTracingEnabled,
            swipeDownThresholdDp = swipeDownThresholdDp,
            notificationBadgesEnabled = notificationBadgesEnabled,
            slidebarQuickSearchEnabled = slidebarQuickSearchEnabled,
            diagonalDownAction = diagonalDownAction,
            diagonalMinAngleDeg = diagonalMinAngleDeg,
            diagonalBackCommitDistanceDp = diagonalBackCommitDistanceDp,
            diagonalGestureApplyOnSlidebarEdge = diagonalGestureApplyOnSlidebarEdge,
            slidebarOpenDirectlyExpanded = slidebarOpenDirectlyExpanded,
        )
    }
}

sealed interface SwitcherConfigMutationResult {
    data object Committed : SwitcherConfigMutationResult
    data class ValidationRejected(val reason: String) : SwitcherConfigMutationResult
    data class PersistenceFailed(val reason: String) : SwitcherConfigMutationResult
}

enum class SwitcherGesturePhase {
    IDLE,
    EDGE_TRACKING,
    SLIDE_ACTIVE,
    SHUFFLE_BUMP,
    EDGE_DWELL,
    SLIDEBAR_OPEN,
    COMMIT,
    CANCEL,
}

enum class SwitcherHapticCue {
    QUICK_FLIP_TICK,
    SLIDE_ACTIVATE_TICK,
    SHUFFLE_LOW_TICK,
    DWELL_SLIDEBAR_CLICK,
    SLIDEBAR_ITEM_TICK,
    DIRECTIONAL_ARM_TICK,
    COMMIT_CLICK,
    CLOSE_THRESHOLD_THUD,
    DELEGATED_BACK_TICK,
    SLIDEBAR_LONG_PRESS_TICK,
    SLIDEBAR_SWIPE_CLOSE_ARM,
}

sealed interface SwitcherCommitAction {
    data object None : SwitcherCommitAction
    data class LaunchItem(val item: SwitcherItemModel, val alreadyLiveSwitched: Boolean) : SwitcherCommitAction
    data class QuickFlip(val edge: EdgeSide, val targetItem: SwitcherItemModel) : SwitcherCommitAction
    data class CloseItem(val edge: EdgeSide, val targetItem: SwitcherItemModel) : SwitcherCommitAction
    data class CloseSlidebarItem(val edge: EdgeSide, val targetItem: SwitcherItemModel) : SwitcherCommitAction
    data class RemoveSlidebarMruItem(val targetItem: SwitcherItemModel) : SwitcherCommitAction
    data class TogglePinItem(val edge: EdgeSide, val targetItem: SwitcherItemModel) : SwitcherCommitAction
    data class OpenItemInSplitScreen(
        val targetItem: SwitcherItemModel,
        val originForegroundApp: AppProfileKey? = null,
    ) : SwitcherCommitAction
    data class OpenAppInfo(val targetItem: SwitcherItemModel) : SwitcherCommitAction
    data class LaunchQuickSearchApp(val targetItem: SwitcherItemModel) : SwitcherCommitAction
    data class GlobalAction(val action: SystemGlobalAction) : SwitcherCommitAction
}

enum class SlidebarPopoverAction {
    TOGGLE_PIN,
    OPEN_SPLIT_SCREEN,
    APP_INFO,
}

data class SlidebarPopoverState(
    val edge: EdgeSide,
    val itemIndex: Int,
    val targetItem: SwitcherItemModel,
    val targetIdentity: SwitcherItemIdentityKey,
    val anchorCenterYPx: Float,
    val capsuleLeftPx: Float,
    val capsuleRightPx: Float,
) {
    init {
        require(itemIndex >= 0) { "itemIndex ($itemIndex) must be >= 0" }
        require(anchorCenterYPx.isFinite()) { "anchorCenterYPx must be finite" }
        require(capsuleLeftPx.isFinite()) { "capsuleLeftPx must be finite" }
        require(capsuleRightPx.isFinite() && capsuleRightPx >= capsuleLeftPx) {
            "capsuleRightPx ($capsuleRightPx) must be >= capsuleLeftPx ($capsuleLeftPx)"
        }
    }
}

enum class OverlayWindowFocusMode {
    PASSIVE,
    TOUCH_INTERACTIVE,
    POPOVER_BACK_FOCUSABLE,
    IME_SEARCH_FOCUSABLE,
}

fun deriveOverlayWindowFocusMode(
    state: SwitcherRenderState,
    viewport: SlidebarViewportSnapshot,
): OverlayWindowFocusMode {
    if (state.mode != SwitcherMode.SLIDEBAR || !viewport.isLatchedInteractive) {
        return OverlayWindowFocusMode.PASSIVE
    }
    if (viewport.isQuickSearchOpen) {
        return OverlayWindowFocusMode.IME_SEARCH_FOCUSABLE
    }
    if (viewport.popoverState != null) {
        return OverlayWindowFocusMode.POPOVER_BACK_FOCUSABLE
    }
    return OverlayWindowFocusMode.TOUCH_INTERACTIVE
}

data class QuickFlipEvent(
    val edge: EdgeSide,
    val targetItem: SwitcherItemModel,
)

data class DelegatedBackVisualState(
    val isActive: Boolean = false,
    val edge: EdgeSide = EdgeSide.LEFT,
    val anchorY: Float = 0f,
    val progress: Float = 0f,
    val isArmed: Boolean = false,
) {
    init {
        require(anchorY.isFinite()) { "anchorY ($anchorY) must be finite" }
        require(progress.isFinite() && progress in 0f..1f) {
            "progress ($progress) must be finite and in 0f..1f"
        }
    }
}

data class SlidebarViewportSnapshot(
    val capsuleLeftPx: Float = 0f,
    val capsuleTopPx: Float = 0f,
    val capsuleRightPx: Float = 0f,
    val capsuleBottomPx: Float = 0f,
    val scrollOffsetPx: Float = 0f,
    val maxScrollPx: Float = 0f,
    val topFadeStrength: Float = 0f,
    val bottomFadeStrength: Float = 0f,
    val topOverscrollPull: Float = 0f,
    val bottomOverscrollPull: Float = 0f,
    val isHomeAnchorSelected: Boolean = false,
    val isLatchedInteractive: Boolean = false,
    val activeVerticalActionPreview: SlideVerticalAction = SlideVerticalAction.NONE,
    val isForceCloseSupported: Boolean = false,
    val slideCardLeftPx: Float = 0f,
    val slideCardTopPx: Float = 0f,
    val slideCardRightPx: Float = 0f,
    val slideCardBottomPx: Float = 0f,
    val cycleHeightPx: Float = 0f,
    val isCircularCarousel: Boolean = false,
    val mruAnchorItemIndex: Int = -1,
    val swipingItemIndex: Int = -1,
    val swipingItemOffsetXPx: Float = 0f,
    val swipingItemArmed: Boolean = false,
    val popoverState: SlidebarPopoverState? = null,
    val showQuickSearchButton: Boolean = false,
    val isQuickSearchOpen: Boolean = false,
) {
    init {
        require(capsuleLeftPx.isFinite()) { "capsuleLeftPx must be finite" }
        require(capsuleTopPx.isFinite()) { "capsuleTopPx must be finite" }
        require(capsuleRightPx.isFinite() && capsuleRightPx >= capsuleLeftPx) {
            "capsuleRightPx ($capsuleRightPx) must be >= capsuleLeftPx ($capsuleLeftPx)"
        }
        require(capsuleBottomPx.isFinite() && capsuleBottomPx >= capsuleTopPx) {
            "capsuleBottomPx ($capsuleBottomPx) must be >= capsuleTopPx ($capsuleTopPx)"
        }
        require(scrollOffsetPx.isFinite() && scrollOffsetPx >= 0f) {
            "scrollOffsetPx ($scrollOffsetPx) must be finite and >= 0f"
        }
        require(maxScrollPx.isFinite() && maxScrollPx >= 0f) {
            "maxScrollPx ($maxScrollPx) must be finite and >= 0f"
        }
        require(topFadeStrength.isFinite() && topFadeStrength in 0f..1f) {
            "topFadeStrength ($topFadeStrength) must be in 0f..1f"
        }
        require(bottomFadeStrength.isFinite() && bottomFadeStrength in 0f..1f) {
            "bottomFadeStrength ($bottomFadeStrength) must be in 0f..1f"
        }
        require(topOverscrollPull.isFinite() && topOverscrollPull in 0f..1f) {
            "topOverscrollPull ($topOverscrollPull) must be in 0f..1f"
        }
        require(bottomOverscrollPull.isFinite() && bottomOverscrollPull in 0f..1f) {
            "bottomOverscrollPull ($bottomOverscrollPull) must be in 0f..1f"
        }
        require(slideCardLeftPx.isFinite()) { "slideCardLeftPx must be finite" }
        require(slideCardTopPx.isFinite()) { "slideCardTopPx must be finite" }
        require(slideCardRightPx.isFinite() && slideCardRightPx >= slideCardLeftPx) {
            "slideCardRightPx ($slideCardRightPx) must be >= slideCardLeftPx ($slideCardLeftPx)"
        }
        require(slideCardBottomPx.isFinite() && slideCardBottomPx >= slideCardTopPx) {
            "slideCardBottomPx ($slideCardBottomPx) must be >= slideCardTopPx ($slideCardTopPx)"
        }
        require(cycleHeightPx.isFinite() && cycleHeightPx >= 0f) {
            "cycleHeightPx ($cycleHeightPx) must be finite and >= 0f"
        }
        require(mruAnchorItemIndex >= -1) {
            "mruAnchorItemIndex ($mruAnchorItemIndex) must be >= -1"
        }
        require(swipingItemIndex >= -1) {
            "swipingItemIndex ($swipingItemIndex) must be >= -1"
        }
        require(swipingItemOffsetXPx.isFinite()) {
            "swipingItemOffsetXPx ($swipingItemOffsetXPx) must be finite"
        }
    }
}

data class SwitcherTelemetryState(
    val isHydrated: Boolean = false,
    val isPersistenceDegraded: Boolean = false,
    val activePhase: SwitcherGesturePhase = SwitcherGesturePhase.IDLE,
    val activeMode: SwitcherMode = SwitcherMode.HIDDEN,
    val isSlidebarLatched: Boolean = false,
    val quickFlipCommits: Int = 0,
    val slideCommits: Int = 0,
    val slidebarCommits: Int = 0,
    val closeAttempts: Int = 0,
    val liveSwitchesExecuted: Int = 0,
    val liveRollbacksExecuted: Int = 0,
    val delegatedBackCommits: Int = 0,
    val delegatedBackCancels: Int = 0,
    val lastActionSummary: String? = null,
) {
    init {
        require(quickFlipCommits >= 0) { "quickFlipCommits must be >= 0" }
        require(slideCommits >= 0) { "slideCommits must be >= 0" }
        require(slidebarCommits >= 0) { "slidebarCommits must be >= 0" }
        require(closeAttempts >= 0) { "closeAttempts must be >= 0" }
        require(liveSwitchesExecuted >= 0) { "liveSwitchesExecuted must be >= 0" }
        require(liveRollbacksExecuted >= 0) { "liveRollbacksExecuted must be >= 0" }
        require(delegatedBackCommits >= 0) { "delegatedBackCommits must be >= 0" }
        require(delegatedBackCancels >= 0) { "delegatedBackCancels must be >= 0" }
    }
}

enum class TimerToken {
    QUICK_FLIP_HOLD,
    EDGE_DWELL_START,
    EDGE_DWELL_COMPLETE,
    LIVE_SWITCH_DEBOUNCE,
    SLIDEBAR_LONG_PRESS,
}

fun interface SwitcherClock {
    fun nowUptimeMs(): Long
}

fun interface FrameTickCallback {
    fun onFrame(frameTimeNanos: Long)
}

interface FrameClockDriver {
    val isRunning: Boolean
    fun start(callback: FrameTickCallback)
    fun stop()
}

fun interface HapticCuePerformer {
    fun performHaptic(cue: SwitcherHapticCue)
}

interface GestureTimerScheduler {
    fun scheduleAt(token: TimerToken, uptimeMs: Long)
    fun cancel(token: TimerToken)
    fun cancelAll()
}

interface ScrollerPhysicsPort {
    val isFinished: Boolean
    val currentY: Int
    fun forceFinished(finished: Boolean)
    fun startFling(startY: Int, velocityY: Int, minY: Int, maxY: Int)
    fun computeScrollOffset(): Boolean
    fun currentVelocity(): Float
}

interface SwitcherConfigPersistenceStore {
    suspend fun readConfig(): SwitcherConfig
    suspend fun writeConfig(config: SwitcherConfig)
}

fun interface OverlayTouchListener {
    fun onOverlayTouch(action: Int, rawX: Float, rawY: Float, eventTimeMs: Long): Boolean

    companion object {
        const val ACTION_DOWN: Int = 0
        const val ACTION_UP: Int = 1
        const val ACTION_MOVE: Int = 2
        const val ACTION_CANCEL: Int = 3
    }
}

/**
 * Hardware-accelerated 120 Hz overlay rendering contract.
 * Implementations in TKT-005+ must use native View/Canvas primitives rather than non-native UI toolkits.
 */
interface SwitcherRenderer {
    val currentState: SwitcherRenderState

    fun render(state: SwitcherRenderState)

    fun renderFrame(
        state: SwitcherRenderState,
        viewport: SlidebarViewportSnapshot,
    ) {
        setSlidebarViewportState(viewport)
        render(state)
    }

    fun triggerQuickFlipFeedback(edge: EdgeSide, targetItem: SwitcherItemModel)

    fun dismiss()

    fun applyVisualConfig(config: SwitcherConfig) {}

    fun setSlidebarViewportState(viewport: SlidebarViewportSnapshot) {}

    fun renderDelegatedBack(state: DelegatedBackVisualState) {}

    fun triggerCloseUnsupportedFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) {}

    fun triggerSplitScreenUnsupportedFeedback(targetItem: SwitcherItemModel) {}

    fun setOverlayInteractive(interactive: Boolean) {}

    fun setOverlayTouchListener(listener: OverlayTouchListener?) {}

    fun updateLaunchableAppsCatalog(apps: List<com.switchr.app.mru.LaunchableAppInfo>) {}

    fun setQuickSearchCallbacks(
        onAppSelected: (SwitcherItemModel) -> Unit,
        onDismissRequested: () -> Unit,
    ) {}
}

class NoOpSwitcherRenderer : SwitcherRenderer {
    @Volatile
    override var currentState: SwitcherRenderState = SwitcherRenderState()
        private set

    @Volatile
    var lastQuickFlip: QuickFlipEvent? = null
        private set

    @Volatile
    var appliedConfig: SwitcherConfig = SwitcherConfig()
        private set

    @Volatile
    var lastViewportState: SlidebarViewportSnapshot = SlidebarViewportSnapshot()
        private set

    @Volatile
    var lastDelegatedBackState: DelegatedBackVisualState = DelegatedBackVisualState()
        private set

    @Volatile
    var lastCloseUnsupportedItem: QuickFlipEvent? = null
        private set

    @Volatile
    var lastSplitUnsupportedItem: SwitcherItemModel? = null
        private set

    @Volatile
    var isOverlayInteractive: Boolean = false
        private set

    @Volatile
    var overlayTouchListener: OverlayTouchListener? = null
        private set

    override fun render(state: SwitcherRenderState) {
        currentState = state
    }

    override fun renderFrame(
        state: SwitcherRenderState,
        viewport: SlidebarViewportSnapshot,
    ) {
        lastViewportState = viewport
        currentState = state
    }

    override fun triggerQuickFlipFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) {
        lastQuickFlip = QuickFlipEvent(edge = edge, targetItem = targetItem)
    }

    override fun applyVisualConfig(config: SwitcherConfig) {
        appliedConfig = config
    }

    override fun setSlidebarViewportState(viewport: SlidebarViewportSnapshot) {
        lastViewportState = viewport
    }

    override fun renderDelegatedBack(state: DelegatedBackVisualState) {
        lastDelegatedBackState = state
    }

    override fun triggerCloseUnsupportedFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) {
        lastCloseUnsupportedItem = QuickFlipEvent(edge = edge, targetItem = targetItem)
    }

    override fun triggerSplitScreenUnsupportedFeedback(targetItem: SwitcherItemModel) {
        lastSplitUnsupportedItem = targetItem
    }

    override fun setOverlayInteractive(interactive: Boolean) {
        isOverlayInteractive = interactive
    }

    override fun setOverlayTouchListener(listener: OverlayTouchListener?) {
        overlayTouchListener = listener
    }

    override fun dismiss() {
        currentState = SwitcherRenderState()
        lastQuickFlip = null
        lastViewportState = SlidebarViewportSnapshot()
        lastDelegatedBackState = DelegatedBackVisualState()
        lastCloseUnsupportedItem = null
        lastSplitUnsupportedItem = null
        isOverlayInteractive = false
    }
}
