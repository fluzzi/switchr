package com.switchr.app.privileged

import android.app.Activity
import android.content.Context
import android.content.Intent

/**
 * Pure JVM seam for resolving and starting application launch targets without coupling tests to Android framework stubs.
 */
interface AppLaunchStrategy {
    fun resolveLaunchTarget(packageName: String): Any?

    fun startResolvedTarget(target: Any, flags: Int)
}

internal fun <C> createApplicationBoundStrategy(
    callerContext: C,
    extractAppContext: (C) -> C,
    resolveIntent: (C, String) -> Any?,
    startIntent: (C, Any, Int) -> Unit,
): AppLaunchStrategy {
    val appContext = extractAppContext(callerContext)
    return object : AppLaunchStrategy {
        override fun resolveLaunchTarget(packageName: String): Any? =
            resolveIntent(appContext, packageName)

        override fun startResolvedTarget(target: Any, flags: Int) {
            startIntent(appContext, target, flags)
        }
    }
}

internal fun <A> createActivityBoundStrategy(
    hostActivity: A,
    resolveIntent: (A, String) -> Any?,
    startIntent: (A, Any, Int) -> Unit,
): AppLaunchStrategy = object : AppLaunchStrategy {
    override fun resolveLaunchTarget(packageName: String): Any? =
        resolveIntent(hostActivity, packageName)

    override fun startResolvedTarget(target: Any, flags: Int) {
        startIntent(hostActivity, target, flags)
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
        launchWithFlags(packageName = packageName, flags = LAUNCH_FLAGS)

    override fun launchAppAdjacent(packageName: String): LaunchAppResult =
        launchWithFlags(packageName = packageName, flags = ADJACENT_LAUNCH_FLAGS)

    private fun launchWithFlags(packageName: String, flags: Int): LaunchAppResult {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) {
            return LaunchAppResult.FailedSafe(packageName, "blank_package_name")
        }

        val target = try {
            launchStrategy.resolveLaunchTarget(trimmed)
        } catch (e: Exception) {
            return LaunchAppResult.FailedSafe(trimmed, e.javaClass.simpleName)
        } ?: return LaunchAppResult.NotFound(trimmed)

        return try {
            launchStrategy.startResolvedTarget(target, flags)
            LaunchAppResult.Launched(usedPrivilegedBypass = false)
        } catch (e: Exception) {
            LaunchAppResult.FailedSafe(trimmed, e.javaClass.simpleName)
        }
    }

    override fun queryRunningPackages(): Set<String> = emptySet()

    override fun closeApp(packageName: String, taskId: Int?): CloseAppResult {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) {
            return CloseAppResult.FailedSafe(packageName, "blank_package_name")
        }
        return CloseAppResult.UnsupportedInStandardMode(trimmed)
    }

    companion object {
        const val LAUNCH_FLAGS: Int =
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED

        const val ADJACENT_LAUNCH_FLAGS: Int =
            LAUNCH_FLAGS or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT

        fun forActivity(activity: Activity): StandardController =
            StandardController(createActivityBoundAndroidStrategy(activity))

        private fun createApplicationBoundAndroidStrategy(context: Context): AppLaunchStrategy =
            createApplicationBoundStrategy(
                callerContext = context,
                extractAppContext = { it.applicationContext },
                resolveIntent = { appCtx, pkg ->
                    appCtx.packageManager.getLaunchIntentForPackage(pkg)
                },
                startIntent = { appCtx, target, flags ->
                    val intent = (target as Intent).apply { addFlags(flags) }
                    appCtx.startActivity(intent)
                },
            )

        private fun createActivityBoundAndroidStrategy(activity: Activity): AppLaunchStrategy =
            createActivityBoundStrategy(
                hostActivity = activity,
                resolveIntent = { host, pkg ->
                    host.packageManager.getLaunchIntentForPackage(pkg)
                },
                startIntent = { host, target, flags ->
                    val intent = (target as Intent).apply { addFlags(flags) }
                    host.startActivity(intent)
                },
            )
    }
}
