package com.switchr.app.privileged

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StandardControllerTest {

    private class FakeAppLaunchStrategy(
        private val resolver: (String) -> Any? = { pkg -> "target:$pkg" },
        private val starter: (Any, Int) -> Unit = { _, _ -> },
    ) : AppLaunchStrategy {
        val resolvedPackages = mutableListOf<String>()
        val startedCalls = mutableListOf<Pair<Any, Int>>()

        override fun resolveLaunchTarget(packageName: String): Any? {
            resolvedPackages += packageName
            return resolver(packageName)
        }

        override fun startResolvedTarget(target: Any, flags: Int) {
            startedCalls += target to flags
            starter(target, flags)
        }
    }

    @Test
    fun launchAppHappyPathResolvesAndStartsWithExpectedFlags() {
        val strategy = FakeAppLaunchStrategy()
        val controller = StandardController(strategy)

        val result = controller.launchApp("com.android.calculator2")

        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = false), result)
        assertEquals(listOf("com.android.calculator2"), strategy.resolvedPackages)
        assertEquals(
            listOf("target:com.android.calculator2" to StandardController.LAUNCH_FLAGS),
            strategy.startedCalls,
        )
        assertEquals(PrivilegedCapabilityState.StandardOnly, controller.capabilityState)
        assertFalse(controller.isForceCloseSupported)
    }

    @Test
    fun launchAppTrimsPackageNameBeforeResolving() {
        val strategy = FakeAppLaunchStrategy()
        val controller = StandardController(strategy)

        val result = controller.launchApp("  com.android.settings  ")

        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = false), result)
        assertEquals(listOf("com.android.settings"), strategy.resolvedPackages)
    }

    @Test
    fun launchAppBlankPackageFailsSafeWithoutTouchingStrategy() {
        val strategy = FakeAppLaunchStrategy()
        val controller = StandardController(strategy)

        val emptyResult = controller.launchApp("")
        val blankResult = controller.launchApp("   ")

        assertTrue(emptyResult is LaunchAppResult.FailedSafe)
        assertTrue(blankResult is LaunchAppResult.FailedSafe)
        assertTrue(strategy.resolvedPackages.isEmpty())
        assertTrue(strategy.startedCalls.isEmpty())
    }

    @Test
    fun launchAppReturnsNotFoundWhenTargetMissingWithoutCallingStart() {
        val strategy = FakeAppLaunchStrategy(resolver = { null })
        val controller = StandardController(strategy)

        val result = controller.launchApp("com.missing.app")

        assertEquals(LaunchAppResult.NotFound("com.missing.app"), result)
        assertEquals(listOf("com.missing.app"), strategy.resolvedPackages)
        assertTrue(strategy.startedCalls.isEmpty())
    }

    @Test
    fun launchAppReturnsFailedSafeWhenStarterThrowsSecurityOrIllegalStateException() {
        val securityStrategy = FakeAppLaunchStrategy(
            starter = { _, _ -> throw SecurityException("not exported") },
        )
        val securityResult = StandardController(securityStrategy).launchApp("com.private.app")
        assertEquals(
            LaunchAppResult.FailedSafe("com.private.app", "SecurityException"),
            securityResult,
        )

        val stateStrategy = FakeAppLaunchStrategy(
            starter = { _, _ -> throw IllegalStateException("activity cannot start") },
        )
        val stateResult = StandardController(stateStrategy).launchApp("com.broken.app")
        assertEquals(
            LaunchAppResult.FailedSafe("com.broken.app", "IllegalStateException"),
            stateResult,
        )
    }

    @Test
    fun launchAppReturnsFailedSafeWhenResolverThrowsException() {
        val throwingResolver = FakeAppLaunchStrategy(
            resolver = { throw RuntimeException("package manager binder failure") },
        )

        val result = StandardController(throwingResolver).launchApp("com.any.app")

        assertEquals(
            LaunchAppResult.FailedSafe("com.any.app", "RuntimeException"),
            result,
        )
        assertTrue(throwingResolver.startedCalls.isEmpty())
    }

    @Test
    fun closeAppAndQueryRunningPackagesDegradeSafelyInStandardMode() {
        val controller = StandardController(FakeAppLaunchStrategy())

        assertEquals(
            CloseAppResult.UnsupportedInStandardMode("pkg"),
            controller.closeApp("pkg", 7),
        )
        assertTrue(controller.closeApp(" ") is CloseAppResult.FailedSafe)
        assertEquals(emptySet<String>(), controller.queryRunningPackages())
    }

    @Test
    fun launchAppAdjacentUsesAdjacentFlagsAndHandlesFailuresSafely() {
        val strategy = FakeAppLaunchStrategy()
        val controller = StandardController(strategy)

        val ok = controller.launchAppAdjacent("  com.android.chrome  ")
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = false), ok)
        assertEquals(listOf("com.android.chrome"), strategy.resolvedPackages)
        assertEquals(
            listOf("target:com.android.chrome" to StandardController.ADJACENT_LAUNCH_FLAGS),
            strategy.startedCalls,
        )
        assertTrue(
            (StandardController.ADJACENT_LAUNCH_FLAGS and android.content.Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT) != 0,
        )

        val blankRes = controller.launchAppAdjacent("   ")
        assertTrue(blankRes is LaunchAppResult.FailedSafe)
        assertEquals(1, strategy.resolvedPackages.size)

        val missingController = StandardController(FakeAppLaunchStrategy(resolver = { null }))
        assertEquals(
            LaunchAppResult.NotFound("com.gone.app"),
            missingController.launchAppAdjacent("com.gone.app"),
        )

        val throwingController = StandardController(
            FakeAppLaunchStrategy(starter = { _, _ -> throw SecurityException("denied") }),
        )
        assertEquals(
            LaunchAppResult.FailedSafe("com.sec.app", "SecurityException"),
            throwingController.launchAppAdjacent("com.sec.app"),
        )
    }

    @Test
    fun applicationBoundStrategyUnwrapsAppContextWhileActivityBoundStrategyPreservesHost() {
        data class FakeContextHandle(val label: String, val appHandle: FakeContextHandle? = null)

        val appHandle = FakeContextHandle("applicationContext")
        val activityHandle = FakeContextHandle("activityHost", appHandle = appHandle)

        val resolvedAppContexts = mutableListOf<FakeContextHandle>()
        val startedAppCalls = mutableListOf<Triple<FakeContextHandle, Any, Int>>()
        val appStrategy = createApplicationBoundStrategy(
            callerContext = activityHandle,
            extractAppContext = { ctx -> ctx.appHandle ?: ctx },
            resolveIntent = { ctx, pkg ->
                resolvedAppContexts += ctx
                "intent:$pkg"
            },
            startIntent = { ctx, target, flags ->
                startedAppCalls += Triple(ctx, target, flags)
            },
        )
        val appController = StandardController(appStrategy)
        assertEquals(LaunchAppResult.Launched(false), appController.launchAppAdjacent("com.android.chrome"))
        assertEquals(listOf(appHandle), resolvedAppContexts)
        assertEquals(
            listOf(Triple(appHandle, "intent:com.android.chrome" as Any, StandardController.ADJACENT_LAUNCH_FLAGS)),
            startedAppCalls,
        )

        val resolvedActivityHosts = mutableListOf<FakeContextHandle>()
        val startedActivityCalls = mutableListOf<Triple<FakeContextHandle, Any, Int>>()
        val activityStrategy = createActivityBoundStrategy(
            hostActivity = activityHandle,
            resolveIntent = { host, pkg ->
                resolvedActivityHosts += host
                "intent:$pkg"
            },
            startIntent = { host, target, flags ->
                startedActivityCalls += Triple(host, target, flags)
            },
        )
        val activityController = StandardController(activityStrategy)
        assertEquals(LaunchAppResult.Launched(false), activityController.launchAppAdjacent("org.telegram.messenger"))
        assertEquals(listOf(activityHandle), resolvedActivityHosts)
        assertEquals(
            listOf(
                Triple(
                    activityHandle,
                    "intent:org.telegram.messenger" as Any,
                    StandardController.ADJACENT_LAUNCH_FLAGS,
                ),
            ),
            startedActivityCalls,
        )
    }

    @Test
    fun launchFlagsMatchShizukuControllerPrivilegedConstants() {
        assertEquals(StandardController.LAUNCH_FLAGS, ShizukuController.LAUNCH_FLAGS)
        assertEquals(StandardController.ADJACENT_LAUNCH_FLAGS, ShizukuController.ADJACENT_LAUNCH_FLAGS)
    }
}
