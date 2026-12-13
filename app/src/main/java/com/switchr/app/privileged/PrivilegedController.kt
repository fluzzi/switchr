package com.switchr.app.privileged

sealed interface PrivilegedCapabilityState {
    data object StandardOnly : PrivilegedCapabilityState
    data object ShizukuReady : PrivilegedCapabilityState
    data class Degraded(val reason: String) : PrivilegedCapabilityState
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

    fun launchAppAdjacent(packageName: String): LaunchAppResult

    fun queryRunningPackages(): Set<String>

    fun closeApp(packageName: String, taskId: Int? = null): CloseAppResult
}
