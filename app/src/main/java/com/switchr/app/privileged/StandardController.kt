package com.switchr.app.privileged

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import com.switchr.app.R

/**
 * Pure JVM seam for resolving and starting application launch targets without coupling tests to Android framework stubs.
 */
interface AppLaunchStrategy {
    fun resolveLaunchTarget(packageName: String): Any?

    fun startResolvedTarget(target: Any, flags: Int)

    fun startResolvedTarget(
        target: Any,
        flags: Int,
        transitionMode: AppLaunchTransitionMode,
    ) {
        startResolvedTarget(target, flags)
    }
}

internal fun <C> createApplicationBoundStrategy(
    callerContext: C,
    extractAppContext: (C) -> C,
    resolveIntent: (C, String) -> Any?,
    startIntent: (C, Any, Int) -> Unit,
    startIntentWithTransition: ((C, Any, Int, AppLaunchTransitionMode) -> Unit)? = null,
): AppLaunchStrategy {
    val appContext = extractAppContext(callerContext)
    return object : AppLaunchStrategy {
        override fun resolveLaunchTarget(packageName: String): Any? =
            resolveIntent(appContext, packageName)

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
    }
}

internal fun <A> createActivityBoundStrategy(
    hostActivity: A,
    resolveIntent: (A, String) -> Any?,
    startIntent: (A, Any, Int) -> Unit,
    startIntentWithTransition: ((A, Any, Int, AppLaunchTransitionMode) -> Unit)? = null,
): AppLaunchStrategy = object : AppLaunchStrategy {
    override fun resolveLaunchTarget(packageName: String): Any? =
        resolveIntent(hostActivity, packageName)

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
        launchApp(packageName = packageName, transitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT)

    override fun launchApp(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
    ): LaunchAppResult = launchWithFlags(
        packageName = packageName,
        flags = computeEffectiveFlags(LAUNCH_FLAGS, transitionMode),
        transitionMode = transitionMode,
    )

    override fun launchAppAdjacent(packageName: String): LaunchAppResult =
        launchAppAdjacent(packageName = packageName, transitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT)

    override fun launchAppAdjacent(
        packageName: String,
        transitionMode: AppLaunchTransitionMode,
    ): LaunchAppResult = launchWithFlags(
        packageName = packageName,
        flags = computeEffectiveFlags(ADJACENT_LAUNCH_FLAGS, transitionMode),
        transitionMode = transitionMode,
    )

    private fun launchWithFlags(
        packageName: String,
        flags: Int,
        transitionMode: AppLaunchTransitionMode,
    ): LaunchAppResult {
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
            launchStrategy.startResolvedTarget(target, flags, transitionMode)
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

        const val NO_ANIMATION_FLAG: Int = Intent.FLAG_ACTIVITY_NO_ANIMATION

        fun computeEffectiveFlags(
            baseFlags: Int,
            transitionMode: AppLaunchTransitionMode,
        ): Int = if (transitionMode == AppLaunchTransitionMode.INSTANT_NONE) {
            baseFlags or NO_ANIMATION_FLAG
        } else {
            baseFlags
        }

        fun resolveCustomAnimResPair(transitionMode: AppLaunchTransitionMode): Pair<Int, Int>? =
            when (transitionMode) {
                AppLaunchTransitionMode.SYSTEM_DEFAULT,
                AppLaunchTransitionMode.INSTANT_NONE,
                -> null
                AppLaunchTransitionMode.FADE ->
                    R.anim.switchr_fade_enter to R.anim.switchr_fade_exit
                AppLaunchTransitionMode.SLIDE_HORIZONTAL ->
                    R.anim.switchr_slide_horizontal_enter to R.anim.switchr_slide_horizontal_exit
                AppLaunchTransitionMode.ZOOM_REVEAL ->
                    R.anim.switchr_zoom_reveal_enter to R.anim.switchr_zoom_reveal_exit
            }

        internal fun buildActivityOptionsBundle(
            context: Context?,
            transitionMode: AppLaunchTransitionMode,
            hostDecorView: View? = null,
        ): Bundle? {
            if (context == null) return null
            if (transitionMode == AppLaunchTransitionMode.ZOOM_REVEAL &&
                hostDecorView != null &&
                hostDecorView.isAttachedToWindow &&
                hostDecorView.width > 0 &&
                hostDecorView.height > 0
            ) {
                val clipReveal = runCatching {
                    ActivityOptions.makeClipRevealAnimation(
                        hostDecorView,
                        hostDecorView.width / 2,
                        hostDecorView.height / 2,
                        hostDecorView.width,
                        hostDecorView.height,
                    )?.toBundle()
                }.getOrNull()
                if (clipReveal != null) {
                    return clipReveal
                }
            }
            val (enterRes, exitRes) = resolveCustomAnimResPair(transitionMode) ?: return null
            return runCatching {
                ActivityOptions.makeCustomAnimation(context, enterRes, exitRes)?.toBundle()
            }.getOrNull()
        }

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
                startIntentWithTransition = { appCtx, target, flags, transitionMode ->
                    val intent = (target as Intent).apply { addFlags(flags) }
                    val bundle = buildActivityOptionsBundle(appCtx, transitionMode)
                    if (bundle != null) {
                        try {
                            appCtx.startActivity(intent, bundle)
                        } catch (_: Exception) {
                            appCtx.startActivity(intent)
                        }
                    } else {
                        appCtx.startActivity(intent)
                    }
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
                startIntentWithTransition = { host, target, flags, transitionMode ->
                    val intent = (target as Intent).apply { addFlags(flags) }
                    val bundle = buildActivityOptionsBundle(
                        context = host,
                        transitionMode = transitionMode,
                        hostDecorView = runCatching { host.window?.decorView }.getOrNull(),
                    )
                    if (bundle != null) {
                        try {
                            host.startActivity(intent, bundle)
                        } catch (_: Exception) {
                            host.startActivity(intent)
                        }
                    } else {
                        host.startActivity(intent)
                    }
                },
            )
    }
}
