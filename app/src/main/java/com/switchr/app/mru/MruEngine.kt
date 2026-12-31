package com.switchr.app.mru

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.HostedAppIdentityResolver
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.WebApkIdentityResolver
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
        catalogSnapshot: CatalogSnapshot? = null,
        currentExternalForegroundUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        accentColorsByApp: Map<AppProfileKey, Int> = emptyMap(),
        runningApps: Set<AppProfileKey> = emptySet(),
        taskIdsByApp: Map<AppProfileKey, Int> = emptyMap(),
        unreadBadgesByApp: Map<AppProfileKey, Int> = emptyMap(),
        unreadBadgesByPackage: Map<String, Int> = emptyMap(),
        hasAuthoritativeAppBadges: Boolean = false,
        additionalVisibleForegroundApps: Set<AppProfileKey> = emptySet(),
    ): List<SwitcherItemModel> {
        val resolvedCatalog = catalogSnapshot ?: CatalogSnapshot(catalog)
        val slotItems = pinnedApps.itemsForSlot(pinnedSlot)
        val result = ArrayList<SwitcherItemModel>(slotItems.size + mruEntries.size)
        val seenSingles = HashSet<AppProfileKey>()
        val seenPairs = HashSet<Pair<AppProfileKey, AppProfileKey>>()

        fun resolveAccent(info: LaunchableAppInfo): Int? =
            accentColorsByApp[info.profileKey]
                ?: if (info.userId == AppProfileKey.PERSONAL_USER_ID) accentColorsByPackage[info.packageName] else null

        fun isRunning(info: LaunchableAppInfo): Boolean =
            info.profileKey in runningApps ||
                (info.userId == AppProfileKey.PERSONAL_USER_ID && info.packageName in runningPackages)

        fun resolveTaskId(info: LaunchableAppInfo): Int? =
            taskIdsByApp[info.profileKey]
                ?: if (info.userId == AppProfileKey.PERSONAL_USER_ID) taskIdsByPackage[info.packageName] else null

        fun resolveUnreadCount(info: LaunchableAppInfo): Int {
            val exact = unreadBadgesByApp[info.profileKey]
            if (exact != null) return exact.coerceIn(0, 999)
            return if (!hasAuthoritativeAppBadges &&
                unreadBadgesByApp.isEmpty() &&
                info.userId == AppProfileKey.PERSONAL_USER_ID
            ) {
                (unreadBadgesByPackage[info.packageName] ?: 0).coerceIn(0, 999)
            } else {
                0
            }
        }

        for (pin in slotItems) {
            val primaryKey = pin.primaryProfileKey
            if (pin.packageName == ownPackageName ||
                primaryKey.toStorageKey() in blacklistedPackages ||
                pin.packageName in homePackages
            ) {
                continue
            }
            val primaryInfo = resolvedCatalog.find(primaryKey) ?: continue
            val secondaryPkg = pin.secondaryPackageName
            if (secondaryPkg != null) {
                val secondaryKey = pin.secondaryProfileKey ?: continue
                if (secondaryPkg == ownPackageName ||
                    secondaryKey.toStorageKey() in blacklistedPackages ||
                    secondaryPkg in homePackages
                ) {
                    continue
                }
                val secondaryInfo = resolvedCatalog.find(secondaryKey) ?: continue
                if (!seenPairs.add(primaryKey to secondaryKey)) {
                    continue
                }
                result += SwitcherItemModel(
                    packageName = primaryInfo.packageName,
                    activityName = pin.activityName ?: primaryInfo.activityName,
                    label = "${primaryInfo.label} + ${secondaryInfo.label}",
                    isPinned = true,
                    secondaryPackageName = secondaryInfo.packageName,
                    accentColorArgb = resolveAccent(primaryInfo),
                    unreadBadgeCount = (resolveUnreadCount(primaryInfo) + resolveUnreadCount(secondaryInfo)).coerceAtMost(999),
                    isRunningInMemory = isRunning(primaryInfo) || isRunning(secondaryInfo),
                    taskId = resolveTaskId(primaryInfo) ?: resolveTaskId(secondaryInfo),
                    userId = primaryInfo.userId,
                    secondaryUserId = secondaryInfo.userId,
                    isWorkProfile = primaryInfo.isWorkProfile,
                    isSecondaryWorkProfile = secondaryInfo.isWorkProfile,
                )
            } else {
                if (!seenSingles.add(primaryKey)) {
                    continue
                }
                result += SwitcherItemModel(
                    packageName = primaryInfo.packageName,
                    activityName = pin.activityName ?: primaryInfo.activityName,
                    label = primaryInfo.label,
                    isPinned = true,
                    accentColorArgb = resolveAccent(primaryInfo),
                    unreadBadgeCount = resolveUnreadCount(primaryInfo),
                    isRunningInMemory = isRunning(primaryInfo),
                    taskId = resolveTaskId(primaryInfo),
                    userId = primaryInfo.userId,
                    isWorkProfile = primaryInfo.isWorkProfile,
                )
            }
        }

        for (entry in mruEntries) {
            val key = entry.profileKey
            if (entry.packageName == ownPackageName ||
                key.toStorageKey() in blacklistedPackages ||
                entry.packageName in homePackages
            ) {
                continue
            }
            val appInfo = resolvedCatalog.find(key) ?: continue
            if (!seenSingles.add(key)) {
                // Continue deduplicating rather than aborting list construction (fixes v5.0 return-void bug).
                continue
            }
            result += SwitcherItemModel(
                packageName = appInfo.packageName,
                activityName = entry.activityName ?: appInfo.activityName,
                label = appInfo.label,
                isPinned = false,
                accentColorArgb = resolveAccent(appInfo),
                unreadBadgeCount = resolveUnreadCount(appInfo),
                isRunningInMemory = isRunning(appInfo),
                taskId = resolveTaskId(appInfo),
                userId = appInfo.userId,
                isWorkProfile = appInfo.isWorkProfile,
            )
        }

        val built = java.util.List.copyOf(result)
        return demoteActiveForegroundToEnd(
            items = built,
            effectiveForegroundPackage = currentExternalForegroundPackage,
            ownPackageName = ownPackageName,
            homePackages = homePackages,
            effectiveForegroundUserId = currentExternalForegroundUserId,
            additionalVisibleForegroundApps = additionalVisibleForegroundApps,
        )
    }

    /**
     * Keeps chronological MRU order for all other apps while moving the active non-Home foreground
     * app (or both concurrently visible split-screen apps when a 3rd unpinned app exists) to the end.
     */
    fun demoteActiveForegroundToEnd(
        items: List<SwitcherItemModel>,
        effectiveForegroundPackage: String?,
        ownPackageName: String,
        homePackages: Set<String> = emptySet(),
        effectiveForegroundUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        additionalVisibleForegroundApps: Set<AppProfileKey> = emptySet(),
    ): List<SwitcherItemModel> {
        val fg = effectiveForegroundPackage?.trim()?.takeIf { it.isNotEmpty() } ?: return items
        if (fg == ownPackageName || fg in homePackages || effectiveForegroundUserId < 0) {
            return items
        }
        if (fg.contains('@') || fg.any { it.isWhitespace() }) {
            return items
        }
        val primaryFg = AppProfileKey(fg, effectiveForegroundUserId)
        val allVisible = LinkedHashSet<AppProfileKey>(1 + additionalVisibleForegroundApps.size).apply {
            add(primaryFg)
            for (extra in additionalVisibleForegroundApps) {
                if (extra.userId >= 0 &&
                    extra.packageName != ownPackageName &&
                    extra.packageName !in homePackages
                ) {
                    add(extra)
                }
            }
        }
        var unpinnedCount = 0
        var hasThirdUnpinnedApp = false
        for (i in items.indices) {
            val item = items[i]
            if (!item.isPinned) {
                unpinnedCount++
                if (!item.isAppPair && item.primaryProfileKey !in allVisible) {
                    hasThirdUnpinnedApp = true
                }
            }
        }
        if (unpinnedCount < 2) {
            return items
        }
        val keysToDemote = if (allVisible.size >= 2 && hasThirdUnpinnedApp) {
            allVisible
        } else {
            setOf(primaryFg)
        }
        val kept = ArrayList<SwitcherItemModel>(items.size)
        val demoted = ArrayList<SwitcherItemModel>(keysToDemote.size)
        for (i in items.indices) {
            val item = items[i]
            if (!item.isPinned && !item.isAppPair && item.primaryProfileKey in keysToDemote) {
                demoted += item
            } else {
                kept += item
            }
        }
        if (demoted.isEmpty()) {
            return items
        }
        val reordered = ArrayList<SwitcherItemModel>(items.size).apply {
            addAll(kept)
            addAll(demoted)
        }
        return if (reordered == items) items else java.util.List.copyOf(reordered)
    }

    /**
     * Synchronous two-phase reconciliation for gesture-start races:
     * Phase 1 conditionally restores previously demoted simple MRU items when foreground or the
     * split-screen visible set has changed;
     * Phase 2 unconditionally demotes the live effective foreground app(s) to the end of MRU.
     */
    fun reconcileItemsForLiveForeground(
        snapshotItems: List<SwitcherItemModel>,
        snapshotForegroundPackage: String?,
        mostRecentChronologicalPackage: String?,
        effectiveForegroundPackage: String?,
        ownPackageName: String,
        homePackages: Set<String>,
        snapshotForegroundUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        mostRecentChronologicalUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        effectiveForegroundUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        additionalVisibleForegroundApps: Set<AppProfileKey> = emptySet(),
        chronologicalMruOrder: List<AppProfileKey> = emptyList(),
        snapshotAdditionalVisibleApps: Set<AppProfileKey> = emptySet(),
    ): List<SwitcherItemModel> {
        val snapFg = snapshotForegroundPackage?.trim()?.takeIf { it.isNotEmpty() }
        val effFg = effectiveForegroundPackage?.trim()?.takeIf { it.isNotEmpty() }
        val fgChanged = snapFg != effFg || snapshotForegroundUserId != effectiveForegroundUserId
        val visibleSetChanged = fgChanged || additionalVisibleForegroundApps != snapshotAdditionalVisibleApps
        val baseItems = if (visibleSetChanged && chronologicalMruOrder.isNotEmpty()) {
            val rankByKey = HashMap<AppProfileKey, Int>(chronologicalMruOrder.size)
            for (i in chronologicalMruOrder.indices) {
                rankByKey.putIfAbsent(chronologicalMruOrder[i], i)
            }
            val pinned = ArrayList<SwitcherItemModel>(snapshotItems.size)
            val unpinned = ArrayList<SwitcherItemModel>(snapshotItems.size)
            for (i in snapshotItems.indices) {
                val item = snapshotItems[i]
                if (item.isPinned) {
                    pinned += item
                } else {
                    unpinned += item
                }
            }
            if (unpinned.size >= 2) {
                unpinned.sortWith(compareBy { rankByKey[it.primaryProfileKey] ?: Int.MAX_VALUE })
                val restored = ArrayList<SwitcherItemModel>(snapshotItems.size).apply {
                    addAll(pinned)
                    addAll(unpinned)
                }
                if (restored == snapshotItems) snapshotItems else java.util.List.copyOf(restored)
            } else {
                snapshotItems
            }
        } else if (
            snapFg != null &&
            snapshotForegroundUserId >= 0 &&
            snapFg != ownPackageName &&
            snapFg !in homePackages &&
            fgChanged &&
            snapFg == mostRecentChronologicalPackage &&
            snapshotForegroundUserId == mostRecentChronologicalUserId
        ) {
            val snapUnpinnedIdx = snapshotItems.indexOfFirst {
                !it.isPinned && !it.isAppPair && it.packageName == snapFg && it.userId == snapshotForegroundUserId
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
            effectiveForegroundUserId = effectiveForegroundUserId,
            additionalVisibleForegroundApps = additionalVisibleForegroundApps,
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
        catalogSnapshot: CatalogSnapshot? = null,
        currentExternalForegroundUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        accentColorsByApp: Map<AppProfileKey, Int> = emptyMap(),
        runningApps: Set<AppProfileKey> = emptySet(),
        taskIdsByApp: Map<AppProfileKey, Int> = emptyMap(),
        unreadBadgesByApp: Map<AppProfileKey, Int> = emptyMap(),
        unreadBadgesByPackage: Map<String, Int> = emptyMap(),
        hasAuthoritativeAppBadges: Boolean = false,
        additionalVisibleForegroundApps: Set<AppProfileKey> = emptySet(),
    ): SwitcherItemModel? {
        val resolvedCatalog = catalogSnapshot ?: CatalogSnapshot(catalog)
        val eligible = ArrayList<SwitcherItemModel>(mruEntries.size)
        for (entry in mruEntries) {
            val key = entry.profileKey
            if (entry.packageName == ownPackageName ||
                key.toStorageKey() in blacklistedPackages ||
                entry.packageName in homePackages
            ) {
                continue
            }
            val appInfo = resolvedCatalog.find(key) ?: continue
            val accent = accentColorsByApp[key]
                ?: if (appInfo.userId == AppProfileKey.PERSONAL_USER_ID) accentColorsByPackage[appInfo.packageName] else null
            val running = key in runningApps ||
                (appInfo.userId == AppProfileKey.PERSONAL_USER_ID && appInfo.packageName in runningPackages)
            val taskId = taskIdsByApp[key]
                ?: if (appInfo.userId == AppProfileKey.PERSONAL_USER_ID) taskIdsByPackage[appInfo.packageName] else null
            val badgeCount = unreadBadgesByApp[key]?.coerceIn(0, 999)
                ?: if (!hasAuthoritativeAppBadges &&
                    unreadBadgesByApp.isEmpty() &&
                    appInfo.userId == AppProfileKey.PERSONAL_USER_ID
                ) {
                    (unreadBadgesByPackage[appInfo.packageName] ?: 0).coerceIn(0, 999)
                } else {
                    0
                }
            eligible += SwitcherItemModel(
                packageName = appInfo.packageName,
                activityName = entry.activityName ?: appInfo.activityName,
                label = appInfo.label,
                isPinned = false,
                accentColorArgb = accent,
                unreadBadgeCount = badgeCount,
                isRunningInMemory = running,
                taskId = taskId,
                userId = appInfo.userId,
                isWorkProfile = appInfo.isWorkProfile,
            )
        }
        if (eligible.isEmpty()) return null
        val fgPkg = currentExternalForegroundPackage?.trim()?.takeIf { it.isNotEmpty() }
        val fgKey = if (fgPkg != null && !fgPkg.contains('@') && currentExternalForegroundUserId >= 0) {
            AppProfileKey(fgPkg, currentExternalForegroundUserId)
        } else {
            null
        }
        if (fgKey != null &&
            fgKey.packageName != ownPackageName &&
            fgKey.packageName !in homePackages &&
            resolvedCatalog.find(fgKey) != null
        ) {
            val allVisible = LinkedHashSet<AppProfileKey>(1 + additionalVisibleForegroundApps.size).apply {
                add(fgKey)
                for (extra in additionalVisibleForegroundApps) {
                    if (extra.userId >= 0 &&
                        extra.packageName != ownPackageName &&
                        extra.packageName !in homePackages
                    ) {
                        add(extra)
                    }
                }
            }
            if (allVisible.size >= 2) {
                return eligible.firstOrNull { it.primaryProfileKey !in allVisible }
                    ?: eligible.firstOrNull { it.primaryProfileKey != fgKey }
            }
            return eligible.firstOrNull { it.primaryProfileKey != fgKey }
        }
        return eligible.first()
    }

    fun resolveLiveQuickSwitchTargetKey(
        mruEntries: List<MruEntry>,
        effectiveForegroundPackage: String?,
        blacklistedPackages: Set<String>,
        ownPackageName: String,
        homePackages: Set<String> = emptySet(),
        effectiveForegroundUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        additionalVisibleForegroundApps: Set<AppProfileKey> = emptySet(),
    ): AppProfileKey? {
        val eligible = ArrayList<AppProfileKey>(mruEntries.size)
        for (entry in mruEntries) {
            val key = entry.profileKey
            if (entry.packageName == ownPackageName ||
                key.toStorageKey() in blacklistedPackages ||
                entry.packageName in homePackages
            ) {
                continue
            }
            eligible += key
        }
        if (eligible.isEmpty()) return null
        val fgPkg = effectiveForegroundPackage?.trim()?.takeIf { it.isNotEmpty() }
        val fgKey = if (
            fgPkg != null &&
            !fgPkg.contains('@') &&
            fgPkg.none { it.isWhitespace() } &&
            effectiveForegroundUserId >= 0
        ) {
            AppProfileKey(fgPkg, effectiveForegroundUserId)
        } else {
            null
        }
        if (fgKey == null || fgKey.packageName == ownPackageName || fgKey.packageName in homePackages) {
            return eligible.first()
        }
        val allVisible = LinkedHashSet<AppProfileKey>(1 + additionalVisibleForegroundApps.size).apply {
            add(fgKey)
            for (extra in additionalVisibleForegroundApps) {
                if (extra.userId >= 0 &&
                    extra.packageName != ownPackageName &&
                    extra.packageName !in homePackages
                ) {
                    add(extra)
                }
            }
        }
        if (allVisible.size >= 2) {
            return eligible.firstOrNull { it !in allVisible }
                ?: eligible.firstOrNull { it != fgKey }
        }
        return eligible.firstOrNull { it != fgKey }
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
        data object UnknownExternalForeground : QueueItem
        data class CorrectProvisionalProfile(
            val packageName: String,
            val fromUserId: Int,
            val toUserId: Int,
            val chainId: Long,
            val capturedAtEpochMs: Long,
            val updateCurrentForeground: Boolean,
        ) : QueueItem
        data class ConfirmProvisionalProfile(
            val chainId: Long,
            val resolvedUserId: Int,
            val capturedAtEpochMs: Long,
        ) : QueueItem
        data class Barrier(val ack: CompletableDeferred<Unit>) : QueueItem
    }

    private data class ProvisionalChainBackup(
        val chainId: Long,
        val packageName: String,
        val provisionalUserId: Int,
        val provisionalActivityName: String?,
        val provisionalInsertedEpochMs: Long,
        val entriesBeforeChainByUserId: Map<Int, MruEntry>,
        val preHydrationEntriesBeforeChain: List<MruEntry>,
        val createdAtClockMs: Long,
    )

    private data class ResolvedChainOutcome(
        val packageName: String,
        val resolvedUserId: Int,
    )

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
    private var cachedAccentColorsByApp: Map<AppProfileKey, Int> = emptyMap()
    private var cachedUnreadBadgesByApp: Map<AppProfileKey, Int> = emptyMap()
    private var cachedRunningPackages: Set<String> = emptySet()
    private var cachedTaskIdsByPackage: Map<String, Int> = emptyMap()
    private var cachedRunningApps: Set<AppProfileKey> = emptySet()
    private var cachedTaskIdsByApp: Map<AppProfileKey, Int> = emptyMap()
    private var cachedVisibleSplitApps: Set<AppProfileKey> = emptySet()
    private var cachedPermissionState: UsageStatsPermissionState = UsageStatsPermissionState.UNAVAILABLE
    private var currentExternalForegroundPackage: String? = null
    private var currentExternalForegroundUserId: Int = AppProfileKey.PERSONAL_USER_ID
    private var pendingLastValidForegroundApp: AppProfileKey? = null
    private var pendingPreHydrationHomePackage: String? = null
    private var pendingPreHydrationHomeClearedToNull: Boolean = false
    private var pendingPreHydrationExternalUnknown: Boolean = false
    private var lastBootstrapMergedCount: Int = 0
    private var lastPersistenceError: String? = null
    private val pendingPreHydrationEntries = ArrayList<MruEntry>()
    private val provisionalBackupsByChainId = LinkedHashMap<Long, ProvisionalChainBackup>()
    private val recentlyResolvedChainUserIds = LinkedHashMap<Long, ResolvedChainOutcome>()

    private val eventChannel = Channel<QueueItem>(
        capacity = EVENT_CHANNEL_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val consumerJob: Job = engineScope.launch {
        for (item in eventChannel) {
            when (item) {
                is QueueItem.Event -> processWindowStateSignal(item.signal)
                is QueueItem.HomeForeground -> recordHomeForeground(item.homePackage)
                is QueueItem.UnknownExternalForeground -> recordUnknownExternalForeground()
                is QueueItem.CorrectProvisionalProfile -> correctProvisionalProfileAttribution(
                    packageName = item.packageName,
                    fromUserId = item.fromUserId,
                    toUserId = item.toUserId,
                    chainId = item.chainId,
                    capturedAtEpochMs = item.capturedAtEpochMs,
                    updateCurrentForeground = item.updateCurrentForeground,
                )
                is QueueItem.ConfirmProvisionalProfile -> confirmProvisionalProfileAttribution(
                    chainId = item.chainId,
                    resolvedUserId = item.resolvedUserId,
                    capturedAtEpochMs = item.capturedAtEpochMs,
                )
                is QueueItem.Barrier -> item.ack.complete(Unit)
            }
        }
    }

    fun nowEpochMs(): Long = clock.nowEpochMs()

    fun exclusionForPackage(packageName: String?): EdgeExclusionMode =
        exclusionForApp(packageName, AppProfileKey.PERSONAL_USER_ID)

    fun exclusionForApp(
        packageName: String?,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): EdgeExclusionMode {
        if (packageName.isNullOrBlank() || userId < 0) return EdgeExclusionMode.NONE
        val trimmed = packageName.trim()
        val key = if (userId == AppProfileKey.PERSONAL_USER_ID) trimmed else "$trimmed@$userId"
        return fastExclusionsMap[key] ?: EdgeExclusionMode.NONE
    }

    fun enqueueWindowStateChanged(
        eventType: Int,
        eventWindowId: Int,
        eventPackageName: String?,
        eventClassName: String? = null,
        observedWindows: List<com.switchr.app.trigger.ObservedWindow> = emptyList(),
        dynamicImePackages: Set<String> = emptySet(),
        eventUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        provisionalChainId: Long = 0L,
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
            eventUserId = eventUserId.coerceAtLeast(AppProfileKey.PERSONAL_USER_ID),
            provisionalChainId = provisionalChainId.coerceAtLeast(0L),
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
        eventUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        provisionalChainId: Long = 0L,
    ) {
        val signal = WindowStateEventSignal(
            eventType = eventType,
            eventWindowId = eventWindowId,
            eventPackageName = eventPackageName,
            eventClassName = eventClassName,
            observedWindows = observedWindows,
            dynamicImePackages = dynamicImePackages,
            capturedAtEpochMs = capturedAtEpochMs,
            eventUserId = eventUserId.coerceAtLeast(AppProfileKey.PERSONAL_USER_ID),
            provisionalChainId = provisionalChainId.coerceAtLeast(0L),
        )
        processWindowStateSignal(signal)
    }

    fun enqueueProfileAttributionCorrection(
        packageName: String,
        fromUserId: Int,
        toUserId: Int,
        chainId: Long = 0L,
        capturedAtEpochMs: Long = clock.nowEpochMs(),
        updateCurrentForeground: Boolean = true,
    ): Boolean = eventChannel.trySend(
        QueueItem.CorrectProvisionalProfile(
            packageName = packageName,
            fromUserId = fromUserId,
            toUserId = toUserId,
            chainId = chainId.coerceAtLeast(0L),
            capturedAtEpochMs = capturedAtEpochMs,
            updateCurrentForeground = updateCurrentForeground,
        ),
    ).isSuccess

    fun enqueueConfirmProvisionalProfile(
        chainId: Long,
        resolvedUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        capturedAtEpochMs: Long = clock.nowEpochMs(),
    ): Boolean {
        if (chainId <= 0L || resolvedUserId < 0) return false
        return eventChannel.trySend(
            QueueItem.ConfirmProvisionalProfile(
                chainId = chainId,
                resolvedUserId = resolvedUserId,
                capturedAtEpochMs = capturedAtEpochMs,
            ),
        ).isSuccess
    }

    suspend fun confirmProvisionalProfileAttribution(
        chainId: Long,
        resolvedUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        capturedAtEpochMs: Long = clock.nowEpochMs(),
    ) {
        if (chainId <= 0L || resolvedUserId < 0) return
        mutex.withLock {
            val pendingBackup = provisionalBackupsByChainId[chainId]
            if (pendingBackup != null && resolvedUserId != pendingBackup.provisionalUserId) {
                applyProfileCorrectionLocked(
                    pkg = pendingBackup.packageName,
                    fromUserId = pendingBackup.provisionalUserId,
                    toUserId = resolvedUserId,
                    matchingBackup = pendingBackup,
                    chainId = chainId,
                    capturedAtEpochMs = capturedAtEpochMs,
                    updateCurrentForeground = true,
                )
                return@withLock
            }
            val confirmedEntry = pendingBackup?.let {
                MruEntry(
                    packageName = it.packageName,
                    activityName = it.provisionalActivityName,
                    lastActiveEpochMs = it.provisionalInsertedEpochMs,
                    userId = resolvedUserId,
                )
            }
            val pkgForCommit = pendingBackup?.packageName.orEmpty()
            if (!isHydrated) {
                commitChainResolutionLocked(
                    chainId = chainId,
                    packageName = pkgForCommit,
                    resolvedUserId = resolvedUserId,
                    siblingBaseUpdateEntry = confirmedEntry,
                )
                return@withLock
            }
            var entriesChanged = false
            var confirmedEntryToPropagate: MruEntry? = null
            var candidateState = committedState
            if (confirmedEntry != null &&
                confirmedEntry.packageName !in cachedImePackages &&
                confirmedEntry.packageName !in cachedHomePackages &&
                (!cachedCatalog.isAuthoritative || cachedCatalog.find(confirmedEntry.profileKey) != null)
            ) {
                confirmedEntryToPropagate = confirmedEntry
                val existing = committedState.mruEntries.firstOrNull {
                    it.profileKey == confirmedEntry.profileKey
                }
                if (existing == null || existing.lastActiveEpochMs < confirmedEntry.lastActiveEpochMs) {
                    val working = ArrayList<MruEntry>(committedState.mruEntries.size + 1)
                    for (entry in committedState.mruEntries) {
                        if (entry.profileKey != confirmedEntry.profileKey) {
                            working += entry
                        }
                    }
                    val insertIdx = working.indexOfFirst {
                        it.lastActiveEpochMs < confirmedEntry.lastActiveEpochMs
                    }.let { if (it < 0) working.size else it }
                    working.add(insertIdx, confirmedEntry)
                    val truncated = if (working.size > MAX_MRU_HISTORY_SIZE) {
                        java.util.List.copyOf(working.subList(0, MAX_MRU_HISTORY_SIZE))
                    } else {
                        java.util.List.copyOf(working)
                    }
                    if (truncated != committedState.mruEntries) {
                        candidateState = committedState.copy(mruEntries = truncated)
                        entriesChanged = true
                    }
                }
            }
            if (entriesChanged || mruDirty || isPersistenceDegraded) {
                try {
                    if (isPersistenceDegraded) {
                        persistence.writeState(candidateState)
                    } else {
                        persistence.writeMruEntries(candidateState.mruEntries)
                    }
                    committedState = candidateState
                    mruDirty = false
                    isPersistenceDegraded = false
                    lastPersistenceError = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onErrorLogger(
                        "Failed to persist MRU after confirming provisional chain $chainId",
                        e,
                    )
                    lastPersistenceError = e.message ?: e.javaClass.simpleName
                    committedState = candidateState
                    mruDirty = true
                    isPersistenceDegraded = true
                }
            }
            commitChainResolutionLocked(
                chainId = chainId,
                packageName = pkgForCommit,
                resolvedUserId = resolvedUserId,
                siblingBaseUpdateEntry = confirmedEntryToPropagate,
            )
            if (entriesChanged) {
                publishSnapshotLocked()
            }
        }
    }

    suspend fun correctProvisionalProfileAttribution(
        packageName: String,
        fromUserId: Int,
        toUserId: Int,
        chainId: Long = 0L,
        capturedAtEpochMs: Long = clock.nowEpochMs(),
        updateCurrentForeground: Boolean = true,
    ) {
        if (fromUserId < 0 || toUserId < 0 || fromUserId == toUserId) return
        val pkg = packageName.trim()
        if (pkg.isEmpty() ||
            pkg.contains('@') ||
            pkg.any { it.isWhitespace() } ||
            pkg == ownPackageName ||
            pkg == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE
        ) {
            return
        }
        mutex.withLock {
            val matchingBackup = if (chainId > 0L) {
                provisionalBackupsByChainId[chainId]?.takeIf { it.packageName == pkg }
            } else {
                null
            }
            applyProfileCorrectionLocked(
                pkg = pkg,
                fromUserId = fromUserId,
                toUserId = toUserId,
                matchingBackup = matchingBackup,
                chainId = chainId,
                capturedAtEpochMs = capturedAtEpochMs,
                updateCurrentForeground = updateCurrentForeground,
            )
        }
    }

    private suspend fun applyProfileCorrectionLocked(
        pkg: String,
        fromUserId: Int,
        toUserId: Int,
        matchingBackup: ProvisionalChainBackup?,
        chainId: Long,
        capturedAtEpochMs: Long,
        updateCurrentForeground: Boolean,
    ) {
        val fromKey = AppProfileKey(pkg, fromUserId)
        val toKey = AppProfileKey(pkg, toUserId)
        if (cachedImePackages.isEmpty()) {
            cachedImePackages = safeQueryImePackages()
        }
        if (cachedHomePackages.isEmpty()) {
            refreshHomePackagesLocked()
        }
        val safeTs = capturedAtEpochMs.coerceAtLeast(0L)

        if (!isHydrated) {
            if (cachedCatalog.isAuthoritative && cachedCatalog.find(toKey) == null) {
                return
            }
            if (pkg in cachedImePackages || pkg in cachedHomePackages) {
                return
            }
            val preToEntry = MruEntry(
                packageName = pkg,
                activityName = cachedCatalog.find(toKey)?.activityName,
                lastActiveEpochMs = safeTs,
                userId = toUserId,
            )
            pendingPreHydrationEntries.removeAll { it.profileKey == fromKey || it.profileKey == toKey }
            if (matchingBackup != null) {
                for (restored in matchingBackup.preHydrationEntriesBeforeChain) {
                    if (restored.profileKey == fromKey) {
                        pendingPreHydrationEntries += restored
                    }
                }
            }
            pendingPreHydrationEntries += preToEntry
            if (pendingPreHydrationEntries.size > MAX_PENDING_PRE_HYDRATION) {
                val excess = pendingPreHydrationEntries.size - MAX_PENDING_PRE_HYDRATION
                repeat(excess) { pendingPreHydrationEntries.removeAt(0) }
            }
            commitChainResolutionLocked(
                chainId = chainId,
                packageName = pkg,
                resolvedUserId = toUserId,
                siblingBaseUpdateEntry = preToEntry,
            )
            if (updateCurrentForeground && pendingLastValidForegroundApp == fromKey) {
                pendingLastValidForegroundApp = toKey
            }
            return
        }

        if (pkg in cachedImePackages || pkg in cachedHomePackages) {
            return
        }
        val toCatalogApp = cachedCatalog.find(toKey)
        val existingToEntry = committedState.mruEntries.firstOrNull { it.profileKey == toKey }
        val isToLaunchable = if (cachedCatalog.isAuthoritative) {
            toCatalogApp != null
        } else {
            toCatalogApp != null || existingToEntry != null
        }
        if (!isToLaunchable) {
            return
        }

        val existingFromEntry = committedState.mruEntries.firstOrNull { it.profileKey == fromKey }
        val working = ArrayList<MruEntry>(committedState.mruEntries.size + 1)
        for (entry in committedState.mruEntries) {
            if (entry.profileKey != fromKey && entry.profileKey != toKey) {
                working += entry
            }
        }

        if (matchingBackup != null) {
            val priorFromEntry = matchingBackup.entriesBeforeChainByUserId[fromUserId]
            if (priorFromEntry != null) {
                val priorIdx = working.indexOfFirst { it.lastActiveEpochMs < priorFromEntry.lastActiveEpochMs }
                    .let { if (it < 0) working.size else it }
                working.add(priorIdx, priorFromEntry)
            }
        } else if (existingFromEntry != null) {
            val isCurrentProvisionalTop =
                existingFromEntry == committedState.mruEntries.firstOrNull() &&
                    currentExternalForegroundPackage == pkg &&
                    currentExternalForegroundUserId == fromUserId
            if (!isCurrentProvisionalTop) {
                val priorIdx = working.indexOfFirst { it.lastActiveEpochMs < existingFromEntry.lastActiveEpochMs }
                    .let { if (it < 0) working.size else it }
                working.add(priorIdx, existingFromEntry)
            }
        }

        val shouldPromoteForeground =
            updateCurrentForeground &&
                currentExternalForegroundPackage == pkg &&
                currentExternalForegroundUserId == fromUserId
        val baseTargetTs = if (shouldPromoteForeground) {
            maxOf(safeTs, working.maxOfOrNull { it.lastActiveEpochMs } ?: 0L)
        } else {
            matchingBackup?.provisionalInsertedEpochMs
                ?: existingFromEntry?.lastActiveEpochMs
                ?: safeTs
        }
        val targetTs = maxOf(baseTargetTs, existingToEntry?.lastActiveEpochMs ?: 0L)
        val resolvedAct = toCatalogApp?.activityName
            ?: existingToEntry?.activityName
            ?: matchingBackup?.entriesBeforeChainByUserId?.get(toUserId)?.activityName
        val toEntry = MruEntry(
            packageName = pkg,
            activityName = resolvedAct,
            lastActiveEpochMs = targetTs,
            userId = toUserId,
        )
        val toIdx = working.indexOfFirst {
            if (shouldPromoteForeground) {
                it.lastActiveEpochMs <= targetTs
            } else {
                it.lastActiveEpochMs < targetTs
            }
        }.let { if (it < 0) working.size else it }
        working.add(toIdx, toEntry)

        val truncated = if (working.size > MAX_MRU_HISTORY_SIZE) {
            java.util.List.copyOf(working.subList(0, MAX_MRU_HISTORY_SIZE))
        } else {
            java.util.List.copyOf(working)
        }

        val entriesChanged = truncated != committedState.mruEntries
        if (entriesChanged || mruDirty || isPersistenceDegraded) {
            val candidateState = committedState.copy(mruEntries = truncated)
            try {
                if (isPersistenceDegraded) {
                    persistence.writeState(candidateState)
                } else {
                    persistence.writeMruEntries(truncated)
                }
                committedState = candidateState
                mruDirty = false
                isPersistenceDegraded = false
                lastPersistenceError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onErrorLogger(
                    "Failed to persist MRU after provisional profile correction for ${toKey.toDiagnosticToken()}",
                    e,
                )
                lastPersistenceError = e.message ?: e.javaClass.simpleName
                committedState = candidateState
                mruDirty = true
                isPersistenceDegraded = true
            }
        }

        val foregroundChanged = shouldPromoteForeground
        if (shouldPromoteForeground) {
            currentExternalForegroundPackage = pkg
            currentExternalForegroundUserId = toUserId
        }
        commitChainResolutionLocked(
            chainId = chainId,
            packageName = pkg,
            resolvedUserId = toUserId,
            siblingBaseUpdateEntry = toEntry,
        )

        if (entriesChanged || foregroundChanged) {
            publishSnapshotLocked()
        }
    }

    private fun commitChainResolutionLocked(
        chainId: Long,
        packageName: String,
        resolvedUserId: Int,
        siblingBaseUpdateEntry: MruEntry?,
    ) {
        if (chainId > 0L) {
            provisionalBackupsByChainId.remove(chainId)
            recordRecentlyResolvedChainLocked(chainId, packageName, resolvedUserId)
        }
        if (siblingBaseUpdateEntry != null) {
            if (isHydrated) {
                updateSiblingBackupsEntryLocked(
                    siblingBaseUpdateEntry.packageName,
                    siblingBaseUpdateEntry,
                )
            } else {
                updateSiblingBackupsPreHydrationLocked(
                    siblingBaseUpdateEntry.packageName,
                    siblingBaseUpdateEntry,
                )
            }
        }
    }

    private fun recordRecentlyResolvedChainLocked(
        chainId: Long,
        packageName: String,
        resolvedUserId: Int,
    ) {
        if (chainId <= 0L || packageName.isBlank() || resolvedUserId < 0) return
        recentlyResolvedChainUserIds.remove(chainId)
        while (recentlyResolvedChainUserIds.size >= MAX_RECENTLY_RESOLVED_CHAINS) {
            val oldestKey = recentlyResolvedChainUserIds.keys.firstOrNull() ?: break
            recentlyResolvedChainUserIds.remove(oldestKey)
        }
        recentlyResolvedChainUserIds[chainId] = ResolvedChainOutcome(
            packageName = packageName,
            resolvedUserId = resolvedUserId,
        )
    }

    private fun updateSiblingBackupsEntryLocked(
        packageName: String,
        entry: MruEntry,
    ) {
        if (provisionalBackupsByChainId.isEmpty()) return
        val keys = provisionalBackupsByChainId.keys.toList()
        for (id in keys) {
            val backup = provisionalBackupsByChainId[id] ?: continue
            if (backup.packageName != packageName) continue
            val existing = backup.entriesBeforeChainByUserId[entry.userId]
            if (existing == null || entry.lastActiveEpochMs >= existing.lastActiveEpochMs) {
                val updatedMap = LinkedHashMap(backup.entriesBeforeChainByUserId)
                updatedMap[entry.userId] = entry
                provisionalBackupsByChainId[id] = backup.copy(
                    entriesBeforeChainByUserId = java.util.Map.copyOf(updatedMap),
                )
            }
        }
    }

    private fun updateSiblingBackupsPreHydrationLocked(
        packageName: String,
        entry: MruEntry,
    ) {
        if (provisionalBackupsByChainId.isEmpty()) return
        val keys = provisionalBackupsByChainId.keys.toList()
        for (id in keys) {
            val backup = provisionalBackupsByChainId[id] ?: continue
            if (backup.packageName != packageName) continue
            val existingList = backup.preHydrationEntriesBeforeChain
            val nextList = ArrayList<MruEntry>(existingList.size + 1)
            var replaced = false
            for (existing in existingList) {
                if (existing.profileKey == entry.profileKey) {
                    nextList += if (entry.lastActiveEpochMs >= existing.lastActiveEpochMs) entry else existing
                    replaced = true
                } else {
                    nextList += existing
                }
            }
            if (!replaced) {
                nextList += entry
            }
            provisionalBackupsByChainId[id] = backup.copy(
                preHydrationEntriesBeforeChain = java.util.List.copyOf(nextList),
            )
        }
    }

    private fun recordProvisionalBackupLocked(
        chainId: Long,
        packageName: String,
        provisionalUserId: Int,
        provisionalActivityName: String?,
        provisionalInsertedEpochMs: Long,
    ) {
        if (chainId <= 0L || chainId in provisionalBackupsByChainId) return
        val nowTs = clock.nowEpochMs()
        if (provisionalBackupsByChainId.isNotEmpty()) {
            val iterator = provisionalBackupsByChainId.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val backup = entry.value
                if (nowTs < backup.createdAtClockMs) {
                    entry.setValue(backup.copy(createdAtClockMs = nowTs))
                } else if (nowTs - backup.createdAtClockMs > MAX_SETTLE_WALL_CLOCK_JUMP_MS) {
                    iterator.remove()
                }
            }
        }
        val sibling = provisionalBackupsByChainId.values.firstOrNull { it.packageName == packageName }
        val baseEntriesByUid = sibling?.entriesBeforeChainByUserId ?: run {
            val filtered = committedState.mruEntries.filter { it.packageName == packageName }
            if (filtered.isEmpty()) {
                emptyMap()
            } else {
                java.util.Map.copyOf(filtered.associateBy { it.userId })
            }
        }
        val basePreHydration = sibling?.preHydrationEntriesBeforeChain ?: run {
            val filtered = pendingPreHydrationEntries.filter { it.packageName == packageName }
            if (filtered.isEmpty()) emptyList() else java.util.List.copyOf(filtered)
        }
        while (provisionalBackupsByChainId.size >= MAX_ACTIVE_PROVISIONAL_CHAINS) {
            val oldestKey = provisionalBackupsByChainId.keys.firstOrNull() ?: break
            provisionalBackupsByChainId.remove(oldestKey)
        }
        provisionalBackupsByChainId[chainId] = ProvisionalChainBackup(
            chainId = chainId,
            packageName = packageName,
            provisionalUserId = provisionalUserId,
            provisionalActivityName = provisionalActivityName,
            provisionalInsertedEpochMs = provisionalInsertedEpochMs,
            entriesBeforeChainByUserId = baseEntriesByUid,
            preHydrationEntriesBeforeChain = basePreHydration,
            createdAtClockMs = nowTs,
        )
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
            val prevVisibleSplit = cachedVisibleSplitApps
            cachedVisibleSplitApps = emptySet()
            if (!isHydrated) {
                pendingLastValidForegroundApp = null
                pendingPreHydrationExternalUnknown = false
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
            val prevUserId = currentExternalForegroundUserId
            currentExternalForegroundPackage = normHome
            currentExternalForegroundUserId = AppProfileKey.PERSONAL_USER_ID
            if (prevForeground != normHome ||
                prevUserId != AppProfileKey.PERSONAL_USER_ID ||
                prevVisibleSplit.isNotEmpty()
            ) {
                publishSnapshotLocked()
            }
        }
    }

    fun enqueueUnknownExternalForeground(): Boolean =
        eventChannel.trySend(QueueItem.UnknownExternalForeground).isSuccess

    suspend fun recordUnknownExternalForeground() {
        mutex.withLock {
            if (!isHydrated) {
                if (pendingPreHydrationHomePackage == null &&
                    !pendingPreHydrationHomeClearedToNull &&
                    WebApkIdentityResolver.isWebApkPackage(pendingLastValidForegroundApp?.packageName)
                ) {
                    return@withLock
                }
                pendingLastValidForegroundApp = null
                pendingPreHydrationHomePackage = null
                pendingPreHydrationHomeClearedToNull = false
                pendingPreHydrationExternalUnknown = true
                return@withLock
            }
            if (WebApkIdentityResolver.isWebApkPackage(currentExternalForegroundPackage)) {
                return@withLock
            }
            if (currentExternalForegroundPackage == null &&
                currentExternalForegroundUserId == AppProfileKey.PERSONAL_USER_ID
            ) {
                return@withLock
            }
            currentExternalForegroundPackage = null
            currentExternalForegroundUserId = AppProfileKey.PERSONAL_USER_ID
            publishSnapshotLocked()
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
            if (existing.any {
                    it.primaryProfileKey == item.primaryProfileKey &&
                        it.secondaryProfileKey == item.secondaryProfileKey
                }
            ) {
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
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
        secondaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): MruMutationResult {
        if (userId < 0 || secondaryUserId < 0) {
            return MruMutationResult.ValidationRejected("invalid_user_id")
        }
        val trimmedPkg = packageName.trim()
        if (trimmedPkg.isEmpty() || trimmedPkg.contains('@')) {
            return MruMutationResult.ValidationRejected("blank_package_name")
        }
        val trimmedSecondary = if (secondaryPackageName != null) {
            val t = secondaryPackageName.trim()
            if (t.isEmpty() || t.contains('@')) {
                return MruMutationResult.ValidationRejected("blank_secondary_package_name")
            }
            if (t == trimmedPkg && secondaryUserId == userId) {
                return MruMutationResult.ValidationRejected("degenerate_app_pair")
            }
            t
        } else {
            if (secondaryUserId != AppProfileKey.PERSONAL_USER_ID) {
                return MruMutationResult.ValidationRejected("secondary_user_without_package")
            }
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
                userId = userId,
                secondaryUserId = secondaryUserId,
            ),
        )
    }

    suspend fun unpinApp(
        slot: PinnedSetSlot,
        packageName: String,
        secondaryPackageName: String? = null,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
        secondaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): MruMutationResult {
        if (userId < 0 || secondaryUserId < 0) {
            return MruMutationResult.ValidationRejected("invalid_user_id")
        }
        val trimmedPkg = packageName.trim()
        if (trimmedPkg.isEmpty() || trimmedPkg.contains('@')) {
            return MruMutationResult.ValidationRejected("blank_package_name")
        }
        val trimmedSecondary = if (secondaryPackageName != null) {
            val t = secondaryPackageName.trim()
            if (t.isEmpty() || t.contains('@')) {
                return MruMutationResult.ValidationRejected("blank_secondary_package_name")
            }
            t
        } else {
            null
        }
        val effectiveSecondaryUid = if (trimmedSecondary == null) {
            AppProfileKey.PERSONAL_USER_ID
        } else {
            secondaryUserId
        }
        return commitConfigMutationLocked { current ->
            val filtered = current.pinnedApps.itemsForSlot(slot).filterNot {
                it.packageName == trimmedPkg &&
                    it.userId == userId &&
                    it.secondaryPackageName == trimmedSecondary &&
                    it.secondaryUserId == effectiveSecondaryUid
            }
            current.copy(pinnedApps = current.pinnedApps.withSlot(slot, filtered))
        }
    }

    suspend fun pinAppPair(
        slot: PinnedSetSlot,
        primary: AppProfileKey,
        secondary: AppProfileKey,
        activityName: String? = null,
    ): MruMutationResult = pinApp(
        slot = slot,
        packageName = primary.packageName,
        secondaryPackageName = secondary.packageName,
        activityName = activityName,
        userId = primary.userId,
        secondaryUserId = secondary.userId,
    )

    suspend fun unpinItem(
        slot: PinnedSetSlot,
        primaryProfileKey: AppProfileKey,
        secondaryProfileKey: AppProfileKey? = null,
    ): MruMutationResult = unpinApp(
        slot = slot,
        packageName = primaryProfileKey.packageName,
        secondaryPackageName = secondaryProfileKey?.packageName,
        userId = primaryProfileKey.userId,
        secondaryUserId = secondaryProfileKey?.userId ?: AppProfileKey.PERSONAL_USER_ID,
    )

    suspend fun togglePinFromEdge(
        edge: EdgeSide,
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
        activityName: String? = null,
        secondaryPackageName: String? = null,
        secondaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): MruMutationResult {
        if (userId < 0 || secondaryUserId < 0) {
            return MruMutationResult.ValidationRejected("invalid_user_id")
        }
        val trimmedPkg = packageName.trim()
        if (trimmedPkg.isEmpty() || trimmedPkg.contains('@')) {
            return MruMutationResult.ValidationRejected("blank_package_name")
        }
        val trimmedSecondary = if (secondaryPackageName != null) {
            val t = secondaryPackageName.trim()
            if (t.isEmpty() || t.contains('@')) {
                return MruMutationResult.ValidationRejected("blank_secondary_package_name")
            }
            if (t == trimmedPkg && secondaryUserId == userId) {
                return MruMutationResult.ValidationRejected("degenerate_app_pair")
            }
            t
        } else {
            if (secondaryUserId != AppProfileKey.PERSONAL_USER_ID) {
                return MruMutationResult.ValidationRejected("secondary_user_without_package")
            }
            null
        }
        val trimmedActivity = activityName?.trim()?.takeIf { it.isNotEmpty() }
        val spec = PinnedItemSpec(
            packageName = trimmedPkg,
            secondaryPackageName = trimmedSecondary,
            activityName = trimmedActivity,
            userId = userId,
            secondaryUserId = secondaryUserId,
        )
        return commitConfigMutationLocked(
            validateCandidate = {
                val activeSlot = activePinnedSlotFor(committedState.pinnedSetBinding, edge)
                val currentlyPinned = committedState.pinnedApps.itemsForSlot(activeSlot).any {
                    it.primaryProfileKey == spec.primaryProfileKey &&
                        it.secondaryProfileKey == spec.secondaryProfileKey
                }
                if (!currentlyPinned && isExcludedFromPinning(spec)) {
                    "home_or_own_package_not_pinnable"
                } else {
                    null
                }
            },
            transform = { current ->
                val activeSlot = activePinnedSlotFor(current.pinnedSetBinding, edge)
                val existing = current.pinnedApps.itemsForSlot(activeSlot)
                val alreadyPinned = existing.any {
                    it.primaryProfileKey == spec.primaryProfileKey &&
                        it.secondaryProfileKey == spec.secondaryProfileKey
                }
                val updated = if (alreadyPinned) {
                    existing.filterNot {
                        it.primaryProfileKey == spec.primaryProfileKey &&
                            it.secondaryProfileKey == spec.secondaryProfileKey
                    }
                } else {
                    existing + spec
                }
                current.copy(pinnedApps = current.pinnedApps.withSlot(activeSlot, updated))
            },
        )
    }

    private fun activePinnedSlotFor(
        binding: PinnedSetBinding,
        edge: EdgeSide,
    ): PinnedSetSlot = when (binding) {
        PinnedSetBinding.SHARED -> PinnedSetSlot.SHARED
        PinnedSetBinding.PER_EDGE -> when (edge) {
            EdgeSide.LEFT -> PinnedSetSlot.LEFT
            EdgeSide.RIGHT -> PinnedSetSlot.RIGHT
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
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): MruMutationResult {
        if (userId < 0) {
            return MruMutationResult.ValidationRejected("invalid_user_id")
        }
        val trimmedPkg = packageName.trim()
        if (trimmedPkg.isEmpty()) {
            return MruMutationResult.ValidationRejected("blank_package_name")
        }
        val key = if (trimmedPkg.contains('@')) {
            if (userId != AppProfileKey.PERSONAL_USER_ID) {
                return MruMutationResult.ValidationRejected("invalid_package_name")
            }
            AppProfileKey.fromStorageKeyOrNull(trimmedPkg)
                ?: return MruMutationResult.ValidationRejected("invalid_package_name")
        } else {
            AppProfileKey(trimmedPkg, userId)
        }
        val storageKey = key.toStorageKey()
        return commitConfigMutationLocked { current ->
            val next = if (blacklisted) {
                current.blacklistedPackages + storageKey
            } else {
                current.blacklistedPackages - storageKey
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
            val parsed = AppProfileKey.fromStorageKeyOrNull(trimmed)
                ?: return MruMutationResult.ValidationRejected("invalid_package_name")
            normalized.add(parsed.toStorageKey())
        }
        return commitConfigMutationLocked { current ->
            current.copy(blacklistedPackages = normalized)
        }
    }

    suspend fun setEdgeExclusion(
        packageName: String,
        mode: EdgeExclusionMode,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): MruMutationResult {
        if (userId < 0) {
            return MruMutationResult.ValidationRejected("invalid_user_id")
        }
        val trimmedPkg = packageName.trim()
        if (trimmedPkg.isEmpty()) {
            return MruMutationResult.ValidationRejected("blank_package_name")
        }
        val key = if (trimmedPkg.contains('@')) {
            if (userId != AppProfileKey.PERSONAL_USER_ID) {
                return MruMutationResult.ValidationRejected("invalid_package_name")
            }
            AppProfileKey.fromStorageKeyOrNull(trimmedPkg)
                ?: return MruMutationResult.ValidationRejected("invalid_package_name")
        } else {
            AppProfileKey(trimmedPkg, userId)
        }
        val storageKey = key.toStorageKey()
        return commitConfigMutationLocked { current ->
            val next = LinkedHashMap(current.edgeExclusions)
            if (mode == EdgeExclusionMode.NONE) {
                next.remove(storageKey)
            } else {
                next[storageKey] = mode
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
            val parsed = AppProfileKey.fromStorageKeyOrNull(trimmed)
                ?: return MruMutationResult.ValidationRejected("invalid_package_name")
            if (mode != EdgeExclusionMode.NONE) {
                normalized[parsed.toStorageKey()] = mode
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

    suspend fun updateAccentColorsByApp(accentsByApp: Map<AppProfileKey, Int>) {
        mutex.withLock {
            val filtered = buildMap<AppProfileKey, Int>(accentsByApp.size) {
                for ((key, argb) in accentsByApp) {
                    if (key.packageName != ownPackageName &&
                        key.packageName !in cachedHomePackages
                    ) {
                        put(key, argb)
                    }
                }
            }
            val nextMap = java.util.Map.copyOf(filtered)
            if (nextMap != cachedAccentColorsByApp) {
                cachedAccentColorsByApp = nextMap
                publishSnapshotLocked()
            }
        }
    }

    suspend fun updateUnreadBadges(badgesByApp: Map<AppProfileKey, Int>) {
        mutex.withLock {
            val filtered = buildMap<AppProfileKey, Int>(badgesByApp.size) {
                for ((key, rawCount) in badgesByApp) {
                    val count = rawCount.coerceIn(0, 999)
                    if (count > 0 &&
                        key.packageName != ownPackageName &&
                        key.packageName !in cachedHomePackages
                    ) {
                        put(key, count)
                    }
                }
            }
            val nextMap = java.util.Map.copyOf(filtered)
            if (nextMap != cachedUnreadBadgesByApp) {
                cachedUnreadBadgesByApp = nextMap
                publishSnapshotLocked()
            }
        }
    }

    suspend fun updateRunningTasksSnapshot(
        runningPackages: Set<String>,
        taskIdsByPackage: Map<String, Int>,
    ) {
        val apps = LinkedHashSet<AppProfileKey>(runningPackages.size)
        for (raw in runningPackages) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty() && !trimmed.contains('@') && trimmed.none { it.isWhitespace() }) {
                apps.add(AppProfileKey(trimmed, AppProfileKey.PERSONAL_USER_ID))
            }
        }
        val tasks = LinkedHashMap<AppProfileKey, Int>(taskIdsByPackage.size)
        for ((rawPkg, tid) in taskIdsByPackage) {
            val trimmed = rawPkg.trim()
            if (trimmed.isNotEmpty() && !trimmed.contains('@') && trimmed.none { it.isWhitespace() } && tid >= 0) {
                tasks[AppProfileKey(trimmed, AppProfileKey.PERSONAL_USER_ID)] = tid
            }
        }
        updateRunningTasksSnapshotByApp(apps, tasks)
    }

    suspend fun updateRunningTasksSnapshotByApp(
        runningApps: Set<AppProfileKey>,
        taskIdsByApp: Map<AppProfileKey, Int>,
    ) {
        mutex.withLock {
            val filteredApps = LinkedHashSet<AppProfileKey>(runningApps.size)
            val filteredPkgs = LinkedHashSet<String>(runningApps.size)
            for (app in runningApps) {
                if (app.packageName != ownPackageName && app.packageName !in cachedHomePackages) {
                    filteredApps.add(app)
                    if (app.userId == AppProfileKey.PERSONAL_USER_ID) {
                        filteredPkgs.add(app.packageName)
                    }
                }
            }
            val filteredAppTasks = LinkedHashMap<AppProfileKey, Int>(taskIdsByApp.size)
            val filteredPkgTasks = LinkedHashMap<String, Int>(taskIdsByApp.size)
            for ((app, tid) in taskIdsByApp) {
                if (tid >= 0 &&
                    app.packageName != ownPackageName &&
                    app.packageName !in cachedHomePackages
                ) {
                    filteredAppTasks[app] = tid
                    if (app.userId == AppProfileKey.PERSONAL_USER_ID) {
                        filteredPkgTasks[app.packageName] = tid
                    }
                }
            }
            val nextApps = java.util.Set.copyOf(filteredApps)
            val nextAppTasks = java.util.Map.copyOf(filteredAppTasks)
            val nextPkgs = java.util.Set.copyOf(filteredPkgs)
            val nextPkgTasks = java.util.Map.copyOf(filteredPkgTasks)
            if (nextApps != cachedRunningApps ||
                nextAppTasks != cachedTaskIdsByApp ||
                nextPkgs != cachedRunningPackages ||
                nextPkgTasks != cachedTaskIdsByPackage
            ) {
                cachedRunningApps = nextApps
                cachedTaskIdsByApp = nextAppTasks
                cachedRunningPackages = nextPkgs
                cachedTaskIdsByPackage = nextPkgTasks
                publishSnapshotLocked()
            }
        }
    }

    suspend fun updateVisibleSplitApps(visibleApps: Set<AppProfileKey>) {
        mutex.withLock {
            if (cachedHomePackages.isEmpty()) {
                refreshHomePackagesLocked()
            }
            val nextSplitApps = normalizeVisibleSplitAppsLocked(visibleApps)
            if (nextSplitApps != cachedVisibleSplitApps) {
                cachedVisibleSplitApps = nextSplitApps
                publishSnapshotLocked()
            }
        }
    }

    private fun normalizeVisibleSplitAppsLocked(visibleApps: Set<AppProfileKey>): Set<AppProfileKey> {
        if (visibleApps.size < 2) return emptySet()
        val filtered = LinkedHashSet<AppProfileKey>(visibleApps.size)
        for (app in visibleApps) {
            if (app.userId < 0) continue
            val pkg = app.packageName
            if (pkg == ownPackageName ||
                pkg == "android" ||
                pkg == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE ||
                pkg in cachedHomePackages
            ) {
                continue
            }
            filtered.add(app)
        }
        return if (filtered.size >= 2) {
            java.util.Collections.unmodifiableSet(filtered)
        } else {
            emptySet()
        }
    }

    suspend fun onAppForceClosed(
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) {
        if (userId < 0) return
        val trimmed = packageName.trim()
        if (trimmed.isEmpty() || trimmed.contains('@') || trimmed.any { it.isWhitespace() }) return
        val closedKey = AppProfileKey(trimmed, userId)

        mutex.withLock {
            val hydrated = ensureHydratedLocked()
            provisionalBackupsByChainId.entries.removeAll { it.value.packageName == trimmed }
            pendingPreHydrationEntries.removeAll { it.profileKey == closedKey }
            if (currentExternalForegroundPackage == trimmed && currentExternalForegroundUserId == userId) {
                currentExternalForegroundPackage = null
                currentExternalForegroundUserId = AppProfileKey.PERSONAL_USER_ID
            }
            if (pendingLastValidForegroundApp == closedKey) {
                pendingLastValidForegroundApp = null
            }
            if (closedKey in cachedRunningApps) {
                val nextApps = LinkedHashSet(cachedRunningApps)
                nextApps.remove(closedKey)
                cachedRunningApps = java.util.Set.copyOf(nextApps)
            }
            if (userId == AppProfileKey.PERSONAL_USER_ID && cachedRunningPackages.contains(trimmed)) {
                val nextPkgs = LinkedHashSet(cachedRunningPackages)
                nextPkgs.remove(trimmed)
                cachedRunningPackages = java.util.Set.copyOf(nextPkgs)
            }
            if (closedKey in cachedTaskIdsByApp) {
                val nextAppTasks = LinkedHashMap(cachedTaskIdsByApp)
                nextAppTasks.remove(closedKey)
                cachedTaskIdsByApp = java.util.Map.copyOf(nextAppTasks)
            }
            if (userId == AppProfileKey.PERSONAL_USER_ID && cachedTaskIdsByPackage.containsKey(trimmed)) {
                val nextTasks = LinkedHashMap(cachedTaskIdsByPackage)
                nextTasks.remove(trimmed)
                cachedTaskIdsByPackage = java.util.Map.copyOf(nextTasks)
            }
            if (closedKey in cachedVisibleSplitApps) {
                val nextSplit = LinkedHashSet(cachedVisibleSplitApps).apply { remove(closedKey) }
                cachedVisibleSplitApps = normalizeVisibleSplitAppsLocked(nextSplit)
            }

            val filteredEntries = committedState.mruEntries.filterNot { it.profileKey == closedKey }
            val candidateState = committedState.copy(mruEntries = filteredEntries)

            if (!hydrated) {
                committedState = candidateState
                mruDirty = true
                isPersistenceDegraded = true
                publishSnapshotLocked()
                return@withLock
            }

            if (filteredEntries != committedState.mruEntries || isPersistenceDegraded || mruDirty) {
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
                    onErrorLogger("Failed to persist MRU after force-close of ${closedKey.toDiagnosticToken()}", e)
                    lastPersistenceError = e.message ?: e.javaClass.simpleName
                    committedState = candidateState
                    mruDirty = true
                    isPersistenceDegraded = true
                }
            }

            publishSnapshotLocked()
        }
    }

    suspend fun onPackageRemoved(
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) {
        onPackagesUnavailable(listOf(packageName), replacing = false, userId = userId)
    }

    suspend fun onPackagesUnavailable(
        packageNames: List<String>,
        replacing: Boolean,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) {
        if (replacing || userId < 0) return
        val removed = LinkedHashSet<String>(packageNames.size)
        val removedKeys = LinkedHashSet<AppProfileKey>(packageNames.size)
        for (raw in packageNames) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty() && !trimmed.contains('@') && trimmed.none { it.isWhitespace() }) {
                removed.add(trimmed)
                removedKeys.add(AppProfileKey(trimmed, userId))
            }
        }
        if (removedKeys.isEmpty()) return

        mutex.withLock {
            val hydrated = ensureHydratedLocked()
            provisionalBackupsByChainId.entries.removeAll { it.value.packageName in removed }
            if (userId == AppProfileKey.PERSONAL_USER_ID && cachedHomePackages.isNotEmpty()) {
                val remainingHome = cachedHomePackages - removed
                if (remainingHome.size != cachedHomePackages.size) {
                    cachedHomePackages = java.util.Set.copyOf(remainingHome)
                }
            }
            if (cachedCatalog.appsByKey.isNotEmpty()) {
                val updatedMap = LinkedHashMap(cachedCatalog.appsByKey)
                var removedFromCatalog = false
                for (key in removedKeys) {
                    if (updatedMap.remove(key) != null) {
                        removedFromCatalog = true
                    }
                }
                if (removedFromCatalog) {
                    cachedCatalog = CatalogSnapshot.fromKeyedApps(
                        appsByKey = updatedMap,
                        isAuthoritative = cachedCatalog.isAuthoritative,
                    )
                }
            }
            pendingPreHydrationEntries.removeAll { it.profileKey in removedKeys }
            if (currentExternalForegroundPackage != null &&
                AppProfileKey(currentExternalForegroundPackage!!, currentExternalForegroundUserId) in removedKeys
            ) {
                currentExternalForegroundPackage = null
                currentExternalForegroundUserId = AppProfileKey.PERSONAL_USER_ID
            }
            if (pendingLastValidForegroundApp in removedKeys) {
                pendingLastValidForegroundApp = null
            }
            if (userId == AppProfileKey.PERSONAL_USER_ID && pendingPreHydrationHomePackage in removed) {
                pendingPreHydrationHomePackage = null
            }
            if (cachedAccentColorsByApp.isNotEmpty()) {
                val remainingAccentsByApp = LinkedHashMap(cachedAccentColorsByApp)
                var removedAppAccent = false
                for (key in removedKeys) {
                    if (remainingAccentsByApp.remove(key) != null) {
                        removedAppAccent = true
                    }
                }
                if (removedAppAccent) {
                    cachedAccentColorsByApp = java.util.Map.copyOf(remainingAccentsByApp)
                }
            }
            if (userId == AppProfileKey.PERSONAL_USER_ID && cachedAccentColorsByPackage.isNotEmpty()) {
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
            if (cachedUnreadBadgesByApp.isNotEmpty()) {
                val remainingBadges = LinkedHashMap(cachedUnreadBadgesByApp)
                var removedBadge = false
                for (key in removedKeys) {
                    if (remainingBadges.remove(key) != null) {
                        removedBadge = true
                    }
                }
                if (removedBadge) {
                    cachedUnreadBadgesByApp = java.util.Map.copyOf(remainingBadges)
                }
            }
            if (cachedRunningApps.isNotEmpty()) {
                val remainingRunning = cachedRunningApps - removedKeys
                if (remainingRunning.size != cachedRunningApps.size) {
                    cachedRunningApps = java.util.Set.copyOf(remainingRunning)
                }
            }
            if (userId == AppProfileKey.PERSONAL_USER_ID && cachedRunningPackages.isNotEmpty()) {
                val remainingPkgs = cachedRunningPackages - removed
                if (remainingPkgs.size != cachedRunningPackages.size) {
                    cachedRunningPackages = java.util.Set.copyOf(remainingPkgs)
                }
            }
            if (cachedTaskIdsByApp.isNotEmpty()) {
                val remainingAppTasks = LinkedHashMap(cachedTaskIdsByApp)
                var changedAppTasks = false
                for (key in removedKeys) {
                    if (remainingAppTasks.remove(key) != null) {
                        changedAppTasks = true
                    }
                }
                if (changedAppTasks) {
                    cachedTaskIdsByApp = java.util.Map.copyOf(remainingAppTasks)
                }
            }
            if (userId == AppProfileKey.PERSONAL_USER_ID && cachedTaskIdsByPackage.isNotEmpty()) {
                val remainingPkgTasks = LinkedHashMap(cachedTaskIdsByPackage)
                var changedPkgTasks = false
                for (pkg in removed) {
                    if (remainingPkgTasks.remove(pkg) != null) {
                        changedPkgTasks = true
                    }
                }
                if (changedPkgTasks) {
                    cachedTaskIdsByPackage = java.util.Map.copyOf(remainingPkgTasks)
                }
            }
            if (cachedVisibleSplitApps.isNotEmpty()) {
                val nextSplit = cachedVisibleSplitApps.filterTo(LinkedHashSet()) { it !in removedKeys }
                cachedVisibleSplitApps = normalizeVisibleSplitAppsLocked(nextSplit)
            }

            val prunedState = committedState.copy(
                mruEntries = committedState.mruEntries.filterNot { it.profileKey in removedKeys },
                pinnedApps = committedState.pinnedApps.withoutApps(removedKeys),
            )

            if (!hydrated) {
                committedState = prunedState
                mruDirty = true
                isPersistenceDegraded = true
                publishSnapshotLocked()
                return@withLock
            }

            if (prunedState != committedState || isPersistenceDegraded || mruDirty) {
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

    suspend fun onPackageAdded(
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) {
        refreshCatalogAfterPackageChange()
    }

    suspend fun onPackageChanged(
        packageName: String,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) {
        refreshCatalogAfterPackageChange()
    }

    suspend fun onPackagesAvailable(
        packageNames: List<String>,
        replacing: Boolean,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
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
            if (cachedVisibleSplitApps.isNotEmpty()) {
                val excludedSplit = activeHome + ownPackageName
                val nextSplit = cachedVisibleSplitApps.filterTo(LinkedHashSet()) {
                    it.packageName !in excludedSplit &&
                        (!queriedCatalog.isAuthoritative || queriedCatalog.find(it) != null)
                }
                cachedVisibleSplitApps = normalizeVisibleSplitAppsLocked(nextSplit)
            }

            if (isHydrated) {
                val excluded = activeHome + ownPackageName
                val filteredMru = committedState.mruEntries.filter { entry ->
                    entry.packageName !in excluded &&
                        (!queriedCatalog.isAuthoritative || queriedCatalog.find(entry.profileKey) != null)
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
                    currentExternalForegroundUserId = AppProfileKey.PERSONAL_USER_ID
                } else if (pendingPreHydrationHomeClearedToNull) {
                    currentExternalForegroundPackage = null
                    currentExternalForegroundUserId = AppProfileKey.PERSONAL_USER_ID
                } else {
                    val survivingPendingFg = pendingPreHydrationEntries
                        .asReversed()
                        .firstOrNull { pending ->
                            candidateState.mruEntries.any { it.profileKey == pending.profileKey } &&
                                (!pendingPreHydrationExternalUnknown ||
                                    WebApkIdentityResolver.isWebApkPackage(pending.packageName))
                        }
                    if (survivingPendingFg != null) {
                        currentExternalForegroundPackage = survivingPendingFg.packageName
                        currentExternalForegroundUserId = survivingPendingFg.userId
                    } else if (usageEvents.isNotEmpty()) {
                        val newestMruTs = candidateState.mruEntries.firstOrNull()?.lastActiveEpochMs ?: 0L
                        val safeNow = nowMs.coerceAtLeast(0L)
                        val nonAppPackages = queriedIme + excludedPackages
                        val allowedWhenNonAuthoritative =
                            candidateState.mruEntries.mapTo(LinkedHashSet()) { it.profileKey } +
                                queriedCatalog.appsByKey.keys
                        var bestUsagePkg: String? = null
                        var bestUsageTs = Long.MIN_VALUE
                        var latestFilteredWebApkHostTs = Long.MIN_VALUE
                        for (ev in usageEvents) {
                            if (ev.timestampEpochMs < 0L) continue
                            val clampedTs = ev.timestampEpochMs.coerceAtMost(safeNow)
                            if (isFilteredWebApkHostUsageEvent(ev)) {
                                if (clampedTs > latestFilteredWebApkHostTs) {
                                    latestFilteredWebApkHostTs = clampedTs
                                }
                                continue
                            }
                            val evPkg = resolveEligibleUsageEventPackage(
                                event = ev,
                                catalogSnapshot = queriedCatalog,
                                allowedWhenNonAuthoritative = allowedWhenNonAuthoritative,
                            ) ?: continue
                            if (pendingPreHydrationExternalUnknown &&
                                !WebApkIdentityResolver.isWebApkPackage(evPkg)
                            ) {
                                continue
                            }
                            val eligible = if (evPkg in activeHome) {
                                clampedTs >= newestMruTs
                            } else {
                                evPkg !in nonAppPackages &&
                                    candidateState.mruEntries.any {
                                        it.packageName == evPkg && it.userId == AppProfileKey.PERSONAL_USER_ID
                                    } &&
                                    clampedTs >= newestMruTs
                            }
                            if (eligible && clampedTs >= bestUsageTs) {
                                bestUsageTs = clampedTs
                                bestUsagePkg = evPkg
                            }
                        }
                        if (!pendingPreHydrationExternalUnknown &&
                            latestFilteredWebApkHostTs >= newestMruTs &&
                            latestFilteredWebApkHostTs > bestUsageTs
                        ) {
                            val keepTrampolineWebApk = bestUsagePkg != null &&
                                WebApkIdentityResolver.isWebApkPackage(bestUsagePkg) &&
                                (latestFilteredWebApkHostTs - bestUsageTs) <= WEBAPK_TRAMPOLINE_HANDOFF_MAX_GAP_MS
                            if (!keepTrampolineWebApk) {
                                bestUsagePkg = queriedCatalog.uniqueInstalledWebApkOrNull()
                                    ?.takeIf {
                                        queriedCatalog.isAuthoritative &&
                                            it.userId == AppProfileKey.PERSONAL_USER_ID &&
                                            candidateState.mruEntries.any { e -> e.profileKey == it.profileKey }
                                    }
                                    ?.packageName
                            }
                        }
                        if (bestUsagePkg != null) {
                            currentExternalForegroundPackage = bestUsagePkg
                            currentExternalForegroundUserId = AppProfileKey.PERSONAL_USER_ID
                        }
                    }
                }
            }
        } else {
            committedState = candidateState
            fastExclusionsMap = candidateState.edgeExclusions
        }
        pendingPreHydrationEntries.clear()
        pendingLastValidForegroundApp = null
        pendingPreHydrationHomePackage = null
        pendingPreHydrationHomeClearedToNull = false
        pendingPreHydrationExternalUnknown = false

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
        if (candidateState == committedState && !isPersistenceDegraded && !mruDirty) {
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
        if (pkg.isEmpty() ||
            pkg.contains('@') ||
            pkg.any { it.isWhitespace() } ||
            pkg == ownPackageName ||
            pkg == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE
        ) {
            return
        }
        if (pkg == WebApkIdentityResolver.CHROME_PACKAGE &&
            WebApkIdentityResolver.isWebApkHostActivityClass(signal.eventClassName)
        ) {
            return
        }

        if (signal.eventWindowId >= 0) {
            val matchingWindow = signal.observedWindows.firstOrNull { it.id == signal.eventWindowId }
            if (matchingWindow != null && matchingWindow.kind != WindowKind.APPLICATION) {
                return
            }
        }

        mutex.withLock {
            var effectiveUserId = signal.eventUserId
            var effectiveChainId = signal.provisionalChainId
            if (effectiveChainId > 0L) {
                val alreadyResolved = recentlyResolvedChainUserIds[effectiveChainId]
                if (alreadyResolved != null && alreadyResolved.packageName == pkg) {
                    effectiveUserId = alreadyResolved.resolvedUserId
                    effectiveChainId = 0L
                }
            }
            val eventKey = AppProfileKey(pkg, effectiveUserId)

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
                val splitWasActive = cachedVisibleSplitApps.isNotEmpty()
                cachedVisibleSplitApps = emptySet()
                if (!isHydrated) {
                    pendingPreHydrationHomePackage = pkg
                    pendingPreHydrationHomeClearedToNull = false
                    pendingPreHydrationExternalUnknown = false
                    pendingLastValidForegroundApp = null
                    return@withLock
                }
                val foregroundChanged =
                    currentExternalForegroundPackage != pkg ||
                        currentExternalForegroundUserId != AppProfileKey.PERSONAL_USER_ID
                if (foregroundChanged || prunedByHotHomeRecovery || splitWasActive) {
                    currentExternalForegroundPackage = pkg
                    currentExternalForegroundUserId = AppProfileKey.PERSONAL_USER_ID
                    publishSnapshotLocked()
                }
                return@withLock
            }

            val entryTs = signal.capturedAtEpochMs.coerceAtLeast(0L)

            if (!isHydrated) {
                val catalogApp = cachedCatalog.find(eventKey)
                if (cachedCatalog.isAuthoritative && catalogApp == null) {
                    return@withLock
                }
                val resolvedActivity = catalogApp?.activityName
                val preEntry = MruEntry(
                    packageName = pkg,
                    activityName = resolvedActivity,
                    lastActiveEpochMs = entryTs,
                    userId = effectiveUserId,
                )
                if (effectiveChainId > 0L) {
                    recordProvisionalBackupLocked(
                        chainId = effectiveChainId,
                        packageName = pkg,
                        provisionalUserId = effectiveUserId,
                        provisionalActivityName = resolvedActivity,
                        provisionalInsertedEpochMs = entryTs,
                    )
                } else {
                    updateSiblingBackupsPreHydrationLocked(pkg, preEntry)
                }
                pendingPreHydrationEntries += preEntry
                if (pendingPreHydrationEntries.size > MAX_PENDING_PRE_HYDRATION) {
                    pendingPreHydrationEntries.removeAt(0)
                }
                pendingLastValidForegroundApp = eventKey
                pendingPreHydrationHomePackage = null
                pendingPreHydrationHomeClearedToNull = false
                pendingPreHydrationExternalUnknown = false
                return@withLock
            }

            val catalogApp = cachedCatalog.find(eventKey)
            val isKnownLaunchable = if (cachedCatalog.isAuthoritative) {
                catalogApp != null
            } else {
                catalogApp != null || committedState.mruEntries.any { it.profileKey == eventKey }
            }
            if (!isKnownLaunchable) {
                if (prunedByHotHomeRecovery) {
                    publishSnapshotLocked()
                }
                return@withLock
            }

            val resolvedActivity = catalogApp?.activityName
                ?: committedState.mruEntries.firstOrNull { it.profileKey == eventKey }?.activityName
            val remaining = committedState.mruEntries.filterNot { it.profileKey == eventKey }
            val monotonicEntryTs = maxOf(
                entryTs,
                remaining.maxOfOrNull { it.lastActiveEpochMs } ?: 0L,
            )
            val newEntry = MruEntry(
                packageName = pkg,
                activityName = resolvedActivity,
                lastActiveEpochMs = monotonicEntryTs,
                userId = effectiveUserId,
            )
            if (effectiveChainId > 0L) {
                recordProvisionalBackupLocked(
                    chainId = effectiveChainId,
                    packageName = pkg,
                    provisionalUserId = effectiveUserId,
                    provisionalActivityName = resolvedActivity,
                    provisionalInsertedEpochMs = monotonicEntryTs,
                )
            } else {
                updateSiblingBackupsEntryLocked(pkg, newEntry)
            }
            val insertIdx = remaining.indexOfFirst { it.lastActiveEpochMs <= monotonicEntryTs }
                .let { if (it < 0) remaining.size else it }
            val nextList = ArrayList<MruEntry>(minOf(MAX_MRU_HISTORY_SIZE, remaining.size + 1))
            for (i in remaining.indices) {
                if (i == insertIdx) {
                    nextList += newEntry
                }
                if (nextList.size < MAX_MRU_HISTORY_SIZE) {
                    nextList += remaining[i]
                }
            }
            if (insertIdx >= remaining.size && nextList.size < MAX_MRU_HISTORY_SIZE) {
                nextList += newEntry
            }
            val normalizedEntries = java.util.List.copyOf(nextList)
            val prevForeground = currentExternalForegroundPackage
            val prevUserId = currentExternalForegroundUserId
            currentExternalForegroundPackage = pkg
            currentExternalForegroundUserId = effectiveUserId

            val entriesChanged = normalizedEntries != committedState.mruEntries
            if (effectiveChainId > 0L) {
                if (entriesChanged) {
                    committedState = committedState.copy(mruEntries = normalizedEntries)
                    mruDirty = true
                }
            } else if (entriesChanged || isPersistenceDegraded || mruDirty) {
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
                    currentExternalForegroundUserId = prevUserId
                    throw e
                } catch (e: Exception) {
                    onErrorLogger("Failed to persist live MRU transition for ${eventKey.toDiagnosticToken()}", e)
                    lastPersistenceError = e.message ?: e.javaClass.simpleName
                    committedState = candidateState
                    mruDirty = true
                    isPersistenceDegraded = true
                }
            }

            publishSnapshotLocked()
        }
    }

    suspend fun resolveDualProfileUserIdFromUsageStats(
        packageName: String,
        secondaryUserId: Int,
        transitionStartedEpochMs: Long,
        isSplitScreenActive: Boolean = false,
        personalAlreadyMappedOnOtherWindow: Boolean = false,
        prevForegroundApp: AppProfileKey? = null,
    ): Int? {
        val trimmedPkg = packageName.trim()
        if (secondaryUserId <= 0 ||
            transitionStartedEpochMs <= 0L ||
            trimmedPkg.isEmpty() ||
            trimmedPkg.contains('@') ||
            trimmedPkg.any { it.isWhitespace() } ||
            trimmedPkg == ownPackageName ||
            trimmedPkg == WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE ||
            WebApkIdentityResolver.isWebApkPackage(trimmedPkg)
        ) {
            return null
        }
        val eligible = mutex.withLock {
            if (trimmedPkg in cachedHomePackages) return@withLock false
            if (cachedCatalog.isAuthoritative) {
                val profiles = cachedCatalog.profilesForPackage(trimmedPkg)
                if (profiles.size != 2) return@withLock false
                val hasPersonal = profiles.any { it.userId == AppProfileKey.PERSONAL_USER_ID }
                val hasSecondary = profiles.any { it.userId == secondaryUserId }
                if (!hasPersonal || !hasSecondary) return@withLock false
            }
            true
        }
        if (!eligible) return null
        if (safeCheckUsagePermission() != UsageStatsPermissionState.GRANTED) return null
        val nowMs = clock.nowEpochMs()
        if (nowMs <= 0L ||
            nowMs + MAX_ALLOWED_USAGE_CLOCK_SKEW_MS < transitionStartedEpochMs ||
            nowMs - transitionStartedEpochMs > MAX_SETTLE_WALL_CLOCK_JUMP_MS
        ) {
            return null
        }
        val endMs = nowMs + MAX_ALLOWED_USAGE_CLOCK_SKEW_MS
        val anchorMs = minOf(transitionStartedEpochMs, nowMs)
        val fastBeginMs = (anchorMs - DUAL_PROFILE_FAST_LOOKBACK_MS).coerceAtLeast(0L)
        var events = safeQueryLifecycleEvents(fastBeginMs, endMs)
        if (events.isEmpty() && lookbackWindowMs > DUAL_PROFILE_FAST_LOOKBACK_MS) {
            val fallbackBeginMs = (anchorMs - lookbackWindowMs).coerceAtLeast(0L)
            events = safeQueryLifecycleEvents(fallbackBeginMs, endMs)
        }
        return evaluateDualProfileUsageEvents(
            events = events,
            targetPackage = trimmedPkg,
            secondaryUserId = secondaryUserId,
            transitionStartedEpochMs = transitionStartedEpochMs,
            nowEpochMs = nowMs,
            isSplitScreenActive = isSplitScreenActive,
            personalAlreadyMappedOnOtherWindow = personalAlreadyMappedOnOtherWindow,
            prevForegroundApp = prevForegroundApp,
        )
    }

    suspend fun resolveRecentWebApkFromUsageStats(maxLookbackMs: Long = 15_000L): AppProfileKey? {
        if (maxLookbackMs <= 0L) return null
        if (safeCheckUsagePermission() != UsageStatsPermissionState.GRANTED) return null
        val nowMs = clock.nowEpochMs().coerceAtLeast(0L)
        val beginMs = (nowMs - maxLookbackMs).coerceAtLeast(0L)
        val events = safeQueryResumeEvents(beginMs, nowMs)
        if (events.isEmpty()) return null
        val catalogSnapshot = mutex.withLock { cachedCatalog }
        var bestKey: AppProfileKey? = null
        var bestIdx = -1
        var rawBestTs = Long.MIN_VALUE
        for (i in events.lastIndex downTo 0) {
            val ev = events[i]
            if (ev.timestampEpochMs < 0L || ev.timestampEpochMs < beginMs) continue
            val pkg = ev.packageName.trim()
            if (!WebApkIdentityResolver.isWebApkPackage(pkg)) continue
            val key = AppProfileKey(pkg, AppProfileKey.PERSONAL_USER_ID)
            if (catalogSnapshot.find(key) == null) continue
            val clampedTs = ev.timestampEpochMs.coerceAtMost(nowMs)
            if (clampedTs > rawBestTs) {
                rawBestTs = clampedTs
                bestKey = key
                bestIdx = i
            }
        }
        if (bestKey == null || bestIdx < 0) return null
        for (i in (bestIdx + 1) until events.size) {
            val ev = events[i]
            if (ev.timestampEpochMs < 0L || ev.timestampEpochMs < beginMs) continue
            val evPkg = ev.packageName.trim()
            if (evPkg.isEmpty()) continue
            val evTs = ev.timestampEpochMs.coerceAtMost(nowMs)
            if (evTs < rawBestTs) continue
            if (evPkg == bestKey.packageName) continue
            val isNonBrowserChrome = evPkg == WebApkIdentityResolver.CHROME_PACKAGE &&
                !WebApkIdentityResolver.isBrowserOrCustomTabActivityClass(ev.activityName)
            if (!isNonBrowserChrome || (evTs - rawBestTs) > WEBAPK_TRAMPOLINE_HANDOFF_MAX_GAP_MS) {
                return null
            }
        }
        return bestKey
    }

    private fun publishSnapshotLocked() {
        val catalogSnapshot = cachedCatalog
        val catalogMap = catalogSnapshot.appsByPackage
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
            catalogSnapshot = catalogSnapshot,
            currentExternalForegroundUserId = currentExternalForegroundUserId,
            accentColorsByApp = cachedAccentColorsByApp,
            runningApps = cachedRunningApps,
            taskIdsByApp = cachedTaskIdsByApp,
            unreadBadgesByApp = cachedUnreadBadgesByApp,
            hasAuthoritativeAppBadges = true,
            additionalVisibleForegroundApps = cachedVisibleSplitApps,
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
            catalogSnapshot = catalogSnapshot,
            currentExternalForegroundUserId = currentExternalForegroundUserId,
            accentColorsByApp = cachedAccentColorsByApp,
            runningApps = cachedRunningApps,
            taskIdsByApp = cachedTaskIdsByApp,
            unreadBadgesByApp = cachedUnreadBadgesByApp,
            hasAuthoritativeAppBadges = true,
            additionalVisibleForegroundApps = cachedVisibleSplitApps,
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
            catalogSnapshot = catalogSnapshot,
            currentExternalForegroundUserId = currentExternalForegroundUserId,
            accentColorsByApp = cachedAccentColorsByApp,
            runningApps = cachedRunningApps,
            taskIdsByApp = cachedTaskIdsByApp,
            unreadBadgesByApp = cachedUnreadBadgesByApp,
            hasAuthoritativeAppBadges = true,
            additionalVisibleForegroundApps = cachedVisibleSplitApps,
        )

        val sortedLaunchableApps = catalogSnapshot.appsByKey.values.sortedWith(
            compareBy<LaunchableAppInfo> { it.label.lowercase(Locale.ROOT) }
                .thenBy { it.packageName }
                .thenBy { it.userId },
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
            installedLaunchableCount = catalogSnapshot.appsByKey.size,
            usageStatsPermission = cachedPermissionState,
            lastBootstrapMergedCount = lastBootstrapMergedCount,
            leftSwitcherItems = leftItems,
            rightSwitcherItems = rightItems,
            launchableApps = sortedLaunchableApps,
            currentExternalForegroundUserId = currentExternalForegroundUserId,
            visibleSplitForegroundApps = cachedVisibleSplitApps,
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
        val needsStrip = snapshot.appsByKey.keys.any {
            it.packageName == ownPackageName || it.packageName in homePackages
        }
        if (!needsStrip) return snapshot
        val filtered = LinkedHashMap<AppProfileKey, LaunchableAppInfo>(snapshot.appsByKey.size)
        for ((key, info) in snapshot.appsByKey) {
            if (key.packageName != ownPackageName && key.packageName !in homePackages) {
                filtered[key] = info
            }
        }
        return snapshot.copy(appsByKey = filtered)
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

    private fun safeQueryLifecycleEvents(beginMs: Long, endMs: Long): List<UsageLifecycleEvent> = try {
        usageStatsGateway.queryLifecycleEvents(beginMs, endMs)
    } catch (e: Exception) {
        onErrorLogger("Failed to query UsageStats lifecycle events", e)
        emptyList()
    }

    companion object {
        const val DEFAULT_OWN_PACKAGE_NAME: String = "com.switchr.app"
        const val DEFAULT_USAGE_STATS_LOOKBACK_MS: Long = 24L * 60L * 60L * 1000L
        internal const val WEBAPK_TRAMPOLINE_HANDOFF_MAX_GAP_MS: Long = 5_000L
        internal const val DUAL_PROFILE_FAST_LOOKBACK_MS: Long = 15L * 60L * 1_000L
        internal const val MAX_ALLOWED_USAGE_CLOCK_SKEW_MS: Long = 5_000L
        internal const val MAX_SETTLE_WALL_CLOCK_JUMP_MS: Long = 60_000L
        internal const val PRE_TRANSITION_RESUME_TOLERANCE_MS: Long = 2_000L
        internal const val MAX_ACTIVE_PROVISIONAL_CHAINS: Int = 8
        internal const val MAX_RECENTLY_RESOLVED_CHAINS: Int = 16
        internal const val DEFAULT_UNKNOWN_ACTIVITY_TOKEN: String = "<unknown>"
        private const val EVENT_CHANNEL_CAPACITY: Int = 64
        private const val MAX_PENDING_PRE_HYDRATION: Int = 64

        internal fun evaluateDualProfileUsageEvents(
            events: List<UsageLifecycleEvent>,
            targetPackage: String,
            secondaryUserId: Int,
            transitionStartedEpochMs: Long,
            nowEpochMs: Long,
            isSplitScreenActive: Boolean = false,
            personalAlreadyMappedOnOtherWindow: Boolean = false,
            prevForegroundApp: AppProfileKey? = null,
        ): Int? {
            if (secondaryUserId <= 0 ||
                transitionStartedEpochMs <= 0L ||
                nowEpochMs <= 0L ||
                nowEpochMs + MAX_ALLOWED_USAGE_CLOCK_SKEW_MS < transitionStartedEpochMs ||
                nowEpochMs - transitionStartedEpochMs > MAX_SETTLE_WALL_CLOCK_JUMP_MS
            ) {
                return null
            }
            if (events.isEmpty()) return null
            val maxAllowedFutureTs = nowEpochMs + MAX_ALLOWED_USAGE_CLOCK_SKEW_MS
            var needsSort = false
            var prevTs = Long.MIN_VALUE
            var hasHealthyEvent = false
            for (i in events.indices) {
                val ev = events[i]
                if (ev.timestampEpochMs < 0L || ev.packageName.isBlank()) continue
                if (ev.timestampEpochMs > maxAllowedFutureTs) return null
                hasHealthyEvent = true
                if (ev.timestampEpochMs < prevTs) {
                    needsSort = true
                }
                prevTs = ev.timestampEpochMs
            }
            if (!hasHealthyEvent) return null
            val ordered = if (needsSort) events.sortedBy { it.timestampEpochMs } else events

            val targetHostPkg = HostedAppIdentityResolver.hostPackageForStub(targetPackage)
            val activeResumedByPkg = HashMap<String, HashMap<String, Long>>()
            var latestOtherPkgLifecycleTs = Long.MIN_VALUE
            var latestUnclassifiedTargetHostResumedTs = Long.MIN_VALUE

            for (i in ordered.indices) {
                val ev = ordered[i]
                if (ev.timestampEpochMs < 0L) continue
                val evPkg = ev.packageName.trim()
                if (evPkg.isEmpty()) continue
                val clampedTs = ev.timestampEpochMs.coerceAtMost(nowEpochMs)
                if (evPkg == WebApkIdentityResolver.CHROME_PACKAGE &&
                    WebApkIdentityResolver.isWebApkHostActivityClass(ev.activityName)
                ) {
                    continue
                }
                val rawAct = ev.activityName?.trim()?.takeIf { it.isNotEmpty() }
                val matchedStub = HostedAppIdentityResolver.resolveHostedStubFromComponent(evPkg, rawAct)
                val effectivePkg = matchedStub ?: evPkg
                val effectiveAct = HostedAppIdentityResolver.normalizeComponentClassName(evPkg, rawAct)
                    ?: DEFAULT_UNKNOWN_ACTIVITY_TOKEN

                if (targetHostPkg != null &&
                    evPkg == targetHostPkg &&
                    matchedStub == null &&
                    !HostedAppIdentityResolver.isExplicitHostOwnActivityClass(evPkg, rawAct) &&
                    ev.kind == UsageLifecycleEventKind.ACTIVITY_RESUMED &&
                    clampedTs > latestUnclassifiedTargetHostResumedTs
                ) {
                    latestUnclassifiedTargetHostResumedTs = clampedTs
                }

                when (ev.kind) {
                    UsageLifecycleEventKind.ACTIVITY_RESUMED -> {
                        activeResumedByPkg.getOrPut(effectivePkg) { HashMap() }[effectiveAct] = clampedTs
                    }
                    UsageLifecycleEventKind.ACTIVITY_PAUSED,
                    UsageLifecycleEventKind.ACTIVITY_STOPPED,
                    -> {
                        if (rawAct == null) {
                            activeResumedByPkg.remove(effectivePkg)
                        } else {
                            val actMap = activeResumedByPkg[effectivePkg]
                            if (actMap != null) {
                                actMap.remove(effectiveAct)
                                if (actMap.isEmpty()) {
                                    activeResumedByPkg.remove(effectivePkg)
                                }
                            }
                        }
                    }
                }

                if (effectivePkg != targetPackage && clampedTs > latestOtherPkgLifecycleTs) {
                    latestOtherPkgLifecycleTs = clampedTs
                }
            }

            val recentThreshold = transitionStartedEpochMs - PRE_TRANSITION_RESUME_TOLERANCE_MS
            if (targetHostPkg != null && latestUnclassifiedTargetHostResumedTs >= recentThreshold) {
                return AppProfileKey.PERSONAL_USER_ID
            }

            val targetResumedMap = activeResumedByPkg[targetPackage]
            if (targetResumedMap != null && targetResumedMap.isNotEmpty()) {
                var maxResumedAt = Long.MIN_VALUE
                for (ts in targetResumedMap.values) {
                    if (ts >= recentThreshold) {
                        return AppProfileKey.PERSONAL_USER_ID
                    }
                    if (ts > maxResumedAt) {
                        maxResumedAt = ts
                    }
                }
                if (!personalAlreadyMappedOnOtherWindow && maxResumedAt != Long.MIN_VALUE) {
                    if (isSplitScreenActive) {
                        return AppProfileKey.PERSONAL_USER_ID
                    }
                    if (maxResumedAt >= latestOtherPkgLifecycleTs &&
                        (prevForegroundApp == null ||
                            (prevForegroundApp.packageName == targetPackage &&
                                prevForegroundApp.userId == AppProfileKey.PERSONAL_USER_ID))
                    ) {
                        return AppProfileKey.PERSONAL_USER_ID
                    }
                }
            }
            return secondaryUserId
        }

        internal fun isFilteredWebApkHostUsageEvent(event: UsageResumeEvent): Boolean =
            event.packageName.trim() == WebApkIdentityResolver.CHROME_PACKAGE &&
                WebApkIdentityResolver.isWebApkHostActivityClass(event.activityName)

        internal fun resolveUsageEventPackage(
            event: UsageResumeEvent,
            catalogSnapshot: CatalogSnapshot,
            allowedWhenNonAuthoritative: Set<AppProfileKey> = emptySet(),
        ): String {
            val rawPkg = event.packageName.trim()
            if (rawPkg.isEmpty()) return rawPkg
            val hostedStub = HostedAppIdentityResolver.resolveHostedStubFromComponent(rawPkg, event.activityName)
                ?: return rawPkg
            val stubKey = AppProfileKey(hostedStub, AppProfileKey.PERSONAL_USER_ID)
            val isAllowed = if (catalogSnapshot.isAuthoritative) {
                catalogSnapshot.find(stubKey) != null
            } else {
                stubKey in allowedWhenNonAuthoritative
            }
            return if (isAllowed) hostedStub else rawPkg
        }

        private fun resolveEligibleUsageEventPackage(
            event: UsageResumeEvent,
            catalogSnapshot: CatalogSnapshot,
            allowedWhenNonAuthoritative: Set<AppProfileKey> = emptySet(),
        ): String? {
            if (isFilteredWebApkHostUsageEvent(event)) return null
            val rawPkg = event.packageName.trim()
            if (rawPkg.isEmpty()) return null
            val resolved = resolveUsageEventPackage(
                event = event,
                catalogSnapshot = catalogSnapshot,
                allowedWhenNonAuthoritative = allowedWhenNonAuthoritative,
            )
            if (resolved.isEmpty()) return null
            // Components targeting an uninstalled hosted stub (e.g. Assistant UI inside GSA)
            // must not fall back and pollute MRU under the host container package.
            if (resolved == rawPkg &&
                HostedAppIdentityResolver.resolveHostedStubFromComponent(rawPkg, event.activityName) != null
            ) {
                return null
            }
            return resolved
        }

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
            val catalogByKey = catalogSnapshot.appsByKey

            var prunedInvalid = false
            val filteredInMemory = ArrayList<MruEntry>(inMemoryMru.size)
            for (entry in inMemoryMru) {
                val valid = entry.packageName !in nonAppPackages &&
                    (!catalogSnapshot.isAuthoritative || entry.profileKey in catalogByKey)
                if (valid) {
                    filteredInMemory += entry
                } else {
                    prunedInvalid = true
                }
            }

            val filteredDisk = ArrayList<MruEntry>(diskMru.size)
            for (entry in diskMru) {
                val valid = entry.packageName !in nonAppPackages &&
                    (!catalogSnapshot.isAuthoritative || entry.profileKey in catalogByKey)
                if (valid) {
                    filteredDisk += entry
                } else {
                    prunedInvalid = true
                }
            }

            val persistedActivityByKey = LinkedHashMap<AppProfileKey, String?>(
                filteredInMemory.size + filteredDisk.size,
            )
            val persistedBaseApps = LinkedHashSet<AppProfileKey>(filteredInMemory.size + filteredDisk.size)
            for (entry in filteredInMemory) {
                persistedBaseApps.add(entry.profileKey)
                if (entry.profileKey !in persistedActivityByKey) {
                    persistedActivityByKey[entry.profileKey] = entry.activityName
                }
            }
            for (entry in filteredDisk) {
                persistedBaseApps.add(entry.profileKey)
                if (entry.profileKey !in persistedActivityByKey) {
                    persistedActivityByKey[entry.profileKey] = entry.activityName
                }
            }

            val allowedWhenNonAuthoritative = persistedBaseApps + catalogByKey.keys

            fun resolveNormalizedActivity(key: AppProfileKey): String? =
                catalogByKey[key]?.activityName ?: persistedActivityByKey[key]

            val candidatesByKey = LinkedHashMap<AppProfileKey, CandidateRank>()
            var rankCounter = 0

            fun considerCandidate(entry: MruEntry) {
                val rank = rankCounter++
                val existing = candidatesByKey[entry.profileKey]
                if (existing == null ||
                    entry.lastActiveEpochMs > existing.entry.lastActiveEpochMs ||
                    (entry.lastActiveEpochMs == existing.entry.lastActiveEpochMs && rank < existing.priorityOrder)
                ) {
                    candidatesByKey[entry.profileKey] = CandidateRank(entry, rank)
                }
            }

            for (i in pendingPreHydrationEntries.lastIndex downTo 0) {
                val entry = pendingPreHydrationEntries[i]
                val pkg = entry.packageName
                val key = entry.profileKey
                if (pkg in nonAppPackages) continue
                val allowed = if (catalogSnapshot.isAuthoritative) {
                    key in catalogByKey
                } else {
                    key in allowedWhenNonAuthoritative
                }
                if (!allowed) continue
                considerCandidate(
                    MruEntry(
                        packageName = pkg,
                        activityName = resolveNormalizedActivity(key) ?: entry.activityName,
                        lastActiveEpochMs = entry.lastActiveEpochMs.coerceAtMost(safeNowMs),
                        userId = entry.userId,
                    ),
                )
            }

            for (entry in filteredInMemory) {
                considerCandidate(
                    entry.copy(activityName = resolveNormalizedActivity(entry.profileKey)),
                )
            }

            for (entry in filteredDisk) {
                considerCandidate(
                    entry.copy(activityName = resolveNormalizedActivity(entry.profileKey)),
                )
            }

            val preUsageMaxByKey = HashMap<AppProfileKey, Long>(candidatesByKey.size)
            for ((key, candidate) in candidatesByKey) {
                preUsageMaxByKey[key] = candidate.entry.lastActiveEpochMs
            }

            val updatedUsageApps = HashSet<AppProfileKey>()
            for (i in usageEvents.lastIndex downTo 0) {
                val event = usageEvents[i]
                if (event.timestampEpochMs < 0L) continue
                val pkg = resolveEligibleUsageEventPackage(
                    event = event,
                    catalogSnapshot = catalogSnapshot,
                    allowedWhenNonAuthoritative = allowedWhenNonAuthoritative,
                ) ?: continue
                if (pkg.contains('@') || pkg.any { it.isWhitespace() } || pkg in nonAppPackages) {
                    continue
                }
                val key = AppProfileKey(pkg, AppProfileKey.PERSONAL_USER_ID)
                val allowed = if (catalogSnapshot.isAuthoritative) {
                    key in catalogByKey
                } else {
                    key in allowedWhenNonAuthoritative
                }
                if (!allowed) continue

                val clampedTs = event.timestampEpochMs.coerceAtMost(safeNowMs)
                val prevTs = preUsageMaxByKey[key]
                if (prevTs == null || clampedTs > prevTs) {
                    updatedUsageApps.add(key)
                }
                considerCandidate(
                    MruEntry(
                        packageName = pkg,
                        activityName = resolveNormalizedActivity(key),
                        lastActiveEpochMs = clampedTs,
                        userId = AppProfileKey.PERSONAL_USER_ID,
                    ),
                )
            }

            val sorted = candidatesByKey.values.sortedWith(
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
                mergedUsageCount = updatedUsageApps.size,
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
        onRunningTasksObserved: (com.switchr.app.privileged.RunningTasksSnapshot) -> Unit = {},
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
                            mruEngine.updateRunningTasksSnapshotByApp(emptySet(), emptyMap())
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
                    val runningApps = if (snap.runningApps.isNotEmpty() || snap.runningPackages.isEmpty()) {
                        snap.runningApps
                    } else {
                        snap.runningPackages
                            .filter { it.isNotBlank() && !it.contains('@') && it.none(Char::isWhitespace) }
                            .mapTo(LinkedHashSet()) { AppProfileKey(it.trim(), AppProfileKey.PERSONAL_USER_ID) }
                    }
                    val taskIdsByApp = if (snap.taskIdsByApp.isNotEmpty() || snap.taskIdsByPackage.isEmpty()) {
                        snap.taskIdsByApp
                    } else {
                        buildMap {
                            for ((pkg, tid) in snap.taskIdsByPackage) {
                                if (pkg.isNotBlank() && !pkg.contains('@') && pkg.none(Char::isWhitespace) && tid >= 0) {
                                    put(AppProfileKey(pkg.trim(), AppProfileKey.PERSONAL_USER_ID), tid)
                                }
                            }
                        }
                    }
                    mruEngine.updateRunningTasksSnapshotByApp(
                        runningApps = runningApps,
                        taskIdsByApp = taskIdsByApp,
                    )
                    onRunningTasksObserved(snap)
                    if (diagnosticsFlow.value.capabilityState !is PrivilegedCapabilityState.ShizukuReady) {
                        mruEngine.updateRunningTasksSnapshotByApp(emptySet(), emptyMap())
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
