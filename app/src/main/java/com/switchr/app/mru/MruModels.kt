package com.switchr.app.mru

import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.ObservedWindow
import com.switchr.app.trigger.PinnedSetBinding
import com.switchr.app.trigger.PinnedSetSlot

const val MAX_MRU_HISTORY_SIZE: Int = 32

data class LaunchableAppInfo(
    val packageName: String,
    val activityName: String? = null,
    val label: String,
) {
    init {
        require(packageName.isNotBlank() && packageName == packageName.trim()) {
            "packageName must be non-blank and trimmed: '$packageName'"
        }
        require(label.isNotBlank()) { "label must not be blank" }
        require(activityName == null || (activityName.isNotBlank() && activityName == activityName.trim())) {
            "activityName must be null or non-blank and trimmed"
        }
    }
}

class CatalogSnapshot private constructor(
    val appsByPackage: Map<String, LaunchableAppInfo>,
    val isAuthoritative: Boolean,
) {
    fun copy(
        appsByPackage: Map<String, LaunchableAppInfo> = this.appsByPackage,
        isAuthoritative: Boolean = this.isAuthoritative,
    ): CatalogSnapshot = invoke(
        appsByPackage = appsByPackage,
        isAuthoritative = isAuthoritative,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CatalogSnapshot) return false
        return appsByPackage == other.appsByPackage && isAuthoritative == other.isAuthoritative
    }

    override fun hashCode(): Int {
        var result = appsByPackage.hashCode()
        result = 31 * result + isAuthoritative.hashCode()
        return result
    }

    override fun toString(): String =
        "CatalogSnapshot(appsByPackage=$appsByPackage, isAuthoritative=$isAuthoritative)"

    companion object {
        operator fun invoke(
            appsByPackage: Map<String, LaunchableAppInfo> = emptyMap(),
            isAuthoritative: Boolean = true,
        ): CatalogSnapshot {
            val normalized = LinkedHashMap<String, LaunchableAppInfo>(appsByPackage.size)
            for ((key, info) in appsByPackage) {
                require(key == info.packageName) {
                    "CatalogSnapshot key '$key' must match info.packageName '${info.packageName}'"
                }
                normalized[key] = info
            }
            return CatalogSnapshot(
                appsByPackage = java.util.Map.copyOf(normalized),
                isAuthoritative = isAuthoritative,
            )
        }
    }
}

data class MruEntry(
    val packageName: String,
    val activityName: String? = null,
    val lastActiveEpochMs: Long,
) {
    init {
        require(packageName.isNotBlank() && packageName == packageName.trim()) {
            "packageName must be non-blank and trimmed: '$packageName'"
        }
        require(activityName == null || (activityName.isNotBlank() && activityName == activityName.trim())) {
            "activityName must be null or non-blank and trimmed"
        }
        require(lastActiveEpochMs >= 0L) {
            "lastActiveEpochMs ($lastActiveEpochMs) must be >= 0"
        }
    }
}

data class PinnedItemSpec(
    val packageName: String,
    val secondaryPackageName: String? = null,
    val activityName: String? = null,
) {
    init {
        require(packageName.isNotBlank() && packageName == packageName.trim()) {
            "packageName must be non-blank and trimmed: '$packageName'"
        }
        require(activityName == null || (activityName.isNotBlank() && activityName == activityName.trim())) {
            "activityName must be null or non-blank and trimmed"
        }
        if (secondaryPackageName != null) {
            require(secondaryPackageName.isNotBlank() && secondaryPackageName == secondaryPackageName.trim()) {
                "secondaryPackageName must be non-blank and trimmed: '$secondaryPackageName'"
            }
            require(secondaryPackageName != packageName) {
                "AppPair secondaryPackageName must differ from primary packageName"
            }
        }
    }

    val isAppPair: Boolean
        get() = secondaryPackageName != null

    fun referencesPackage(pkg: String): Boolean =
        packageName == pkg || secondaryPackageName == pkg
}

class PinnedAppsConfig private constructor(
    val sharedPinned: List<PinnedItemSpec>,
    val leftPinned: List<PinnedItemSpec>,
    val rightPinned: List<PinnedItemSpec>,
) {
    fun itemsForSlot(slot: PinnedSetSlot): List<PinnedItemSpec> = when (slot) {
        PinnedSetSlot.SHARED -> sharedPinned
        PinnedSetSlot.LEFT -> leftPinned
        PinnedSetSlot.RIGHT -> rightPinned
    }

    fun withSlot(slot: PinnedSetSlot, items: List<PinnedItemSpec>): PinnedAppsConfig = when (slot) {
        PinnedSetSlot.SHARED -> copy(sharedPinned = items)
        PinnedSetSlot.LEFT -> copy(leftPinned = items)
        PinnedSetSlot.RIGHT -> copy(rightPinned = items)
    }

    fun withoutPackages(removedPackages: Set<String>): PinnedAppsConfig {
        if (removedPackages.isEmpty()) return this
        val filterFn: (PinnedItemSpec) -> Boolean = { spec ->
            spec.packageName !in removedPackages &&
                (spec.secondaryPackageName == null || spec.secondaryPackageName !in removedPackages)
        }
        return invoke(
            sharedPinned = sharedPinned.filter(filterFn),
            leftPinned = leftPinned.filter(filterFn),
            rightPinned = rightPinned.filter(filterFn),
        )
    }

    fun copy(
        sharedPinned: List<PinnedItemSpec> = this.sharedPinned,
        leftPinned: List<PinnedItemSpec> = this.leftPinned,
        rightPinned: List<PinnedItemSpec> = this.rightPinned,
    ): PinnedAppsConfig = invoke(
        sharedPinned = sharedPinned,
        leftPinned = leftPinned,
        rightPinned = rightPinned,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PinnedAppsConfig) return false
        return sharedPinned == other.sharedPinned &&
            leftPinned == other.leftPinned &&
            rightPinned == other.rightPinned
    }

    override fun hashCode(): Int {
        var result = sharedPinned.hashCode()
        result = 31 * result + leftPinned.hashCode()
        result = 31 * result + rightPinned.hashCode()
        return result
    }

    override fun toString(): String =
        "PinnedAppsConfig(sharedPinned=$sharedPinned, leftPinned=$leftPinned, rightPinned=$rightPinned)"

    companion object {
        private fun deduplicateSlot(items: List<PinnedItemSpec>): List<PinnedItemSpec> {
            if (items.isEmpty()) return emptyList()
            val seen = HashSet<Pair<String, String?>>(items.size)
            val unique = ArrayList<PinnedItemSpec>(items.size)
            for (item in items) {
                if (seen.add(item.packageName to item.secondaryPackageName)) {
                    unique += item
                }
            }
            return java.util.List.copyOf(unique)
        }

        operator fun invoke(
            sharedPinned: List<PinnedItemSpec> = emptyList(),
            leftPinned: List<PinnedItemSpec> = emptyList(),
            rightPinned: List<PinnedItemSpec> = emptyList(),
        ): PinnedAppsConfig = PinnedAppsConfig(
            sharedPinned = deduplicateSlot(sharedPinned),
            leftPinned = deduplicateSlot(leftPinned),
            rightPinned = deduplicateSlot(rightPinned),
        )
    }
}

data class UsageResumeEvent(
    val packageName: String,
    val activityName: String? = null,
    val timestampEpochMs: Long,
)

enum class UsageStatsPermissionState {
    GRANTED,
    DENIED,
    UNAVAILABLE,
}

class WindowStateEventSignal private constructor(
    val eventType: Int,
    val eventWindowId: Int,
    val eventPackageName: String?,
    val eventClassName: String?,
    val observedWindows: List<ObservedWindow>,
    val dynamicImePackages: Set<String>,
    val capturedAtEpochMs: Long,
) {
    fun copy(
        eventType: Int = this.eventType,
        eventWindowId: Int = this.eventWindowId,
        eventPackageName: String? = this.eventPackageName,
        eventClassName: String? = this.eventClassName,
        observedWindows: List<ObservedWindow> = this.observedWindows,
        dynamicImePackages: Set<String> = this.dynamicImePackages,
        capturedAtEpochMs: Long = this.capturedAtEpochMs,
    ): WindowStateEventSignal = invoke(
        eventType = eventType,
        eventWindowId = eventWindowId,
        eventPackageName = eventPackageName,
        eventClassName = eventClassName,
        observedWindows = observedWindows,
        dynamicImePackages = dynamicImePackages,
        capturedAtEpochMs = capturedAtEpochMs,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WindowStateEventSignal) return false
        return eventType == other.eventType &&
            eventWindowId == other.eventWindowId &&
            eventPackageName == other.eventPackageName &&
            eventClassName == other.eventClassName &&
            observedWindows == other.observedWindows &&
            dynamicImePackages == other.dynamicImePackages &&
            capturedAtEpochMs == other.capturedAtEpochMs
    }

    override fun hashCode(): Int {
        var result = eventType
        result = 31 * result + eventWindowId
        result = 31 * result + (eventPackageName?.hashCode() ?: 0)
        result = 31 * result + (eventClassName?.hashCode() ?: 0)
        result = 31 * result + observedWindows.hashCode()
        result = 31 * result + dynamicImePackages.hashCode()
        result = 31 * result + capturedAtEpochMs.hashCode()
        return result
    }

    override fun toString(): String =
        "WindowStateEventSignal(eventType=$eventType, eventWindowId=$eventWindowId, " +
            "eventPackageName=$eventPackageName, eventClassName=$eventClassName, " +
            "observedWindows=$observedWindows, dynamicImePackages=$dynamicImePackages, " +
            "capturedAtEpochMs=$capturedAtEpochMs)"

    companion object {
        operator fun invoke(
            eventType: Int,
            eventWindowId: Int,
            eventPackageName: String?,
            eventClassName: String? = null,
            observedWindows: List<ObservedWindow> = emptyList(),
            dynamicImePackages: Set<String> = emptySet(),
            capturedAtEpochMs: Long,
        ): WindowStateEventSignal = WindowStateEventSignal(
            eventType = eventType,
            eventWindowId = eventWindowId,
            eventPackageName = eventPackageName,
            eventClassName = eventClassName,
            observedWindows = java.util.List.copyOf(observedWindows),
            dynamicImePackages = java.util.Set.copyOf(dynamicImePackages),
            capturedAtEpochMs = capturedAtEpochMs,
        )
    }
}

class MruPersistedState private constructor(
    val mruEntries: List<MruEntry>,
    val pinnedApps: PinnedAppsConfig,
    val pinnedSetBinding: PinnedSetBinding,
    val blacklistedPackages: Set<String>,
    val edgeExclusions: Map<String, EdgeExclusionMode>,
) {
    fun copy(
        mruEntries: List<MruEntry> = this.mruEntries,
        pinnedApps: PinnedAppsConfig = this.pinnedApps,
        pinnedSetBinding: PinnedSetBinding = this.pinnedSetBinding,
        blacklistedPackages: Set<String> = this.blacklistedPackages,
        edgeExclusions: Map<String, EdgeExclusionMode> = this.edgeExclusions,
    ): MruPersistedState = invoke(
        mruEntries = mruEntries,
        pinnedApps = pinnedApps,
        pinnedSetBinding = pinnedSetBinding,
        blacklistedPackages = blacklistedPackages,
        edgeExclusions = edgeExclusions,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MruPersistedState) return false
        return mruEntries == other.mruEntries &&
            pinnedApps == other.pinnedApps &&
            pinnedSetBinding == other.pinnedSetBinding &&
            blacklistedPackages == other.blacklistedPackages &&
            edgeExclusions == other.edgeExclusions
    }

    override fun hashCode(): Int {
        var result = mruEntries.hashCode()
        result = 31 * result + pinnedApps.hashCode()
        result = 31 * result + pinnedSetBinding.hashCode()
        result = 31 * result + blacklistedPackages.hashCode()
        result = 31 * result + edgeExclusions.hashCode()
        return result
    }

    override fun toString(): String =
        "MruPersistedState(mruEntries=$mruEntries, pinnedApps=$pinnedApps, " +
            "pinnedSetBinding=$pinnedSetBinding, blacklistedPackages=$blacklistedPackages, " +
            "edgeExclusions=$edgeExclusions)"

    companion object {
        fun normalizeMruEntries(entries: List<MruEntry>): List<MruEntry> {
            if (entries.isEmpty()) return emptyList()
            val byPkg = LinkedHashMap<String, MruEntry>(entries.size)
            for (entry in entries) {
                val existing = byPkg[entry.packageName]
                if (existing == null || entry.lastActiveEpochMs > existing.lastActiveEpochMs) {
                    byPkg[entry.packageName] = entry
                }
            }
            val list = ArrayList<MruEntry>(minOf(MAX_MRU_HISTORY_SIZE, byPkg.size))
            for (entry in byPkg.values) {
                list += entry
                if (list.size >= MAX_MRU_HISTORY_SIZE) break
            }
            return java.util.List.copyOf(list)
        }

        operator fun invoke(
            mruEntries: List<MruEntry> = emptyList(),
            pinnedApps: PinnedAppsConfig = PinnedAppsConfig(),
            pinnedSetBinding: PinnedSetBinding = PinnedSetBinding.SHARED,
            blacklistedPackages: Set<String> = emptySet(),
            edgeExclusions: Map<String, EdgeExclusionMode> = emptyMap(),
        ): MruPersistedState {
            val normalizedBlacklist = LinkedHashSet<String>(blacklistedPackages.size)
            for (pkg in blacklistedPackages) {
                require(pkg.isNotBlank() && pkg == pkg.trim()) {
                    "Blacklisted package must be non-blank and trimmed: '$pkg'"
                }
                normalizedBlacklist.add(pkg)
            }
            val normalizedExclusions = LinkedHashMap<String, EdgeExclusionMode>(edgeExclusions.size)
            for ((pkg, mode) in edgeExclusions) {
                require(pkg.isNotBlank() && pkg == pkg.trim()) {
                    "Exclusion package key must be non-blank and trimmed: '$pkg'"
                }
                if (mode != EdgeExclusionMode.NONE) {
                    normalizedExclusions[pkg] = mode
                }
            }
            return MruPersistedState(
                mruEntries = normalizeMruEntries(mruEntries),
                pinnedApps = pinnedApps,
                pinnedSetBinding = pinnedSetBinding,
                blacklistedPackages = java.util.Set.copyOf(normalizedBlacklist),
                edgeExclusions = java.util.Map.copyOf(normalizedExclusions),
            )
        }
    }
}

sealed interface MruMutationResult {
    data object Committed : MruMutationResult
    data class ValidationRejected(val reason: String) : MruMutationResult
    data class PersistenceFailed(val reason: String) : MruMutationResult
}

class MruRuntimeSnapshot private constructor(
    val isHydrated: Boolean,
    val isPersistenceDegraded: Boolean,
    val currentExternalForegroundPackage: String?,
    val quickSwitchTarget: SwitcherItemModel?,
    val mruHistory: List<MruEntry>,
    val pinnedApps: PinnedAppsConfig,
    val pinnedSetBinding: PinnedSetBinding,
    val blacklistedPackages: Set<String>,
    val edgeExclusions: Map<String, EdgeExclusionMode>,
    val installedLaunchableCount: Int,
    val usageStatsPermission: UsageStatsPermissionState,
    val lastBootstrapMergedCount: Int,
    val leftSwitcherItems: List<SwitcherItemModel>,
    val rightSwitcherItems: List<SwitcherItemModel>,
    val launchableApps: List<LaunchableAppInfo>,
) {
    fun itemsForEdge(edge: EdgeSide): List<SwitcherItemModel> =
        if (edge == EdgeSide.LEFT) leftSwitcherItems else rightSwitcherItems

    fun copy(
        isHydrated: Boolean = this.isHydrated,
        isPersistenceDegraded: Boolean = this.isPersistenceDegraded,
        currentExternalForegroundPackage: String? = this.currentExternalForegroundPackage,
        quickSwitchTarget: SwitcherItemModel? = this.quickSwitchTarget,
        mruHistory: List<MruEntry> = this.mruHistory,
        pinnedApps: PinnedAppsConfig = this.pinnedApps,
        pinnedSetBinding: PinnedSetBinding = this.pinnedSetBinding,
        blacklistedPackages: Set<String> = this.blacklistedPackages,
        edgeExclusions: Map<String, EdgeExclusionMode> = this.edgeExclusions,
        installedLaunchableCount: Int = this.installedLaunchableCount,
        usageStatsPermission: UsageStatsPermissionState = this.usageStatsPermission,
        lastBootstrapMergedCount: Int = this.lastBootstrapMergedCount,
        leftSwitcherItems: List<SwitcherItemModel> = this.leftSwitcherItems,
        rightSwitcherItems: List<SwitcherItemModel> = this.rightSwitcherItems,
        launchableApps: List<LaunchableAppInfo> = this.launchableApps,
    ): MruRuntimeSnapshot = invoke(
        isHydrated = isHydrated,
        isPersistenceDegraded = isPersistenceDegraded,
        currentExternalForegroundPackage = currentExternalForegroundPackage,
        quickSwitchTarget = quickSwitchTarget,
        mruHistory = mruHistory,
        pinnedApps = pinnedApps,
        pinnedSetBinding = pinnedSetBinding,
        blacklistedPackages = blacklistedPackages,
        edgeExclusions = edgeExclusions,
        installedLaunchableCount = installedLaunchableCount,
        usageStatsPermission = usageStatsPermission,
        lastBootstrapMergedCount = lastBootstrapMergedCount,
        leftSwitcherItems = leftSwitcherItems,
        rightSwitcherItems = rightSwitcherItems,
        launchableApps = launchableApps,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MruRuntimeSnapshot) return false
        return isHydrated == other.isHydrated &&
            isPersistenceDegraded == other.isPersistenceDegraded &&
            currentExternalForegroundPackage == other.currentExternalForegroundPackage &&
            quickSwitchTarget == other.quickSwitchTarget &&
            mruHistory == other.mruHistory &&
            pinnedApps == other.pinnedApps &&
            pinnedSetBinding == other.pinnedSetBinding &&
            blacklistedPackages == other.blacklistedPackages &&
            edgeExclusions == other.edgeExclusions &&
            installedLaunchableCount == other.installedLaunchableCount &&
            usageStatsPermission == other.usageStatsPermission &&
            lastBootstrapMergedCount == other.lastBootstrapMergedCount &&
            leftSwitcherItems == other.leftSwitcherItems &&
            rightSwitcherItems == other.rightSwitcherItems &&
            launchableApps == other.launchableApps
    }

    override fun hashCode(): Int {
        var result = isHydrated.hashCode()
        result = 31 * result + isPersistenceDegraded.hashCode()
        result = 31 * result + (currentExternalForegroundPackage?.hashCode() ?: 0)
        result = 31 * result + (quickSwitchTarget?.hashCode() ?: 0)
        result = 31 * result + mruHistory.hashCode()
        result = 31 * result + pinnedApps.hashCode()
        result = 31 * result + pinnedSetBinding.hashCode()
        result = 31 * result + blacklistedPackages.hashCode()
        result = 31 * result + edgeExclusions.hashCode()
        result = 31 * result + installedLaunchableCount
        result = 31 * result + usageStatsPermission.hashCode()
        result = 31 * result + lastBootstrapMergedCount
        result = 31 * result + leftSwitcherItems.hashCode()
        result = 31 * result + rightSwitcherItems.hashCode()
        result = 31 * result + launchableApps.hashCode()
        return result
    }

    override fun toString(): String =
        "MruRuntimeSnapshot(isHydrated=$isHydrated, isPersistenceDegraded=$isPersistenceDegraded, " +
            "currentExternalForegroundPackage=$currentExternalForegroundPackage, " +
            "quickSwitchTarget=$quickSwitchTarget, mruHistory=$mruHistory, pinnedApps=$pinnedApps, " +
            "pinnedSetBinding=$pinnedSetBinding, blacklistedPackages=$blacklistedPackages, " +
            "edgeExclusions=$edgeExclusions, installedLaunchableCount=$installedLaunchableCount, " +
            "usageStatsPermission=$usageStatsPermission, " +
            "lastBootstrapMergedCount=$lastBootstrapMergedCount, " +
            "leftSwitcherItems=$leftSwitcherItems, rightSwitcherItems=$rightSwitcherItems, " +
            "launchableApps=$launchableApps)"

    companion object {
        operator fun invoke(
            isHydrated: Boolean = false,
            isPersistenceDegraded: Boolean = false,
            currentExternalForegroundPackage: String? = null,
            quickSwitchTarget: SwitcherItemModel? = null,
            mruHistory: List<MruEntry> = emptyList(),
            pinnedApps: PinnedAppsConfig = PinnedAppsConfig(),
            pinnedSetBinding: PinnedSetBinding = PinnedSetBinding.SHARED,
            blacklistedPackages: Set<String> = emptySet(),
            edgeExclusions: Map<String, EdgeExclusionMode> = emptyMap(),
            installedLaunchableCount: Int = 0,
            usageStatsPermission: UsageStatsPermissionState = UsageStatsPermissionState.UNAVAILABLE,
            lastBootstrapMergedCount: Int = 0,
            leftSwitcherItems: List<SwitcherItemModel> = emptyList(),
            rightSwitcherItems: List<SwitcherItemModel> = emptyList(),
            launchableApps: List<LaunchableAppInfo> = emptyList(),
        ): MruRuntimeSnapshot = MruRuntimeSnapshot(
            isHydrated = isHydrated,
            isPersistenceDegraded = isPersistenceDegraded,
            currentExternalForegroundPackage = currentExternalForegroundPackage,
            quickSwitchTarget = quickSwitchTarget,
            mruHistory = java.util.List.copyOf(mruHistory),
            pinnedApps = pinnedApps,
            pinnedSetBinding = pinnedSetBinding,
            blacklistedPackages = java.util.Set.copyOf(blacklistedPackages),
            edgeExclusions = java.util.Map.copyOf(edgeExclusions),
            installedLaunchableCount = installedLaunchableCount,
            usageStatsPermission = usageStatsPermission,
            lastBootstrapMergedCount = lastBootstrapMergedCount,
            leftSwitcherItems = java.util.List.copyOf(leftSwitcherItems),
            rightSwitcherItems = java.util.List.copyOf(rightSwitcherItems),
            launchableApps = java.util.List.copyOf(launchableApps),
        )
    }
}

sealed interface MruRuntimeCommand {
    data class PerformGlobalAction(val action: SystemGlobalAction) : MruRuntimeCommand
    data object QuickSwitchPrevious : MruRuntimeCommand
    data class SwitchToPackage(val packageName: String) : MruRuntimeCommand
    data class LaunchAdjacentPackage(
        val packageName: String,
        val requestSplitScreenFirst: Boolean = false,
    ) : MruRuntimeCommand
    data object RefreshBootstrap : MruRuntimeCommand
}
