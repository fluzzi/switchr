package com.switchr.app.privileged

import android.app.Activity
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.os.UserHandle
import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.HostedAppIdentityResolver
import com.switchr.app.mru.AndroidUserHandleBridge

internal data class LauncherAppsLaunchTarget(
    val componentName: ComponentName,
    val userHandle: UserHandle,
)

/**
 * Pure JVM seam for resolving and starting application launch targets without coupling tests to Android framework stubs.
 */
interface AppLaunchStrategy {
    fun resolveLaunchTarget(packageName: String): Any?

    fun resolveLaunchTarget(
        packageName: String,
        userId: Int,
        activityName: String? = null,
    ): Any? = if (userId == AppProfileKey.PERSONAL_USER_ID) {
        resolveLaunchTarget(packageName)
    } else {
        null
    }

    fun startResolvedTarget(target: Any, flags: Int)

    fun startResolvedTarget(
        target: Any,
        flags: Int,
        transitionMode: AppLaunchTransitionMode,
    ) {
        startResolvedTarget(target, flags)
    }

    fun startResolvedTarget(
        target: Any,
        flags: Int,
        transitionMode: AppLaunchTransitionMode,
        userId: Int,
    ) {
        startResolvedTarget(target, flags, transitionMode)
    }
}

internal fun <C> createApplicationBoundStrategy(
    callerContext: C,
    extractAppContext: (C) -> C,
    resolveIntent: (C, String) -> Any?,
    startIntent: (C, Any, Int) -> Unit,
    startIntentWithTransition: ((C, Any, Int, AppLaunchTransitionMode) -> Unit)? = null,
    resolveIntentForUser: ((C, String, Int, String?) -> Any?)? = null,
    startIntentForUser: ((C, Any, Int, AppLaunchTransitionMode, Int) -> Unit)? = null,
): AppLaunchStrategy {
    val appContext = extractAppContext(callerContext)
    return object : AppLaunchStrategy {
        override fun resolveLaunchTarget(packageName: String): Any? =
            resolveIntent(appContext, packageName)

        override fun resolveLaunchTarget(
            packageName: String,
            userId: Int,
            activityName: String?,
        ): Any? = if (resolveIntentForUser != null) {
            resolveIntentForUser(appContext, packageName, userId, activityName)
        } else if (userId == AppProfileKey.PERSONAL_USER_ID) {
            resolveIntent(appContext, packageName)
        } else {
            null
        }

        override fun startResolvedTarget(target: Any, flags: Int) {
            startIntent(appContext, target, flags)
        }

        override fun startResolvedTarget(
            target: Any,
            flags: Int,
            transitionMode: AppLaunchTransitionMode,
        ) {
            if (startIntentWithTransition != null) {
                startIntentWithTransition(appContext, target, flags, transitionMode)
            } else {
                startIntent(appContext, target, flags)
            }
        }

        override fun startResolvedTarget(
            target: Any,
            flags: Int,
            transitionMode: AppLaunchTransitionMode,
            userId: Int,
        ) {
            if (startIntentForUser != null) {
                startIntentForUser(appContext, target, flags, transitionMode, userId)
            } else {
                startResolvedTarget(target, flags, transitionMode)
            }
        }
    }
}

internal fun <A> createActivityBoundStrategy(
    hostActivity: A,
    resolveIntent: (A, String) -> Any?,
    startIntent: (A, Any, Int) -> Unit,
    startIntentWithTransition: ((A, Any, Int, AppLaunchTransitionMode) -> Unit)? = null,
    resolveIntentForUser: ((A, String, Int, String?) -> Any?)? = null,
    startIntentForUser: ((A, Any, Int, AppLaunchTransitionMode, Int) -> Unit)? = null,
): AppLaunchStrategy = object : AppLaunchStrategy {
    override fun resolveLaunchTarget(packageName: String): Any? =
        resolveIntent(hostActivity, packageName)

    override fun resolveLaunchTarget(
        packageName: String,
        userId: Int,
        activityName: String?,
    ): Any? = if (resolveIntentForUser != null) {
        resolveIntentForUser(hostActivity, packageName, userId, activityName)
    } else if (userId == AppProfileKey.PERSONAL_USER_ID) {
        resolveIntent(hostActivity, packageName)
    } else {
        null
    }

    override fun startResolvedTarget(target: Any, flags: Int) {
        startIntent(hostActivity, target, flags)
    }

    override fun startResolvedTarget(
        target: Any,
        flags: Int,
        transitionMode: AppLaunchTransitionMode,
    ) {
        if (startIntentWithTransition != null) {
            startIntentWithTransition(hostActivity, target, flags, transitionMode)
        } else {
            startIntent(hostActivity, target, flags)
        }
    }

    override fun startResolvedTarget(
        target: Any,
        flags: Int,
        transitionMode: AppLaunchTransitionMode,
        userId: Int,
    ) {
        if (startIntentForUser != null) {
            startIntentForUser(hostActivity, target, flags, transitionMode, userId)
        } else {
            startResolvedTarget(target, flags, transitionMode)
        }
    }
}

/**
 * Default unprivileged controller using standard Android launch intents and safe degradation for privileged actions.
 */
class StandardController(
    private val launchStrategy: AppLaunchStrategy,
) : PrivilegedController {

    constructor(context: Context) : this(createApplicationBoundAndroidStrategy(context))

    override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.StandardOnly

    override val isForceCloseSupported: Boolean = false

    override fun launchApp(packageName: String): LaunchAppResult =
        launchApp(
            packageName = packageName,
            transitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
            userId = AppProfileKey.PERSONAL_USER_ID,
            activityName = null,
        )

    override fun launchApp(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
    ): LaunchAppResult = launchApp(
        packageName = packageName,
        transitionMode = transitionMode,
        userId = AppProfileKey.PERSONAL_USER_ID,
        activityName = null,
    )

    override fun launchApp(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
        userId: Int,
        activityName: String?,
    ): LaunchAppResult = launchWithFlags(
        packageName = packageName,
        flags = computeEffectiveFlags(LAUNCH_FLAGS, transitionMode),
        transitionMode = transitionMode,
        userId = userId,
        activityName = activityName,
    )

    override fun launchAppAdjacent(packageName: String): LaunchAppResult =
        launchAppAdjacent(
            packageName = packageName,
            transitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
            userId = AppProfileKey.PERSONAL_USER_ID,
            activityName = null,
        )

    override fun launchAppAdjacent(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
    ): LaunchAppResult = launchAppAdjacent(
        packageName = packageName,
        transitionMode = transitionMode,
        userId = AppProfileKey.PERSONAL_USER_ID,
        activityName = null,
    )

    override fun launchAppAdjacent(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
        userId: Int,
        activityName: String?,
    ): LaunchAppResult = launchWithFlags(
        packageName = packageName,
        flags = computeEffectiveFlags(ADJACENT_LAUNCH_FLAGS, transitionMode),
        transitionMode = transitionMode,
        userId = userId,
        activityName = activityName,
    )

    private fun launchWithFlags(
        packageName: String,
        flags: Int,
        transitionMode: AppLaunchTransitionMode,
        userId: Int = AppProfileKey.PERSONAL_USER_ID,
        activityName: String? = null,
    ): LaunchAppResult {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) {
            return LaunchAppResult.FailedSafe(packageName, "blank_package_name")
        }
        if (userId < 0) {
            return LaunchAppResult.FailedSafe(trimmed, "invalid_user_id")
        }
        if (trimmed.contains('@') || trimmed.any(Char::isWhitespace)) {
            return LaunchAppResult.FailedSafe(trimmed, "invalid_package_token")
        }

        val target = try {
            launchStrategy.resolveLaunchTarget(trimmed, userId, activityName)
        } catch (e: Exception) {
            return LaunchAppResult.FailedSafe(trimmed, e.javaClass.simpleName)
        } ?: return LaunchAppResult.NotFound(trimmed)

        return try {
            launchStrategy.startResolvedTarget(target, flags, transitionMode, userId)
            LaunchAppResult.Launched(usedPrivilegedBypass = false)
        } catch (e: Exception) {
            LaunchAppResult.FailedSafe(trimmed, e.javaClass.simpleName)
        }
    }

    override fun queryRunningPackages(): Set<String> = emptySet()

    override fun closeApp(packageName: String, taskId: Int?): CloseAppResult =
        closeApp(packageName, taskId, AppProfileKey.PERSONAL_USER_ID)

    override fun closeApp(packageName: String, taskId: Int?, userId: Int): CloseAppResult {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) {
            return CloseAppResult.FailedSafe(packageName, "blank_package_name")
        }
        if (userId < 0) {
            return CloseAppResult.FailedSafe(trimmed, "invalid_user_id")
        }
        return CloseAppResult.UnsupportedInStandardMode(trimmed)
    }

    companion object {
        const val LAUNCH_FLAGS: Int =
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED

        const val ADJACENT_LAUNCH_FLAGS: Int =
            LAUNCH_FLAGS or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT

        const val NO_ANIMATION_FLAG: Int = Intent.FLAG_ACTIVITY_NO_ANIMATION

        fun computeEffectiveFlags(
            baseFlags: Int,
            transitionMode: AppLaunchTransitionMode,
        ): Int = if (transitionMode == AppLaunchTransitionMode.INSTANT_NONE) {
            baseFlags or NO_ANIMATION_FLAG
        } else {
            baseFlags
        }

        fun forActivity(activity: Activity): StandardController =
            StandardController(createActivityBoundAndroidStrategy(activity))

        private fun resolveAndroidTarget(
            context: Context,
            packageName: String,
            userId: Int,
            activityName: String?,
        ): Any? {
            val myUserId = AndroidUserHandleBridge.myUserId()
            val targetHandle = AndroidUserHandleBridge.findUserHandle(context, userId) ?: return null
            val launcherApps = runCatching {
                context.getSystemService(LauncherApps::class.java)
            }.getOrNull()
            val activities = runCatching {
                launcherApps?.getActivityList(packageName, targetHandle)
            }.getOrNull().orEmpty()
            val chosenIndex = HostedAppIdentityResolver.selectPreferredLauncherIndex(
                packageName = packageName,
                candidateClassNames = activities.map { it.componentName.className },
                preferredActivityName = activityName,
            )
            val chosen = activities.getOrNull(chosenIndex)
            if (userId != myUserId) {
                val component = chosen?.componentName ?: return null
                return LauncherAppsLaunchTarget(componentName = component, userHandle = targetHandle)
            }
            if (chosen != null) {
                return Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    component = chosen.componentName
                }
            }
            return context.packageManager.getLaunchIntentForPackage(packageName)
        }

        private fun startAndroidTarget(
            context: Context,
            target: Any,
            flags: Int,
            transitionMode: AppLaunchTransitionMode,
        ) {
            when (target) {
                is LauncherAppsLaunchTarget -> {
                    val launcherApps = context.getSystemService(LauncherApps::class.java)
                        ?: error("LauncherApps unavailable for cross-profile launch")
                    val optsBundle = if (transitionMode == AppLaunchTransitionMode.INSTANT_NONE) {
                        runCatching {
                            ActivityOptions.makeCustomAnimation(context, 0, 0).toBundle()
                        }.getOrNull()
                    } else {
                        null
                    }
                    if (optsBundle != null) {
                        val startedWithOpts = runCatching {
                            launcherApps.startMainActivity(
                                target.componentName,
                                target.userHandle,
                                null,
                                optsBundle,
                            )
                        }.isSuccess
                        if (startedWithOpts) return
                    }
                    launcherApps.startMainActivity(
                        target.componentName,
                        target.userHandle,
                        null,
                        null,
                    )
                }
                else -> {
                    val intent = (target as Intent).apply { addFlags(flags) }
                    context.startActivity(intent)
                }
            }
        }

        private fun createApplicationBoundAndroidStrategy(context: Context): AppLaunchStrategy =
            createApplicationBoundStrategy(
                callerContext = context,
                extractAppContext = { it.applicationContext ?: it },
                resolveIntent = { appCtx, pkg ->
                    resolveAndroidTarget(appCtx, pkg, AndroidUserHandleBridge.myUserId(), null)
                },
                startIntent = { appCtx, target, flags ->
                    startAndroidTarget(appCtx, target, flags, AppLaunchTransitionMode.SYSTEM_DEFAULT)
                },
                startIntentWithTransition = { appCtx, target, flags, transitionMode ->
                    startAndroidTarget(appCtx, target, flags, transitionMode)
                },
                resolveIntentForUser = { appCtx, pkg, uid, act ->
                    resolveAndroidTarget(appCtx, pkg, uid, act)
                },
                startIntentForUser = { appCtx, target, flags, transitionMode, _ ->
                    startAndroidTarget(appCtx, target, flags, transitionMode)
                },
            )

        private fun createActivityBoundAndroidStrategy(activity: Activity): AppLaunchStrategy =
            createActivityBoundStrategy(
                hostActivity = activity,
                resolveIntent = { host, pkg ->
                    resolveAndroidTarget(host, pkg, AndroidUserHandleBridge.myUserId(), null)
                },
                startIntent = { host, target, flags ->
                    startAndroidTarget(host, target, flags, AppLaunchTransitionMode.SYSTEM_DEFAULT)
                },
                startIntentWithTransition = { host, target, flags, transitionMode ->
                    startAndroidTarget(host, target, flags, transitionMode)
                },
                resolveIntentForUser = { host, pkg, uid, act ->
                    resolveAndroidTarget(host, pkg, uid, act)
                },
                startIntentForUser = { host, target, flags, transitionMode, _ ->
                    startAndroidTarget(host, target, flags, transitionMode)
                },
            )
    }
}
