package com.switchr.app.trigger

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.HostedAppIdentityResolver
import com.switchr.app.model.WebApkIdentityResolver
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt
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
    val isInPictureInPicture: Boolean = false,
)

data class WindowEnvironmentSnapshot(
    val screenBounds: ScreenRect,
    val density: Float,
    val foregroundAppPackage: String?,
    val isImeVisible: Boolean,
    val imeBounds: ScreenRect?,
    val isFullscreen: Boolean,
    val foregroundUserId: Int = AppProfileKey.PERSONAL_USER_ID,
)

data class ForegroundResolutionResult(
    val packageName: String?,
    val reason: String,
    val matchedWindowKind: WindowKind?,
)

/**
 * Pure JVM analyzer deriving IME bounds, immersive fullscreen state, and safe foreground app package
 * strictly from window metadata without inspecting node trees.
 */
object WindowSnapshotAnalyzer {
    const val TYPE_WINDOW_STATE_CHANGED_EVENT: Int = 0x00000020
    const val TYPE_WINDOWS_CHANGED_EVENT: Int = 0x00400000
    const val SYSTEM_UI_PACKAGE: String = "com.android.systemui"
    const val DEFAULT_OWN_PACKAGE_NAME: String = "com.switchr.app"
    const val MIN_IME_VISIBLE_HEIGHT_DP: Int = 64
    const val MAX_STATUS_BAR_HEIGHT_DP: Int = 72

    const val REASON_ACCEPTED_APP: String = "accepted_app"
    const val REASON_ACCEPTED_HOME: String = "accepted_home"
    const val REASON_DEFERRED_WEBAPK_DISAMBIGUATION: String = "deferred_webapk_disambiguation"
    const val REASON_REJECTED_OWN_MISSING_WINDOW: String = "rejected_own_missing_window"
    const val REASON_REJECTED_UNLAUNCHABLE: String = "rejected_unlaunchable"
    const val REASON_REJECTED_NON_APP: String = "rejected_non_app"
    const val REASON_REJECTED_STALE_MISSING_WINDOW: String = "rejected_stale_missing_window"
    const val REASON_SUPPRESSED_PENDING_LAUNCH_ORIGIN: String = "suppressed_pending_launch_origin"
    const val REASON_RECONCILED_ACTIVE_WINDOW: String = "reconciled_active_window"
    const val REASON_OPTIMISTIC_LAUNCH_COMMIT: String = "optimistic_launch_commit"
    const val REASON_OPTIMISTIC_HOME_COMMIT: String = "optimistic_home_commit"
    const val REASON_IGNORED_SYSTEM_UI: String = "ignored_system_ui"
    const val REASON_IGNORED_NON_APP_WINDOW: String = "ignored_non_app_window"
    const val REASON_IGNORED_EMPTY: String = "ignored_empty"
    const val REASON_IGNORED_EVENT_TYPE: String = "ignored_event_type"

    val DEFAULT_NON_APP_PACKAGES: Set<String> = setOf(SYSTEM_UI_PACKAGE)

    /**
     * Selects the active [WindowKind.APPLICATION] window from [windows] without allocating.
     * Priority 1: active (`isActive == true`) APPLICATION window with highest [ObservedWindow.layer].
     * Priority 2: single inactive APPLICATION window (`count == 1`) during 1-frame overlay close transitions;
     * returns `null` when `>= 2` inactive APPLICATION windows exist (e.g. split-screen) to avoid guessing.
     */
    fun resolveActiveApplicationWindow(windows: List<ObservedWindow>): ObservedWindow? {
        var bestActive: ObservedWindow? = null
        var soleInactive: ObservedWindow? = null
        var appCount = 0
        for (i in 0 until windows.size) {
            val w = windows[i]
            if (w.kind != WindowKind.APPLICATION || w.id < 0 || w.bounds.width <= 0 || w.bounds.height <= 0) {
                continue
            }
            appCount++
            if (w.isActive) {
                if (bestActive == null || w.layer > bestActive.layer) {
                    bestActive = w
                }
            } else if (soleInactive == null) {
                soleInactive = w
            }
        }
        if (bestActive != null) return bestActive
        return if (appCount == 1) soleInactive else null
    }

    private class SplitCandidateWindow(
        val window: ObservedWindow,
        val bounds: ScreenRect,
        val area: Long,
    )

    /**
     * Resolves visible split-screen application window IDs sorted by active/top layer/area while
     * ignoring PiP windows, floating overlays (< 15% of screen area), and stacked full-overlap dialogs.
     */
    fun resolveVisibleSplitScreenWindowIds(
        screenBounds: ScreenRect,
        windows: List<ObservedWindow>,
    ): List<Int> {
        if (screenBounds.width < 2 || screenBounds.height < 2) return emptyList()
        val screenArea = screenBounds.width.toLong() * screenBounds.height.toLong()
        if (screenArea <= 0L) return emptyList()

        val candidates = ArrayList<SplitCandidateWindow>(4)
        for (i in 0 until windows.size) {
            val w = windows[i]
            if (w.kind != WindowKind.APPLICATION || w.isInPictureInPicture || w.id < 0) continue
            val clipped = w.bounds.intersect(screenBounds) ?: continue
            val area = clipped.width.toLong() * clipped.height.toLong()
            if (area * 100L >= screenArea * 15L) {
                candidates += SplitCandidateWindow(window = w, bounds = clipped, area = area)
            }
        }
        if (candidates.size < 2) return emptyList()

        candidates.sortWith(
            compareByDescending<SplitCandidateWindow> { it.window.isActive }
                .thenByDescending { it.window.layer }
                .thenByDescending { it.area },
        )

        val participatingIds = ArrayList<Int>(candidates.size)
        val seenIds = HashSet<Int>(candidates.size)
        for (i in 0 until candidates.size) {
            val a = candidates[i]
            var hasSplitPartner = false
            for (j in 0 until candidates.size) {
                if (i == j) continue
                val b = candidates[j]
                val overlap = a.bounds.intersect(b.bounds)
                val overlapArea = if (overlap != null) {
                    overlap.width.toLong() * overlap.height.toLong()
                } else {
                    0L
                }
                val smallerArea = minOf(a.area, b.area)
                if (overlapArea * 2L < smallerArea) {
                    hasSplitPartner = true
                    break
                }
            }
            if (hasSplitPartner && seenIds.add(a.window.id)) {
                participatingIds += a.window.id
            }
        }
        return if (participatingIds.size >= 2) {
            Collections.unmodifiableList(participatingIds)
        } else {
            emptyList()
        }
    }

    /**
     * Detects active split-screen multi-window from window metadata while ignoring PiP windows
     * and small floating overlays (< 15% of screen area) as well as stacked full-overlap dialogs.
     */
    fun isSplitScreenMultiWindowActive(
        screenBounds: ScreenRect,
        windows: List<ObservedWindow>,
    ): Boolean = resolveVisibleSplitScreenWindowIds(screenBounds, windows).size >= 2

    fun analyze(
        screenBounds: ScreenRect,
        density: Float,
        foregroundAppPackage: String?,
        windows: List<ObservedWindow>,
        statusBarInsetVisible: Boolean? = null,
        foregroundUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): WindowEnvironmentSnapshot {
        if (screenBounds.width < 2 || screenBounds.height < 1 || !density.isFinite() || density <= 0f) {
            return WindowEnvironmentSnapshot(
                screenBounds = screenBounds,
                density = density,
                foregroundAppPackage = foregroundAppPackage,
                isImeVisible = false,
                imeBounds = null,
                isFullscreen = false,
                foregroundUserId = foregroundUserId.coerceAtLeast(AppProfileKey.PERSONAL_USER_ID),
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
            foregroundUserId = foregroundUserId.coerceAtLeast(AppProfileKey.PERSONAL_USER_ID),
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
        ownPackageName: String = DEFAULT_OWN_PACKAGE_NAME,
        knownValidForegroundPackages: Set<String>? = null,
        homePackages: Set<String> = emptySet(),
        windowHistory: WindowHistoryLookup? = null,
        pendingLaunchTargetPackage: String? = null,
    ): String? = resolveForegroundAppPackageDetailed(
        currentForegroundPackage = currentForegroundPackage,
        eventType = eventType,
        eventWindowId = eventWindowId,
        eventPackageName = eventPackageName,
        windows = windows,
        knownNonAppPackages = knownNonAppPackages,
        ownPackageName = ownPackageName,
        knownValidForegroundPackages = knownValidForegroundPackages,
        homePackages = homePackages,
        windowHistory = windowHistory,
        pendingLaunchTargetPackage = pendingLaunchTargetPackage,
    ).packageName

    fun resolveForegroundAppPackageDetailed(
        currentForegroundPackage: String?,
        eventType: Int,
        eventWindowId: Int,
        eventPackageName: String?,
        windows: List<ObservedWindow>,
        knownNonAppPackages: Set<String> = DEFAULT_NON_APP_PACKAGES,
        ownPackageName: String = DEFAULT_OWN_PACKAGE_NAME,
        knownValidForegroundPackages: Set<String>? = null,
        homePackages: Set<String> = emptySet(),
        windowHistory: WindowHistoryLookup? = null,
        pendingLaunchTargetPackage: String? = null,
    ): ForegroundResolutionResult {
        if (eventType != TYPE_WINDOW_STATE_CHANGED_EVENT) {
            return ForegroundResolutionResult(
                packageName = currentForegroundPackage,
                reason = REASON_IGNORED_EVENT_TYPE,
                matchedWindowKind = null,
            )
        }

        val pkg = eventPackageName?.trim().orEmpty()
        if (pkg.isEmpty()) {
            return ForegroundResolutionResult(
                packageName = currentForegroundPackage,
                reason = REASON_IGNORED_EMPTY,
                matchedWindowKind = null,
            )
        }
        if (pkg == SYSTEM_UI_PACKAGE) {
            return ForegroundResolutionResult(
                packageName = currentForegroundPackage,
                reason = REASON_IGNORED_SYSTEM_UI,
                matchedWindowKind = null,
            )
        }

        var matchingWindow: ObservedWindow? = null
        if (eventWindowId >= 0) {
            for (i in 0 until windows.size) {
                val candidate = windows[i]
                if (candidate.id == eventWindowId) {
                    matchingWindow = candidate
                    break
                }
            }
        }

        if (matchingWindow != null) {
            return if (matchingWindow.kind == WindowKind.APPLICATION) {
                val reason = if (pkg in homePackages) REASON_ACCEPTED_HOME else REASON_ACCEPTED_APP
                ForegroundResolutionResult(
                    packageName = pkg,
                    reason = reason,
                    matchedWindowKind = matchingWindow.kind,
                )
            } else {
                ForegroundResolutionResult(
                    packageName = currentForegroundPackage,
                    reason = REASON_IGNORED_NON_APP_WINDOW,
                    matchedWindowKind = matchingWindow.kind,
                )
            }
        }

        val normalizedOwn = ownPackageName.trim()
        if (normalizedOwn.isNotEmpty() && pkg == normalizedOwn) {
            return ForegroundResolutionResult(
                packageName = currentForegroundPackage,
                reason = REASON_REJECTED_OWN_MISSING_WINDOW,
                matchedWindowKind = null,
            )
        }
        if (pkg in knownNonAppPackages) {
            return ForegroundResolutionResult(
                packageName = currentForegroundPackage,
                reason = REASON_REJECTED_NON_APP,
                matchedWindowKind = null,
            )
        }
        if (knownValidForegroundPackages != null && pkg !in knownValidForegroundPackages) {
            return ForegroundResolutionResult(
                packageName = currentForegroundPackage,
                reason = REASON_REJECTED_UNLAUNCHABLE,
                matchedWindowKind = null,
            )
        }

        val pendingTarget = pendingLaunchTargetPackage?.trim()?.takeIf { it.isNotEmpty() }
        if (pkg != pendingTarget) {
            val seenBeforeAsApp = eventWindowId >= 0 &&
                windows.isNotEmpty() &&
                windowHistory?.wasPreviouslySeenAsApplicationWindow(eventWindowId) == true

            val isWindowlessTrampolineLaunch = eventWindowId < 0 &&
                (HostedAppIdentityResolver.isKnownStubPackage(pkg) ||
                    WebApkIdentityResolver.isWebApkPackage(pkg))

            val staleByActiveOtherWindow = if (!seenBeforeAsApp && !isWindowlessTrampolineLaunch) {
                val currentFgNorm = currentForegroundPackage?.trim().orEmpty()
                val activeAppWin = resolveActiveApplicationWindow(windows)
                val activeMappedPkg = activeAppWin?.let { windowHistory?.packageForApplicationWindow(it.id) }
                activeAppWin != null &&
                    activeMappedPkg != null &&
                    activeMappedPkg != pkg &&
                    currentFgNorm.isNotEmpty() &&
                    currentFgNorm != normalizedOwn &&
                    currentFgNorm !in homePackages &&
                    (eventWindowId < 0 || eventWindowId < activeAppWin.id)
            } else {
                false
            }

            if (seenBeforeAsApp || staleByActiveOtherWindow) {
                return ForegroundResolutionResult(
                    packageName = currentForegroundPackage,
                    reason = REASON_REJECTED_STALE_MISSING_WINDOW,
                    matchedWindowKind = null,
                )
            }
        }

        val reason = if (pkg in homePackages) REASON_ACCEPTED_HOME else REASON_ACCEPTED_APP
        return ForegroundResolutionResult(
            packageName = pkg,
            reason = reason,
            matchedWindowKind = null,
        )
    }
}

interface WindowHistoryLookup {
    fun wasPreviouslySeenAsApplicationWindow(windowId: Int): Boolean

    fun packageForApplicationWindow(windowId: Int): String?

    fun userIdForApplicationWindow(windowId: Int): Int = AppProfileKey.PERSONAL_USER_ID
}

/**
 * Bounded in-RAM LRU tracker mapping Accessibility window IDs to packages using primitive arrays
 * (zero Integer boxing, zero disk writes, zero allocations on lookups).
 */
class WindowPackageTracker(
    private val maxTrackedPackages: Int = DEFAULT_MAX_TRACKED_PACKAGES,
    private val maxSeenAppWindowIds: Int = DEFAULT_MAX_SEEN_APP_WINDOW_IDS,
) : WindowHistoryLookup {
    init {
        require(maxTrackedPackages in 1..MAX_ALLOWED_TRACKED_PACKAGES) {
            "maxTrackedPackages ($maxTrackedPackages) must be in 1..$MAX_ALLOWED_TRACKED_PACKAGES"
        }
        require(maxSeenAppWindowIds in 1..MAX_ALLOWED_SEEN_APP_WINDOW_IDS) {
            "maxSeenAppWindowIds ($maxSeenAppWindowIds) must be in 1..$MAX_ALLOWED_SEEN_APP_WINDOW_IDS"
        }
    }

    private val lock = Any()
    private val pkgIds = IntArray(maxTrackedPackages)
    private val pkgNames = arrayOfNulls<String>(maxTrackedPackages)
    private val pkgUserIds = IntArray(maxTrackedPackages)
    private val pkgTicks = LongArray(maxTrackedPackages)
    private var pkgCount: Int = 0

    private val seenIds = IntArray(maxSeenAppWindowIds)
    private val seenTicks = LongArray(maxSeenAppWindowIds)
    private var seenCount: Int = 0
    private var tickCounter: Long = 0L

    fun observeWindowsSnapshot(windows: List<ObservedWindow>) {
        synchronized(lock) {
            for (i in 0 until windows.size) {
                val w = windows[i]
                if (w.id < 0) continue
                if (w.kind == WindowKind.APPLICATION) {
                    touchSeenLocked(w.id)
                } else {
                    removeWindowIdLocked(w.id)
                }
            }
        }
    }

    fun recordApplicationWindow(
        windowId: Int,
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) {
        if (windowId < 0 || userId < 0) return
        val pkg = packageName.trim()
        if (pkg.isEmpty() || pkg == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE) return
        synchronized(lock) {
            putPackageLocked(windowId, pkg, userId)
        }
    }

    fun recordPackageIfUnmapped(
        windowId: Int,
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) {
        if (windowId < 0 || userId < 0) return
        val pkg = packageName.trim()
        if (pkg.isEmpty() || pkg == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE) return
        synchronized(lock) {
            for (i in 0 until pkgCount) {
                if (pkgIds[i] == windowId) return
            }
            putPackageLocked(windowId, pkg, userId)
        }
    }

    fun removePackage(packageName: String) {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return
        synchronized(lock) {
            var i = 0
            while (i < pkgCount) {
                if (pkgNames[i] == pkg) {
                    val last = pkgCount - 1
                    pkgIds[i] = pkgIds[last]
                    pkgNames[i] = pkgNames[last]
                    pkgUserIds[i] = pkgUserIds[last]
                    pkgTicks[i] = pkgTicks[last]
                    pkgNames[last] = null
                    pkgUserIds[last] = 0
                    pkgCount = last
                } else {
                    i++
                }
            }
        }
    }

    fun removeApp(packageName: String, userId: Int) {
        if (userId < 0) return
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return
        synchronized(lock) {
            var i = 0
            while (i < pkgCount) {
                if (pkgNames[i] == pkg && pkgUserIds[i] == userId) {
                    val last = pkgCount - 1
                    pkgIds[i] = pkgIds[last]
                    pkgNames[i] = pkgNames[last]
                    pkgUserIds[i] = pkgUserIds[last]
                    pkgTicks[i] = pkgTicks[last]
                    pkgNames[last] = null
                    pkgUserIds[last] = 0
                    pkgCount = last
                } else {
                    i++
                }
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            pkgIds.fill(0)
            pkgNames.fill(null)
            pkgUserIds.fill(0)
            pkgTicks.fill(0L)
            pkgCount = 0
            seenIds.fill(0)
            seenTicks.fill(0L)
            seenCount = 0
            tickCounter = 0L
        }
    }

    override fun wasPreviouslySeenAsApplicationWindow(windowId: Int): Boolean {
        if (windowId < 0) return false
        synchronized(lock) {
            for (i in 0 until seenCount) {
                if (seenIds[i] == windowId) return true
            }
            return false
        }
    }

    override fun packageForApplicationWindow(windowId: Int): String? {
        if (windowId < 0) return null
        synchronized(lock) {
            for (i in 0 until pkgCount) {
                if (pkgIds[i] == windowId) return pkgNames[i]
            }
            return null
        }
    }

    override fun userIdForApplicationWindow(windowId: Int): Int {
        if (windowId < 0) return AppProfileKey.PERSONAL_USER_ID
        synchronized(lock) {
            for (i in 0 until pkgCount) {
                if (pkgIds[i] == windowId) return pkgUserIds[i]
            }
            return AppProfileKey.PERSONAL_USER_ID
        }
    }

    fun appForApplicationWindow(windowId: Int): AppProfileKey? {
        if (windowId < 0) return null
        synchronized(lock) {
            for (i in 0 until pkgCount) {
                if (pkgIds[i] == windowId) {
                    val pkg = pkgNames[i]?.trim()?.takeIf {
                        it.isNotEmpty() && !it.contains('@') && it.none(Char::isWhitespace)
                    } ?: return null
                    val uid = pkgUserIds[i]
                    if (uid < 0) return null
                    return AppProfileKey(pkg, uid)
                }
            }
            return null
        }
    }

    private fun touchSeenLocked(windowId: Int) {
        val tick = ++tickCounter
        for (i in 0 until seenCount) {
            if (seenIds[i] == windowId) {
                seenTicks[i] = tick
                return
            }
        }
        if (seenCount < maxSeenAppWindowIds) {
            seenIds[seenCount] = windowId
            seenTicks[seenCount] = tick
            seenCount++
            return
        }
        var minIdx = 0
        var minTick = seenTicks[0]
        for (i in 1 until seenCount) {
            if (seenTicks[i] < minTick) {
                minTick = seenTicks[i]
                minIdx = i
            }
        }
        seenIds[minIdx] = windowId
        seenTicks[minIdx] = tick
    }

    private fun putPackageLocked(windowId: Int, pkg: String, userId: Int) {
        touchSeenLocked(windowId)
        val tick = ++tickCounter
        for (i in 0 until pkgCount) {
            if (pkgIds[i] == windowId) {
                pkgNames[i] = pkg
                pkgUserIds[i] = userId
                pkgTicks[i] = tick
                return
            }
        }
        if (pkgCount < maxTrackedPackages) {
            pkgIds[pkgCount] = windowId
            pkgNames[pkgCount] = pkg
            pkgUserIds[pkgCount] = userId
            pkgTicks[pkgCount] = tick
            pkgCount++
            return
        }
        var minIdx = 0
        var minTick = pkgTicks[0]
        for (i in 1 until pkgCount) {
            if (pkgTicks[i] < minTick) {
                minTick = pkgTicks[i]
                minIdx = i
            }
        }
        pkgIds[minIdx] = windowId
        pkgNames[minIdx] = pkg
        pkgUserIds[minIdx] = userId
        pkgTicks[minIdx] = tick
    }

    fun clearPackageForWindow(windowId: Int) {
        if (windowId < 0) return
        synchronized(lock) {
            for (i in 0 until pkgCount) {
                if (pkgIds[i] == windowId) {
                    val last = pkgCount - 1
                    pkgIds[i] = pkgIds[last]
                    pkgNames[i] = pkgNames[last]
                    pkgUserIds[i] = pkgUserIds[last]
                    pkgTicks[i] = pkgTicks[last]
                    pkgNames[last] = null
                    pkgUserIds[last] = 0
                    pkgCount = last
                    return
                }
            }
        }
    }

    private fun removeWindowIdLocked(windowId: Int) {
        for (i in 0 until pkgCount) {
            if (pkgIds[i] == windowId) {
                val last = pkgCount - 1
                pkgIds[i] = pkgIds[last]
                pkgNames[i] = pkgNames[last]
                pkgUserIds[i] = pkgUserIds[last]
                pkgTicks[i] = pkgTicks[last]
                pkgNames[last] = null
                pkgUserIds[last] = 0
                pkgCount = last
                break
            }
        }
        for (i in 0 until seenCount) {
            if (seenIds[i] == windowId) {
                val last = seenCount - 1
                seenIds[i] = seenIds[last]
                seenTicks[i] = seenTicks[last]
                seenCount = last
                break
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_TRACKED_PACKAGES: Int = 32
        const val DEFAULT_MAX_SEEN_APP_WINDOW_IDS: Int = 64
        private const val MAX_ALLOWED_TRACKED_PACKAGES: Int = 128
        private const val MAX_ALLOWED_SEEN_APP_WINDOW_IDS: Int = 256
    }
}

class PendingLaunchState(
    val targetPackage: String,
    val originPackage: String?,
    private val preLaunchAppWindowIds: IntArray = EMPTY_INT_ARRAY,
    val launchedAtUptimeMs: Long,
    val allowUnmappedWindowAutoBind: Boolean = true,
    val targetUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    val secondaryTargetUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    val originUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    val primaryTargetPackage: String = targetPackage,
    val primaryTargetUserId: Int = targetUserId,
) {
    fun isActiveAt(
        nowUptimeMs: Long,
        ttlMs: Long = ForegroundResolutionCoordinator.DEFAULT_PENDING_LAUNCH_TTL_MS,
    ): Boolean = ttlMs > 0L &&
        nowUptimeMs >= launchedAtUptimeMs &&
        (nowUptimeMs - launchedAtUptimeMs) < ttlMs

    fun wasPreLaunchWindow(windowId: Int): Boolean {
        if (windowId < 0) return false
        for (i in preLaunchAppWindowIds.indices) {
            if (preLaunchAppWindowIds[i] == windowId) return true
        }
        return false
    }

    companion object {
        private val EMPTY_INT_ARRAY = IntArray(0)
    }
}

private class PendingStartingWindowBind(
    val packageName: String,
    val userId: Int,
    private val preExistingAppWindowIds: IntArray,
    private val recordedAtUptimeMs: Long,
    private val ttlMs: Long,
) {
    fun isActiveAt(nowUptimeMs: Long): Boolean =
        ttlMs > 0L && nowUptimeMs >= recordedAtUptimeMs && (nowUptimeMs - recordedAtUptimeMs) < ttlMs

    fun wasPreExistingWindow(windowId: Int): Boolean {
        if (windowId < 0) return false
        for (i in preExistingAppWindowIds.indices) {
            if (preExistingAppWindowIds[i] == windowId) return true
        }
        return false
    }

    fun withUserId(newUserId: Int): PendingStartingWindowBind = PendingStartingWindowBind(
        packageName = packageName,
        userId = newUserId,
        preExistingAppWindowIds = preExistingAppWindowIds,
        recordedAtUptimeMs = recordedAtUptimeMs,
        ttlMs = ttlMs,
    )
}

private class PendingDualProfileChain(
    val chainId: Long,
    val packageName: String,
    val secondaryUserId: Int,
    val provisionalUserId: Int,
    var targetWindowId: Int,
    var activeEpoch: Long,
    var wasStartingWindow: Boolean,
    val startedAtUptimeMs: Long,
    val startedAtWallEpochMs: Long,
    var lastObservedAtUptimeMs: Long,
    var taintedByLaterSamePkgProvenLaunch: Boolean = false,
)

private class PendingHomeTransition(
    val originPackage: String?,
    val originUserId: Int,
    private val preHomeAppWindowIds: IntArray,
    private val confirmedAtUptimeMs: Long,
) {
    fun isActiveAt(nowUptimeMs: Long, ttlMs: Long): Boolean =
        ttlMs > 0L && nowUptimeMs >= confirmedAtUptimeMs && (nowUptimeMs - confirmedAtUptimeMs) < ttlMs

    fun wasPreHomeWindow(windowId: Int): Boolean {
        if (windowId < 0) return false
        for (i in preHomeAppWindowIds.indices) {
            if (preHomeAppWindowIds[i] == windowId) return true
        }
        return false
    }
}

data class ForegroundCoordinatorState(
    val currentForegroundPackage: String? = null,
    val tier1UpdatedAtUptimeMs: Long = 0L,
    val pendingLaunch: PendingLaunchState? = null,
    val isConfirmedHomeWithoutPackage: Boolean = false,
    val currentForegroundUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    val pendingDeferredWebApkWindowId: Int = -1,
    val activeUnresolvedWebApkHostWindowId: Int = -1,
) {
    val currentForegroundApp: AppProfileKey? =
        currentForegroundPackage
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains('@') && it.none(Char::isWhitespace) && currentForegroundUserId >= 0 }
            ?.let { AppProfileKey(it, currentForegroundUserId) }
}

data class ForegroundWinEventOutcome(
    val packageName: String?,
    val prevForeground: String?,
    val reason: String,
    val matchedWindowKind: WindowKind?,
    val shouldPropagateToMru: Boolean,
    val shouldNotifyHomeState: Boolean,
    val enteredOwnOrHome: Boolean,
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
    val prevUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    val requiresAsyncWebApkRefresh: Boolean = false,
    val shouldClearExternalForegroundInMru: Boolean = false,
    val deferredWebApkWindowId: Int = -1,
    val deferredWebApkEpoch: Long = 0L,
    val requiresDualProfileDisambiguation: Boolean = false,
    val dualProfileSecondaryUserId: Int = -1,
    val dualProfileTargetWindowId: Int = -1,
    val dualProfileEpoch: Long = 0L,
    val dualProfileChainId: Long = 0L,
    val isDualProfileStartingWindow: Boolean = false,
    val dualProfileTransitionStartedEpochMs: Long = 0L,
) {
    val foregroundApp: AppProfileKey? =
        packageName
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains('@') && it.none(Char::isWhitespace) && userId >= 0 }
            ?.let { AppProfileKey(it, userId) }
}

data class ForegroundReconcileOutcome(
    val windowId: Int,
    val prevForeground: String?,
    val nextForeground: String,
    val enteredOwnOrHome: Boolean,
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
    val prevUserId: Int = AppProfileKey.PERSONAL_USER_ID,
)

data class ForegroundLaunchConfirmOutcome(
    val prevForeground: String?,
    val effectiveTarget: String,
    val mruPrimaryPackage: String?,
    val mruSecondaryPackage: String?,
    val confirmedAtUptimeMs: Long,
    val effectiveTargetUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    val mruPrimaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    val mruSecondaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
)

data class ForegroundHomeConfirmOutcome(
    val prevForeground: String?,
    val resolvedHomePackage: String?,
    val confirmedAtUptimeMs: Long,
    val prevUserId: Int = AppProfileKey.PERSONAL_USER_ID,
)

data class PrivilegedTopTaskOutcome(
    val deferredResolvedApp: AppProfileKey? = null,
    val correctedWorkProfileApp: AppProfileKey? = null,
    val correctedPreviousUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    val correctedChainId: Long = 0L,
    val confirmedChainId: Long = 0L,
    val confirmedResolvedUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    val targetWindowIsActive: Boolean = true,
)

data class DualProfileResolutionOutcome(
    val correctedApp: AppProfileKey? = null,
    val previousUserId: Int,
    val resolvedUserId: Int,
    val chainId: Long,
    val confirmedChainId: Long = 0L,
    val targetWindowIsActive: Boolean = true,
)

/**
 * Pure JVM session-scoped foreground state coordinator unifying Layer 1 (windowId tracker),
 * Layer 2 (optimistic post-launch confirmation), and Layer 3 (stale missing-window filter)
 * under an immutable @Volatile snapshot with zero nested locks.
 */
class ForegroundResolutionCoordinator(
    private val windowTracker: WindowPackageTracker = WindowPackageTracker(),
    private val pendingLaunchTtlMs: Long = DEFAULT_PENDING_LAUNCH_TTL_MS,
    private val startingWindowBindTtlMs: Long = DEFAULT_STARTING_WINDOW_BIND_TTL_MS,
    private val webApkHintTtlMs: Long = DEFAULT_WEBAPK_HINT_TTL_MS,
    private val shizukuFreshTtlMs: Long = DEFAULT_SHIZUKU_FRESH_TTL_MS,
    private val hostedAppHintTtlMs: Long = DEFAULT_HOSTED_APP_HINT_TTL_MS,
    private val dualProfilePendingTtlMs: Long = DEFAULT_DUAL_PROFILE_PENDING_TTL_MS,
) {
    private val stateLock = Any()

    private var currentForegroundPackage: String? = null
    private var currentForegroundUserId: Int = AppProfileKey.PERSONAL_USER_ID
    private var tier1UpdatedAtUptimeMs: Long = 0L
    private var pendingLaunch: PendingLaunchState? = null
    private var pendingStartingWindowBind: PendingStartingWindowBind? = null
    private var pendingHomeTransition: PendingHomeTransition? = null
    private var isConfirmedHomeWithoutPackage: Boolean = false

    private var deferredWebApkPending: Boolean = false
    private var deferredWebApkWindowId: Int = -1
    private var deferredWebApkAtUptimeMs: Long = 0L
    private var deferredWebApkEpochCounter: Long = 0L
    private var activeDeferredWebApkEpoch: Long = 0L
    private val unresolvedWebApkHostWinIds = IntArray(MAX_UNRESOLVED_WEBAPK_HOST_WINDOWS)
    private val unresolvedWebApkHostWinTicks = LongArray(MAX_UNRESOLVED_WEBAPK_HOST_WINDOWS)
    private var unresolvedWebApkHostWinCount: Int = 0
    private var unresolvedWebApkHostTickCounter: Long = 0L
    private var lastObservedActiveAppWindowId: Int = -1
    private var lastObservedWebApkTrampoline: AppProfileKey? = null
    private var lastObservedWebApkTrampolineAtUptimeMs: Long = 0L

    private var lastObservedHostedTrampoline: AppProfileKey? = null
    private var lastObservedHostedTrampolineAtUptimeMs: Long = 0L

    private var shizukuTopTaskPackage: String? = null
    private var shizukuTopTaskUserId: Int = AppProfileKey.PERSONAL_USER_ID
    private var shizukuTopTaskVisible: Boolean = false
    private var shizukuTopTaskIsWebApkHost: Boolean = false
    private var shizukuTopTaskIsHostedStub: Boolean = false
    private var shizukuTopTaskIsExplicitHostOwn: Boolean = false
    private var shizukuTopTaskUpdatedAtUptimeMs: Long = 0L

    private val pendingDualProfileChains = ArrayList<PendingDualProfileChain>(MAX_PENDING_DUAL_PROFILE_CHAINS)

    @Volatile
    var state: ForegroundCoordinatorState = ForegroundCoordinatorState()
        private set

    fun peekLatestTrackedWindowPackage(windowId: Int): String? =
        windowTracker.packageForApplicationWindow(windowId)

    fun peekTrackedWindowApp(windowId: Int): AppProfileKey? =
        windowTracker.appForApplicationWindow(windowId)

    fun isUnresolvedWebApkHostWindow(windowId: Int): Boolean {
        if (windowId < 0) return false
        synchronized(stateLock) {
            return isUnresolvedWebApkHostWindowLocked(windowId)
        }
    }

    fun isShizukuWebApkHostActive(): Boolean = synchronized(stateLock) {
        shizukuTopTaskVisible && shizukuTopTaskIsWebApkHost
    }

    fun isShizukuHostedStubActive(): Boolean = synchronized(stateLock) {
        shizukuTopTaskVisible && shizukuTopTaskIsHostedStub
    }

    fun isShizukuExplicitHostOwnActive(): Boolean = synchronized(stateLock) {
        shizukuTopTaskVisible && shizukuTopTaskIsExplicitHostOwn
    }

    fun isDualProfileEpochActive(expectedEpoch: Long): Boolean {
        if (expectedEpoch <= 0L) return false
        synchronized(stateLock) {
            for (i in 0 until pendingDualProfileChains.size) {
                if (pendingDualProfileChains[i].activeEpoch == expectedEpoch) return true
            }
            return false
        }
    }

    fun hasOtherWindowMappedToApp(
        excludeWindowId: Int,
        packageName: String,
        userId: Int,
        windows: List<ObservedWindow>,
    ): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty() || userId < 0) return false
        synchronized(stateLock) {
            return hasOtherWindowMappedToAppLocked(excludeWindowId, pkg, userId, windows)
        }
    }

    fun onWindowStateChanged(
        eventType: Int,
        eventWindowId: Int,
        eventPackageName: String?,
        windows: List<ObservedWindow>,
        knownNonAppPackages: Set<String>,
        ownPackageName: String,
        knownValidForegroundPackages: Set<String>?,
        homePackages: Set<String>,
        nowUptimeMs: Long,
        eventClassName: String? = null,
        eventUserId: Int? = null,
        uniqueProfileUserIdResolver: ((String) -> Int?)? = null,
        uniqueInstalledWebApkResolver: (() -> AppProfileKey?)? = null,
        knownValidForegroundApps: Set<AppProfileKey>? = null,
        dualSecondaryProfileUserIdResolver: ((String) -> Int?)? = null,
        wallClockEpochMs: Long = 0L,
        allowPrivilegedMultiSecondaryChain: Boolean = true,
    ): ForegroundWinEventOutcome {
        val safeNow = nowUptimeMs.coerceAtLeast(0L)
        synchronized(stateLock) {
            windowTracker.observeWindowsSnapshot(windows)
            val staleDirty = expireStaleStateLocked(safeNow)
            prunePendingDualProfileChainsLocked(windows, safeNow)
            val pruneDirty = observeAndPruneUnresolvedWebApkHostWindowsLocked(windows, safeNow)
            val stateDirty = staleDirty || pruneDirty
            val activePending = pendingLaunch

            val prevFg = currentForegroundPackage
            val prevUid = currentForegroundUserId
            val eventPkgTrimmed = eventPackageName?.trim().orEmpty()
            val allowChromeForWebApk = knownValidForegroundPackages != null &&
                eventPkgTrimmed == WebApkIdentityResolver.CHROME_PACKAGE &&
                eventPkgTrimmed !in knownValidForegroundPackages &&
                knownValidForegroundPackages.any { WebApkIdentityResolver.isWebApkPackage(it) } &&
                (WebApkIdentityResolver.isWebApkHostActivityClass(eventClassName) ||
                    (!WebApkIdentityResolver.isBrowserOrCustomTabActivityClass(eventClassName) &&
                        isChromeWebApkDialogContextLocked(eventWindowId, safeNow, windows)))
            val allowHostForHostedStub = knownValidForegroundPackages != null &&
                HostedAppIdentityResolver.isKnownHostPackage(eventPkgTrimmed) &&
                eventPkgTrimmed !in knownValidForegroundPackages &&
                (
                    knownValidForegroundApps?.any {
                        HostedAppIdentityResolver.isStubHostedBy(it.packageName, eventPkgTrimmed)
                    } ?: knownValidForegroundPackages.any {
                        HostedAppIdentityResolver.isStubHostedBy(it, eventPkgTrimmed)
                    }
                ) &&
                isHostedContextForAnalyzerLocked(
                    hostPkg = eventPkgTrimmed,
                    eventClassName = eventClassName,
                    eventWindowId = eventWindowId,
                    activePending = activePending,
                    nowUptimeMs = safeNow,
                )
            val validPackageSetForAnalyzer = if (allowChromeForWebApk || allowHostForHostedStub) {
                knownValidForegroundPackages!! + eventPkgTrimmed
            } else {
                knownValidForegroundPackages
            }
            val effectivePendingAnalyzerPackage = if (
                activePending != null &&
                (eventWindowId < 0 || !activePending.wasPreLaunchWindow(eventWindowId)) &&
                (
                    (HostedAppIdentityResolver.isStubHostedBy(activePending.targetPackage, eventPkgTrimmed) &&
                        !HostedAppIdentityResolver.isExplicitHostOwnActivityClass(eventPkgTrimmed, eventClassName)) ||
                        (WebApkIdentityResolver.isWebApkPackage(activePending.targetPackage) &&
                            eventPkgTrimmed == WebApkIdentityResolver.CHROME_PACKAGE &&
                            !WebApkIdentityResolver.isBrowserOrCustomTabActivityClass(eventClassName))
                )
            ) {
                eventPkgTrimmed
            } else {
                activePending?.targetPackage
            }

            val resolution = WindowSnapshotAnalyzer.resolveForegroundAppPackageDetailed(
                currentForegroundPackage = prevFg,
                eventType = eventType,
                eventWindowId = eventWindowId,
                eventPackageName = eventPackageName,
                windows = windows,
                knownNonAppPackages = knownNonAppPackages,
                ownPackageName = ownPackageName,
                knownValidForegroundPackages = validPackageSetForAnalyzer,
                homePackages = homePackages,
                windowHistory = windowTracker,
                pendingLaunchTargetPackage = effectivePendingAnalyzerPackage,
            )

            if (resolution.reason == WindowSnapshotAnalyzer.REASON_ACCEPTED_APP ||
                resolution.reason == WindowSnapshotAnalyzer.REASON_ACCEPTED_HOME
            ) {
                val candidatePkg = resolution.packageName
                val normalizedOwn = ownPackageName.trim()
                val explicitUserId = eventUserId?.takeIf { it >= 0 }
                val isOwnOrHome = candidatePkg != null &&
                    (candidatePkg == normalizedOwn || candidatePkg in homePackages)

                val resolvedPkg: String?
                val resolvedUid: Int
                val recordToTracker: Boolean
                val allowStartingWindowBind: Boolean
                var clearHostedTrampolineIfNotSuppressed = false
                val preEventMappedPkg = if (eventWindowId >= 0) {
                    windowTracker.packageForApplicationWindow(eventWindowId)
                } else {
                    null
                }
                val isStartingWin = isLikelyStartingOrContainerWindowEvent(eventClassName)

                if (candidatePkg == null || isOwnOrHome) {
                    deferredWebApkPending = false
                    deferredWebApkWindowId = -1
                    activeDeferredWebApkEpoch = 0L
                    lastObservedWebApkTrampoline = null
                    lastObservedHostedTrampoline = null
                    resolvedPkg = candidatePkg
                    resolvedUid = AppProfileKey.PERSONAL_USER_ID
                    recordToTracker = resolution.matchedWindowKind == WindowKind.APPLICATION &&
                        eventWindowId >= 0 &&
                        candidatePkg != null
                    allowStartingWindowBind = candidatePkg != null
                } else if (WebApkIdentityResolver.isWebApkPackage(candidatePkg)) {
                    lastObservedHostedTrampoline = null
                    resolvedPkg = candidatePkg
                    resolvedUid = explicitUserId ?: resolveUserIdLocked(
                        resolvedPkg = candidatePkg,
                        activePending = activePending,
                        eventWindowId = eventWindowId,
                        uniqueProfileUserIdResolver = uniqueProfileUserIdResolver,
                        nowUptimeMs = safeNow,
                        knownValidForegroundApps = knownValidForegroundApps,
                        windows = windows,
                        matchedWindowKind = resolution.matchedWindowKind,
                        eventClassName = eventClassName,
                        isMultiProfile = false,
                    )
                    if (!candidatePkg.contains('@') && candidatePkg.none(Char::isWhitespace)) {
                        lastObservedWebApkTrampoline = AppProfileKey(candidatePkg, resolvedUid)
                        lastObservedWebApkTrampolineAtUptimeMs = safeNow
                    }
                    if (deferredWebApkPending && deferredWebApkWindowId == eventWindowId) {
                        deferredWebApkPending = false
                        deferredWebApkWindowId = -1
                        activeDeferredWebApkEpoch = 0L
                    }
                    recordToTracker = resolution.matchedWindowKind == WindowKind.APPLICATION && eventWindowId >= 0
                    allowStartingWindowBind = true
                } else if (WebApkIdentityResolver.isWebApkHostActivityClass(eventClassName)) {
                    lastObservedHostedTrampoline = null
                    val disambiguated = resolveWebApkFromHintsLocked(
                        activePending = activePending,
                        eventWindowId = eventWindowId,
                        nowUptimeMs = safeNow,
                        uniqueInstalledWebApkResolver = uniqueInstalledWebApkResolver,
                        windows = windows,
                    )
                    if (disambiguated == null) {
                        return deferUnresolvedWebApkLocked(
                            targetHostWinId = eventWindowId,
                            eventWindowId = eventWindowId,
                            windows = windows,
                            homePackages = homePackages,
                            prevFg = prevFg,
                            prevUid = prevUid,
                            matchedWindowKind = resolution.matchedWindowKind,
                            safeNow = safeNow,
                        )
                    }
                    if (eventWindowId >= 0) {
                        unmarkUnresolvedWebApkHostWindowLocked(eventWindowId)
                    }
                    deferredWebApkPending = false
                    deferredWebApkWindowId = -1
                    activeDeferredWebApkEpoch = 0L
                    resolvedPkg = disambiguated.packageName
                    resolvedUid = disambiguated.userId
                    recordToTracker = resolution.matchedWindowKind == WindowKind.APPLICATION && eventWindowId >= 0
                    if (recordToTracker) {
                        lastObservedWebApkTrampoline = null
                    }
                    allowStartingWindowBind = true
                } else if (candidatePkg == WebApkIdentityResolver.CHROME_PACKAGE &&
                    !WebApkIdentityResolver.isBrowserOrCustomTabActivityClass(eventClassName)
                ) {
                    lastObservedHostedTrampoline = null
                    val mappedWindowWebApk = if (eventWindowId >= 0) {
                        windowTracker.packageForApplicationWindow(eventWindowId)
                            ?.takeIf { WebApkIdentityResolver.isWebApkPackage(it) }
                    } else {
                        null
                    }
                    val unresolvedHostWinId = resolveUnresolvedWebApkHostWindowForEventLocked(
                        eventWindowId = eventWindowId,
                        matchedWindowKind = resolution.matchedWindowKind,
                        windows = windows,
                    )
                    if (mappedWindowWebApk != null) {
                        resolvedPkg = mappedWindowWebApk
                        resolvedUid = windowTracker.userIdForApplicationWindow(eventWindowId)
                        recordToTracker = false
                        allowStartingWindowBind = false
                    } else if (unresolvedHostWinId >= 0 || isDeferredWebApkDialogLocked(eventWindowId, safeNow)) {
                        val targetHostWinId = if (unresolvedHostWinId >= 0) {
                            unresolvedHostWinId
                        } else {
                            deferredWebApkWindowId
                        }
                        val lateDisambiguated = resolveWebApkForUnresolvedHostLocked(
                            activePending = activePending,
                            hostWindowId = targetHostWinId,
                            windows = windows,
                            nowUptimeMs = safeNow,
                            uniqueInstalledWebApkResolver = uniqueInstalledWebApkResolver,
                        )
                        if (lateDisambiguated == null) {
                            return deferUnresolvedWebApkLocked(
                                targetHostWinId = targetHostWinId,
                                eventWindowId = eventWindowId,
                                windows = windows,
                                homePackages = homePackages,
                                prevFg = prevFg,
                                prevUid = prevUid,
                                matchedWindowKind = resolution.matchedWindowKind,
                                safeNow = safeNow,
                            )
                        }
                        if (targetHostWinId >= 0) {
                            unmarkUnresolvedWebApkHostWindowLocked(targetHostWinId)
                        }
                        deferredWebApkPending = false
                        deferredWebApkWindowId = -1
                        activeDeferredWebApkEpoch = 0L
                        resolvedPkg = lateDisambiguated.packageName
                        resolvedUid = lateDisambiguated.userId
                        val hostIsAppWindow = targetHostWinId >= 0 &&
                            windows.any { it.id == targetHostWinId && it.kind == WindowKind.APPLICATION }
                        if (hostIsAppWindow) {
                            windowTracker.recordApplicationWindow(targetHostWinId, resolvedPkg, resolvedUid)
                            lastObservedWebApkTrampoline = null
                        }
                        recordToTracker = false
                        allowStartingWindowBind = true
                    } else if (WebApkIdentityResolver.isWebApkPackage(currentForegroundPackage)) {
                        resolvedPkg = currentForegroundPackage
                        resolvedUid = currentForegroundUserId
                        recordToTracker = false
                        allowStartingWindowBind = false
                    } else {
                        resolvedPkg = candidatePkg
                        resolvedUid = explicitUserId ?: resolveUserIdLocked(
                            resolvedPkg = candidatePkg,
                            activePending = activePending,
                            eventWindowId = eventWindowId,
                            uniqueProfileUserIdResolver = uniqueProfileUserIdResolver,
                            nowUptimeMs = safeNow,
                            knownValidForegroundApps = knownValidForegroundApps,
                            windows = windows,
                            matchedWindowKind = resolution.matchedWindowKind,
                            eventClassName = eventClassName,
                            isMultiProfile = hasMultipleProfiles(
                                candidatePkg,
                                knownValidForegroundApps,
                                dualSecondaryProfileUserIdResolver,
                            ),
                        )
                        recordToTracker = resolution.matchedWindowKind == WindowKind.APPLICATION && eventWindowId >= 0
                        allowStartingWindowBind = true
                    }
                } else if (HostedAppIdentityResolver.isKnownStubPackage(candidatePkg)) {
                    deferredWebApkPending = false
                    deferredWebApkWindowId = -1
                    activeDeferredWebApkEpoch = 0L
                    lastObservedWebApkTrampoline = null
                    resolvedPkg = candidatePkg
                    resolvedUid = explicitUserId ?: resolveUserIdLocked(
                        resolvedPkg = candidatePkg,
                        activePending = activePending,
                        eventWindowId = eventWindowId,
                        uniqueProfileUserIdResolver = uniqueProfileUserIdResolver,
                        nowUptimeMs = safeNow,
                        knownValidForegroundApps = knownValidForegroundApps,
                        windows = windows,
                        matchedWindowKind = resolution.matchedWindowKind,
                        eventClassName = eventClassName,
                        isMultiProfile = hasMultipleProfiles(
                            candidatePkg,
                            knownValidForegroundApps,
                            dualSecondaryProfileUserIdResolver,
                        ),
                    )
                    if (knownValidForegroundApps != null &&
                        AppProfileKey(resolvedPkg, resolvedUid) !in knownValidForegroundApps
                    ) {
                        if (stateDirty) publishStateLocked()
                        return ForegroundWinEventOutcome(
                            packageName = currentForegroundPackage,
                            prevForeground = prevFg,
                            reason = WindowSnapshotAnalyzer.REASON_REJECTED_UNLAUNCHABLE,
                            matchedWindowKind = resolution.matchedWindowKind,
                            shouldPropagateToMru = false,
                            shouldNotifyHomeState = false,
                            enteredOwnOrHome = false,
                            userId = currentForegroundUserId,
                            prevUserId = prevUid,
                        )
                    }
                    if (!resolvedPkg.contains('@') && resolvedPkg.none(Char::isWhitespace)) {
                        lastObservedHostedTrampoline = AppProfileKey(resolvedPkg, resolvedUid)
                        lastObservedHostedTrampolineAtUptimeMs = safeNow
                    }
                    recordToTracker = resolution.matchedWindowKind == WindowKind.APPLICATION && eventWindowId >= 0
                    allowStartingWindowBind = true
                } else if (HostedAppIdentityResolver.isKnownHostPackage(candidatePkg)) {
                    deferredWebApkPending = false
                    deferredWebApkWindowId = -1
                    activeDeferredWebApkEpoch = 0L
                    lastObservedWebApkTrampoline = null
                    val fresh4bConfirmsHostOwn =
                        resolution.matchedWindowKind == WindowKind.APPLICATION &&
                            shizukuTopTaskVisible &&
                            isShizukuFreshLocked(safeNow) &&
                            shizukuTopTaskPackage == candidatePkg &&
                            (explicitUserId == null || explicitUserId == shizukuTopTaskUserId)
                    val matchedStub = HostedAppIdentityResolver.resolveHostedStubFromComponent(
                        candidatePkg,
                        eventClassName,
                    )
                    val isAppWindow = resolution.matchedWindowKind == WindowKind.APPLICATION && eventWindowId >= 0
                    val mappedAtWin = if (eventWindowId >= 0) {
                        windowTracker.packageForApplicationWindow(eventWindowId)
                    } else {
                        null
                    }
                    var resolvedTuple: Triple<String, Boolean, Boolean>? = null
                    var resolvedTupleUid: Int = AppProfileKey.PERSONAL_USER_ID

                    if (HostedAppIdentityResolver.isExplicitHostOwnActivityClass(candidatePkg, eventClassName)) {
                        if (!(activePending != null && eventWindowId >= 0 && activePending.wasPreLaunchWindow(eventWindowId))) {
                            lastObservedHostedTrampoline = null
                        }
                        resolvedTupleUid = explicitUserId ?: resolveUserIdLocked(
                            resolvedPkg = candidatePkg,
                            activePending = activePending,
                            eventWindowId = eventWindowId,
                            uniqueProfileUserIdResolver = uniqueProfileUserIdResolver,
                            nowUptimeMs = safeNow,
                            knownValidForegroundApps = knownValidForegroundApps,
                            windows = windows,
                            matchedWindowKind = resolution.matchedWindowKind,
                            eventClassName = eventClassName,
                            isMultiProfile = hasMultipleProfiles(
                                candidatePkg,
                                knownValidForegroundApps,
                                dualSecondaryProfileUserIdResolver,
                            ),
                        )
                        resolvedTuple = Triple(candidatePkg, isAppWindow, true)
                    } else if (matchedStub != null) {
                        val candidateUid = resolveHostedCandidateUserIdLocked(
                            candidatePkg = candidatePkg,
                            matchedStub = matchedStub,
                            explicitUserId = explicitUserId,
                            activePending = activePending,
                            eventWindowId = eventWindowId,
                            uniqueProfileUserIdResolver = uniqueProfileUserIdResolver,
                            knownValidForegroundApps = knownValidForegroundApps,
                            safeNow = safeNow,
                            windows = windows,
                            matchedWindowKind = resolution.matchedWindowKind,
                            eventClassName = eventClassName,
                            isMultiProfile = hasMultipleProfiles(
                                matchedStub,
                                knownValidForegroundApps,
                                dualSecondaryProfileUserIdResolver,
                            ),
                        )
                        val hasDirectProofForUser =
                            (activePending != null &&
                                activePending.targetPackage == matchedStub &&
                                activePending.targetUserId == candidateUid &&
                                (eventWindowId < 0 || !activePending.wasPreLaunchWindow(eventWindowId))) ||
                                (eventWindowId >= 0 &&
                                    windowTracker.packageForApplicationWindow(eventWindowId) == matchedStub &&
                                    windowTracker.userIdForApplicationWindow(eventWindowId) == candidateUid) ||
                                (isHostedTrampolineFreshLocked(safeNow) &&
                                    lastObservedHostedTrampoline?.packageName == matchedStub &&
                                    lastObservedHostedTrampoline?.userId == candidateUid) ||
                                (currentForegroundPackage == matchedStub &&
                                    currentForegroundUserId == candidateUid) ||
                                (uniqueProfileUserIdResolver?.invoke(matchedStub) == candidateUid)
                        if (isHostedStubAllowedInProfileLocked(
                                stubPkg = matchedStub,
                                userId = candidateUid,
                                knownValidForegroundApps = knownValidForegroundApps,
                                knownValidForegroundPackages = knownValidForegroundPackages,
                                hasDirectProofForUser = hasDirectProofForUser,
                            )
                        ) {
                            if (isAppWindow) {
                                lastObservedHostedTrampoline = null
                            } else if (!matchedStub.contains('@') && matchedStub.none(Char::isWhitespace)) {
                                lastObservedHostedTrampoline = AppProfileKey(matchedStub, candidateUid)
                                lastObservedHostedTrampolineAtUptimeMs = safeNow
                            }
                            resolvedTupleUid = candidateUid
                            resolvedTuple = Triple(matchedStub, isAppWindow, true)
                        } else {
                            lastObservedHostedTrampoline = null
                        }
                    } else {
                        val mappedStub = if (eventWindowId >= 0) {
                            mappedAtWin?.takeIf { HostedAppIdentityResolver.isStubHostedBy(it, candidatePkg) }
                        } else {
                            null
                        }
                        val mappedUid = if (mappedStub != null) {
                            windowTracker.userIdForApplicationWindow(eventWindowId)
                        } else {
                            AppProfileKey.PERSONAL_USER_ID
                        }
                        val trampolineHint = lastObservedHostedTrampoline
                        val shizukuStub = shizukuTopTaskPackage
                        val currentStub = currentForegroundPackage

                        if (activePending != null &&
                            HostedAppIdentityResolver.isStubHostedBy(activePending.targetPackage, candidatePkg) &&
                            (eventWindowId < 0 || !activePending.wasPreLaunchWindow(eventWindowId)) &&
                            (explicitUserId == null || explicitUserId == activePending.targetUserId) &&
                            isHostedStubAllowedInProfileLocked(
                                stubPkg = activePending.targetPackage,
                                userId = activePending.targetUserId,
                                knownValidForegroundApps = knownValidForegroundApps,
                                knownValidForegroundPackages = knownValidForegroundPackages,
                                hasDirectProofForUser = true,
                            )
                        ) {
                            if (isAppWindow) {
                                lastObservedHostedTrampoline = null
                            }
                            resolvedTupleUid = activePending.targetUserId
                            resolvedTuple = Triple(activePending.targetPackage, isAppWindow, true)
                        } else if (mappedStub != null &&
                            (explicitUserId == null || explicitUserId == mappedUid) &&
                            isHostedStubAllowedInProfileLocked(
                                stubPkg = mappedStub,
                                userId = mappedUid,
                                knownValidForegroundApps = knownValidForegroundApps,
                                knownValidForegroundPackages = knownValidForegroundPackages,
                                hasDirectProofForUser = true,
                            )
                        ) {
                            resolvedTupleUid = mappedUid
                            resolvedTuple = Triple(mappedStub, false, false)
                        } else if (isHostedTrampolineFreshLocked(safeNow) &&
                            trampolineHint != null &&
                            HostedAppIdentityResolver.isStubHostedBy(trampolineHint.packageName, candidatePkg) &&
                            (explicitUserId == null || explicitUserId == trampolineHint.userId) &&
                            isHostedStubAllowedInProfileLocked(
                                stubPkg = trampolineHint.packageName,
                                userId = trampolineHint.userId,
                                knownValidForegroundApps = knownValidForegroundApps,
                                knownValidForegroundPackages = knownValidForegroundPackages,
                                hasDirectProofForUser = true,
                            ) &&
                            (eventWindowId < 0 || mappedAtWin == null || mappedAtWin == trampolineHint.packageName) &&
                            !fresh4bConfirmsHostOwn
                        ) {
                            if (isAppWindow) {
                                lastObservedHostedTrampoline = null
                            }
                            resolvedTupleUid = trampolineHint.userId
                            resolvedTuple = Triple(trampolineHint.packageName, isAppWindow, true)
                        } else if (shizukuTopTaskVisible &&
                            isShizukuFreshLocked(safeNow) &&
                            shizukuStub != null &&
                            HostedAppIdentityResolver.isStubHostedBy(shizukuStub, candidatePkg) &&
                            (explicitUserId == null || explicitUserId == shizukuTopTaskUserId) &&
                            isHostedStubAllowedInProfileLocked(
                                stubPkg = shizukuStub,
                                userId = shizukuTopTaskUserId,
                                knownValidForegroundApps = knownValidForegroundApps,
                                knownValidForegroundPackages = knownValidForegroundPackages,
                                hasDirectProofForUser = false,
                            ) &&
                            (eventWindowId < 0 || mappedAtWin == null || mappedAtWin == shizukuStub)
                        ) {
                            resolvedTupleUid = shizukuTopTaskUserId
                            resolvedTuple = Triple(shizukuStub, isAppWindow, true)
                        } else if (currentStub != null &&
                            HostedAppIdentityResolver.isStubHostedBy(currentStub, candidatePkg) &&
                            (explicitUserId == null || explicitUserId == currentForegroundUserId) &&
                            isHostedStubAllowedInProfileLocked(
                                stubPkg = currentStub,
                                userId = currentForegroundUserId,
                                knownValidForegroundApps = knownValidForegroundApps,
                                knownValidForegroundPackages = knownValidForegroundPackages,
                                hasDirectProofForUser = true,
                            ) &&
                            (eventWindowId < 0 || mappedAtWin == null || mappedAtWin == currentStub) &&
                            !fresh4bConfirmsHostOwn
                        ) {
                            resolvedTupleUid = currentForegroundUserId
                            resolvedTuple = Triple(currentStub, false, false)
                        }
                    }

                    if (resolvedTuple != null) {
                        resolvedPkg = resolvedTuple.first
                        resolvedUid = resolvedTupleUid
                        recordToTracker = resolvedTuple.second
                        allowStartingWindowBind = resolvedTuple.third
                    } else {
                        // 3(f) Host fallback
                        val hostUid = explicitUserId ?: resolveUserIdLocked(
                            resolvedPkg = candidatePkg,
                            activePending = activePending,
                            eventWindowId = eventWindowId,
                            uniqueProfileUserIdResolver = uniqueProfileUserIdResolver,
                            nowUptimeMs = safeNow,
                            knownValidForegroundApps = knownValidForegroundApps,
                            windows = windows,
                            matchedWindowKind = resolution.matchedWindowKind,
                            eventClassName = eventClassName,
                            isMultiProfile = hasMultipleProfiles(
                                candidatePkg,
                                knownValidForegroundApps,
                                dualSecondaryProfileUserIdResolver,
                            ),
                        )
                        val hostAllowed = if (knownValidForegroundApps != null) {
                            AppProfileKey(candidatePkg, hostUid) in knownValidForegroundApps
                        } else {
                            knownValidForegroundPackages == null || candidatePkg in knownValidForegroundPackages
                        }
                        if (!hostAllowed) {
                            if (stateDirty) publishStateLocked()
                            return ForegroundWinEventOutcome(
                                packageName = currentForegroundPackage,
                                prevForeground = prevFg,
                                reason = WindowSnapshotAnalyzer.REASON_REJECTED_UNLAUNCHABLE,
                                matchedWindowKind = resolution.matchedWindowKind,
                                shouldPropagateToMru = false,
                                shouldNotifyHomeState = false,
                                enteredOwnOrHome = false,
                                userId = currentForegroundUserId,
                                prevUserId = prevUid,
                            )
                        }
                        if (!(activePending != null && eventWindowId >= 0 && activePending.wasPreLaunchWindow(eventWindowId))) {
                            lastObservedHostedTrampoline = null
                        }
                        resolvedPkg = candidatePkg
                        resolvedUid = hostUid
                        recordToTracker = isAppWindow
                        allowStartingWindowBind = true
                    }
                } else {
                    if (candidatePkg == WebApkIdentityResolver.CHROME_PACKAGE &&
                        WebApkIdentityResolver.isBrowserOrCustomTabActivityClass(eventClassName)
                    ) {
                        if (eventWindowId >= 0) {
                            unmarkUnresolvedWebApkHostWindowLocked(eventWindowId)
                        }
                        if (eventWindowId < 0 ||
                            deferredWebApkWindowId == eventWindowId ||
                            deferredWebApkWindowId < 0
                        ) {
                            deferredWebApkPending = false
                            deferredWebApkWindowId = -1
                            activeDeferredWebApkEpoch = 0L
                        }
                        lastObservedWebApkTrampoline = null
                    }
                    clearHostedTrampolineIfNotSuppressed = true
                    resolvedPkg = candidatePkg
                    resolvedUid = explicitUserId ?: resolveUserIdLocked(
                        resolvedPkg = candidatePkg,
                        activePending = activePending,
                        eventWindowId = eventWindowId,
                        uniqueProfileUserIdResolver = uniqueProfileUserIdResolver,
                        nowUptimeMs = safeNow,
                        knownValidForegroundApps = knownValidForegroundApps,
                        windows = windows,
                        matchedWindowKind = resolution.matchedWindowKind,
                        eventClassName = eventClassName,
                        isMultiProfile = hasMultipleProfiles(
                            candidatePkg,
                            knownValidForegroundApps,
                            dualSecondaryProfileUserIdResolver,
                        ),
                    )
                    recordToTracker = resolution.matchedWindowKind == WindowKind.APPLICATION && eventWindowId >= 0
                    allowStartingWindowBind = true
                }

                if (activePending != null && resolvedPkg != null && shouldSuppressOriginEvent(
                        activePending = activePending,
                        resolvedPkg = resolvedPkg,
                        explicitUserId = explicitUserId,
                        eventWindowId = eventWindowId,
                    )
                ) {
                    if (resolution.matchedWindowKind == WindowKind.APPLICATION && eventWindowId >= 0) {
                        windowTracker.recordApplicationWindow(eventWindowId, resolvedPkg, activePending.originUserId)
                    }
                    if (stateDirty) {
                        publishStateLocked()
                    }
                    return ForegroundWinEventOutcome(
                        packageName = currentForegroundPackage,
                        prevForeground = prevFg,
                        reason = WindowSnapshotAnalyzer.REASON_SUPPRESSED_PENDING_LAUNCH_ORIGIN,
                        matchedWindowKind = resolution.matchedWindowKind,
                        shouldPropagateToMru = false,
                        shouldNotifyHomeState = false,
                        enteredOwnOrHome = false,
                        userId = currentForegroundUserId,
                        prevUserId = prevUid,
                    )
                }

                if (clearHostedTrampolineIfNotSuppressed) {
                    lastObservedHostedTrampoline = null
                }

                if (recordToTracker && resolvedPkg != null) {
                    if (eventWindowId >= 0) {
                        unmarkUnresolvedWebApkHostWindowLocked(eventWindowId)
                    }
                    windowTracker.recordApplicationWindow(eventWindowId, resolvedPkg, resolvedUid)
                    if (pendingStartingWindowBind?.packageName == resolvedPkg &&
                        pendingStartingWindowBind?.userId == resolvedUid
                    ) {
                        pendingStartingWindowBind = null
                    }
                } else if (resolution.matchedWindowKind == null &&
                    resolvedPkg != null &&
                    allowStartingWindowBind
                ) {
                    val allowBind = activePending == null ||
                        activePending.allowUnmappedWindowAutoBind ||
                        resolvedPkg != activePending.targetPackage ||
                        resolvedUid != activePending.targetUserId
                    pendingStartingWindowBind = if (allowBind) {
                        PendingStartingWindowBind(
                            packageName = resolvedPkg,
                            userId = resolvedUid,
                            preExistingAppWindowIds = extractAppWindowIds(windows),
                            recordedAtUptimeMs = safeNow,
                            ttlMs = startingWindowBindTtlMs,
                        )
                    } else {
                        null
                    }
                }

                isConfirmedHomeWithoutPackage = false
                pendingHomeTransition = null
                currentForegroundPackage = resolvedPkg
                currentForegroundUserId = resolvedUid
                tier1UpdatedAtUptimeMs = safeNow
                if (activePending != null) {
                    val keepPendingForTrampoline =
                        resolvedPkg == activePending.targetPackage &&
                            resolvedUid == activePending.targetUserId &&
                            resolution.matchedWindowKind == null &&
                            (HostedAppIdentityResolver.isKnownStubPackage(resolvedPkg) ||
                                WebApkIdentityResolver.isWebApkPackage(resolvedPkg))
                    if (!keepPendingForTrampoline) {
                        pendingLaunch = null
                    }
                }
                var requiresDualDisambiguation = false
                var dualSecondaryUserIdOut = -1
                var dualTargetWindowIdOut = -1
                var dualEpochOut = 0L
                var dualChainIdOut = 0L
                var dualIsStartingOut = false
                var dualTransitionStartedMsOut = 0L

                if (resolvedPkg != null &&
                    !isOwnOrHome &&
                    !WebApkIdentityResolver.isWebApkPackage(resolvedPkg) &&
                    !resolvedPkg.contains('@') &&
                    resolvedPkg.none(Char::isWhitespace)
                ) {
                    val isProven = explicitUserId != null ||
                        (activePending != null &&
                            (eventWindowId < 0 || !activePending.wasPreLaunchWindow(eventWindowId)) &&
                            (activePending.targetPackage == resolvedPkg ||
                                activePending.primaryTargetPackage == resolvedPkg))
                    if (isProven) {
                        var i = 0
                        while (i < pendingDualProfileChains.size) {
                            val other = pendingDualProfileChains[i]
                            if (other.packageName == resolvedPkg) {
                                val sameWindow = (eventWindowId < 0 && other.targetWindowId < 0) ||
                                    (eventWindowId >= 0 && other.targetWindowId == eventWindowId)
                                if (sameWindow) {
                                    pendingDualProfileChains.removeAt(i)
                                    continue
                                }
                                if (wallClockEpochMs >= other.startedAtWallEpochMs) {
                                    other.taintedByLaterSamePkgProvenLaunch = true
                                }
                            }
                            i++
                        }
                        dualChainIdOut = 0L
                    } else {
                        val existingChain = pendingDualProfileChains.firstOrNull {
                            it.packageName == resolvedPkg &&
                                (eventWindowId < 0 || it.targetWindowId < 0 || it.targetWindowId == eventWindowId)
                        }
                        if (existingChain != null) {
                            if (existingChain.targetWindowId < 0 && eventWindowId >= 0) {
                                existingChain.targetWindowId = eventWindowId
                            }
                            existingChain.lastObservedAtUptimeMs = safeNow
                            if (existingChain.wasStartingWindow && !isStartingWin) {
                                val nextEpoch = processDualProfileEpochCounter.incrementAndGet()
                                existingChain.activeEpoch = nextEpoch
                                existingChain.wasStartingWindow = false
                                requiresDualDisambiguation = true
                                dualSecondaryUserIdOut = existingChain.secondaryUserId
                                dualTargetWindowIdOut = existingChain.targetWindowId
                                dualEpochOut = nextEpoch
                                dualChainIdOut = existingChain.chainId
                                dualIsStartingOut = false
                                dualTransitionStartedMsOut = existingChain.startedAtWallEpochMs
                            } else {
                                dualSecondaryUserIdOut = existingChain.secondaryUserId
                                dualTargetWindowIdOut = existingChain.targetWindowId
                                dualEpochOut = existingChain.activeEpoch
                                dualChainIdOut = existingChain.chainId
                                dualIsStartingOut = existingChain.wasStartingWindow
                                dualTransitionStartedMsOut = existingChain.startedAtWallEpochMs
                            }
                        } else {
                            val dualSecondaryUid = dualSecondaryProfileUserIdResolver?.invoke(resolvedPkg)
                                ?.takeIf { it > 0 }
                            val hasMultiProfiles = dualSecondaryUid != null ||
                                hasMultipleProfiles(
                                    resolvedPkg,
                                    knownValidForegroundApps,
                                    dualSecondaryProfileUserIdResolver,
                                )
                            val isAlreadyMappedSameWindow = eventWindowId >= 0 && preEventMappedPkg == resolvedPkg
                            val isWindowlessPopupSameMappedApp = eventWindowId < 0 &&
                                prevFg == resolvedPkg &&
                                windows.any {
                                    it.kind == WindowKind.APPLICATION &&
                                        windowTracker.packageForApplicationWindow(it.id) == resolvedPkg
                                }
                            val isStackedDialogSameApp = isStartingWin &&
                                prevFg == resolvedPkg &&
                                isStackedDialogOverlappingLocked(
                                    eventWindowId,
                                    resolvedPkg,
                                    resolvedUid,
                                    windows,
                                    eventClassName,
                                )
                            if (!isAlreadyMappedSameWindow &&
                                !isWindowlessPopupSameMappedApp &&
                                !isStackedDialogSameApp &&
                                (dualSecondaryUid != null || (hasMultiProfiles && allowPrivilegedMultiSecondaryChain))
                            ) {
                                while (pendingDualProfileChains.size >= MAX_PENDING_DUAL_PROFILE_CHAINS) {
                                    pendingDualProfileChains.removeAt(0)
                                }
                                val chainId = processDualProfileChainCounter.incrementAndGet()
                                val epoch = processDualProfileEpochCounter.incrementAndGet()
                                val secondaryOut = dualSecondaryUid ?: -1
                                pendingDualProfileChains += PendingDualProfileChain(
                                    chainId = chainId,
                                    packageName = resolvedPkg,
                                    secondaryUserId = secondaryOut,
                                    provisionalUserId = resolvedUid,
                                    targetWindowId = eventWindowId,
                                    activeEpoch = epoch,
                                    wasStartingWindow = isStartingWin,
                                    startedAtUptimeMs = safeNow,
                                    startedAtWallEpochMs = wallClockEpochMs,
                                    lastObservedAtUptimeMs = safeNow,
                                )
                                requiresDualDisambiguation = true
                                dualSecondaryUserIdOut = secondaryOut
                                dualTargetWindowIdOut = eventWindowId
                                dualEpochOut = epoch
                                dualChainIdOut = chainId
                                dualIsStartingOut = isStartingWin
                                dualTransitionStartedMsOut = wallClockEpochMs
                            }
                        }
                    }
                }

                publishStateLocked()

                val enteredOwnOrHome = resolvedPkg != null &&
                    (resolvedPkg == normalizedOwn || resolvedPkg in homePackages)
                return ForegroundWinEventOutcome(
                    packageName = resolvedPkg,
                    prevForeground = prevFg,
                    reason = resolution.reason,
                    matchedWindowKind = resolution.matchedWindowKind,
                    shouldPropagateToMru = true,
                    shouldNotifyHomeState = true,
                    enteredOwnOrHome = enteredOwnOrHome,
                    userId = resolvedUid,
                    prevUserId = prevUid,
                    requiresDualProfileDisambiguation = requiresDualDisambiguation,
                    dualProfileSecondaryUserId = dualSecondaryUserIdOut,
                    dualProfileTargetWindowId = dualTargetWindowIdOut,
                    dualProfileEpoch = dualEpochOut,
                    dualProfileChainId = dualChainIdOut,
                    isDualProfileStartingWindow = dualIsStartingOut,
                    dualProfileTransitionStartedEpochMs = dualTransitionStartedMsOut,
                )
            }

            if (resolution.reason == WindowSnapshotAnalyzer.REASON_REJECTED_STALE_MISSING_WINDOW) {
                val eventPkg = eventPackageName?.trim().orEmpty()
                if (eventWindowId >= 0 &&
                    eventPkg.isNotEmpty() &&
                    eventPkg != WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE &&
                    eventPkg != WebApkIdentityResolver.CHROME_PACKAGE
                ) {
                    if (HostedAppIdentityResolver.isKnownHostPackage(eventPkg)) {
                        if (HostedAppIdentityResolver.isExplicitHostOwnActivityClass(eventPkg, eventClassName)) {
                            val staleUid = explicitUserIdOrResolved(
                                explicitUserId = eventUserId,
                                pkg = eventPkg,
                                uniqueProfileUserIdResolver = uniqueProfileUserIdResolver,
                                knownValidForegroundApps = knownValidForegroundApps,
                            )
                            val allowed = if (knownValidForegroundApps != null) {
                                AppProfileKey(eventPkg, staleUid) in knownValidForegroundApps
                            } else {
                                knownValidForegroundPackages == null || eventPkg in knownValidForegroundPackages
                            }
                            if (allowed) {
                                windowTracker.recordPackageIfUnmapped(eventWindowId, eventPkg, staleUid)
                            }
                        } else {
                            val staleStub = HostedAppIdentityResolver.resolveHostedStubFromComponent(
                                eventPkg,
                                eventClassName,
                            )
                            if (staleStub != null) {
                                val staleUid = resolveHostedCandidateUserIdLocked(
                                    candidatePkg = eventPkg,
                                    matchedStub = staleStub,
                                    explicitUserId = eventUserId?.takeIf { it >= 0 },
                                    activePending = activePending,
                                    eventWindowId = eventWindowId,
                                    uniqueProfileUserIdResolver = uniqueProfileUserIdResolver,
                                    knownValidForegroundApps = knownValidForegroundApps,
                                    safeNow = safeNow,
                                    windows = windows,
                                    matchedWindowKind = resolution.matchedWindowKind,
                                    eventClassName = eventClassName,
                                    isMultiProfile = hasMultipleProfiles(
                                        staleStub,
                                        knownValidForegroundApps,
                                        dualSecondaryProfileUserIdResolver,
                                    ),
                                )
                                val hasProof = uniqueProfileUserIdResolver?.invoke(staleStub) == staleUid ||
                                    (currentForegroundPackage == staleStub && currentForegroundUserId == staleUid)
                                if (isHostedStubAllowedInProfileLocked(
                                        stubPkg = staleStub,
                                        userId = staleUid,
                                        knownValidForegroundApps = knownValidForegroundApps,
                                        knownValidForegroundPackages = knownValidForegroundPackages,
                                        hasDirectProofForUser = hasProof,
                                    )
                                ) {
                                    windowTracker.recordPackageIfUnmapped(eventWindowId, staleStub, staleUid)
                                }
                            }
                        }
                    } else {
                        val staleUid = eventUserId?.takeIf { it >= 0 }
                            ?: uniqueProfileUserIdResolver?.invoke(eventPkg)
                            ?: AppProfileKey.PERSONAL_USER_ID
                        windowTracker.recordPackageIfUnmapped(eventWindowId, eventPkg, staleUid)
                    }
                }
            }

            if (stateDirty) {
                publishStateLocked()
            }
            return ForegroundWinEventOutcome(
                packageName = currentForegroundPackage,
                prevForeground = prevFg,
                reason = resolution.reason,
                matchedWindowKind = resolution.matchedWindowKind,
                shouldPropagateToMru = false,
                shouldNotifyHomeState = false,
                enteredOwnOrHome = false,
                userId = currentForegroundUserId,
                prevUserId = prevUid,
            )
        }
    }

    fun reconcileFromObservedWindows(
        windows: List<ObservedWindow>,
        nowUptimeMs: Long,
        ownPackageName: String,
        homePackages: Set<String>,
        knownNonAppPackages: Set<String>,
        knownValidForegroundPackages: Set<String>?,
        knownValidForegroundApps: Set<AppProfileKey>? = null,
    ): ForegroundReconcileOutcome? {
        val safeNow = nowUptimeMs.coerceAtLeast(0L)
        synchronized(stateLock) {
            windowTracker.observeWindowsSnapshot(windows)
            var stateDirty = expireStaleStateLocked(safeNow)
            prunePendingDualProfileChainsLocked(windows, safeNow)
            if (observeAndPruneUnresolvedWebApkHostWindowsLocked(windows, safeNow)) {
                stateDirty = true
            }
            val activeWin = WindowSnapshotAnalyzer.resolveActiveApplicationWindow(windows)
            if (activeWin == null) {
                if (stateDirty) publishStateLocked()
                return null
            }

            if (activeWin.isActive && windowTracker.packageForApplicationWindow(activeWin.id) == null) {
                val activePending = pendingLaunch
                val activeBind = pendingStartingWindowBind
                if (activePending != null &&
                    activePending.allowUnmappedWindowAutoBind &&
                    !activePending.wasPreLaunchWindow(activeWin.id) &&
                    !isDeferredWebApkConflict(activeWin.id, activePending.targetPackage) &&
                    isAllowedForegroundApp(
                        pkg = activePending.targetPackage,
                        userId = activePending.targetUserId,
                        ownPackageName = ownPackageName,
                        homePackages = homePackages,
                        knownNonAppPackages = knownNonAppPackages,
                        knownValidForegroundPackages = knownValidForegroundPackages,
                        knownValidForegroundApps = knownValidForegroundApps,
                    )
                ) {
                    unmarkUnresolvedWebApkHostWindowLocked(activeWin.id)
                    windowTracker.recordApplicationWindow(
                        activeWin.id,
                        activePending.targetPackage,
                        activePending.targetUserId,
                    )
                    pendingStartingWindowBind = null
                } else if (activeBind != null &&
                    !activeBind.wasPreExistingWindow(activeWin.id) &&
                    !isDeferredWebApkConflict(activeWin.id, activeBind.packageName) &&
                    ((currentForegroundPackage == activeBind.packageName &&
                        currentForegroundUserId == activeBind.userId) ||
                        (activePending != null &&
                            activePending.allowUnmappedWindowAutoBind &&
                            activePending.targetPackage == activeBind.packageName &&
                            activePending.targetUserId == activeBind.userId)) &&
                    isAllowedForegroundApp(
                        pkg = activeBind.packageName,
                        userId = activeBind.userId,
                        ownPackageName = ownPackageName,
                        homePackages = homePackages,
                        knownNonAppPackages = knownNonAppPackages,
                        knownValidForegroundPackages = knownValidForegroundPackages,
                        knownValidForegroundApps = knownValidForegroundApps,
                    )
                ) {
                    unmarkUnresolvedWebApkHostWindowLocked(activeWin.id)
                    windowTracker.recordApplicationWindow(
                        activeWin.id,
                        activeBind.packageName,
                        activeBind.userId,
                    )
                    for (i in 0 until pendingDualProfileChains.size) {
                        val chain = pendingDualProfileChains[i]
                        if (chain.packageName == activeBind.packageName && chain.targetWindowId < 0) {
                            chain.targetWindowId = activeWin.id
                        }
                    }
                    pendingStartingWindowBind = null
                }
            }

            if (activeWin.isActive &&
                windowTracker.packageForApplicationWindow(activeWin.id) == null &&
                isUnresolvedWebApkHostWindowLocked(activeWin.id) &&
                pendingLaunch == null
            ) {
                val shizukuPkg = shizukuTopTaskPackage
                val shizukuWebApkAllowed = shizukuTopTaskVisible &&
                    isShizukuFreshLocked(safeNow) &&
                    WebApkIdentityResolver.isWebApkPackage(shizukuPkg) &&
                    !shizukuPkg!!.contains('@') &&
                    shizukuPkg.none(Char::isWhitespace) &&
                    isAllowedForegroundApp(
                        pkg = shizukuPkg,
                        userId = shizukuTopTaskUserId,
                        ownPackageName = ownPackageName,
                        homePackages = homePackages,
                        knownNonAppPackages = knownNonAppPackages,
                        knownValidForegroundPackages = knownValidForegroundPackages,
                        knownValidForegroundApps = knownValidForegroundApps,
                    )
                if (shizukuWebApkAllowed) {
                    unmarkUnresolvedWebApkHostWindowLocked(activeWin.id)
                    windowTracker.recordApplicationWindow(activeWin.id, shizukuPkg!!, shizukuTopTaskUserId)
                    if (deferredWebApkPending && deferredWebApkWindowId == activeWin.id) {
                        deferredWebApkPending = false
                        deferredWebApkWindowId = -1
                        activeDeferredWebApkEpoch = 0L
                    }
                    pendingHomeTransition = null
                    stateDirty = true
                } else {
                    val otherWindowMappedToCurrentFg = currentForegroundPackage != null && windows.any {
                        it.kind == WindowKind.APPLICATION &&
                            it.id != activeWin.id &&
                            windowTracker.packageForApplicationWindow(it.id) == currentForegroundPackage
                    }
                    val shouldClearCurrentFg = isConfirmedHomeWithoutPackage ||
                        (currentForegroundPackage != null &&
                            (!WebApkIdentityResolver.isWebApkPackage(currentForegroundPackage) ||
                                otherWindowMappedToCurrentFg))
                    if (shouldClearCurrentFg) {
                        currentForegroundPackage = null
                        currentForegroundUserId = AppProfileKey.PERSONAL_USER_ID
                        isConfirmedHomeWithoutPackage = false
                        pendingHomeTransition = null
                        tier1UpdatedAtUptimeMs = safeNow
                        stateDirty = true
                    }
                    if (stateDirty) publishStateLocked()
                    return null
                }
            }

            val mappedPkg = windowTracker.packageForApplicationWindow(activeWin.id)
            val mappedUid = if (mappedPkg != null) {
                windowTracker.userIdForApplicationWindow(activeWin.id)
            } else {
                AppProfileKey.PERSONAL_USER_ID
            }
            if (mappedPkg == null ||
                !isAllowedForegroundApp(
                    pkg = mappedPkg,
                    userId = mappedUid,
                    ownPackageName = ownPackageName,
                    homePackages = homePackages,
                    knownNonAppPackages = knownNonAppPackages,
                    knownValidForegroundPackages = knownValidForegroundPackages,
                    knownValidForegroundApps = knownValidForegroundApps,
                )
            ) {
                if (stateDirty) publishStateLocked()
                return null
            }

            val activePending = pendingLaunch
            if (activePending != null) {
                if (mappedPkg == activePending.targetPackage && mappedUid == activePending.targetUserId) {
                    pendingLaunch = null
                    pendingStartingWindowBind = null
                    pendingHomeTransition = null
                    isConfirmedHomeWithoutPackage = false
                    if (currentForegroundPackage != mappedPkg || currentForegroundUserId != mappedUid) {
                        val prevFg = currentForegroundPackage
                        val prevUid = currentForegroundUserId
                        currentForegroundPackage = mappedPkg
                        currentForegroundUserId = mappedUid
                        tier1UpdatedAtUptimeMs = safeNow
                        publishStateLocked()
                        val normalizedOwn = ownPackageName.trim()
                        return ForegroundReconcileOutcome(
                            windowId = activeWin.id,
                            prevForeground = prevFg,
                            nextForeground = mappedPkg,
                            enteredOwnOrHome = (mappedPkg == normalizedOwn || mappedPkg in homePackages),
                            userId = mappedUid,
                            prevUserId = prevUid,
                        )
                    }
                    tier1UpdatedAtUptimeMs = maxOf(tier1UpdatedAtUptimeMs, safeNow)
                    publishStateLocked()
                    return null
                }
                if (HostedAppIdentityResolver.isKnownHostPackage(mappedPkg) &&
                    HostedAppIdentityResolver.isStubHostedBy(activePending.targetPackage, mappedPkg) &&
                    activePending.targetUserId == mappedUid &&
                    !(shizukuTopTaskVisible && isShizukuFreshLocked(safeNow) && shizukuTopTaskIsExplicitHostOwn)
                ) {
                    if (stateDirty) publishStateLocked()
                    return null
                }
                if (activePending.wasPreLaunchWindow(activeWin.id) ||
                    (mappedPkg == activePending.originPackage && mappedUid == activePending.originUserId)
                ) {
                    if (stateDirty) publishStateLocked()
                    return null
                }
                pendingLaunch = null
                pendingStartingWindowBind = null
                stateDirty = true
            }

            val activePendingHome = pendingHomeTransition
            if (activePendingHome != null) {
                if (mappedPkg !in homePackages &&
                    (activePendingHome.wasPreHomeWindow(activeWin.id) ||
                        (mappedPkg == activePendingHome.originPackage && mappedUid == activePendingHome.originUserId))
                ) {
                    if (stateDirty) publishStateLocked()
                    return null
                }
                pendingHomeTransition = null
            }

            val currentFg = currentForegroundPackage
            if (currentFg != null &&
                HostedAppIdentityResolver.isKnownHostPackage(mappedPkg) &&
                HostedAppIdentityResolver.isStubHostedBy(currentFg, mappedPkg) &&
                currentForegroundUserId == mappedUid &&
                !isConfirmedHomeWithoutPackage
            ) {
                val backedByHostedHint =
                    (isHostedTrampolineFreshLocked(safeNow) &&
                        lastObservedHostedTrampoline == AppProfileKey(currentFg, currentForegroundUserId)) ||
                        (shizukuTopTaskVisible &&
                            isShizukuFreshLocked(safeNow) &&
                            !shizukuTopTaskIsExplicitHostOwn &&
                            shizukuTopTaskPackage == currentFg &&
                            shizukuTopTaskUserId == currentForegroundUserId)
                val contradictedByShizuku = shizukuTopTaskVisible &&
                    isShizukuFreshLocked(safeNow) &&
                    (shizukuTopTaskIsExplicitHostOwn || shizukuTopTaskPackage == mappedPkg)
                if (backedByHostedHint && !contradictedByShizuku) {
                    if (stateDirty) publishStateLocked()
                    return null
                }
            }

            if (mappedPkg != currentForegroundPackage ||
                mappedUid != currentForegroundUserId ||
                isConfirmedHomeWithoutPackage
            ) {
                val prevFg = currentForegroundPackage
                val prevUid = currentForegroundUserId
                isConfirmedHomeWithoutPackage = false
                pendingStartingWindowBind = null
                currentForegroundPackage = mappedPkg
                currentForegroundUserId = mappedUid
                tier1UpdatedAtUptimeMs = safeNow
                publishStateLocked()
                val normalizedOwn = ownPackageName.trim()
                return ForegroundReconcileOutcome(
                    windowId = activeWin.id,
                    prevForeground = prevFg,
                    nextForeground = mappedPkg,
                    enteredOwnOrHome = (mappedPkg == normalizedOwn || mappedPkg in homePackages),
                    userId = mappedUid,
                    prevUserId = prevUid,
                )
            }

            if (stateDirty) publishStateLocked()
            return null
        }
    }

    fun onLaunchConfirmed(
        primaryPackage: String,
        secondaryPackage: String? = null,
        launchStartedAtUptimeMs: Long,
        confirmedAtUptimeMs: Long,
        currentWindows: List<ObservedWindow>,
        ownPackageName: String,
        primaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        secondaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): ForegroundLaunchConfirmOutcome? {
        if (primaryUserId < 0 || secondaryUserId < 0) return null
        val normOwn = ownPackageName.trim()
        val normPrimary = primaryPackage.trim()
        val normSecondary = secondaryPackage?.trim()?.takeIf {
            it.isNotEmpty() && (it != normPrimary || secondaryUserId != primaryUserId)
        }
        val isAppPair = normSecondary != null
        val effectiveTarget = normSecondary ?: normPrimary
        val effectiveTargetUserId = if (normSecondary != null) secondaryUserId else primaryUserId
        if (effectiveTarget.isEmpty() ||
            effectiveTarget == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE ||
            (normOwn.isNotEmpty() && effectiveTarget == normOwn)
        ) {
            return null
        }

        val safeStarted = launchStartedAtUptimeMs.coerceAtLeast(0L)
        val safeConfirmed = confirmedAtUptimeMs.coerceAtLeast(safeStarted)
        synchronized(stateLock) {
            val preemptedByOther = tier1UpdatedAtUptimeMs > safeStarted &&
                (currentForegroundPackage != effectiveTarget || currentForegroundUserId != effectiveTargetUserId) &&
                (!isAppPair || currentForegroundPackage != normPrimary || currentForegroundUserId != primaryUserId)
            if (preemptedByOther) {
                return null
            }
            if (currentForegroundPackage == effectiveTarget &&
                currentForegroundUserId == effectiveTargetUserId &&
                !isAppPair &&
                tier1UpdatedAtUptimeMs >= safeStarted
            ) {
                tier1UpdatedAtUptimeMs = maxOf(tier1UpdatedAtUptimeMs, safeConfirmed)
                publishStateLocked()
                return null
            }

            val prevFg = currentForegroundPackage
            val prevUid = currentForegroundUserId
            val preIds = extractAppWindowIds(currentWindows)
            isConfirmedHomeWithoutPackage = false
            pendingHomeTransition = null
            deferredWebApkPending = false
            deferredWebApkWindowId = -1
            activeDeferredWebApkEpoch = 0L
            lastObservedHostedTrampoline = null
            pendingLaunch = PendingLaunchState(
                targetPackage = effectiveTarget,
                originPackage = prevFg,
                preLaunchAppWindowIds = preIds,
                launchedAtUptimeMs = safeConfirmed,
                allowUnmappedWindowAutoBind = !isAppPair,
                targetUserId = effectiveTargetUserId,
                secondaryTargetUserId = secondaryUserId,
                originUserId = prevUid,
                primaryTargetPackage = normPrimary,
                primaryTargetUserId = primaryUserId,
            )
            pendingStartingWindowBind = if (!isAppPair) {
                PendingStartingWindowBind(
                    packageName = effectiveTarget,
                    userId = effectiveTargetUserId,
                    preExistingAppWindowIds = preIds,
                    recordedAtUptimeMs = safeConfirmed,
                    ttlMs = startingWindowBindTtlMs,
                )
            } else {
                null
            }
            for (i in 0 until pendingDualProfileChains.size) {
                val other = pendingDualProfileChains[i]
                if (other.packageName == effectiveTarget || other.packageName == normPrimary) {
                    other.taintedByLaterSamePkgProvenLaunch = true
                }
            }
            currentForegroundPackage = effectiveTarget
            currentForegroundUserId = effectiveTargetUserId
            tier1UpdatedAtUptimeMs = safeConfirmed
            publishStateLocked()

            val mruPrimary = normPrimary.takeIf {
                it.isNotEmpty() && it != normOwn && it != WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE
            }
            val mruSecondary = normSecondary?.takeIf {
                it.isNotEmpty() && it != normOwn && it != WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE
            }
            return ForegroundLaunchConfirmOutcome(
                prevForeground = prevFg,
                effectiveTarget = effectiveTarget,
                mruPrimaryPackage = mruPrimary,
                mruSecondaryPackage = mruSecondary,
                confirmedAtUptimeMs = safeConfirmed,
                effectiveTargetUserId = effectiveTargetUserId,
                mruPrimaryUserId = primaryUserId,
                mruSecondaryUserId = if (mruSecondary != null) secondaryUserId else AppProfileKey.PERSONAL_USER_ID,
            )
        }
    }

    fun onGlobalHomeConfirmed(
        homePackage: String?,
        attemptStartedAtUptimeMs: Long,
        confirmedAtUptimeMs: Long,
        currentWindows: List<ObservedWindow> = emptyList(),
    ): ForegroundHomeConfirmOutcome? {
        val safeStarted = attemptStartedAtUptimeMs.coerceAtLeast(0L)
        val safeConfirmed = confirmedAtUptimeMs.coerceAtLeast(safeStarted)
        val normHome = homePackage?.trim()?.takeIf { it.isNotEmpty() }
        synchronized(stateLock) {
            if (tier1UpdatedAtUptimeMs > safeStarted) {
                return null
            }
            if (normHome != null &&
                currentForegroundPackage == normHome &&
                currentForegroundUserId == AppProfileKey.PERSONAL_USER_ID &&
                !isConfirmedHomeWithoutPackage &&
                pendingLaunch == null &&
                tier1UpdatedAtUptimeMs >= safeStarted
            ) {
                tier1UpdatedAtUptimeMs = maxOf(tier1UpdatedAtUptimeMs, safeConfirmed)
                publishStateLocked()
                return null
            }

            val prevFg = currentForegroundPackage
            val prevUid = currentForegroundUserId
            val preIds = extractAppWindowIds(currentWindows)
            pendingLaunch = null
            pendingStartingWindowBind = null
            deferredWebApkPending = false
            deferredWebApkWindowId = -1
            activeDeferredWebApkEpoch = 0L
            lastObservedWebApkTrampoline = null
            lastObservedHostedTrampoline = null
            pendingHomeTransition = if (prevFg != null || preIds.isNotEmpty()) {
                PendingHomeTransition(
                    originPackage = prevFg,
                    originUserId = prevUid,
                    preHomeAppWindowIds = preIds,
                    confirmedAtUptimeMs = safeConfirmed,
                )
            } else {
                null
            }
            if (normHome != null) {
                currentForegroundPackage = normHome
                currentForegroundUserId = AppProfileKey.PERSONAL_USER_ID
                isConfirmedHomeWithoutPackage = false
            } else {
                currentForegroundPackage = null
                currentForegroundUserId = AppProfileKey.PERSONAL_USER_ID
                isConfirmedHomeWithoutPackage = true
            }
            tier1UpdatedAtUptimeMs = safeConfirmed
            publishStateLocked()
            return ForegroundHomeConfirmOutcome(
                prevForeground = prevFg,
                resolvedHomePackage = normHome,
                confirmedAtUptimeMs = safeConfirmed,
                prevUserId = prevUid,
            )
        }
    }

    fun onPrivilegedTopTaskObserved(
        topPackageName: String?,
        topUserId: Int,
        isVisible: Boolean,
        topActivityIsWebApkHost: Boolean = false,
        nowUptimeMs: Long,
        ownPackageName: String,
        homePackages: Set<String>,
        topActivityIsHostedStub: Boolean = false,
        topActivityIsExplicitHostOwn: Boolean = false,
        observedWindows: List<ObservedWindow> = emptyList(),
    ): PrivilegedTopTaskOutcome {
        val safeNow = nowUptimeMs.coerceAtLeast(0L)
        val safeUid = topUserId.coerceAtLeast(AppProfileKey.PERSONAL_USER_ID)
        val normTopPkg = topPackageName?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedOwn = ownPackageName.trim()
        synchronized(stateLock) {
            if (observedWindows.isNotEmpty()) {
                windowTracker.observeWindowsSnapshot(observedWindows)
                lastObservedActiveAppWindowId = WindowSnapshotAnalyzer.resolveActiveApplicationWindow(observedWindows)?.id ?: -1
            }
            val stateDirty = expireStaleStateLocked(safeNow)
            prunePendingDualProfileChainsLocked(observedWindows, safeNow)
            shizukuTopTaskPackage = normTopPkg
            shizukuTopTaskUserId = if (normTopPkg != null) safeUid else AppProfileKey.PERSONAL_USER_ID
            shizukuTopTaskVisible = isVisible && normTopPkg != null
            shizukuTopTaskIsWebApkHost = normTopPkg != null && topActivityIsWebApkHost
            shizukuTopTaskIsHostedStub = normTopPkg != null && topActivityIsHostedStub
            shizukuTopTaskIsExplicitHostOwn = normTopPkg != null && topActivityIsExplicitHostOwn
            shizukuTopTaskUpdatedAtUptimeMs = if (normTopPkg != null) safeNow else 0L

            if (!shizukuTopTaskVisible ||
                normTopPkg == null ||
                normTopPkg == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE ||
                normTopPkg == normalizedOwn ||
                normTopPkg in homePackages
            ) {
                if (stateDirty) publishStateLocked()
                return PrivilegedTopTaskOutcome()
            }

            if (safeNow >= lastObservedHostedTrampolineAtUptimeMs &&
                lastObservedHostedTrampoline != null &&
                normTopPkg != lastObservedHostedTrampoline!!.packageName &&
                (topActivityIsExplicitHostOwn ||
                    !HostedAppIdentityResolver.isStubHostedBy(lastObservedHostedTrampoline!!.packageName, normTopPkg))
            ) {
                lastObservedHostedTrampoline = null
            }

            if (deferredWebApkPending &&
                WebApkIdentityResolver.isWebApkPackage(normTopPkg) &&
                !normTopPkg.contains('@') &&
                normTopPkg.none(Char::isWhitespace)
            ) {
                val winId = deferredWebApkWindowId
                deferredWebApkPending = false
                deferredWebApkWindowId = -1
                activeDeferredWebApkEpoch = 0L
                lastObservedHostedTrampoline = null
                val resolvedApp = AppProfileKey(normTopPkg, safeUid)
                if (winId >= 0) {
                    unmarkUnresolvedWebApkHostWindowLocked(winId)
                    windowTracker.recordApplicationWindow(winId, normTopPkg, safeUid)
                }
                lastObservedWebApkTrampoline = resolvedApp
                lastObservedWebApkTrampolineAtUptimeMs = safeNow
                isConfirmedHomeWithoutPackage = false
                pendingHomeTransition = null
                pendingLaunch = null
                pendingStartingWindowBind = null
                currentForegroundPackage = normTopPkg
                currentForegroundUserId = safeUid
                tier1UpdatedAtUptimeMs = safeNow
                publishStateLocked()
                return PrivilegedTopTaskOutcome(deferredResolvedApp = resolvedApp)
            }

            if (!normTopPkg.contains('@') && normTopPkg.none(Char::isWhitespace)) {
                val activeWinId = if (observedWindows.isNotEmpty()) {
                    WindowSnapshotAnalyzer.resolveActiveApplicationWindow(observedWindows)?.id ?: -1
                } else {
                    lastObservedActiveAppWindowId
                }
                fun hasOtherVisibleConfirmedWindow(
                    excludeWinId: Int,
                    targetApp: AppProfileKey = AppProfileKey(normTopPkg, safeUid),
                ): Boolean = hasOtherWindowMappedToAppLocked(
                    excludeWindowId = excludeWinId,
                    pkg = targetApp.packageName,
                    userId = targetApp.userId,
                    windows = observedWindows,
                )
                val matchedChainIdx = run {
                    if (activeWinId >= 0) {
                        val exact = pendingDualProfileChains.indexOfFirst {
                            it.packageName == normTopPkg &&
                                it.targetWindowId == activeWinId &&
                                !hasOtherVisibleConfirmedWindow(activeWinId)
                        }
                        if (exact >= 0) return@run exact
                        if (windowTracker.packageForApplicationWindow(activeWinId) == normTopPkg &&
                            windowTracker.userIdForApplicationWindow(activeWinId) == safeUid
                        ) {
                            return@run -1
                        }
                    }
                    pendingDualProfileChains.indexOfLast { chain ->
                        chain.packageName == normTopPkg &&
                            (chain.targetWindowId < 0 || !hasOtherVisibleConfirmedWindow(chain.targetWindowId))
                    }
                }
                val matchedChain = if (matchedChainIdx >= 0) {
                    pendingDualProfileChains.removeAt(matchedChainIdx)
                } else {
                    null
                }
                if (matchedChain == null &&
                    activeWinId >= 0 &&
                    windowTracker.packageForApplicationWindow(activeWinId) == normTopPkg &&
                    windowTracker.userIdForApplicationWindow(activeWinId) != safeUid &&
                    hasOtherVisibleConfirmedWindow(activeWinId)
                ) {
                    if (stateDirty) publishStateLocked()
                    return PrivilegedTopTaskOutcome()
                }
                if (matchedChain != null ||
                    (currentForegroundPackage == normTopPkg &&
                        currentForegroundUserId != safeUid &&
                        currentForegroundPackage != normalizedOwn &&
                        currentForegroundPackage !in homePackages)
                ) {
                    val targetWinId = matchedChain?.targetWindowId?.takeIf { it >= 0 } ?: activeWinId
                    val previousUid = matchedChain?.provisionalUserId ?: currentForegroundUserId
                    val targetWinIsActive = targetWinId < 0 ||
                        lastObservedActiveAppWindowId < 0 ||
                        targetWinId == lastObservedActiveAppWindowId
                    val updateTrackerForTarget = targetWinId >= 0 && (
                        matchedChain != null ||
                            windowTracker.packageForApplicationWindow(targetWinId) == null ||
                            windowTracker.packageForApplicationWindow(targetWinId) == normTopPkg
                    )
                    if (updateTrackerForTarget) {
                        unmarkUnresolvedWebApkHostWindowLocked(targetWinId)
                        windowTracker.recordApplicationWindow(targetWinId, normTopPkg, safeUid)
                    }
                    if (targetWinIsActive) {
                        val activeBind = pendingStartingWindowBind
                        if (activeBind != null && activeBind.packageName == normTopPkg) {
                            pendingStartingWindowBind = activeBind.withUserId(safeUid)
                        }
                        val hostedHint = lastObservedHostedTrampoline
                        if (hostedHint != null && hostedHint.packageName == normTopPkg) {
                            lastObservedHostedTrampoline = AppProfileKey(normTopPkg, safeUid)
                        }
                    }
                    if (currentForegroundPackage == normTopPkg &&
                        targetWinIsActive &&
                        currentForegroundUserId != safeUid
                    ) {
                        currentForegroundUserId = safeUid
                        tier1UpdatedAtUptimeMs = maxOf(tier1UpdatedAtUptimeMs, safeNow)
                    }
                    publishStateLocked()
                    return if (safeUid != previousUid) {
                        PrivilegedTopTaskOutcome(
                            correctedWorkProfileApp = AppProfileKey(normTopPkg, safeUid),
                            correctedPreviousUserId = previousUid,
                            correctedChainId = matchedChain?.chainId ?: 0L,
                            targetWindowIsActive = targetWinIsActive,
                        )
                    } else if (matchedChain != null) {
                        PrivilegedTopTaskOutcome(
                            confirmedChainId = matchedChain.chainId,
                            confirmedResolvedUserId = safeUid,
                            targetWindowIsActive = targetWinIsActive,
                        )
                    } else {
                        PrivilegedTopTaskOutcome(targetWindowIsActive = targetWinIsActive)
                    }
                }
            }

            if (stateDirty) publishStateLocked()
            return PrivilegedTopTaskOutcome()
        }
    }

    fun onExternalDualProfileResolved(
        packageName: String,
        resolvedUserId: Int,
        nowUptimeMs: Long,
        expectedWindowId: Int,
        expectedEpoch: Long,
        windows: List<ObservedWindow> = emptyList(),
    ): DualProfileResolutionOutcome? {
        val normPkg = packageName.trim()
        if (normPkg.isEmpty() ||
            normPkg.contains('@') ||
            normPkg.any(Char::isWhitespace) ||
            resolvedUserId < 0 ||
            expectedEpoch <= 0L
        ) {
            return null
        }
        val safeNow = nowUptimeMs.coerceAtLeast(0L)
        synchronized(stateLock) {
            if (windows.isNotEmpty()) {
                windowTracker.observeWindowsSnapshot(windows)
                lastObservedActiveAppWindowId = WindowSnapshotAnalyzer.resolveActiveApplicationWindow(windows)?.id ?: -1
            }
            val staleDirty = expireStaleStateLocked(safeNow)
            prunePendingDualProfileChainsLocked(windows, safeNow)
            val chainIdx = pendingDualProfileChains.indexOfFirst {
                it.packageName == normPkg &&
                    it.activeEpoch == expectedEpoch &&
                    (expectedWindowId < 0 || it.targetWindowId == expectedWindowId)
            }
            if (chainIdx < 0) {
                if (staleDirty) publishStateLocked()
                return null
            }
            val chain = pendingDualProfileChains[chainIdx]
            val effectiveResolvedUid = if (chain.taintedByLaterSamePkgProvenLaunch) {
                if (chain.wasStartingWindow) {
                    if (staleDirty) publishStateLocked()
                    return null
                }
                chain.provisionalUserId
            } else {
                if (chain.wasStartingWindow && resolvedUserId != AppProfileKey.PERSONAL_USER_ID) {
                    if (staleDirty) publishStateLocked()
                    return null
                }
                resolvedUserId
            }
            pendingDualProfileChains.removeAt(chainIdx)
            val previousUid = chain.provisionalUserId
            val targetWinId = chain.targetWindowId
            val targetWinIsActive = targetWinId < 0 ||
                lastObservedActiveAppWindowId < 0 ||
                targetWinId == lastObservedActiveAppWindowId
            if (targetWinId >= 0) {
                unmarkUnresolvedWebApkHostWindowLocked(targetWinId)
                windowTracker.recordApplicationWindow(targetWinId, normPkg, effectiveResolvedUid)
            }
            if (targetWinIsActive) {
                val activeBind = pendingStartingWindowBind
                if (activeBind != null && activeBind.packageName == normPkg) {
                    pendingStartingWindowBind = activeBind.withUserId(effectiveResolvedUid)
                }
                val hostedHint = lastObservedHostedTrampoline
                if (hostedHint != null && hostedHint.packageName == normPkg) {
                    lastObservedHostedTrampoline = AppProfileKey(normPkg, effectiveResolvedUid)
                }
            }
            if (currentForegroundPackage == normPkg &&
                targetWinIsActive &&
                currentForegroundUserId != effectiveResolvedUid
            ) {
                currentForegroundUserId = effectiveResolvedUid
                tier1UpdatedAtUptimeMs = maxOf(tier1UpdatedAtUptimeMs, safeNow)
            }
            publishStateLocked()
            return if (effectiveResolvedUid != previousUid) {
                DualProfileResolutionOutcome(
                    correctedApp = AppProfileKey(normPkg, effectiveResolvedUid),
                    previousUserId = previousUid,
                    resolvedUserId = effectiveResolvedUid,
                    chainId = chain.chainId,
                    targetWindowIsActive = targetWinIsActive,
                )
            } else {
                DualProfileResolutionOutcome(
                    correctedApp = null,
                    previousUserId = previousUid,
                    resolvedUserId = effectiveResolvedUid,
                    chainId = chain.chainId,
                    confirmedChainId = chain.chainId,
                    targetWindowIsActive = targetWinIsActive,
                )
            }
        }
    }

    fun onExternalWebApkResolved(
        webApkApp: AppProfileKey,
        nowUptimeMs: Long,
        expectedWindowId: Int? = null,
        expectedEpoch: Long? = null,
    ): AppProfileKey? {
        if (!WebApkIdentityResolver.isWebApkPackage(webApkApp.packageName)) return null
        val safeNow = nowUptimeMs.coerceAtLeast(0L)
        synchronized(stateLock) {
            val stateDirty = expireStaleStateLocked(safeNow)
            if (!deferredWebApkPending ||
                (expectedWindowId != null && deferredWebApkWindowId != expectedWindowId) ||
                (expectedEpoch != null && (expectedEpoch <= 0L || activeDeferredWebApkEpoch != expectedEpoch))
            ) {
                if (stateDirty) publishStateLocked()
                return null
            }
            val winId = deferredWebApkWindowId
            deferredWebApkPending = false
            deferredWebApkWindowId = -1
            activeDeferredWebApkEpoch = 0L
            if (winId >= 0) {
                unmarkUnresolvedWebApkHostWindowLocked(winId)
                windowTracker.recordApplicationWindow(winId, webApkApp.packageName, webApkApp.userId)
            }
            lastObservedWebApkTrampoline = webApkApp
            lastObservedWebApkTrampolineAtUptimeMs = safeNow
            lastObservedHostedTrampoline = null
            isConfirmedHomeWithoutPackage = false
            pendingHomeTransition = null
            pendingLaunch = null
            pendingStartingWindowBind = null
            currentForegroundPackage = webApkApp.packageName
            currentForegroundUserId = webApkApp.userId
            tier1UpdatedAtUptimeMs = safeNow
            publishStateLocked()
            return webApkApp
        }
    }

    fun onPackagesInvalidated(vararg packages: String?) {
        synchronized(stateLock) {
            var changed = false
            for (raw in packages) {
                val pkg = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                windowTracker.removePackage(pkg)
                if (currentForegroundPackage == pkg) {
                    currentForegroundPackage = null
                    currentForegroundUserId = AppProfileKey.PERSONAL_USER_ID
                    changed = true
                }
                if (pendingLaunch?.targetPackage == pkg) {
                    pendingLaunch = null
                    changed = true
                }
                if (pendingStartingWindowBind?.packageName == pkg) {
                    pendingStartingWindowBind = null
                }
                if (lastObservedWebApkTrampoline?.packageName == pkg) {
                    lastObservedWebApkTrampoline = null
                }
                if (lastObservedHostedTrampoline?.packageName == pkg) {
                    lastObservedHostedTrampoline = null
                }
                if (shizukuTopTaskPackage == pkg) {
                    shizukuTopTaskPackage = null
                    shizukuTopTaskUserId = AppProfileKey.PERSONAL_USER_ID
                    shizukuTopTaskVisible = false
                    shizukuTopTaskIsWebApkHost = false
                    shizukuTopTaskIsHostedStub = false
                    shizukuTopTaskIsExplicitHostOwn = false
                }
                pendingDualProfileChains.removeAll { it.packageName == pkg }
            }
            if (changed) {
                publishStateLocked()
            }
        }
    }

    fun onAppsInvalidated(vararg apps: AppProfileKey) {
        synchronized(stateLock) {
            var changed = false
            for (app in apps) {
                windowTracker.removeApp(app.packageName, app.userId)
                if (currentForegroundPackage == app.packageName && currentForegroundUserId == app.userId) {
                    currentForegroundPackage = null
                    currentForegroundUserId = AppProfileKey.PERSONAL_USER_ID
                    changed = true
                }
                if (pendingLaunch?.targetPackage == app.packageName && pendingLaunch?.targetUserId == app.userId) {
                    pendingLaunch = null
                    changed = true
                }
                if (pendingStartingWindowBind?.packageName == app.packageName &&
                    pendingStartingWindowBind?.userId == app.userId
                ) {
                    pendingStartingWindowBind = null
                }
                if (lastObservedWebApkTrampoline == app) {
                    lastObservedWebApkTrampoline = null
                }
                if (lastObservedHostedTrampoline == app) {
                    lastObservedHostedTrampoline = null
                }
                if (shizukuTopTaskPackage == app.packageName && shizukuTopTaskUserId == app.userId) {
                    shizukuTopTaskPackage = null
                    shizukuTopTaskUserId = AppProfileKey.PERSONAL_USER_ID
                    shizukuTopTaskVisible = false
                    shizukuTopTaskIsWebApkHost = false
                    shizukuTopTaskIsHostedStub = false
                    shizukuTopTaskIsExplicitHostOwn = false
                }
                pendingDualProfileChains.removeAll {
                    it.packageName == app.packageName && it.provisionalUserId == app.userId
                }
            }
            if (changed) {
                publishStateLocked()
            }
        }
    }

    fun clear() {
        synchronized(stateLock) {
            windowTracker.clear()
            currentForegroundPackage = null
            currentForegroundUserId = AppProfileKey.PERSONAL_USER_ID
            tier1UpdatedAtUptimeMs = 0L
            pendingLaunch = null
            pendingStartingWindowBind = null
            pendingHomeTransition = null
            isConfirmedHomeWithoutPackage = false
            deferredWebApkPending = false
            deferredWebApkWindowId = -1
            deferredWebApkAtUptimeMs = 0L
            activeDeferredWebApkEpoch = 0L
            clearUnresolvedWebApkHostWindowsLocked()
            lastObservedActiveAppWindowId = -1
            lastObservedWebApkTrampoline = null
            lastObservedWebApkTrampolineAtUptimeMs = 0L
            lastObservedHostedTrampoline = null
            lastObservedHostedTrampolineAtUptimeMs = 0L
            shizukuTopTaskPackage = null
            shizukuTopTaskUserId = AppProfileKey.PERSONAL_USER_ID
            shizukuTopTaskVisible = false
            shizukuTopTaskIsWebApkHost = false
            shizukuTopTaskIsHostedStub = false
            shizukuTopTaskIsExplicitHostOwn = false
            shizukuTopTaskUpdatedAtUptimeMs = 0L
            pendingDualProfileChains.clear()
            publishStateLocked()
        }
    }

    private fun isShizukuFreshLocked(nowUptimeMs: Long): Boolean =
        shizukuTopTaskPackage != null &&
            nowUptimeMs >= shizukuTopTaskUpdatedAtUptimeMs &&
            (nowUptimeMs - shizukuTopTaskUpdatedAtUptimeMs) <= shizukuFreshTtlMs

    private fun isTrampolineHintFreshLocked(nowUptimeMs: Long): Boolean =
        lastObservedWebApkTrampoline != null &&
            nowUptimeMs >= lastObservedWebApkTrampolineAtUptimeMs &&
            (nowUptimeMs - lastObservedWebApkTrampolineAtUptimeMs) <= webApkHintTtlMs

    private fun isHostedTrampolineFreshLocked(nowUptimeMs: Long): Boolean =
        lastObservedHostedTrampoline != null &&
            nowUptimeMs >= lastObservedHostedTrampolineAtUptimeMs &&
            (nowUptimeMs - lastObservedHostedTrampolineAtUptimeMs) <= hostedAppHintTtlMs

    private fun isHostedContextForAnalyzerLocked(
        hostPkg: String,
        eventClassName: String?,
        eventWindowId: Int,
        activePending: PendingLaunchState?,
        nowUptimeMs: Long,
    ): Boolean {
        if (HostedAppIdentityResolver.resolveHostedStubFromComponent(hostPkg, eventClassName) != null) {
            return true
        }
        if (HostedAppIdentityResolver.isExplicitHostOwnActivityClass(hostPkg, eventClassName)) {
            return false
        }
        if (activePending != null &&
            HostedAppIdentityResolver.isStubHostedBy(activePending.targetPackage, hostPkg) &&
            (eventWindowId < 0 || !activePending.wasPreLaunchWindow(eventWindowId))
        ) {
            return true
        }
        if (eventWindowId >= 0 &&
            HostedAppIdentityResolver.isStubHostedBy(
                windowTracker.packageForApplicationWindow(eventWindowId),
                hostPkg,
            )
        ) {
            return true
        }
        if (isHostedTrampolineFreshLocked(nowUptimeMs) &&
            HostedAppIdentityResolver.isStubHostedBy(lastObservedHostedTrampoline?.packageName, hostPkg)
        ) {
            return true
        }
        if (shizukuTopTaskVisible &&
            isShizukuFreshLocked(nowUptimeMs) &&
            HostedAppIdentityResolver.isStubHostedBy(shizukuTopTaskPackage, hostPkg)
        ) {
            return true
        }
        return HostedAppIdentityResolver.isStubHostedBy(currentForegroundPackage, hostPkg)
    }

    private fun isHostedStubAllowedInProfileLocked(
        stubPkg: String,
        userId: Int,
        knownValidForegroundApps: Set<AppProfileKey>?,
        knownValidForegroundPackages: Set<String>?,
        hasDirectProofForUser: Boolean,
    ): Boolean {
        if (userId < 0) return false
        if (knownValidForegroundApps != null) {
            return AppProfileKey(stubPkg, userId) in knownValidForegroundApps
        }
        if (knownValidForegroundPackages != null) {
            return stubPkg in knownValidForegroundPackages
        }
        return hasDirectProofForUser
    }

    private fun resolveUniqueUserIdFromApps(
        knownValidForegroundApps: Set<AppProfileKey>?,
        packageName: String,
    ): Int? {
        if (knownValidForegroundApps == null) return null
        var foundUid: Int? = null
        for (app in knownValidForegroundApps) {
            if (app.packageName == packageName) {
                if (foundUid != null && foundUid != app.userId) return null
                foundUid = app.userId
            }
        }
        return foundUid
    }

    private fun explicitUserIdOrResolved(
        explicitUserId: Int?,
        pkg: String,
        uniqueProfileUserIdResolver: ((String) -> Int?)?,
        knownValidForegroundApps: Set<AppProfileKey>?,
    ): Int = explicitUserId?.takeIf { it >= 0 }
        ?: uniqueProfileUserIdResolver?.invoke(pkg)?.takeIf { it >= 0 }
        ?: resolveUniqueUserIdFromApps(knownValidForegroundApps, pkg)
        ?: AppProfileKey.PERSONAL_USER_ID

    private fun resolveHostedCandidateUserIdLocked(
        candidatePkg: String,
        matchedStub: String,
        explicitUserId: Int?,
        activePending: PendingLaunchState?,
        eventWindowId: Int,
        uniqueProfileUserIdResolver: ((String) -> Int?)?,
        knownValidForegroundApps: Set<AppProfileKey>?,
        safeNow: Long,
        windows: List<ObservedWindow> = emptyList(),
        matchedWindowKind: WindowKind? = null,
        eventClassName: String? = null,
        isMultiProfile: Boolean = false,
    ): Int {
        if (explicitUserId != null) return explicitUserId
        if (activePending != null && (eventWindowId < 0 || !activePending.wasPreLaunchWindow(eventWindowId))) {
            if (activePending.targetPackage == matchedStub || activePending.targetPackage == candidatePkg) {
                return activePending.targetUserId
            }
            if (activePending.primaryTargetPackage == matchedStub || activePending.primaryTargetPackage == candidatePkg) {
                return activePending.primaryTargetUserId
            }
        }
        if (eventWindowId >= 0) {
            val mappedPkg = windowTracker.packageForApplicationWindow(eventWindowId)
            if (mappedPkg == matchedStub ||
                mappedPkg == candidatePkg ||
                HostedAppIdentityResolver.isStubHostedBy(mappedPkg, candidatePkg)
            ) {
                return windowTracker.userIdForApplicationWindow(eventWindowId)
            }
        }
        if (isHostedTrampolineFreshLocked(safeNow) &&
            lastObservedHostedTrampoline?.packageName == matchedStub
        ) {
            return lastObservedHostedTrampoline!!.userId
        }
        if (shizukuTopTaskVisible &&
            isShizukuFreshLocked(safeNow) &&
            (shizukuTopTaskPackage == matchedStub || shizukuTopTaskPackage == candidatePkg)
        ) {
            val blockedByOtherWin = isMultiProfile &&
                matchedWindowKind == WindowKind.APPLICATION &&
                eventWindowId >= 0 &&
                windowTracker.packageForApplicationWindow(eventWindowId) == null &&
                hasOtherWindowMappedToAppLocked(
                    excludeWindowId = eventWindowId,
                    pkg = shizukuTopTaskPackage!!,
                    userId = shizukuTopTaskUserId,
                    windows = windows,
                )
            if (!blockedByOtherWin) {
                return shizukuTopTaskUserId
            }
        }
        uniqueProfileUserIdResolver?.invoke(candidatePkg)?.takeIf { it >= 0 }?.let { return it }
        resolveUniqueUserIdFromApps(knownValidForegroundApps, candidatePkg)?.let { return it }
        if (currentForegroundPackage == matchedStub || currentForegroundPackage == candidatePkg) {
            val fgPkg = currentForegroundPackage!!
            if (canInheritCurrentForegroundUserIdLocked(
                    targetPkg = fgPkg,
                    eventWindowId = eventWindowId,
                    windows = windows,
                    matchedWindowKind = matchedWindowKind,
                    eventClassName = eventClassName,
                    isMultiProfile = isMultiProfile,
                )
            ) {
                return currentForegroundUserId
            }
        }
        return uniqueProfileUserIdResolver?.invoke(matchedStub)?.takeIf { it >= 0 }
            ?: resolveUniqueUserIdFromApps(knownValidForegroundApps, matchedStub)
            ?: AppProfileKey.PERSONAL_USER_ID
    }

    private fun isUnresolvedWebApkHostWindowLocked(windowId: Int): Boolean {
        if (windowId < 0) return false
        for (i in 0 until unresolvedWebApkHostWinCount) {
            if (unresolvedWebApkHostWinIds[i] == windowId) return true
        }
        return false
    }

    private fun markUnresolvedWebApkHostWindowLocked(windowId: Int) {
        if (windowId < 0) return
        if (!WebApkIdentityResolver.isWebApkPackage(windowTracker.packageForApplicationWindow(windowId))) {
            windowTracker.clearPackageForWindow(windowId)
        }
        val tick = ++unresolvedWebApkHostTickCounter
        for (i in 0 until unresolvedWebApkHostWinCount) {
            if (unresolvedWebApkHostWinIds[i] == windowId) {
                unresolvedWebApkHostWinTicks[i] = tick
                return
            }
        }
        if (unresolvedWebApkHostWinCount < MAX_UNRESOLVED_WEBAPK_HOST_WINDOWS) {
            unresolvedWebApkHostWinIds[unresolvedWebApkHostWinCount] = windowId
            unresolvedWebApkHostWinTicks[unresolvedWebApkHostWinCount] = tick
            unresolvedWebApkHostWinCount++
            return
        }
        var minIdx = 0
        var minTick = unresolvedWebApkHostWinTicks[0]
        for (i in 1 until unresolvedWebApkHostWinCount) {
            if (unresolvedWebApkHostWinTicks[i] < minTick) {
                minTick = unresolvedWebApkHostWinTicks[i]
                minIdx = i
            }
        }
        unresolvedWebApkHostWinIds[minIdx] = windowId
        unresolvedWebApkHostWinTicks[minIdx] = tick
    }

    private fun unmarkUnresolvedWebApkHostWindowLocked(windowId: Int) {
        if (windowId < 0) return
        for (i in 0 until unresolvedWebApkHostWinCount) {
            if (unresolvedWebApkHostWinIds[i] == windowId) {
                val last = unresolvedWebApkHostWinCount - 1
                unresolvedWebApkHostWinIds[i] = unresolvedWebApkHostWinIds[last]
                unresolvedWebApkHostWinTicks[i] = unresolvedWebApkHostWinTicks[last]
                unresolvedWebApkHostWinCount = last
                return
            }
        }
    }

    private fun clearUnresolvedWebApkHostWindowsLocked() {
        unresolvedWebApkHostWinIds.fill(0)
        unresolvedWebApkHostWinTicks.fill(0L)
        unresolvedWebApkHostWinCount = 0
        unresolvedWebApkHostTickCounter = 0L
    }

    private fun observeAndPruneUnresolvedWebApkHostWindowsLocked(
        windows: List<ObservedWindow>,
        nowUptimeMs: Long,
    ): Boolean {
        if (windows.isEmpty()) return false
        lastObservedActiveAppWindowId = WindowSnapshotAnalyzer.resolveActiveApplicationWindow(windows)?.id ?: -1
        val graceActive = deferredWebApkPending &&
            deferredWebApkWindowId >= 0 &&
            nowUptimeMs >= deferredWebApkAtUptimeMs &&
            (nowUptimeMs - deferredWebApkAtUptimeMs) <= webApkHintTtlMs
        var i = 0
        while (i < unresolvedWebApkHostWinCount) {
            val winId = unresolvedWebApkHostWinIds[i]
            var hasAppWindow = false
            var hasNonAppWindowWithSameId = false
            for (j in 0 until windows.size) {
                val w = windows[j]
                if (w.id == winId) {
                    if (w.kind == WindowKind.APPLICATION) {
                        hasAppWindow = true
                        break
                    } else {
                        hasNonAppWindowWithSameId = true
                    }
                }
            }
            val keepByGrace = graceActive && deferredWebApkWindowId == winId && !hasNonAppWindowWithSameId
            if (hasAppWindow || keepByGrace) {
                i++
            } else {
                val last = unresolvedWebApkHostWinCount - 1
                unresolvedWebApkHostWinIds[i] = unresolvedWebApkHostWinIds[last]
                unresolvedWebApkHostWinTicks[i] = unresolvedWebApkHostWinTicks[last]
                unresolvedWebApkHostWinCount = last
            }
        }
        return resolveActiveUnresolvedWebApkHostWindowIdLocked() != state.activeUnresolvedWebApkHostWindowId
    }

    private fun resolveActiveUnresolvedWebApkHostWindowIdLocked(): Int {
        if (currentForegroundPackage != null || isConfirmedHomeWithoutPackage) return -1
        if (lastObservedActiveAppWindowId >= 0 &&
            isUnresolvedWebApkHostWindowLocked(lastObservedActiveAppWindowId)
        ) {
            return lastObservedActiveAppWindowId
        }
        if (lastObservedActiveAppWindowId < 0 && deferredWebApkPending && deferredWebApkWindowId >= 0) {
            return deferredWebApkWindowId
        }
        return -1
    }

    private fun resolveUnresolvedWebApkHostWindowForEventLocked(
        eventWindowId: Int,
        matchedWindowKind: WindowKind?,
        windows: List<ObservedWindow>,
    ): Int {
        if (eventWindowId >= 0 && isUnresolvedWebApkHostWindowLocked(eventWindowId)) {
            return eventWindowId
        }
        if (eventWindowId >= 0 && windowTracker.packageForApplicationWindow(eventWindowId) != null) {
            return -1
        }
        if (matchedWindowKind == null) {
            return WindowSnapshotAnalyzer.resolveActiveApplicationWindow(windows)
                ?.id
                ?.takeIf { isUnresolvedWebApkHostWindowLocked(it) }
                ?: -1
        }
        if (matchedWindowKind == WindowKind.APPLICATION && eventWindowId >= 0) {
            val eventWin = windows.firstOrNull { it.id == eventWindowId } ?: return -1
            val eventArea = eventWin.bounds.width.toLong() * eventWin.bounds.height.toLong()
            if (eventArea <= 0L) return -1
            for (i in 0 until windows.size) {
                val hostWin = windows[i]
                if (hostWin.id == eventWindowId ||
                    hostWin.kind != WindowKind.APPLICATION ||
                    !isUnresolvedWebApkHostWindowLocked(hostWin.id)
                ) {
                    continue
                }
                val hostArea = hostWin.bounds.width.toLong() * hostWin.bounds.height.toLong()
                if (hostArea <= 0L) continue
                val overlap = eventWin.bounds.intersect(hostWin.bounds) ?: continue
                val overlapArea = overlap.width.toLong() * overlap.height.toLong()
                val minArea = minOf(eventArea, hostArea)
                if (overlapArea * 2L >= minArea) {
                    return hostWin.id
                }
            }
        }
        return -1
    }

    private fun resolveWebApkForUnresolvedHostLocked(
        activePending: PendingLaunchState?,
        hostWindowId: Int,
        windows: List<ObservedWindow>,
        nowUptimeMs: Long,
        uniqueInstalledWebApkResolver: (() -> AppProfileKey?)?,
    ): AppProfileKey? {
        if (activePending != null &&
            WebApkIdentityResolver.isWebApkPackage(activePending.targetPackage) &&
            (hostWindowId < 0 || !activePending.wasPreLaunchWindow(hostWindowId))
        ) {
            return AppProfileKey(activePending.targetPackage, activePending.targetUserId)
        }
        if (hostWindowId >= 0) {
            val mappedPkg = windowTracker.packageForApplicationWindow(hostWindowId)
            if (WebApkIdentityResolver.isWebApkPackage(mappedPkg)) {
                return AppProfileKey(mappedPkg!!, windowTracker.userIdForApplicationWindow(hostWindowId))
            }
        }
        if (isTrampolineHintFreshLocked(nowUptimeMs)) {
            return lastObservedWebApkTrampoline
        }
        val shizukuPkg = shizukuTopTaskPackage
        if (shizukuTopTaskVisible &&
            isShizukuFreshLocked(nowUptimeMs) &&
            WebApkIdentityResolver.isWebApkPackage(shizukuPkg) &&
            (windows.isEmpty() || WindowSnapshotAnalyzer.resolveActiveApplicationWindow(windows)?.id == hostWindowId)
        ) {
            return AppProfileKey(shizukuPkg!!, shizukuTopTaskUserId)
        }
        return uniqueInstalledWebApkResolver?.invoke()
    }

    private fun deferUnresolvedWebApkLocked(
        targetHostWinId: Int,
        eventWindowId: Int,
        windows: List<ObservedWindow>,
        homePackages: Set<String>,
        prevFg: String?,
        prevUid: Int,
        matchedWindowKind: WindowKind?,
        safeNow: Long,
    ): ForegroundWinEventOutcome {
        if (targetHostWinId >= 0) {
            markUnresolvedWebApkHostWindowLocked(targetHostWinId)
        }
        val activeAppWin = WindowSnapshotAnalyzer.resolveActiveApplicationWindow(windows)
        val hostIsActiveOrWindowless = windows.isEmpty() ||
            activeAppWin == null ||
            activeAppWin.id == targetHostWinId ||
            (eventWindowId >= 0 && activeAppWin.id == eventWindowId) ||
            isUnresolvedWebApkHostWindowLocked(activeAppWin.id)
        val prevWasHome = isConfirmedHomeWithoutPackage || (prevFg != null && prevFg in homePackages)
        if (hostIsActiveOrWindowless) {
            currentForegroundPackage = null
            currentForegroundUserId = AppProfileKey.PERSONAL_USER_ID
            isConfirmedHomeWithoutPackage = false
            pendingHomeTransition = null
            tier1UpdatedAtUptimeMs = safeNow
        }
        deferredWebApkPending = true
        deferredWebApkWindowId = targetHostWinId
        deferredWebApkAtUptimeMs = safeNow
        val epoch = ++deferredWebApkEpochCounter
        activeDeferredWebApkEpoch = epoch
        publishStateLocked()
        return ForegroundWinEventOutcome(
            packageName = currentForegroundPackage,
            prevForeground = prevFg,
            reason = WindowSnapshotAnalyzer.REASON_DEFERRED_WEBAPK_DISAMBIGUATION,
            matchedWindowKind = matchedWindowKind,
            shouldPropagateToMru = false,
            shouldNotifyHomeState = hostIsActiveOrWindowless && prevWasHome,
            enteredOwnOrHome = false,
            userId = currentForegroundUserId,
            prevUserId = prevUid,
            requiresAsyncWebApkRefresh = true,
            shouldClearExternalForegroundInMru = hostIsActiveOrWindowless &&
                !WebApkIdentityResolver.isWebApkPackage(prevFg),
            deferredWebApkWindowId = targetHostWinId,
            deferredWebApkEpoch = epoch,
        )
    }

    private fun isChromeWebApkDialogContextLocked(
        eventWindowId: Int,
        nowUptimeMs: Long,
        windows: List<ObservedWindow>,
    ): Boolean {
        val mapped = if (eventWindowId >= 0) windowTracker.packageForApplicationWindow(eventWindowId) else null
        if (WebApkIdentityResolver.isWebApkPackage(mapped)) return true
        if (isDeferredWebApkDialogLocked(eventWindowId, nowUptimeMs)) return true
        val matchingWinKind = if (eventWindowId >= 0) {
            windows.firstOrNull { it.id == eventWindowId }?.kind
        } else {
            null
        }
        if (resolveUnresolvedWebApkHostWindowForEventLocked(eventWindowId, matchingWinKind, windows) >= 0) {
            return true
        }
        return WebApkIdentityResolver.isWebApkPackage(currentForegroundPackage)
    }

    private fun isDeferredWebApkDialogLocked(eventWindowId: Int, nowUptimeMs: Long): Boolean {
        if (!deferredWebApkPending) return false
        if (nowUptimeMs < deferredWebApkAtUptimeMs || (nowUptimeMs - deferredWebApkAtUptimeMs) > webApkHintTtlMs) {
            return false
        }
        return eventWindowId == deferredWebApkWindowId ||
            currentForegroundPackage == null ||
            WebApkIdentityResolver.isWebApkPackage(currentForegroundPackage)
    }

    private fun isDeferredWebApkConflict(windowId: Int, candidatePkg: String?): Boolean =
        (deferredWebApkPending && deferredWebApkWindowId == windowId) ||
            (isUnresolvedWebApkHostWindowLocked(windowId) && !WebApkIdentityResolver.isWebApkPackage(candidatePkg))

    private fun resolveWebApkFromHintsLocked(
        activePending: PendingLaunchState?,
        eventWindowId: Int,
        nowUptimeMs: Long,
        uniqueInstalledWebApkResolver: (() -> AppProfileKey?)?,
        windows: List<ObservedWindow>,
    ): AppProfileKey? {
        if (activePending != null &&
            WebApkIdentityResolver.isWebApkPackage(activePending.targetPackage) &&
            (eventWindowId < 0 || !activePending.wasPreLaunchWindow(eventWindowId))
        ) {
            return AppProfileKey(activePending.targetPackage, activePending.targetUserId)
        }
        if (eventWindowId >= 0) {
            val mappedPkg = windowTracker.packageForApplicationWindow(eventWindowId)
            if (WebApkIdentityResolver.isWebApkPackage(mappedPkg)) {
                return AppProfileKey(mappedPkg!!, windowTracker.userIdForApplicationWindow(eventWindowId))
            }
        }
        if (isTrampolineHintFreshLocked(nowUptimeMs)) {
            return lastObservedWebApkTrampoline
        }
        val shizukuPkg = shizukuTopTaskPackage
        if (shizukuTopTaskVisible &&
            isShizukuFreshLocked(nowUptimeMs) &&
            WebApkIdentityResolver.isWebApkPackage(shizukuPkg)
        ) {
            return AppProfileKey(shizukuPkg!!, shizukuTopTaskUserId)
        }
        val currentFg = currentForegroundPackage
        if (WebApkIdentityResolver.isWebApkPackage(currentFg) &&
            (eventWindowId < 0 || !isUnresolvedWebApkHostWindowLocked(eventWindowId))
        ) {
            val mappedAtWin = if (eventWindowId >= 0) windowTracker.packageForApplicationWindow(eventWindowId) else null
            val otherWindowMappedToCurrentFg = windows.any {
                it.kind == WindowKind.APPLICATION &&
                    it.id != eventWindowId &&
                    windowTracker.packageForApplicationWindow(it.id) == currentFg
            }
            if ((mappedAtWin == null || mappedAtWin == currentFg) && !otherWindowMappedToCurrentFg) {
                return AppProfileKey(currentFg!!, currentForegroundUserId)
            }
        }
        return uniqueInstalledWebApkResolver?.invoke()
    }

    private fun resolveUserIdLocked(
        resolvedPkg: String,
        activePending: PendingLaunchState?,
        eventWindowId: Int,
        uniqueProfileUserIdResolver: ((String) -> Int?)?,
        nowUptimeMs: Long,
        knownValidForegroundApps: Set<AppProfileKey>? = null,
        windows: List<ObservedWindow> = emptyList(),
        matchedWindowKind: WindowKind? = null,
        eventClassName: String? = null,
        isMultiProfile: Boolean = false,
    ): Int {
        if (activePending != null && (eventWindowId < 0 || !activePending.wasPreLaunchWindow(eventWindowId))) {
            if (activePending.targetPackage == resolvedPkg) {
                return activePending.targetUserId
            }
            if (activePending.primaryTargetPackage == resolvedPkg) {
                return activePending.primaryTargetUserId
            }
        }
        uniqueProfileUserIdResolver?.invoke(resolvedPkg)?.takeIf { it >= 0 }?.let { return it }
        resolveUniqueUserIdFromApps(knownValidForegroundApps, resolvedPkg)?.let { return it }
        if (eventWindowId >= 0 && windowTracker.packageForApplicationWindow(eventWindowId) == resolvedPkg) {
            return windowTracker.userIdForApplicationWindow(eventWindowId)
        }
        if (shizukuTopTaskVisible &&
            isShizukuFreshLocked(nowUptimeMs) &&
            shizukuTopTaskPackage == resolvedPkg
        ) {
            val blockedByOtherWin = isMultiProfile &&
                matchedWindowKind == WindowKind.APPLICATION &&
                eventWindowId >= 0 &&
                windowTracker.packageForApplicationWindow(eventWindowId) == null &&
                hasOtherWindowMappedToAppLocked(
                    excludeWindowId = eventWindowId,
                    pkg = resolvedPkg,
                    userId = shizukuTopTaskUserId,
                    windows = windows,
                )
            if (!blockedByOtherWin) {
                return shizukuTopTaskUserId
            }
        }
        if (currentForegroundPackage == resolvedPkg &&
            canInheritCurrentForegroundUserIdLocked(
                targetPkg = resolvedPkg,
                eventWindowId = eventWindowId,
                windows = windows,
                matchedWindowKind = matchedWindowKind,
                eventClassName = eventClassName,
                isMultiProfile = isMultiProfile,
            )
        ) {
            return currentForegroundUserId
        }
        return AppProfileKey.PERSONAL_USER_ID
    }

    private fun hasMultipleProfiles(
        pkg: String,
        knownValidForegroundApps: Set<AppProfileKey>?,
        dualSecondaryProfileUserIdResolver: ((String) -> Int?)?,
    ): Boolean {
        if (dualSecondaryProfileUserIdResolver?.invoke(pkg)?.let { it > 0 } == true) return true
        if (knownValidForegroundApps == null) return false
        var firstUid: Int? = null
        for (app in knownValidForegroundApps) {
            if (app.packageName == pkg) {
                if (firstUid != null && firstUid != app.userId) return true
                firstUid = app.userId
            }
        }
        return false
    }

    private fun hasOtherWindowMappedToAppLocked(
        excludeWindowId: Int,
        pkg: String,
        userId: Int,
        windows: List<ObservedWindow>,
    ): Boolean {
        for (i in 0 until windows.size) {
            val w = windows[i]
            if (w.kind != WindowKind.APPLICATION || w.id < 0 || w.id == excludeWindowId) continue
            if (windowTracker.packageForApplicationWindow(w.id) == pkg &&
                windowTracker.userIdForApplicationWindow(w.id) == userId
            ) {
                return true
            }
        }
        return false
    }

    private fun isStackedDialogOverlappingLocked(
        eventWindowId: Int,
        pkg: String,
        userId: Int,
        windows: List<ObservedWindow>,
        eventClassName: String?,
    ): Boolean {
        if (eventWindowId < 0 || windows.isEmpty()) return false
        val eventWin = windows.firstOrNull { it.id == eventWindowId && it.kind == WindowKind.APPLICATION }
            ?: return false
        val eventArea = eventWin.bounds.width.toLong() * eventWin.bounds.height.toLong()
        if (eventArea <= 0L) return false
        val cls = eventClassName?.trim().orEmpty()
        val isExplicitDialog = cls == "android.app.Dialog" || cls == "android.app.AlertDialog"
        for (i in 0 until windows.size) {
            val other = windows[i]
            if (other.id == eventWindowId || other.kind != WindowKind.APPLICATION) continue
            if (windowTracker.packageForApplicationWindow(other.id) != pkg ||
                windowTracker.userIdForApplicationWindow(other.id) != userId
            ) {
                continue
            }
            val otherArea = other.bounds.width.toLong() * other.bounds.height.toLong()
            if (otherArea <= 0L) continue
            val overlap = eventWin.bounds.intersect(other.bounds) ?: continue
            val overlapArea = overlap.width.toLong() * overlap.height.toLong()
            val minArea = minOf(eventArea, otherArea)
            val isStacked = if (isExplicitDialog) {
                overlapArea * 2L >= minArea
            } else {
                eventArea < otherArea && overlapArea * 2L >= eventArea
            }
            if (isStacked) {
                return true
            }
        }
        return false
    }

    private fun canInheritCurrentForegroundUserIdLocked(
        targetPkg: String,
        eventWindowId: Int,
        windows: List<ObservedWindow>,
        matchedWindowKind: WindowKind?,
        eventClassName: String?,
        isMultiProfile: Boolean,
    ): Boolean {
        if (!isMultiProfile) return true
        if (matchedWindowKind != WindowKind.APPLICATION || eventWindowId < 0) return true
        if (windowTracker.packageForApplicationWindow(eventWindowId) != null) return true
        if (windows.isEmpty()) return true
        val activeBind = pendingStartingWindowBind
        if (activeBind != null &&
            activeBind.packageName == targetPkg &&
            activeBind.userId == currentForegroundUserId &&
            !activeBind.wasPreExistingWindow(eventWindowId)
        ) {
            return true
        }
        return isLikelyStartingOrContainerWindowEvent(eventClassName) &&
            isStackedDialogOverlappingLocked(
                eventWindowId,
                targetPkg,
                currentForegroundUserId,
                windows,
                eventClassName,
            )
    }

    private fun prunePendingDualProfileChainsLocked(
        windows: List<ObservedWindow>,
        nowUptimeMs: Long,
    ) {
        if (pendingDualProfileChains.isEmpty()) return
        var i = 0
        while (i < pendingDualProfileChains.size) {
            val chain = pendingDualProfileChains[i]
            val clockBackwards = nowUptimeMs < chain.startedAtUptimeMs ||
                nowUptimeMs < chain.lastObservedAtUptimeMs
            val expired = if (clockBackwards) {
                true
            } else if (chain.wasStartingWindow) {
                val ageFromStart = nowUptimeMs - chain.startedAtUptimeMs
                if (ageFromStart >= MAX_STARTING_WINDOW_CHAIN_TTL_MS) {
                    true
                } else if (windows.isNotEmpty() && chain.targetWindowId >= 0) {
                    windows.none { it.id == chain.targetWindowId && it.kind == WindowKind.APPLICATION }
                } else {
                    ageFromStart >= dualProfilePendingTtlMs
                }
            } else {
                (nowUptimeMs - chain.lastObservedAtUptimeMs) >= dualProfilePendingTtlMs
            }
            if (expired) {
                pendingDualProfileChains.removeAt(i)
            } else {
                i++
            }
        }
    }

    private fun shouldSuppressOriginEvent(
        activePending: PendingLaunchState,
        resolvedPkg: String,
        explicitUserId: Int?,
        eventWindowId: Int,
    ): Boolean {
        if (resolvedPkg != activePending.originPackage) return false
        val samePackageCrossProfile =
            activePending.originPackage == activePending.targetPackage &&
                activePending.originUserId != activePending.targetUserId
        if (samePackageCrossProfile) {
            if (explicitUserId != null && explicitUserId == activePending.originUserId) {
                return eventWindowId < 0 || activePending.wasPreLaunchWindow(eventWindowId)
            }
            return eventWindowId >= 0 && activePending.wasPreLaunchWindow(eventWindowId)
        }
        if (resolvedPkg != activePending.targetPackage) {
            return eventWindowId < 0 || activePending.wasPreLaunchWindow(eventWindowId)
        }
        return false
    }

    private fun expireStaleStateLocked(nowUptimeMs: Long): Boolean {
        var dirty = false
        val pLaunch = pendingLaunch
        if (pLaunch != null && !pLaunch.isActiveAt(nowUptimeMs, pendingLaunchTtlMs)) {
            pendingLaunch = null
            dirty = true
        }
        val pHome = pendingHomeTransition
        if (pHome != null && !pHome.isActiveAt(nowUptimeMs, pendingLaunchTtlMs)) {
            pendingHomeTransition = null
        }
        val pBind = pendingStartingWindowBind
        if (pBind != null && !pBind.isActiveAt(nowUptimeMs)) {
            pendingStartingWindowBind = null
        }
        if (deferredWebApkPending &&
            (nowUptimeMs < deferredWebApkAtUptimeMs || (nowUptimeMs - deferredWebApkAtUptimeMs) > webApkHintTtlMs)
        ) {
            deferredWebApkPending = false
            deferredWebApkWindowId = -1
            activeDeferredWebApkEpoch = 0L
            dirty = true
        }
        if (lastObservedWebApkTrampoline != null &&
            (nowUptimeMs < lastObservedWebApkTrampolineAtUptimeMs ||
                (nowUptimeMs - lastObservedWebApkTrampolineAtUptimeMs) > webApkHintTtlMs)
        ) {
            lastObservedWebApkTrampoline = null
        }
        if (lastObservedHostedTrampoline != null &&
            (nowUptimeMs < lastObservedHostedTrampolineAtUptimeMs ||
                (nowUptimeMs - lastObservedHostedTrampolineAtUptimeMs) > hostedAppHintTtlMs)
        ) {
            lastObservedHostedTrampoline = null
        }
        return dirty
    }

    private fun publishStateLocked() {
        state = ForegroundCoordinatorState(
            currentForegroundPackage = currentForegroundPackage,
            tier1UpdatedAtUptimeMs = tier1UpdatedAtUptimeMs,
            pendingLaunch = pendingLaunch,
            isConfirmedHomeWithoutPackage = isConfirmedHomeWithoutPackage,
            currentForegroundUserId = currentForegroundUserId,
            pendingDeferredWebApkWindowId = if (deferredWebApkPending) deferredWebApkWindowId else -1,
            activeUnresolvedWebApkHostWindowId = resolveActiveUnresolvedWebApkHostWindowIdLocked(),
        )
    }

    private fun isAllowedForegroundApp(
        pkg: String,
        userId: Int,
        ownPackageName: String,
        homePackages: Set<String>,
        knownNonAppPackages: Set<String>,
        knownValidForegroundPackages: Set<String>?,
        knownValidForegroundApps: Set<AppProfileKey>?,
    ): Boolean {
        if (pkg == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE) return false
        val normalizedOwn = ownPackageName.trim()
        if (normalizedOwn.isNotEmpty() && pkg == normalizedOwn) return true
        if (pkg in homePackages) return true
        if (pkg in knownNonAppPackages) return false
        if (knownValidForegroundApps != null) {
            if (userId < 0 || pkg.contains('@') || pkg.any(Char::isWhitespace)) return false
            return AppProfileKey(pkg, userId) in knownValidForegroundApps
        }
        return knownValidForegroundPackages == null || pkg in knownValidForegroundPackages
    }

    private fun extractAppWindowIds(windows: List<ObservedWindow>): IntArray {
        var count = 0
        for (i in 0 until windows.size) {
            val w = windows[i]
            if (w.kind == WindowKind.APPLICATION && w.id >= 0) {
                count++
            }
        }
        if (count == 0) return EMPTY_INT_ARRAY
        val ids = IntArray(count)
        var idx = 0
        for (i in 0 until windows.size) {
            val w = windows[i]
            if (w.kind == WindowKind.APPLICATION && w.id >= 0) {
                ids[idx++] = w.id
            }
        }
        return ids
    }

    companion object {
        const val DEFAULT_PENDING_LAUNCH_TTL_MS: Long = 1_800L
        const val DEFAULT_STARTING_WINDOW_BIND_TTL_MS: Long = 3_000L
        const val DEFAULT_WEBAPK_HINT_TTL_MS: Long = 3_000L
        const val DEFAULT_SHIZUKU_FRESH_TTL_MS: Long = 2_500L
        const val DEFAULT_HOSTED_APP_HINT_TTL_MS: Long = 3_000L
        const val DEFAULT_DUAL_PROFILE_PENDING_TTL_MS: Long = 4_000L
        const val MAX_STARTING_WINDOW_CHAIN_TTL_MS: Long = 30_000L
        const val MAX_PENDING_DUAL_PROFILE_CHAINS: Int = 4
        const val MAX_UNRESOLVED_WEBAPK_HOST_WINDOWS: Int = WindowPackageTracker.DEFAULT_MAX_TRACKED_PACKAGES
        private val processDualProfileChainCounter = AtomicLong(0L)
        private val processDualProfileEpochCounter = AtomicLong(0L)
        private val EMPTY_INT_ARRAY = IntArray(0)

        fun isLikelyStartingOrContainerWindowEvent(eventClassName: String?): Boolean {
            val cls = eventClassName?.trim().orEmpty()
            if (cls.isEmpty()) return true
            return cls.startsWith("android.widget.") ||
                cls.startsWith("android.view.") ||
                cls.startsWith("android.window.") ||
                cls.startsWith("com.android.internal.") ||
                cls == "android.app.Dialog" ||
                cls == "android.app.AlertDialog" ||
                cls.endsWith("SplashScreenView")
        }
    }
}

/**
 * Pure JVM, lock-protected, O(1) RAM tracker resolving up to two distinct foreground apps
 * concurrently visible in split-screen mode without performing Binder/IPC calls on the UI thread.
 */
class SplitScreenVisibleAppsTracker {
    private val lock = Any()
    private var optimisticPair: List<AppProfileKey> = emptyList()
    private var confirmedAtUptimeMs: Long = -1L
    private var lastResolvedPair: List<AppProfileKey> = emptyList()
    private var pendingReplacedApp: AppProfileKey? = null
    private var pendingReplacementTarget: AppProfileKey? = null
    private var pendingReplacementAtUptimeMs: Long = 0L

    fun onSplitPairConfirmed(
        primary: AppProfileKey,
        secondary: AppProfileKey,
        nowUptimeMs: Long,
    ) {
        if (primary.userId < 0 || secondary.userId < 0) return
        val safeNow = nowUptimeMs.coerceAtLeast(0L)
        synchronized(lock) {
            pendingReplacedApp = null
            pendingReplacementTarget = null
            pendingReplacementAtUptimeMs = 0L
            if (primary != secondary) {
                val pair = listOf(primary, secondary)
                optimisticPair = pair
                lastResolvedPair = pair
                confirmedAtUptimeMs = safeNow
            } else {
                optimisticPair = emptyList()
                lastResolvedPair = emptyList()
                confirmedAtUptimeMs = -1L
            }
        }
    }

    fun onSingleAppLaunchedInContext(
        target: AppProfileKey,
        replacedOrigin: AppProfileKey?,
        isSplitScreenActive: Boolean,
        nowUptimeMs: Long,
    ) {
        if (target.userId < 0) return
        val safeNow = nowUptimeMs.coerceAtLeast(0L)
        synchronized(lock) {
            if (!isSplitScreenActive) {
                clearLocked()
                return
            }
            val optimisticActive = optimisticPair.size == MAX_VISIBLE_SPLIT_PANES &&
                confirmedAtUptimeMs >= 0L &&
                (safeNow - confirmedAtUptimeMs) in 0L until OPTIMISTIC_SPLIT_TTL_MS
            val basePair = when {
                optimisticActive -> optimisticPair
                lastResolvedPair.size == MAX_VISIBLE_SPLIT_PANES -> lastResolvedPair
                else -> emptyList()
            }

            if (basePair.size == MAX_VISIBLE_SPLIT_PANES && target in basePair) {
                pendingReplacedApp = null
                pendingReplacementTarget = null
                pendingReplacementAtUptimeMs = 0L
                optimisticPair = basePair
                lastResolvedPair = basePair
                confirmedAtUptimeMs = safeNow
                return
            }

            val sanitizedOrigin = replacedOrigin?.takeIf { it.userId >= 0 && it != target }
            val effectiveReplaced = sanitizedOrigin
                ?: basePair.firstOrNull()?.takeIf {
                    basePair.size == MAX_VISIBLE_SPLIT_PANES && target !in basePair
                }

            if (effectiveReplaced != null) {
                pendingReplacedApp = effectiveReplaced
                pendingReplacementTarget = target
                pendingReplacementAtUptimeMs = safeNow
            } else {
                pendingReplacedApp = null
                pendingReplacementTarget = null
                pendingReplacementAtUptimeMs = 0L
            }

            if (basePair.size == MAX_VISIBLE_SPLIT_PANES) {
                val keptPane = basePair.firstOrNull { it != effectiveReplaced && it != target }
                    ?: basePair.lastOrNull { it != target }
                if (keptPane != null && keptPane != target) {
                    val nextPair = listOf(target, keptPane)
                    optimisticPair = nextPair
                    lastResolvedPair = nextPair
                    confirmedAtUptimeMs = safeNow
                }
            }
        }
    }

    fun onAppsInvalidated(vararg removed: AppProfileKey) {
        if (removed.isEmpty()) return
        val removedSet = removed.toSet()
        synchronized(lock) {
            if (optimisticPair.isNotEmpty()) {
                val filteredOpt = optimisticPair.filter { it !in removedSet }
                if (filteredOpt.size < MAX_VISIBLE_SPLIT_PANES) {
                    optimisticPair = emptyList()
                    confirmedAtUptimeMs = -1L
                } else {
                    optimisticPair = filteredOpt
                }
            }
            if (lastResolvedPair.isNotEmpty()) {
                val filteredLast = lastResolvedPair.filter { it !in removedSet }
                lastResolvedPair = if (filteredLast.size < MAX_VISIBLE_SPLIT_PANES) {
                    emptyList()
                } else {
                    filteredLast
                }
            }
            val currentSuppressed = pendingReplacedApp
            val currentTarget = pendingReplacementTarget
            if ((currentSuppressed != null && currentSuppressed in removedSet) ||
                (currentTarget != null && currentTarget in removedSet)
            ) {
                pendingReplacedApp = null
                pendingReplacementTarget = null
                pendingReplacementAtUptimeMs = 0L
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            clearLocked()
        }
    }

    fun resolveVisibleSplitApps(
        screenBounds: ScreenRect,
        windows: List<ObservedWindow>,
        effectiveForegroundApp: AppProfileKey?,
        windowAppLookup: (Int) -> AppProfileKey?,
        shizukuVisibleApps: Set<AppProfileKey>,
        ownPackageName: String,
        homePackages: Set<String>,
        knownNonAppPackages: Set<String>,
        knownValidForegroundPackages: Set<String>?,
        nowUptimeMs: Long,
    ): Set<AppProfileKey> {
        val splitWinIds = WindowSnapshotAnalyzer.resolveVisibleSplitScreenWindowIds(
            screenBounds = screenBounds,
            windows = windows,
        )
        if (splitWinIds.size < MAX_VISIBLE_SPLIT_PANES) {
            synchronized(lock) {
                clearLocked()
            }
            return emptySet()
        }

        val normOwn = ownPackageName.trim()
        val safeNow = nowUptimeMs.coerceAtLeast(0L)
        val resolved = LinkedHashSet<AppProfileKey>(MAX_VISIBLE_SPLIT_PANES)

        fun isEligibleSplitApp(app: AppProfileKey): Boolean {
            if (app.userId < 0) return false
            val pkg = app.packageName.trim()
            if (pkg.isEmpty() || pkg == SYSTEM_ANDROID_PACKAGE || pkg == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE) {
                return false
            }
            if (normOwn.isNotEmpty() && pkg == normOwn) return false
            if (pkg in homePackages || pkg in knownNonAppPackages) return false
            return knownValidForegroundPackages == null || pkg in knownValidForegroundPackages
        }

        synchronized(lock) {
            val activeSuppressed = pendingReplacedApp
            if (activeSuppressed != null) {
                val expired = (safeNow - pendingReplacementAtUptimeMs) !in 0L until PENDING_REPLACEMENT_TTL_MS
                val focusSwitchedElsewhere = effectiveForegroundApp != null &&
                    effectiveForegroundApp != pendingReplacementTarget
                if (expired || focusSwitchedElsewhere) {
                    pendingReplacedApp = null
                    pendingReplacementTarget = null
                    pendingReplacementAtUptimeMs = 0L
                }
            }
            val suppressedApp = pendingReplacedApp

            if (effectiveForegroundApp != null && isEligibleSplitApp(effectiveForegroundApp)) {
                resolved.add(effectiveForegroundApp)
            }

            if (resolved.size < MAX_VISIBLE_SPLIT_PANES) {
                for (i in 0 until splitWinIds.size) {
                    if (resolved.size >= MAX_VISIBLE_SPLIT_PANES) break
                    val app = windowAppLookup(splitWinIds[i]) ?: continue
                    if (app == suppressedApp) continue
                    if (isEligibleSplitApp(app)) {
                        resolved.add(app)
                    }
                }
            }

            if (resolved.size < MAX_VISIBLE_SPLIT_PANES && shizukuVisibleApps.isNotEmpty()) {
                for (app in shizukuVisibleApps) {
                    if (resolved.size >= MAX_VISIBLE_SPLIT_PANES) break
                    if (app == suppressedApp) continue
                    if (isEligibleSplitApp(app)) {
                        resolved.add(app)
                    }
                }
            }

            if (resolved.size < MAX_VISIBLE_SPLIT_PANES &&
                optimisticPair.size == MAX_VISIBLE_SPLIT_PANES &&
                confirmedAtUptimeMs >= 0L &&
                (safeNow - confirmedAtUptimeMs) in 0L until OPTIMISTIC_SPLIT_TTL_MS
            ) {
                for (app in optimisticPair) {
                    if (resolved.size >= MAX_VISIBLE_SPLIT_PANES) break
                    if (app == suppressedApp) continue
                    if (isEligibleSplitApp(app)) {
                        resolved.add(app)
                    }
                }
            }

            if (resolved.size >= MAX_VISIBLE_SPLIT_PANES) {
                val snapshot = resolved.toList()
                lastResolvedPair = snapshot
                return Collections.unmodifiableSet(LinkedHashSet(resolved))
            }
        }
        return emptySet()
    }

    private fun clearLocked() {
        optimisticPair = emptyList()
        confirmedAtUptimeMs = -1L
        lastResolvedPair = emptyList()
        pendingReplacedApp = null
        pendingReplacementTarget = null
        pendingReplacementAtUptimeMs = 0L
    }

    companion object {
        const val OPTIMISTIC_SPLIT_TTL_MS: Long = 10_000L
        const val PENDING_REPLACEMENT_TTL_MS: Long = 2_500L
        const val MAX_VISIBLE_SPLIT_PANES: Int = 2
        private const val SYSTEM_ANDROID_PACKAGE = "android"
    }
}

data class EdgeStripEvaluation(
    val edge: EdgeSide,
    val role: EdgeRole,
    val pinnedSetSlot: PinnedSetSlot,
    val isVisible: Boolean,
    val isSwitcherActive: Boolean = false,
    val bounds: ScreenRect,
    val windowBounds: ScreenRect = bounds,
    val delegatedBackZones: List<ScreenRect> = emptyList(),
    val isShiftedByIme: Boolean = false,
    val effectiveHeightDp: Int = 0,
    val effectiveTopRatio: Float = 0f,
    val effectiveBottomRatio: Float = 0f,
    val suppressionReason: StripSuppressionReason,
)

data class EdgeTriggerEvaluation(
    val orientation: ScreenOrientation,
    val exclusionMode: EdgeExclusionMode,
    val leftStrip: EdgeStripEvaluation,
    val rightStrip: EdgeStripEvaluation,
)

/**
 * Pure JVM geometry engine computing active edge strips under STANDARD_200DP_CAP vs
 * EXTENDED_ABOVE_200DP (with unified split Switcher + delegated Back zones),
 * IME shift-up/trimming with Back corridor, and 5A/5B/1C suppressions.
 */
object EdgeTriggerGeometryCalculator {
    const val MIN_ACTIVE_STRIP_HEIGHT_DP: Int = 48
    const val BOTTOM_NAV_SAFE_MARGIN_DP: Int = 24

    fun dpToPx(dp: Int, density: Float): Int {
        if (dp <= 0 || !density.isFinite() || density <= 0f) return 0
        return (dp * density).roundToInt().coerceAtLeast(1)
    }

    fun dpToPxFloor(dp: Int, density: Float): Int {
        if (dp <= 0 || !density.isFinite() || density <= 0f) return 0
        return (dp * density).toInt()
    }

    fun evaluate(
        config: EdgeTriggerConfig,
        env: WindowEnvironmentSnapshot,
    ): EdgeTriggerEvaluation {
        val screenBounds = env.screenBounds
        val orientation = ScreenOrientation.fromBounds(screenBounds)
        val exclusionMode = config.exclusionForApp(env.foregroundAppPackage, env.foregroundUserId)
        val leftBehavior = config.behaviorFor(EdgeSide.LEFT)
        val rightBehavior = config.behaviorFor(EdgeSide.RIGHT)

        if (screenBounds.width < 2 || screenBounds.height < 1 || !env.density.isFinite() || env.density <= 0f) {
            return EdgeTriggerEvaluation(
                orientation = orientation,
                exclusionMode = exclusionMode,
                leftStrip = hiddenStrip(EdgeSide.LEFT, leftBehavior, StripSuppressionReason.INVALID_SCREEN_BOUNDS),
                rightStrip = hiddenStrip(EdgeSide.RIGHT, rightBehavior, StripSuppressionReason.INVALID_SCREEN_BOUNDS),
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

        return EdgeTriggerEvaluation(
            orientation = orientation,
            exclusionMode = exclusionMode,
            leftStrip = leftStrip,
            rightStrip = rightStrip,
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

        val screenBounds = env.screenBounds
        val l = screenBounds.left
        val t = screenBounds.top
        val r = screenBounds.right
        val b = screenBounds.bottom
        val w = screenBounds.width
        val h = screenBounds.height

        val maxHalfWidthPx = w / 2
        val widthPx = dpToPx(profile.thicknessDp, env.density).coerceIn(1, maxHalfWidthPx)
        val edgeLeft = if (edge == EdgeSide.LEFT) l else r - widthPx
        val edgeRight = if (edge == EdgeSide.LEFT) l + widthPx else r

        val isBackDelegated = config.coexistenceMode == BackCoexistenceMode.EXTENDED_ABOVE_200DP &&
            config.extendedBackDelegationMode.isDelegated(edge)

        val delegatedBottomLimitPx = if (env.isImeVisible && env.imeBounds != null) {
            env.imeBounds.top.coerceIn(t, b)
        } else {
            (b - dpToPx(BOTTOM_NAV_SAFE_MARGIN_DP, env.density)).coerceIn(t, b)
        }

        if (config.imeBehavior == ImeBehavior.HIDE && env.isImeVisible) {
            return backOnlyOrHiddenForIme(
                edge = edge,
                behavior = behavior,
                edgeLeft = edgeLeft,
                edgeRight = edgeRight,
                topPx = t,
                delegatedBottomLimitPx = delegatedBottomLimitPx,
                isBackDelegated = isBackDelegated,
                reason = StripSuppressionReason.IME_HIDDEN,
            )
        }

        val targetHeightPx = when (config.coexistenceMode) {
            BackCoexistenceMode.STANDARD_200DP_CAP -> {
                val cappedDp = profile.standardHeightDp.coerceIn(
                    OrientationTriggerProfile.MIN_STANDARD_HEIGHT_DP,
                    OrientationTriggerProfile.MAX_STANDARD_HEIGHT_DP,
                )
                dpToPxFloor(cappedDp, env.density).coerceAtMost(h)
            }

            BackCoexistenceMode.EXTENDED_ABOVE_200DP ->
                (profile.extendedHeightFraction * h).roundToInt().coerceIn(1, h)
        }
        if (targetHeightPx <= 0) {
            return hiddenStrip(edge, behavior, StripSuppressionReason.INVALID_SCREEN_BOUNDS)
        }

        val maxTopPx = (b - targetHeightPx).coerceAtLeast(t)
        val desiredTopPx = (t + (h * profile.topOffsetFraction).toInt()).coerceIn(t, maxTopPx)
        val desiredBottomPx = (desiredTopPx + targetHeightPx).coerceAtMost(b)

        var finalTopPx = desiredTopPx
        var finalBottomPx = desiredBottomPx
        var isShiftedByIme = false

        if (config.imeBehavior == ImeBehavior.TRIM_ABOVE_IME &&
            env.isImeVisible &&
            env.imeBounds != null
        ) {
            val imeGapPx = if (config.imeBackGapDp > 0) dpToPx(config.imeBackGapDp, env.density) else 0
            val availableBottomPx = (env.imeBounds.top - imeGapPx).coerceIn(t, b)
            if (desiredBottomPx > availableBottomPx) {
                val desiredHeight = desiredBottomPx - desiredTopPx
                finalBottomPx = availableBottomPx
                finalTopPx = (finalBottomPx - desiredHeight).coerceAtLeast(t)
                val minActiveHeightPx = dpToPx(MIN_ACTIVE_STRIP_HEIGHT_DP, env.density)
                if (finalBottomPx - finalTopPx < minActiveHeightPx) {
                    return backOnlyOrHiddenForIme(
                        edge = edge,
                        behavior = behavior,
                        edgeLeft = edgeLeft,
                        edgeRight = edgeRight,
                        topPx = t,
                        delegatedBottomLimitPx = delegatedBottomLimitPx,
                        isBackDelegated = isBackDelegated,
                        reason = StripSuppressionReason.IME_TRIMMED_BELOW_MIN_HEIGHT,
                    )
                }
                isShiftedByIme = true
            }
        }

        if (finalBottomPx - finalTopPx <= 0) {
            return hiddenStrip(edge, behavior, StripSuppressionReason.INVALID_SCREEN_BOUNDS)
        }

        val switchrBounds = ScreenRect(edgeLeft, finalTopPx, edgeRight, finalBottomPx)
        val zones = if (!isBackDelegated) {
            emptyList()
        } else {
            buildList(2) {
                if (finalTopPx > t && delegatedBottomLimitPx >= finalTopPx) {
                    add(ScreenRect(edgeLeft, t, edgeRight, finalTopPx))
                }
                if (delegatedBottomLimitPx > finalBottomPx) {
                    add(ScreenRect(edgeLeft, finalBottomPx, edgeRight, delegatedBottomLimitPx))
                }
            }
        }
        val windowBounds = if (zones.isEmpty()) {
            switchrBounds
        } else {
            ScreenRect(
                left = edgeLeft,
                top = minOf(finalTopPx, zones.first().top),
                right = edgeRight,
                bottom = maxOf(finalBottomPx, zones.last().bottom),
            )
        }

        val effectiveHeightDp = ((finalBottomPx - finalTopPx) / env.density).roundToInt().coerceAtLeast(1)
        val effectiveTopRatio = ((finalTopPx - t) / h.toFloat()).coerceIn(0f, 1f)
        val effectiveBottomRatio = ((finalBottomPx - t) / h.toFloat()).coerceIn(0f, 1f)

        return EdgeStripEvaluation(
            edge = edge,
            role = behavior.role,
            pinnedSetSlot = behavior.resolvedPinnedSlot(edge),
            isVisible = true,
            isSwitcherActive = true,
            bounds = switchrBounds,
            windowBounds = windowBounds,
            delegatedBackZones = java.util.List.copyOf(zones),
            isShiftedByIme = isShiftedByIme,
            effectiveHeightDp = effectiveHeightDp,
            effectiveTopRatio = effectiveTopRatio,
            effectiveBottomRatio = effectiveBottomRatio,
            suppressionReason = StripSuppressionReason.NONE,
        )
    }

    private fun backOnlyOrHiddenForIme(
        edge: EdgeSide,
        behavior: EdgeBehaviorConfig,
        edgeLeft: Int,
        edgeRight: Int,
        topPx: Int,
        delegatedBottomLimitPx: Int,
        isBackDelegated: Boolean,
        reason: StripSuppressionReason,
    ): EdgeStripEvaluation {
        if (isBackDelegated && delegatedBottomLimitPx > topPx) {
            val backRect = ScreenRect(edgeLeft, topPx, edgeRight, delegatedBottomLimitPx)
            return EdgeStripEvaluation(
                edge = edge,
                role = behavior.role,
                pinnedSetSlot = behavior.resolvedPinnedSlot(edge),
                isVisible = true,
                isSwitcherActive = false,
                bounds = ScreenRect.EMPTY,
                windowBounds = backRect,
                delegatedBackZones = listOf(backRect),
                suppressionReason = reason,
            )
        }
        return hiddenStrip(edge, behavior, reason)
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
        isSwitcherActive = false,
        bounds = ScreenRect.EMPTY,
        windowBounds = ScreenRect.EMPTY,
        delegatedBackZones = emptyList(),
        suppressionReason = reason,
    )
}

enum class TouchAction {
    DOWN,
    MOVE,
    UP,
    CANCEL,
}

data class EdgeSwipeCapture(
    val edge: EdgeSide,
    val targetZone: SwipeTargetZone = SwipeTargetZone.SWITCHER,
    val touchYRatioInScreen: Float,
    val touchYRatioInStrip: Float,
    val verticalZone: VerticalHitZone,
    val inwardDeltaXPx: Float,
    val durationMs: Long,
)

/**
 * Zero-allocation-per-MOVE inward swipe detector for 120 Hz edge trigger views.
 * Resolves and locks [SwipeTargetZone] on [TouchAction.DOWN] until [TouchAction.UP] / [TouchAction.CANCEL].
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
    private var activeTargetZone: SwipeTargetZone? = null
    private var activeZoneTop: Int = 0
    private var activeZoneHeight: Int = 0

    fun onTouchEvent(
        action: TouchAction,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
        stripBounds: ScreenRect,
        delegatedBackZones: List<ScreenRect> = emptyList(),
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
                var hasBackBelow = false
                for (i in 0 until delegatedBackZones.size) {
                    val zone = delegatedBackZones[i]
                    if (!zone.isEmpty && !stripBounds.isEmpty && zone.top >= stripBounds.bottom) {
                        hasBackBelow = true
                        break
                    }
                }
                val inSwitcher = !stripBounds.isEmpty &&
                    rawY >= stripBounds.top.toFloat() &&
                    if (hasBackBelow) {
                        rawY < stripBounds.bottom.toFloat()
                    } else {
                        rawY <= stripBounds.bottom.toFloat()
                    }
                if (inSwitcher) {
                    activeTargetZone = SwipeTargetZone.SWITCHER
                    activeZoneTop = stripBounds.top
                    activeZoneHeight = stripBounds.height
                } else {
                    var matchedBackZone: ScreenRect? = null
                    for (i in 0 until delegatedBackZones.size) {
                        val zone = delegatedBackZones[i]
                        if (!zone.isEmpty && rawY >= zone.top.toFloat() && rawY <= zone.bottom.toFloat()) {
                            matchedBackZone = zone
                            break
                        }
                    }
                    if (matchedBackZone == null) {
                        reset()
                        return null
                    }
                    activeTargetZone = SwipeTargetZone.DELEGATED_BACK
                    activeZoneTop = matchedBackZone.top
                    activeZoneHeight = matchedBackZone.height
                }

                downRawX = rawX
                downRawY = rawY
                downTimeMs = eventTimeMs
                isTracking = true
                capturedInGesture = false
                cancelledByDrift = false
                null
            }

            TouchAction.MOVE -> {
                val lockedZone = activeTargetZone
                if (!isTracking ||
                    capturedInGesture ||
                    cancelledByDrift ||
                    lockedZone == null ||
                    activeZoneHeight <= 0 ||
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
                    val zoneRatio = ((downRawY - activeZoneTop) / activeZoneHeight.toFloat()).coerceIn(0f, 1f)
                    val zone = when {
                        screenRatio < ONE_THIRD -> VerticalHitZone.TOP
                        screenRatio < TWO_THIRDS -> VerticalHitZone.UPPER_CENTER
                        else -> VerticalHitZone.CENTER
                    }
                    EdgeSwipeCapture(
                        edge = edge,
                        targetZone = lockedZone,
                        touchYRatioInScreen = screenRatio,
                        touchYRatioInStrip = zoneRatio,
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
        activeTargetZone = null
        activeZoneTop = 0
        activeZoneHeight = 0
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

data class OverlayApplyOutcome(
    val leftAttachmentFailed: Boolean = false,
    val rightAttachmentFailed: Boolean = false,
)

/**
 * Pure JVM seam separating WindowManager side-effects from geometry and telemetry logic.
 */
interface OverlayStripPlatformBridge {
    fun applyOverlayState(
        config: EdgeTriggerConfig,
        env: WindowEnvironmentSnapshot,
        evaluation: EdgeTriggerEvaluation,
    ): OverlayApplyOutcome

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
    val persistenceFlow: MutableStateFlow<EdgeTriggerPersistenceSnapshot> =
        MutableStateFlow(EdgeTriggerPersistenceSnapshot())
    private val swipeSequence = AtomicLong(0L)

    fun publishPersistenceSnapshot(snapshot: EdgeTriggerPersistenceSnapshot) {
        persistenceFlow.value = snapshot
    }

    fun applyTriggerSettings(persisted: EdgeTriggerPersistedState) {
        configFlow.update { current ->
            val next = persisted.applyToConfig(current)
            if (next == current) current else next
        }
    }

    fun syncMruOwnedFields(
        appExclusions: Map<String, EdgeExclusionMode>,
        pinnedSetBinding: PinnedSetBinding,
    ) {
        configFlow.update { current ->
            if (current.appExclusions == appExclusions &&
                current.leftEdge.pinnedSetBinding == pinnedSetBinding &&
                current.rightEdge.pinnedSetBinding == pinnedSetBinding
            ) {
                current
            } else {
                current.copy(
                    appExclusions = appExclusions,
                    leftEdge = current.leftEdge.copy(pinnedSetBinding = pinnedSetBinding),
                    rightEdge = current.rightEdge.copy(pinnedSetBinding = pinnedSetBinding),
                )
            }
        }
    }

    fun isCurrentActiveSession(sessionId: Long): Boolean {
        if (sessionId <= 0L) return false
        val current = diagnosticsFlow.value
        return current.isServiceConnected && current.sessionId == sessionId
    }

    fun onSessionConnected(sessionId: Long) {
        require(sessionId > 0L) { "sessionId ($sessionId) must be > 0" }
        diagnosticsFlow.update {
            EdgeTriggerDiagnosticsState(
                isServiceConnected = true,
                sessionId = sessionId,
                imeBackGapDp = configFlow.value.imeBackGapDp,
                coexistenceMode = configFlow.value.coexistenceMode,
                extendedBackDelegationMode = configFlow.value.extendedBackDelegationMode,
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
                delegatedBackSwipes = 0,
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
                imeBackGapDp = config.imeBackGapDp,
                isFullscreen = env.isFullscreen,
                coexistenceMode = config.coexistenceMode,
                extendedBackDelegationMode = config.extendedBackDelegationMode,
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
            targetZone = capture.targetZone,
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
            val isSwitcherSwipe = capture.targetZone == SwipeTargetZone.SWITCHER
            current.copy(
                totalCapturedSwipes = current.totalCapturedSwipes + if (isSwitcherSwipe) 1 else 0,
                leftCapturedSwipes = current.leftCapturedSwipes +
                    if (isSwitcherSwipe && capture.edge == EdgeSide.LEFT) 1 else 0,
                rightCapturedSwipes = current.rightCapturedSwipes +
                    if (isSwitcherSwipe && capture.edge == EdgeSide.RIGHT) 1 else 0,
                delegatedBackSwipes = current.delegatedBackSwipes + if (!isSwitcherSwipe) 1 else 0,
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
                isSwitcherActive = false,
                bounds = ScreenRect.EMPTY,
                windowBounds = ScreenRect.EMPTY,
                delegatedBackZones = emptyList(),
                isShiftedByIme = false,
                effectiveHeightDp = 0,
                effectiveTopRatio = 0f,
                effectiveBottomRatio = 0f,
                suppressionReason = StripSuppressionReason.ATTACHMENT_FAILED,
            )
        } else {
            EdgeStripRuntimeState(
                edge = edge,
                role = role,
                pinnedSetSlot = pinnedSetSlot,
                isVisible = isVisible,
                isSwitcherActive = isSwitcherActive,
                bounds = bounds,
                windowBounds = windowBounds,
                delegatedBackZones = delegatedBackZones,
                isShiftedByIme = isShiftedByIme,
                effectiveHeightDp = effectiveHeightDp,
                effectiveTopRatio = effectiveTopRatio,
                effectiveBottomRatio = effectiveBottomRatio,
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
    private val onDelegatedBack: () -> Boolean = { false },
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
        if (capture.targetZone == SwipeTargetZone.DELEGATED_BACK) {
            try {
                onDelegatedBack()
            } catch (e: Exception) {
                onErrorLogger("Delegated back action failed", e)
            }
        }
        runtimeHub.recordSwipe(
            sessionId = sessionId,
            capture = capture,
            role = role,
        )
    }

    fun teardown() {
        isTornDown = true
        try {
            bridge.detachViews()
        } catch (e: Exception) {
            onErrorLogger("Failed to detach edge trigger overlay views during teardown", e)
        }
    }
}

/**
 * Mutex-serialized repository for [EdgeTriggerPersistedState] enforcing hydration-before-write,
 * disjoint ownership (never clobbering MRU-owned appExclusions or pinnedSetBinding), and atomic
 * rollback on persistence errors.
 */
class EdgeTriggerConfigRepository(
    private val persistence: EdgeTriggerConfigPersistenceStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val currentHubConfigProvider: () -> EdgeTriggerConfig = { EdgeTriggerConfig() },
    private val onStatePublished: (EdgeTriggerPersistedState) -> Unit = {},
    private val onPersistenceSnapshotPublished: (EdgeTriggerPersistenceSnapshot) -> Unit = {},
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
) {
    private val stateMutex = Mutex()
    private val mutableState = MutableStateFlow(EdgeTriggerPersistedState())
    val state: StateFlow<EdgeTriggerPersistedState> = mutableState.asStateFlow()

    private var isHydrated: Boolean = false
    private var isPersistenceDegraded: Boolean = false
    private var committedState: EdgeTriggerPersistedState = EdgeTriggerPersistedState()
    private var lastPersistenceError: String? = null

    suspend fun hydrate(): EdgeTriggerPersistedState = withContext(ioDispatcher) {
        stateMutex.withLock {
            ensureHydratedLocked()
            committedState
        }
    }

    suspend fun updateTriggerSettings(
        transform: (EdgeTriggerPersistedState) -> EdgeTriggerPersistedState,
    ): EdgeTriggerMutationResult = withContext(ioDispatcher) {
        stateMutex.withLock {
            if (!ensureHydratedLocked()) {
                return@withLock EdgeTriggerMutationResult.PersistenceFailed(
                    lastPersistenceError ?: "hydration_read_failed",
                )
            }

            val candidate = try {
                transform(committedState)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                return@withLock EdgeTriggerMutationResult.ValidationRejected(
                    e.message ?: "validation_rejected",
                )
            }

            if (candidate == committedState && !isPersistenceDegraded) {
                onStatePublished(committedState)
                onPersistenceSnapshotPublished(
                    EdgeTriggerPersistenceSnapshot(
                        isHydrated = true,
                        isPersistenceDegraded = false,
                        onboardingCompleted = committedState.onboardingCompleted,
                    ),
                )
                return@withLock EdgeTriggerMutationResult.Committed
            }

            return@withLock try {
                persistence.writeState(candidate)
                committedState = candidate
                mutableState.value = candidate
                isPersistenceDegraded = false
                lastPersistenceError = null
                onStatePublished(candidate)
                onPersistenceSnapshotPublished(
                    EdgeTriggerPersistenceSnapshot(
                        isHydrated = true,
                        isPersistenceDegraded = false,
                        onboardingCompleted = candidate.onboardingCompleted,
                    ),
                )
                EdgeTriggerMutationResult.Committed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e.message ?: e.javaClass.simpleName
                onErrorLogger("EdgeTrigger persistence failed; rolled back in-memory state", e)
                lastPersistenceError = reason
                EdgeTriggerMutationResult.PersistenceFailed(reason)
            }
        }
    }

    suspend fun updateFromConfig(
        transform: (EdgeTriggerConfig) -> EdgeTriggerConfig,
    ): EdgeTriggerMutationResult = updateTriggerSettings { currentPersisted ->
        val baseConfig = currentPersisted.applyToConfig(currentHubConfigProvider())
        val updatedConfig = transform(baseConfig)
        EdgeTriggerPersistedState.fromConfig(
            config = updatedConfig,
            onboardingCompleted = currentPersisted.onboardingCompleted,
        )
    }

    suspend fun setOnboardingCompleted(completed: Boolean): EdgeTriggerMutationResult =
        updateTriggerSettings { current ->
            current.copy(onboardingCompleted = completed)
        }

    suspend fun resetTriggerSettings(): EdgeTriggerMutationResult =
        updateTriggerSettings { current ->
            EdgeTriggerPersistedState(onboardingCompleted = current.onboardingCompleted)
        }

    private suspend fun ensureHydratedLocked(): Boolean {
        if (isHydrated) return true
        return try {
            val diskState = persistence.readState()
            committedState = diskState
            mutableState.value = diskState
            isHydrated = true
            isPersistenceDegraded = false
            lastPersistenceError = null
            onStatePublished(diskState)
            onPersistenceSnapshotPublished(
                EdgeTriggerPersistenceSnapshot(
                    isHydrated = true,
                    isPersistenceDegraded = false,
                    onboardingCompleted = diskState.onboardingCompleted,
                ),
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            onErrorLogger("Failed reading EdgeTrigger DataStore", e)
            isPersistenceDegraded = true
            lastPersistenceError = reason
            onPersistenceSnapshotPublished(
                EdgeTriggerPersistenceSnapshot(
                    isHydrated = false,
                    isPersistenceDegraded = true,
                    onboardingCompleted = committedState.onboardingCompleted,
                ),
            )
            false
        }
    }
}
