package com.switchr.app.mru

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.WebApkIdentityResolver
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.ObservedWindow
import com.switchr.app.trigger.PinnedSetBinding
import com.switchr.app.trigger.PinnedSetSlot

const val MAX_MRU_HISTORY_SIZE: Int = 32

data class LaunchableAppInfo(
    val packageName: String,
    val activityName: String? = null,
    val label: String,
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
    val isWorkProfile: Boolean = false,
) {
    init {
        require(packageName.isNotBlank() && packageName == packageName.trim() && !packageName.contains('@')) {
            "packageName must be non-blank, trimmed, and without '@': '$packageName'"
        }
        require(label.isNotBlank()) { "label must not be blank" }
        require(activityName == null || (activityName.isNotBlank() && activityName == activityName.trim())) {
            "activityName must be null or non-blank and trimmed"
        }
        require(userId >= 0) { "userId must be >= 0" }
    }

    val profileKey: AppProfileKey = AppProfileKey(packageName, userId)
}

class CatalogSnapshot private constructor(
    val appsByKey: Map<AppProfileKey, LaunchableAppInfo>,
    val appsByPackage: Map<String, LaunchableAppInfo>,
    val isAuthoritative: Boolean,
) {
    fun find(key: AppProfileKey): LaunchableAppInfo? = appsByKey[key]

    fun find(packageName: String, userId: Int = AppProfileKey.PERSONAL_USER_ID): LaunchableAppInfo? {
        if (userId < 0 || packageName.isBlank() || packageName != packageName.trim() || packageName.contains('@')) {
            return null
        }
        if (packageName.any { it.isWhitespace() }) return null
        return appsByKey[AppProfileKey(packageName, userId)]
    }

    fun profilesForPackage(packageName: String): List<LaunchableAppInfo> {
        if (packageName.isBlank()) return emptyList()
        val matches = appsByKey.values.filter { it.packageName == packageName }
        return if (matches.size <= 1) matches else java.util.List.copyOf(matches)
    }

    fun findUniqueForPackageOrNull(packageName: String): LaunchableAppInfo? {
        var found: LaunchableAppInfo? = null
        for (info in appsByKey.values) {
            if (info.packageName == packageName) {
                if (found != null) return null
                found = info
            }
        }
        return found
    }

    fun uniqueInstalledWebApkOrNull(): LaunchableAppInfo? {
        var found: LaunchableAppInfo? = null
        for (info in appsByKey.values) {
            if (WebApkIdentityResolver.isWebApkPackage(info.packageName)) {
                if (found != null) return null
                found = info
            }
        }
        return found
    }

    fun copy(
        appsByPackage: Map<String, LaunchableAppInfo> = this.appsByPackage,
        isAuthoritative: Boolean = this.isAuthoritative,
        appsByKey: Map<AppProfileKey, LaunchableAppInfo> = this.appsByKey,
    ): CatalogSnapshot = when {
        appsByKey != this.appsByKey -> fromKeyedApps(
            appsByKey = appsByKey,
            isAuthoritative = isAuthoritative,
        )
        appsByPackage != this.appsByPackage -> invoke(
            appsByPackage = appsByPackage,
            isAuthoritative = isAuthoritative,
        )
        else -> CatalogSnapshot(
            appsByKey = this.appsByKey,
            appsByPackage = this.appsByPackage,
            isAuthoritative = isAuthoritative,
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CatalogSnapshot) return false
        return appsByKey == other.appsByKey && isAuthoritative == other.isAuthoritative
    }

    override fun hashCode(): Int {
        var result = appsByKey.hashCode()
        result = 31 * result + isAuthoritative.hashCode()
        return result
    }

    override fun toString(): String =
        "CatalogSnapshot(appsByKey=$appsByKey, isAuthoritative=$isAuthoritative)"

    companion object {
        private fun buildDerivedPackageMap(
            byKey: Map<AppProfileKey, LaunchableAppInfo>,
        ): Map<String, LaunchableAppInfo> {
            val byPackage = LinkedHashMap<String, LaunchableAppInfo>(byKey.size)
            for (info in byKey.values) {
                val existing = byPackage[info.packageName]
                if (existing == null ||
                    (existing.userId != AppProfileKey.PERSONAL_USER_ID && info.userId == AppProfileKey.PERSONAL_USER_ID)
                ) {
                    byPackage[info.packageName] = info
                }
            }
            return java.util.Map.copyOf(byPackage)
        }

        fun fromApps(
            apps: Iterable<LaunchableAppInfo>,
            isAuthoritative: Boolean = true,
        ): CatalogSnapshot {
            val byKey = LinkedHashMap<AppProfileKey, LaunchableAppInfo>()
            for (info in apps) {
                byKey[info.profileKey] = info
            }
            val copiedByKey = java.util.Map.copyOf(byKey)
            return CatalogSnapshot(
                appsByKey = copiedByKey,
                appsByPackage = buildDerivedPackageMap(copiedByKey),
                isAuthoritative = isAuthoritative,
            )
        }

        fun fromKeyedApps(
            appsByKey: Map<AppProfileKey, LaunchableAppInfo> = emptyMap(),
            isAuthoritative: Boolean = true,
        ): CatalogSnapshot {
            val normalized = LinkedHashMap<AppProfileKey, LaunchableAppInfo>(appsByKey.size)
            for ((key, info) in appsByKey) {
                require(key == info.profileKey) {
                    "CatalogSnapshot key '$key' must match info.profileKey '${info.profileKey}'"
                }
                normalized[key] = info
            }
            val copiedByKey = java.util.Map.copyOf(normalized)
            return CatalogSnapshot(
                appsByKey = copiedByKey,
                appsByPackage = buildDerivedPackageMap(copiedByKey),
                isAuthoritative = isAuthoritative,
            )
        }

        operator fun invoke(
            appsByPackage: Map<String, LaunchableAppInfo> = emptyMap(),
            isAuthoritative: Boolean = true,
        ): CatalogSnapshot {
            val normalizedByPackage = LinkedHashMap<String, LaunchableAppInfo>(appsByPackage.size)
            val normalizedByKey = LinkedHashMap<AppProfileKey, LaunchableAppInfo>(appsByPackage.size)
            for ((key, info) in appsByPackage) {
                require(key == info.packageName) {
                    "CatalogSnapshot key '$key' must match info.packageName '${info.packageName}'"
                }
                normalizedByPackage[key] = info
                normalizedByKey[info.profileKey] = info
            }
            return CatalogSnapshot(
                appsByKey = java.util.Map.copyOf(normalizedByKey),
                appsByPackage = java.util.Map.copyOf(normalizedByPackage),
                isAuthoritative = isAuthoritative,
            )
        }
    }
}

data class MruEntry(
    val packageName: String,
    val activityName: String? = null,
    val lastActiveEpochMs: Long,
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
) {
    init {
        require(packageName.isNotBlank() && packageName == packageName.trim() && !packageName.contains('@')) {
            "packageName must be non-blank, trimmed, and without '@': '$packageName'"
        }
        require(activityName == null || (activityName.isNotBlank() && activityName == activityName.trim())) {
            "activityName must be null or non-blank and trimmed"
        }
        require(lastActiveEpochMs >= 0L) {
            "lastActiveEpochMs ($lastActiveEpochMs) must be >= 0"
        }
        require(userId >= 0) { "userId must be >= 0" }
    }

    val profileKey: AppProfileKey = AppProfileKey(packageName, userId)
}

data class PinnedItemSpec(
    val packageName: String,
    val secondaryPackageName: String? = null,
    val activityName: String? = null,
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
    val secondaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
) {
    init {
        require(packageName.isNotBlank() && packageName == packageName.trim() && !packageName.contains('@')) {
            "packageName must be non-blank, trimmed, and without '@': '$packageName'"
        }
        require(activityName == null || (activityName.isNotBlank() && activityName == activityName.trim())) {
            "activityName must be null or non-blank and trimmed"
        }
        require(userId >= 0) { "userId must be >= 0" }
        require(secondaryUserId >= 0) { "secondaryUserId must be >= 0" }
        if (secondaryPackageName != null) {
            require(
                secondaryPackageName.isNotBlank() &&
                    secondaryPackageName == secondaryPackageName.trim() &&
                    !secondaryPackageName.contains('@'),
            ) {
                "secondaryPackageName must be non-blank, trimmed, and without '@': '$secondaryPackageName'"
            }
            require(secondaryPackageName != packageName || secondaryUserId != userId) {
                "AppPair secondary app must differ from primary (packageName, userId)"
            }
        } else {
            require(secondaryUserId == AppProfileKey.PERSONAL_USER_ID) {
                "secondaryUserId requires secondaryPackageName"
            }
        }
    }

    val primaryProfileKey: AppProfileKey = AppProfileKey(packageName, userId)

    val secondaryProfileKey: AppProfileKey? =
        secondaryPackageName?.let { AppProfileKey(it, secondaryUserId) }

    val isAppPair: Boolean
        get() = secondaryPackageName != null

    fun referencesPackage(pkg: String): Boolean =
        packageName == pkg || secondaryPackageName == pkg

    fun referencesApp(app: AppProfileKey): Boolean =
        primaryProfileKey == app || secondaryProfileKey == app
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

    fun withoutApps(removedApps: Set<AppProfileKey>): PinnedAppsConfig {
        if (removedApps.isEmpty()) return this
        val filterFn: (PinnedItemSpec) -> Boolean = { spec ->
            spec.primaryProfileKey !in removedApps &&
                (spec.secondaryProfileKey == null || spec.secondaryProfileKey !in removedApps)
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
            val seen = HashSet<Pair<AppProfileKey, AppProfileKey?>>(items.size)
            val unique = ArrayList<PinnedItemSpec>(items.size)
            for (item in items) {
                if (seen.add(item.primaryProfileKey to item.secondaryProfileKey)) {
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

enum class UsageLifecycleEventKind {
    ACTIVITY_RESUMED,
    ACTIVITY_PAUSED,
    ACTIVITY_STOPPED,
}

data class UsageLifecycleEvent(
    val packageName: String,
    val activityName: String? = null,
    val kind: UsageLifecycleEventKind,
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
    val eventUserId: Int,
    val provisionalChainId: Long,
) {
    fun copy(
        eventType: Int = this.eventType,
        eventWindowId: Int = this.eventWindowId,
        eventPackageName: String? = this.eventPackageName,
        eventClassName: String? = this.eventClassName,
        observedWindows: List<ObservedWindow> = this.observedWindows,
        dynamicImePackages: Set<String> = this.dynamicImePackages,
        capturedAtEpochMs: Long = this.capturedAtEpochMs,
        eventUserId: Int = this.eventUserId,
        provisionalChainId: Long = this.provisionalChainId,
    ): WindowStateEventSignal = invoke(
        eventType = eventType,
        eventWindowId = eventWindowId,
        eventPackageName = eventPackageName,
        eventClassName = eventClassName,
        observedWindows = observedWindows,
        dynamicImePackages = dynamicImePackages,
        capturedAtEpochMs = capturedAtEpochMs,
        eventUserId = eventUserId,
        provisionalChainId = provisionalChainId,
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
            capturedAtEpochMs == other.capturedAtEpochMs &&
            eventUserId == other.eventUserId &&
            provisionalChainId == other.provisionalChainId
    }

    override fun hashCode(): Int {
        var result = eventType
        result = 31 * result + eventWindowId
        result = 31 * result + (eventPackageName?.hashCode() ?: 0)
        result = 31 * result + (eventClassName?.hashCode() ?: 0)
        result = 31 * result + observedWindows.hashCode()
        result = 31 * result + dynamicImePackages.hashCode()
        result = 31 * result + capturedAtEpochMs.hashCode()
        result = 31 * result + eventUserId
        result = 31 * result + provisionalChainId.hashCode()
        return result
    }

    override fun toString(): String =
        "WindowStateEventSignal(eventType=$eventType, eventWindowId=$eventWindowId, " +
            "eventPackageName=$eventPackageName, eventClassName=$eventClassName, " +
            "observedWindows=$observedWindows, dynamicImePackages=$dynamicImePackages, " +
            "capturedAtEpochMs=$capturedAtEpochMs, eventUserId=$eventUserId, " +
            "provisionalChainId=$provisionalChainId)"

    companion object {
        operator fun invoke(
            eventType: Int,
            eventWindowId: Int,
            eventPackageName: String?,
            eventClassName: String? = null,
            observedWindows: List<ObservedWindow> = emptyList(),
            dynamicImePackages: Set<String> = emptySet(),
            capturedAtEpochMs: Long,
            eventUserId: Int = AppProfileKey.PERSONAL_USER_ID,
            provisionalChainId: Long = 0L,
        ): WindowStateEventSignal {
            require(eventUserId >= 0) { "eventUserId must be >= 0" }
            require(provisionalChainId >= 0L) { "provisionalChainId must be >= 0" }
            return WindowStateEventSignal(
                eventType = eventType,
                eventWindowId = eventWindowId,
                eventPackageName = eventPackageName,
                eventClassName = eventClassName,
                observedWindows = java.util.List.copyOf(observedWindows),
                dynamicImePackages = java.util.Set.copyOf(dynamicImePackages),
                capturedAtEpochMs = capturedAtEpochMs,
                eventUserId = eventUserId,
                provisionalChainId = provisionalChainId,
            )
        }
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
            val byKey = LinkedHashMap<AppProfileKey, MruEntry>(entries.size)
            for (entry in entries) {
                val existing = byKey[entry.profileKey]
                if (existing == null || entry.lastActiveEpochMs > existing.lastActiveEpochMs) {
                    byKey[entry.profileKey] = entry
                }
            }
            val list = ArrayList<MruEntry>(minOf(MAX_MRU_HISTORY_SIZE, byKey.size))
            for (entry in byKey.values) {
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
            for (rawKey in blacklistedPackages) {
                val canonicalKey = AppProfileKey.fromStorageKeyOrNull(rawKey)?.toStorageKey()
                require(canonicalKey != null && rawKey == rawKey.trim()) {
                    "Blacklisted app key must be a valid storage key: '$rawKey'"
                }
                normalizedBlacklist.add(canonicalKey)
            }
            val normalizedExclusions = LinkedHashMap<String, EdgeExclusionMode>(edgeExclusions.size)
            for ((rawKey, mode) in edgeExclusions) {
                val canonicalKey = AppProfileKey.fromStorageKeyOrNull(rawKey)?.toStorageKey()
                require(canonicalKey != null && rawKey == rawKey.trim()) {
                    "Exclusion app key must be a valid storage key: '$rawKey'"
                }
                if (mode != EdgeExclusionMode.NONE) {
                    normalizedExclusions[canonicalKey] = mode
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
    val currentExternalForegroundUserId: Int,
    val visibleSplitForegroundApps: Set<AppProfileKey>,
) {
    val currentExternalForegroundApp: AppProfileKey? =
        currentExternalForegroundPackage
            ?.let { AppProfileKey(it, currentExternalForegroundUserId) }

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
        currentExternalForegroundUserId: Int = this.currentExternalForegroundUserId,
        visibleSplitForegroundApps: Set<AppProfileKey> = this.visibleSplitForegroundApps,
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
        currentExternalForegroundUserId = currentExternalForegroundUserId,
        visibleSplitForegroundApps = visibleSplitForegroundApps,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MruRuntimeSnapshot) return false
        return isHydrated == other.isHydrated &&
            isPersistenceDegraded == other.isPersistenceDegraded &&
            currentExternalForegroundPackage == other.currentExternalForegroundPackage &&
            currentExternalForegroundUserId == other.currentExternalForegroundUserId &&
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
            launchableApps == other.launchableApps &&
            visibleSplitForegroundApps == other.visibleSplitForegroundApps
    }

    override fun hashCode(): Int {
        var result = isHydrated.hashCode()
        result = 31 * result + isPersistenceDegraded.hashCode()
        result = 31 * result + (currentExternalForegroundPackage?.hashCode() ?: 0)
        result = 31 * result + currentExternalForegroundUserId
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
        result = 31 * result + visibleSplitForegroundApps.hashCode()
        return result
    }

    override fun toString(): String =
        "MruRuntimeSnapshot(isHydrated=$isHydrated, isPersistenceDegraded=$isPersistenceDegraded, " +
            "currentExternalForegroundPackage=$currentExternalForegroundPackage, " +
            "currentExternalForegroundUserId=$currentExternalForegroundUserId, " +
            "quickSwitchTarget=$quickSwitchTarget, mruHistory=$mruHistory, pinnedApps=$pinnedApps, " +
            "pinnedSetBinding=$pinnedSetBinding, blacklistedPackages=$blacklistedPackages, " +
            "edgeExclusions=$edgeExclusions, installedLaunchableCount=$installedLaunchableCount, " +
            "usageStatsPermission=$usageStatsPermission, " +
            "lastBootstrapMergedCount=$lastBootstrapMergedCount, " +
            "leftSwitcherItems=$leftSwitcherItems, rightSwitcherItems=$rightSwitcherItems, " +
            "launchableApps=$launchableApps, visibleSplitForegroundApps=$visibleSplitForegroundApps)"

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
            currentExternalForegroundUserId: Int = AppProfileKey.PERSONAL_USER_ID,
            visibleSplitForegroundApps: Set<AppProfileKey> = emptySet(),
        ): MruRuntimeSnapshot {
            require(currentExternalForegroundUserId >= 0) {
                "currentExternalForegroundUserId must be >= 0"
            }
            val normalizedVisibleSplit = if (visibleSplitForegroundApps.isEmpty()) {
                emptySet()
            } else {
                java.util.Collections.unmodifiableSet(LinkedHashSet(visibleSplitForegroundApps))
            }
            return MruRuntimeSnapshot(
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
                currentExternalForegroundUserId = currentExternalForegroundUserId,
                visibleSplitForegroundApps = normalizedVisibleSplit,
            )
        }
    }
}

sealed interface MruRuntimeCommand {
    data class PerformGlobalAction(val action: SystemGlobalAction) : MruRuntimeCommand
    data object QuickSwitchPrevious : MruRuntimeCommand
    data class SwitchToPackage(
        val packageName: String,
        val userId: Int = AppProfileKey.PERSONAL_USER_ID,
        val activityName: String? = null,
    ) : MruRuntimeCommand
    data class LaunchAdjacentPackage(
        val packageName: String,
        val requestSplitScreenFirst: Boolean = false,
        val userId: Int = AppProfileKey.PERSONAL_USER_ID,
        val activityName: String? = null,
    ) : MruRuntimeCommand
    data class TogglePinFromSlidebar(
        val edge: EdgeSide,
        val packageName: String,
        val userId: Int = AppProfileKey.PERSONAL_USER_ID,
        val activityName: String? = null,
        val secondaryPackageName: String? = null,
        val secondaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    ) : MruRuntimeCommand
    data object RefreshBootstrap : MruRuntimeCommand
}
