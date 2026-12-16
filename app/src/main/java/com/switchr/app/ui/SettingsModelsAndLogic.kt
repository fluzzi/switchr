package com.switchr.app.ui

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.mru.LaunchableAppInfo
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.PinnedItemSpec
import com.switchr.app.mru.UsageStatsPermissionState
import com.switchr.app.privileged.AppLaunchTransitionMode
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.render.EdgeDiagonalAction
import com.switchr.app.render.SlideVerticalAction
import com.switchr.app.render.SlideVisualPreset
import com.switchr.app.render.SwitcherConfig
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.EdgeTriggerConfig
import com.switchr.app.trigger.EdgeTriggerEvaluation
import com.switchr.app.trigger.EdgeTriggerGeometryCalculator
import com.switchr.app.trigger.EdgeTriggerPersistenceSnapshot
import com.switchr.app.trigger.OrientationTriggerProfile
import com.switchr.app.trigger.PinnedSetSlot
import com.switchr.app.trigger.ScreenOrientation
import com.switchr.app.trigger.ScreenRect
import com.switchr.app.trigger.WindowEnvironmentSnapshot
import java.util.Locale
import kotlin.math.roundToInt

enum class SettingsTab {
    TRIGGERS,
    SLIDE_AND_BAR,
    APPS,
    ICONS_AND_DIAG,
}

data class PendingDraftCommit<T>(
    val generation: Long,
    val baseAuthoritativeEpoch: Long,
    val value: T,
)

class DraftCommitController<T>(
    initialAuthoritative: T,
    private val mergeCommittedOntoAuthoritative: (committedDraft: T, currentAuthoritative: T) -> T = { draft, _ -> draft },
) {
    var authoritativeValue: T = initialAuthoritative
        private set

    var draftValue: T? = null
        private set

    var generation: Long = 0L
        private set

    var inFlightCommitGeneration: Long = 0L
        private set

    private var authoritativeEpoch: Long = 0L
    private var lastCommittedGeneration: Long = 0L

    val effectiveValue: T
        get() = draftValue ?: authoritativeValue

    val hasActiveDraft: Boolean
        get() = draftValue != null

    val hasInFlightCommit: Boolean
        get() = inFlightCommitGeneration != 0L && inFlightCommitGeneration == generation

    fun onAuthoritativeUpdated(newAuthoritative: T): T {
        authoritativeValue = newAuthoritative
        authoritativeEpoch++
        val currentDraft = draftValue
        if (currentDraft != null) {
            val rebasedDraft = mergeCommittedOntoAuthoritative(currentDraft, newAuthoritative)
            if (inFlightCommitGeneration == generation && rebasedDraft == newAuthoritative) {
                draftValue = null
                inFlightCommitGeneration = 0L
            } else {
                draftValue = rebasedDraft
            }
        }
        return effectiveValue
    }

    fun beginOrUpdateDraft(transform: (T) -> T): T {
        val next = transform(effectiveValue)
        generation++
        inFlightCommitGeneration = 0L
        draftValue = next
        return next
    }

    fun beginCommit(): PendingDraftCommit<T>? {
        val currentDraft = draftValue ?: return null
        val commitGen = generation
        inFlightCommitGeneration = commitGen
        return PendingDraftCommit(
            generation = commitGen,
            baseAuthoritativeEpoch = authoritativeEpoch,
            value = currentDraft,
        )
    }

    fun finishCommit(
        token: PendingDraftCommit<T>,
        committed: Boolean,
    ): T {
        if (token.generation != generation) {
            if (committed && token.generation > lastCommittedGeneration) {
                lastCommittedGeneration = token.generation
                authoritativeValue = if (authoritativeEpoch == token.baseAuthoritativeEpoch) {
                    token.value
                } else {
                    mergeCommittedOntoAuthoritative(token.value, authoritativeValue)
                }
            }
            return effectiveValue
        }
        inFlightCommitGeneration = 0L
        if (committed) {
            lastCommittedGeneration = maxOf(lastCommittedGeneration, token.generation)
            authoritativeValue = if (authoritativeEpoch == token.baseAuthoritativeEpoch) {
                token.value
            } else {
                mergeCommittedOntoAuthoritative(token.value, authoritativeValue)
            }
        }
        draftValue = null
        return effectiveValue
    }

    fun cancelDraft(): T {
        generation++
        inFlightCommitGeneration = 0L
        draftValue = null
        return effectiveValue
    }
}

enum class OnboardingStep {
    RESTRICTED_SETTINGS,
    ACCESSIBILITY_SERVICE,
    USAGE_ACCESS,
    SHIZUKU_OPTIONAL,
}

object OnboardingUiStateResolver {
    fun shouldShowOnboarding(
        persistence: EdgeTriggerPersistenceSnapshot,
        dismissedInMemory: Boolean,
        manualOpenRequested: Boolean,
    ): Boolean {
        if (manualOpenRequested) return true
        if (!persistence.isHydrated && !persistence.isPersistenceDegraded) return false
        if (dismissedInMemory || persistence.onboardingCompleted) return false
        return true
    }

    fun isStepSatisfied(
        step: OnboardingStep,
        isServiceConnected: Boolean,
        usageStatsPermission: UsageStatsPermissionState,
        privilegedCapability: PrivilegedCapabilityState,
    ): Boolean = when (step) {
        OnboardingStep.RESTRICTED_SETTINGS ->
            isServiceConnected || usageStatsPermission == UsageStatsPermissionState.GRANTED
        OnboardingStep.ACCESSIBILITY_SERVICE -> isServiceConnected
        OnboardingStep.USAGE_ACCESS -> usageStatsPermission == UsageStatsPermissionState.GRANTED
        OnboardingStep.SHIZUKU_OPTIONAL -> privilegedCapability is PrivilegedCapabilityState.ShizukuReady
    }
}

object TriggerEditorDragMath {
    const val PORTRAIT_SCREEN_WIDTH_PX: Int = 1080
    const val PORTRAIT_SCREEN_HEIGHT_PX: Int = 2424
    const val LANDSCAPE_SCREEN_WIDTH_PX: Int = 2424
    const val LANDSCAPE_SCREEN_HEIGHT_PX: Int = 1080
    const val PORTRAIT_IME_TOP_PX: Int = 1500
    const val LANDSCAPE_IME_TOP_PX: Int = 580
    const val DEFAULT_PREVIEW_DENSITY: Float = 2.625f
    const val REFERENCE_PORTRAIT_HEIGHT_DP: Float = 923f

    val EXTENDED_PRESETS: List<Float> = java.util.List.of(1f / 3f, 0.5f, 2f / 3f, 1.0f)

    fun computeDraggedTopOffsetFraction(
        startTopOffsetFraction: Float,
        deltaYPx: Float,
        previewScreenHeightPx: Float,
    ): Float {
        if (!startTopOffsetFraction.isFinite()) {
            return 0f
        }
        val safeStart = startTopOffsetFraction.coerceIn(0f, OrientationTriggerProfile.MAX_TOP_OFFSET_FRACTION)
        if (!deltaYPx.isFinite() || !previewScreenHeightPx.isFinite() || previewScreenHeightPx <= 0f) {
            return safeStart
        }
        return (safeStart + deltaYPx / previewScreenHeightPx)
            .coerceIn(0f, OrientationTriggerProfile.MAX_TOP_OFFSET_FRACTION)
    }

    fun computeResizedStandardHeightDp(
        startHeightDp: Int,
        deltaYPx: Float,
        previewScreenHeightPx: Float,
        referenceScreenHeightDp: Float = REFERENCE_PORTRAIT_HEIGHT_DP,
    ): Int {
        val safeStart = startHeightDp.coerceIn(
            OrientationTriggerProfile.MIN_STANDARD_HEIGHT_DP,
            OrientationTriggerProfile.MAX_STANDARD_HEIGHT_DP,
        )
        if (!deltaYPx.isFinite() ||
            !previewScreenHeightPx.isFinite() ||
            previewScreenHeightPx <= 0f ||
            !referenceScreenHeightDp.isFinite() ||
            referenceScreenHeightDp <= 0f
        ) {
            return safeStart
        }
        val deltaDp = (deltaYPx / previewScreenHeightPx) * referenceScreenHeightDp
        return (safeStart + deltaDp).roundToInt().coerceIn(
            OrientationTriggerProfile.MIN_STANDARD_HEIGHT_DP,
            OrientationTriggerProfile.MAX_STANDARD_HEIGHT_DP,
        )
    }

    fun computeResizedExtendedHeightFraction(
        startFraction: Float,
        deltaYPx: Float,
        previewScreenHeightPx: Float,
    ): Float {
        if (!startFraction.isFinite()) {
            return OrientationTriggerProfile.TWO_THIRDS_FRACTION
        }
        val safeStart = startFraction.coerceIn(OrientationTriggerProfile.MIN_EXTENDED_HEIGHT_FRACTION, 1.0f)
        if (!deltaYPx.isFinite() || !previewScreenHeightPx.isFinite() || previewScreenHeightPx <= 0f) {
            return safeStart
        }
        return (safeStart + deltaYPx / previewScreenHeightPx)
            .coerceIn(OrientationTriggerProfile.MIN_EXTENDED_HEIGHT_FRACTION, 1.0f)
    }

    fun buildPreviewEnvironment(
        orientation: ScreenOrientation,
        simulateIme: Boolean,
        density: Float = DEFAULT_PREVIEW_DENSITY,
    ): WindowEnvironmentSnapshot {
        val safeDensity = if (density.isFinite() && density > 0f) density else DEFAULT_PREVIEW_DENSITY
        val screenBounds = if (orientation == ScreenOrientation.PORTRAIT) {
            ScreenRect(0, 0, PORTRAIT_SCREEN_WIDTH_PX, PORTRAIT_SCREEN_HEIGHT_PX)
        } else {
            ScreenRect(0, 0, LANDSCAPE_SCREEN_WIDTH_PX, LANDSCAPE_SCREEN_HEIGHT_PX)
        }
        val imeBounds = if (!simulateIme) {
            null
        } else if (orientation == ScreenOrientation.PORTRAIT) {
            ScreenRect(0, PORTRAIT_IME_TOP_PX, PORTRAIT_SCREEN_WIDTH_PX, PORTRAIT_SCREEN_HEIGHT_PX)
        } else {
            ScreenRect(0, LANDSCAPE_IME_TOP_PX, LANDSCAPE_SCREEN_WIDTH_PX, LANDSCAPE_SCREEN_HEIGHT_PX)
        }
        return WindowEnvironmentSnapshot(
            screenBounds = screenBounds,
            density = safeDensity,
            foregroundAppPackage = null,
            isImeVisible = simulateIme,
            imeBounds = imeBounds,
            isFullscreen = false,
        )
    }

    fun evaluatePreview(
        config: EdgeTriggerConfig,
        orientation: ScreenOrientation,
        simulateIme: Boolean,
        density: Float = DEFAULT_PREVIEW_DENSITY,
    ): Pair<WindowEnvironmentSnapshot, EdgeTriggerEvaluation> {
        val env = buildPreviewEnvironment(
            orientation = orientation,
            simulateIme = simulateIme,
            density = density,
        )
        return env to EdgeTriggerGeometryCalculator.evaluate(config, env)
    }
}

class PinnedReorderController {
    var isDragging: Boolean = false
        private set

    var activeSlot: PinnedSetSlot? = null
        private set

    var draggedIndex: Int = -1
        private set

    var workingItems: List<PinnedItemSpec> = emptyList()
        private set

    private var accumulatedDeltaYPx: Float = 0f

    fun beginDrag(
        slot: PinnedSetSlot,
        items: List<PinnedItemSpec>,
        index: Int,
    ): List<PinnedItemSpec> {
        val safeItems = java.util.List.copyOf(items)
        if (safeItems.isEmpty() || index !in safeItems.indices) {
            resetInternal(safeItems)
            return workingItems
        }
        isDragging = true
        activeSlot = slot
        draggedIndex = index
        workingItems = safeItems
        accumulatedDeltaYPx = 0f
        return workingItems
    }

    fun moveDragBy(
        deltaYPx: Float,
        rowHeightPx: Float,
    ): List<PinnedItemSpec> {
        if (!isDragging ||
            workingItems.isEmpty() ||
            draggedIndex !in workingItems.indices ||
            !deltaYPx.isFinite() ||
            !rowHeightPx.isFinite() ||
            rowHeightPx <= 0f
        ) {
            return workingItems
        }

        accumulatedDeltaYPx += deltaYPx
        val steps = (accumulatedDeltaYPx / rowHeightPx).roundToInt()
        if (steps != 0) {
            val targetIndex = (draggedIndex + steps).coerceIn(0, workingItems.lastIndex)
            accumulatedDeltaYPx -= steps * rowHeightPx
            if (targetIndex != draggedIndex) {
                val mutable = workingItems.toMutableList()
                val moved = mutable.removeAt(draggedIndex)
                mutable.add(targetIndex, moved)
                workingItems = java.util.List.copyOf(mutable)
                draggedIndex = targetIndex
            }
            if ((draggedIndex == 0 && accumulatedDeltaYPx < 0f) ||
                (draggedIndex == workingItems.lastIndex && accumulatedDeltaYPx > 0f)
            ) {
                accumulatedDeltaYPx = 0f
            }
        }
        return workingItems
    }

    fun finishDrag(): Pair<PinnedSetSlot, List<PinnedItemSpec>>? {
        val slot = activeSlot
        if (!isDragging || slot == null) {
            resetInternal(workingItems)
            return null
        }
        val ordered = workingItems
        isDragging = false
        activeSlot = null
        draggedIndex = -1
        accumulatedDeltaYPx = 0f
        return slot to ordered
    }

    fun cancelOrReconcile(authoritativeItems: List<PinnedItemSpec>): List<PinnedItemSpec> {
        val clean = java.util.List.copyOf(authoritativeItems)
        resetInternal(clean)
        return clean
    }

    fun reconcileExternalItems(authoritativeItems: List<PinnedItemSpec>): List<PinnedItemSpec> {
        val clean = java.util.List.copyOf(authoritativeItems)
        if (!isDragging) {
            workingItems = clean
            return clean
        }
        if (clean.size != workingItems.size || clean.toSet() != workingItems.toSet()) {
            resetInternal(clean)
            return clean
        }
        return workingItems
    }

    private fun resetInternal(items: List<PinnedItemSpec>) {
        isDragging = false
        activeSlot = null
        draggedIndex = -1
        accumulatedDeltaYPx = 0f
        workingItems = items
    }
}

enum class ExclusionFilterChip {
    ALL,
    WITH_EXCLUSION_5A,
    BLACKLISTED,
}

data class ExclusionAppRow(
    val packageName: String,
    val label: String,
    val isInstalled: Boolean,
    val isBlacklisted: Boolean,
    val edgeExclusion: EdgeExclusionMode,
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
    val isWorkProfile: Boolean = userId != AppProfileKey.PERSONAL_USER_ID,
) {
    val profileKey: AppProfileKey = AppProfileKey(packageName, userId)
    val storageKey: String = profileKey.toStorageKey()
}

object AppsCatalogFilter {
    fun filterLaunchableApps(
        apps: List<LaunchableAppInfo>,
        query: String,
    ): List<LaunchableAppInfo> {
        val trimmed = query.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty()) return java.util.List.copyOf(apps)
        val filtered = ArrayList<LaunchableAppInfo>()
        for (app in apps) {
            if (app.label.lowercase(Locale.ROOT).contains(trimmed) ||
                app.packageName.lowercase(Locale.ROOT).contains(trimmed)
            ) {
                filtered += app
            }
        }
        return java.util.List.copyOf(filtered)
    }

    fun buildExclusionAndBlacklistRows(
        launchableApps: List<LaunchableAppInfo>,
        blacklistedPackages: Set<String>,
        edgeExclusions: Map<String, EdgeExclusionMode>,
        query: String = "",
        filterChip: ExclusionFilterChip = ExclusionFilterChip.ALL,
    ): List<ExclusionAppRow> {
        val installedStorageKeys = HashSet<String>(launchableApps.size)
        val rows = ArrayList<ExclusionAppRow>(launchableApps.size + blacklistedPackages.size + edgeExclusions.size)
        for (app in launchableApps) {
            val storageKey = app.profileKey.toStorageKey()
            installedStorageKeys += storageKey
            rows += ExclusionAppRow(
                packageName = app.packageName,
                label = app.label,
                isInstalled = true,
                isBlacklisted = storageKey in blacklistedPackages,
                edgeExclusion = edgeExclusions[storageKey] ?: EdgeExclusionMode.NONE,
                userId = app.userId,
                isWorkProfile = app.isWorkProfile,
            )
        }

        val orphanKeys = (blacklistedPackages + edgeExclusions.keys)
            .asSequence()
            .mapNotNull { raw -> AppProfileKey.fromStorageKeyOrNull(raw) }
            .distinct()
            .filter { key -> key.toStorageKey() !in installedStorageKeys }
            .sortedWith(compareBy<AppProfileKey> { it.packageName }.thenBy { it.userId })
            .toList()
        for (key in orphanKeys) {
            val storageKey = key.toStorageKey()
            rows += ExclusionAppRow(
                packageName = key.packageName,
                label = key.packageName,
                isInstalled = false,
                isBlacklisted = storageKey in blacklistedPackages,
                edgeExclusion = edgeExclusions[storageKey] ?: EdgeExclusionMode.NONE,
                userId = key.userId,
                isWorkProfile = key.userId != AppProfileKey.PERSONAL_USER_ID,
            )
        }

        val trimmed = query.trim().lowercase(Locale.ROOT)
        val filtered = ArrayList<ExclusionAppRow>(rows.size)
        for (row in rows) {
            val matchesQuery = trimmed.isEmpty() ||
                row.label.lowercase(Locale.ROOT).contains(trimmed) ||
                row.packageName.lowercase(Locale.ROOT).contains(trimmed) ||
                row.storageKey.lowercase(Locale.ROOT).contains(trimmed)
            if (!matchesQuery) continue
            val matchesChip = when (filterChip) {
                ExclusionFilterChip.ALL -> true
                ExclusionFilterChip.WITH_EXCLUSION_5A -> row.edgeExclusion != EdgeExclusionMode.NONE
                ExclusionFilterChip.BLACKLISTED -> row.isBlacklisted
            }
            if (matchesChip) {
                filtered += row
            }
        }
        return java.util.List.copyOf(filtered)
    }

    fun rankQuickSearchResults(
        catalog: List<LaunchableAppInfo>,
        mruKeys: List<AppProfileKey>,
        query: String,
        limit: Int = 24,
    ): List<LaunchableAppInfo> {
        val safeLimit = limit.coerceIn(1, 50)
        if (catalog.isEmpty()) return emptyList()
        val mruRankByKey = HashMap<AppProfileKey, Int>(mruKeys.size)
        for (i in mruKeys.indices) {
            mruRankByKey.putIfAbsent(mruKeys[i], i)
        }
        val trimmed = query.trim().lowercase(Locale.ROOT)
        if (trimmed.isEmpty()) {
            return catalog
                .sortedWith(
                    compareBy<LaunchableAppInfo> { mruRankByKey[it.profileKey] ?: Int.MAX_VALUE }
                        .thenBy { it.label.lowercase(Locale.ROOT) }
                        .thenBy { it.packageName }
                        .thenBy { it.userId },
                )
                .take(safeLimit)
        }
        data class RankedEntry(
            val app: LaunchableAppInfo,
            val tier: Int,
            val mruRank: Int,
            val labelLower: String,
        )
        val scored = ArrayList<RankedEntry>(catalog.size)
        for (app in catalog) {
            val labelLower = app.label.lowercase(Locale.ROOT)
            val pkgLower = app.packageName.lowercase(Locale.ROOT)
            val tier = when {
                labelLower.startsWith(trimmed) -> 0
                labelLower.contains(" $trimmed") || labelLower.contains("-$trimmed") || labelLower.contains("_$trimmed") -> 1
                labelLower.contains(trimmed) -> 2
                pkgLower.contains(trimmed) -> 3
                else -> -1
            }
            if (tier >= 0) {
                scored += RankedEntry(
                    app = app,
                    tier = tier,
                    mruRank = mruRankByKey[app.profileKey] ?: Int.MAX_VALUE,
                    labelLower = labelLower,
                )
            }
        }
        return scored
            .sortedWith(
                compareBy<RankedEntry> { it.tier }
                    .thenBy { it.mruRank }
                    .thenBy { it.labelLower }
                    .thenBy { it.app.packageName }
                    .thenBy { it.app.userId },
            )
            .take(safeLimit)
            .map { it.app }
    }
}

object NotificationListenerPermissionChecker {
    fun isServiceEnabled(
        enabledListenersFlat: String?,
        ownPackageName: String,
        serviceClassName: String,
    ): Boolean {
        val raw = enabledListenersFlat?.trim().orEmpty()
        val pkg = ownPackageName.trim()
        val svc = serviceClassName.trim()
        if (raw.isEmpty() || pkg.isEmpty() || svc.isEmpty()) return false
        val expectedFull = "$pkg/$svc"
        val expectedShort = if (svc.startsWith("$pkg.")) {
            "$pkg/.${svc.removePrefix("$pkg.")}"
        } else {
            expectedFull
        }
        return raw.split(':')
            .asSequence()
            .map { it.trim() }
            .any { token -> token == expectedFull || token == expectedShort }
    }
}

enum class SlidePreviewZone {
    CENTER,
    TOP_UP,
    BOTTOM_DOWN,
    OPPOSITE_CLOSE,
}

object SwitcherLivePreviewModel {
    const val MAX_PREVIEW_MRU_WINDOW: Int = 5

    data class LivePreviewState(
        val preset: SlideVisualPreset,
        val overlayOpacity: Float,
        val useDynamicAccent: Boolean,
        val upAction: SlideVerticalAction,
        val downAction: SlideVerticalAction,
        val closeActionSupported: Boolean,
        val closeCapabilityStatus: PrivilegedCapabilityState,
        val slidebarBottomUp: Boolean,
        val slidebarThumbAnchored: Boolean,
        val slidebarHomeVisible: Boolean,
        val pinnedPreviewItems: List<SwitcherItemModel>,
        val orderedSlidebarMruItems: List<SwitcherItemModel>,
        val activeSlidePreviewItem: SwitcherItemModel? = null,
        val visibleSlidebarMruWindow: List<SwitcherItemModel> = emptyList(),
        val highlightedVisibleMruIndex: Int = -1,
        val slideCardScale: Float = SwitcherConfig.DEFAULT_SLIDE_CARD_SCALE,
        val slideIconScale: Float = SwitcherConfig.DEFAULT_SLIDE_ICON_SCALE,
        val slideTextScale: Float = SwitcherConfig.DEFAULT_SLIDE_TEXT_SCALE,
        val slidebarWidthScale: Float = SwitcherConfig.DEFAULT_SLIDEBAR_WIDTH_SCALE,
        val slidebarMaxHeightFraction: Float = SwitcherConfig.DEFAULT_SLIDEBAR_MAX_HEIGHT_FRACTION,
        val slidebarItemScale: Float = SwitcherConfig.DEFAULT_SLIDEBAR_ITEM_SCALE,
        val slidebarTextScale: Float = SwitcherConfig.DEFAULT_SLIDEBAR_TEXT_SCALE,
        val swipeUpThresholdDp: Float = SwitcherConfig.DEFAULT_SWIPE_UP_THRESHOLD_DP,
        val swipeDownThresholdDp: Float = SwitcherConfig.DEFAULT_SWIPE_DOWN_THRESHOLD_DP,
        val appLaunchTransitionMode: AppLaunchTransitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
        val diagonalDownAction: EdgeDiagonalAction = EdgeDiagonalAction.BACK,
        val diagonalMinAngleDeg: Float = SwitcherConfig.DEFAULT_DIAGONAL_MIN_ANGLE_DEG,
        val diagonalBackCommitDistanceDp: Float = SwitcherConfig.DEFAULT_DIAGONAL_COMMIT_DISTANCE_DP,
        val diagonalGestureApplyOnSlidebarEdge: Boolean = false,
        val slidebarOpenDirectlyExpanded: Boolean = false,
    )

    private val fallbackItems: List<SwitcherItemModel> = java.util.List.of(
        SwitcherItemModel(
            packageName = "com.example.browser",
            label = "Browser",
            isPinned = true,
            accentColorArgb = 0xFF1A73E8.toInt(),
        ),
        SwitcherItemModel(
            packageName = "com.example.messages",
            label = "Messages",
            isPinned = false,
            accentColorArgb = 0xFF0F9D58.toInt(),
        ),
        SwitcherItemModel(
            packageName = "com.example.camera",
            label = "Camera",
            isPinned = false,
            accentColorArgb = 0xFFE37400.toInt(),
        ),
        SwitcherItemModel(
            packageName = "com.example.music",
            label = "Music",
            isPinned = false,
            accentColorArgb = 0xFF9334E6.toInt(),
        ),
        SwitcherItemModel(
            packageName = "com.example.notes",
            label = "Notes",
            isPinned = false,
            accentColorArgb = 0xFFD93025.toInt(),
        ),
    )

    fun build(
        config: SwitcherConfig,
        capability: PrivilegedCapabilityState,
        mruSnapshot: MruRuntimeSnapshot,
    ): LivePreviewState {
        val rawItems = when {
            mruSnapshot.leftSwitcherItems.isNotEmpty() -> mruSnapshot.leftSwitcherItems
            mruSnapshot.rightSwitcherItems.isNotEmpty() -> mruSnapshot.rightSwitcherItems
            else -> fallbackItems
        }

        val pinned = rawItems.filter { it.isPinned }
        val mru = rawItems.filter { !it.isPinned }
        val orderedMru = if (mru.isEmpty()) {
            emptyList()
        } else if (config.thumbAnchorEnabled) {
            val midPos = (mru.size - 1) / 2
            val activeLogical = 0
            List(mru.size) { pos ->
                val delta = pos - midPos
                val logicalIdx = if (!config.bottomUpOrder) {
                    ((activeLogical + delta) % mru.size + mru.size) % mru.size
                } else {
                    ((activeLogical - delta) % mru.size + mru.size) % mru.size
                }
                mru[logicalIdx]
            }
        } else {
            if (!config.bottomUpOrder) mru else mru.asReversed()
        }

        val activeSlideItem = mru.firstOrNull() ?: pinned.firstOrNull()
        val (visibleWindow, highlightedIdx) = if (orderedMru.isEmpty()) {
            emptyList<SwitcherItemModel>() to -1
        } else if (config.thumbAnchorEnabled) {
            val fullMidPos = (mru.size - 1) / 2
            val windowSize = minOf(MAX_PREVIEW_MRU_WINDOW, orderedMru.size)
            val targetWindowMid = (windowSize - 1) / 2
            val windowStart = (fullMidPos - targetWindowMid).coerceIn(0, orderedMru.size - windowSize)
            val window = java.util.List.copyOf(orderedMru.subList(windowStart, windowStart + windowSize))
            val highlighted = fullMidPos - windowStart
            window to highlighted
        } else if (config.bottomUpOrder) {
            val windowStart = (orderedMru.size - MAX_PREVIEW_MRU_WINDOW).coerceAtLeast(0)
            val window = java.util.List.copyOf(orderedMru.subList(windowStart, orderedMru.size))
            val highlighted = window.lastIndex
            window to highlighted
        } else {
            val windowEnd = minOf(MAX_PREVIEW_MRU_WINDOW, orderedMru.size)
            val window = java.util.List.copyOf(orderedMru.subList(0, windowEnd))
            window to 0
        }

        return LivePreviewState(
            preset = config.slidePreset,
            overlayOpacity = config.overlayOpacity,
            useDynamicAccent = config.dynamicAppAccentEnabled,
            upAction = config.swipeUpAction,
            downAction = config.swipeDownAction,
            closeActionSupported = capability is PrivilegedCapabilityState.ShizukuReady,
            closeCapabilityStatus = capability,
            slidebarBottomUp = config.bottomUpOrder,
            slidebarThumbAnchored = config.thumbAnchorEnabled,
            slidebarHomeVisible = config.slidebarHomeButtonEnabled,
            pinnedPreviewItems = java.util.List.copyOf(pinned),
            orderedSlidebarMruItems = java.util.List.copyOf(orderedMru),
            activeSlidePreviewItem = activeSlideItem,
            visibleSlidebarMruWindow = visibleWindow,
            highlightedVisibleMruIndex = highlightedIdx,
            slideCardScale = config.slideCardScale,
            slideIconScale = config.slideIconScale,
            slideTextScale = config.slideTextScale,
            slidebarWidthScale = config.slidebarWidthScale,
            slidebarMaxHeightFraction = config.slidebarMaxHeightFraction,
            slidebarItemScale = config.slidebarItemScale,
            slidebarTextScale = config.slidebarTextScale,
            swipeUpThresholdDp = config.swipeUpThresholdDp,
            swipeDownThresholdDp = config.swipeDownThresholdDp,
            appLaunchTransitionMode = config.appLaunchTransitionMode,
            diagonalDownAction = config.diagonalDownAction,
            diagonalMinAngleDeg = config.diagonalMinAngleDeg,
            diagonalBackCommitDistanceDp = config.diagonalBackCommitDistanceDp,
            diagonalGestureApplyOnSlidebarEdge = config.diagonalGestureApplyOnSlidebarEdge,
            slidebarOpenDirectlyExpanded = config.slidebarOpenDirectlyExpanded,
        )
    }
}
