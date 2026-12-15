package com.switchr.app.privileged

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

class RunningTasksSnapshot private constructor(
    val runningPackages: Set<String>,
    val taskIdsByPackage: Map<String, Int>,
    val topTaskPackage: String?,
    val capturedAtUptimeMs: Long,
    val isTopTaskVisible: Boolean,
) {
    init {
        require(capturedAtUptimeMs >= 0L) {
            "capturedAtUptimeMs ($capturedAtUptimeMs) must be >= 0"
        }
        for ((pkg, tid) in taskIdsByPackage) {
            require(pkg.isNotBlank()) { "taskIdsByPackage key must not be blank" }
            require(tid >= 0) { "taskId ($tid) for '$pkg' must be >= 0" }
        }
    }

    fun copy(
        runningPackages: Set<String> = this.runningPackages,
        taskIdsByPackage: Map<String, Int> = this.taskIdsByPackage,
        topTaskPackage: String? = this.topTaskPackage,
        capturedAtUptimeMs: Long = this.capturedAtUptimeMs,
        isTopTaskVisible: Boolean =
            if (topTaskPackage != null && this.topTaskPackage == null) true else this.isTopTaskVisible,
    ): RunningTasksSnapshot = invoke(
        runningPackages = runningPackages,
        taskIdsByPackage = taskIdsByPackage,
        topTaskPackage = topTaskPackage,
        capturedAtUptimeMs = capturedAtUptimeMs,
        isTopTaskVisible = isTopTaskVisible,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RunningTasksSnapshot) return false
        return runningPackages == other.runningPackages &&
            taskIdsByPackage == other.taskIdsByPackage &&
            topTaskPackage == other.topTaskPackage &&
            capturedAtUptimeMs == other.capturedAtUptimeMs &&
            isTopTaskVisible == other.isTopTaskVisible
    }

    override fun hashCode(): Int {
        var result = runningPackages.hashCode()
        result = 31 * result + taskIdsByPackage.hashCode()
        result = 31 * result + (topTaskPackage?.hashCode() ?: 0)
        result = 31 * result + capturedAtUptimeMs.hashCode()
        result = 31 * result + isTopTaskVisible.hashCode()
        return result
    }

    override fun toString(): String =
        "RunningTasksSnapshot(runningPackages=$runningPackages, taskIdsByPackage=$taskIdsByPackage, " +
            "topTaskPackage=$topTaskPackage, capturedAtUptimeMs=$capturedAtUptimeMs, " +
            "isTopTaskVisible=$isTopTaskVisible)"

    companion object {
        operator fun invoke(
            runningPackages: Set<String> = emptySet(),
            taskIdsByPackage: Map<String, Int> = emptyMap(),
            topTaskPackage: String? = null,
            capturedAtUptimeMs: Long = 0L,
            isTopTaskVisible: Boolean = topTaskPackage?.trim()?.isNotEmpty() == true,
        ): RunningTasksSnapshot {
            val normalizedPkgs = LinkedHashSet<String>(runningPackages.size)
            for (raw in runningPackages) {
                val t = raw.trim()
                if (t.isNotEmpty()) normalizedPkgs.add(t)
            }
            val normalizedTasks = LinkedHashMap<String, Int>(taskIdsByPackage.size)
            for ((rawPkg, tid) in taskIdsByPackage) {
                val t = rawPkg.trim()
                require(t.isNotEmpty()) { "taskIdsByPackage key must not be blank" }
                require(tid >= 0) { "taskId ($tid) must be >= 0" }
                normalizedTasks[t] = tid
            }
            val normalizedTop = topTaskPackage?.trim()?.takeIf { it.isNotEmpty() }
            val effectiveTopVisible = normalizedTop != null && isTopTaskVisible
            return RunningTasksSnapshot(
                runningPackages = java.util.Set.copyOf(normalizedPkgs),
                taskIdsByPackage = java.util.Map.copyOf(normalizedTasks),
                topTaskPackage = normalizedTop,
                capturedAtUptimeMs = capturedAtUptimeMs,
                isTopTaskVisible = effectiveTopVisible,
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
) {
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

/**
 * Abstraction separating standard Android package launching from optional Shizuku capabilities (4A-4C).
 */
interface PrivilegedController {
    val capabilityState: PrivilegedCapabilityState
    val isForceCloseSupported: Boolean

    fun launchApp(packageName: String): LaunchAppResult

    fun launchApp(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
    ): LaunchAppResult = launchApp(packageName)

    fun launchAppAdjacent(packageName: String): LaunchAppResult

    fun launchAppAdjacent(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
    ): LaunchAppResult = launchAppAdjacent(packageName)

    fun notifyForegroundIsHome(isHome: Boolean, uptimeMs: Long) {}

    fun notifyGlobalHomeDispatched(uptimeMs: Long) {}

    fun queryRunningPackages(): Set<String>

    fun queryRunningTasksSnapshot(): RunningTasksSnapshot =
        RunningTasksSnapshot(runningPackages = queryRunningPackages())

    fun invalidateRunningTasksCache() {}

    fun closeApp(packageName: String, taskId: Int? = null): CloseAppResult

    fun querySystemBackGestureState(): SystemBackGestureState = SystemBackGestureState()

    fun setSystemBackSuppression(target: SystemBackSuppressionTarget): SystemBackMutationResult =
        SystemBackMutationResult.UnsupportedInStandardMode

    fun restoreSystemBackGesture(): SystemBackMutationResult =
        setSystemBackSuppression(SystemBackSuppressionTarget.NONE)
}
