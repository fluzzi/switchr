@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.switchr.app.service

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.service.notification.NotificationListenerService
import android.view.View
import android.view.WindowManager
import com.switchr.app.iconpack.AppFilterXmlOrigin
import com.switchr.app.iconpack.AppIconOverride
import com.switchr.app.iconpack.IconCacheMetrics
import com.switchr.app.iconpack.IconPackInfo
import com.switchr.app.iconpack.IconPackRepository
import com.switchr.app.iconpack.IconPackRuntimeSnapshot
import com.switchr.app.iconpack.NormalizedComponent
import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.HostedAppIdentityResolver
import com.switchr.app.model.WebApkIdentityResolver
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherRenderState
import com.switchr.app.mru.CatalogSnapshot
import com.switchr.app.mru.ImePackageResolver
import com.switchr.app.mru.LaunchableAppCatalog
import com.switchr.app.mru.LaunchableAppInfo
import com.switchr.app.mru.MruEngine
import com.switchr.app.mru.MruEntry
import com.switchr.app.mru.MruPersistedState
import com.switchr.app.mru.MruPersistenceStore
import com.switchr.app.mru.MruRuntimeCommand
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.PinnedAppsConfig
import com.switchr.app.mru.PinnedItemSpec
import com.switchr.app.mru.PrivilegedMruSyncCoordinator
import com.switchr.app.mru.SystemGlobalAction
import com.switchr.app.mru.TriggerMruSyncCoordinator
import com.switchr.app.mru.UsageResumeEvent
import com.switchr.app.mru.UsageStatsGateway
import com.switchr.app.mru.UsageStatsPermissionState
import com.switchr.app.privileged.CloseAppResult
import com.switchr.app.privileged.LaunchAppResult
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.PrivilegedConfigRepository
import com.switchr.app.privileged.PrivilegedController
import com.switchr.app.privileged.RunningTasksSnapshot
import com.switchr.app.privileged.ShizukuBackendKind
import com.switchr.app.privileged.ShizukuController
import com.switchr.app.privileged.ShizukuDiagnosticsSnapshot
import com.switchr.app.render.DeterministicInertialScroller
import com.switchr.app.render.FrameClockDriver
import com.switchr.app.render.FrameTickCallback
import com.switchr.app.render.GestureTimerScheduler
import com.switchr.app.render.NoOpSwitcherRenderer
import com.switchr.app.render.OverlayTouchListener
import com.switchr.app.render.SlidebarViewportSnapshot
import com.switchr.app.render.SwitcherActionExecutor
import com.switchr.app.render.SlideVerticalAction
import com.switchr.app.render.SlideVisualPreset
import com.switchr.app.render.SwitcherClock
import com.switchr.app.render.SwitcherConfig
import com.switchr.app.render.SwitcherGesturePhase
import com.switchr.app.render.SwitcherRenderer
import com.switchr.app.render.SwitcherRuntimeHub
import com.switchr.app.render.SwitcherSessionCoordinator
import com.switchr.app.render.SwitcherTelemetryState
import com.switchr.app.render.TimerToken
import com.switchr.app.mru.AppSwitcherActionCoordinator
import com.switchr.app.privileged.StandardController
import com.switchr.app.trigger.BackCoexistenceMode
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.EdgeSwipeCapture
import com.switchr.app.trigger.EdgeTriggerConfig
import com.switchr.app.trigger.EdgeTriggerConfigRepository
import com.switchr.app.trigger.EdgeTriggerOverlayCoordinator
import com.switchr.app.trigger.EdgeTriggerPersistenceSnapshot
import com.switchr.app.trigger.EdgeTriggerRuntimeHub
import com.switchr.app.trigger.ExtendedBackDelegationMode
import com.switchr.app.trigger.ForegroundResolutionCoordinator
import com.switchr.app.trigger.ObservedWindow
import com.switchr.app.trigger.OverlayApplyOutcome
import com.switchr.app.trigger.OverlayStripPlatformBridge
import com.switchr.app.trigger.PendingLaunchState
import com.switchr.app.trigger.PinnedSetBinding
import com.switchr.app.trigger.ScreenRect
import com.switchr.app.trigger.SplitScreenVisibleAppsTracker
import com.switchr.app.trigger.SwipeTargetZone
import com.switchr.app.trigger.VerticalHitZone
import com.switchr.app.trigger.WindowEnvironmentSnapshot
import com.switchr.app.trigger.WindowKind
import com.switchr.app.trigger.WindowPackageTracker
import com.switchr.app.trigger.WindowSnapshotAnalyzer
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwitchrAccessibilityServiceTest {

    private class RecordingRenderer(
        private val throwOnDismiss: Boolean = false,
    ) : SwitcherRenderer {
        override var currentState: SwitcherRenderState = SwitcherRenderState()
            private set

        var dismissCallCount: Int = 0
            private set

        override fun render(state: SwitcherRenderState) {
            currentState = state
        }

        override fun triggerQuickFlipFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) = Unit

        override fun dismiss() {
            dismissCallCount++
            if (throwOnDismiss) {
                throw IllegalStateException("WindowManager detached during dismiss")
            }
            currentState = SwitcherRenderState()
        }
    }

    private fun createCoordinator(
        stateFlow: MutableStateFlow<ServiceConnectionState> = MutableStateFlow(ServiceConnectionState()),
        sessionCounter: AtomicLong = AtomicLong(0L),
        renderer: RecordingRenderer = RecordingRenderer(),
        errors: MutableList<Pair<String, Exception>> = mutableListOf(),
    ): AccessibilitySessionCoordinator = AccessibilitySessionCoordinator(
        ownPackageName = "com.switchr.app",
        renderer = renderer,
        stateFlow = stateFlow,
        nextSessionId = { sessionCounter.incrementAndGet() },
        onErrorLogger = { msg, ex -> errors += msg to ex },
    )

    @Test
    fun happyPathUpdatesForegroundPackageOnlyAfterConnect() {
        val stateFlow = MutableStateFlow(ServiceConnectionState())
        val coordinator = createCoordinator(stateFlow = stateFlow)

        assertFalse(stateFlow.value.isConnected)
        assertEquals(0L, stateFlow.value.sessionId)

        // Pre-connect event must be ignored
        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "org.telegram.messenger",
        )
        assertNull(stateFlow.value.lastForegroundPackage)
        assertFalse(stateFlow.value.isConnected)

        coordinator.onConnected()
        assertTrue(stateFlow.value.isConnected)
        assertEquals(1L, stateFlow.value.sessionId)

        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "org.telegram.messenger",
        )
        assertEquals("org.telegram.messenger", stateFlow.value.lastForegroundPackage)
    }

    @Test
    fun eventAfterDisconnectIsIgnoredAndReconnectRestoresLiveness() {
        val stateFlow = MutableStateFlow(ServiceConnectionState())
        val coordinator = createCoordinator(stateFlow = stateFlow)

        coordinator.onConnected()
        assertTrue(stateFlow.value.isConnected)

        coordinator.onDisconnected()
        assertFalse(stateFlow.value.isConnected)
        assertNull(stateFlow.value.lastForegroundPackage)

        // Event after disconnect must be ignored
        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "org.signal.android",
        )
        assertFalse(stateFlow.value.isConnected)
        assertNull(stateFlow.value.lastForegroundPackage)

        // Reconnect restores liveness with higher sessionId
        coordinator.onConnected()
        assertTrue(stateFlow.value.isConnected)
        assertEquals(2L, stateFlow.value.sessionId)

        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "org.signal.android",
        )
        assertEquals("org.signal.android", stateFlow.value.lastForegroundPackage)
    }

    @Test
    fun doubleTeardownIsIdempotentAndRendererExceptionDoesNotPropagate() {
        val stateFlow = MutableStateFlow(ServiceConnectionState())
        val failingRenderer = RecordingRenderer(throwOnDismiss = true)
        val loggedErrors = mutableListOf<Pair<String, Exception>>()
        val coordinator = createCoordinator(
            stateFlow = stateFlow,
            renderer = failingRenderer,
            errors = loggedErrors,
        )

        coordinator.onConnected()
        assertTrue(stateFlow.value.isConnected)

        // First teardown (simulating onUnbind)
        coordinator.onDisconnected()
        assertFalse(stateFlow.value.isConnected)
        assertEquals(1, failingRenderer.dismissCallCount)
        assertEquals(1, loggedErrors.size)

        // Second teardown (simulating onDestroy)
        coordinator.onDisconnected()
        assertFalse(stateFlow.value.isConnected)
        assertEquals(2, failingRenderer.dismissCallCount)
        assertEquals(2, loggedErrors.size)
    }

    @Test
    fun overlappingInstanceTeardownDoesNotClobberNewSessionState() {
        val sharedState = MutableStateFlow(ServiceConnectionState())
        val sharedCounter = AtomicLong(0L)
        val renderer1 = RecordingRenderer()
        val renderer2 = RecordingRenderer()

        val coord1 = createCoordinator(
            stateFlow = sharedState,
            sessionCounter = sharedCounter,
            renderer = renderer1,
        )
        val coord2 = createCoordinator(
            stateFlow = sharedState,
            sessionCounter = sharedCounter,
            renderer = renderer2,
        )

        coord1.onConnected()
        assertEquals(1L, sharedState.value.sessionId)

        // OS starts new service instance before old one finishes onDestroy
        coord2.onConnected()
        assertEquals(2L, sharedState.value.sessionId)
        assertTrue(sharedState.value.isConnected)

        // Late teardown from old instance must dismiss renderer1 but preserve coord2's active session
        coord1.onDisconnected()
        assertEquals(1, renderer1.dismissCallCount)
        assertEquals(0, renderer2.dismissCallCount)
        assertTrue(sharedState.value.isConnected)
        assertEquals(2L, sharedState.value.sessionId)

        // Stale event sent to coord1 is ignored, while coord2 remains active
        coord1.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "com.stale.app",
        )
        assertNull(sharedState.value.lastForegroundPackage)

        coord2.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "com.android.chrome",
        )
        assertEquals("com.android.chrome", sharedState.value.lastForegroundPackage)

        // Teardown of active coord2 resets state cleanly
        coord2.onDisconnected()
        assertEquals(ServiceConnectionState(), sharedState.value)
    }

    @Test
    fun ignoresOwnPackageBlankNamesAndNonWindowStateEvents() {
        val stateFlow = MutableStateFlow(ServiceConnectionState())
        val coordinator = createCoordinator(stateFlow = stateFlow)

        coordinator.onConnected()
        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "com.switchr.app",
        )
        assertNull(stateFlow.value.lastForegroundPackage)

        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            "   ",
        )
        assertNull(stateFlow.value.lastForegroundPackage)

        coordinator.onEvent(
            AccessibilitySessionCoordinator.WINDOW_STATE_CHANGED_EVENT_TYPE,
            null,
        )
        assertNull(stateFlow.value.lastForegroundPackage)

        // TYPE_WINDOWS_CHANGED (0x00400000) must not overwrite lastForegroundPackage
        coordinator.onEvent(0x00400000, "com.android.systemui")
        assertNull(stateFlow.value.lastForegroundPackage)
    }

    @Test
    fun companionObjectHoldsZeroContextServiceOrViewReferences() {
        SwitchrAccessibilityService.debugTraceHub.setEnabled(true)
        SwitchrAccessibilityService.debugTraceHub.record(
            uptimeMs = 123L,
            kind = DebugTraceEventKind.WIN_EVENT,
            message = "reflection-check",
        )
        try {
            SwitchrAccessibilityService.mruRuntimeHub.publishSnapshot(
                MruRuntimeSnapshot(
                    isHydrated = true,
                    currentExternalForegroundPackage = "org.telegram.messenger",
                    quickSwitchTarget = SwitcherItemModel(packageName = "com.android.chrome", label = "Chrome"),
                    mruHistory = listOf(MruEntry(packageName = "org.telegram.messenger", lastActiveEpochMs = 1000L)),
                    pinnedApps = PinnedAppsConfig(sharedPinned = listOf(PinnedItemSpec("com.android.chrome"))),
                    pinnedSetBinding = PinnedSetBinding.PER_EDGE,
                    blacklistedPackages = setOf("com.bad.app"),
                    edgeExclusions = mapOf("org.telegram.messenger" to EdgeExclusionMode.LEFT_ONLY),
                    installedLaunchableCount = 2,
                    usageStatsPermission = UsageStatsPermissionState.GRANTED,
                    leftSwitcherItems = listOf(SwitcherItemModel(packageName = "com.android.chrome", label = "Chrome", isPinned = true)),
                    rightSwitcherItems = listOf(SwitcherItemModel(packageName = "com.android.chrome", label = "Chrome", isPinned = true)),
                ),
            )
            SwitchrAccessibilityService.iconPackRuntimeHub.publishSnapshot(
                IconPackRuntimeSnapshot(
                    isHydrated = true,
                    activePackPackageName = "com.example.pack",
                    activePackInfo = IconPackInfo("com.example.pack", "Example Pack", versionCode = 3L),
                    installedPacks = listOf(IconPackInfo("com.example.pack", "Example Pack", versionCode = 3L)),
                    themedMonochromeFallback = true,
                    activeFilterXmlOrigin = AppFilterXmlOrigin.RES_XML,
                    activeFilterItemCount = 42,
                    overrides = mapOf(
                        NormalizedComponent("com.android.chrome", "com.google.android.apps.chrome.Main") to
                            AppIconOverride.CustomPackDrawable("com.example.pack", "chrome_alt"),
                    ),
                    resolvedAccentsByPackage = mapOf("com.android.chrome" to 0xFF336699.toInt()),
                    cacheMetrics = IconCacheMetrics(ramHits = 5L, diskHits = 2L),
                    generation = 7L,
                ),
            )
            SwitchrAccessibilityService.runtimeHub.publishPersistenceSnapshot(
                EdgeTriggerPersistenceSnapshot(
                    isHydrated = true,
                    isPersistenceDegraded = false,
                    onboardingCompleted = true,
                ),
            )
            SwitchrAccessibilityService.switcherRuntimeHub.publishConfig(
                SwitcherConfig(
                    slidePreset = SlideVisualPreset.FROSTED_GLASS,
                    swipeDownAction = SlideVerticalAction.RECENTS,
                    swipeUpAction = SlideVerticalAction.LOCK_SCREEN,
                    liveSwitchingEnabled = true,
                    bottomUpOrder = true,
                    quickFlipEnabled = true,
                    overlayOpacity = 0.85f,
                    slidebarDwellMs = 420L,
                    dynamicAppAccentEnabled = false,
                    slidebarTransitionAnimationEnabled = false,
                    slidebarHomeButtonEnabled = false,
                    thumbAnchorEnabled = false,
                    debugTracingEnabled = true,
                ),
            )
            SwitchrAccessibilityService.switcherRuntimeHub.publishPrivilegedCapability(
                PrivilegedCapabilityState.Degraded("shizuku_binder_died"),
            )
            SwitchrAccessibilityService.switcherRuntimeHub.publishTelemetry(
                SwitcherTelemetryState(
                    isHydrated = true,
                    activePhase = SwitcherGesturePhase.SLIDE_ACTIVE,
                    activeMode = com.switchr.app.model.SwitcherMode.SLIDE,
                    quickFlipCommits = 2,
                    slideCommits = 3,
                    lastActionSummary = "COMMIT -> com.android.chrome",
                ),
            )
            assertTrue(SwitchrAccessibilityService.triggerPersistenceState.value.onboardingCompleted)
            assertTrue(
                SwitchrAccessibilityService.privilegedCapabilityState.value is PrivilegedCapabilityState.Degraded,
            )
            assertTrue(SwitchrAccessibilityService.debugTraceState.value.enabled)
            assertEquals(1, SwitchrAccessibilityService.debugTraceState.value.entries.size)
            assertTrue(
                SwitchrAccessibilityService.dispatchMruCommand(
                    MruRuntimeCommand.PerformGlobalAction(SystemGlobalAction.HOME),
                ),
            )

            val staticFields = SwitchrAccessibilityService::class.java.declaredFields
                .filter { Modifier.isStatic(it.modifiers) }
            val forbiddenTypes = listOf(
                Context::class.java,
                Activity::class.java,
                AccessibilityService::class.java,
                SwitchrAccessibilityService::class.java,
                View::class.java,
                WindowManager::class.java,
                MruEngine::class.java,
                IconPackRepository::class.java,
                EdgeTriggerConfigRepository::class.java,
                com.switchr.app.render.SwitcherConfigRepository::class.java,
                ShizukuController::class.java,
                PrivilegedConfigRepository::class.java,
                Bitmap::class.java,
                Drawable::class.java,
            )

            val visited = IdentityHashMap<Any, Boolean>()
            val queue = ArrayDeque<Pair<String, Any>>()

            for (field in staticFields) {
                for (forbidden in forbiddenTypes) {
                    assertFalse(
                        "Static/companion field ${field.name} must not retain ${forbidden.simpleName}",
                        forbidden.isAssignableFrom(field.type),
                    )
                }
                if (runCatching { field.isAccessible = true }.isSuccess) {
                    val value = field.get(null)
                    if (value != null && visited.put(value, true) == null) {
                        queue.addLast(field.name to value)
                    }
                }
            }

            while (queue.isNotEmpty()) {
                val (path, instance) = queue.removeFirst()
                val runtimeClass = instance.javaClass
                for (forbidden in forbiddenTypes) {
                    assertFalse(
                        "Reachable static graph at '$path' (${runtimeClass.name}) must not retain ${forbidden.simpleName}",
                        forbidden.isAssignableFrom(runtimeClass),
                    )
                }
                if (instance is String || instance is Number || instance is Boolean || instance is Enum<*> || instance is Class<*>) {
                    continue
                }
                if (instance is StateFlow<*>) {
                    val flowValue = instance.value
                    if (flowValue != null && visited.put(flowValue, true) == null) {
                        queue.addLast("$path.value" to flowValue)
                    }
                }
                if (runtimeClass.name.startsWith("com.switchr.app.")) {
                    var cls: Class<*>? = runtimeClass
                    while (cls != null && cls.name.startsWith("com.switchr.app.")) {
                        for (nestedField in cls.declaredFields) {
                            if (Modifier.isStatic(nestedField.modifiers)) continue
                            for (forbidden in forbiddenTypes) {
                                assertFalse(
                                    "Nested field $path.${nestedField.name} must not declare ${forbidden.simpleName}",
                                    forbidden.isAssignableFrom(nestedField.type),
                                )
                            }
                            if (runCatching { nestedField.isAccessible = true }.isSuccess) {
                                val nestedVal = nestedField.get(instance)
                                if (nestedVal != null && visited.put(nestedVal, true) == null) {
                                    queue.addLast("$path.${nestedField.name}" to nestedVal)
                                }
                            }
                        }
                        cls = cls.superclass
                    }
                }
            }
        } finally {
            SwitchrAccessibilityService.clearDebugTrace()
            SwitchrAccessibilityService.switcherRuntimeHub.publishConfig(SwitcherConfig())
        }
    }

    @Test
    fun overlappingSessionTeardownDoesNotClobberTriggerDiagnosticsOrLastExternalPackage() {
        val hub = EdgeTriggerRuntimeHub(ownPackageName = "com.switchr.app")
        hub.updateConfig {
            it.copy(
                coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
                extendedBackDelegationMode = ExtendedBackDelegationMode.RIGHT_ONLY,
            )
        }

        var bridge1DetachCalls = 0
        val bridge1 = object : OverlayStripPlatformBridge {
            override fun applyOverlayState(
                config: EdgeTriggerConfig,
                env: WindowEnvironmentSnapshot,
                evaluation: com.switchr.app.trigger.EdgeTriggerEvaluation,
            ): OverlayApplyOutcome = OverlayApplyOutcome()

            override fun detachViews() {
                bridge1DetachCalls++
            }
        }

        var bridge2DetachCalls = 0
        val bridge2 = object : OverlayStripPlatformBridge {
            override fun applyOverlayState(
                config: EdgeTriggerConfig,
                env: WindowEnvironmentSnapshot,
                evaluation: com.switchr.app.trigger.EdgeTriggerEvaluation,
            ): OverlayApplyOutcome = OverlayApplyOutcome()

            override fun detachViews() {
                bridge2DetachCalls++
            }
        }

        var session1BackCalls = 0
        var session2BackCalls = 0
        val screen = ScreenRect(0, 0, 1080, 2424)
        hub.onSessionConnected(sessionId = 1L)
        val coord1 = EdgeTriggerOverlayCoordinator(
            sessionId = 1L,
            ownPackageName = "com.switchr.app",
            runtimeHub = hub,
            bridge = bridge1,
            onDelegatedBack = {
                session1BackCalls++
                true
            },
        )
        coord1.evaluateAndApply(
            env = WindowEnvironmentSnapshot(
                screenBounds = screen,
                density = 2.625f,
                foregroundAppPackage = "org.telegram.messenger",
                isImeVisible = false,
                imeBounds = null,
                isFullscreen = false,
            ),
            config = hub.configFlow.value,
        )
        assertEquals("org.telegram.messenger", hub.diagnosticsFlow.value.lastExternalForegroundPackage)
        assertEquals(ExtendedBackDelegationMode.RIGHT_ONLY, hub.diagnosticsFlow.value.extendedBackDelegationMode)
        assertTrue(hub.diagnosticsFlow.value.rightStrip.delegatedBackZones.isNotEmpty())
        assertTrue(hub.diagnosticsFlow.value.leftStrip.delegatedBackZones.isEmpty())

        // Switching to Switchr's MainActivity keeps lastExternalForegroundPackage intact
        coord1.evaluateAndApply(
            env = WindowEnvironmentSnapshot(
                screenBounds = screen,
                density = 2.625f,
                foregroundAppPackage = "com.switchr.app",
                isImeVisible = false,
                imeBounds = null,
                isFullscreen = false,
            ),
            config = hub.configFlow.value,
        )
        assertEquals("com.switchr.app", hub.diagnosticsFlow.value.foregroundAppPackage)
        assertEquals("org.telegram.messenger", hub.diagnosticsFlow.value.lastExternalForegroundPackage)

        // New service instance connects before old instance tears down
        hub.onSessionConnected(sessionId = 2L)
        val coord2 = EdgeTriggerOverlayCoordinator(
            sessionId = 2L,
            ownPackageName = "com.switchr.app",
            runtimeHub = hub,
            bridge = bridge2,
            onDelegatedBack = {
                session2BackCalls++
                true
            },
        )
        coord2.evaluateAndApply(
            env = WindowEnvironmentSnapshot(
                screenBounds = screen,
                density = 2.625f,
                foregroundAppPackage = "com.android.chrome",
                isImeVisible = false,
                imeBounds = null,
                isFullscreen = false,
            ),
            config = hub.configFlow.value,
        )

        // Stale swipe from session 1 must NOT trigger delegated Back or increment session 2 counters
        coord1.onSwipeCaptured(
            capture = EdgeSwipeCapture(
                edge = EdgeSide.RIGHT,
                targetZone = SwipeTargetZone.DELEGATED_BACK,
                touchYRatioInScreen = 0.85f,
                touchYRatioInStrip = 0.5f,
                verticalZone = VerticalHitZone.CENTER,
                inwardDeltaXPx = 50f,
                durationMs = 40L,
            ),
            role = com.switchr.app.trigger.EdgeRole.SLIDE,
        )
        assertEquals(0, session1BackCalls)
        assertEquals(0, session2BackCalls)
        assertEquals(0, hub.diagnosticsFlow.value.delegatedBackSwipes)

        // Late teardown of session 1 detaches bridge1 without clobbering session 2 diagnostics
        assertFalse(hub.isCurrentActiveSession(1L))
        assertTrue(hub.isCurrentActiveSession(2L))
        coord1.teardown()
        hub.onSessionDisconnected(1L)

        assertEquals(1, bridge1DetachCalls)
        assertEquals(0, bridge2DetachCalls)
        assertTrue(hub.diagnosticsFlow.value.isServiceConnected)
        assertEquals(2L, hub.diagnosticsFlow.value.sessionId)
        assertEquals("com.android.chrome", hub.diagnosticsFlow.value.foregroundAppPackage)
        assertEquals("com.android.chrome", hub.diagnosticsFlow.value.lastExternalForegroundPackage)
        assertEquals(BackCoexistenceMode.EXTENDED_ABOVE_200DP, hub.diagnosticsFlow.value.coexistenceMode)
        assertEquals(ExtendedBackDelegationMode.RIGHT_ONLY, hub.diagnosticsFlow.value.extendedBackDelegationMode)

        // Active session 2 teardown resets diagnostics and lastExternalForegroundPackage cleanly
        coord2.teardown()
        hub.onSessionDisconnected(2L)
        assertEquals(1, bridge2DetachCalls)
        assertFalse(hub.diagnosticsFlow.value.isServiceConnected)
        assertNull(hub.diagnosticsFlow.value.lastExternalForegroundPackage)
        assertEquals(0, hub.diagnosticsFlow.value.delegatedBackSwipes)
    }

    @Test
    fun dispatchMruCommandDeliversBufferedCommandsWithoutBlocking() = runTest {
        val received = mutableListOf<MruRuntimeCommand>()
        val collectorJob = launch {
            SwitchrAccessibilityService.mruRuntimeHub.commandsFlow
                .take(4)
                .toList(received)
        }
        advanceUntilIdle()

        val sent = listOf(
            MruRuntimeCommand.PerformGlobalAction(SystemGlobalAction.HOME),
            MruRuntimeCommand.QuickSwitchPrevious,
            MruRuntimeCommand.SwitchToPackage("com.android.chrome"),
            MruRuntimeCommand.LaunchAdjacentPackage("org.telegram.messenger", requestSplitScreenFirst = true),
        )
        for (cmd in sent) {
            assertTrue(SwitchrAccessibilityService.dispatchMruCommand(cmd))
        }
        advanceUntilIdle()
        collectorJob.join()

        assertEquals(sent, received)
    }

    @Test
    fun triggerMruSyncCoordinatorEnforcesDataStoreAuthorityAcrossBothEdgesOnColdStart() = runTest {
        var persistedState = MruPersistedState(
            mruEntries = listOf(MruEntry("org.telegram.messenger", lastActiveEpochMs = 1000L)),
            pinnedSetBinding = PinnedSetBinding.PER_EDGE,
            edgeExclusions = mapOf("org.telegram.messenger" to EdgeExclusionMode.RIGHT_ONLY),
        )
        var writeStateCount = 0
        val persistence = object : MruPersistenceStore {
            override suspend fun readState(): MruPersistedState = persistedState
            override suspend fun writeState(state: MruPersistedState) {
                writeStateCount++
                persistedState = state
            }
            override suspend fun writeMruEntries(entries: List<MruEntry>) {
                persistedState = persistedState.copy(mruEntries = entries)
            }
        }
        val syncSupervisor = SupervisorJob(coroutineContext[Job])
        val syncScope = CoroutineScope(coroutineContext + syncSupervisor)
        val engine = MruEngine(
            catalog = object : LaunchableAppCatalog {
                override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot(
                    mapOf("org.telegram.messenger" to LaunchableAppInfo("org.telegram.messenger", label = "Telegram")),
                )
            },
            imeResolver = object : ImePackageResolver {
                override fun queryImePackages(): Set<String> = emptySet()
            },
            usageStatsGateway = object : UsageStatsGateway {
                override fun checkPermission(): UsageStatsPermissionState = UsageStatsPermissionState.DENIED
                override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()
            },
            persistence = persistence,
            engineScope = syncScope,
        )

        val hub = EdgeTriggerRuntimeHub(ownPackageName = "com.switchr.app")
        assertEquals(emptyMap<String, EdgeExclusionMode>(), hub.configFlow.value.appExclusions)
        assertEquals(PinnedSetBinding.SHARED, hub.configFlow.value.leftEdge.pinnedSetBinding)
        assertEquals(PinnedSetBinding.SHARED, hub.configFlow.value.rightEdge.pinnedSetBinding)

        val syncJob = TriggerMruSyncCoordinator.start(
            scope = syncScope,
            mruEngine = engine,
            triggerHub = hub,
            isSessionValid = { true },
        )
        try {
            advanceUntilIdle()

            // Cold start must NOT overwrite DataStore with hub defaults; instead DataStore seeds BOTH edges.
            assertEquals(0, writeStateCount)
            assertEquals(mapOf("org.telegram.messenger" to EdgeExclusionMode.RIGHT_ONLY), persistedState.edgeExclusions)
            assertEquals(PinnedSetBinding.PER_EDGE, persistedState.pinnedSetBinding)
            assertEquals(mapOf("org.telegram.messenger" to EdgeExclusionMode.RIGHT_ONLY), hub.configFlow.value.appExclusions)
            assertEquals(PinnedSetBinding.PER_EDGE, hub.configFlow.value.leftEdge.pinnedSetBinding)
            assertEquals(PinnedSetBinding.PER_EDGE, hub.configFlow.value.rightEdge.pinnedSetBinding)

            // Subsequent hub update propagates cleanly to MruEngine and DataStore.
            hub.updateConfig {
                it.copy(
                    leftEdge = it.leftEdge.copy(pinnedSetBinding = PinnedSetBinding.SHARED),
                    rightEdge = it.rightEdge.copy(pinnedSetBinding = PinnedSetBinding.SHARED),
                )
            }
            advanceUntilIdle()

            assertEquals(PinnedSetBinding.SHARED, engine.state.value.pinnedSetBinding)
            assertEquals(PinnedSetBinding.SHARED, persistedState.pinnedSetBinding)
        } finally {
            syncJob.cancel()
            engine.close()
            syncSupervisor.cancelAndJoin()
        }
    }

    @Test
    fun iconPackHubRemainsLiveAcrossTriggerSessionDisconnect() {
        val snapshot = IconPackRuntimeSnapshot(
            isHydrated = true,
            activePackPackageName = "com.example.pack",
            installedPacks = listOf(IconPackInfo("com.example.pack", "Example Pack", 1L)),
            resolvedAccentsByPackage = mapOf("com.android.chrome" to 0xFF123456.toInt()),
            generation = 4L,
        )
        SwitchrAccessibilityService.iconPackRuntimeHub.publishSnapshot(snapshot)

        val hub = EdgeTriggerRuntimeHub(ownPackageName = "com.switchr.app")
        hub.onSessionConnected(sessionId = 9L)
        hub.onSessionDisconnected(closingSessionId = 9L)

        assertFalse(hub.diagnosticsFlow.value.isServiceConnected)
        assertTrue(SwitchrAccessibilityService.iconPackState.value.isHydrated)
        assertEquals("com.example.pack", SwitchrAccessibilityService.iconPackState.value.activePackPackageName)
        assertEquals(
            0xFF123456.toInt(),
            SwitchrAccessibilityService.iconPackState.value.resolvedAccentsByPackage["com.android.chrome"],
        )
    }

    @Test
    fun switcherSessionCoordinatorIsolatesStaleSessionAndCleansUpOnTeardown() {
        var activeSessionId = 1L
        val triggerHub = EdgeTriggerRuntimeHub(ownPackageName = "com.switchr.app")
        triggerHub.onSessionConnected(sessionId = 1L)
        val switcherHub = SwitcherRuntimeHub()
        val renderer = NoOpSwitcherRenderer()
        val launched = mutableListOf<String>()
        var backCalls = 0
        var nowMs = 100L
        val clock = SwitcherClock { nowMs }
        val actionCoord = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { id -> id == activeSessionId },
            globalActionPerformer = { true },
            privilegedController = StandardController(
                object : com.switchr.app.privileged.AppLaunchStrategy {
                    override fun resolveLaunchTarget(packageName: String): Any = packageName
                    override fun startResolvedTarget(target: Any, flags: Int) {
                        launched += target as String
                    }
                },
            ),
        )
        val frameDriver = object : FrameClockDriver {
            override var isRunning: Boolean = false
            override fun start(callback: FrameTickCallback) { isRunning = true }
            override fun stop() { isRunning = false }
        }
        val scheduler = object : GestureTimerScheduler {
            override fun scheduleAt(token: TimerToken, uptimeMs: Long) = Unit
            override fun cancel(token: TimerToken) = Unit
            override fun cancelAll() = Unit
        }
        val mruSnap = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = "com.app.zero",
            quickSwitchTarget = SwitcherItemModel(packageName = "com.app.one", label = "One"),
            leftSwitcherItems = listOf(
                SwitcherItemModel(packageName = "com.app.zero", label = "Zero"),
                SwitcherItemModel(packageName = "com.app.one", label = "One"),
            ),
        )
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { id -> id == activeSessionId },
            renderer = renderer,
            actionCoordinator = actionCoord,
            triggerRuntimeHub = triggerHub,
            switcherRuntimeHub = switcherHub,
            clock = clock,
            timerScheduler = scheduler,
            frameClockDriver = frameDriver,
            hapticPerformer = {},
            scrollerPort = DeterministicInertialScroller(clock),
            onDelegatedBack = { backCalls++; true },
            mruSnapshotProvider = { mruSnap },
            homePackagesProvider = { emptySet() },
        )

        val screen = ScreenRect(0, 0, 1080, 2424)
        val strip = ScreenRect(0, 500, 53, 1000)
        val backZones = listOf(ScreenRect(0, 1000, 53, 2360))

        // Stale session (activeSessionId switched to 2L) ignores touches completely
        activeSessionId = 2L
        assertFalse(
            coord.onEdgeTouch(
                edge = EdgeSide.LEFT,
                role = com.switchr.app.trigger.EdgeRole.SLIDE,
                action = OverlayTouchListener.ACTION_DOWN,
                rawX = 10f,
                rawY = 700f,
                eventTimeMs = 100L,
                switchrBounds = strip,
                delegatedBackZones = backZones,
                screenBounds = screen,
                density = 2.625f,
            ),
        )
        assertTrue(launched.isEmpty())
        assertEquals(0, backCalls)

        // Restore active session 1L, start Slide, then teardown clears state & overlay interactivity
        activeSessionId = 1L
        assertTrue(
            coord.onEdgeTouch(
                edge = EdgeSide.LEFT,
                role = com.switchr.app.trigger.EdgeRole.SLIDE,
                action = OverlayTouchListener.ACTION_DOWN,
                rawX = 10f,
                rawY = 700f,
                eventTimeMs = 100L,
                switchrBounds = strip,
                delegatedBackZones = backZones,
                screenBounds = screen,
                density = 2.625f,
            ),
        )
        nowMs = 200L
        coord.onEdgeTouch(
            edge = EdgeSide.LEFT,
            role = com.switchr.app.trigger.EdgeRole.SLIDE,
            action = OverlayTouchListener.ACTION_MOVE,
            rawX = 300f,
            rawY = 700f,
            eventTimeMs = 200L,
            switchrBounds = strip,
            delegatedBackZones = backZones,
            screenBounds = screen,
            density = 2.625f,
        )
        assertEquals(com.switchr.app.model.SwitcherMode.SLIDE, renderer.currentState.mode)

        coord.teardown()
        assertEquals(com.switchr.app.model.SwitcherMode.HIDDEN, renderer.currentState.mode)
        assertFalse(renderer.isOverlayInteractive)
        assertNull(renderer.overlayTouchListener)
        assertEquals(0, launched.size)
    }

    @Test
    fun switcherSessionCoordinatorAsyncFifoExecutorNeverStallsCallerAndPreservesRollbackRetryAndUiFeedback() {
        val scheduledTimers = linkedMapOf<TimerToken, Long>()
        val timerScheduler = object : GestureTimerScheduler {
            override fun scheduleAt(token: TimerToken, uptimeMs: Long) {
                scheduledTimers[token] = uptimeMs
            }

            override fun cancel(token: TimerToken) {
                scheduledTimers.remove(token)
            }

            override fun cancelAll() {
                scheduledTimers.clear()
            }
        }
        val frameDriver = object : FrameClockDriver {
            override var isRunning: Boolean = false
            override fun start(callback: FrameTickCallback) { isRunning = true }
            override fun stop() { isRunning = false }
        }
        val dispatchedEvents = mutableListOf<String>()
        var failNextLaunch = false
        var nextCloseResult: CloseAppResult = CloseAppResult.UnsupportedInStandardMode("com.app.one")

        val fakePrivileged = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.ShizukuReady
            override val isForceCloseSupported: Boolean = true
            override fun launchApp(packageName: String): LaunchAppResult {
                dispatchedEvents += "LAUNCH:$packageName"
                return if (failNextLaunch) {
                    failNextLaunch = false
                    LaunchAppResult.FailedSafe(packageName, "transient_binder_busy")
                } else {
                    LaunchAppResult.Launched(usedPrivilegedBypass = true)
                }
            }
            override fun launchAppAdjacent(packageName: String): LaunchAppResult = launchApp(packageName)
            override fun queryRunningPackages(): Set<String> = emptySet()
            override fun closeApp(packageName: String, taskId: Int?): CloseAppResult {
                dispatchedEvents += "CLOSE:$packageName"
                return nextCloseResult
            }
        }
        val actionCoord = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { action ->
                dispatchedEvents += "GLOBAL:${action.name}"
                true
            },
            privilegedController = fakePrivileged,
        )

        val fifoQueue = ArrayDeque<() -> Unit>()
        val uiThreadQueue = ArrayDeque<() -> Unit>()
        val closedItems = mutableListOf<String>()
        var closeUnsupportedCallbacks = 0
        var gestureStartCount = 0

        val recordingRenderer = object : SwitcherRenderer {
            override var currentState: SwitcherRenderState = SwitcherRenderState()
                private set
            override fun render(state: SwitcherRenderState) {
                currentState = state
            }
            override fun triggerQuickFlipFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) = Unit
            override fun triggerCloseUnsupportedFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) {
                closeUnsupportedCallbacks++
            }
            override fun dismiss() {
                currentState = SwitcherRenderState()
            }
        }

        val items = listOf(
            SwitcherItemModel(packageName = "com.app.one", label = "One"),
            SwitcherItemModel(packageName = "com.app.two", label = "Two"),
            SwitcherItemModel(packageName = "com.app.zero", label = "Zero"),
        )
        val snap = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = "com.app.zero",
            quickSwitchTarget = items[0],
            leftSwitcherItems = items,
        )

        val switcherHub = SwitcherRuntimeHub().apply {
            publishConfig(SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = false))
        }
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = recordingRenderer,
            actionCoordinator = actionCoord,
            triggerRuntimeHub = EdgeTriggerRuntimeHub(ownPackageName = "com.switchr.app"),
            switcherRuntimeHub = switcherHub,
            clock = SwitcherClock { 1000L },
            timerScheduler = timerScheduler,
            frameClockDriver = frameDriver,
            hapticPerformer = {},
            scrollerPort = DeterministicInertialScroller(SwitcherClock { 1000L }),
            onDelegatedBack = { true },
            mruSnapshotProvider = { snap },
            homePackagesProvider = { emptySet() },
            actionExecutor = SwitcherActionExecutor { task -> fifoQueue.addLast(task); true },
            uiThreadPoster = { uiTask -> uiThreadQueue.addLast(uiTask) },
            onGestureStarted = { gestureStartCount++ },
            onItemClosed = { closedItems += it.packageName },
        )

        val screen = ScreenRect(0, 0, 1080, 2424)
        val strip = ScreenRect(0, 500, 53, 1000)

        // 1. LiveSwitch + CancelRollback -> both return immediately with 0 synchronous IPC, then execute FIFO
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 850f, 1000L, strip, emptyList(), screen, 2.625f,
            ),
        )
        assertEquals(1, gestureStartCount)
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            300f, 850f, 1020L, strip, emptyList(), screen, 2.625f,
        )
        val debounceAt = scheduledTimers[TimerToken.LIVE_SWITCH_DEBOUNCE]!!
        coord.onTimerTick(TimerToken.LIVE_SWITCH_DEBOUNCE, debounceAt)
        assertTrue("Caller thread must NOT block on IPC during LiveSwitch", dispatchedEvents.isEmpty())
        assertEquals(1, fifoQueue.size)

        // Return to origin wall (CANCEL) -> enqueues rollback strictly behind LiveSwitch in FIFO queue
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            180f, 850f, 1140L, strip, emptyList(), screen, 2.625f,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            180f, 850f, 1150L, strip, emptyList(), screen, 2.625f,
        )
        assertTrue(dispatchedEvents.isEmpty())
        assertEquals(2, fifoQueue.size)
        while (fifoQueue.isNotEmpty()) fifoQueue.removeFirst().invoke()
        assertEquals(listOf("LAUNCH:com.app.one", "LAUNCH:com.app.zero"), dispatchedEvents)

        // 2. If async LiveSwitch failed transiently, LaunchItem commit MUST retry launch instead of dropping it
        dispatchedEvents.clear()
        failNextLaunch = true
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 850f, 2000L, strip, emptyList(), screen, 2.625f,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            300f, 850f, 2020L, strip, emptyList(), screen, 2.625f,
        )
        coord.onTimerTick(TimerToken.LIVE_SWITCH_DEBOUNCE, scheduledTimers[TimerToken.LIVE_SWITCH_DEBOUNCE]!!)
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            350f, 850f, 2200L, strip, emptyList(), screen, 2.625f,
        )
        while (fifoQueue.isNotEmpty()) fifoQueue.removeFirst().invoke()
        assertEquals(listOf("LAUNCH:com.app.one", "LAUNCH:com.app.one"), dispatchedEvents)

        // 3. CloseItem UnsupportedInStandardMode posts feedback via uiThreadPoster; Closed invokes onItemClosed
        dispatchedEvents.clear()
        nextCloseResult = CloseAppResult.UnsupportedInStandardMode("com.app.one")
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 850f, 3000L, strip, emptyList(), screen, 2.625f,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            300f, 850f, 3020L, strip, emptyList(), screen, 2.625f,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            950f, 850f, 3030L, strip, emptyList(), screen, 2.625f,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            950f, 850f, 3040L, strip, emptyList(), screen, 2.625f,
        )
        while (fifoQueue.isNotEmpty()) fifoQueue.removeFirst().invoke()
        assertEquals(0, closeUnsupportedCallbacks)
        assertEquals(1, uiThreadQueue.size)
        uiThreadQueue.removeFirst().invoke()
        assertEquals(1, closeUnsupportedCallbacks)

        nextCloseResult = CloseAppResult.Closed(removedFromRecents = true)
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 850f, 4000L, strip, emptyList(), screen, 2.625f,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            300f, 850f, 4020L, strip, emptyList(), screen, 2.625f,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            950f, 850f, 4030L, strip, emptyList(), screen, 2.625f,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            950f, 850f, 4040L, strip, emptyList(), screen, 2.625f,
        )
        while (fifoQueue.isNotEmpty()) fifoQueue.removeFirst().invoke()
        assertEquals(listOf("com.app.one"), closedItems)

        // 4. LiveSwitch + GlobalAction(HOME) executes strictly in FIFO order [LAUNCH:com.app.one, GLOBAL:HOME]
        dispatchedEvents.clear()
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 850f, 5000L, strip, emptyList(), screen, 2.625f,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            300f, 850f, 5020L, strip, emptyList(), screen, 2.625f,
        )
        coord.onTimerTick(TimerToken.LIVE_SWITCH_DEBOUNCE, scheduledTimers[TimerToken.LIVE_SWITCH_DEBOUNCE]!!)
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            300f, screen.height * 0.90f, 5140L, strip, emptyList(), screen, 2.625f,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            300f, screen.height * 0.90f, 5160L, strip, emptyList(), screen, 2.625f,
        )
        assertTrue(dispatchedEvents.isEmpty())
        while (fifoQueue.isNotEmpty()) fifoQueue.removeFirst().invoke()
        assertEquals(listOf("LAUNCH:com.app.one", "GLOBAL:HOME"), dispatchedEvents)
        coord.teardown()
    }

    @Test
    fun cancelSlideAndDismissLatchedSlidebarNeverClobberLiveForegroundOrOfferCurrentAppNext() {
        val scheduledTimers = linkedMapOf<TimerToken, Long>()
        val timerScheduler = object : GestureTimerScheduler {
            override fun scheduleAt(token: TimerToken, uptimeMs: Long) {
                scheduledTimers[token] = uptimeMs
            }

            override fun cancel(token: TimerToken) {
                scheduledTimers.remove(token)
            }

            override fun cancelAll() {
                scheduledTimers.clear()
            }
        }
        val frameDriver = object : FrameClockDriver {
            override var isRunning: Boolean = false
            override fun start(callback: FrameTickCallback) {
                isRunning = true
            }

            override fun stop() {
                isRunning = false
            }
        }

        val launched = mutableListOf<String>()
        val fakePrivileged = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.StandardOnly
            override val isForceCloseSupported: Boolean = false
            override fun launchApp(packageName: String): LaunchAppResult {
                launched += packageName
                return LaunchAppResult.Launched(usedPrivilegedBypass = false)
            }

            override fun launchAppAdjacent(packageName: String): LaunchAppResult = launchApp(packageName)
            override fun queryRunningPackages(): Set<String> = emptySet()
            override fun closeApp(packageName: String, taskId: Int?): CloseAppResult =
                CloseAppResult.UnsupportedInStandardMode(packageName)
        }
        val actionCoord = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = fakePrivileged,
        )
        val renderer = NoOpSwitcherRenderer()

        val pinnedSpotify = SwitcherItemModel(packageName = "com.spotify.music", label = "Spotify", isPinned = true)
        val twitter0 = SwitcherItemModel(packageName = "com.twitter.android", label = "Twitter")
        val chrome1 = SwitcherItemModel(packageName = "com.android.chrome", label = "Chrome")
        val telegram2 = SwitcherItemModel(packageName = "org.telegram.messenger", label = "Telegram")
        val homePkg = "com.google.android.apps.nexuslauncher"
        val ownPkg = "com.switchr.app"
        val knownNonApps = setOf(
            WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE,
            "com.google.android.inputmethod.latin",
        )
        val knownValid = setOf(
            pinnedSpotify.packageName,
            twitter0.packageName,
            chrome1.packageName,
            telegram2.packageName,
            homePkg,
        )

        var nowMs = 10_000L
        var currentForegroundPackage: String? = twitter0.packageName
        var shizukuTopTaskPackage: String? = null
        val snapshot = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = twitter0.packageName,
            quickSwitchTarget = chrome1,
            // Even when raw leftSwitcherItems lists pinned first and active twitter0 ahead of chrome1,
            // live reconciliation moves active twitter0 to the end of MRU and selects unpinned chrome1 (App_1)
            leftSwitcherItems = listOf(pinnedSpotify, twitter0, chrome1, telegram2),
        )

        val switcherHub = SwitcherRuntimeHub().apply {
            publishConfig(SwitcherConfig(liveSwitchingEnabled = false, quickFlipEnabled = true))
        }
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = renderer,
            actionCoordinator = actionCoord,
            triggerRuntimeHub = EdgeTriggerRuntimeHub(ownPackageName = ownPkg),
            switcherRuntimeHub = switcherHub,
            clock = SwitcherClock { nowMs },
            timerScheduler = timerScheduler,
            frameClockDriver = frameDriver,
            hapticPerformer = {},
            scrollerPort = DeterministicInertialScroller(SwitcherClock { nowMs }),
            onDelegatedBack = { true },
            mruSnapshotProvider = { snapshot },
            homePackagesProvider = { setOf(homePkg) },
            actionExecutor = SwitcherActionExecutor.INLINE,
            ownPackageName = ownPkg,
            liveForegroundPackageProvider = {
                resolveLiveExternalForegroundPackage(
                    currentForegroundPackage = currentForegroundPackage,
                    shizukuTopTaskPackage = shizukuTopTaskPackage,
                    mruExternalForegroundPackage = snapshot.currentExternalForegroundPackage,
                    ownPackageName = ownPkg,
                    knownNonAppPackages = knownNonApps,
                )
            },
        )

        val screen = ScreenRect(0, 0, 1080, 2424)
        val strip = ScreenRect(0, 500, 53, 1000)

        fun selectedPkg(): String = renderer.currentState.items[renderer.currentState.selectedIndex].packageName

        // 1. User is in Twitter (App_0). Swipe out -> offers Chrome (App_1), return to origin wall & release -> CANCEL.
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            ),
        )
        nowMs += 90L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(chrome1.packageName, selectedPkg())

        nowMs += 40L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs += 10L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(com.switchr.app.model.SwitcherMode.HIDDEN, renderer.currentState.mode)
        assertTrue(launched.isEmpty())

        // Android emits View.GONE / detached TYPE_WINDOW_STATE_CHANGED for ownPkg with matchingWindow == null:
        // Tier 1 foreground MUST stay Twitter (never clobbered to ownPkg).
        currentForegroundPackage = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
            currentForegroundPackage = currentForegroundPackage,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 888,
            eventPackageName = ownPkg,
            windows = listOf(ObservedWindow(id = 10, kind = WindowKind.APPLICATION, bounds = screen)),
            knownNonAppPackages = knownNonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = knownValid,
        )
        assertEquals(twitter0.packageName, currentForegroundPackage)

        // Next gesture immediately after CANCEL still offers Chrome (App_1), NEVER current app Twitter (App_0)
        nowMs += 100L
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            ),
        )
        nowMs += 90L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(chrome1.packageName, selectedPkg())
        nowMs += 20L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(listOf(chrome1.packageName), launched)

        // 2. DismissOutside in latched Slidebar + View.GONE ownPkg event still offers App_1 (Chrome) next
        launched.clear()
        currentForegroundPackage = twitter0.packageName
        nowMs += 200L
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            ),
        )
        nowMs += 90L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs += 30L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs = scheduledTimers[TimerToken.EDGE_DWELL_START]!!
        coord.onTimerTick(TimerToken.EDGE_DWELL_START, nowMs)
        nowMs = scheduledTimers[TimerToken.EDGE_DWELL_COMPLETE]!!
        coord.onTimerTick(TimerToken.EDGE_DWELL_COMPLETE, nowMs)
        nowMs += 40L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(com.switchr.app.model.SwitcherMode.SLIDEBAR, renderer.currentState.mode)
        assertTrue(renderer.isOverlayInteractive)

        nowMs += 100L
        renderer.overlayTouchListener?.onOverlayTouch(OverlayTouchListener.ACTION_DOWN, 950f, 200f, nowMs)
        nowMs += 20L
        renderer.overlayTouchListener?.onOverlayTouch(OverlayTouchListener.ACTION_UP, 950f, 200f, nowMs)
        assertEquals(com.switchr.app.model.SwitcherMode.HIDDEN, renderer.currentState.mode)
        assertTrue(launched.isEmpty())

        currentForegroundPackage = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
            currentForegroundPackage = currentForegroundPackage,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 889,
            eventPackageName = ownPkg,
            windows = listOf(ObservedWindow(id = 10, kind = WindowKind.APPLICATION, bounds = screen)),
            knownNonAppPackages = knownNonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = knownValid,
        )
        assertEquals(twitter0.packageName, currentForegroundPackage)

        nowMs += 100L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs += 90L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(chrome1.packageName, selectedPkg())
        nowMs += 20L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs += 10L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )

        // Counterexample: Tier 2 Shizuku returning ownPkg must be ignored and fall back to Tier 3 MRU
        val staleSnapshot = snapshot.copy(currentExternalForegroundPackage = telegram2.packageName)
        assertEquals(
            telegram2.packageName,
            resolveLiveExternalForegroundPackage(
                currentForegroundPackage = null,
                shizukuTopTaskPackage = ownPkg,
                mruExternalForegroundPackage = staleSnapshot.currentExternalForegroundPackage,
                ownPackageName = ownPkg,
                knownNonAppPackages = knownNonApps,
            ),
        )
        // 3. Tier 2 Shizuku fallback (when Tier 1 is null) also offers Chrome (App_1), overriding stale Tier 3
        currentForegroundPackage = null
        shizukuTopTaskPackage = twitter0.packageName
        assertEquals(
            twitter0.packageName,
            resolveLiveExternalForegroundPackage(
                currentForegroundPackage = currentForegroundPackage,
                shizukuTopTaskPackage = shizukuTopTaskPackage,
                mruExternalForegroundPackage = staleSnapshot.currentExternalForegroundPackage,
                ownPackageName = ownPkg,
                knownNonAppPackages = knownNonApps,
            ),
        )
        nowMs += 100L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs += 90L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(chrome1.packageName, selectedPkg())
        nowMs += 20L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs += 10L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )

        // 4. CATEGORY_HOME active preserves App_0 (Twitter), skipping pinned Spotify
        shizukuTopTaskPackage = null
        currentForegroundPackage = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
            currentForegroundPackage = currentForegroundPackage,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 50,
            eventPackageName = homePkg,
            windows = listOf(ObservedWindow(id = 50, kind = WindowKind.APPLICATION, bounds = screen)),
            knownNonAppPackages = knownNonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = knownValid,
        )
        assertEquals(homePkg, currentForegroundPackage)
        nowMs += 100L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs += 90L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(twitter0.packageName, selectedPkg())
        nowMs += 20L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs += 10L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )

        // 5. Genuine MainActivity (WindowKind.APPLICATION) returns ownPkg in Tier 1 without falling back to stale Tier 3,
        //    so App_0 (Twitter) stays offered first instead of Chrome
        currentForegroundPackage = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
            currentForegroundPackage = homePkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 51,
            eventPackageName = ownPkg,
            windows = listOf(ObservedWindow(id = 51, kind = WindowKind.APPLICATION, bounds = screen)),
            knownNonAppPackages = knownNonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = knownValid,
        )
        assertEquals(ownPkg, currentForegroundPackage)
        nowMs += 100L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs += 90L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(twitter0.packageName, selectedPkg())
        coord.teardown()
    }

    @Test
    fun optInDebugTracingCapturesWinEventShizuku4bAndGesturesAcrossFalseTrueFalseLifecycle() = runTest {
        SwitchrAccessibilityService.clearDebugTrace()
        SwitchrAccessibilityService.switcherRuntimeHub.publishConfig(SwitcherConfig(debugTracingEnabled = false))

        val ownPkg = "com.switchr.app"
        val twitterPkg = "com.twitter.android"
        val chromePkg = "com.android.chrome"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val knownNonApps = setOf(WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE, "com.google.android.inputmethod.latin")
        val knownValid = setOf(twitterPkg, chromePkg, homePkg)
        val screen = ScreenRect(0, 0, 1080, 2424)
        val strip = ScreenRect(0, 500, 53, 1000)

        val logLines = mutableListOf<String>()
        var nowMs = 5_000L
        var sessionValid = true
        val tracer = ServiceDebugTracer(
            hub = SwitchrAccessibilityService.debugTraceHub,
            clock = { nowMs },
            logSink = { line -> logLines += line },
            isSessionValid = { sessionValid },
        )

        val syncSupervisor = SupervisorJob(coroutineContext[Job])
        val syncScope = CoroutineScope(coroutineContext + syncSupervisor)
        val testDispatcher = StandardTestDispatcher(testScheduler)
        var persistedMru = MruPersistedState(
            mruEntries = listOf(
                MruEntry(twitterPkg, lastActiveEpochMs = 2_000L),
                MruEntry(chromePkg, lastActiveEpochMs = 1_000L),
            ),
        )
        val engine = MruEngine(
            catalog = object : LaunchableAppCatalog {
                override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot(
                    mapOf(
                        twitterPkg to LaunchableAppInfo(twitterPkg, label = "Twitter"),
                        chromePkg to LaunchableAppInfo(chromePkg, label = "Chrome"),
                    ),
                )
            },
            imeResolver = object : ImePackageResolver {
                override fun queryImePackages(): Set<String> = emptySet()
            },
            usageStatsGateway = object : UsageStatsGateway {
                override fun checkPermission(): UsageStatsPermissionState = UsageStatsPermissionState.DENIED
                override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()
            },
            persistence = object : MruPersistenceStore {
                override suspend fun readState(): MruPersistedState = persistedMru
                override suspend fun writeState(state: MruPersistedState) { persistedMru = state }
                override suspend fun writeMruEntries(entries: List<MruEntry>) {
                    persistedMru = persistedMru.copy(mruEntries = entries)
                }
            },
            engineScope = syncScope,
        )
        engine.hydrate()

        var nextRunning = RunningTasksSnapshot(
            runningPackages = setOf(twitterPkg, chromePkg),
            taskIdsByPackage = mapOf(twitterPkg to 11, chromePkg to 22),
            topTaskPackage = twitterPkg,
            capturedAtUptimeMs = 5_000L,
        )
        val rawPriv = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.ShizukuReady
            override val isForceCloseSupported: Boolean = true
            override fun launchApp(packageName: String): LaunchAppResult = LaunchAppResult.Launched(true)
            override fun launchAppAdjacent(packageName: String): LaunchAppResult = LaunchAppResult.Launched(true)
            override fun queryRunningPackages(): Set<String> = nextRunning.runningPackages
            override fun queryRunningTasksSnapshot(): RunningTasksSnapshot = nextRunning
            override fun closeApp(packageName: String, taskId: Int?): CloseAppResult = CloseAppResult.Closed(true)
        }
        val diagFlow = MutableStateFlow(
            ShizukuDiagnosticsSnapshot(
                shizukuEnabled = true,
                capabilityState = PrivilegedCapabilityState.ShizukuReady,
                activeBackend = ShizukuBackendKind.BINDER,
            ),
        )
        val refreshSignals = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val tracingPriv = TracingPrivilegedController(
            delegate = rawPriv,
            activeBackendProvider = { diagFlow.value.activeBackend },
            tracer = tracer,
        )
        val syncJob = PrivilegedMruSyncCoordinator.start(
            scope = syncScope,
            ioDispatcher = testDispatcher,
            mruEngine = engine,
            privilegedController = tracingPriv,
            diagnosticsFlow = diagFlow,
            externalRefreshSignals = refreshSignals,
            isSessionValid = { sessionValid },
        )

        var currentFg: String? = twitterPkg
        val renderer = NoOpSwitcherRenderer()
        val actionCoord = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { sessionValid },
            globalActionPerformer = { true },
            privilegedController = tracingPriv,
        )
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { sessionValid },
            renderer = renderer,
            actionCoordinator = actionCoord,
            triggerRuntimeHub = EdgeTriggerRuntimeHub(ownPackageName = ownPkg),
            switcherRuntimeHub = SwitchrAccessibilityService.switcherRuntimeHub,
            clock = SwitcherClock { nowMs },
            timerScheduler = object : GestureTimerScheduler {
                override fun scheduleAt(token: TimerToken, uptimeMs: Long) = Unit
                override fun cancel(token: TimerToken) = Unit
                override fun cancelAll() = Unit
            },
            frameClockDriver = object : FrameClockDriver {
                override var isRunning: Boolean = false
                override fun start(callback: FrameTickCallback) { isRunning = true }
                override fun stop() { isRunning = false }
            },
            hapticPerformer = {},
            scrollerPort = DeterministicInertialScroller(SwitcherClock { nowMs }),
            onDelegatedBack = { true },
            mruSnapshotProvider = { engine.state.value },
            homePackagesProvider = { setOf(homePkg) },
            actionExecutor = SwitcherActionExecutor.INLINE,
            ownPackageName = ownPkg,
            liveForegroundPackageProvider = {
                resolveLiveExternalForegroundPackage(
                    currentForegroundPackage = currentFg,
                    shizukuTopTaskPackage = nextRunning.topTaskPackage,
                    mruExternalForegroundPackage = engine.state.value.currentExternalForegroundPackage,
                    ownPackageName = ownPkg,
                    knownNonAppPackages = knownNonApps,
                )
            },
            debugTier1Provider = {
                normalizeTier1ExternalForeground(currentFg, knownNonApps)
            },
            debugTier2Provider = {
                normalizeTier2ShizukuForeground(nextRunning.topTaskPackage, ownPkg, knownNonApps)
            },
            gestureTraceSink = tracer,
        )

        try {
            // 1. Disabled by default: 4B sync, WIN_EVENT, and gesture produce 0 entries & 0 logSink lines
            advanceUntilIdle()
            val disabledRes = WindowSnapshotAnalyzer.resolveForegroundAppPackageDetailed(
                currentForegroundPackage = currentFg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 10,
                eventPackageName = chromePkg,
                windows = listOf(ObservedWindow(id = 10, kind = WindowKind.APPLICATION, bounds = screen)),
                knownNonAppPackages = knownNonApps,
                ownPackageName = ownPkg,
                knownValidForegroundPackages = knownValid,
                homePackages = setOf(homePkg),
            )
            tracer.recordWinEvent(chromePkg, 10, disabledRes.matchedWindowKind, currentFg, disabledRes.packageName, disabledRes.reason)
            assertTrue(SwitchrAccessibilityService.debugTraceState.value.entries.isEmpty())
            assertTrue(logLines.isEmpty())

            // 2. Enable via SwitcherRuntimeHub -> SHIZUKU_4B refresh wakes and records BINDER snapshot
            SwitchrAccessibilityService.switcherRuntimeHub.publishConfig(
                SwitcherConfig(debugTracingEnabled = true, quickFlipEnabled = false),
            )
            coord.onSwitcherConfigUpdated(SwitcherConfig(debugTracingEnabled = true, quickFlipEnabled = false))
            assertTrue(SwitchrAccessibilityService.debugTraceState.value.enabled)
            assertTrue(refreshSignals.tryEmit(Unit))
            advanceUntilIdle()

            // Duplicate identical refresh within TTL is deduplicated
            assertTrue(refreshSignals.tryEmit(Unit))
            advanceUntilIdle()
            assertEquals(1, SwitchrAccessibilityService.debugTraceState.value.entries.count { it.kind == DebugTraceEventKind.SHIZUKU_4B })

            // Backend / topTask change emits new SHIZUKU_4B
            nowMs += 100L
            nextRunning = nextRunning.copy(topTaskPackage = chromePkg)
            diagFlow.value = diagFlow.value.copy(activeBackend = ShizukuBackendKind.SHELL_FALLBACK)
            assertTrue(refreshSignals.tryEmit(Unit))
            advanceUntilIdle()

            // Leaving ShizukuReady emits topTask=null runningCount=0
            nowMs += 50L
            diagFlow.value = ShizukuDiagnosticsSnapshot(
                shizukuEnabled = true,
                capabilityState = PrivilegedCapabilityState.Degraded("binder_dead"),
                activeBackend = ShizukuBackendKind.NONE,
            )
            tracingPriv.onCapabilityLeftReady(ShizukuBackendKind.NONE)
            advanceUntilIdle()

            val shizukuEntries = SwitchrAccessibilityService.debugTraceState.value.entries.filter {
                it.kind == DebugTraceEventKind.SHIZUKU_4B
            }
            assertEquals(3, shizukuEntries.size)
            assertTrue(shizukuEntries[0].message.contains("topTask=$twitterPkg runningCount=2 backend=BINDER"))
            assertTrue(shizukuEntries[1].message.contains("topTask=$chromePkg runningCount=2 backend=SHELL_FALLBACK"))
            assertTrue(shizukuEntries[2].message.contains("topTask=null runningCount=0 backend=NONE"))

            // 3. WIN_EVENT accepted + rejected_own_missing_window
            nowMs += 50L
            val prev = currentFg
            val accepted = WindowSnapshotAnalyzer.resolveForegroundAppPackageDetailed(
                currentForegroundPackage = prev,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 10,
                eventPackageName = twitterPkg,
                windows = listOf(ObservedWindow(id = 10, kind = WindowKind.APPLICATION, bounds = screen)),
                knownNonAppPackages = knownNonApps,
                ownPackageName = ownPkg,
                knownValidForegroundPackages = knownValid,
                homePackages = setOf(homePkg),
            )
            currentFg = accepted.packageName
            tracer.recordWinEvent(twitterPkg, 10, accepted.matchedWindowKind, prev, accepted.packageName, accepted.reason)

            nowMs += 20L
            val rejected = WindowSnapshotAnalyzer.resolveForegroundAppPackageDetailed(
                currentForegroundPackage = currentFg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 888,
                eventPackageName = ownPkg,
                windows = listOf(ObservedWindow(id = 10, kind = WindowKind.APPLICATION, bounds = screen)),
                knownNonAppPackages = knownNonApps,
                ownPackageName = ownPkg,
                knownValidForegroundPackages = knownValid,
                homePackages = setOf(homePkg),
            )
            tracer.recordWinEvent(ownPkg, 888, rejected.matchedWindowKind, currentFg, rejected.packageName, rejected.reason)

            // 4. Full gesture records GESTURE_DOWN + GESTURE_END
            nowMs += 30L
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            )
            nowMs += 90L
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
                320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            )
            nowMs += 20L
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
                320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            )

            val activeEntries = SwitchrAccessibilityService.debugTraceState.value.entries
            assertEquals(7, activeEntries.size)
            assertEquals(7, logLines.size)
            assertTrue(activeEntries.any { it.kind == DebugTraceEventKind.WIN_EVENT && it.message.contains("reason=accepted_app") })
            assertTrue(activeEntries.any { it.kind == DebugTraceEventKind.WIN_EVENT && it.message.contains("reason=rejected_own_missing_window") })
            assertTrue(activeEntries.any { it.kind == DebugTraceEventKind.GESTURE_DOWN && it.message.contains("offered=$chromePkg") })
            assertTrue(activeEntries.any { it.kind == DebugTraceEventKind.GESTURE_END && it.message.contains("outcome=COMMIT($chromePkg)") })

            // 5. Disable tracing -> preserves buffered 7 entries for copy while blocking new entries
            SwitchrAccessibilityService.switcherRuntimeHub.publishConfig(
                SwitcherConfig(debugTracingEnabled = false, quickFlipEnabled = false),
            )
            coord.onSwitcherConfigUpdated(SwitcherConfig(debugTracingEnabled = false, quickFlipEnabled = false))
            assertFalse(SwitchrAccessibilityService.debugTraceState.value.enabled)
            tracer.recordWinEvent(homePkg, -1, null, currentFg, homePkg, WindowSnapshotAnalyzer.REASON_ACCEPTED_HOME)
            assertEquals(7, SwitchrAccessibilityService.debugTraceState.value.entries.size)
            assertEquals(7, logLines.size)

            // 6. Stale session blocked even when hub re-enabled
            SwitchrAccessibilityService.switcherRuntimeHub.publishConfig(SwitcherConfig(debugTracingEnabled = true))
            sessionValid = false
            tracer.recordWinEvent(homePkg, -1, null, currentFg, homePkg, WindowSnapshotAnalyzer.REASON_ACCEPTED_HOME)
            assertEquals(7, SwitchrAccessibilityService.debugTraceState.value.entries.size)

            // 7. clearDebugTrace empties buffer & resets counters
            SwitchrAccessibilityService.clearDebugTrace()
            val cleared = SwitchrAccessibilityService.debugTraceState.value
            assertTrue(cleared.entries.isEmpty())
            assertEquals(0L, cleared.totalRecordedCount)
            assertEquals(0L, cleared.droppedCount)
        } finally {
            sessionValid = false
            coord.teardown()
            syncJob.cancelAndJoin()
            engine.close()
            syncSupervisor.cancelAndJoin()
            SwitchrAccessibilityService.clearDebugTrace()
            SwitchrAccessibilityService.switcherRuntimeHub.publishConfig(SwitcherConfig())
        }
    }

    @Test
    fun threeLayerPipelineEliminatesPixel9SilentResumeRaceAndPhantomClosesWithAuditCounterexamples() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val whatsappPkg = "com.whatsapp"
        val twitterPkg = "com.twitter.android"
        val chromePkg = "com.android.chrome"
        val sshPkg = "com.server.auditor.ssh.client"
        val telegramPkg = "org.telegram.messenger"
        val knownNonApps = setOf(WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE, "com.google.android.inputmethod.latin")
        val homePkgs = setOf(homePkg)
        val knownValid = setOf(homePkg, whatsappPkg, twitterPkg, chromePkg, sshPkg, telegramPkg)
        val screen = ScreenRect(0, 0, 1080, 2424)
        val strip = ScreenRect(0, 500, 53, 1000)

        val engine = MruEngine(
            ownPackageName = ownPkg,
            catalog = object : LaunchableAppCatalog {
                override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot(
                    mapOf(
                        whatsappPkg to LaunchableAppInfo(whatsappPkg, label = "WhatsApp"),
                        twitterPkg to LaunchableAppInfo(twitterPkg, label = "X"),
                        chromePkg to LaunchableAppInfo(chromePkg, label = "Chrome"),
                        sshPkg to LaunchableAppInfo(sshPkg, label = "Termius"),
                        telegramPkg to LaunchableAppInfo(telegramPkg, label = "Telegram"),
                    ),
                )
            },
            imeResolver = object : ImePackageResolver {
                override fun queryImePackages(): Set<String> = emptySet()
            },
            homeResolver = object : com.switchr.app.mru.HomePackageResolver {
                override fun queryHomePackages(): Set<String> = homePkgs
            },
            usageStatsGateway = object : UsageStatsGateway {
                override fun checkPermission(): UsageStatsPermissionState = UsageStatsPermissionState.DENIED
                override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()
            },
            persistence = object : MruPersistenceStore {
                var persisted = MruPersistedState()
                override suspend fun readState(): MruPersistedState = persisted
                override suspend fun writeState(state: MruPersistedState) { persisted = state }
                override suspend fun writeMruEntries(entries: List<MruEntry>) {
                    persisted = persisted.copy(mruEntries = entries)
                }
            },
            engineScope = backgroundScope,
        )
        engine.hydrate()

        val tracker = WindowPackageTracker()
        val fgCoord = ForegroundResolutionCoordinator(windowTracker = tracker)
        var nowMs = 10_000L
        var latestWindows: List<ObservedWindow> = emptyList()
        var currentHomePackages: Set<String> = homePkgs
        var shizukuSnap = RunningTasksSnapshot()
        var shizukuInvalidations = 0
        var lastHomeDispatched: Pair<Boolean, Long>? = null
        val launchedCalls = mutableListOf<Pair<String, Boolean>>()
        var failNextLaunch = false
        var globalHomeSuccess = true

        val privCtrl = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.ShizukuReady
            override val isForceCloseSupported: Boolean = true
            override fun launchApp(packageName: String): LaunchAppResult {
                if (failNextLaunch) {
                    failNextLaunch = false
                    return LaunchAppResult.FailedSafe(packageName, "simulated_failure")
                }
                launchedCalls += packageName to false
                return LaunchAppResult.Launched(true)
            }
            override fun launchAppAdjacent(packageName: String): LaunchAppResult {
                launchedCalls += packageName to true
                return LaunchAppResult.Launched(true)
            }
            override fun notifyForegroundIsHome(isHome: Boolean, uptimeMs: Long) {
                lastHomeDispatched = isHome to uptimeMs
            }
            override fun invalidateRunningTasksCache() {
                shizukuInvalidations++
                shizukuSnap = shizukuSnap.copy(topTaskPackage = null, isTopTaskVisible = false)
            }
            override fun queryRunningPackages(): Set<String> = shizukuSnap.runningPackages
            override fun queryRunningTasksSnapshot(): RunningTasksSnapshot = shizukuSnap
            override fun closeApp(packageName: String, taskId: Int?): CloseAppResult = CloseAppResult.Closed(true)
        }

        val scheduledTimers = linkedMapOf<TimerToken, Long>()
        val timerScheduler = object : GestureTimerScheduler {
            override fun scheduleAt(token: TimerToken, uptimeMs: Long) { scheduledTimers[token] = uptimeMs }
            override fun cancel(token: TimerToken) { scheduledTimers.remove(token) }
            override fun cancelAll() { scheduledTimers.clear() }
        }
        val frameDriver = object : FrameClockDriver {
            override var isRunning: Boolean = false
            override fun start(callback: FrameTickCallback) { isRunning = true }
            override fun stop() { isRunning = false }
        }
        val renderer = NoOpSwitcherRenderer()
        val actionCoord = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { act ->
                if (act == SystemGlobalAction.HOME) globalHomeSuccess else true
            },
            privilegedController = privCtrl,
        )

        fun liveFg(): String? {
            val fgState = fgCoord.state
            return resolveLiveExternalForegroundPackage(
                currentForegroundPackage = fgState.currentForegroundPackage,
                shizukuTopTaskPackage = shizukuSnap.topTaskPackage,
                mruExternalForegroundPackage = engine.state.value.currentExternalForegroundPackage,
                ownPackageName = ownPkg,
                knownNonAppPackages = knownNonApps,
                tier1UpdatedAtUptimeMs = fgState.tier1UpdatedAtUptimeMs,
                shizukuCapturedAtUptimeMs = shizukuSnap.capturedAtUptimeMs,
                shizukuTopTaskIsVisible = shizukuSnap.isTopTaskVisible,
                pendingLaunch = fgState.pendingLaunch,
                nowUptimeMs = nowMs,
                tier1IsConfirmedHomeWithoutPackage = fgState.isConfirmedHomeWithoutPackage,
            )
        }

        fun liveOriginIsHome(): Boolean {
            val fgState = fgCoord.state
            val tier2VisibleAndNewer = shizukuSnap.isTopTaskVisible &&
                normalizeTier2ShizukuForeground(shizukuSnap.topTaskPackage, ownPkg, knownNonApps) != null &&
                shizukuSnap.capturedAtUptimeMs > fgState.tier1UpdatedAtUptimeMs
            return fgState.isConfirmedHomeWithoutPackage &&
                fgState.currentForegroundPackage == null &&
                !tier2VisibleAndNewer
        }

        suspend fun onWinEvent(windowId: Int, pkg: String?, windows: List<ObservedWindow>) {
            latestWindows = windows
            val outcome = fgCoord.onWindowStateChanged(
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = windowId,
                eventPackageName = pkg,
                windows = windows,
                knownNonAppPackages = knownNonApps,
                ownPackageName = ownPkg,
                knownValidForegroundPackages = knownValid,
                homePackages = currentHomePackages,
                nowUptimeMs = nowMs,
            )
            if (outcome.shouldNotifyHomeState) {
                privCtrl.notifyForegroundIsHome(outcome.packageName != null && outcome.packageName in currentHomePackages, nowMs)
            }
            if (outcome.shouldPropagateToMru) {
                engine.enqueueWindowStateChanged(
                    WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                    windowId,
                    pkg,
                    observedWindows = windows,
                    dynamicImePackages = knownNonApps,
                )
                engine.awaitEventQueueIdle()
            }
            if (outcome.enteredOwnOrHome) {
                privCtrl.invalidateRunningTasksCache()
            }
        }

        fun onWindowsChanged(windows: List<ObservedWindow>): Boolean {
            latestWindows = windows
            val outcome = fgCoord.reconcileFromObservedWindows(
                windows = windows,
                nowUptimeMs = nowMs,
                ownPackageName = ownPkg,
                homePackages = currentHomePackages,
                knownNonAppPackages = knownNonApps,
                knownValidForegroundPackages = knownValid,
            ) ?: return false
            privCtrl.notifyForegroundIsHome(outcome.nextForeground in currentHomePackages, nowMs)
            if (outcome.enteredOwnOrHome) {
                privCtrl.invalidateRunningTasksCache()
            }
            if (outcome.nextForeground != ownPkg) {
                engine.enqueueWindowStateChanged(
                    WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                    outcome.windowId,
                    outcome.nextForeground,
                    observedWindows = windows,
                    dynamicImePackages = knownNonApps,
                )
            }
            return true
        }

        fun handleLaunchConfirmed(primary: String, secondary: String?, startedAt: Long) {
            val outcome = fgCoord.onLaunchConfirmed(
                primaryPackage = primary,
                secondaryPackage = secondary,
                launchStartedAtUptimeMs = startedAt,
                confirmedAtUptimeMs = nowMs,
                currentWindows = latestWindows,
                ownPackageName = ownPkg,
            )
            if (outcome != null) {
                privCtrl.notifyForegroundIsHome(false, outcome.confirmedAtUptimeMs)
                outcome.mruPrimaryPackage?.let {
                    engine.enqueueWindowStateChanged(
                        WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, -1, it,
                        observedWindows = emptyList(), dynamicImePackages = knownNonApps,
                    )
                }
                outcome.mruSecondaryPackage?.let {
                    engine.enqueueWindowStateChanged(
                        WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, -1, it,
                        observedWindows = emptyList(), dynamicImePackages = knownNonApps,
                    )
                }
            }
            privCtrl.invalidateRunningTasksCache()
        }

        fun handleGlobalHomeConfirmed(startedAt: Long) {
            val outcome = fgCoord.onGlobalHomeConfirmed(
                homePackage = currentHomePackages.firstOrNull(),
                attemptStartedAtUptimeMs = startedAt,
                confirmedAtUptimeMs = nowMs,
                currentWindows = latestWindows,
            )
            if (outcome != null) {
                privCtrl.notifyForegroundIsHome(true, outcome.confirmedAtUptimeMs)
                engine.enqueueHomeForeground(outcome.resolvedHomePackage)
            }
            privCtrl.invalidateRunningTasksCache()
        }

        val switcherHub = SwitcherRuntimeHub().apply {
            publishConfig(SwitcherConfig(quickFlipEnabled = false, liveSwitchingEnabled = false))
        }
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = renderer,
            actionCoordinator = actionCoord,
            triggerRuntimeHub = EdgeTriggerRuntimeHub(ownPackageName = ownPkg),
            switcherRuntimeHub = switcherHub,
            clock = SwitcherClock { nowMs },
            timerScheduler = timerScheduler,
            frameClockDriver = frameDriver,
            hapticPerformer = {},
            scrollerPort = DeterministicInertialScroller(SwitcherClock { nowMs }),
            onDelegatedBack = { true },
            mruSnapshotProvider = { engine.state.value },
            homePackagesProvider = { currentHomePackages },
            actionExecutor = SwitcherActionExecutor.INLINE,
            ownPackageName = ownPkg,
            liveForegroundPackageProvider = { liveFg() },
            onGestureStarted = {
                onWindowsChanged(latestWindows)
            },
            liveOriginIsHomeProvider = { liveOriginIsHome() },
            onLaunchAttemptConfirmed = { p, s, at -> handleLaunchConfirmed(p, s, at) },
            onGlobalHomeConfirmed = { at -> handleGlobalHomeConfirmed(at) },
        )

        fun openSlideAndReadOffered(): String {
            assertTrue(
                coord.onEdgeTouch(
                    EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                    10f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
                ),
            )
            nowMs += 30L
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
                320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            )
            return renderer.currentState.items[renderer.currentState.selectedIndex].packageName
        }

        fun commitSlide() {
            nowMs += 20L
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
                320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            )
        }

        fun cancelSlide() {
            nowMs += 20L
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
                150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            )
            nowMs += 10L
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
                150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            )
        }

        // --- A. Sequence #37, #43, #45, #87 + #66-#81 (silent resume via TYPE_WINDOWS_CHANGED) ---
        val launcherWin = ObservedWindow(47500, WindowKind.APPLICATION, screen, isActive = true)
        onWinEvent(47500, homePkg, listOf(launcherWin))

        // #37 starting window WhatsApp (winId=47516 missing) -> accepted; real winId=47517 appears on TYPE_WINDOWS_CHANGED -> auto-bound!
        nowMs += 100L
        onWinEvent(47516, whatsappPkg, listOf(launcherWin))
        assertEquals(whatsappPkg, fgCoord.state.currentForegroundPackage)
        val whatsappWin = ObservedWindow(47517, WindowKind.APPLICATION, screen, isActive = true)
        nowMs += 60L
        assertFalse(onWindowsChanged(listOf(whatsappWin))) // already whatsappPkg, binds 47517 -> com.whatsapp silently!
        assertEquals(whatsappPkg, tracker.packageForApplicationWindow(47517))

        // #43 starting window Twitter (winId=47518 missing) -> accepted; real winId=47520 appears
        nowMs += 100L
        onWinEvent(47500, homePkg, listOf(launcherWin))
        nowMs += 50L
        onWinEvent(47518, twitterPkg, listOf(launcherWin))
        val twitterWin = ObservedWindow(47520, WindowKind.APPLICATION, screen, isActive = true)
        nowMs += 60L
        onWindowsChanged(listOf(twitterWin))
        assertEquals(twitterPkg, tracker.packageForApplicationWindow(47520))

        // #45 phantom close of WhatsApp winId=47517 while Twitter winId=47520 is active -> REJECTED! Twitter preserved!
        nowMs += 40L
        onWinEvent(47517, whatsappPkg, listOf(twitterWin))
        assertEquals(twitterPkg, fgCoord.state.currentForegroundPackage)
        assertEquals(twitterPkg, engine.state.value.currentExternalForegroundPackage)

        // #66-#81: User commits WhatsApp from Twitter; Android emits only overlay ownPkg close + TYPE_WINDOWS_CHANGED(47517)
        assertEquals(whatsappPkg, openSlideAndReadOffered())
        commitSlide()
        engine.awaitEventQueueIdle()
        assertEquals(whatsappPkg, fgCoord.state.currentForegroundPackage)
        nowMs += 20L
        onWinEvent(-1, ownPkg, listOf(whatsappWin))
        nowMs += 40L
        onWindowsChanged(listOf(whatsappWin))
        assertEquals(whatsappPkg, fgCoord.state.currentForegroundPackage)
        // Next gesture immediately offers Twitter (App_1), NEVER WhatsApp repeated!
        assertEquals(twitterPkg, openSlideAndReadOffered())
        cancelSlide()

        // Variant of #66-#81 without TYPE_WINDOWS_CHANGED: tier1 lags behind, SHIZUKU_4B captured newer -> tier2 wins!
        fgCoord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 47520, twitterPkg,
            listOf(twitterWin), knownNonApps, ownPkg, knownValid, currentHomePackages, nowMs,
        )
        assertEquals(twitterPkg, fgCoord.state.currentForegroundPackage)
        nowMs += 50L
        shizukuSnap = RunningTasksSnapshot(
            runningPackages = setOf(whatsappPkg, twitterPkg),
            taskIdsByPackage = mapOf(whatsappPkg to 1, twitterPkg to 2),
            topTaskPackage = whatsappPkg,
            capturedAtUptimeMs = nowMs,
            isTopTaskVisible = true,
        )
        assertEquals(whatsappPkg, liveFg())
        assertEquals(twitterPkg, openSlideAndReadOffered())
        cancelSlide()

        // #87 phantom close of WhatsApp winId=47517 while MainActivity (47509) is active -> REJECTED!
        nowMs += 50L
        val mainWin = ObservedWindow(47509, WindowKind.APPLICATION, screen, isActive = true)
        onWinEvent(47509, ownPkg, listOf(mainWin))
        assertEquals(ownPkg, fgCoord.state.currentForegroundPackage)
        nowMs += 30L
        onWinEvent(47517, whatsappPkg, listOf(mainWin))
        assertEquals(ownPkg, fgCoord.state.currentForegroundPackage)

        // While on MainActivity (or Home), SHIZUKU_4B refresh with all external tasks visible=false (isTopTaskVisible=false)
        // MUST NOT override MainActivity or demote App_0!
        nowMs += 50L
        shizukuSnap = RunningTasksSnapshot(
            runningPackages = setOf(whatsappPkg, twitterPkg),
            topTaskPackage = whatsappPkg,
            capturedAtUptimeMs = nowMs,
            isTopTaskVisible = false,
        )
        assertEquals(ownPkg, liveFg())

        // --- B. Sequence #10-#12 (418 ms post-COMMIT race) ---
        nowMs += 100L
        val sshWin = ObservedWindow(47530, WindowKind.APPLICATION, screen, isActive = true)
        onWinEvent(47530, sshPkg, listOf(sshWin))
        nowMs += 100L
        val chromeWin = ObservedWindow(47531, WindowKind.APPLICATION, screen, isActive = true)
        onWinEvent(47531, chromePkg, listOf(chromeWin))
        assertEquals(sshPkg, openSlideAndReadOffered())
        commitSlide()
        engine.awaitEventQueueIdle()
        // At +30 ms outgoing Chrome window still visible in TYPE_WINDOWS_CHANGED -> suppressed, SSH kept!
        nowMs += 30L
        assertFalse(onWindowsChanged(listOf(chromeWin)))
        assertEquals(sshPkg, fgCoord.state.currentForegroundPackage)
        // At +418 ms (before WIN_EVENT at +431 ms and before SHIZUKU_4B): GESTURE_DOWN offers Chrome, NEVER SSH!
        nowMs += 388L
        assertEquals(chromePkg, openSlideAndReadOffered())
        cancelSlide()
        // Audit Counterexample 2: Delayed WIN_EVENT with matchingWindow != null of originPackage (chromeWin in preLaunchAppWindowIds)
        nowMs += 20L
        val suppressedOutcome = fgCoord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            47531,
            chromePkg,
            listOf(chromeWin),
            knownNonApps,
            ownPkg,
            knownValid,
            currentHomePackages,
            nowMs,
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_SUPPRESSED_PENDING_LAUNCH_ORIGIN, suppressedOutcome.reason)
        assertFalse(suppressedOutcome.shouldPropagateToMru)
        assertEquals(sshPkg, fgCoord.state.currentForegroundPackage)
        assertEquals(sshPkg, engine.state.value.mruHistory.first().packageName)

        // --- C. Audit Counterexample 1: LiveSwitch(App_1) -> LiveSwitch(App_2) -> late WIN_EVENT(App_1) -> COMMIT_LIVE(App_2) ---
        nowMs += 2_000L
        onWinEvent(47531, chromePkg, listOf(chromeWin))
        engine.awaitEventQueueIdle()
        switcherHub.publishConfig(SwitcherConfig(quickFlipEnabled = false, liveSwitchingEnabled = true))
        coord.onSwitcherConfigUpdated(SwitcherConfig(quickFlipEnabled = false, liveSwitchingEnabled = true))

        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            ),
        )
        nowMs += 30L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        // LiveSwitch #1 -> App_1 (sshPkg)
        nowMs = scheduledTimers[TimerToken.LIVE_SWITCH_DEBOUNCE]!!
        coord.onTimerTick(TimerToken.LIVE_SWITCH_DEBOUNCE, nowMs)
        // Shuffle to App_2 (whatsappPkg) via origin wall touch + detach
        nowMs += 20L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs += 20L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        // LiveSwitch #2 -> App_2 (whatsappPkg)
        nowMs = scheduledTimers[TimerToken.LIVE_SWITCH_DEBOUNCE]!!
        coord.onTimerTick(TimerToken.LIVE_SWITCH_DEBOUNCE, nowMs)
        // Delayed WIN_EVENT from preview #1 (sshPkg) arrives BEFORE finger release
        nowMs += 40L
        onWinEvent(47530, sshPkg, listOf(sshWin))
        // Finger release COMMIT_LIVE(whatsappPkg) stamps commitAtUptimeMs NOW (> delayed WIN_EVENT) -> whatsappPkg confirmed!
        nowMs += 25L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        engine.awaitEventQueueIdle()
        assertEquals(whatsappPkg, fgCoord.state.currentForegroundPackage)
        assertEquals(whatsappPkg, engine.state.value.mruHistory.first().packageName)

        // --- D. Audit Counterexample 3: AppPair(primary, secondary) ---
        nowMs += 2_000L
        val pairStart = nowMs
        // Simulate WIN_EVENT for primary arriving mid-launch before secondary completes!
        nowMs += 5L
        onWinEvent(47540, telegramPkg, listOf(ObservedWindow(47540, WindowKind.APPLICATION, screen, isActive = true)))
        nowMs += 10L
        val pairOutcome = fgCoord.onLaunchConfirmed(
            primaryPackage = telegramPkg,
            secondaryPackage = chromePkg,
            launchStartedAtUptimeMs = pairStart,
            confirmedAtUptimeMs = nowMs,
            currentWindows = latestWindows,
            ownPackageName = ownPkg,
        )
        assertTrue(pairOutcome != null)
        assertEquals(chromePkg, pairOutcome!!.effectiveTarget)
        assertEquals(telegramPkg, pairOutcome.mruPrimaryPackage)
        assertEquals(chromePkg, pairOutcome.mruSecondaryPackage)
        assertFalse(fgCoord.state.pendingLaunch!!.allowUnmappedWindowAutoBind)
        pairOutcome.mruPrimaryPackage?.let {
            engine.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, -1, it)
        }
        pairOutcome.mruSecondaryPackage?.let {
            engine.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, -1, it)
        }
        engine.awaitEventQueueIdle()
        assertEquals(listOf(chromePkg, telegramPkg), engine.state.value.mruHistory.take(2).map { it.packageName })
        // Unmapped window in Split-Screen MUST NOT auto-bind while allowUnmappedWindowAutoBind == false
        assertFalse(onWindowsChanged(listOf(ObservedWindow(47541, WindowKind.APPLICATION, screen, isActive = true))))
        assertNull(tracker.packageForApplicationWindow(47541))

        // --- E. Audit Counterexample 4: Silent GlobalAction(HOME) with known AND empty homePackages ---
        // Case E1: homePackages known -> App_0 stays first, pendingLaunch cleared, 4B cache invalidated
        nowMs += 100L
        val invBeforeHome = shizukuInvalidations
        val homeStart1 = nowMs
        handleGlobalHomeConfirmed(homeStart1)
        engine.awaitEventQueueIdle()
        assertEquals(homePkg, fgCoord.state.currentForegroundPackage)
        assertNull(fgCoord.state.pendingLaunch)
        assertTrue(shizukuInvalidations > invBeforeHome)
        assertEquals(chromePkg, openSlideAndReadOffered())
        cancelSlide()

        // Case E2: homePackages EMPTY -> currentForegroundPackage = null, isConfirmedHomeWithoutPackage = true,
        //          outgoing preHomeAppWindowIds ignored in TYPE_WINDOWS_CHANGED, App_0 stays first (never demoted to App_1!)
        currentHomePackages = emptySet()
        nowMs += 100L
        onWinEvent(47531, chromePkg, listOf(chromeWin))
        engine.awaitEventQueueIdle()
        assertEquals(chromePkg, fgCoord.state.currentForegroundPackage)
        nowMs += 50L
        handleGlobalHomeConfirmed(nowMs)
        engine.awaitEventQueueIdle()
        assertNull(fgCoord.state.currentForegroundPackage)
        assertTrue(fgCoord.state.isConfirmedHomeWithoutPackage)
        assertNull(engine.state.value.currentExternalForegroundPackage)
        // 1-frame lag TYPE_WINDOWS_CHANGED still showing pre-Home chromeWin does NOT revert Home!
        nowMs += 15L
        assertFalse(onWindowsChanged(listOf(chromeWin)))
        assertTrue(fgCoord.state.isConfirmedHomeWithoutPackage)
        // Even with stale Tier 2 (older than Home), liveOriginIsHome keeps App_0 (chromePkg) offered first!
        shizukuSnap = RunningTasksSnapshot(
            runningPackages = setOf(chromePkg, telegramPkg),
            topTaskPackage = chromePkg,
            capturedAtUptimeMs = nowMs - 50L,
            isTopTaskVisible = true,
        )
        assertEquals(chromePkg, openSlideAndReadOffered())
        cancelSlide()

        // Also with liveSwitchingEnabled=true on empty homePackages: dragging and cancelling invokes SystemGlobalAction.HOME rollback
        val homeRollbacksBefore = shizukuInvalidations
        switcherHub.publishConfig(SwitcherConfig(quickFlipEnabled = false, liveSwitchingEnabled = true))
        coord.onSwitcherConfigUpdated(SwitcherConfig(quickFlipEnabled = false, liveSwitchingEnabled = true))
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
            ),
        )
        nowMs += 30L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs = scheduledTimers[TimerToken.LIVE_SWITCH_DEBOUNCE]!!
        coord.onTimerTick(TimerToken.LIVE_SWITCH_DEBOUNCE, nowMs)
        nowMs += 20L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        nowMs += 10L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            150f, 850f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        engine.awaitEventQueueIdle()
        assertTrue(shizukuInvalidations > homeRollbacksBefore)
        assertTrue(fgCoord.state.isConfirmedHomeWithoutPackage)
        switcherHub.publishConfig(SwitcherConfig(quickFlipEnabled = false, liveSwitchingEnabled = false))
        coord.onSwitcherConfigUpdated(SwitcherConfig(quickFlipEnabled = false, liveSwitchingEnabled = false))
        currentHomePackages = homePkgs

        // --- F. Additional counterexamples: failed launch, concurrent 3rd-app preemption, pre-IPC 4B race, TTL expiry, warm-resume liveness ---
        // F1: Failed launch leaves state untouched
        nowMs += 100L
        onWinEvent(47531, chromePkg, listOf(chromeWin))
        engine.awaitEventQueueIdle()
        failNextLaunch = true
        val beforeFailFg = fgCoord.state.currentForegroundPackage
        val beforeFailMru = engine.state.value.mruHistory
        assertEquals(telegramPkg, openSlideAndReadOffered())
        commitSlide()
        engine.awaitEventQueueIdle()
        assertEquals(beforeFailFg, fgCoord.state.currentForegroundPackage)
        assertEquals(beforeFailMru, engine.state.value.mruHistory)

        // F2: Concurrent 3rd-app WIN_EVENT at t=launchStart+3ms before onLaunchConfirmed -> outcome == null, MruEngine NOT polluted
        nowMs += 100L
        val launchStartF2 = nowMs
        nowMs += 3L
        onWinEvent(47550, sshPkg, listOf(ObservedWindow(47550, WindowKind.APPLICATION, screen, isActive = true)))
        engine.awaitEventQueueIdle()
        nowMs += 2L
        lastHomeDispatched = null
        val staleOutcome = fgCoord.onLaunchConfirmed(
            primaryPackage = whatsappPkg,
            secondaryPackage = null,
            launchStartedAtUptimeMs = launchStartF2,
            confirmedAtUptimeMs = nowMs,
            currentWindows = latestWindows,
            ownPackageName = ownPkg,
        )
        assertNull(staleOutcome)
        assertNull(lastHomeDispatched)
        assertEquals(sshPkg, fgCoord.state.currentForegroundPackage)
        assertEquals(sshPkg, engine.state.value.mruHistory.first().packageName)

        // F3: Pre-IPC 4B query started at 1995 ms (before WIN_EVENT at 2000 ms), finished at 2040 ms -> 1995 < 2000 so Tier 1 wins!
        assertEquals(
            sshPkg,
            resolveLiveExternalForegroundPackage(
                currentForegroundPackage = sshPkg,
                shizukuTopTaskPackage = chromePkg,
                mruExternalForegroundPackage = chromePkg,
                ownPackageName = ownPkg,
                knownNonAppPackages = knownNonApps,
                tier1UpdatedAtUptimeMs = 2_000L,
                shizukuCapturedAtUptimeMs = 1_995L,
                shizukuTopTaskIsVisible = true,
            ),
        )

        // F4: Silent launch failure TTL expiration (>= 1_800 ms) restores originPackage via reconcileFromObservedWindows
        nowMs += 100L
        val originWin = ObservedWindow(47560, WindowKind.APPLICATION, screen, isActive = true)
        onWinEvent(47560, chromePkg, listOf(originWin))
        engine.awaitEventQueueIdle()
        handleLaunchConfirmed(whatsappPkg, null, nowMs)
        assertEquals(whatsappPkg, fgCoord.state.currentForegroundPackage)
        nowMs += ForegroundResolutionCoordinator.DEFAULT_PENDING_LAUNCH_TTL_MS - 10L
        assertFalse(onWindowsChanged(listOf(originWin))) // still inside TTL
        nowMs += 20L // >= TTL
        assertTrue(onWindowsChanged(listOf(originWin)))
        engine.awaitEventQueueIdle()
        assertEquals(chromePkg, fgCoord.state.currentForegroundPackage)

        // F5: Warm-resume liveness proof: WIN_EVENT rejected by Regla 3A backfills tracker; subsequent TYPE_WINDOWS_CHANGED reconciles!
        val warmWinId = 47570
        val warmWin = ObservedWindow(warmWinId, WindowKind.APPLICATION, screen, isActive = true)
        onWinEvent(warmWinId, telegramPkg, listOf(warmWin))
        nowMs += 50L
        onWinEvent(47560, chromePkg, listOf(originWin))
        tracker.removePackage(telegramPkg) // remove mapping while keeping seenAppWindowIds
        nowMs += 30L
        // Rejected missing window still backfills unmapped windowId -> telegramPkg
        val rejWarm = fgCoord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            warmWinId,
            telegramPkg,
            listOf(originWin),
            knownNonApps,
            ownPkg,
            knownValid,
            currentHomePackages,
            nowMs,
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_REJECTED_STALE_MISSING_WINDOW, rejWarm.reason)
        assertEquals(telegramPkg, tracker.packageForApplicationWindow(warmWinId))
        nowMs += 20L
        assertTrue(onWindowsChanged(listOf(warmWin)))
        engine.awaitEventQueueIdle()
        assertEquals(telegramPkg, fgCoord.state.currentForegroundPackage)

        coord.teardown()
        engine.close()
    }

    @Test
    fun resolveLiveExternalForegroundAppBlocksChromeMaskingWebApkWhilePreservingCrossProfileAndRealChrome() {
        val webApk = AppProfileKey("org.chromium.webapk.a1b2c3", 0)
        val chrome = AppProfileKey(WebApkIdentityResolver.CHROME_PACKAGE, 0)
        val slackWork = AppProfileKey("com.slack", 10)
        val nonApps = WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES

        // Anti-masking guard: newer Shizuku Chrome task MUST NOT mask visible WebAPK window or active WebAPK host
        assertEquals(
            webApk,
            resolveLiveExternalForegroundApp(
                currentForegroundApp = webApk,
                shizukuTopTaskApp = chrome,
                mruExternalForegroundApp = chrome,
                ownPackageName = "com.switchr.app",
                knownNonAppPackages = nonApps,
                tier1UpdatedAtUptimeMs = 1_000L,
                shizukuCapturedAtUptimeMs = 1_500L,
                shizukuTopTaskIsVisible = true,
                tier1TrackedWebApkWindowPresent = true,
                shizukuTopTaskIsWebApkHost = false,
            ),
        )
        assertEquals(
            webApk,
            resolveLiveExternalForegroundApp(
                currentForegroundApp = webApk,
                shizukuTopTaskApp = chrome,
                mruExternalForegroundApp = null,
                ownPackageName = "com.switchr.app",
                knownNonAppPackages = nonApps,
                tier1UpdatedAtUptimeMs = 1_000L,
                shizukuCapturedAtUptimeMs = 1_500L,
                shizukuTopTaskIsVisible = true,
                tier1TrackedWebApkWindowPresent = false,
                shizukuTopTaskIsWebApkHost = true,
            ),
        )

        // Once WebAPK window is gone and Shizuku sees real Chrome (not WebAPK host), newer Tier 2 wins
        assertEquals(
            chrome,
            resolveLiveExternalForegroundApp(
                currentForegroundApp = webApk,
                shizukuTopTaskApp = chrome,
                mruExternalForegroundApp = null,
                ownPackageName = "com.switchr.app",
                knownNonAppPackages = nonApps,
                tier1UpdatedAtUptimeMs = 1_000L,
                shizukuCapturedAtUptimeMs = 1_500L,
                shizukuTopTaskIsVisible = true,
                tier1TrackedWebApkWindowPresent = false,
                shizukuTopTaskIsWebApkHost = false,
            ),
        )

        // Preserves userId = 10 across Tier 1 vs Tier 2 arbitration
        assertEquals(
            slackWork,
            resolveLiveExternalForegroundApp(
                currentForegroundApp = AppProfileKey("com.slack", 0),
                shizukuTopTaskApp = slackWork,
                mruExternalForegroundApp = null,
                ownPackageName = "com.switchr.app",
                knownNonAppPackages = nonApps,
                tier1UpdatedAtUptimeMs = 2_000L,
                shizukuCapturedAtUptimeMs = 2_300L,
                shizukuTopTaskIsVisible = true,
            ),
        )
    }

    @Test
    fun notificationListenerCompanionRetainsZeroUiOrAccessibilityRefsAndQuickSearchWindowImmunityHolds() {
        // 1. Both SwitchrAccessibilityService.Companion and SwitchrNotificationListenerService.Companion retain zero leaks
        val forbiddenTypes = listOf(
            Context::class.java,
            Activity::class.java,
            AccessibilityService::class.java,
            SwitchrAccessibilityService::class.java,
            NotificationListenerService::class.java,
            SwitchrNotificationListenerService::class.java,
            View::class.java,
            WindowManager::class.java,
            Bitmap::class.java,
            Drawable::class.java,
        )
        val notifFields = SwitchrNotificationListenerService::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) }
        val visited = IdentityHashMap<Any, Boolean>()
        val queue = ArrayDeque<Pair<String, Any>>()

        for (field in notifFields) {
            for (forbidden in forbiddenTypes) {
                assertFalse(
                    "Static field ${field.name} must not retain ${forbidden.simpleName}",
                    forbidden.isAssignableFrom(field.type),
                )
            }
            if (runCatching { field.isAccessible = true }.isSuccess) {
                val value = field.get(null)
                if (value != null && visited.put(value, true) == null) {
                    queue.addLast(field.name to value)
                }
            }
        }
        while (queue.isNotEmpty()) {
            val (path, instance) = queue.removeFirst()
            val runtimeClass = instance.javaClass
            for (forbidden in forbiddenTypes) {
                assertFalse(
                    "NotificationListener static graph '$path' (${runtimeClass.name}) must not retain ${forbidden.simpleName}",
                    forbidden.isAssignableFrom(runtimeClass),
                )
            }
            if (instance is String || instance is Number || instance is Boolean || instance is Enum<*> || instance is Class<*>) {
                continue
            }
            if (instance is StateFlow<*>) {
                instance.value?.let { v ->
                    if (visited.put(v, true) == null) queue.addLast("$path.value" to v)
                }
            }
            if (runtimeClass.name.startsWith("com.switchr.app.")) {
                var cls: Class<*>? = runtimeClass
                while (cls != null && cls.name.startsWith("com.switchr.app.")) {
                    for (nestedField in cls.declaredFields) {
                        if (Modifier.isStatic(nestedField.modifiers)) continue
                        for (forbidden in forbiddenTypes) {
                            assertFalse(
                                "Nested field $path.${nestedField.name} must not declare ${forbidden.simpleName}",
                                forbidden.isAssignableFrom(nestedField.type),
                            )
                        }
                        if (runCatching { nestedField.isAccessible = true }.isSuccess) {
                            nestedField.get(instance)?.let { v ->
                                if (visited.put(v, true) == null) queue.addLast("$path.${nestedField.name}" to v)
                            }
                        }
                    }
                    cls = cls.superclass
                }
            }
        }

        // Zero coupling from SwitchrNotificationListenerService -> SwitchrAccessibilityService
        val allNotifTypes = buildList {
            for (f in SwitchrNotificationListenerService::class.java.declaredFields) add(f.type)
            for (f in SwitchrNotificationListenerService.Companion::class.java.declaredFields) add(f.type)
            for (m in SwitchrNotificationListenerService::class.java.declaredMethods) {
                add(m.returnType)
                addAll(m.parameterTypes)
            }
        }
        assertFalse(
            "SwitchrNotificationListenerService must never depend on SwitchrAccessibilityService",
            allNotifTypes.any { SwitchrAccessibilityService::class.java.isAssignableFrom(it) },
        )

        // 2. Quick Search window/IME immunity counterexamples
        val imeSet = setOf("com.google.android.inputmethod.latin")
        assertTrue(
            shouldIgnoreAccessibilityEventDuringQuickSearch(
                isQuickSearchOpen = true,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventPackageName = "com.switchr.app",
                ownPackageName = "com.switchr.app",
                knownImePackages = imeSet,
            ),
        )
        assertTrue(
            shouldIgnoreAccessibilityEventDuringQuickSearch(
                isQuickSearchOpen = true,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventPackageName = "com.google.android.inputmethod.latin",
                ownPackageName = "com.switchr.app",
                knownImePackages = imeSet,
            ),
        )
        assertTrue(
            shouldIgnoreAccessibilityEventDuringQuickSearch(
                isQuickSearchOpen = true,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventPackageName = WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE,
                ownPackageName = "com.switchr.app",
                knownImePackages = imeSet,
            ),
        )
        // External app change MUST pass through even while Quick Search is open!
        assertFalse(
            shouldIgnoreAccessibilityEventDuringQuickSearch(
                isQuickSearchOpen = true,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventPackageName = "org.telegram.messenger",
                ownPackageName = "com.switchr.app",
                knownImePackages = imeSet,
            ),
        )
        // Closed Quick Search MUST NOT ignore own/IME window events!
        assertFalse(
            shouldIgnoreAccessibilityEventDuringQuickSearch(
                isQuickSearchOpen = false,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventPackageName = "com.switchr.app",
                ownPackageName = "com.switchr.app",
                knownImePackages = imeSet,
            ),
        )
    }

    @Test
    fun resolveServiceVisibleSplitAppsCoordinatesTrackerWindowLookupShizukuAndInstantCleanup() {
        val portrait = ScreenRect(0, 0, 1080, 2424)
        val ownPkg = "com.switchr.app"
        val homePkgs = setOf("com.google.android.apps.nexuslauncher")
        val nonApps = setOf(WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE, "com.google.android.inputmethod.latin")
        val appA = AppProfileKey("com.app.a", 0)
        val appB = AppProfileKey("com.app.b", 0)
        val appC = AppProfileKey("com.app.c", 0)

        val splitWindows = listOf(
            ObservedWindow(10, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 1200), isActive = true),
            ObservedWindow(11, WindowKind.APPLICATION, ScreenRect(0, 1224, 1080, 2424), isActive = false),
        )
        val singleWindow = listOf(ObservedWindow(10, WindowKind.APPLICATION, portrait, isActive = true))

        val fgCoord = ForegroundResolutionCoordinator()
        val tracker = SplitScreenVisibleAppsTracker()

        // Single-App Split 3A confirmed -> O(1) resolution yields {A, B} even before windows map
        tracker.onSplitPairConfirmed(appA, appB, nowUptimeMs = 1_000L)
        val initialSplit = resolveServiceVisibleSplitApps(
            tracker = tracker,
            foregroundCoordinator = fgCoord,
            screenBounds = portrait,
            windows = splitWindows,
            effectiveForegroundApp = appA,
            shizukuVisibleApps = emptySet(),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = null,
            nowUptimeMs = 1_100L,
        )
        assertEquals(setOf(appA, appB), initialSplit)

        // Panel replacement App_A -> App_C with stale window state & stale Shizuku snapshot -> returns {C, B}
        fgCoord.onWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 10,
            eventPackageName = appA.packageName,
            windows = splitWindows,
            knownNonAppPackages = nonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = null,
            homePackages = homePkgs,
            nowUptimeMs = 1_200L,
        )
        tracker.onSingleAppLaunchedInContext(
            target = appC,
            replacedOrigin = appA,
            isSplitScreenActive = true,
            nowUptimeMs = 1_300L,
        )
        val replacedSplit = resolveServiceVisibleSplitApps(
            tracker = tracker,
            foregroundCoordinator = fgCoord,
            screenBounds = portrait,
            windows = splitWindows,
            effectiveForegroundApp = appC,
            shizukuVisibleApps = setOf(appA, appB),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = null,
            nowUptimeMs = 1_400L,
        )
        assertEquals(listOf(appC, appB), replacedSplit.toList())

        // Leaving split screen immediately purges visible split set
        val exitedSplit = resolveServiceVisibleSplitApps(
            tracker = tracker,
            foregroundCoordinator = fgCoord,
            screenBounds = portrait,
            windows = singleWindow,
            effectiveForegroundApp = appC,
            shizukuVisibleApps = setOf(appC, appB),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = null,
            nowUptimeMs = 1_500L,
        )
        assertTrue(exitedSplit.isEmpty())
    }

    @Test
    fun resolveLiveExternalForegroundAppProtectsHostedStubFromHostMaskingWhileRespectingExplicitSearchAndTtl() {
        val gsa = HostedAppIdentityResolver.GSA_PACKAGE
        val gemini = HostedAppIdentityResolver.GEMINI_STUB_PACKAGE
        val gsaApp = AppProfileKey(gsa, 0)
        val geminiApp = AppProfileKey(gemini, 0)
        val nonApps = WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES
        val pendingFromSearch = PendingLaunchState(
            targetPackage = gemini,
            originPackage = gsa,
            preLaunchAppWindowIds = intArrayOf(40),
            launchedAtUptimeMs = 1_000L,
        )

        // Launching bard from SearchActivity while 4B in-flight still reports GSA with topTaskIsExplicitHostOwn=true
        // MUST NOT mask pendingApp=bard!
        assertEquals(
            geminiApp,
            resolveLiveExternalForegroundApp(
                currentForegroundApp = gsaApp,
                shizukuTopTaskApp = gsaApp,
                mruExternalForegroundApp = gsaApp,
                ownPackageName = "com.switchr.app",
                knownNonAppPackages = nonApps,
                tier1UpdatedAtUptimeMs = 950L,
                shizukuCapturedAtUptimeMs = 1_200L,
                shizukuTopTaskIsVisible = true,
                pendingLaunch = pendingFromSearch,
                nowUptimeMs = 1_250L,
                shizukuTopTaskIsExplicitHostOwn = true,
            ),
        )

        // After pendingLaunch TTL expires and window is closed (or 4B explicit host own), tier2=GSA wins
        assertEquals(
            gsaApp,
            resolveLiveExternalForegroundApp(
                currentForegroundApp = geminiApp,
                shizukuTopTaskApp = gsaApp,
                mruExternalForegroundApp = geminiApp,
                ownPackageName = "com.switchr.app",
                knownNonAppPackages = nonApps,
                tier1UpdatedAtUptimeMs = 1_000L,
                shizukuCapturedAtUptimeMs = 2_900L,
                shizukuTopTaskIsVisible = true,
                pendingLaunch = pendingFromSearch,
                nowUptimeMs = 2_900L,
                tier1TrackedHostedWindowPresent = false,
                shizukuTopTaskIsHostedStub = false,
                shizukuTopTaskIsExplicitHostOwn = true,
            ),
        )

        // Steady state: tracked hosted window protects bard against generic GSA 4B,
        // while explicit SearchActivity (shizukuTopTaskIsExplicitHostOwn=true) or missing window allows GSA to win
        assertEquals(
            geminiApp,
            resolveLiveExternalForegroundApp(
                currentForegroundApp = geminiApp,
                shizukuTopTaskApp = gsaApp,
                mruExternalForegroundApp = geminiApp,
                ownPackageName = "com.switchr.app",
                knownNonAppPackages = nonApps,
                tier1UpdatedAtUptimeMs = 2_000L,
                shizukuCapturedAtUptimeMs = 2_500L,
                shizukuTopTaskIsVisible = true,
                tier1TrackedHostedWindowPresent = true,
                shizukuTopTaskIsHostedStub = false,
                shizukuTopTaskIsExplicitHostOwn = false,
            ),
        )
        assertEquals(
            gsaApp,
            resolveLiveExternalForegroundApp(
                currentForegroundApp = geminiApp,
                shizukuTopTaskApp = gsaApp,
                mruExternalForegroundApp = geminiApp,
                ownPackageName = "com.switchr.app",
                knownNonAppPackages = nonApps,
                tier1UpdatedAtUptimeMs = 2_000L,
                shizukuCapturedAtUptimeMs = 2_500L,
                shizukuTopTaskIsVisible = true,
                tier1TrackedHostedWindowPresent = true,
                shizukuTopTaskIsHostedStub = false,
                shizukuTopTaskIsExplicitHostOwn = true,
            ),
        )
    }

    @Test
    fun endToEndHostedGeminiToChromeToSwitchrOffersGeminiFirst() = kotlinx.coroutines.test.runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val chromePkg = "com.android.chrome"
        val gemini = HostedAppIdentityResolver.GEMINI_STUB_PACKAGE
        val gsa = HostedAppIdentityResolver.GSA_PACKAGE
        val homePkgs = setOf(homePkg)
        val nonApps = WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES
        val screen = ScreenRect(0, 0, 1080, 2424)
        val strip = ScreenRect(0, 500, 53, 1025)

        val catalogMap = mapOf(
            AppProfileKey(gemini, 0) to LaunchableAppInfo(gemini, "BardEntry", "Gemini"),
            AppProfileKey(gsa, 0) to LaunchableAppInfo(gsa, HostedAppIdentityResolver.GSA_PRIMARY_SEARCH_ACTIVITY, "Google"),
            AppProfileKey(chromePkg, 0) to LaunchableAppInfo(chromePkg, "ChromeTabbedActivity", "Chrome"),
        )
        val validPkgs = setOf(gemini, gsa, chromePkg, homePkg)
        val validApps = catalogMap.keys + AppProfileKey(homePkg, 0)
        var persisted = MruPersistedState()
        val engine = MruEngine(
            ownPackageName = ownPkg,
            catalog = object : LaunchableAppCatalog {
                override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot.fromKeyedApps(catalogMap)
            },
            imeResolver = object : ImePackageResolver {
                override fun queryImePackages(): Set<String> = emptySet()
            },
            homeResolver = { homePkgs },
            usageStatsGateway = object : UsageStatsGateway {
                override fun checkPermission(): UsageStatsPermissionState = UsageStatsPermissionState.DENIED
                override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()
            },
            persistence = object : MruPersistenceStore {
                override suspend fun readState(): MruPersistedState = persisted
                override suspend fun writeState(state: MruPersistedState) { persisted = state }
                override suspend fun writeMruEntries(entries: List<MruEntry>) {
                    persisted = persisted.copy(mruEntries = entries)
                }
            },
            engineScope = backgroundScope,
        )
        engine.hydrate()

        val fgCoord = ForegroundResolutionCoordinator()
        var nowMs = 5_000L
        var latestWindows: List<ObservedWindow> = emptyList()
        var shizukuSnap = RunningTasksSnapshot()
        val launched = mutableListOf<String>()
        val privCtrl = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.ShizukuReady
            override val isForceCloseSupported: Boolean = true
            override fun launchApp(packageName: String): LaunchAppResult {
                launched += packageName
                return LaunchAppResult.Launched(true)
            }
            override fun launchAppAdjacent(packageName: String): LaunchAppResult = LaunchAppResult.Launched(true)
            override fun queryRunningPackages(): Set<String> = shizukuSnap.runningPackages
            override fun queryRunningTasksSnapshot(): RunningTasksSnapshot = shizukuSnap
            override fun closeApp(packageName: String, taskId: Int?): CloseAppResult = CloseAppResult.Closed(true)
        }
        val renderer = NoOpSwitcherRenderer()
        val actionCoord = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = privCtrl,
        )
        val switcherHub = SwitcherRuntimeHub().apply {
            publishConfig(SwitcherConfig(quickFlipEnabled = false, liveSwitchingEnabled = false))
        }
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = renderer,
            actionCoordinator = actionCoord,
            triggerRuntimeHub = EdgeTriggerRuntimeHub(ownPackageName = ownPkg),
            switcherRuntimeHub = switcherHub,
            clock = SwitcherClock { nowMs },
            timerScheduler = object : GestureTimerScheduler {
                override fun scheduleAt(token: TimerToken, uptimeMs: Long) = Unit
                override fun cancel(token: TimerToken) = Unit
                override fun cancelAll() = Unit
            },
            frameClockDriver = object : FrameClockDriver {
                override var isRunning: Boolean = false
                override fun start(callback: FrameTickCallback) { isRunning = true }
                override fun stop() { isRunning = false }
            },
            hapticPerformer = {},
            scrollerPort = DeterministicInertialScroller(SwitcherClock { nowMs }),
            onDelegatedBack = { true },
            mruSnapshotProvider = { engine.state.value },
            homePackagesProvider = { homePkgs },
            actionExecutor = SwitcherActionExecutor.INLINE,
            ownPackageName = ownPkg,
            liveForegroundAppProvider = {
                val fgState = fgCoord.state
                val fgApp = fgState.currentForegroundApp
                val trackedHosted = fgApp != null &&
                    HostedAppIdentityResolver.isKnownStubPackage(fgApp.packageName) &&
                    latestWindows.any {
                        it.kind == WindowKind.APPLICATION && fgCoord.peekTrackedWindowApp(it.id) == fgApp
                    }
                resolveLiveExternalForegroundApp(
                    currentForegroundApp = fgApp,
                    shizukuTopTaskApp = shizukuSnap.topTaskApp,
                    mruExternalForegroundApp = engine.state.value.currentExternalForegroundApp,
                    ownPackageName = ownPkg,
                    knownNonAppPackages = nonApps,
                    tier1UpdatedAtUptimeMs = fgState.tier1UpdatedAtUptimeMs,
                    shizukuCapturedAtUptimeMs = shizukuSnap.capturedAtUptimeMs,
                    shizukuTopTaskIsVisible = shizukuSnap.isTopTaskVisible,
                    pendingLaunch = fgState.pendingLaunch,
                    nowUptimeMs = nowMs,
                    tier1IsConfirmedHomeWithoutPackage = fgState.isConfirmedHomeWithoutPackage,
                    tier1TrackedHostedWindowPresent = trackedHosted,
                    shizukuTopTaskIsHostedStub = shizukuSnap.topTaskIsHostedStub,
                    shizukuTopTaskIsExplicitHostOwn = shizukuSnap.topTaskIsExplicitHostOwn,
                )
            },
        )

        // 1. User opens Gemini (trampoline -> GSA/RobinActivity)
        val winGemini = ObservedWindow(42, WindowKind.APPLICATION, screen, isActive = true)
        latestWindows = listOf(winGemini)
        val geminiOutcome = fgCoord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            42,
            gsa,
            latestWindows,
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = nowMs,
            eventClassName = "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity",
            knownValidForegroundApps = validApps,
        )
        engine.enqueueWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            42,
            geminiOutcome.packageName,
            observedWindows = latestWindows,
            dynamicImePackages = nonApps,
            eventUserId = geminiOutcome.userId,
        )
        engine.awaitEventQueueIdle()

        // 2. User switches to Chrome
        nowMs += 200L
        val winChrome = ObservedWindow(43, WindowKind.APPLICATION, screen, isActive = true)
        latestWindows = listOf(winChrome)
        val chromeOutcome = fgCoord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            43,
            chromePkg,
            latestWindows,
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = nowMs,
            eventClassName = "org.chromium.chrome.browser.ChromeTabbedActivity",
            knownValidForegroundApps = validApps,
        )
        engine.enqueueWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            43,
            chromeOutcome.packageName,
            observedWindows = latestWindows,
            dynamicImePackages = nonApps,
            eventUserId = chromeOutcome.userId,
        )
        engine.awaitEventQueueIdle()

        // 3. In Chrome, user opens Slide -> Gemini MUST be offered first (never GSA!), and committing launches Gemini
        nowMs += 100L
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 800f, nowMs, strip, emptyList(), screen, 2.625f,
            ),
        )
        nowMs += 30L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 800f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        val offered = renderer.currentState.items.getOrNull(renderer.currentState.selectedIndex)
        assertEquals(gemini, offered?.packageName)
        nowMs += 20L
        coord.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            320f, 800f, nowMs, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(listOf(gemini), launched)

        coord.teardown()
        engine.close()
    }

    @Test
    fun unresolvedWebApkHostArbitrationAndEndToEndPreservePwaAndRestoreSlack() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val homePkgs = setOf(homePkg)
        val nonApps = WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES
        val chromePkg = WebApkIdentityResolver.CHROME_PACKAGE
        val spotifyPkg = "com.spotify.music"
        val slackPkg = "com.slack"
        val pwaA = "org.chromium.webapk.a1b2c3"
        val pwaB = "org.chromium.webapk.d4e5f6"
        val screen = ScreenRect(0, 0, 1080, 2424)
        val strip = ScreenRect(0, 500, 53, 1025)

        // 1. Unit arbitration of resolveLiveExternalForegroundApp with tier1UnresolvedWebApkWindowActive = true
        assertNull(
            resolveLiveExternalForegroundApp(
                currentForegroundApp = null,
                shizukuTopTaskApp = null,
                mruExternalForegroundApp = AppProfileKey(slackPkg, 0),
                ownPackageName = ownPkg,
                knownNonAppPackages = nonApps,
                tier1UnresolvedWebApkWindowActive = true,
            ),
        )
        assertNull(
            resolveLiveExternalForegroundApp(
                currentForegroundApp = null,
                shizukuTopTaskApp = AppProfileKey(chromePkg, 0),
                mruExternalForegroundApp = AppProfileKey(slackPkg, 0),
                ownPackageName = ownPkg,
                knownNonAppPackages = nonApps,
                tier1UpdatedAtUptimeMs = 5_000L,
                shizukuCapturedAtUptimeMs = 5_500L,
                shizukuTopTaskIsVisible = true,
                tier1UnresolvedWebApkWindowActive = true,
            ),
        )
        assertEquals(
            AppProfileKey(pwaA, 0),
            resolveLiveExternalForegroundApp(
                currentForegroundApp = null,
                shizukuTopTaskApp = AppProfileKey(chromePkg, 0),
                mruExternalForegroundApp = AppProfileKey(pwaA, 0),
                ownPackageName = ownPkg,
                knownNonAppPackages = nonApps,
                tier1UpdatedAtUptimeMs = 5_000L,
                shizukuCapturedAtUptimeMs = 5_500L,
                shizukuTopTaskIsVisible = true,
                tier1UnresolvedWebApkWindowActive = true,
            ),
        )

        // 2. End-to-end integration: ForegroundResolutionCoordinator + MruEngine + SwitcherSessionCoordinator
        val catalogMap = mapOf(
            AppProfileKey(spotifyPkg, 0) to LaunchableAppInfo(spotifyPkg, "SpotifyMain", "Spotify"),
            AppProfileKey(slackPkg, 0) to LaunchableAppInfo(slackPkg, "SlackMain", "Slack"),
            AppProfileKey(chromePkg, 0) to LaunchableAppInfo(chromePkg, "ChromeTabbedActivity", "Chrome"),
            AppProfileKey(pwaA, 0) to LaunchableAppInfo(pwaA, "H2OOpaqueMainActivity", "PWA A"),
            AppProfileKey(pwaB, 0) to LaunchableAppInfo(pwaB, "H2OOpaqueMainActivity", "PWA B"),
        )
        val validPkgs = setOf(spotifyPkg, slackPkg, chromePkg, pwaA, pwaB, homePkg)
        val validApps = catalogMap.keys + AppProfileKey(homePkg, 0)

        fun createEngine(): MruEngine {
            var persisted = MruPersistedState()
            return MruEngine(
                ownPackageName = ownPkg,
                catalog = object : LaunchableAppCatalog {
                    override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot.fromKeyedApps(catalogMap)
                },
                imeResolver = object : ImePackageResolver {
                    override fun queryImePackages(): Set<String> = emptySet()
                },
                homeResolver = { homePkgs },
                usageStatsGateway = object : UsageStatsGateway {
                    override fun checkPermission(): UsageStatsPermissionState = UsageStatsPermissionState.DENIED
                    override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()
                },
                persistence = object : MruPersistenceStore {
                    override suspend fun readState(): MruPersistedState = persisted
                    override suspend fun writeState(state: MruPersistedState) { persisted = state }
                    override suspend fun writeMruEntries(entries: List<MruEntry>) {
                        persisted = persisted.copy(mruEntries = entries)
                    }
                },
                engineScope = backgroundScope,
            )
        }

        fun createCoordinator(
            fgCoord: ForegroundResolutionCoordinator,
            engine: MruEngine,
            nowProvider: () -> Long,
            windowsProvider: () -> List<ObservedWindow>,
            renderer: NoOpSwitcherRenderer,
        ): SwitcherSessionCoordinator {
            val switcherHub = SwitcherRuntimeHub().apply {
                publishConfig(SwitcherConfig(quickFlipEnabled = false, liveSwitchingEnabled = false))
            }
            return SwitcherSessionCoordinator(
                sessionId = 1L,
                isSessionActive = { true },
                renderer = renderer,
                actionCoordinator = AppSwitcherActionCoordinator(
                    sessionId = 1L,
                    isSessionActive = { true },
                    globalActionPerformer = { true },
                    privilegedController = StandardController(
                        launchStrategy = object : com.switchr.app.privileged.AppLaunchStrategy {
                            override fun resolveLaunchTarget(packageName: String): Any? = packageName
                            override fun startResolvedTarget(target: Any, flags: Int) = Unit
                        },
                    ),
                ),
                triggerRuntimeHub = EdgeTriggerRuntimeHub(ownPackageName = ownPkg),
                switcherRuntimeHub = switcherHub,
                clock = SwitcherClock { nowProvider() },
                timerScheduler = object : GestureTimerScheduler {
                    override fun scheduleAt(token: TimerToken, uptimeMs: Long) = Unit
                    override fun cancel(token: TimerToken) = Unit
                    override fun cancelAll() = Unit
                },
                frameClockDriver = object : FrameClockDriver {
                    override var isRunning: Boolean = false
                    override fun start(callback: FrameTickCallback) { isRunning = true }
                    override fun stop() { isRunning = false }
                },
                hapticPerformer = {},
                scrollerPort = DeterministicInertialScroller(SwitcherClock { nowProvider() }),
                onDelegatedBack = { true },
                mruSnapshotProvider = { engine.state.value },
                homePackagesProvider = { homePkgs },
                actionExecutor = SwitcherActionExecutor.INLINE,
                ownPackageName = ownPkg,
                liveForegroundAppProvider = {
                    resolveServiceEffectiveLiveForegroundApp(
                        fgState = fgCoord.state,
                        shizukuSnap = null,
                        mruExternalForegroundApp = engine.state.value.currentExternalForegroundApp,
                        observedWindows = windowsProvider(),
                        windowAppLookup = { winId -> fgCoord.peekTrackedWindowApp(winId) },
                        ownPackageName = ownPkg,
                        knownNonAppPackages = nonApps,
                        nowUptimeMs = nowProvider(),
                    )
                },
                liveOriginIsUnresolvedExternalAppProvider = {
                    isServiceLiveOriginUnresolvedExternalApp(
                        fgState = fgCoord.state,
                        shizukuSnap = null,
                        ownPackageName = ownPkg,
                        knownNonAppPackages = nonApps,
                    )
                },
            )
        }

        // Flow A: Spotify -> pwaA resolved -> clear() (A11y restart) -> unresolved host 620 + >3s Dialog -> gesture
        val engineA = createEngine()
        engineA.hydrate()
        val fgA = ForegroundResolutionCoordinator()
        var nowA = 1_000L
        var windowsA: List<ObservedWindow> = emptyList()
        val rendererA = NoOpSwitcherRenderer()
        val coordA = createCoordinator(fgA, engineA, { nowA }, { windowsA }, rendererA)

        windowsA = listOf(ObservedWindow(500, WindowKind.APPLICATION, screen, isActive = true))
        fgA.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            500,
            spotifyPkg,
            windowsA,
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowA,
            knownValidForegroundApps = validApps,
        )
        engineA.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 500, spotifyPkg)
        engineA.awaitEventQueueIdle()

        nowA = 1_500L
        windowsA = listOf(ObservedWindow(620, WindowKind.APPLICATION, screen, isActive = true))
        fgA.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            pwaA,
            windowsA,
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowA,
            knownValidForegroundApps = validApps,
        )
        engineA.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 620, pwaA)
        engineA.awaitEventQueueIdle()

        // Accessibility restart clears fgCoord while singleton MruEngine still remembers pwaA
        fgA.clear()
        nowA = 5_000L
        val hostDeferredA = fgA.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            windowsA,
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowA,
            eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            uniqueInstalledWebApkResolver = { null },
            knownValidForegroundApps = validApps,
        )
        // After fgA.clear(), prevFg is null so ForegroundResolutionCoordinator requests defensive cleanup,
        // while MruEngine.recordUnknownExternalForeground() preserves the already-known WebAPK pwaA.
        assertTrue(hostDeferredA.shouldClearExternalForegroundInMru)
        assertTrue(engineA.enqueueUnknownExternalForeground())
        engineA.awaitEventQueueIdle()
        assertEquals(pwaA, engineA.state.value.currentExternalForegroundPackage)

        nowA = 9_000L
        fgA.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            windowsA,
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowA,
            eventClassName = "android.app.Dialog",
            uniqueInstalledWebApkResolver = { null },
            knownValidForegroundApps = validApps,
        )
        assertNull(fgA.peekLatestTrackedWindowPackage(620))

        assertTrue(
            coordA.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 800f, nowA, strip, emptyList(), screen, 2.625f,
            ),
        )
        coordA.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 800f, nowA + 20L, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(listOf(spotifyPkg, pwaA), rendererA.currentState.items.map { it.packageName })
        assertEquals(0, rendererA.currentState.selectedIndex)
        assertEquals(spotifyPkg, rendererA.currentState.items[0].packageName)
        coordA.teardown()
        engineA.close()

        // Flow B: Spotify -> Slack -> unresolved host 620 -> gesture BEFORE & AFTER draining MruEngine
        val engineB = createEngine()
        engineB.hydrate()
        val fgB = ForegroundResolutionCoordinator()
        var nowB = 1_000L
        var windowsB: List<ObservedWindow> = emptyList()
        val rendererB = NoOpSwitcherRenderer()
        val coordB = createCoordinator(fgB, engineB, { nowB }, { windowsB }, rendererB)

        windowsB = listOf(ObservedWindow(500, WindowKind.APPLICATION, screen, isActive = true))
        fgB.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            500,
            spotifyPkg,
            windowsB,
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowB,
            knownValidForegroundApps = validApps,
        )
        engineB.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 500, spotifyPkg)
        engineB.awaitEventQueueIdle()

        nowB = 1_500L
        windowsB = listOf(ObservedWindow(615, WindowKind.APPLICATION, screen, isActive = true))
        fgB.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            615,
            slackPkg,
            windowsB,
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowB,
            knownValidForegroundApps = validApps,
        )
        engineB.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 615, slackPkg)
        engineB.awaitEventQueueIdle()

        nowB = 2_000L
        windowsB = listOf(ObservedWindow(620, WindowKind.APPLICATION, screen, isActive = true))
        val hostDeferredB = fgB.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            windowsB,
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowB,
            eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            uniqueInstalledWebApkResolver = { null },
            knownValidForegroundApps = validApps,
        )
        assertTrue(hostDeferredB.shouldClearExternalForegroundInMru)

        // Gesture BEFORE draining MruEngine (snapshot still has Slack demoted) -> synchronous reconciliation restores Slack at index 0!
        assertTrue(
            coordB.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 800f, nowB, strip, emptyList(), screen, 2.625f,
            ),
        )
        coordB.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 800f, nowB + 20L, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(listOf(slackPkg, spotifyPkg), rendererB.currentState.items.map { it.packageName })
        assertEquals(0, rendererB.currentState.selectedIndex)
        coordB.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_CANCEL,
            320f, 800f, nowB + 40L, strip, emptyList(), screen, 2.625f,
        )

        // Now drain enqueueUnknownExternalForeground() and verify repeated reconcile doesn't need to re-enqueue
        assertTrue(engineB.enqueueUnknownExternalForeground())
        engineB.awaitEventQueueIdle()
        assertNull(engineB.state.value.currentExternalForegroundPackage)
        assertEquals(listOf(slackPkg, spotifyPkg), engineB.state.value.leftSwitcherItems.map { it.packageName })
        val snapAfterDrain = engineB.state.value
        assertFalse(
            !snapAfterDrain.currentExternalForegroundPackage.isNullOrBlank() &&
                !WebApkIdentityResolver.isWebApkPackage(snapAfterDrain.currentExternalForegroundPackage),
        )

        assertTrue(
            coordB.onEdgeTouch(
                EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 800f, nowB + 100L, strip, emptyList(), screen, 2.625f,
            ),
        )
        coordB.onEdgeTouch(
            EdgeSide.LEFT, com.switchr.app.trigger.EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            320f, 800f, nowB + 120L, strip, emptyList(), screen, 2.625f,
        )
        assertEquals(listOf(slackPkg, spotifyPkg), rendererB.currentState.items.map { it.packageName })
        assertEquals(0, rendererB.currentState.selectedIndex)
        coordB.teardown()
        engineB.close()
    }

    @Test
    fun dualProfileUsageStatsDisambiguationVirtualTimeColdStartsAndCancellation() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val dualPkg = "com.pedidosya"
        val slackPkg = "com.slack"
        val screen = ScreenRect(0, 0, 1080, 2424)
        val nonApps = setOf(WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE)
        val homePkgs = setOf(homePkg)
        val catalogMap = mapOf(
            AppProfileKey(dualPkg, 0) to LaunchableAppInfo(dualPkg, "$dualPkg.Main0", "PedidosYa", 0, false),
            AppProfileKey(dualPkg, 10) to LaunchableAppInfo(dualPkg, "$dualPkg.Main10", "PedidosYa W", 10, true),
            AppProfileKey(slackPkg, 0) to LaunchableAppInfo(slackPkg, "$slackPkg.Main", "Slack", 0, false),
        )
        val validPkgs = setOf(dualPkg, slackPkg, homePkg)
        val validApps = catalogMap.keys + AppProfileKey(homePkg, 0)
        val dualResolver: (String) -> Int? = { if (it == dualPkg) 10 else null }
        val win758 = ObservedWindow(758, WindowKind.APPLICATION, screen, isActive = true)

        suspend fun runScenario(
            startingWindow: Boolean,
            u0ResumeDelayMs: Long?,
            switchToSlackAtMs: Long? = null,
            cancelSessionAtMs: Long? = null,
        ): Triple<ForegroundResolutionCoordinator, MruEngine, Int> {
            var nowWallMs = 100_000L
            var nowUptimeMs = 1_000L
            val transitionStartWall = nowWallMs
            var windows = listOf(win758)
            var persisted = MruPersistedState()
            val gateway = object : UsageStatsGateway {
                override fun checkPermission(): UsageStatsPermissionState = UsageStatsPermissionState.GRANTED
                override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()
                override fun queryLifecycleEvents(
                    beginEpochMs: Long,
                    endEpochMs: Long,
                ): List<com.switchr.app.mru.UsageLifecycleEvent> {
                    val elapsed = nowWallMs - transitionStartWall
                    return if (u0ResumeDelayMs != null && elapsed >= u0ResumeDelayMs) {
                        listOf(
                            com.switchr.app.mru.UsageLifecycleEvent(
                                dualPkg,
                                "$dualPkg.Main0",
                                com.switchr.app.mru.UsageLifecycleEventKind.ACTIVITY_RESUMED,
                                transitionStartWall + u0ResumeDelayMs,
                            ),
                        )
                    } else {
                        listOf(
                            com.switchr.app.mru.UsageLifecycleEvent(
                                slackPkg,
                                "$slackPkg.Main",
                                com.switchr.app.mru.UsageLifecycleEventKind.ACTIVITY_PAUSED,
                                transitionStartWall - 50L,
                            ),
                        )
                    }
                }
            }
            val engine = MruEngine(
                ownPackageName = ownPkg,
                catalog = object : LaunchableAppCatalog {
                    override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot.fromKeyedApps(catalogMap)
                },
                imeResolver = object : ImePackageResolver {
                    override fun queryImePackages(): Set<String> = emptySet()
                },
                homeResolver = { homePkgs },
                usageStatsGateway = gateway,
                persistence = object : MruPersistenceStore {
                    override suspend fun readState(): MruPersistedState = persisted
                    override suspend fun writeState(state: MruPersistedState) { persisted = state }
                    override suspend fun writeMruEntries(entries: List<MruEntry>) {
                        persisted = persisted.copy(mruEntries = entries)
                    }
                },
                clock = com.switchr.app.mru.MruClock { nowWallMs },
                engineScope = backgroundScope,
            )
            engine.hydrate()
            val fg = ForegroundResolutionCoordinator()
            val outcome = fg.onWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                758,
                dualPkg,
                windows,
                nonApps,
                ownPkg,
                validPkgs,
                homePkgs,
                nowUptimeMs = nowUptimeMs,
                eventClassName = if (startingWindow) "android.widget.FrameLayout" else "$dualPkg.Main0",
                knownValidForegroundApps = validApps,
                dualSecondaryProfileUserIdResolver = dualResolver,
                wallClockEpochMs = transitionStartWall,
            )
            engine.enqueueWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                758,
                dualPkg,
                eventClassName = if (startingWindow) "android.widget.FrameLayout" else "$dualPkg.Main0",
                observedWindows = windows,
                eventUserId = outcome.userId,
                provisionalChainId = outcome.dualProfileChainId,
            )
            engine.awaitEventQueueIdle()

            var uiRefreshes = 0
            var sessionValid = true
            var elapsedVirtual = 0L
            runDualProfileUsageStatsDisambiguation(
                foregroundCoordinator = fg,
                mruEngine = engine,
                packageName = dualPkg,
                secondaryUserId = 10,
                expectedWindowId = 758,
                expectedEpoch = outcome.dualProfileEpoch,
                isStartingWindow = outcome.isDualProfileStartingWindow,
                transitionStartedEpochMs = outcome.dualProfileTransitionStartedEpochMs,
                prevForegroundApp = AppProfileKey(slackPkg, 0),
                isSessionValid = { sessionValid },
                windowsProvider = { windows },
                screenBoundsProvider = { screen },
                uptimeMsProvider = { nowUptimeMs },
                onResolvedUiRefresh = { uiRefreshes++ },
                delayFn = { stepMs ->
                    var advanced = 0L
                    if (switchToSlackAtMs != null && elapsedVirtual < switchToSlackAtMs && elapsedVirtual + stepMs >= switchToSlackAtMs) {
                        val deltaToSwitch = switchToSlackAtMs - elapsedVirtual
                        elapsedVirtual += deltaToSwitch
                        nowWallMs += deltaToSwitch
                        nowUptimeMs += deltaToSwitch
                        advanced += deltaToSwitch
                        val slackWin = ObservedWindow(800, WindowKind.APPLICATION, screen, isActive = true)
                        windows = listOf(slackWin, win758.copy(isActive = false))
                        fg.onWindowStateChanged(
                            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                            800,
                            slackPkg,
                            windows,
                            nonApps,
                            ownPkg,
                            validPkgs,
                            homePkgs,
                            nowUptimeMs = nowUptimeMs,
                            eventClassName = "$slackPkg.Main",
                            knownValidForegroundApps = validApps,
                            dualSecondaryProfileUserIdResolver = dualResolver,
                            wallClockEpochMs = nowWallMs,
                        )
                        engine.enqueueWindowStateChanged(
                            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                            800,
                            slackPkg,
                            observedWindows = windows,
                            eventUserId = 0,
                        )
                    }
                    if (cancelSessionAtMs != null && elapsedVirtual + (stepMs - advanced) >= cancelSessionAtMs) {
                        sessionValid = false
                    }
                    val remaining = stepMs - advanced
                    elapsedVirtual += remaining
                    nowWallMs += remaining
                    nowUptimeMs += remaining
                },
            )
            engine.awaitEventQueueIdle()
            return Triple(fg, engine, uiRefreshes)
        }

        // 1. Cold-start u0 at 650 ms (starting window): 0 flips to u10
        val (fg650, eng650, ref650) = runScenario(startingWindow = true, u0ResumeDelayMs = 650L)
        assertEquals(0, ref650)
        assertEquals(0, fg650.state.currentForegroundUserId)
        assertEquals(AppProfileKey(dualPkg, 0), eng650.state.value.mruHistory.first().profileKey)
        eng650.close()

        // 2. Warm u0 at 180 ms (starting window): confirms u0 early
        val (fgWarm, engWarm, refWarm) = runScenario(startingWindow = true, u0ResumeDelayMs = 180L)
        assertEquals(0, refWarm)
        assertEquals(0, fgWarm.state.currentForegroundUserId)
        engWarm.close()

        // 3. Cold-start u0 at 4_500 ms: starting window NEVER commits u10, chain survives until Caso B + 150 ms confirms u0
        run {
            var nowWall4500 = 200_000L
            var nowUptime4500 = 10_000L
            val transitionStart4500 = nowWall4500
            var persisted4500 = MruPersistedState()
            val gateway4500 = object : UsageStatsGateway {
                override fun checkPermission(): UsageStatsPermissionState = UsageStatsPermissionState.GRANTED
                override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()
                override fun queryLifecycleEvents(
                    beginEpochMs: Long,
                    endEpochMs: Long,
                ): List<com.switchr.app.mru.UsageLifecycleEvent> {
                    val elapsed = nowWall4500 - transitionStart4500
                    return if (elapsed >= 4_500L) {
                        listOf(
                            com.switchr.app.mru.UsageLifecycleEvent(
                                dualPkg,
                                "$dualPkg.Main0",
                                com.switchr.app.mru.UsageLifecycleEventKind.ACTIVITY_RESUMED,
                                transitionStart4500 + 4_500L,
                            ),
                        )
                    } else {
                        listOf(
                            com.switchr.app.mru.UsageLifecycleEvent(
                                slackPkg,
                                "$slackPkg.Main",
                                com.switchr.app.mru.UsageLifecycleEventKind.ACTIVITY_PAUSED,
                                transitionStart4500 - 50L,
                            ),
                        )
                    }
                }
            }
            val engine4500 = MruEngine(
                ownPackageName = ownPkg,
                catalog = object : LaunchableAppCatalog {
                    override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot.fromKeyedApps(catalogMap)
                },
                imeResolver = object : ImePackageResolver {
                    override fun queryImePackages(): Set<String> = emptySet()
                },
                homeResolver = { homePkgs },
                usageStatsGateway = gateway4500,
                persistence = object : MruPersistenceStore {
                    override suspend fun readState(): MruPersistedState = persisted4500
                    override suspend fun writeState(state: MruPersistedState) { persisted4500 = state }
                    override suspend fun writeMruEntries(entries: List<MruEntry>) {
                        persisted4500 = persisted4500.copy(mruEntries = entries)
                    }
                },
                clock = com.switchr.app.mru.MruClock { nowWall4500 },
                engineScope = backgroundScope,
            )
            engine4500.hydrate()
            val fg4500 = ForegroundResolutionCoordinator()
            val caseA4500 = fg4500.onWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                758,
                dualPkg,
                listOf(win758),
                nonApps,
                ownPkg,
                validPkgs,
                homePkgs,
                nowUptimeMs = nowUptime4500,
                eventClassName = "android.widget.FrameLayout",
                knownValidForegroundApps = validApps,
                dualSecondaryProfileUserIdResolver = dualResolver,
                wallClockEpochMs = transitionStart4500,
            )
            engine4500.enqueueWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                758,
                dualPkg,
                eventClassName = "android.widget.FrameLayout",
                observedWindows = listOf(win758),
                eventUserId = caseA4500.userId,
                provisionalChainId = caseA4500.dualProfileChainId,
            )
            engine4500.awaitEventQueueIdle()
            var flips4500 = 0
            runDualProfileUsageStatsDisambiguation(
                foregroundCoordinator = fg4500,
                mruEngine = engine4500,
                packageName = dualPkg,
                secondaryUserId = 10,
                expectedWindowId = 758,
                expectedEpoch = caseA4500.dualProfileEpoch,
                isStartingWindow = true,
                transitionStartedEpochMs = transitionStart4500,
                prevForegroundApp = AppProfileKey(slackPkg, 0),
                isSessionValid = { true },
                windowsProvider = { listOf(win758) },
                screenBoundsProvider = { screen },
                uptimeMsProvider = { nowUptime4500 },
                onResolvedUiRefresh = { flips4500++ },
                delayFn = { stepMs ->
                    nowWall4500 += stepMs
                    nowUptime4500 += stepMs
                },
            )
            assertEquals(0, flips4500)
            assertTrue(fg4500.isDualProfileEpochActive(caseA4500.dualProfileEpoch))
            assertEquals(AppProfileKey(dualPkg, 0), fg4500.state.currentForegroundApp)

            nowWall4500 = transitionStart4500 + 4_500L
            nowUptime4500 = 10_000L + 4_500L
            val caseB4500 = fg4500.onWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                758,
                dualPkg,
                listOf(win758),
                nonApps,
                ownPkg,
                validPkgs,
                homePkgs,
                nowUptimeMs = nowUptime4500,
                eventClassName = "$dualPkg.Main0",
                knownValidForegroundApps = validApps,
                dualSecondaryProfileUserIdResolver = dualResolver,
                wallClockEpochMs = nowWall4500,
            )
            assertTrue(caseB4500.requiresDualProfileDisambiguation)
            assertFalse(caseB4500.isDualProfileStartingWindow)
            assertEquals(caseA4500.dualProfileChainId, caseB4500.dualProfileChainId)
            runDualProfileUsageStatsDisambiguation(
                foregroundCoordinator = fg4500,
                mruEngine = engine4500,
                packageName = dualPkg,
                secondaryUserId = 10,
                expectedWindowId = 758,
                expectedEpoch = caseB4500.dualProfileEpoch,
                isStartingWindow = false,
                transitionStartedEpochMs = caseB4500.dualProfileTransitionStartedEpochMs,
                prevForegroundApp = AppProfileKey(slackPkg, 0),
                isSessionValid = { true },
                windowsProvider = { listOf(win758) },
                screenBoundsProvider = { screen },
                uptimeMsProvider = { nowUptime4500 },
                onResolvedUiRefresh = { flips4500++ },
                delayFn = { stepMs ->
                    nowWall4500 += stepMs
                    nowUptime4500 += stepMs
                },
            )
            engine4500.awaitEventQueueIdle()
            assertEquals(0, flips4500)
            assertEquals(AppProfileKey(dualPkg, 0), fg4500.state.currentForegroundApp)
            assertEquals(AppProfileKey(dualPkg, 0), engine4500.state.value.mruHistory.first().profileKey)
            engine4500.close()
        }

        // 4. Real Activity (Caso B) for u10 commits u10 after 150 ms
        val (fgWork, engWork, refWork) = runScenario(startingWindow = false, u0ResumeDelayMs = null)
        assertEquals(1, refWork)
        assertEquals(AppProfileKey(dualPkg, 10), fgWork.state.currentForegroundApp)
        assertEquals(AppProfileKey(dualPkg, 10), engWork.state.value.mruHistory.first().profileKey)
        engWork.close()

        // 5. Background u10 resolution after Quick Switch to Slack@0 at 60 ms keeps Slack@0 foreground
        val (fgBg, engBg, refBg) = runScenario(startingWindow = false, u0ResumeDelayMs = null, switchToSlackAtMs = 60L)
        assertEquals(1, refBg)
        assertEquals(AppProfileKey(slackPkg, 0), fgBg.state.currentForegroundApp)
        assertEquals(AppProfileKey(dualPkg, 10), fgBg.peekTrackedWindowApp(758))
        assertEquals(AppProfileKey(slackPkg, 0), engBg.state.value.mruHistory.first().profileKey)
        assertEquals(AppProfileKey(dualPkg, 10), engBg.state.value.mruHistory[1].profileKey)
        engBg.close()

        // 6. Session cancellation aborts cleanly without touching foreground or MRU
        val (fgCancel, engCancel, refCancel) = runScenario(startingWindow = false, u0ResumeDelayMs = null, cancelSessionAtMs = 50L)
        assertEquals(0, refCancel)
        assertEquals(0, fgCancel.state.currentForegroundUserId)
        assertEquals(AppProfileKey(dualPkg, 0), engCancel.state.value.mruHistory.first().profileKey)
        engCancel.close()
    }

    @Test
    fun dualProfileEndToEndSlideOrderAndSplitScreenOffersThirdApp() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val chromePkg = WebApkIdentityResolver.CHROME_PACKAGE
        val dualPkg = "com.pedidosya"
        val slackPkg = "com.slack"
        val topHalf = ScreenRect(0, 0, 1080, 1200)
        val botHalf = ScreenRect(0, 1224, 1080, 2424)
        val screen = ScreenRect(0, 0, 1080, 2424)
        val homePkgs = setOf(homePkg)
        val nonApps = setOf(WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE)
        val catalogMap = mapOf(
            AppProfileKey(chromePkg, 0) to LaunchableAppInfo(chromePkg, "Main", "Chrome", 0, false),
            AppProfileKey(dualPkg, 0) to LaunchableAppInfo(dualPkg, "$dualPkg.Main0", "PedidosYa", 0, false),
            AppProfileKey(dualPkg, 10) to LaunchableAppInfo(dualPkg, "$dualPkg.Main10", "PedidosYa W", 10, true),
            AppProfileKey(slackPkg, 0) to LaunchableAppInfo(slackPkg, "$slackPkg.Main", "Slack", 0, false),
        )
        val validPkgs = setOf(chromePkg, dualPkg, slackPkg, homePkg)
        val validApps = catalogMap.keys + AppProfileKey(homePkg, 0)
        val dualResolver: (String) -> Int? = { if (it == dualPkg) 10 else null }

        var nowWall = 50_000L
        var persisted = MruPersistedState()
        val engine = MruEngine(
            ownPackageName = ownPkg,
            catalog = object : LaunchableAppCatalog {
                override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot.fromKeyedApps(catalogMap)
            },
            imeResolver = object : ImePackageResolver {
                override fun queryImePackages(): Set<String> = emptySet()
            },
            homeResolver = { homePkgs },
            usageStatsGateway = object : UsageStatsGateway {
                override fun checkPermission(): UsageStatsPermissionState = UsageStatsPermissionState.DENIED
                override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()
            },
            persistence = object : MruPersistenceStore {
                override suspend fun readState(): MruPersistedState = persisted
                override suspend fun writeState(state: MruPersistedState) { persisted = state }
                override suspend fun writeMruEntries(entries: List<MruEntry>) {
                    persisted = persisted.copy(mruEntries = entries)
                }
            },
            clock = com.switchr.app.mru.MruClock { nowWall },
            engineScope = backgroundScope,
        )
        engine.hydrate()
        val fg = ForegroundResolutionCoordinator()

        // Flow 1: Chrome@u0 -> PedidosYa@u10 -> Chrome@u0 -> Slide offers PedidosYa@u10 first
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, chromePkg, capturedAtEpochMs = nowWall)
        nowWall += 1_000L
        val outW = fg.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(ObservedWindow(758, WindowKind.APPLICATION, screen, isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 2_000L,
            eventClassName = "$dualPkg.Main0",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = nowWall,
        )
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, dualPkg, capturedAtEpochMs = nowWall, eventUserId = outW.userId, provisionalChainId = outW.dualProfileChainId)
        val privW = fg.onPrivilegedTopTaskObserved(
            topPackageName = dualPkg,
            topUserId = 10,
            isVisible = true,
            nowUptimeMs = 2_100L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            observedWindows = listOf(ObservedWindow(758, WindowKind.APPLICATION, screen, isActive = true)),
        )
        assertEquals(AppProfileKey(dualPkg, 10), privW.correctedWorkProfileApp)
        engine.correctProvisionalProfileAttribution(dualPkg, privW.correctedPreviousUserId, 10, chainId = privW.correctedChainId, capturedAtEpochMs = nowWall + 50L, updateCurrentForeground = privW.targetWindowIsActive)
        nowWall += 1_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, chromePkg, capturedAtEpochMs = nowWall)
        assertEquals(AppProfileKey(dualPkg, 10), engine.state.value.quickSwitchTarget?.primaryProfileKey)

        // Flow 2: PedidosYa@u0 -> PedidosYa@u10 -> Slide offers PedidosYa@u0 first
        nowWall += 1_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, dualPkg, capturedAtEpochMs = nowWall, eventUserId = 0)
        nowWall += 1_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 790, dualPkg, capturedAtEpochMs = nowWall, eventUserId = 0, provisionalChainId = 99L)
        engine.correctProvisionalProfileAttribution(dualPkg, 0, 10, chainId = 99L, capturedAtEpochMs = nowWall + 50L, updateCurrentForeground = true)
        assertEquals(AppProfileKey(dualPkg, 0), engine.state.value.quickSwitchTarget?.primaryProfileKey)

        // Flow 3: Split-Screen PedidosYa@u0 + PedidosYa@u10 offers Slack@u0 first
        nowWall += 1_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 800, slackPkg, capturedAtEpochMs = nowWall, eventUserId = 0)
        nowWall += 1_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, dualPkg, capturedAtEpochMs = nowWall, eventUserId = 0)
        nowWall += 1_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 790, dualPkg, capturedAtEpochMs = nowWall, eventUserId = 10)
        val splitTracker = SplitScreenVisibleAppsTracker()
        val splitApps = resolveServiceVisibleSplitApps(
            tracker = splitTracker,
            foregroundCoordinator = fg,
            screenBounds = screen,
            windows = listOf(
                ObservedWindow(758, WindowKind.APPLICATION, topHalf, isActive = true),
                ObservedWindow(790, WindowKind.APPLICATION, botHalf, isActive = false),
            ),
            effectiveForegroundApp = AppProfileKey(dualPkg, 10),
            shizukuVisibleApps = setOf(AppProfileKey(dualPkg, 0), AppProfileKey(dualPkg, 10)),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = validPkgs,
            nowUptimeMs = 5_000L,
        )
        engine.updateVisibleSplitApps(splitApps)
        assertEquals(AppProfileKey(slackPkg, 0), engine.state.value.quickSwitchTarget?.primaryProfileKey)
        engine.close()
    }

    @Test
    fun reconnectSharesMonotonicChainIdsSplitScreen4bAntiPoisoningAndMultiProfileCacheInvalidation() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val dualPkg = "com.pedidosya"
        val slackPkg = "com.slack"
        val topHalf = ScreenRect(0, 0, 1080, 1200)
        val botHalf = ScreenRect(0, 1224, 1080, 2424)
        val screen = ScreenRect(0, 0, 1080, 2424)
        val homePkgs = setOf(homePkg)
        val nonApps = setOf(WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE)
        val catalogMap = mapOf(
            AppProfileKey(dualPkg, 0) to LaunchableAppInfo(dualPkg, "$dualPkg.Main0", "PedidosYa", 0, false),
            AppProfileKey(dualPkg, 10) to LaunchableAppInfo(dualPkg, "$dualPkg.Main10", "PedidosYa W", 10, true),
            AppProfileKey(slackPkg, 0) to LaunchableAppInfo(slackPkg, "$slackPkg.Main", "Slack", 0, false),
        )
        val validPkgs = setOf(dualPkg, slackPkg, homePkg)
        val validApps = catalogMap.keys + AppProfileKey(homePkg, 0)
        val dualResolver: (String) -> Int? = { if (it == dualPkg) 10 else null }

        var nowWall = 50_000L
        var persisted = MruPersistedState(
            mruEntries = listOf(MruEntry(dualPkg, "$dualPkg.Main0", 40_000L, 0)),
        )
        val sharedEngine = MruEngine(
            ownPackageName = ownPkg,
            catalog = object : LaunchableAppCatalog {
                override fun queryLaunchableApps(): CatalogSnapshot = CatalogSnapshot.fromKeyedApps(catalogMap)
            },
            imeResolver = object : ImePackageResolver {
                override fun queryImePackages(): Set<String> = emptySet()
            },
            homeResolver = { homePkgs },
            usageStatsGateway = object : UsageStatsGateway {
                override fun checkPermission(): UsageStatsPermissionState = UsageStatsPermissionState.DENIED
                override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()
            },
            persistence = object : MruPersistenceStore {
                override suspend fun readState(): MruPersistedState = persisted
                override suspend fun writeState(state: MruPersistedState) { persisted = state }
                override suspend fun writeMruEntries(entries: List<MruEntry>) {
                    persisted = persisted.copy(mruEntries = entries)
                }
            },
            clock = com.switchr.app.mru.MruClock { nowWall },
            engineScope = backgroundScope,
        )
        sharedEngine.hydrate()

        // (a) Reconnect: new ForegroundResolutionCoordinator against same shared MruEngine uses strictly higher chainId
        val fgSession1 = ForegroundResolutionCoordinator()
        val s1 = fgSession1.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(ObservedWindow(758, WindowKind.APPLICATION, screen, isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 1_000L,
            eventClassName = "$dualPkg.Main0",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = nowWall,
        )
        sharedEngine.recordWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            capturedAtEpochMs = nowWall,
            eventUserId = s1.userId,
            provisionalChainId = s1.dualProfileChainId,
        )
        sharedEngine.correctProvisionalProfileAttribution(dualPkg, 0, 10, chainId = s1.dualProfileChainId, capturedAtEpochMs = nowWall + 50L)

        nowWall += 2_000L
        val fgSession2 = ForegroundResolutionCoordinator()
        val s2 = fgSession2.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(ObservedWindow(758, WindowKind.APPLICATION, screen, isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_000L,
            eventClassName = "$dualPkg.Main0",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = nowWall,
        )
        assertTrue(s2.dualProfileChainId > s1.dualProfileChainId)
        assertTrue(s2.dualProfileEpoch > s1.dualProfileEpoch)
        // Session 2 chain enters as u0 provisional without colliding with resolved session 1 chain
        sharedEngine.recordWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            capturedAtEpochMs = nowWall,
            eventUserId = s2.userId,
            provisionalChainId = s2.dualProfileChainId,
        )
        assertEquals(0, sharedEngine.state.value.currentExternalForegroundUserId)
        assertEquals(AppProfileKey(dualPkg, 0), sharedEngine.state.value.mruHistory.first().profileKey)

        // (d)(i) Split-Screen 4B anti-poisoning: 758 confirmed pkg@u0 + 790 pending chain -> 4B(pkg, 0) must NOT consume 790
        val fgSplitPending = ForegroundResolutionCoordinator()
        val win758 = ObservedWindow(758, WindowKind.APPLICATION, topHalf, isActive = true)
        val win790 = ObservedWindow(790, WindowKind.APPLICATION, botHalf, isActive = false)
        fgSplitPending.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_500L,
            eventClassName = "$dualPkg.Main0",
            eventUserId = 0,
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = nowWall + 50L,
        )
        val pending790 = fgSplitPending.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            790,
            dualPkg,
            listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_600L,
            eventClassName = "$dualPkg.Main0",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = nowWall + 60L,
        )
        val noConsume758 = fgSplitPending.onPrivilegedTopTaskObserved(
            topPackageName = dualPkg,
            topUserId = 0,
            isVisible = true,
            nowUptimeMs = 3_650L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            observedWindows = listOf(win758.copy(isActive = true), win790.copy(isActive = false)),
        )
        val noConsume790 = fgSplitPending.onPrivilegedTopTaskObserved(
            topPackageName = dualPkg,
            topUserId = 0,
            isVisible = true,
            nowUptimeMs = 3_700L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            observedWindows = listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
        )
        assertNull(noConsume758.correctedWorkProfileApp)
        assertEquals(0L, noConsume758.confirmedChainId)
        assertNull(noConsume790.correctedWorkProfileApp)
        assertEquals(0L, noConsume790.confirmedChainId)
        assertTrue(fgSplitPending.isDualProfileEpochActive(pending790.dualProfileEpoch))

        // (d)(ii) Split-Screen 4B anti-poisoning E2E: both panes resolved (758@u0, 790@u10), tap 758 + 4B(pkg, 10) keeps both in MRU with 0 correction
        val fgSplit = ForegroundResolutionCoordinator()
        fgSplit.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 4_000L,
            eventClassName = "$dualPkg.Main0",
            eventUserId = 0,
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = nowWall + 100L,
        )
        fgSplit.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            790,
            dualPkg,
            listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 4_100L,
            eventClassName = "$dualPkg.Main10",
            eventUserId = 10,
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = nowWall + 200L,
        )
        fgSplit.reconcileFromObservedWindows(
            windows = listOf(win758.copy(isActive = true), win790.copy(isActive = false)),
            nowUptimeMs = 4_200L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = validPkgs,
            knownValidForegroundApps = validApps,
        )
        val noPoison = fgSplit.onPrivilegedTopTaskObserved(
            topPackageName = dualPkg,
            topUserId = 10,
            isVisible = true,
            nowUptimeMs = 4_250L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            observedWindows = listOf(win758.copy(isActive = true), win790.copy(isActive = false)),
        )
        assertNull(noPoison.correctedWorkProfileApp)
        assertEquals(0L, noPoison.confirmedChainId)
        assertEquals(AppProfileKey(dualPkg, 0), fgSplit.peekTrackedWindowApp(758))
        assertEquals(AppProfileKey(dualPkg, 10), fgSplit.peekTrackedWindowApp(790))
        assertEquals(0, fgSplit.state.currentForegroundUserId)
        assertTrue(sharedEngine.state.value.mruHistory.any { it.profileKey == AppProfileKey(dualPkg, 0) })
        assertTrue(sharedEngine.state.value.mruHistory.any { it.profileKey == AppProfileKey(dualPkg, 10) })

        // (e) Already-mapped multi-profile window foreground change invalidates 4B cache and emits refresh before 2s TTL expires
        val multiPkgs = setOf(dualPkg)
        var invalidateCalls = 0
        var emitCalls = 0
        val mappedDualReturn = com.switchr.app.trigger.ForegroundWinEventOutcome(
            packageName = dualPkg,
            prevForeground = slackPkg,
            reason = WindowSnapshotAnalyzer.REASON_ACCEPTED_APP,
            matchedWindowKind = WindowKind.APPLICATION,
            shouldPropagateToMru = true,
            shouldNotifyHomeState = true,
            enteredOwnOrHome = false,
            userId = 0,
            prevUserId = 0,
        )
        assertTrue(
            dispatchNonDeferred4bRefresh(
                outcome = mappedDualReturn,
                multiProfilePackages = multiPkgs,
                isShizukuReady = true,
                isCacheExpired = { false },
                invalidateCache = { invalidateCalls++ },
                emitRefresh = { emitCalls++ },
            ),
        )
        assertEquals(1, invalidateCalls)
        assertEquals(1, emitCalls)

        // Profile-only change on same multi-profile package also invalidates and emits
        assertTrue(
            dispatchNonDeferred4bRefresh(
                outcome = mappedDualReturn.copy(prevForeground = dualPkg, userId = 10, prevUserId = 0),
                multiProfilePackages = multiPkgs,
                isShizukuReady = true,
                isCacheExpired = { false },
                invalidateCache = { invalidateCalls++ },
                emitRefresh = { emitCalls++ },
            ),
        )
        assertEquals(2, invalidateCalls)
        assertEquals(2, emitCalls)

        // Negative cases: non-multi-profile package, unchanged foreground, deferred flags, Shizuku not ready
        assertFalse(
            dispatchNonDeferred4bRefresh(
                outcome = mappedDualReturn.copy(packageName = slackPkg, prevForeground = dualPkg),
                multiProfilePackages = multiPkgs,
                isShizukuReady = true,
                isCacheExpired = { false },
                invalidateCache = { invalidateCalls++ },
                emitRefresh = { emitCalls++ },
            ),
        )
        assertFalse(
            dispatchNonDeferred4bRefresh(
                outcome = mappedDualReturn.copy(prevForeground = dualPkg),
                multiProfilePackages = multiPkgs,
                isShizukuReady = true,
                isCacheExpired = { false },
                invalidateCache = { invalidateCalls++ },
                emitRefresh = { emitCalls++ },
            ),
        )
        assertFalse(
            dispatchNonDeferred4bRefresh(
                outcome = mappedDualReturn.copy(requiresDualProfileDisambiguation = true),
                multiProfilePackages = multiPkgs,
                isShizukuReady = true,
                isCacheExpired = { false },
                invalidateCache = { invalidateCalls++ },
                emitRefresh = { emitCalls++ },
            ),
        )
        assertFalse(
            dispatchNonDeferred4bRefresh(
                outcome = mappedDualReturn.copy(requiresAsyncWebApkRefresh = true),
                multiProfilePackages = multiPkgs,
                isShizukuReady = true,
                isCacheExpired = { false },
                invalidateCache = { invalidateCalls++ },
                emitRefresh = { emitCalls++ },
            ),
        )
        assertEquals(2, invalidateCalls)
        assertEquals(2, emitCalls)

        // Shizuku not ready: still invalidates cache for foreground change, does NOT emit refresh
        assertFalse(
            dispatchNonDeferred4bRefresh(
                outcome = mappedDualReturn,
                multiProfilePackages = multiPkgs,
                isShizukuReady = false,
                isCacheExpired = { false },
                invalidateCache = { invalidateCalls++ },
                emitRefresh = { emitCalls++ },
            ),
        )
        assertEquals(3, invalidateCalls)
        assertEquals(2, emitCalls)

        sharedEngine.close()
    }
}
