package com.switchr.app.mru

import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.PrivilegedController
import com.switchr.app.privileged.ShizukuDiagnosticsSnapshot
import com.switchr.app.trigger.EdgeBehaviorConfig
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.EdgeTriggerRuntimeHub
import com.switchr.app.trigger.PinnedSetBinding
import com.switchr.app.trigger.PinnedSetSlot
import com.switchr.app.trigger.WindowKind
import com.switchr.app.trigger.WindowSnapshotAnalyzer
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object MruListCombiner {
    fun buildItems(
        pinnedSlot: PinnedSetSlot,
        pinnedApps: PinnedAppsConfig,
        mruEntries: List<MruEntry>,
        blacklistedPackages: Set<String>,
        catalog: Map<String, LaunchableAppInfo>,
        ownPackageName: String,
        homePackages: Set<String> = emptySet(),
        accentColorsByPackage: Map<String, Int> = emptyMap(),
        currentExternalForegroundPackage: String? = null,
        runningPackages: Set<String> = emptySet(),
        taskIdsByPackage: Map<String, Int> = emptyMap(),
    ): List<SwitcherItemModel> {
        val slotItems = pinnedApps.itemsForSlot(pinnedSlot)
        val result = ArrayList<SwitcherItemModel>(slotItems.size + mruEntries.size)
        val seenSingles = HashSet<String>()
        val seenPairs = HashSet<Pair<String, String>>()

        for (pin in slotItems) {
            if (pin.packageName == ownPackageName ||
                pin.packageName in blacklistedPackages ||
                pin.packageName in homePackages
            ) {
                continue
            }
            val primaryInfo = catalog[pin.packageName] ?: continue
            val secondaryPkg = pin.secondaryPackageName
            if (secondaryPkg != null) {
                if (secondaryPkg == ownPackageName ||
                    secondaryPkg in blacklistedPackages ||
                    secondaryPkg in homePackages
                ) {
                    continue
                }
                val secondaryInfo = catalog[secondaryPkg] ?: continue
                if (!seenPairs.add(pin.packageName to secondaryPkg)) {
                    continue
                }
                result += SwitcherItemModel(
                    packageName = primaryInfo.packageName,
                    activityName = pin.activityName ?: primaryInfo.activityName,
                    label = "${primaryInfo.label} + ${secondaryInfo.label}",
                    isPinned = true,
                    secondaryPackageName = secondaryPkg,
                    accentColorArgb = accentColorsByPackage[primaryInfo.packageName],
                    isRunningInMemory = primaryInfo.packageName in runningPackages ||
                        secondaryInfo.packageName in runningPackages,
                    taskId = taskIdsByPackage[primaryInfo.packageName]
                        ?: taskIdsByPackage[secondaryInfo.packageName],
                )
            } else {
                if (!seenSingles.add(pin.packageName)) {
                    continue
                }
                result += SwitcherItemModel(
                    packageName = primaryInfo.packageName,
                    activityName = pin.activityName ?: primaryInfo.activityName,
                    label = primaryInfo.label,
                    isPinned = true,
                    accentColorArgb = accentColorsByPackage[primaryInfo.packageName],
                    isRunningInMemory = primaryInfo.packageName in runningPackages,
                    taskId = taskIdsByPackage[primaryInfo.packageName],
                )
            }
        }

        for (entry in mruEntries) {
            val pkg = entry.packageName
            if (pkg == ownPackageName || pkg in blacklistedPackages || pkg in homePackages) {
                continue
            }
            val appInfo = catalog[pkg] ?: continue
            if (!seenSingles.add(pkg)) {
                // Continue deduplicating rather than aborting list construction (fixes v5.0 return-void bug).
                continue
            }
            result += SwitcherItemModel(
                packageName = appInfo.packageName,
                activityName = entry.activityName ?: appInfo.activityName,
                label = appInfo.label,
                isPinned = false,
                accentColorArgb = accentColorsByPackage[appInfo.packageName],
                isRunningInMemory = appInfo.packageName in runningPackages,
                taskId = taskIdsByPackage[appInfo.packageName],
            )
        }

        val built = java.util.List.copyOf(result)
        return demoteActiveForegroundToEnd(
            items = built,
            effectiveForegroundPackage = currentExternalForegroundPackage,
            ownPackageName = ownPackageName,
            homePackages = homePackages,
        )
    }

    /**
     * Keeps chronological MRU order for all other apps while moving the active non-Home foreground
     * app (when present in the unpinned MRU section with >= 2 unpinned entries) to the end.
     */
    fun demoteActiveForegroundToEnd(
        items: List<SwitcherItemModel>,
        effectiveForegroundPackage: String?,
        ownPackageName: String,
        homePackages: Set<String> = emptySet(),
    ): List<SwitcherItemModel> {
        val fg = effectiveForegroundPackage?.trim()?.takeIf { it.isNotEmpty() } ?: return items
        if (fg == ownPackageName || fg in homePackages) {
            return items
        }
        var unpinnedCount = 0
        var targetIdx = -1
        var lastUnpinnedIdx = -1
        for (i in items.indices) {
            val item = items[i]
            if (!item.isPinned) {
                unpinnedCount++
                lastUnpinnedIdx = i
                if (targetIdx < 0 && !item.isAppPair && item.packageName == fg) {
                    targetIdx = i
                }
            }
        }
        if (unpinnedCount < 2 || targetIdx < 0 || targetIdx == lastUnpinnedIdx) {
            return items
        }
        val reordered = ArrayList<SwitcherItemModel>(items.size)
        for (i in items.indices) {
            if (i != targetIdx) {
                reordered += items[i]
            }
        }
        reordered += items[targetIdx]
        return java.util.List.copyOf(reordered)
    }

    /**
     * Synchronous two-phase reconciliation for gesture-start races:
     * Phase 1 conditionally restores a previously demoted simple MRU item from snapshot foreground
     * when it matches the newest chronological MRU entry and foreground has changed;
     * Phase 2 unconditionally demotes the live effective foreground app to the end of MRU.
     */
    fun reconcileItemsForLiveForeground(
        snapshotItems: List<SwitcherItemModel>,
        snapshotForegroundPackage: String?,
        mostRecentChronologicalPackage: String?,
        effectiveForegroundPackage: String?,
        ownPackageName: String,
        homePackages: Set<String>,
    ): List<SwitcherItemModel> {
        val snapFg = snapshotForegroundPackage?.trim()?.takeIf { it.isNotEmpty() }
        val effFg = effectiveForegroundPackage?.trim()?.takeIf { it.isNotEmpty() }
        val baseItems = if (
            snapFg != null &&
            snapFg != ownPackageName &&
            snapFg !in homePackages &&
            snapFg != effFg &&
            snapFg == mostRecentChronologicalPackage
        ) {
            val snapUnpinnedIdx = snapshotItems.indexOfFirst {
                !it.isPinned && !it.isAppPair && it.packageName == snapFg
            }
            val firstUnpinnedIdx = snapshotItems.indexOfFirst { !it.isPinned }
            if (snapUnpinnedIdx >= 0 && firstUnpinnedIdx in 0 until snapUnpinnedIdx) {
                val restored = ArrayList<SwitcherItemModel>(snapshotItems.size)
                for (i in 0 until firstUnpinnedIdx) {
                    restored += snapshotItems[i]
                }
                restored += snapshotItems[snapUnpinnedIdx]
                for (i in firstUnpinnedIdx until snapshotItems.size) {
                    if (i != snapUnpinnedIdx) {
                        restored += snapshotItems[i]
                    }
                }
                java.util.List.copyOf(restored)
            } else {
                snapshotItems
            }
        } else {
            snapshotItems
        }
        return demoteActiveForegroundToEnd(
            items = baseItems,
            effectiveForegroundPackage = effFg,
            ownPackageName = ownPackageName,
            homePackages = homePackages,
        )
    }

    fun resolveQuickSwitchTarget(
        mruEntries: List<MruEntry>,
        currentExternalForegroundPackage: String?,
        blacklistedPackages: Set<String>,
        catalog: Map<String, LaunchableAppInfo>,
        ownPackageName: String,
        homePackages: Set<String> = emptySet(),
        accentColorsByPackage: Map<String, Int> = emptyMap(),
        runningPackages: Set<String> = emptySet(),
        taskIdsByPackage: Map<String, Int> = emptyMap(),
    ): SwitcherItemModel? {
        val eligible = ArrayList<SwitcherItemModel>(mruEntries.size)
        for (entry in mruEntries) {
            val pkg = entry.packageName
            if (pkg == ownPackageName || pkg in blacklistedPackages || pkg in homePackages) {
                continue
            }
            val appInfo = catalog[pkg] ?: continue
            eligible += SwitcherItemModel(
                packageName = appInfo.packageName,
                activityName = entry.activityName ?: appInfo.activityName,
                label = appInfo.label,
                isPinned = false,
                accentColorArgb = accentColorsByPackage[appInfo.packageName],
                isRunningInMemory = appInfo.packageName in runningPackages,
                taskId = taskIdsByPackage[appInfo.packageName],
            )
        }
        if (eligible.isEmpty()) return null
        if (currentExternalForegroundPackage != null &&
            currentExternalForegroundPackage !in homePackages &&
            currentExternalForegroundPackage in catalog
        ) {
            return eligible.firstOrNull { it.packageName != currentExternalForegroundPackage }
        }
        return eligible.first()
    }
}

internal data class MruMergeOutcome(
    val mergedEntries: List<MruEntry>,
    val mergedUsageCount: Int,
    val prunedInvalidEntries: Boolean,
)

class MruEngine(
    private val ownPackageName: String = DEFAULT_OWN_PACKAGE_NAME,
    private val catalog: LaunchableAppCatalog,
    private val imeResolver: ImePackageResolver,
    private val usageStatsGateway: UsageStatsGateway,
    private val persistence: MruPersistenceStore,
    private val homeResolver: HomePackageResolver = HomePackageResolver { emptySet() },
    private val clock: MruClock = MruClock { System.currentTimeMillis() },
    engineScope: CoroutineScope,
    private val lookbackWindowMs: Long = DEFAULT_USAGE_STATS_LOOKBACK_MS,
    private val onSnapshotPublished: (MruRuntimeSnapshot) -> Unit = {},
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
) {
    private sealed interface QueueItem {
        data class Event(val signal: WindowStateEventSignal) : QueueItem
        data class HomeForeground(val homePackage: String?) : QueueItem
        data class Barrier(val ack: CompletableDeferred<Unit>) : QueueItem
    }

    private data class CandidateRank(
        val entry: MruEntry,
        val priorityOrder: Int,
    )

    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(MruRuntimeSnapshot())
    val state: StateFlow<MruRuntimeSnapshot> = mutableState.asStateFlow()

    @Volatile
    private var fastExclusionsMap: Map<String, EdgeExclusionMode> = emptyMap()

    private var isHydrated: Boolean = false
    private var isPersistenceDegraded: Boolean = false
    private var mruDirty: Boolean = false
    private var committedState: MruPersistedState = MruPersistedState()
    private var cachedCatalog: CatalogSnapshot = CatalogSnapshot(isAuthoritative = false)
    private var cachedImePackages: Set<String> = emptySet()
    private var cachedHomePackages: Set<String> = emptySet()
    private var cachedAccentColorsByPackage: Map<String, Int> = emptyMap()
    private var cachedRunningPackages: Set<String> = emptySet()
    private var cachedTaskIdsByPackage: Map<String, Int> = emptyMap()
    private var cachedPermissionState: UsageStatsPermissionState = UsageStatsPermissionState.UNAVAILABLE
    private var currentExternalForegroundPackage: String? = null
    private var pendingLastValidForegroundPackage: String? = null
    private var pendingPreHydrationHomePackage: String? = null
    private var pendingPreHydrationHomeClearedToNull: Boolean = false
    private var lastBootstrapMergedCount: Int = 0
    private var lastPersistenceError: String? = null
    private val pendingPreHydrationEntries = ArrayList<MruEntry>()

    private val eventChannel = Channel<QueueItem>(
        capacity = EVENT_CHANNEL_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val consumerJob: Job = engineScope.launch {
        for (item in eventChannel) {
            when (item) {
                is QueueItem.Event -> processWindowStateSignal(item.signal)
                is QueueItem.HomeForeground -> recordHomeForeground(item.homePackage)
                is QueueItem.Barrier -> item.ack.complete(Unit)
            }
        }
    }

    fun exclusionForPackage(packageName: String?): EdgeExclusionMode {
        if (packageName.isNullOrEmpty()) return EdgeExclusionMode.NONE
        return fastExclusionsMap[packageName] ?: EdgeExclusionMode.NONE
    }

    fun enqueueWindowStateChanged(
        eventType: Int,
        eventWindowId: Int,
        eventPackageName: String?,
        eventClassName: String? = null,
        observedWindows: List<com.switchr.app.trigger.ObservedWindow> = emptyList(),
        dynamicImePackages: Set<String> = emptySet(),
    ): Boolean {
        val capturedAtEpochMs = clock.nowEpochMs()
        val signal = WindowStateEventSignal(
            eventType = eventType,
            eventWindowId = eventWindowId,
            eventPackageName = eventPackageName,
            eventClassName = eventClassName,
            observedWindows = observedWindows,
            dynamicImePackages = dynamicImePackages,
            capturedAtEpochMs = capturedAtEpochMs,
        )
        return eventChannel.trySend(QueueItem.Event(signal)).isSuccess
    }

    suspend fun recordWindowStateChanged(
        eventType: Int,
        eventWindowId: Int,
        eventPackageName: String?,
        eventClassName: String? = null,
        observedWindows: List<com.switchr.app.trigger.ObservedWindow> = emptyList(),
        dynamicImePackages: Set<String> = emptySet(),
        capturedAtEpochMs: Long = clock.nowEpochMs(),
    ) {
        val signal = WindowStateEventSignal(
            eventType = eventType,
            eventWindowId = eventWindowId,
            eventPackageName = eventPackageName,
            eventClassName = eventClassName,
            observedWindows = observedWindows,
            dynamicImePackages = dynamicImePackages,
            capturedAtEpochMs = capturedAtEpochMs,
        )
        processWindowStateSignal(signal)
    }

    fun enqueueHomeForeground(homePackage: String? = null): Boolean =
        eventChannel.trySend(QueueItem.HomeForeground(homePackage)).isSuccess

    suspend fun recordHomeForeground(homePackage: String? = null) {
        val normHome = homePackage?.trim()?.takeIf {
            it.isNotEmpty() &&
                it != ownPackageName &&
                it != WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE
        }
        mutex.withLock {
            if (!isHydrated) {
                pendingLastValidForegroundPackage = null
                if (normHome != null) {
                    pendingPreHydrationHomePackage = normHome
                    pendingPreHydrationHomeClearedToNull = false
                } else {
                    pendingPreHydrationHomePackage = null
                    pendingPreHydrationHomeClearedToNull = true
                }
                return@withLock
            }
            if (normHome != null && cachedHomePackages.isEmpty()) {
                refreshHomePackagesLocked()
            }
            val prevForeground = currentExternalForegroundPackage
            currentExternalForegroundPackage = normHome
            if (prevForeground != normHome) {
                publishSnapshotLocked()
            }
        }
    }

    internal suspend fun awaitEventQueueIdle() {
        val ack = CompletableDeferred<Unit>()
        eventChannel.send(QueueItem.Barrier(ack))
        ack.await()
    }

    fun close() {
        consumerJob.cancel()
        eventChannel.close()
    }

    suspend fun hydrate(): MruRuntimeSnapshot = mutex.withLock {
        hydrateOrRefreshLocked()
        mutableState.value
    }

    suspend fun refreshBootstrap(): MruRuntimeSnapshot = mutex.withLock {
        hydrateOrRefreshLocked()
        mutableState.value
    }

    suspend fun pinApp(
        slot: PinnedSetSlot,
        item: PinnedItemSpec,
    ): MruMutationResult = commitConfigMutationLocked(
        validateCandidate = {
            if (isExcludedFromPinning(item)) "home_or_own_package_not_pinnable" else null
        },
        transform = { current ->
            val existing = current.pinnedApps.itemsForSlot(slot)
            if (existing.any { it.packageName == item.packageName && it.secondaryPackageName == item.secondaryPackageName }) {
                current
            } else {
                current.copy(pinnedApps = current.pinnedApps.withSlot(slot, existing + item))
            }
        },
    )

    suspend fun pinApp(
        slot: PinnedSetSlot,
        packageName: String,
        secondaryPackageName: String? = null,
        activityName: String? = null,
    ): MruMutationResult {
        val trimmedPkg = packageName.trim()
        if (trimmedPkg.isEmpty()) {
            return MruMutationResult.ValidationRejected("blank_package_name")
        }
        val trimmedSecondary = if (secondaryPackageName != null) {
            val t = secondaryPackageName.trim()
            if (t.isEmpty()) {
                return MruMutationResult.ValidationRejected("blank_secondary_package_name")
            }
            if (t == trimmedPkg) {
                return MruMutationResult.ValidationRejected("degenerate_app_pair")
            }
            t
        } else {
            null
        }
        val trimmedActivity = if (activityName != null) {
            val t = activityName.trim()
            if (t.isEmpty()) {
                return MruMutationResult.ValidationRejected("blank_activity_name")
            }
            t
        } else {
            null
        }
        return pinApp(
            slot = slot,
            item = PinnedItemSpec(
                packageName = trimmedPkg,
                secondaryPackageName = trimmedSecondary,
                activityName = trimmedActivity,
            ),
        )
    }

    suspend fun unpinApp(
        slot: PinnedSetSlot,
        packageName: String,
        secondaryPackageName: String? = null,
    ): MruMutationResult {
        val trimmedPkg = packageName.trim()
        if (trimmedPkg.isEmpty()) {
            return MruMutationResult.ValidationRejected("blank_package_name")
        }
        val trimmedSecondary = if (secondaryPackageName != null) {
            val t = secondaryPackageName.trim()
            if (t.isEmpty()) {
                return MruMutationResult.ValidationRejected("blank_secondary_package_name")
            }
            t
        } else {
            null
        }
        return commitConfigMutationLocked { current ->
            val filtered = current.pinnedApps.itemsForSlot(slot).filterNot {
                it.packageName == trimmedPkg && it.secondaryPackageName == trimmedSecondary
            }
            current.copy(pinnedApps = current.pinnedApps.withSlot(slot, filtered))
        }
    }

    suspend fun setPinnedApps(pinnedApps: PinnedAppsConfig): MruMutationResult =
        commitConfigMutationLocked(
            validateCandidate = {
                val hasInvalid = PinnedSetSlot.entries.any { slot ->
                    pinnedApps.itemsForSlot(slot).any(::isExcludedFromPinning)
                }
                if (hasInvalid) "home_or_own_package_not_pinnable" else null
            },
            transform = { current ->
                current.copy(pinnedApps = pinnedApps)
            },
        )

    suspend fun reorderPinnedSlot(
        slot: PinnedSetSlot,
        fromIndex: Int,
        toIndex: Int,
    ): MruMutationResult = commitConfigMutationLocked(
        validateCandidate = {
            val items = committedState.pinnedApps.itemsForSlot(slot)
            if (fromIndex !in items.indices || toIndex !in items.indices) {
                "pinned_index_out_of_bounds"
            } else {
                null
            }
        },
        transform = { current ->
            val items = current.pinnedApps.itemsForSlot(slot)
            if (fromIndex == toIndex) {
                current
            } else {
                val mutable = items.toMutableList()
                val moved = mutable.removeAt(fromIndex)
                mutable.add(toIndex, moved)
                current.copy(pinnedApps = current.pinnedApps.withSlot(slot, mutable))
            }
        },
    )

    suspend fun replacePinnedSlot(
        slot: PinnedSetSlot,
        orderedItems: List<PinnedItemSpec>,
    ): MruMutationResult {
        val defensiveItems = java.util.List.copyOf(orderedItems)
        return commitConfigMutationLocked(
            validateCandidate = {
                if (defensiveItems.any(::isExcludedFromPinning)) {
                    "home_or_own_package_not_pinnable"
                } else {
                    null
                }
            },
            transform = { current ->
                current.copy(pinnedApps = current.pinnedApps.withSlot(slot, defensiveItems))
            },
        )
    }

    suspend fun setPinnedSetBinding(binding: PinnedSetBinding): MruMutationResult =
        commitConfigMutationLocked { current ->
            current.copy(pinnedSetBinding = binding)
        }

    suspend fun setPackageBlacklisted(
        packageName: String,
        blacklisted: Boolean,
    ): MruMutationResult {
        val trimmedPkg = packageName.trim()
        if (trimmedPkg.isEmpty()) {
            return MruMutationResult.ValidationRejected("blank_package_name")
        }
        return commitConfigMutationLocked { current ->
            val next = if (blacklisted) {
                current.blacklistedPackages + trimmedPkg
            } else {
                current.blacklistedPackages - trimmedPkg
            }
            current.copy(blacklistedPackages = next)
        }
    }

    suspend fun setBlacklist(packages: Set<String>): MruMutationResult {
        val normalized = LinkedHashSet<String>(packages.size)
        for (raw in packages) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                return MruMutationResult.ValidationRejected("blank_package_name")
            }
            normalized.add(trimmed)
        }
        return commitConfigMutationLocked { current ->
            current.copy(blacklistedPackages = normalized)
        }
    }

    suspend fun setEdgeExclusion(
        packageName: String,
        mode: EdgeExclusionMode,
    ): MruMutationResult {
        val trimmedPkg = packageName.trim()
        if (trimmedPkg.isEmpty()) {
            return MruMutationResult.ValidationRejected("blank_package_name")
        }
        return commitConfigMutationLocked { current ->
            val next = LinkedHashMap(current.edgeExclusions)
            if (mode == EdgeExclusionMode.NONE) {
                next.remove(trimmedPkg)
            } else {
                next[trimmedPkg] = mode
            }
            current.copy(edgeExclusions = next)
        }
    }

    suspend fun setEdgeExclusions(exclusions: Map<String, EdgeExclusionMode>): MruMutationResult {
        val normalized = LinkedHashMap<String, EdgeExclusionMode>(exclusions.size)
        for ((rawPkg, mode) in exclusions) {
            val trimmed = rawPkg.trim()
            if (trimmed.isEmpty()) {
                return MruMutationResult.ValidationRejected("blank_package_name")
            }
            if (mode != EdgeExclusionMode.NONE) {
                normalized[trimmed] = mode
            }
        }
        return commitConfigMutationLocked { current ->
            current.copy(edgeExclusions = normalized)
        }
    }

    suspend fun updateAccentColors(accentsByPackage: Map<String, Int>) {
        mutex.withLock {
            val filtered = buildMap<String, Int>(accentsByPackage.size) {
                for ((rawPkg, argb) in accentsByPackage) {
                    val trimmed = rawPkg.trim()
                    if (trimmed.isNotEmpty() &&
                        trimmed != ownPackageName &&
                        trimmed !in cachedHomePackages
                    ) {
                        put(trimmed, argb)
                    }
                }
            }
            val nextMap = java.util.Map.copyOf(filtered)
            if (nextMap != cachedAccentColorsByPackage) {
                cachedAccentColorsByPackage = nextMap
                publishSnapshotLocked()
            }
        }
    }

    suspend fun updateRunningTasksSnapshot(
        runningPackages: Set<String>,
        taskIdsByPackage: Map<String, Int>,
    ) {
        mutex.withLock {
            val filteredPkgs = LinkedHashSet<String>(runningPackages.size)
            for (raw in runningPackages) {
                val trimmed = raw.trim()
                if (trimmed.isNotEmpty() &&
                    trimmed != ownPackageName &&
                    trimmed !in cachedHomePackages
                ) {
                    filteredPkgs.add(trimmed)
                }
            }
            val filteredTasks = LinkedHashMap<String, Int>(taskIdsByPackage.size)
            for ((rawPkg, tid) in taskIdsByPackage) {
                val trimmed = rawPkg.trim()
                if (trimmed.isNotEmpty() &&
                    tid >= 0 &&
                    trimmed != ownPackageName &&
                    trimmed !in cachedHomePackages
                ) {
                    filteredTasks[trimmed] = tid
                }
            }
            val nextPkgs = java.util.Set.copyOf(filteredPkgs)
            val nextTasks = java.util.Map.copyOf(filteredTasks)
            if (nextPkgs != cachedRunningPackages || nextTasks != cachedTaskIdsByPackage) {
                cachedRunningPackages = nextPkgs
                cachedTaskIdsByPackage = nextTasks
                publishSnapshotLocked()
            }
        }
    }

    suspend fun onAppForceClosed(packageName: String) {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) return

        mutex.withLock {
            val hydrated = ensureHydratedLocked()
            pendingPreHydrationEntries.removeAll { it.packageName == trimmed }
            if (currentExternalForegroundPackage == trimmed) {
                currentExternalForegroundPackage = null
            }
            if (pendingLastValidForegroundPackage == trimmed) {
                pendingLastValidForegroundPackage = null
            }
            if (cachedRunningPackages.contains(trimmed)) {
                val nextPkgs = LinkedHashSet(cachedRunningPackages)
                nextPkgs.remove(trimmed)
                cachedRunningPackages = java.util.Set.copyOf(nextPkgs)
            }
            if (cachedTaskIdsByPackage.containsKey(trimmed)) {
                val nextTasks = LinkedHashMap(cachedTaskIdsByPackage)
                nextTasks.remove(trimmed)
                cachedTaskIdsByPackage = java.util.Map.copyOf(nextTasks)
            }

            val filteredEntries = committedState.mruEntries.filterNot { it.packageName == trimmed }
            val candidateState = committedState.copy(mruEntries = filteredEntries)

            if (!hydrated) {
                committedState = candidateState
                mruDirty = true
                isPersistenceDegraded = true
                publishSnapshotLocked()
                return@withLock
            }

            if (filteredEntries != committedState.mruEntries || isPersistenceDegraded) {
                try {
                    if (isPersistenceDegraded) {
                        persistence.writeState(candidateState)
                    } else {
                        persistence.writeMruEntries(filteredEntries)
                    }
                    committedState = candidateState
                    mruDirty = false
                    isPersistenceDegraded = false
                    lastPersistenceError = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed to persist MRU after force-close of $trimmed", e)
                    lastPersistenceError = e.message ?: e.javaClass.simpleName
                    committedState = candidateState
                    mruDirty = true
                    isPersistenceDegraded = true
                }
            }

            publishSnapshotLocked()
        }
    }

    suspend fun onPackageRemoved(packageName: String) {
        onPackagesUnavailable(listOf(packageName), replacing = false)
    }

    suspend fun onPackagesUnavailable(
        packageNames: List<String>,
        replacing: Boolean,
    ) {
        if (replacing) return
        val removed = LinkedHashSet<String>(packageNames.size)
        for (raw in packageNames) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) {
                removed.add(trimmed)
            }
        }
        if (removed.isEmpty()) return

        mutex.withLock {
            val hydrated = ensureHydratedLocked()
            if (cachedHomePackages.isNotEmpty()) {
                val remainingHome = cachedHomePackages - removed
                if (remainingHome.size != cachedHomePackages.size) {
                    cachedHomePackages = java.util.Set.copyOf(remainingHome)
                }
            }
            if (cachedCatalog.appsByPackage.isNotEmpty()) {
                val updatedMap = LinkedHashMap(cachedCatalog.appsByPackage)
                var removedFromCatalog = false
                for (pkg in removed) {
                    if (updatedMap.remove(pkg) != null) {
                        removedFromCatalog = true
                    }
                }
                if (removedFromCatalog) {
                    cachedCatalog = cachedCatalog.copy(appsByPackage = updatedMap)
                }
            }
            pendingPreHydrationEntries.removeAll { it.packageName in removed }
            if (currentExternalForegroundPackage in removed) {
                currentExternalForegroundPackage = null
            }
            if (pendingLastValidForegroundPackage in removed) {
                pendingLastValidForegroundPackage = null
            }
            if (pendingPreHydrationHomePackage in removed) {
                pendingPreHydrationHomePackage = null
            }
            if (cachedAccentColorsByPackage.isNotEmpty()) {
                val remainingAccents = LinkedHashMap(cachedAccentColorsByPackage)
                var removedAccent = false
                for (pkg in removed) {
                    if (remainingAccents.remove(pkg) != null) {
                        removedAccent = true
                    }
                }
                if (removedAccent) {
                    cachedAccentColorsByPackage = java.util.Map.copyOf(remainingAccents)
                }
            }

            val prunedState = committedState.copy(
                mruEntries = committedState.mruEntries.filterNot { it.packageName in removed },
                pinnedApps = committedState.pinnedApps.withoutPackages(removed),
            )

            if (!hydrated) {
                committedState = prunedState
                mruDirty = true
                isPersistenceDegraded = true
                publishSnapshotLocked()
                return@withLock
            }

            if (prunedState != committedState || isPersistenceDegraded) {
                try {
                    persistence.writeState(prunedState)
                    committedState = prunedState
                    fastExclusionsMap = prunedState.edgeExclusions
                    mruDirty = false
                    isPersistenceDegraded = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed to persist MRU uninstall cleanup", e)
                    committedState = prunedState
                    fastExclusionsMap = prunedState.edgeExclusions
                    mruDirty = true
                    isPersistenceDegraded = true
                }
            }
            publishSnapshotLocked()
        }
    }

    suspend fun onPackageAdded(packageName: String) {
        refreshCatalogAfterPackageChange()
    }

    suspend fun onPackageChanged(packageName: String) {
        refreshCatalogAfterPackageChange()
    }

    suspend fun onPackagesAvailable(
        packageNames: List<String>,
        replacing: Boolean,
    ) {
        refreshCatalogAfterPackageChange()
    }

    private suspend fun refreshCatalogAfterPackageChange() {
        mutex.withLock {
            val activeHome = refreshHomePackagesLocked()
            val queriedCatalog = stripExcludedFromCatalog(safeQueryCatalog(), activeHome)
            cachedCatalog = if (queriedCatalog.isAuthoritative || !cachedCatalog.isAuthoritative) {
                queriedCatalog
            } else {
                stripExcludedFromCatalog(cachedCatalog, activeHome)
            }
            cachedImePackages = safeQueryImePackages()

            if (isHydrated) {
                val excluded = activeHome + ownPackageName
                val filteredMru = committedState.mruEntries.filter { entry ->
                    entry.packageName !in excluded &&
                        (!queriedCatalog.isAuthoritative || entry.packageName in queriedCatalog.appsByPackage)
                }
                val filteredPinned = committedState.pinnedApps.withoutPackages(excluded)
                if (filteredMru != committedState.mruEntries || filteredPinned != committedState.pinnedApps) {
                    val pinsChanged = filteredPinned != committedState.pinnedApps
                    val nextState = committedState.copy(
                        mruEntries = filteredMru,
                        pinnedApps = filteredPinned,
                    )
                    try {
                        if (pinsChanged || isPersistenceDegraded) {
                            persistence.writeState(nextState)
                        } else {
                            persistence.writeMruEntries(filteredMru)
                        }
                        committedState = nextState
                        mruDirty = false
                        isPersistenceDegraded = false
                        lastPersistenceError = null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        onErrorLogger("Failed to persist MRU catalog refresh cleanup", e)
                        committedState = nextState
                        mruDirty = true
                        isPersistenceDegraded = true
                    }
                }
            }
            publishSnapshotLocked()
        }
    }

    private suspend fun ensureHydratedLocked(): Boolean {
        if (isHydrated) return true
        return hydrateOrRefreshLocked()
    }

    private suspend fun hydrateOrRefreshLocked(): Boolean {
        val activeHome = refreshHomePackagesLocked()
        val queriedCatalog = stripExcludedFromCatalog(safeQueryCatalog(), activeHome)
        val queriedIme = safeQueryImePackages()
        val permState = safeCheckUsagePermission()

        cachedCatalog = if (queriedCatalog.isAuthoritative || !cachedCatalog.isAuthoritative) {
            queriedCatalog
        } else {
            stripExcludedFromCatalog(cachedCatalog, activeHome)
        }
        cachedImePackages = queriedIme
        cachedPermissionState = permState

        val diskReadResult = try {
            Result.success(persistence.readState())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onErrorLogger("Failed to read MRU DataStore state", e)
            lastPersistenceError = e.message ?: e.javaClass.simpleName
            Result.failure(e)
        }

        if (diskReadResult.isFailure) {
            isPersistenceDegraded = true
            publishSnapshotLocked()
            return false
        }

        val diskState = diskReadResult.getOrThrow()
        val nowMs = clock.nowEpochMs().coerceAtLeast(0L)
        val beginMs = (nowMs - lookbackWindowMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        val usageEvents = if (permState == UsageStatsPermissionState.GRANTED) {
            safeQueryResumeEvents(beginMs, nowMs)
        } else {
            emptyList()
        }

        val wasHydrated = isHydrated
        val excludedPackages = activeHome + ownPackageName
        val authoritativeInMemoryMru = committedState.mruEntries
        val mergeOutcome = mergePersistedAndUsageEvents(
            inMemoryMru = authoritativeInMemoryMru,
            diskMru = diskState.mruEntries,
            usageEvents = usageEvents,
            pendingPreHydrationEntries = pendingPreHydrationEntries,
            catalogSnapshot = queriedCatalog,
            ownPackageName = ownPackageName,
            knownNonAppPackages = queriedIme + activeHome,
            nowMs = nowMs,
        )

        val candidateState = if (!wasHydrated) {
            MruPersistedState(
                mruEntries = mergeOutcome.mergedEntries,
                pinnedApps = diskState.pinnedApps.withoutPackages(excludedPackages),
                pinnedSetBinding = diskState.pinnedSetBinding,
                blacklistedPackages = diskState.blacklistedPackages,
                edgeExclusions = diskState.edgeExclusions,
            )
        } else {
            // Preserve authoritative in-memory config across bootstrap refresh while pruning CATEGORY_HOME packages.
            committedState.copy(
                mruEntries = mergeOutcome.mergedEntries,
                pinnedApps = committedState.pinnedApps.withoutPackages(excludedPackages),
            )
        }

        lastBootstrapMergedCount = mergeOutcome.mergedUsageCount

        if (!wasHydrated) {
            isHydrated = true
            committedState = candidateState
            fastExclusionsMap = candidateState.edgeExclusions
            if (currentExternalForegroundPackage == null) {
                val pendingHome = pendingPreHydrationHomePackage
                if (pendingHome != null && (pendingHome in activeHome || activeHome.isEmpty())) {
                    currentExternalForegroundPackage = pendingHome
                } else if (pendingPreHydrationHomeClearedToNull) {
                    currentExternalForegroundPackage = null
                } else {
                    val survivingPendingFg = pendingPreHydrationEntries
                        .asReversed()
                        .firstOrNull { pending ->
                            candidateState.mruEntries.any { it.packageName == pending.packageName }
                        }
                        ?.packageName
                    if (survivingPendingFg != null) {
                        currentExternalForegroundPackage = survivingPendingFg
                    } else if (usageEvents.isNotEmpty()) {
                        val newestMruTs = candidateState.mruEntries.firstOrNull()?.lastActiveEpochMs ?: 0L
                        val safeNow = nowMs.coerceAtLeast(0L)
                        val nonAppPackages = queriedIme + excludedPackages
                        var bestUsagePkg: String? = null
                        var bestUsageTs = Long.MIN_VALUE
                        for (ev in usageEvents) {
                            if (ev.timestampEpochMs < 0L) continue
                            val evPkg = ev.packageName.trim()
                            if (evPkg.isEmpty()) continue
                            val clampedTs = ev.timestampEpochMs.coerceAtMost(safeNow)
                            val eligible = if (evPkg in activeHome) {
                                clampedTs >= newestMruTs
                            } else {
                                evPkg !in nonAppPackages &&
                                    candidateState.mruEntries.any { it.packageName == evPkg } &&
                                    clampedTs >= newestMruTs
                            }
                            if (eligible && clampedTs >= bestUsageTs) {
                                bestUsageTs = clampedTs
                                bestUsagePkg = evPkg
                            }
                        }
                        if (bestUsagePkg != null) {
                            currentExternalForegroundPackage = bestUsagePkg
                        }
                    }
                }
            }
        } else {
            committedState = candidateState
            fastExclusionsMap = candidateState.edgeExclusions
        }
        pendingPreHydrationEntries.clear()
        pendingLastValidForegroundPackage = null
        pendingPreHydrationHomePackage = null
        pendingPreHydrationHomeClearedToNull = false

        val pinsChangedOnDisk = candidateState.pinnedApps != diskState.pinnedApps
        val shouldPersistFull = isPersistenceDegraded || mruDirty || pinsChangedOnDisk
        val shouldPersistMruOnly = !shouldPersistFull && candidateState.mruEntries != diskState.mruEntries
        if (shouldPersistFull || shouldPersistMruOnly) {
            try {
                if (shouldPersistFull) {
                    persistence.writeState(candidateState)
                } else {
                    persistence.writeMruEntries(candidateState.mruEntries)
                }
                mruDirty = false
                isPersistenceDegraded = false
                lastPersistenceError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onErrorLogger("Failed to persist hydrated MRU entries", e)
                lastPersistenceError = e.message ?: e.javaClass.simpleName
                mruDirty = true
                isPersistenceDegraded = true
            }
        } else {
            mruDirty = false
            isPersistenceDegraded = false
            lastPersistenceError = null
        }

        publishSnapshotLocked()
        return true
    }

    private suspend fun commitConfigMutationLocked(
        validateCandidate: (() -> String?)? = null,
        transform: (MruPersistedState) -> MruPersistedState,
    ): MruMutationResult = mutex.withLock {
        if (!ensureHydratedLocked()) {
            return@withLock MruMutationResult.PersistenceFailed(
                lastPersistenceError ?: "hydration_read_failed",
            )
        }
        if (cachedHomePackages.isEmpty()) {
            refreshHomePackagesLocked()
        }
        val validationError = validateCandidate?.invoke()
        if (validationError != null) {
            return@withLock MruMutationResult.ValidationRejected(validationError)
        }

        val candidateState = transform(committedState)
        if (candidateState == committedState && !isPersistenceDegraded) {
            publishSnapshotLocked()
            return@withLock MruMutationResult.Committed
        }

        return@withLock try {
            persistence.writeState(candidateState)
            committedState = candidateState
            fastExclusionsMap = candidateState.edgeExclusions
            mruDirty = false
            isPersistenceDegraded = false
            lastPersistenceError = null
            publishSnapshotLocked()
            MruMutationResult.Committed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            onErrorLogger("MRU config persistence failed; rolled back in-memory state", e)
            lastPersistenceError = reason
            MruMutationResult.PersistenceFailed(reason)
        }
    }

    private suspend fun processWindowStateSignal(signal: WindowStateEventSignal) {
        if (signal.eventType != WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT) return
        val pkg = signal.eventPackageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == ownPackageName || pkg == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE) {
            return
        }

        if (signal.eventWindowId >= 0) {
            val matchingWindow = signal.observedWindows.firstOrNull { it.id == signal.eventWindowId }
            if (matchingWindow != null && matchingWindow.kind != WindowKind.APPLICATION) {
                return
            }
        }

        mutex.withLock {
            if (cachedImePackages.isEmpty()) {
                cachedImePackages = safeQueryImePackages()
            }
            var prunedByHotHomeRecovery = false
            if (cachedHomePackages.isEmpty()) {
                val recoveredHome = refreshHomePackagesLocked()
                if (recoveredHome.isNotEmpty()) {
                    cachedCatalog = stripExcludedFromCatalog(cachedCatalog, recoveredHome)
                    if (isHydrated) {
                        prunedByHotHomeRecovery = pruneExcludedHomeOnHotRecoveryLocked(recoveredHome)
                    }
                }
            }
            val allIme = cachedImePackages + signal.dynamicImePackages
            if (pkg in allIme) {
                if (prunedByHotHomeRecovery) {
                    publishSnapshotLocked()
                }
                return@withLock
            }

            if (pkg in cachedHomePackages) {
                if (!isHydrated) {
                    pendingPreHydrationHomePackage = pkg
                    pendingPreHydrationHomeClearedToNull = false
                    pendingLastValidForegroundPackage = null
                    return@withLock
                }
                val foregroundChanged = currentExternalForegroundPackage != pkg
                if (foregroundChanged || prunedByHotHomeRecovery) {
                    currentExternalForegroundPackage = pkg
                    publishSnapshotLocked()
                }
                return@withLock
            }

            val entryTs = signal.capturedAtEpochMs.coerceAtLeast(0L)

            if (!isHydrated) {
                if (cachedCatalog.isAuthoritative && pkg !in cachedCatalog.appsByPackage) {
                    return@withLock
                }
                val resolvedActivity = cachedCatalog.appsByPackage[pkg]?.activityName
                pendingPreHydrationEntries += MruEntry(
                    packageName = pkg,
                    activityName = resolvedActivity,
                    lastActiveEpochMs = entryTs,
                )
                if (pendingPreHydrationEntries.size > MAX_PENDING_PRE_HYDRATION) {
                    pendingPreHydrationEntries.removeAt(0)
                }
                pendingLastValidForegroundPackage = pkg
                pendingPreHydrationHomePackage = null
                pendingPreHydrationHomeClearedToNull = false
                return@withLock
            }

            val isKnownLaunchable = if (cachedCatalog.isAuthoritative) {
                pkg in cachedCatalog.appsByPackage
            } else {
                pkg in cachedCatalog.appsByPackage || committedState.mruEntries.any { it.packageName == pkg }
            }
            if (!isKnownLaunchable) {
                if (prunedByHotHomeRecovery) {
                    publishSnapshotLocked()
                }
                return@withLock
            }

            val resolvedActivity = cachedCatalog.appsByPackage[pkg]?.activityName
                ?: committedState.mruEntries.firstOrNull { it.packageName == pkg }?.activityName
            val remaining = committedState.mruEntries.filterNot { it.packageName == pkg }
            val monotonicEntryTs = maxOf(
                entryTs,
                remaining.maxOfOrNull { it.lastActiveEpochMs } ?: 0L,
            )
            val insertIdx = remaining.indexOfFirst { it.lastActiveEpochMs <= monotonicEntryTs }
                .let { if (it < 0) remaining.size else it }
            val nextList = ArrayList<MruEntry>(minOf(MAX_MRU_HISTORY_SIZE, remaining.size + 1))
            for (i in remaining.indices) {
                if (i == insertIdx) {
                    nextList += MruEntry(
                        packageName = pkg,
                        activityName = resolvedActivity,
                        lastActiveEpochMs = monotonicEntryTs,
                    )
                }
                if (nextList.size < MAX_MRU_HISTORY_SIZE) {
                    nextList += remaining[i]
                }
            }
            if (insertIdx >= remaining.size && nextList.size < MAX_MRU_HISTORY_SIZE) {
                nextList += MruEntry(
                    packageName = pkg,
                    activityName = resolvedActivity,
                    lastActiveEpochMs = monotonicEntryTs,
                )
            }
            val normalizedEntries = java.util.List.copyOf(nextList)
            val prevForeground = currentExternalForegroundPackage
            currentExternalForegroundPackage = pkg

            if (normalizedEntries != committedState.mruEntries || isPersistenceDegraded) {
                val candidateState = committedState.copy(mruEntries = normalizedEntries)
                try {
                    if (isPersistenceDegraded) {
                        persistence.writeState(candidateState)
                    } else {
                        persistence.writeMruEntries(normalizedEntries)
                    }
                    committedState = candidateState
                    mruDirty = false
                    isPersistenceDegraded = false
                    lastPersistenceError = null
                } catch (e: CancellationException) {
                    currentExternalForegroundPackage = prevForeground
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed to persist live MRU transition for $pkg", e)
                    lastPersistenceError = e.message ?: e.javaClass.simpleName
                    committedState = candidateState
                    mruDirty = true
                    isPersistenceDegraded = true
                }
            }

            publishSnapshotLocked()
        }
    }

    private fun publishSnapshotLocked() {
        val catalogMap = cachedCatalog.appsByPackage
        val leftSlot = when (committedState.pinnedSetBinding) {
            PinnedSetBinding.SHARED -> PinnedSetSlot.SHARED
            PinnedSetBinding.PER_EDGE -> PinnedSetSlot.LEFT
        }
        val rightSlot = when (committedState.pinnedSetBinding) {
            PinnedSetBinding.SHARED -> PinnedSetSlot.SHARED
            PinnedSetBinding.PER_EDGE -> PinnedSetSlot.RIGHT
        }

        val leftItems = MruListCombiner.buildItems(
            pinnedSlot = leftSlot,
            pinnedApps = committedState.pinnedApps,
            mruEntries = committedState.mruEntries,
            blacklistedPackages = committedState.blacklistedPackages,
            catalog = catalogMap,
            ownPackageName = ownPackageName,
            homePackages = cachedHomePackages,
            accentColorsByPackage = cachedAccentColorsByPackage,
            currentExternalForegroundPackage = currentExternalForegroundPackage,
            runningPackages = cachedRunningPackages,
            taskIdsByPackage = cachedTaskIdsByPackage,
        )
        val rightItems = MruListCombiner.buildItems(
            pinnedSlot = rightSlot,
            pinnedApps = committedState.pinnedApps,
            mruEntries = committedState.mruEntries,
            blacklistedPackages = committedState.blacklistedPackages,
            catalog = catalogMap,
            ownPackageName = ownPackageName,
            homePackages = cachedHomePackages,
            accentColorsByPackage = cachedAccentColorsByPackage,
            currentExternalForegroundPackage = currentExternalForegroundPackage,
            runningPackages = cachedRunningPackages,
            taskIdsByPackage = cachedTaskIdsByPackage,
        )
        val quickTarget = MruListCombiner.resolveQuickSwitchTarget(
            mruEntries = committedState.mruEntries,
            currentExternalForegroundPackage = currentExternalForegroundPackage,
            blacklistedPackages = committedState.blacklistedPackages,
            catalog = catalogMap,
            ownPackageName = ownPackageName,
            homePackages = cachedHomePackages,
            accentColorsByPackage = cachedAccentColorsByPackage,
            runningPackages = cachedRunningPackages,
            taskIdsByPackage = cachedTaskIdsByPackage,
        )

        val sortedLaunchableApps = catalogMap.values.sortedWith(
            compareBy<LaunchableAppInfo> { it.label.lowercase(Locale.ROOT) }
                .thenBy { it.packageName },
        )

        val snapshot = MruRuntimeSnapshot(
            isHydrated = isHydrated,
            isPersistenceDegraded = isPersistenceDegraded,
            currentExternalForegroundPackage = currentExternalForegroundPackage,
            quickSwitchTarget = quickTarget,
            mruHistory = committedState.mruEntries,
            pinnedApps = committedState.pinnedApps,
            pinnedSetBinding = committedState.pinnedSetBinding,
            blacklistedPackages = committedState.blacklistedPackages,
            edgeExclusions = committedState.edgeExclusions,
            installedLaunchableCount = catalogMap.size,
            usageStatsPermission = cachedPermissionState,
            lastBootstrapMergedCount = lastBootstrapMergedCount,
            leftSwitcherItems = leftItems,
            rightSwitcherItems = rightItems,
            launchableApps = sortedLaunchableApps,
        )
        mutableState.value = snapshot
        onSnapshotPublished(snapshot)
    }

    private fun isExcludedFromPinning(item: PinnedItemSpec): Boolean =
        item.referencesPackage(ownPackageName) ||
            cachedHomePackages.any { item.referencesPackage(it) }

    private fun refreshHomePackagesLocked(): Set<String> {
        val queried = try {
            homeResolver.queryHomePackages()
        } catch (e: Exception) {
            onErrorLogger("Failed to query CATEGORY_HOME packages", e)
            emptySet()
        }
        val normalized = LinkedHashSet<String>(queried.size)
        for (raw in queried) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty() && trimmed != ownPackageName) {
                normalized.add(trimmed)
            }
        }
        if (normalized.isNotEmpty()) {
            cachedHomePackages = java.util.Set.copyOf(normalized)
        }
        return cachedHomePackages
    }

    private fun stripExcludedFromCatalog(
        snapshot: CatalogSnapshot,
        homePackages: Set<String>,
    ): CatalogSnapshot {
        val needsStrip = ownPackageName in snapshot.appsByPackage ||
            homePackages.any { it in snapshot.appsByPackage }
        if (!needsStrip) return snapshot
        val filtered = LinkedHashMap<String, LaunchableAppInfo>(snapshot.appsByPackage.size)
        for ((pkg, info) in snapshot.appsByPackage) {
            if (pkg != ownPackageName && pkg !in homePackages) {
                filtered[pkg] = info
            }
        }
        return snapshot.copy(appsByPackage = filtered)
    }

    private suspend fun pruneExcludedHomeOnHotRecoveryLocked(recoveredHome: Set<String>): Boolean {
        val excluded = recoveredHome + ownPackageName
        pendingPreHydrationEntries.removeAll { it.packageName in excluded }
        val filteredMru = committedState.mruEntries.filterNot { it.packageName in excluded }
        val filteredPinned = committedState.pinnedApps.withoutPackages(excluded)
        if (filteredMru == committedState.mruEntries && filteredPinned == committedState.pinnedApps) {
            return false
        }
        val pinsChanged = filteredPinned != committedState.pinnedApps
        val nextState = committedState.copy(
            mruEntries = filteredMru,
            pinnedApps = filteredPinned,
        )
        try {
            if (pinsChanged || isPersistenceDegraded) {
                persistence.writeState(nextState)
            } else {
                persistence.writeMruEntries(filteredMru)
            }
            committedState = nextState
            mruDirty = false
            isPersistenceDegraded = false
            lastPersistenceError = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onErrorLogger("Failed to persist hot CATEGORY_HOME pruning", e)
            lastPersistenceError = e.message ?: e.javaClass.simpleName
            committedState = nextState
            mruDirty = true
            isPersistenceDegraded = true
        }
        return true
    }

    private fun safeQueryCatalog(): CatalogSnapshot = try {
        catalog.queryLaunchableApps()
    } catch (e: Exception) {
        onErrorLogger("Failed to query launchable apps catalog", e)
        CatalogSnapshot(isAuthoritative = false)
    }

    private fun safeQueryImePackages(): Set<String> = try {
        imeResolver.queryImePackages()
    } catch (e: Exception) {
        onErrorLogger("Failed to query IME packages", e)
        emptySet()
    }

    private fun safeCheckUsagePermission(): UsageStatsPermissionState = try {
        usageStatsGateway.checkPermission()
    } catch (e: Exception) {
        onErrorLogger("Failed to check UsageStats permission", e)
        UsageStatsPermissionState.UNAVAILABLE
    }

    private fun safeQueryResumeEvents(beginMs: Long, endMs: Long): List<UsageResumeEvent> = try {
        usageStatsGateway.queryResumeEvents(beginMs, endMs)
    } catch (e: Exception) {
        onErrorLogger("Failed to query UsageStats resume events", e)
        emptyList()
    }

    companion object {
        const val DEFAULT_OWN_PACKAGE_NAME: String = "com.switchr.app"
        const val DEFAULT_USAGE_STATS_LOOKBACK_MS: Long = 24L * 60L * 60L * 1000L
        private const val EVENT_CHANNEL_CAPACITY: Int = 64
        private const val MAX_PENDING_PRE_HYDRATION: Int = 64

        internal fun mergePersistedAndUsageEvents(
            inMemoryMru: List<MruEntry>,
            diskMru: List<MruEntry>,
            usageEvents: List<UsageResumeEvent>,
            pendingPreHydrationEntries: List<MruEntry>,
            catalogSnapshot: CatalogSnapshot,
            ownPackageName: String,
            knownNonAppPackages: Set<String>,
            nowMs: Long,
        ): MruMergeOutcome {
            val safeNowMs = nowMs.coerceAtLeast(0L)
            val nonAppPackages = knownNonAppPackages + ownPackageName + WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE
            val catalogMap = catalogSnapshot.appsByPackage

            var prunedInvalid = false
            val filteredInMemory = ArrayList<MruEntry>(inMemoryMru.size)
            for (entry in inMemoryMru) {
                val valid = entry.packageName !in nonAppPackages &&
                    (!catalogSnapshot.isAuthoritative || entry.packageName in catalogMap)
                if (valid) {
                    filteredInMemory += entry
                } else {
                    prunedInvalid = true
                }
            }

            val filteredDisk = ArrayList<MruEntry>(diskMru.size)
            for (entry in diskMru) {
                val valid = entry.packageName !in nonAppPackages &&
                    (!catalogSnapshot.isAuthoritative || entry.packageName in catalogMap)
                if (valid) {
                    filteredDisk += entry
                } else {
                    prunedInvalid = true
                }
            }

            val persistedActivityByPkg = LinkedHashMap<String, String?>(filteredInMemory.size + filteredDisk.size)
            val persistedBasePackages = LinkedHashSet<String>(filteredInMemory.size + filteredDisk.size)
            for (entry in filteredInMemory) {
                persistedBasePackages.add(entry.packageName)
                if (entry.packageName !in persistedActivityByPkg) {
                    persistedActivityByPkg[entry.packageName] = entry.activityName
                }
            }
            for (entry in filteredDisk) {
                persistedBasePackages.add(entry.packageName)
                if (entry.packageName !in persistedActivityByPkg) {
                    persistedActivityByPkg[entry.packageName] = entry.activityName
                }
            }

            val allowedWhenNonAuthoritative = persistedBasePackages + catalogMap.keys

            fun resolveNormalizedActivity(pkg: String): String? =
                catalogMap[pkg]?.activityName ?: persistedActivityByPkg[pkg]

            val candidatesByPkg = LinkedHashMap<String, CandidateRank>()
            var rankCounter = 0

            fun considerCandidate(entry: MruEntry) {
                val rank = rankCounter++
                val existing = candidatesByPkg[entry.packageName]
                if (existing == null ||
                    entry.lastActiveEpochMs > existing.entry.lastActiveEpochMs ||
                    (entry.lastActiveEpochMs == existing.entry.lastActiveEpochMs && rank < existing.priorityOrder)
                ) {
                    candidatesByPkg[entry.packageName] = CandidateRank(entry, rank)
                }
            }

            for (i in pendingPreHydrationEntries.lastIndex downTo 0) {
                val entry = pendingPreHydrationEntries[i]
                val pkg = entry.packageName
                if (pkg in nonAppPackages) continue
                val allowed = if (catalogSnapshot.isAuthoritative) {
                    pkg in catalogMap
                } else {
                    pkg in allowedWhenNonAuthoritative
                }
                if (!allowed) continue
                considerCandidate(
                    MruEntry(
                        packageName = pkg,
                        activityName = resolveNormalizedActivity(pkg),
                        lastActiveEpochMs = entry.lastActiveEpochMs.coerceAtMost(safeNowMs),
                    ),
                )
            }

            for (entry in filteredInMemory) {
                considerCandidate(
                    entry.copy(activityName = resolveNormalizedActivity(entry.packageName)),
                )
            }

            for (entry in filteredDisk) {
                considerCandidate(
                    entry.copy(activityName = resolveNormalizedActivity(entry.packageName)),
                )
            }

            val preUsageMaxByPkg = HashMap<String, Long>(candidatesByPkg.size)
            for ((pkg, candidate) in candidatesByPkg) {
                preUsageMaxByPkg[pkg] = candidate.entry.lastActiveEpochMs
            }

            val updatedUsagePackages = HashSet<String>()
            for (i in usageEvents.lastIndex downTo 0) {
                val event = usageEvents[i]
                if (event.timestampEpochMs < 0L) continue
                val pkg = event.packageName.trim()
                if (pkg.isEmpty() || pkg in nonAppPackages) continue
                val allowed = if (catalogSnapshot.isAuthoritative) {
                    pkg in catalogMap
                } else {
                    pkg in allowedWhenNonAuthoritative
                }
                if (!allowed) continue

                val clampedTs = event.timestampEpochMs.coerceAtMost(safeNowMs)
                val prevTs = preUsageMaxByPkg[pkg]
                if (prevTs == null || clampedTs > prevTs) {
                    updatedUsagePackages.add(pkg)
                }
                considerCandidate(
                    MruEntry(
                        packageName = pkg,
                        activityName = resolveNormalizedActivity(pkg),
                        lastActiveEpochMs = clampedTs,
                    ),
                )
            }

            val sorted = candidatesByPkg.values.sortedWith(
                compareByDescending<CandidateRank> { it.entry.lastActiveEpochMs }
                    .thenBy { it.priorityOrder },
            )
            val result = ArrayList<MruEntry>(minOf(MAX_MRU_HISTORY_SIZE, sorted.size))
            for (item in sorted) {
                result += item.entry
                if (result.size >= MAX_MRU_HISTORY_SIZE) break
            }

            return MruMergeOutcome(
                mergedEntries = java.util.List.copyOf(result),
                mergedUsageCount = updatedUsagePackages.size,
                prunedInvalidEntries = prunedInvalid,
            )
        }
    }
}

internal object TriggerMruSyncCoordinator {
    fun start(
        scope: CoroutineScope,
        mruEngine: MruEngine,
        triggerHub: EdgeTriggerRuntimeHub,
        isSessionValid: () -> Boolean = { true },
    ): Job = scope.launch {
        // Phase 1: Authoritative hydration from DataStore before any hub -> engine writes.
        val initialSnapshot = mruEngine.hydrate()
        if (!isSessionValid() || !initialSnapshot.isHydrated) {
            return@launch
        }

        // Phase 2: One-way seed from hydrated DataStore into EdgeTriggerRuntimeHub on BOTH edges.
        var seededHubConfig = triggerHub.configFlow.value
        triggerHub.updateConfig { current ->
            val next = if (current.appExclusions == initialSnapshot.edgeExclusions &&
                current.leftEdge.pinnedSetBinding == initialSnapshot.pinnedSetBinding &&
                current.rightEdge.pinnedSetBinding == initialSnapshot.pinnedSetBinding
            ) {
                current
            } else {
                current.copy(
                    appExclusions = initialSnapshot.edgeExclusions,
                    leftEdge = EdgeBehaviorConfig(
                        role = current.leftEdge.role,
                        pinnedSetBinding = initialSnapshot.pinnedSetBinding,
                    ),
                    rightEdge = EdgeBehaviorConfig(
                        role = current.rightEdge.role,
                        pinnedSetBinding = initialSnapshot.pinnedSetBinding,
                    ),
                )
            }
            seededHubConfig = next
            next
        }

        // Phase 3: Stable bidirectional sync strictly after Phase 2 seeding.
        launch {
            mruEngine.state.collect { snapshot ->
                if (!isSessionValid() || !snapshot.isHydrated) return@collect
                triggerHub.updateConfig { cfg ->
                    if (cfg.appExclusions == snapshot.edgeExclusions &&
                        cfg.leftEdge.pinnedSetBinding == snapshot.pinnedSetBinding &&
                        cfg.rightEdge.pinnedSetBinding == snapshot.pinnedSetBinding
                    ) {
                        cfg
                    } else {
                        cfg.copy(
                            appExclusions = snapshot.edgeExclusions,
                            leftEdge = cfg.leftEdge.copy(pinnedSetBinding = snapshot.pinnedSetBinding),
                            rightEdge = cfg.rightEdge.copy(pinnedSetBinding = snapshot.pinnedSetBinding),
                        )
                    }
                }
            }
        }

        launch {
            var lastSeenExclusions = seededHubConfig.appExclusions
            var lastSeenLeftBinding = seededHubConfig.leftEdge.pinnedSetBinding
            var lastSeenRightBinding = seededHubConfig.rightEdge.pinnedSetBinding

            triggerHub.configFlow.collect { cfg ->
                if (!isSessionValid()) return@collect
                val latestMru = mruEngine.state.value
                if (!latestMru.isHydrated) return@collect

                if (cfg.appExclusions != lastSeenExclusions) {
                    lastSeenExclusions = cfg.appExclusions
                    if (cfg.appExclusions != latestMru.edgeExclusions) {
                        mruEngine.setEdgeExclusions(cfg.appExclusions)
                    }
                }

                val leftChanged = cfg.leftEdge.pinnedSetBinding != lastSeenLeftBinding
                val rightChanged = cfg.rightEdge.pinnedSetBinding != lastSeenRightBinding
                if (leftChanged || rightChanged) {
                    lastSeenLeftBinding = cfg.leftEdge.pinnedSetBinding
                    lastSeenRightBinding = cfg.rightEdge.pinnedSetBinding
                    val currentMruAfterExcl = mruEngine.state.value
                    if (!currentMruAfterExcl.isHydrated) return@collect
                    val targetBinding = if (leftChanged) {
                        cfg.leftEdge.pinnedSetBinding
                    } else {
                        cfg.rightEdge.pinnedSetBinding
                    }
                    if (targetBinding != currentMruAfterExcl.pinnedSetBinding) {
                        mruEngine.setPinnedSetBinding(targetBinding)
                    }
                }
            }
        }
    }
}

/**
 * Coordinates reactive Shizuku 4B running-task metadata syncing onto [ioDispatcher] and immediate
 * cleanup whenever [ShizukuDiagnosticsSnapshot.capabilityState] leaves [PrivilegedCapabilityState.ShizukuReady].
 */
object PrivilegedMruSyncCoordinator {
    fun start(
        scope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        mruEngine: MruEngine,
        privilegedController: PrivilegedController,
        diagnosticsFlow: StateFlow<ShizukuDiagnosticsSnapshot>,
        externalRefreshSignals: Flow<Unit> = emptyFlow(),
        isSessionValid: () -> Boolean = { true },
    ): Job {
        val refreshChannel = Channel<Unit>(Channel.CONFLATED)
        return scope.launch(ioDispatcher) {
            if (isSessionValid() &&
                diagnosticsFlow.value.capabilityState is PrivilegedCapabilityState.ShizukuReady
            ) {
                refreshChannel.trySend(Unit)
            }

            launch {
                var wasReady = diagnosticsFlow.value.capabilityState is PrivilegedCapabilityState.ShizukuReady
                diagnosticsFlow
                    .map { it.capabilityState }
                    .distinctUntilChanged()
                    .collect { capability ->
                        if (!isSessionValid()) return@collect
                        if (capability is PrivilegedCapabilityState.ShizukuReady) {
                            wasReady = true
                            refreshChannel.trySend(Unit)
                        } else if (wasReady || capability !is PrivilegedCapabilityState.ShizukuReady) {
                            wasReady = false
                            mruEngine.updateRunningTasksSnapshot(emptySet(), emptyMap())
                        }
                    }
            }

            launch {
                externalRefreshSignals.collect {
                    if (isSessionValid() &&
                        diagnosticsFlow.value.capabilityState is PrivilegedCapabilityState.ShizukuReady
                    ) {
                        refreshChannel.trySend(Unit)
                    }
                }
            }

            for (signal in refreshChannel) {
                if (!isSessionValid()) break
                if (diagnosticsFlow.value.capabilityState !is PrivilegedCapabilityState.ShizukuReady) {
                    continue
                }
                val snap = try {
                    privilegedController.queryRunningTasksSnapshot()
                } catch (_: Throwable) {
                    continue
                }
                if (!isSessionValid()) break
                if (diagnosticsFlow.value.capabilityState is PrivilegedCapabilityState.ShizukuReady) {
                    mruEngine.updateRunningTasksSnapshot(
                        runningPackages = snap.runningPackages,
                        taskIdsByPackage = snap.taskIdsByPackage,
                    )
                    if (diagnosticsFlow.value.capabilityState !is PrivilegedCapabilityState.ShizukuReady) {
                        mruEngine.updateRunningTasksSnapshot(emptySet(), emptyMap())
                    }
                }
            }
        }
    }
}

class MruRuntimeHub {
    val stateFlow: MutableStateFlow<MruRuntimeSnapshot> = MutableStateFlow(MruRuntimeSnapshot())

    private val mutableCommandsFlow = MutableSharedFlow<MruRuntimeCommand>(
        replay = 0,
        extraBufferCapacity = COMMAND_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val commandsFlow: SharedFlow<MruRuntimeCommand> = mutableCommandsFlow.asSharedFlow()

    fun publishSnapshot(snapshot: MruRuntimeSnapshot) {
        stateFlow.value = snapshot
    }

    fun tryDispatch(command: MruRuntimeCommand): Boolean =
        mutableCommandsFlow.tryEmit(command)

    companion object {
        const val COMMAND_BUFFER_CAPACITY: Int = 32
    }
}
