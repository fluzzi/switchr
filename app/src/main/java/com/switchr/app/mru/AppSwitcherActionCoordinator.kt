package com.switchr.app.mru

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.privileged.AppLaunchTransitionMode
import com.switchr.app.privileged.AppPairPrivilegedLaunchResult
import com.switchr.app.privileged.CloseAppResult
import com.switchr.app.privileged.LaunchAppResult
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.PrivilegedController

enum class SystemGlobalAction(val frameworkActionId: Int) {
    HOME(2),
    BACK(1),
    RECENTS(3),
    LOCK_SCREEN(8),
    TOGGLE_SPLIT_SCREEN(7),
}

fun interface GlobalActionPerformer {
    fun perform(action: SystemGlobalAction): Boolean
}

sealed interface SystemActionResult {
    data class Performed(val action: SystemGlobalAction) : SystemActionResult
    data class UnsupportedOrRejected(val action: SystemGlobalAction) : SystemActionResult
    data class ServiceDisconnected(val action: SystemGlobalAction) : SystemActionResult
    data class FailedSafe(val action: SystemGlobalAction, val reason: String) : SystemActionResult
}

data class AdjacentLaunchOutcome(
    val splitScreenAttempted: Boolean,
    val splitScreenResult: SystemActionResult?,
    val launchResult: LaunchAppResult,
)

sealed interface QuickSwitchOutcome {
    data class Switched(val target: SwitcherItemModel, val result: LaunchAppResult) : QuickSwitchOutcome
    data object NoRecentTarget : QuickSwitchOutcome
}

enum class SplitScreenDegradationReason {
    NONE,
    SERVICE_DISCONNECTED,
    PRIMARY_LAUNCH_FAILED,
    TOGGLE_SPLIT_REJECTED_FROM_FULLSCREEN,
    ADJACENT_LAUNCH_FAILED,
}

data class SplitScreenLaunchOutcome(
    val primaryResult: LaunchAppResult,
    val secondaryResult: LaunchAppResult?,
    val splitEntryConfirmed: Boolean,
    val usedPrivilegedSplit: Boolean,
    val degradationReason: SplitScreenDegradationReason,
)

interface SplitScreenLaunchStrategy {
    fun launchSingleAppSplitScreen(
        packageName: String,
        isAlreadyMultiWindow: Boolean,
        transitionMode: AppLaunchTransitionMode,
        userId: Int,
        activityName: String?,
        isSessionActive: () -> Boolean,
        performToggleSplit: () -> SystemActionResult,
        privilegedController: PrivilegedController,
        onNotFound: (String, Int) -> Unit,
        originPackageName: String? = null,
        originUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): SplitScreenLaunchOutcome

    fun launchAppPairSplitScreen(
        item: SwitcherItemModel,
        isAlreadyMultiWindow: Boolean,
        transitionMode: AppLaunchTransitionMode,
        isSessionActive: () -> Boolean,
        performToggleSplit: () -> SystemActionResult,
        privilegedController: PrivilegedController,
        onNotFound: (String, Int) -> Unit,
    ): SplitScreenLaunchOutcome
}

class DefaultSplitScreenLaunchStrategy : SplitScreenLaunchStrategy {
    override fun launchSingleAppSplitScreen(
        packageName: String,
        isAlreadyMultiWindow: Boolean,
        transitionMode: AppLaunchTransitionMode,
        userId: Int,
        activityName: String?,
        isSessionActive: () -> Boolean,
        performToggleSplit: () -> SystemActionResult,
        privilegedController: PrivilegedController,
        onNotFound: (String, Int) -> Unit,
        originPackageName: String?,
        originUserId: Int,
    ): SplitScreenLaunchOutcome {
        val trimmedPkg = packageName.trim()
        if (!isSessionActive()) {
            return SplitScreenLaunchOutcome(
                primaryResult = LaunchAppResult.FailedSafe(trimmedPkg.ifEmpty { packageName }, "service_disconnected"),
                secondaryResult = null,
                splitEntryConfirmed = false,
                usedPrivilegedSplit = false,
                degradationReason = SplitScreenDegradationReason.SERVICE_DISCONNECTED,
            )
        }
        if (!isAlreadyMultiWindow &&
            trimmedPkg.isNotEmpty() &&
            privilegedController.capabilityState is PrivilegedCapabilityState.ShizukuReady
        ) {
            val privResult = privilegedController.tryLaunchSingleAppSplitScreenPrivileged(
                targetPackageName = trimmedPkg,
                targetActivityName = activityName,
                targetUserId = userId,
                originPackageName = originPackageName,
                originUserId = originUserId,
                transitionMode = transitionMode,
            )
            if (privResult != null) {
                if (privResult.targetResult is LaunchAppResult.NotFound) {
                    onNotFound(privResult.targetResult.packageName, userId)
                }
                val degradation = when {
                    privResult.targetResult !is LaunchAppResult.Launched ->
                        SplitScreenDegradationReason.ADJACENT_LAUNCH_FAILED
                    !privResult.splitConfirmed ->
                        SplitScreenDegradationReason.TOGGLE_SPLIT_REJECTED_FROM_FULLSCREEN
                    else -> SplitScreenDegradationReason.NONE
                }
                return SplitScreenLaunchOutcome(
                    primaryResult = privResult.targetResult,
                    secondaryResult = null,
                    splitEntryConfirmed = privResult.splitConfirmed && privResult.targetResult is LaunchAppResult.Launched,
                    usedPrivilegedSplit = true,
                    degradationReason = degradation,
                )
            }
        }
        if (!isAlreadyMultiWindow) {
            val toggleResult = if (trimmedPkg.isNotEmpty()) {
                performToggleSplit()
            } else {
                SystemActionResult.UnsupportedOrRejected(SystemGlobalAction.TOGGLE_SPLIT_SCREEN)
            }
            if (toggleResult !is SystemActionResult.Performed) {
                return SplitScreenLaunchOutcome(
                    primaryResult = LaunchAppResult.FailedSafe(
                        trimmedPkg.ifEmpty { packageName },
                        "split_requires_shizuku_or_multiwindow",
                    ),
                    secondaryResult = null,
                    splitEntryConfirmed = false,
                    usedPrivilegedSplit = false,
                    degradationReason = SplitScreenDegradationReason.TOGGLE_SPLIT_REJECTED_FROM_FULLSCREEN,
                )
            }
        }
        val adjacentResult = privilegedController.launchAppAdjacent(
            packageName = packageName,
            transitionMode = transitionMode,
            userId = userId,
            activityName = activityName,
        )
        if (adjacentResult is LaunchAppResult.NotFound) {
            onNotFound(adjacentResult.packageName, userId)
        }
        val degradation = if (adjacentResult is LaunchAppResult.Launched) {
            SplitScreenDegradationReason.NONE
        } else {
            SplitScreenDegradationReason.ADJACENT_LAUNCH_FAILED
        }
        return SplitScreenLaunchOutcome(
            primaryResult = adjacentResult,
            secondaryResult = null,
            splitEntryConfirmed = adjacentResult is LaunchAppResult.Launched,
            usedPrivilegedSplit = false,
            degradationReason = degradation,
        )
    }

    override fun launchAppPairSplitScreen(
        item: SwitcherItemModel,
        isAlreadyMultiWindow: Boolean,
        transitionMode: AppLaunchTransitionMode,
        isSessionActive: () -> Boolean,
        performToggleSplit: () -> SystemActionResult,
        privilegedController: PrivilegedController,
        onNotFound: (String, Int) -> Unit,
    ): SplitScreenLaunchOutcome {
        if (!isSessionActive()) {
            return SplitScreenLaunchOutcome(
                primaryResult = LaunchAppResult.FailedSafe(item.packageName, "service_disconnected"),
                secondaryResult = null,
                splitEntryConfirmed = false,
                usedPrivilegedSplit = false,
                degradationReason = SplitScreenDegradationReason.SERVICE_DISCONNECTED,
            )
        }
        val secondaryPkg = item.secondaryPackageName?.trim()?.takeIf { it.isNotEmpty() }
            ?: return launchSingleAppSplitScreen(
                packageName = item.packageName,
                isAlreadyMultiWindow = isAlreadyMultiWindow,
                transitionMode = transitionMode,
                userId = item.userId,
                activityName = item.activityName,
                isSessionActive = isSessionActive,
                performToggleSplit = performToggleSplit,
                privilegedController = privilegedController,
                onNotFound = onNotFound,
            )

        if (!isAlreadyMultiWindow && privilegedController.capabilityState is PrivilegedCapabilityState.ShizukuReady) {
            val privResult: AppPairPrivilegedLaunchResult? = privilegedController.tryLaunchAppPairPrivileged(
                primaryPackageName = item.packageName,
                primaryActivityName = item.activityName,
                primaryUserId = item.userId,
                secondaryPackageName = secondaryPkg,
                secondaryActivityName = null,
                secondaryUserId = item.secondaryUserId,
                transitionMode = transitionMode,
            )
            if (privResult != null) {
                if (privResult.primaryResult is LaunchAppResult.NotFound) {
                    onNotFound(privResult.primaryResult.packageName, item.userId)
                }
                if (privResult.secondaryResult is LaunchAppResult.NotFound) {
                    onNotFound(privResult.secondaryResult.packageName, item.secondaryUserId)
                }
                val degradation = when {
                    privResult.primaryResult !is LaunchAppResult.Launched ->
                        SplitScreenDegradationReason.PRIMARY_LAUNCH_FAILED
                    privResult.secondaryResult !is LaunchAppResult.Launched ->
                        SplitScreenDegradationReason.ADJACENT_LAUNCH_FAILED
                    !privResult.splitConfirmed ->
                        SplitScreenDegradationReason.TOGGLE_SPLIT_REJECTED_FROM_FULLSCREEN
                    else -> SplitScreenDegradationReason.NONE
                }
                return SplitScreenLaunchOutcome(
                    primaryResult = privResult.primaryResult,
                    secondaryResult = privResult.secondaryResult,
                    splitEntryConfirmed = privResult.splitConfirmed &&
                        privResult.primaryResult is LaunchAppResult.Launched &&
                        privResult.secondaryResult is LaunchAppResult.Launched,
                    usedPrivilegedSplit = true,
                    degradationReason = degradation,
                )
            }
        }

        val primaryResult = privilegedController.launchApp(
            packageName = item.packageName,
            transitionMode = transitionMode,
            userId = item.userId,
            activityName = item.activityName,
        )
        if (primaryResult is LaunchAppResult.NotFound) {
            onNotFound(primaryResult.packageName, item.userId)
        }
        if (primaryResult !is LaunchAppResult.Launched) {
            return SplitScreenLaunchOutcome(
                primaryResult = primaryResult,
                secondaryResult = null,
                splitEntryConfirmed = false,
                usedPrivilegedSplit = false,
                degradationReason = SplitScreenDegradationReason.PRIMARY_LAUNCH_FAILED,
            )
        }

        if (!isAlreadyMultiWindow) {
            val toggleResult = performToggleSplit()
            if (toggleResult !is SystemActionResult.Performed) {
                return SplitScreenLaunchOutcome(
                    primaryResult = primaryResult,
                    secondaryResult = null,
                    splitEntryConfirmed = false,
                    usedPrivilegedSplit = false,
                    degradationReason = SplitScreenDegradationReason.TOGGLE_SPLIT_REJECTED_FROM_FULLSCREEN,
                )
            }
        }
        val secondaryResult = privilegedController.launchAppAdjacent(
            packageName = secondaryPkg,
            transitionMode = transitionMode,
            userId = item.secondaryUserId,
            activityName = null,
        )
        if (secondaryResult is LaunchAppResult.NotFound) {
            onNotFound(secondaryResult.packageName, item.secondaryUserId)
        }
        val degradation = if (secondaryResult is LaunchAppResult.Launched) {
            SplitScreenDegradationReason.NONE
        } else {
            SplitScreenDegradationReason.ADJACENT_LAUNCH_FAILED
        }
        return SplitScreenLaunchOutcome(
            primaryResult = primaryResult,
            secondaryResult = secondaryResult,
            splitEntryConfirmed = secondaryResult is LaunchAppResult.Launched,
            usedPrivilegedSplit = false,
            degradationReason = degradation,
        )
    }
}

class AppSwitcherActionCoordinator(
    private val sessionId: Long,
    private val isSessionActive: (Long) -> Boolean,
    private val globalActionPerformer: GlobalActionPerformer,
    private val privilegedController: PrivilegedController,
    private val onPackageNotFound: (String) -> Unit = {},
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
    private val onAppNotFound: (AppProfileKey) -> Unit = {},
    private val splitScreenLaunchStrategy: SplitScreenLaunchStrategy = DefaultSplitScreenLaunchStrategy(),
) {
    val isForceCloseSupported: Boolean
        get() = privilegedController.isForceCloseSupported

    private fun notifyAppNotFound(packageName: String, userId: Int) {
        if (userId == AppProfileKey.PERSONAL_USER_ID) {
            onPackageNotFound(packageName)
        }
        val trimmed = packageName.trim()
        if (trimmed.isNotEmpty() && !trimmed.contains('@') && trimmed.none(Char::isWhitespace) && userId >= 0) {
            onAppNotFound(AppProfileKey(trimmed, userId))
        }
    }

    fun performSystemAction(action: SystemGlobalAction): SystemActionResult {
        if (sessionId <= 0L || !isSessionActive(sessionId)) {
            return SystemActionResult.ServiceDisconnected(action)
        }
        return try {
            if (globalActionPerformer.perform(action)) {
                SystemActionResult.Performed(action)
            } else {
                SystemActionResult.UnsupportedOrRejected(action)
            }
        } catch (e: Exception) {
            onErrorLogger("Global action ${action.name} failed", e)
            SystemActionResult.FailedSafe(action, e.javaClass.simpleName)
        }
    }

    fun switchToApp(
        packageName: String,
        transitionMode: AppLaunchTransitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
        activityName: String? = null,
    ): LaunchAppResult {
        val result = privilegedController.launchApp(
            packageName = packageName,
            transitionMode = transitionMode,
            userId = userId,
            activityName = activityName,
        )
        if (result is LaunchAppResult.NotFound) {
            notifyAppNotFound(result.packageName, userId)
        }
        return result
    }

    fun launchAdjacent(
        packageName: String,
        requestSplitScreenFirst: Boolean = false,
        transitionMode: AppLaunchTransitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
        activityName: String? = null,
    ): AdjacentLaunchOutcome {
        val trimmed = packageName.trim()
        val shouldAttemptSplit = requestSplitScreenFirst && trimmed.isNotEmpty()
        val splitResult = if (shouldAttemptSplit) {
            performSystemAction(SystemGlobalAction.TOGGLE_SPLIT_SCREEN)
        } else {
            null
        }
        val launchResult = privilegedController.launchAppAdjacent(
            packageName = packageName,
            transitionMode = transitionMode,
            userId = userId,
            activityName = activityName,
        )
        if (launchResult is LaunchAppResult.NotFound) {
            notifyAppNotFound(launchResult.packageName, userId)
        }
        return AdjacentLaunchOutcome(
            splitScreenAttempted = shouldAttemptSplit,
            splitScreenResult = splitResult,
            launchResult = launchResult,
        )
    }

    fun switchToItem(
        item: SwitcherItemModel,
        transitionMode: AppLaunchTransitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
    ): LaunchAppResult {
        if (!item.isAppPair) {
            return switchToApp(
                packageName = item.packageName,
                transitionMode = transitionMode,
                userId = item.userId,
                activityName = item.activityName,
            )
        }
        val primaryResult = switchToApp(
            packageName = item.packageName,
            transitionMode = transitionMode,
            userId = item.userId,
            activityName = item.activityName,
        )
        if (primaryResult !is LaunchAppResult.Launched) {
            return primaryResult
        }
        val secondaryPkg = item.secondaryPackageName ?: return primaryResult
        val secondaryResult = privilegedController.launchAppAdjacent(
            packageName = secondaryPkg,
            transitionMode = transitionMode,
            userId = item.secondaryUserId,
            activityName = null,
        )
        if (secondaryResult is LaunchAppResult.NotFound) {
            notifyAppNotFound(secondaryResult.packageName, item.secondaryUserId)
        }
        return secondaryResult
    }

    fun launchSingleAppInSplitScreen(
        packageName: String,
        isAlreadyMultiWindow: Boolean = false,
        transitionMode: AppLaunchTransitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
        activityName: String? = null,
        originPackageName: String? = null,
        originUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): SplitScreenLaunchOutcome = splitScreenLaunchStrategy.launchSingleAppSplitScreen(
        packageName = packageName,
        isAlreadyMultiWindow = isAlreadyMultiWindow,
        transitionMode = transitionMode,
        userId = userId,
        activityName = activityName,
        isSessionActive = { sessionId > 0L && isSessionActive(sessionId) },
        performToggleSplit = { performSystemAction(SystemGlobalAction.TOGGLE_SPLIT_SCREEN) },
        privilegedController = privilegedController,
        onNotFound = ::notifyAppNotFound,
        originPackageName = originPackageName,
        originUserId = originUserId,
    )

    fun launchAppPairInSplitScreen(
        item: SwitcherItemModel,
        isAlreadyMultiWindow: Boolean = false,
        transitionMode: AppLaunchTransitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
    ): SplitScreenLaunchOutcome = splitScreenLaunchStrategy.launchAppPairSplitScreen(
        item = item,
        isAlreadyMultiWindow = isAlreadyMultiWindow,
        transitionMode = transitionMode,
        isSessionActive = { sessionId > 0L && isSessionActive(sessionId) },
        performToggleSplit = { performSystemAction(SystemGlobalAction.TOGGLE_SPLIT_SCREEN) },
        privilegedController = privilegedController,
        onNotFound = ::notifyAppNotFound,
    )

    fun quickSwitchToPrevious(
        snapshot: MruRuntimeSnapshot,
        transitionMode: AppLaunchTransitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
    ): QuickSwitchOutcome {
        val target = snapshot.quickSwitchTarget ?: return QuickSwitchOutcome.NoRecentTarget
        val result = switchToItem(target, transitionMode)
        return QuickSwitchOutcome.Switched(target = target, result = result)
    }

    fun closeApp(
        packageName: String,
        taskId: Int? = null,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
    ): CloseAppResult {
        val trimmed = packageName.trim()
        if (sessionId <= 0L || !isSessionActive(sessionId)) {
            return CloseAppResult.FailedSafe(trimmed.ifEmpty { packageName }, "service_disconnected")
        }
        if (trimmed.isEmpty()) {
            return CloseAppResult.FailedSafe(packageName, "blank_package_name")
        }
        val safeTaskId = taskId?.takeIf { it >= 0 }
        return try {
            privilegedController.closeApp(trimmed, safeTaskId, userId)
        } catch (e: Exception) {
            onErrorLogger("Close app $trimmed failed", e)
            CloseAppResult.FailedSafe(trimmed, e.javaClass.simpleName)
        }
    }

    fun closeItem(item: SwitcherItemModel): CloseAppResult {
        if (sessionId <= 0L || !isSessionActive(sessionId)) {
            return CloseAppResult.FailedSafe(item.packageName, "service_disconnected")
        }
        if (!item.isAppPair) {
            return closeApp(item.packageName, item.taskId, item.userId)
        }
        val primaryResult = closeApp(item.packageName, item.taskId, item.userId)
        if (primaryResult is CloseAppResult.UnsupportedInStandardMode) {
            return primaryResult
        }
        val secondaryPkg = item.secondaryPackageName ?: return primaryResult
        val secondaryResult = closeApp(secondaryPkg, null, item.secondaryUserId)
        return when {
            primaryResult is CloseAppResult.Closed && secondaryResult is CloseAppResult.Closed ->
                CloseAppResult.Closed(
                    removedFromRecents = primaryResult.removedFromRecents && secondaryResult.removedFromRecents,
                )
            primaryResult is CloseAppResult.FailedSafe -> primaryResult
            else -> secondaryResult
        }
    }
}
