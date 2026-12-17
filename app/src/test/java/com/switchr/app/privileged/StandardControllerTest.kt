package com.switchr.app.privileged

import com.switchr.app.model.HostedAppIdentityResolver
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
        assertEquals(StandardController.NO_ANIMATION_FLAG, ShizukuController.NO_ANIMATION_FLAG)
    }

    @Test
    fun standardControllerAppliesInstantNoAnimationFlagAndPropagatesAllTransitionModes() {
        assertEquals(0x00010000, StandardController.NO_ANIMATION_FLAG)
        assertEquals(
            listOf(AppLaunchTransitionMode.SYSTEM_DEFAULT, AppLaunchTransitionMode.INSTANT_NONE),
            AppLaunchTransitionMode.entries,
        )

        // Legacy custom presets and unknown/blank tokens decode silently to SYSTEM_DEFAULT
        assertEquals(AppLaunchTransitionMode.SYSTEM_DEFAULT, AppLaunchTransitionMode.fromStorageName(null))
        assertEquals(AppLaunchTransitionMode.SYSTEM_DEFAULT, AppLaunchTransitionMode.fromStorageName(""))
        assertEquals(AppLaunchTransitionMode.SYSTEM_DEFAULT, AppLaunchTransitionMode.fromStorageName("   "))
        assertEquals(AppLaunchTransitionMode.SYSTEM_DEFAULT, AppLaunchTransitionMode.fromStorageName("FADE"))
        assertEquals(AppLaunchTransitionMode.SYSTEM_DEFAULT, AppLaunchTransitionMode.fromStorageName("SLIDE_HORIZONTAL"))
        assertEquals(AppLaunchTransitionMode.SYSTEM_DEFAULT, AppLaunchTransitionMode.fromStorageName("ZOOM_REVEAL"))
        assertEquals(AppLaunchTransitionMode.SYSTEM_DEFAULT, AppLaunchTransitionMode.fromStorageName("UNKNOWN"))
        assertEquals(AppLaunchTransitionMode.SYSTEM_DEFAULT, AppLaunchTransitionMode.fromStorageName("SYSTEM_DEFAULT"))
        assertEquals(AppLaunchTransitionMode.INSTANT_NONE, AppLaunchTransitionMode.fromStorageName("INSTANT_NONE"))
        assertEquals(AppLaunchTransitionMode.INSTANT_NONE, AppLaunchTransitionMode.fromStorageName("  INSTANT_NONE  "))

        for (mode in AppLaunchTransitionMode.entries) {
            val expectedSingle = if (mode == AppLaunchTransitionMode.INSTANT_NONE) {
                StandardController.LAUNCH_FLAGS or StandardController.NO_ANIMATION_FLAG
            } else {
                StandardController.LAUNCH_FLAGS
            }
            val expectedAdjacent = if (mode == AppLaunchTransitionMode.INSTANT_NONE) {
                StandardController.ADJACENT_LAUNCH_FLAGS or StandardController.NO_ANIMATION_FLAG
            } else {
                StandardController.ADJACENT_LAUNCH_FLAGS
            }
            assertEquals(expectedSingle, StandardController.computeEffectiveFlags(StandardController.LAUNCH_FLAGS, mode))
            assertEquals(
                expectedAdjacent,
                StandardController.computeEffectiveFlags(StandardController.ADJACENT_LAUNCH_FLAGS, mode),
            )
            if (mode == AppLaunchTransitionMode.INSTANT_NONE) {
                assertTrue((expectedSingle and StandardController.NO_ANIMATION_FLAG) != 0)
            } else {
                assertEquals(0, expectedSingle and StandardController.NO_ANIMATION_FLAG)
            }
        }

        // Application-bound & Activity-bound strategies propagate transitionMode and flags accurately
        data class Handle(val name: String, val app: Handle? = null)
        data class RecordedStart(val ctx: Handle, val target: Any, val flags: Int, val mode: AppLaunchTransitionMode)

        val appHandle = Handle("app")
        val activityHandle = Handle("activity", app = appHandle)
        val appStarts = mutableListOf<RecordedStart>()
        val activityStarts = mutableListOf<RecordedStart>()

        val appStrategy = createApplicationBoundStrategy(
            callerContext = activityHandle,
            extractAppContext = { it.app ?: it },
            resolveIntent = { _, pkg -> if (pkg == "com.missing.app") null else "intent:$pkg" },
            startIntent = { _, _, _ -> error("startIntentWithTransition must be preferred when provided") },
            startIntentWithTransition = { ctx, target, flags, mode ->
                appStarts += RecordedStart(ctx, target, flags, mode)
            },
        )
        val activityStrategy = createActivityBoundStrategy(
            hostActivity = activityHandle,
            resolveIntent = { _, pkg -> "intent:$pkg" },
            startIntent = { _, _, _ -> error("startIntentWithTransition must be preferred when provided") },
            startIntentWithTransition = { ctx, target, flags, mode ->
                activityStarts += RecordedStart(ctx, target, flags, mode)
            },
        )

        val appController = StandardController(appStrategy)
        val activityController = StandardController(activityStrategy)

        for (mode in AppLaunchTransitionMode.entries) {
            assertEquals(
                LaunchAppResult.Launched(usedPrivilegedBypass = false),
                appController.launchApp("org.telegram.messenger", mode),
            )
            assertEquals(
                LaunchAppResult.Launched(usedPrivilegedBypass = false),
                appController.launchAppAdjacent("com.android.chrome", mode),
            )
            assertEquals(
                LaunchAppResult.Launched(usedPrivilegedBypass = false),
                activityController.launchApp("com.spotify.music", mode),
            )
        }

        assertEquals(AppLaunchTransitionMode.entries.size * 2, appStarts.size)
        for (i in AppLaunchTransitionMode.entries.indices) {
            val mode = AppLaunchTransitionMode.entries[i]
            val single = appStarts[i * 2]
            val adjacent = appStarts[i * 2 + 1]
            val expectedSingleFlags = StandardController.computeEffectiveFlags(StandardController.LAUNCH_FLAGS, mode)
            val expectedAdjacentFlags =
                StandardController.computeEffectiveFlags(StandardController.ADJACENT_LAUNCH_FLAGS, mode)
            assertEquals(RecordedStart(appHandle, "intent:org.telegram.messenger", expectedSingleFlags, mode), single)
            assertEquals(RecordedStart(appHandle, "intent:com.android.chrome", expectedAdjacentFlags, mode), adjacent)

            val activitySingle = activityStarts[i]
            assertEquals(
                RecordedStart(activityHandle, "intent:com.spotify.music", expectedSingleFlags, mode),
                activitySingle,
            )
        }

        assertEquals(
            LaunchAppResult.NotFound("com.missing.app"),
            appController.launchApp("com.missing.app", AppLaunchTransitionMode.SYSTEM_DEFAULT),
        )
        assertTrue(appController.launchApp("   ", AppLaunchTransitionMode.INSTANT_NONE) is LaunchAppResult.FailedSafe)
    }

    @Test
    fun launchAppPropagatesUserIdActivityAndRejectsInvalidOrMissingProfiles() {
        data class Call(
            val pkg: String,
            val userId: Int,
            val activityName: String?,
            val flags: Int,
            val mode: AppLaunchTransitionMode,
        )

        data class ResolvedTargetKey(
            val pkg: String,
            val userId: Int,
            val activityName: String?,
        )

        val missingWorkProfile = "com.gone.work@10"
        val calls = mutableListOf<Call>()
        val strategy = object : AppLaunchStrategy {
            override fun resolveLaunchTarget(packageName: String): Any? =
                resolveLaunchTarget(packageName, 0, null)

            override fun resolveLaunchTarget(
                packageName: String,
                userId: Int,
                activityName: String?,
            ): Any? {
                if ("$packageName@$userId" == missingWorkProfile) return null
                return ResolvedTargetKey(packageName, userId, activityName)
            }

            override fun startResolvedTarget(target: Any, flags: Int) {
                val resolved = target as ResolvedTargetKey
                calls += Call(resolved.pkg, resolved.userId, resolved.activityName, flags, AppLaunchTransitionMode.SYSTEM_DEFAULT)
            }

            override fun startResolvedTarget(
                target: Any,
                flags: Int,
                transitionMode: AppLaunchTransitionMode,
            ) {
                val resolved = target as ResolvedTargetKey
                calls += Call(resolved.pkg, resolved.userId, resolved.activityName, flags, transitionMode)
            }
        }
        val controller = StandardController(strategy)

        assertEquals(
            LaunchAppResult.Launched(usedPrivilegedBypass = false),
            controller.launchApp(
                packageName = "com.corp.app",
                transitionMode = AppLaunchTransitionMode.INSTANT_NONE,
                userId = 10,
                activityName = "com.corp.app.WorkMain",
            ),
        )
        assertEquals(
            LaunchAppResult.Launched(usedPrivilegedBypass = false),
            controller.launchApp(
                packageName = "org.chromium.webapk.a1",
                transitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
                userId = 0,
                activityName = "org.chromium.webapk.shell_apk.h2o.H2OOpaqueMainActivity",
            ),
        )
        assertEquals(
            listOf(
                Call(
                    "com.corp.app",
                    10,
                    "com.corp.app.WorkMain",
                    StandardController.LAUNCH_FLAGS or StandardController.NO_ANIMATION_FLAG,
                    AppLaunchTransitionMode.INSTANT_NONE,
                ),
                Call(
                    "org.chromium.webapk.a1",
                    0,
                    "org.chromium.webapk.shell_apk.h2o.H2OOpaqueMainActivity",
                    StandardController.LAUNCH_FLAGS,
                    AppLaunchTransitionMode.SYSTEM_DEFAULT,
                ),
            ),
            calls,
        )

        val invalidUid = controller.launchApp("com.corp.app", AppLaunchTransitionMode.SYSTEM_DEFAULT, userId = -1)
        assertEquals(LaunchAppResult.FailedSafe("com.corp.app", "invalid_user_id"), invalidUid)

        assertEquals(
            LaunchAppResult.NotFound("com.gone.work"),
            controller.launchApp("com.gone.work", AppLaunchTransitionMode.SYSTEM_DEFAULT, userId = 10),
        )
    }

    @Test
    fun hostedGoogleStubPackagesLaunchDirectlyAndGsaPrefersSearchActivity() {
        val resolvedPkgs = mutableListOf<String>()
        val startedCalls = mutableListOf<Pair<String, Int>>()
        val strategy = object : AppLaunchStrategy {
            override fun resolveLaunchTarget(packageName: String): Any? =
                resolveLaunchTarget(packageName, 0, null)

            override fun resolveLaunchTarget(
                packageName: String,
                userId: Int,
                activityName: String?,
            ): Any? {
                resolvedPkgs += packageName
                return "$packageName|$userId|${activityName ?: "default"}"
            }

            override fun startResolvedTarget(target: Any, flags: Int) {
                startedCalls += (target as String) to flags
            }
        }
        val controller = StandardController(strategy)
        val hostedAndHostPackages = listOf(
            HostedAppIdentityResolver.GEMINI_STUB_PACKAGE,
            HostedAppIdentityResolver.LENS_STUB_PACKAGE,
            HostedAppIdentityResolver.ASSISTANT_STUB_PACKAGE,
            HostedAppIdentityResolver.WALLET_STUB_PACKAGE,
            HostedAppIdentityResolver.GSA_PACKAGE,
        )
        for (pkg in hostedAndHostPackages) {
            assertEquals(
                LaunchAppResult.Launched(usedPrivilegedBypass = false),
                controller.launchApp(pkg, AppLaunchTransitionMode.SYSTEM_DEFAULT, userId = 0, activityName = null),
            )
            assertEquals(
                LaunchAppResult.Launched(usedPrivilegedBypass = false),
                controller.launchApp(pkg, AppLaunchTransitionMode.INSTANT_NONE, userId = 0, activityName = null),
            )
        }
        assertEquals(10, resolvedPkgs.size)
        assertEquals(10, startedCalls.size)

        val gsaCandidates = listOf(
            "com.google.android.googlequicksearchbox.VoiceSearchActivity",
            "com.google.android.googlequicksearchbox.SearchActivity",
        )
        assertEquals(
            1,
            HostedAppIdentityResolver.selectPreferredLauncherIndex(
                HostedAppIdentityResolver.GSA_PACKAGE,
                gsaCandidates,
                preferredActivityName = null,
            ),
        )
        assertEquals(
            1,
            HostedAppIdentityResolver.selectPreferredLauncherIndex(
                HostedAppIdentityResolver.GSA_PACKAGE,
                listOf("VoiceSearchActivity", ".SearchActivity"),
                preferredActivityName = null,
            ),
        )
        assertEquals(
            0,
            HostedAppIdentityResolver.selectPreferredLauncherIndex(
                HostedAppIdentityResolver.GSA_PACKAGE,
                gsaCandidates,
                preferredActivityName = ".VoiceSearchActivity",
            ),
        )
    }
}
