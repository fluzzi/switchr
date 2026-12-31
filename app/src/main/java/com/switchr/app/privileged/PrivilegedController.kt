package com.switchr.app.privileged

import com.switchr.app.model.AppProfileKey
import java.util.Collections

sealed interface PrivilegedCapabilityState {
    data object StandardOnly : PrivilegedCapabilityState
    data object ShizukuReady : PrivilegedCapabilityState
    data class Degraded(val reason: String) : PrivilegedCapabilityState
}

enum class ShizukuBackendKind {
    NONE,
    BINDER,
    SHELL_FALLBACK,
}

enum class ShizukuPermissionStatus {
    NOT_INSTALLED,
    BINDER_NOT_RUNNING,
    PERMISSION_REQUIRED,
    GRANTED,
}

enum class PrivilegedOpClass {
    LAUNCH,
    RUNNING_TASKS,
    FORCE_STOP,
    REMOVE_TASK,
    SPLIT_STAGE,
    SYSTEM_BACK_SHELL,
}

/**
 * Pure JVM seam for direct `Settings.Secure` access using permanent `WRITE_SECURE_SETTINGS`.
 * Implementations must enforce [ShizukuController.requireAllowedSecureSettingKey] fail-closed.
 */
interface SecureSettingsPort {
    fun isWriteSecureSettingsGranted(): Boolean

    fun getSecureString(key: String): String?

    fun putSecureString(key: String, value: String): Boolean

    fun deleteSecureSetting(key: String): Boolean
}

sealed interface WriteSecureSettingsGrantResult {
    data object Granted : WriteSecureSettingsGrantResult
    data object AlreadyGranted : WriteSecureSettingsGrantResult
    data object ShizukuNotReady : WriteSecureSettingsGrantResult
    data class FailedSafe(val reason: String) : WriteSecureSettingsGrantResult
}

class RunningTasksSnapshot private constructor(
    val runningPackages: Set<String>,
    val taskIdsByPackage: Map<String, Int>,
    val topTaskPackage: String?,
    val capturedAtUptimeMs: Long,
    val isTopTaskVisible: Boolean,
    val runningApps: Set<AppProfileKey>,
    val taskIdsByApp: Map<AppProfileKey, Int>,
    val topTaskUserId: Int,
    val topTaskIsWebApkHost: Boolean,
    val visibleApps: Set<AppProfileKey>,
    val topTaskIsHostedStub: Boolean,
    val topTaskIsExplicitHostOwn: Boolean,
    val isAuthoritative: Boolean,
) {
    val topTaskApp: AppProfileKey? =
        topTaskPackage?.let { AppProfileKey(it, topTaskUserId) }

    init {
        require(capturedAtUptimeMs >= 0L) {
            "capturedAtUptimeMs ($capturedAtUptimeMs) must be >= 0"
        }
        require(topTaskUserId >= 0) {
            "topTaskUserId ($topTaskUserId) must be >= 0"
        }
        for ((pkg, tid) in taskIdsByPackage) {
            require(pkg.isNotBlank()) { "taskIdsByPackage key must not be blank" }
            require(tid >= 0) { "taskId ($tid) for '$pkg' must be >= 0" }
        }
        for ((app, tid) in taskIdsByApp) {
            require(tid >= 0) { "taskId ($tid) for '${app.toDiagnosticToken()}' must be >= 0" }
        }
    }

    fun copy(
        runningPackages: Set<String> = this.runningPackages,
        taskIdsByPackage: Map<String, Int> = this.taskIdsByPackage,
        topTaskPackage: String? = this.topTaskPackage,
        capturedAtUptimeMs: Long = this.capturedAtUptimeMs,
        isTopTaskVisible: Boolean =
            if (topTaskPackage != null && this.topTaskPackage == null) true else this.isTopTaskVisible,
        runningApps: Set<AppProfileKey> = this.runningApps,
        taskIdsByApp: Map<AppProfileKey, Int> = this.taskIdsByApp,
        topTaskUserId: Int = this.topTaskUserId,
        topTaskIsWebApkHost: Boolean = this.topTaskIsWebApkHost,
        visibleApps: Set<AppProfileKey> =
            if (
                topTaskPackage != this.topTaskPackage ||
                topTaskUserId != this.topTaskUserId ||
                isTopTaskVisible != this.isTopTaskVisible
            ) {
                defaultVisibleApps(
                    topTaskPackage = topTaskPackage,
                    topTaskUserId = topTaskUserId,
                    isTopTaskVisible = isTopTaskVisible,
                )
            } else {
                this.visibleApps
            },
        topTaskIsHostedStub: Boolean = this.topTaskIsHostedStub,
        topTaskIsExplicitHostOwn: Boolean = this.topTaskIsExplicitHostOwn,
        isAuthoritative: Boolean = this.isAuthoritative,
    ): RunningTasksSnapshot {
        val nextRunningApps = if (runningApps == this.runningApps && runningPackages != this.runningPackages) {
            runningPackages.mapNotNullTo(LinkedHashSet()) { raw ->
                val t = raw.trim()
                if (t.isNotEmpty() && !t.contains('@') && t.none(Char::isWhitespace)) {
                    AppProfileKey(t, AppProfileKey.PERSONAL_USER_ID)
                } else {
                    null
                }
            }
        } else {
            runningApps
        }
        val nextTaskIdsByApp = if (taskIdsByApp == this.taskIdsByApp && taskIdsByPackage != this.taskIdsByPackage) {
            buildMap {
                for ((rawPkg, tid) in taskIdsByPackage) {
                    val t = rawPkg.trim()
                    if (t.isNotEmpty() && !t.contains('@') && t.none(Char::isWhitespace) && tid >= 0) {
                        put(AppProfileKey(t, AppProfileKey.PERSONAL_USER_ID), tid)
                    }
                }
            }
        } else {
            taskIdsByApp
        }
        return invoke(
            runningPackages = if (runningApps != this.runningApps && runningPackages == this.runningPackages) emptySet() else runningPackages,
            taskIdsByPackage = if (taskIdsByApp != this.taskIdsByApp && taskIdsByPackage == this.taskIdsByPackage) emptyMap() else taskIdsByPackage,
            topTaskPackage = topTaskPackage,
            capturedAtUptimeMs = capturedAtUptimeMs,
            isTopTaskVisible = isTopTaskVisible,
            runningApps = nextRunningApps,
            taskIdsByApp = nextTaskIdsByApp,
            topTaskUserId = topTaskUserId,
            topTaskIsWebApkHost = topTaskIsWebApkHost,
            visibleApps = visibleApps,
            topTaskIsHostedStub = topTaskIsHostedStub,
            topTaskIsExplicitHostOwn = topTaskIsExplicitHostOwn,
            isAuthoritative = isAuthoritative,
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RunningTasksSnapshot) return false
        return runningPackages == other.runningPackages &&
            taskIdsByPackage == other.taskIdsByPackage &&
            topTaskPackage == other.topTaskPackage &&
            capturedAtUptimeMs == other.capturedAtUptimeMs &&
            isTopTaskVisible == other.isTopTaskVisible &&
            runningApps == other.runningApps &&
            taskIdsByApp == other.taskIdsByApp &&
            topTaskUserId == other.topTaskUserId &&
            topTaskIsWebApkHost == other.topTaskIsWebApkHost &&
            visibleApps == other.visibleApps &&
            topTaskIsHostedStub == other.topTaskIsHostedStub &&
            topTaskIsExplicitHostOwn == other.topTaskIsExplicitHostOwn &&
            isAuthoritative == other.isAuthoritative
    }

    override fun hashCode(): Int {
        var result = runningPackages.hashCode()
        result = 31 * result + taskIdsByPackage.hashCode()
        result = 31 * result + (topTaskPackage?.hashCode() ?: 0)
        result = 31 * result + capturedAtUptimeMs.hashCode()
        result = 31 * result + isTopTaskVisible.hashCode()
        result = 31 * result + runningApps.hashCode()
        result = 31 * result + taskIdsByApp.hashCode()
        result = 31 * result + topTaskUserId
        result = 31 * result + topTaskIsWebApkHost.hashCode()
        result = 31 * result + visibleApps.hashCode()
        result = 31 * result + topTaskIsHostedStub.hashCode()
        result = 31 * result + topTaskIsExplicitHostOwn.hashCode()
        result = 31 * result + isAuthoritative.hashCode()
        return result
    }

    override fun toString(): String =
        "RunningTasksSnapshot(runningPackages=$runningPackages, taskIdsByPackage=$taskIdsByPackage, " +
            "topTaskPackage=$topTaskPackage, topTaskUserId=$topTaskUserId, " +
            "topTaskIsWebApkHost=$topTaskIsWebApkHost, topTaskIsHostedStub=$topTaskIsHostedStub, " +
            "topTaskIsExplicitHostOwn=$topTaskIsExplicitHostOwn, " +
            "capturedAtUptimeMs=$capturedAtUptimeMs, " +
            "isTopTaskVisible=$isTopTaskVisible, runningApps=$runningApps, taskIdsByApp=$taskIdsByApp, " +
            "visibleApps=$visibleApps, isAuthoritative=$isAuthoritative)"

    companion object {
        private fun defaultVisibleApps(
            topTaskPackage: String?,
            topTaskUserId: Int,
            isTopTaskVisible: Boolean,
        ): Set<AppProfileKey> = if (
            isTopTaskVisible &&
            !topTaskPackage.isNullOrBlank() &&
            topTaskUserId >= 0 &&
            !topTaskPackage.contains('@') &&
            topTaskPackage.trim().none(Char::isWhitespace)
        ) {
            Collections.unmodifiableSet(
                LinkedHashSet(listOf(AppProfileKey(topTaskPackage.trim(), topTaskUserId))),
            )
        } else {
            emptySet()
        }

        operator fun invoke(
            runningPackages: Set<String> = emptySet(),
            taskIdsByPackage: Map<String, Int> = emptyMap(),
            topTaskPackage: String? = null,
            capturedAtUptimeMs: Long = 0L,
            isTopTaskVisible: Boolean = topTaskPackage?.trim()?.isNotEmpty() == true,
            runningApps: Set<AppProfileKey> = emptySet(),
            taskIdsByApp: Map<AppProfileKey, Int> = emptyMap(),
            topTaskUserId: Int = AppProfileKey.PERSONAL_USER_ID,
            topTaskIsWebApkHost: Boolean = false,
            visibleApps: Set<AppProfileKey> = defaultVisibleApps(
                topTaskPackage = topTaskPackage,
                topTaskUserId = topTaskUserId,
                isTopTaskVisible = isTopTaskVisible,
            ),
            topTaskIsHostedStub: Boolean = false,
            topTaskIsExplicitHostOwn: Boolean = false,
            isAuthoritative: Boolean = true,
        ): RunningTasksSnapshot {
            require(topTaskUserId >= 0) { "topTaskUserId ($topTaskUserId) must be >= 0" }
            val normalizedPkgs = LinkedHashSet<String>(runningPackages.size + runningApps.size)
            val normalizedApps = LinkedHashSet<AppProfileKey>(runningApps.size + runningPackages.size)
            for (raw in runningPackages) {
                val t = raw.trim()
                if (t.isNotEmpty()) {
                    normalizedPkgs.add(t)
                    if (!t.contains('@') && t.none(Char::isWhitespace)) {
                        normalizedApps.add(AppProfileKey(t, AppProfileKey.PERSONAL_USER_ID))
                    }
                }
            }
            for (app in runningApps) {
                normalizedApps.add(app)
                normalizedPkgs.add(app.packageName)
            }

            val normalizedTasks = LinkedHashMap<String, Int>(taskIdsByPackage.size + taskIdsByApp.size)
            val normalizedAppTasks = LinkedHashMap<AppProfileKey, Int>(taskIdsByApp.size + taskIdsByPackage.size)
            for ((rawPkg, tid) in taskIdsByPackage) {
                val t = rawPkg.trim()
                require(t.isNotEmpty()) { "taskIdsByPackage key must not be blank" }
                require(tid >= 0) { "taskId ($tid) must be >= 0" }
                normalizedTasks[t] = tid
                if (!t.contains('@') && t.none(Char::isWhitespace)) {
                    normalizedAppTasks[AppProfileKey(t, AppProfileKey.PERSONAL_USER_ID)] = tid
                }
            }
            for ((app, tid) in taskIdsByApp) {
                require(tid >= 0) { "taskId ($tid) must be >= 0" }
                normalizedAppTasks[app] = tid
                if (app.userId == AppProfileKey.PERSONAL_USER_ID || app.packageName !in normalizedTasks) {
                    normalizedTasks[app.packageName] = tid
                }
            }
            val normalizedTop = topTaskPackage?.trim()?.takeIf { it.isNotEmpty() }
            val effectiveTopVisible = normalizedTop != null && isTopTaskVisible
            val effectiveTopUid = if (normalizedTop != null) topTaskUserId else AppProfileKey.PERSONAL_USER_ID
            val normalizedVisibleApps = if (visibleApps.isEmpty()) {
                emptySet()
            } else {
                Collections.unmodifiableSet(LinkedHashSet(visibleApps))
            }
            return RunningTasksSnapshot(
                runningPackages = java.util.Set.copyOf(normalizedPkgs),
                taskIdsByPackage = java.util.Map.copyOf(normalizedTasks),
                topTaskPackage = normalizedTop,
                capturedAtUptimeMs = capturedAtUptimeMs,
                isTopTaskVisible = effectiveTopVisible,
                runningApps = java.util.Set.copyOf(normalizedApps),
                taskIdsByApp = java.util.Map.copyOf(normalizedAppTasks),
                topTaskUserId = effectiveTopUid,
                topTaskIsWebApkHost = normalizedTop != null && topTaskIsWebApkHost,
                visibleApps = normalizedVisibleApps,
                topTaskIsHostedStub = normalizedTop != null && topTaskIsHostedStub,
                topTaskIsExplicitHostOwn = normalizedTop != null && topTaskIsExplicitHostOwn && !topTaskIsHostedStub,
                isAuthoritative = isAuthoritative,
            )
        }
    }
}

enum class AppLaunchTransitionMode {
    SYSTEM_DEFAULT,
    INSTANT_NONE,
    ;

    companion object {
        fun fromStorageName(raw: String?): AppLaunchTransitionMode {
            val token = raw?.trim().orEmpty()
            return entries.firstOrNull { it.name == token } ?: SYSTEM_DEFAULT
        }
    }
}

enum class SystemBackSuppressionTarget {
    NONE,
    LEFT_ONLY,
    RIGHT_ONLY,
    BOTH_EDGES,
}

data class SystemBackGestureState(
    val leftScaleRaw: String? = null,
    val rightScaleRaw: String? = null,
    val isLeftDisabled: Boolean = false,
    val isRightDisabled: Boolean = false,
    val isKnown: Boolean = false,
    val lastError: String? = null,
) {
    val activeSuppressionTarget: SystemBackSuppressionTarget
        get() = when {
            isLeftDisabled && isRightDisabled -> SystemBackSuppressionTarget.BOTH_EDGES
            isLeftDisabled -> SystemBackSuppressionTarget.LEFT_ONLY
            isRightDisabled -> SystemBackSuppressionTarget.RIGHT_ONLY
            else -> SystemBackSuppressionTarget.NONE
        }

    val hasAnyEdgeDisabled: Boolean
        get() = isLeftDisabled || isRightDisabled
}

sealed interface SystemBackMutationResult {
    data class Applied(val state: SystemBackGestureState) : SystemBackMutationResult
    data object UnsupportedInStandardMode : SystemBackMutationResult
    data class FailedSafe(
        val reason: String,
        val state: SystemBackGestureState? = null,
    ) : SystemBackMutationResult
}

data class ShizukuDiagnosticsSnapshot(
    val isHydrated: Boolean = false,
    val isPersistenceDegraded: Boolean = false,
    val shizukuEnabled: Boolean = false,
    val isManagerInstalled: Boolean = false,
    val isBinderAlive: Boolean = false,
    val permissionStatus: ShizukuPermissionStatus = ShizukuPermissionStatus.NOT_INSTALLED,
    val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.StandardOnly,
    val activeBackend: ShizukuBackendKind = ShizukuBackendKind.NONE,
    val isCircuitBreakerOpen: Boolean = false,
    val circuitTripReason: String? = null,
    val circuitTripCount: Int = 0,
    val cachedRunningAppCount: Int = 0,
    val removeTaskSupported: Boolean = true,
    val systemBackState: SystemBackGestureState = SystemBackGestureState(),
    val isWriteSecureSettingsGranted: Boolean = false,
) {
    val isSystemBackControlAvailable: Boolean
        get() = isWriteSecureSettingsGranted || capabilityState is PrivilegedCapabilityState.ShizukuReady

    init {
        require(circuitTripCount >= 0) { "circuitTripCount ($circuitTripCount) must be >= 0" }
        require(cachedRunningAppCount >= 0) { "cachedRunningAppCount ($cachedRunningAppCount) must be >= 0" }
    }
}

data class PrivilegedConfig(
    val shizukuEnabled: Boolean = false,
)

sealed interface PrivilegedConfigMutationResult {
    data object Committed : PrivilegedConfigMutationResult
    data class PersistenceFailed(val reason: String) : PrivilegedConfigMutationResult
}

sealed interface LaunchAppResult {
    data class Launched(val usedPrivilegedBypass: Boolean) : LaunchAppResult
    data class NotFound(val packageName: String) : LaunchAppResult
    data class FailedSafe(val packageName: String, val reason: String) : LaunchAppResult
}

sealed interface CloseAppResult {
    data class Closed(val removedFromRecents: Boolean) : CloseAppResult
    data class UnsupportedInStandardMode(val packageName: String) : CloseAppResult
    data class FailedSafe(val packageName: String, val reason: String) : CloseAppResult
}

data class AppPairPrivilegedLaunchResult(
    val primaryResult: LaunchAppResult,
    val secondaryResult: LaunchAppResult,
    val splitConfirmed: Boolean,
)

data class SingleAppPrivilegedSplitResult(
    val targetResult: LaunchAppResult,
    val splitConfirmed: Boolean,
)

/**
 * Abstraction separating standard Android package launching from optional Shizuku capabilities (4A-4C).
 */
interface PrivilegedController {
    val capabilityState: PrivilegedCapabilityState
    val isForceCloseSupported: Boolean
    val isWriteSecureSettingsGranted: Boolean
        get() = false
    val isSystemBackControlAvailable: Boolean
        get() = isWriteSecureSettingsGranted || capabilityState is PrivilegedCapabilityState.ShizukuReady

    fun grantWriteSecureSettingsViaShizuku(): WriteSecureSettingsGrantResult =
        WriteSecureSettingsGrantResult.ShizukuNotReady

    fun tryLaunchAppPairPrivileged(
        primaryPackageName: String,
        primaryActivityName: String? = null,
        primaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        secondaryPackageName: String,
        secondaryActivityName: String? = null,
        secondaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        transitionMode: AppLaunchTransitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
    ): AppPairPrivilegedLaunchResult? = null

    fun tryLaunchSingleAppSplitScreenPrivileged(
        targetPackageName: String,
        targetActivityName: String? = null,
        targetUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        originPackageName: String? = null,
        originUserId: Int = AppProfileKey.PERSONAL_USER_ID,
        transitionMode: AppLaunchTransitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
    ): SingleAppPrivilegedSplitResult? = null

    fun launchApp(packageName: String): LaunchAppResult

    fun launchApp(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
    ): LaunchAppResult = launchApp(packageName)

    fun launchApp(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
        userId: Int,
        activityName: String? = null,
    ): LaunchAppResult = launchApp(packageName, transitionMode)

    fun launchAppAdjacent(packageName: String): LaunchAppResult

    fun launchAppAdjacent(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
    ): LaunchAppResult = launchAppAdjacent(packageName)

    fun launchAppAdjacent(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
        userId: Int,
        activityName: String? = null,
    ): LaunchAppResult = launchAppAdjacent(packageName, transitionMode)

    fun notifyForegroundIsHome(isHome: Boolean, uptimeMs: Long) {}

    fun notifyGlobalHomeDispatched(uptimeMs: Long) {}

    fun queryRunningPackages(): Set<String>

    fun queryRunningTasksSnapshot(): RunningTasksSnapshot =
        RunningTasksSnapshot(runningPackages = queryRunningPackages())

    fun invalidateRunningTasksCache() {}

    fun closeApp(packageName: String, taskId: Int? = null): CloseAppResult

    fun closeApp(
        packageName: String,
        taskId: Int? = null,
        userId: Int,
    ): CloseAppResult = closeApp(packageName, taskId)

    fun querySystemBackGestureState(): SystemBackGestureState = SystemBackGestureState()

    fun setSystemBackSuppression(target: SystemBackSuppressionTarget): SystemBackMutationResult =
        SystemBackMutationResult.UnsupportedInStandardMode

    fun restoreSystemBackGesture(): SystemBackMutationResult =
        setSystemBackSuppression(SystemBackSuppressionTarget.NONE)
}
