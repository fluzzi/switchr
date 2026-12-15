package com.switchr.app.mru

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.privileged.AppLaunchStrategy
import com.switchr.app.privileged.AppLaunchTransitionMode
import com.switchr.app.privileged.AppPairPrivilegedLaunchResult
import com.switchr.app.privileged.LaunchAppResult
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.PrivilegedController
import com.switchr.app.privileged.SingleAppPrivilegedSplitResult
import com.switchr.app.privileged.StandardController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSwitcherActionCoordinatorTest {

    private class RecordingStrategy(
        private val missingPackages: Set<String> = emptySet(),
        private val failingStartPackages: Set<String> = emptySet(),
    ) : AppLaunchStrategy {
        val resolved = mutableListOf<String>()
        val started = mutableListOf<Pair<String, Int>>()

        override fun resolveLaunchTarget(packageName: String): Any? {
            resolved += packageName
            return if (packageName in missingPackages) null else "intent:$packageName"
        }

        override fun startResolvedTarget(target: Any, flags: Int) {
            val pkg = (target as String).removePrefix("intent:")
            started += pkg to flags
            if (pkg in failingStartPackages) {
                throw IllegalStateException("launch failed for $pkg")
            }
        }
    }

    @Test
    fun allFiveNativeGlobalActionsDispatchAndRespectSessionLifecycle() {
        val performed = mutableListOf<SystemGlobalAction>()
        var sessionActive = true
        val coordinator = AppSwitcherActionCoordinator(
            sessionId = 7L,
            isSessionActive = { id -> sessionActive && id == 7L },
            globalActionPerformer = { action ->
                performed += action
                true
            },
            privilegedController = StandardController(RecordingStrategy()),
        )

        val expectedIds = mapOf(
            SystemGlobalAction.HOME to 2,
            SystemGlobalAction.BACK to 1,
            SystemGlobalAction.RECENTS to 3,
            SystemGlobalAction.TOGGLE_SPLIT_SCREEN to 7,
            SystemGlobalAction.LOCK_SCREEN to 8,
        )
        for ((action, expectedId) in expectedIds) {
            assertEquals(expectedId, action.frameworkActionId)
            assertEquals(
                SystemActionResult.Performed(action),
                coordinator.performSystemAction(action),
            )
        }
        assertEquals(expectedIds.keys.toList(), performed)

        // Disconnected session blocks global action safely without calling performer
        sessionActive = false
        assertEquals(
            SystemActionResult.ServiceDisconnected(SystemGlobalAction.HOME),
            coordinator.performSystemAction(SystemGlobalAction.HOME),
        )
        assertEquals(5, performed.size)

        // Zero sessionId also returns ServiceDisconnected
        val zeroSession = AppSwitcherActionCoordinator(
            sessionId = 0L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = StandardController(RecordingStrategy()),
        )
        assertEquals(
            SystemActionResult.ServiceDisconnected(SystemGlobalAction.BACK),
            zeroSession.performSystemAction(SystemGlobalAction.BACK),
        )
    }

    @Test
    fun performerRejectionAndExceptionsDegradeSafely() {
        val loggedErrors = mutableListOf<String>()
        val rejecting = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { false },
            privilegedController = StandardController(RecordingStrategy()),
        )
        assertEquals(
            SystemActionResult.UnsupportedOrRejected(SystemGlobalAction.LOCK_SCREEN),
            rejecting.performSystemAction(SystemGlobalAction.LOCK_SCREEN),
        )

        val throwing = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { throw SecurityException("binder error") },
            privilegedController = StandardController(RecordingStrategy()),
            onErrorLogger = { msg, _ -> loggedErrors += msg },
        )
        assertEquals(
            SystemActionResult.FailedSafe(SystemGlobalAction.TOGGLE_SPLIT_SCREEN, "SecurityException"),
            throwing.performSystemAction(SystemGlobalAction.TOGGLE_SPLIT_SCREEN),
        )
        assertEquals(1, loggedErrors.size)
    }

    @Test
    fun launchAdjacentUsesAdjacentFlagAndSplitToggleNeverBlocksAdjacentLaunch() {
        val strategy = RecordingStrategy()
        val performedActions = mutableListOf<SystemGlobalAction>()
        val coordinatorRejectingSplit = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { action ->
                performedActions += action
                false
            },
            privilegedController = StandardController(strategy),
        )

        val outcome = coordinatorRejectingSplit.launchAdjacent(
            packageName = "org.telegram.messenger",
            requestSplitScreenFirst = true,
        )
        assertTrue(outcome.splitScreenAttempted)
        assertEquals(
            SystemActionResult.UnsupportedOrRejected(SystemGlobalAction.TOGGLE_SPLIT_SCREEN),
            outcome.splitScreenResult,
        )
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = false), outcome.launchResult)
        assertEquals(listOf(SystemGlobalAction.TOGGLE_SPLIT_SCREEN), performedActions)
        assertEquals(
            listOf("org.telegram.messenger" to StandardController.ADJACENT_LAUNCH_FLAGS),
            strategy.started,
        )

        // Throwing split-screen toggle still does not block launchAppAdjacent
        val throwingSplitCoordinator = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { throw IllegalStateException("split unsupported") },
            privilegedController = StandardController(strategy),
        )
        val outcome2 = throwingSplitCoordinator.launchAdjacent(
            packageName = "com.android.chrome",
            requestSplitScreenFirst = true,
        )
        assertTrue(outcome2.splitScreenAttempted)
        assertEquals(
            SystemActionResult.FailedSafe(SystemGlobalAction.TOGGLE_SPLIT_SCREEN, "IllegalStateException"),
            outcome2.splitScreenResult,
        )
        assertEquals(LaunchAppResult.Launched(usedPrivilegedBypass = false), outcome2.launchResult)

        // Blank package does not trigger split-screen toggle and fails safely
        val blankOutcome = coordinatorRejectingSplit.launchAdjacent(
            packageName = "   ",
            requestSplitScreenFirst = true,
        )
        assertFalse(blankOutcome.splitScreenAttempted)
        assertNull(blankOutcome.splitScreenResult)
        assertTrue(blankOutcome.launchResult is LaunchAppResult.FailedSafe)
        assertEquals(1, performedActions.size)
    }

    @Test
    fun switchToItemHandlesAppPairsAndSelfHealsNotFoundSymmetricallyOnBothPackages() {
        val notFoundCallbacks = mutableListOf<String>()
        val strategyBothPresent = RecordingStrategy()
        val okCoordinator = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = StandardController(strategyBothPresent),
            onPackageNotFound = { notFoundCallbacks += it },
        )

        val pairItem = SwitcherItemModel(
            packageName = "org.telegram.messenger",
            label = "Telegram + Chrome",
            isPinned = true,
            secondaryPackageName = "com.android.chrome",
        )
        assertEquals(
            LaunchAppResult.Launched(usedPrivilegedBypass = false),
            okCoordinator.switchToItem(pairItem),
        )
        assertEquals(
            listOf(
                "org.telegram.messenger" to StandardController.LAUNCH_FLAGS,
                "com.android.chrome" to StandardController.ADJACENT_LAUNCH_FLAGS,
            ),
            strategyBothPresent.started,
        )
        assertTrue(notFoundCallbacks.isEmpty())

        // Primary missing: triggers onPackageNotFound(primary) and does not launch secondary
        val missingPrimaryCalls = mutableListOf<String>()
        val primaryMissingStrategy = RecordingStrategy(missingPackages = setOf("org.telegram.messenger"))
        val primaryMissingCoord = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = StandardController(primaryMissingStrategy),
            onPackageNotFound = { missingPrimaryCalls += it },
        )
        assertEquals(
            LaunchAppResult.NotFound("org.telegram.messenger"),
            primaryMissingCoord.switchToItem(pairItem),
        )
        assertEquals(listOf("org.telegram.messenger"), missingPrimaryCalls)
        assertEquals(listOf("org.telegram.messenger"), primaryMissingStrategy.resolved)
        assertTrue(primaryMissingStrategy.started.isEmpty())

        // Secondary missing: launches primary, triggers symmetric onPackageNotFound(secondary), returns NotFound(secondary)
        val missingSecondaryCalls = mutableListOf<String>()
        val secondaryMissingStrategy = RecordingStrategy(missingPackages = setOf("com.android.chrome"))
        val secondaryMissingCoord = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = StandardController(secondaryMissingStrategy),
            onPackageNotFound = { missingSecondaryCalls += it },
        )
        assertEquals(
            LaunchAppResult.NotFound("com.android.chrome"),
            secondaryMissingCoord.switchToItem(pairItem),
        )
        assertEquals(listOf("com.android.chrome"), missingSecondaryCalls)
        assertEquals(
            listOf("org.telegram.messenger" to StandardController.LAUNCH_FLAGS),
            secondaryMissingStrategy.started,
        )
    }

    @Test
    fun quickSwitchToPreviousHandlesPresentAndAbsentTargets() {
        val strategy = RecordingStrategy()
        val coordinator = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = StandardController(strategy),
        )

        assertEquals(
            QuickSwitchOutcome.NoRecentTarget,
            coordinator.quickSwitchToPrevious(MruRuntimeSnapshot()),
        )
        assertTrue(strategy.started.isEmpty())

        val target = SwitcherItemModel(packageName = "com.android.chrome", label = "Chrome")
        val snapshot = MruRuntimeSnapshot(quickSwitchTarget = target)
        val outcome = coordinator.quickSwitchToPrevious(snapshot)
        assertEquals(
            QuickSwitchOutcome.Switched(
                target = target,
                result = LaunchAppResult.Launched(usedPrivilegedBypass = false),
            ),
            outcome,
        )
        assertEquals(
            listOf("com.android.chrome" to StandardController.LAUNCH_FLAGS),
            strategy.started,
        )
    }

    @Test
    fun switchToAppReportsNotFoundEvenThroughCustomPrivilegedController() {
        val healed = mutableListOf<String>()
        val fakePriv = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.StandardOnly
            override val isForceCloseSupported: Boolean = false
            override fun launchApp(packageName: String): LaunchAppResult = LaunchAppResult.NotFound(packageName)
            override fun launchAppAdjacent(packageName: String): LaunchAppResult = LaunchAppResult.NotFound(packageName)
            override fun queryRunningPackages(): Set<String> = emptySet()
            override fun closeApp(packageName: String, taskId: Int?) =
                com.switchr.app.privileged.CloseAppResult.UnsupportedInStandardMode(packageName)
        }
        val coordinator = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = fakePriv,
            onPackageNotFound = { healed += it },
        )

        assertEquals(LaunchAppResult.NotFound("com.gone.primary"), coordinator.switchToApp("com.gone.primary"))
        assertEquals(LaunchAppResult.NotFound("com.gone.adj"), coordinator.launchAdjacent("com.gone.adj").launchResult)
        assertEquals(listOf("com.gone.primary", "com.gone.adj"), healed)
    }

    @Test
    fun actionCoordinatorPropagatesTransitionModeAcrossSingleAppAdjacentAppPairAndQuickSwitch() {
        data class LaunchCall(
            val kind: String,
            val packageName: String,
            val flags: Int,
            val mode: AppLaunchTransitionMode,
        )

        val strategyCalls = mutableListOf<LaunchCall>()
        val recordingStrategy = object : AppLaunchStrategy {
            override fun resolveLaunchTarget(packageName: String): Any? = "intent:$packageName"
            override fun startResolvedTarget(target: Any, flags: Int) {
                error("Transition-aware overload must be invoked")
            }
            override fun startResolvedTarget(target: Any, flags: Int, transitionMode: AppLaunchTransitionMode) {
                val pkg = (target as String).removePrefix("intent:")
                val kind = if ((flags and StandardController.ADJACENT_LAUNCH_FLAGS) ==
                    StandardController.ADJACENT_LAUNCH_FLAGS
                ) {
                    "ADJACENT"
                } else {
                    "SINGLE"
                }
                strategyCalls += LaunchCall(kind, pkg, flags, transitionMode)
            }
        }
        val stdCoordinator = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = StandardController(recordingStrategy),
        )

        val pairItem = SwitcherItemModel(
            packageName = "org.telegram.messenger",
            label = "Telegram + Chrome",
            isPinned = true,
            secondaryPackageName = "com.android.chrome",
        )
        val singleItem = SwitcherItemModel(packageName = "com.spotify.music", label = "Spotify")

        assertEquals(
            LaunchAppResult.Launched(false),
            stdCoordinator.switchToApp("com.example.one", AppLaunchTransitionMode.SYSTEM_DEFAULT),
        )
        assertEquals(
            LaunchAppResult.Launched(false),
            stdCoordinator.launchAdjacent(
                packageName = "com.example.two",
                transitionMode = AppLaunchTransitionMode.INSTANT_NONE,
            ).launchResult,
        )
        assertEquals(
            LaunchAppResult.Launched(false),
            stdCoordinator.switchToItem(singleItem, AppLaunchTransitionMode.SYSTEM_DEFAULT),
        )
        assertEquals(
            LaunchAppResult.Launched(false),
            stdCoordinator.switchToItem(pairItem, AppLaunchTransitionMode.INSTANT_NONE),
        )
        val quickTarget = SwitcherItemModel(packageName = "com.quick.target", label = "Quick")
        assertTrue(
            stdCoordinator.quickSwitchToPrevious(
                MruRuntimeSnapshot(quickSwitchTarget = quickTarget),
                AppLaunchTransitionMode.INSTANT_NONE,
            ) is QuickSwitchOutcome.Switched,
        )

        assertEquals(
            listOf(
                LaunchCall("SINGLE", "com.example.one", StandardController.LAUNCH_FLAGS, AppLaunchTransitionMode.SYSTEM_DEFAULT),
                LaunchCall(
                    "ADJACENT",
                    "com.example.two",
                    StandardController.ADJACENT_LAUNCH_FLAGS or StandardController.NO_ANIMATION_FLAG,
                    AppLaunchTransitionMode.INSTANT_NONE,
                ),
                LaunchCall(
                    "SINGLE",
                    "com.spotify.music",
                    StandardController.LAUNCH_FLAGS,
                    AppLaunchTransitionMode.SYSTEM_DEFAULT,
                ),
                LaunchCall(
                    "SINGLE",
                    "org.telegram.messenger",
                    StandardController.LAUNCH_FLAGS or StandardController.NO_ANIMATION_FLAG,
                    AppLaunchTransitionMode.INSTANT_NONE,
                ),
                LaunchCall(
                    "ADJACENT",
                    "com.android.chrome",
                    StandardController.ADJACENT_LAUNCH_FLAGS or StandardController.NO_ANIMATION_FLAG,
                    AppLaunchTransitionMode.INSTANT_NONE,
                ),
                LaunchCall(
                    "SINGLE",
                    "com.quick.target",
                    StandardController.LAUNCH_FLAGS or StandardController.NO_ANIMATION_FLAG,
                    AppLaunchTransitionMode.INSTANT_NONE,
                ),
            ),
            strategyCalls,
        )

        // Custom PrivilegedController also receives transitionMode without defaulting to SYSTEM_DEFAULT
        val privCalls = mutableListOf<Triple<String, String, AppLaunchTransitionMode>>()
        val customPriv = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.ShizukuReady
            override val isForceCloseSupported: Boolean = true
            override fun launchApp(packageName: String): LaunchAppResult =
                launchApp(packageName, AppLaunchTransitionMode.SYSTEM_DEFAULT)
            override fun launchApp(packageName: String, transitionMode: AppLaunchTransitionMode): LaunchAppResult {
                privCalls += Triple("SINGLE", packageName, transitionMode)
                return LaunchAppResult.Launched(usedPrivilegedBypass = true)
            }
            override fun launchAppAdjacent(packageName: String): LaunchAppResult =
                launchAppAdjacent(packageName, AppLaunchTransitionMode.SYSTEM_DEFAULT)
            override fun launchAppAdjacent(
                packageName: String,
                transitionMode: AppLaunchTransitionMode,
            ): LaunchAppResult {
                privCalls += Triple("ADJACENT", packageName, transitionMode)
                return LaunchAppResult.Launched(usedPrivilegedBypass = true)
            }
            override fun queryRunningPackages(): Set<String> = emptySet()
            override fun closeApp(packageName: String, taskId: Int?) =
                com.switchr.app.privileged.CloseAppResult.UnsupportedInStandardMode(packageName)
        }
        val privCoordinator = AppSwitcherActionCoordinator(
            sessionId = 2L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = customPriv,
        )
        privCoordinator.switchToItem(pairItem, AppLaunchTransitionMode.INSTANT_NONE)
        privCoordinator.quickSwitchToPrevious(
            MruRuntimeSnapshot(quickSwitchTarget = singleItem),
            AppLaunchTransitionMode.SYSTEM_DEFAULT,
        )
        assertEquals(
            listOf(
                Triple("SINGLE", "org.telegram.messenger", AppLaunchTransitionMode.INSTANT_NONE),
                Triple("ADJACENT", "com.android.chrome", AppLaunchTransitionMode.INSTANT_NONE),
                Triple("SINGLE", "com.spotify.music", AppLaunchTransitionMode.SYSTEM_DEFAULT),
            ),
            privCalls,
        )
    }

    @Test
    fun coordinatorPropagatesUserIdActivityAndNotFoundOnlyForMissingProfile() {
        data class PrivCall(
            val kind: String,
            val pkg: String,
            val userId: Int,
            val activityName: String?,
            val taskId: Int?,
        )

        val calls = mutableListOf<PrivCall>()
        val notFoundLegacy = mutableListOf<String>()
        val notFoundApps = mutableListOf<AppProfileKey>()
        val fakePriv = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.ShizukuReady
            override val isForceCloseSupported: Boolean = true

            override fun launchApp(packageName: String): LaunchAppResult =
                launchApp(packageName, AppLaunchTransitionMode.SYSTEM_DEFAULT, AppProfileKey.PERSONAL_USER_ID, null)

            override fun launchApp(
                packageName: String,
                transitionMode: AppLaunchTransitionMode,
                userId: Int,
                activityName: String?,
            ): LaunchAppResult {
                calls += PrivCall("SINGLE", packageName, userId, activityName, null)
                return if (packageName == "com.missing.work" && userId == 10) {
                    LaunchAppResult.NotFound(packageName)
                } else {
                    LaunchAppResult.Launched(usedPrivilegedBypass = true)
                }
            }

            override fun launchAppAdjacent(packageName: String): LaunchAppResult =
                launchAppAdjacent(packageName, AppLaunchTransitionMode.SYSTEM_DEFAULT, AppProfileKey.PERSONAL_USER_ID, null)

            override fun launchAppAdjacent(
                packageName: String,
                transitionMode: AppLaunchTransitionMode,
                userId: Int,
                activityName: String?,
            ): LaunchAppResult {
                calls += PrivCall("ADJACENT", packageName, userId, activityName, null)
                return LaunchAppResult.Launched(usedPrivilegedBypass = true)
            }

            override fun closeApp(packageName: String, taskId: Int?): com.switchr.app.privileged.CloseAppResult =
                closeApp(packageName, taskId, AppProfileKey.PERSONAL_USER_ID)

            override fun closeApp(
                packageName: String,
                taskId: Int?,
                userId: Int,
            ): com.switchr.app.privileged.CloseAppResult {
                calls += PrivCall("CLOSE", packageName, userId, null, taskId)
                return com.switchr.app.privileged.CloseAppResult.Closed(removedFromRecents = taskId != null)
            }

            override fun queryRunningPackages(): Set<String> = emptySet()
        }

        val coord = AppSwitcherActionCoordinator(
            sessionId = 9L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = fakePriv,
            onPackageNotFound = { notFoundLegacy += it },
            onAppNotFound = { notFoundApps += it },
        )

        val crossProfilePair = SwitcherItemModel(
            packageName = "com.slack",
            activityName = "com.slack.PersonalMain",
            label = "Slack Dual",
            secondaryPackageName = "com.slack",
            userId = 0,
            secondaryUserId = 10,
            isSecondaryWorkProfile = true,
            taskId = 55,
        )
        assertTrue(coord.switchToItem(crossProfilePair, AppLaunchTransitionMode.INSTANT_NONE) is LaunchAppResult.Launched)
        coord.closeItem(crossProfilePair)
        assertTrue(
            coord.switchToApp("com.missing.work", userId = 10) is LaunchAppResult.NotFound,
        )

        assertEquals(
            listOf(
                PrivCall("SINGLE", "com.slack", 0, "com.slack.PersonalMain", null),
                PrivCall("ADJACENT", "com.slack", 10, null, null),
                PrivCall("CLOSE", "com.slack", 0, null, 55),
                PrivCall("CLOSE", "com.slack", 10, null, null),
                PrivCall("SINGLE", "com.missing.work", 10, null, null),
            ),
            calls,
        )
        assertTrue("onPackageNotFound must not fire for work profile u10", notFoundLegacy.isEmpty())
        assertEquals(listOf(AppProfileKey("com.missing.work", 10)), notFoundApps)
    }

    @Test
    fun splitScreenLaunchStrategyHandlesAlreadyMultiWindowFullscreenRejectionPrimaryFailureAndPrivilegedSeam() {
        val actions = mutableListOf<String>()
        var toggleResponse = false
        var active = true
        var capability: PrivilegedCapabilityState = PrivilegedCapabilityState.StandardOnly
        var missingPackages = emptySet<AppProfileKey>()
        var privPairResult: AppPairPrivilegedLaunchResult? = null
        var privSingleResult: SingleAppPrivilegedSplitResult? = null
        val notFound = mutableListOf<AppProfileKey>()

        val fakePrivController = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState
                get() = capability
            override val isForceCloseSupported: Boolean
                get() = capability is PrivilegedCapabilityState.ShizukuReady

            override fun tryLaunchAppPairPrivileged(
                primaryPackageName: String,
                primaryActivityName: String?,
                primaryUserId: Int,
                secondaryPackageName: String,
                secondaryActivityName: String?,
                secondaryUserId: Int,
                transitionMode: AppLaunchTransitionMode,
            ): AppPairPrivilegedLaunchResult? {
                actions += "PRIV_PAIR:${primaryPackageName}@${primaryUserId}+${secondaryPackageName}@${secondaryUserId}:$transitionMode"
                return privPairResult
            }

            override fun tryLaunchSingleAppSplitScreenPrivileged(
                targetPackageName: String,
                targetActivityName: String?,
                targetUserId: Int,
                originPackageName: String?,
                originUserId: Int,
                transitionMode: AppLaunchTransitionMode,
            ): SingleAppPrivilegedSplitResult? {
                val originTok = if (originPackageName != null) "${originPackageName}@$originUserId" else "none"
                actions += "PRIV_SINGLE:${targetPackageName}@${targetUserId}<-${originTok}:$transitionMode"
                return privSingleResult
            }

            override fun launchApp(packageName: String): LaunchAppResult =
                launchApp(packageName, AppLaunchTransitionMode.SYSTEM_DEFAULT)

            override fun launchApp(packageName: String, transitionMode: AppLaunchTransitionMode): LaunchAppResult =
                launchApp(packageName, transitionMode, 0, null)

            override fun launchApp(
                packageName: String,
                transitionMode: AppLaunchTransitionMode,
                userId: Int,
                activityName: String?,
            ): LaunchAppResult {
                actions += "SINGLE:$packageName@$userId:$transitionMode"
                return if (AppProfileKey(packageName, userId) in missingPackages) {
                    LaunchAppResult.NotFound(packageName)
                } else {
                    LaunchAppResult.Launched(usedPrivilegedBypass = false)
                }
            }

            override fun launchAppAdjacent(packageName: String): LaunchAppResult =
                launchAppAdjacent(packageName, AppLaunchTransitionMode.SYSTEM_DEFAULT)

            override fun launchAppAdjacent(packageName: String, transitionMode: AppLaunchTransitionMode): LaunchAppResult =
                launchAppAdjacent(packageName, transitionMode, 0, null)

            override fun launchAppAdjacent(
                packageName: String,
                transitionMode: AppLaunchTransitionMode,
                userId: Int,
                activityName: String?,
            ): LaunchAppResult {
                actions += "ADJACENT:$packageName@$userId:$transitionMode"
                return if (AppProfileKey(packageName, userId) in missingPackages) {
                    LaunchAppResult.NotFound(packageName)
                } else {
                    LaunchAppResult.Launched(usedPrivilegedBypass = false)
                }
            }

            override fun queryRunningPackages(): Set<String> = emptySet()

            override fun closeApp(packageName: String, taskId: Int?): com.switchr.app.privileged.CloseAppResult =
                closeApp(packageName, taskId, AppProfileKey.PERSONAL_USER_ID)

            override fun closeApp(packageName: String, taskId: Int?, userId: Int): com.switchr.app.privileged.CloseAppResult =
                com.switchr.app.privileged.CloseAppResult.UnsupportedInStandardMode(packageName)
        }

        val coordinator = AppSwitcherActionCoordinator(
            sessionId = 9L,
            isSessionActive = { id -> active && id == 9L },
            globalActionPerformer = { action ->
                actions += "GLOBAL:${action.name}"
                toggleResponse
            },
            privilegedController = fakePrivController,
            onAppNotFound = { notFound += it },
        )

        // 1. Pixel 9 Android 17 fullscreen rejection without Shizuku: aborts adjacent launch cleanly (never overwrites screen)
        toggleResponse = false
        val singleFullscreen = coordinator.launchSingleAppInSplitScreen(
            packageName = "org.telegram.messenger",
            isAlreadyMultiWindow = false,
            transitionMode = AppLaunchTransitionMode.INSTANT_NONE,
            userId = 0,
        )
        assertFalse(singleFullscreen.splitEntryConfirmed)
        assertTrue(singleFullscreen.primaryResult is LaunchAppResult.FailedSafe)
        assertNull(singleFullscreen.secondaryResult)
        assertEquals(
            SplitScreenDegradationReason.TOGGLE_SPLIT_REJECTED_FROM_FULLSCREEN,
            singleFullscreen.degradationReason,
        )
        assertEquals(listOf("GLOBAL:TOGGLE_SPLIT_SCREEN"), actions)

        // 1b. App Pair fullscreen rejection without Shizuku: launches primary, aborts secondary (never overwrites primary!)
        actions.clear()
        val okPair = SwitcherItemModel(
            packageName = "com.primary",
            label = "Primary + Secondary",
            isPinned = true,
            secondaryPackageName = "com.secondary",
            userId = 0,
            secondaryUserId = 10,
            isSecondaryWorkProfile = true,
        )
        val abortedPairFullscreen = coordinator.launchAppPairInSplitScreen(
            item = okPair,
            isAlreadyMultiWindow = false,
            transitionMode = AppLaunchTransitionMode.INSTANT_NONE,
        )
        assertTrue(abortedPairFullscreen.primaryResult is LaunchAppResult.Launched)
        assertNull(abortedPairFullscreen.secondaryResult)
        assertFalse(abortedPairFullscreen.splitEntryConfirmed)
        assertEquals(
            SplitScreenDegradationReason.TOGGLE_SPLIT_REJECTED_FROM_FULLSCREEN,
            abortedPairFullscreen.degradationReason,
        )
        assertEquals(
            listOf(
                "SINGLE:com.primary@0:INSTANT_NONE",
                "GLOBAL:TOGGLE_SPLIT_SCREEN",
            ),
            actions,
        )

        // 2. Already in multi-window: skips TOGGLE_SPLIT_SCREEN (does not collapse split) and launches adjacent directly
        actions.clear()
        val singleInSplit = coordinator.launchSingleAppInSplitScreen(
            packageName = "org.telegram.messenger",
            isAlreadyMultiWindow = true,
            userId = 10,
        )
        assertTrue(singleInSplit.splitEntryConfirmed)
        assertEquals(SplitScreenDegradationReason.NONE, singleInSplit.degradationReason)
        assertEquals(listOf("ADJACENT:org.telegram.messenger@10:SYSTEM_DEFAULT"), actions)

        // 3. App Pair with missing primary aborts BEFORE toggle-split or adjacent launch
        actions.clear()
        notFound.clear()
        missingPackages = setOf(AppProfileKey("com.missing", 0))
        val pair = SwitcherItemModel(
            packageName = "com.missing",
            label = "Missing + Work",
            isPinned = true,
            secondaryPackageName = "com.slack",
            userId = 0,
            secondaryUserId = 10,
            isSecondaryWorkProfile = true,
        )
        val abortedPair = coordinator.launchAppPairInSplitScreen(pair, isAlreadyMultiWindow = false)
        assertEquals(SplitScreenDegradationReason.PRIMARY_LAUNCH_FAILED, abortedPair.degradationReason)
        assertNull(abortedPair.secondaryResult)
        assertEquals(listOf("SINGLE:com.missing@0:SYSTEM_DEFAULT"), actions)
        assertEquals(listOf(AppProfileKey("com.missing", 0)), notFound)

        // 4. ShizukuReady privileged AppPair & SingleApp split seams short-circuit with origin propagation
        actions.clear()
        missingPackages = emptySet()
        capability = PrivilegedCapabilityState.ShizukuReady
        privPairResult = AppPairPrivilegedLaunchResult(
            primaryResult = LaunchAppResult.Launched(usedPrivilegedBypass = true),
            secondaryResult = LaunchAppResult.Launched(usedPrivilegedBypass = true),
            splitConfirmed = true,
        )
        val crossProfilePair = SwitcherItemModel(
            packageName = "com.slack",
            label = "Slack Personal + Work",
            isPinned = true,
            secondaryPackageName = "com.slack",
            userId = 0,
            secondaryUserId = 10,
            isSecondaryWorkProfile = true,
        )
        val privOutcome = coordinator.launchAppPairInSplitScreen(crossProfilePair, isAlreadyMultiWindow = false)
        assertTrue(privOutcome.usedPrivilegedSplit)
        assertTrue(privOutcome.splitEntryConfirmed)
        assertEquals(SplitScreenDegradationReason.NONE, privOutcome.degradationReason)
        assertEquals(listOf("PRIV_PAIR:com.slack@0+com.slack@10:SYSTEM_DEFAULT"), actions)

        actions.clear()
        privSingleResult = SingleAppPrivilegedSplitResult(
            targetResult = LaunchAppResult.Launched(usedPrivilegedBypass = true),
            splitConfirmed = true,
        )
        val privSingleOutcome = coordinator.launchSingleAppInSplitScreen(
            packageName = "com.slack",
            isAlreadyMultiWindow = false,
            userId = 10,
            originPackageName = "com.origin",
            originUserId = 0,
        )
        assertTrue(privSingleOutcome.usedPrivilegedSplit)
        assertTrue(privSingleOutcome.splitEntryConfirmed)
        assertEquals(SplitScreenDegradationReason.NONE, privSingleOutcome.degradationReason)
        assertEquals(listOf("PRIV_SINGLE:com.slack@10<-com.origin@0:SYSTEM_DEFAULT"), actions)

        // 5. Disconnected session fails closed immediately
        actions.clear()
        active = false
        val disconnected = coordinator.launchAppPairInSplitScreen(crossProfilePair)
        assertEquals(SplitScreenDegradationReason.SERVICE_DISCONNECTED, disconnected.degradationReason)
        assertTrue(actions.isEmpty())
    }
}
