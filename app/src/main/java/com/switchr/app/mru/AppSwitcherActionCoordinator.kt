package com.switchr.app.mru

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.privileged.AppLaunchTransitionMode
import com.switchr.app.privileged.CloseAppResult
import com.switchr.app.privileged.LaunchAppResult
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

class AppSwitcherActionCoordinator(
    private val sessionId: Long,
    private val isSessionActive: (Long) -> Boolean,
    private val globalActionPerformer: GlobalActionPerformer,
    private val privilegedController: PrivilegedController,
    private val onPackageNotFound: (String) -> Unit = {},
    private val onErrorLogger: (String, Exception) -> Unit = { _, _ -> },
    private val onAppNotFound: (AppProfileKey) -> Unit = {},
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
