@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.switchr.app.render

import android.view.Choreographer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherMode
import com.switchr.app.model.SwitcherRenderState
import com.switchr.app.model.WebApkIdentityResolver
import com.switchr.app.mru.AppSwitcherActionCoordinator
import com.switchr.app.mru.MruEntry
import com.switchr.app.mru.MruListCombiner
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.SystemGlobalAction
import com.switchr.app.privileged.AppLaunchStrategy
import com.switchr.app.privileged.AppLaunchTransitionMode
import com.switchr.app.privileged.CloseAppResult
import com.switchr.app.privileged.LaunchAppResult
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.PrivilegedController
import com.switchr.app.privileged.StandardController
import com.switchr.app.trigger.EdgeRole
import com.switchr.app.trigger.EdgeTriggerRuntimeHub
import com.switchr.app.trigger.ScreenRect
import java.io.IOException
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwitcherEngineTest {

    private val pixel9Screen = ScreenRect(0, 0, 1080, 2424)
    private val pixel9Density = 2.625f

    private class FakeClock(var nowMs: Long = 1000L) : SwitcherClock {
        override fun nowUptimeMs(): Long = nowMs
    }

    private class FakeTimerScheduler : GestureTimerScheduler {
        private val scheduled = linkedMapOf<TimerToken, Long>()

        override fun scheduleAt(token: TimerToken, uptimeMs: Long) {
            scheduled[token] = uptimeMs
        }

        override fun cancel(token: TimerToken) {
            scheduled.remove(token)
        }

        override fun cancelAll() {
            scheduled.clear()
        }

        fun isScheduled(token: TimerToken): Boolean = token in scheduled

        fun scheduledTime(token: TimerToken): Long? = scheduled[token]

        fun advanceAndFireDue(clock: FakeClock, onFire: (TimerToken, Long) -> Unit) {
            while (true) {
                var nextToken: TimerToken? = null
                var nextTime = Long.MAX_VALUE
                for ((t, at) in scheduled) {
                    if (at <= clock.nowMs && at < nextTime) {
                        nextTime = at
                        nextToken = t
                    }
                }
                val fired = nextToken ?: break
                scheduled.remove(fired)
                onFire(fired, nextTime)
            }
        }
    }

    private class FakeFrameClockDriver : FrameClockDriver {
        override var isRunning: Boolean = false
            private set

        private var callback: FrameTickCallback? = null
        private var currentNanos: Long = 0L

        override fun start(callback: FrameTickCallback) {
            this.callback = callback
            isRunning = true
        }

        override fun stop() {
            isRunning = false
            callback = null
        }

        fun stepFrames(count: Int, stepNanos: Long = 8_333_333L) {
            repeat(count) {
                val cb = callback ?: return
                currentNanos += stepNanos
                cb.onFrame(currentNanos)
            }
        }
    }

    private class FakeChoreographerScheduler : ChoreographerSchedulerPort {
        val pendingCallbacks = mutableListOf<Choreographer.FrameCallback>()

        override fun postFrameCallback(callback: Choreographer.FrameCallback) {
            pendingCallbacks.add(callback)
        }

        override fun removeFrameCallback(callback: Choreographer.FrameCallback) {
            pendingCallbacks.removeAll { it === callback }
        }

        fun dispatchNextVsync(frameTimeNanos: Long) {
            val snapshot = pendingCallbacks.toList()
            pendingCallbacks.clear()
            for (cb in snapshot) {
                cb.doFrame(frameTimeNanos)
            }
        }
    }

    private class Harness(
        private val forceCloseSupported: Boolean = false,
        private val closeOverrides: (String, Int?) -> CloseAppResult = { pkg, _ ->
            CloseAppResult.UnsupportedInStandardMode(pkg)
        },
        private val throwOnClose: Boolean = false,
    ) {
        val clock = FakeClock(1000L)
        val timers = FakeTimerScheduler()
        val frames = FakeFrameClockDriver()
        val scroller = DeterministicInertialScroller(clock)
        val haptics = mutableListOf<SwitcherHapticCue>()
        val renderHistory = mutableListOf<SwitcherRenderState>()
        val viewportHistory = mutableListOf<SlidebarViewportSnapshot>()
        val quickFlips = mutableListOf<Pair<EdgeSide, SwitcherItemModel>>()
        val commits = mutableListOf<SwitcherCommitAction>()
        val closeUnsupportedEvents = mutableListOf<Pair<EdgeSide, SwitcherItemModel>>()
        val rollbacks = mutableListOf<Triple<String?, Boolean, Boolean>>()
        val liveSwitches = mutableListOf<SwitcherItemModel>()
        val telemetryEvents = mutableListOf<TelemetryCounterKind>()
        val delegatedBackHistory = mutableListOf<DelegatedBackVisualState>()
        val delegatedBackReturnHistory = mutableListOf<Float?>()
        val orderedEvents = mutableListOf<String>()

        val renderer = NoOpSwitcherRenderer()
        val triggerHub = EdgeTriggerRuntimeHub().apply { onSessionConnected(1L) }
        val switcherHub = SwitcherRuntimeHub()
        val launchedApps = mutableListOf<String>()
        val launchedAppsWithUser = mutableListOf<AppProfileKey>()
        val launchedTransitions = mutableListOf<Pair<String, AppLaunchTransitionMode>>()
        val adjacentApps = mutableListOf<String>()
        val globalActions = mutableListOf<SystemGlobalAction>()
        val closedCalls = mutableListOf<Pair<String, Int?>>()
        var isSessionActiveFlag = true
        var liveForegroundAppOverride: AppProfileKey? = null

        private val privController = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState =
                if (forceCloseSupported) PrivilegedCapabilityState.ShizukuReady else PrivilegedCapabilityState.StandardOnly
            override val isForceCloseSupported: Boolean = forceCloseSupported
            override fun launchApp(packageName: String): LaunchAppResult =
                launchApp(packageName, AppLaunchTransitionMode.SYSTEM_DEFAULT)
            override fun launchApp(
                packageName: String,
                transitionMode: AppLaunchTransitionMode,
            ): LaunchAppResult = launchApp(packageName, transitionMode, AppProfileKey.PERSONAL_USER_ID, null)
            override fun launchApp(
                packageName: String,
                transitionMode: AppLaunchTransitionMode,
                userId: Int,
                activityName: String?,
            ): LaunchAppResult {
                launchedApps += packageName
                launchedAppsWithUser += AppProfileKey(packageName, userId)
                launchedTransitions += packageName to transitionMode
                return LaunchAppResult.Launched(usedPrivilegedBypass = forceCloseSupported)
            }
            override fun launchAppAdjacent(packageName: String): LaunchAppResult =
                launchAppAdjacent(packageName, AppLaunchTransitionMode.SYSTEM_DEFAULT)
            override fun launchAppAdjacent(
                packageName: String,
                transitionMode: AppLaunchTransitionMode,
            ): LaunchAppResult = launchAppAdjacent(packageName, transitionMode, AppProfileKey.PERSONAL_USER_ID, null)
            override fun launchAppAdjacent(
                packageName: String,
                transitionMode: AppLaunchTransitionMode,
                userId: Int,
                activityName: String?,
            ): LaunchAppResult {
                adjacentApps += packageName
                launchedTransitions += packageName to transitionMode
                return LaunchAppResult.Launched(usedPrivilegedBypass = forceCloseSupported)
            }
            override fun queryRunningPackages(): Set<String> = emptySet()
            override fun closeApp(packageName: String, taskId: Int?): CloseAppResult {
                closedCalls += packageName to taskId
                if (throwOnClose) throw IllegalStateException("shizuku binder dead")
                return closeOverrides(packageName, taskId)
            }
        }

        val actionCoordinator = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { id -> isSessionActiveFlag && id == 1L },
            globalActionPerformer = { act ->
                globalActions += act
                true
            },
            privilegedController = privController,
        )

        val stateMachine = SwitcherStateMachine(
            clock = clock,
            timerScheduler = timers,
            frameClockDriver = frames,
            hapticPerformer = { cue ->
                orderedEvents += "HAPTIC:${cue.name}"
                haptics += cue
            },
            scrollerPort = scroller,
            isForceCloseSupported = { actionCoordinator.isForceCloseSupported },
            onRenderStateChanged = { state, viewport ->
                renderHistory += state
                viewportHistory += viewport
                renderer.setSlidebarViewportState(viewport)
                renderer.render(state)
                renderer.setOverlayInteractive(
                    state.mode == SwitcherMode.SLIDEBAR && viewport.isLatchedInteractive,
                )
            },
            onQuickFlipFeedback = { edge, item ->
                quickFlips += edge to item
                renderer.triggerQuickFlipFeedback(edge, item)
            },
            onCommitAction = { action ->
                commits += action
                when (action) {
                    is SwitcherCommitAction.QuickFlip -> {
                        orderedEvents += "COMMIT_QUICK_FLIP"
                        actionCoordinator.switchToItem(action.targetItem)
                    }
                    is SwitcherCommitAction.LaunchItem -> if (!action.alreadyLiveSwitched) {
                        orderedEvents += "COMMIT_LAUNCH"
                        actionCoordinator.switchToItem(action.item)
                    }
                    is SwitcherCommitAction.CloseItem -> {
                        orderedEvents += "COMMIT_CLOSE"
                        val res = actionCoordinator.closeItem(action.targetItem)
                        if (res is CloseAppResult.UnsupportedInStandardMode) {
                            renderer.triggerCloseUnsupportedFeedback(action.edge, action.targetItem)
                        }
                    }
                    is SwitcherCommitAction.GlobalAction -> {
                        orderedEvents += "COMMIT_GLOBAL:${action.action.name}"
                        actionCoordinator.performSystemAction(action.action)
                    }
                    is SwitcherCommitAction.CloseSlidebarItem -> {
                        val res = actionCoordinator.closeItem(action.targetItem)
                        if (res is CloseAppResult.UnsupportedInStandardMode) {
                            renderer.triggerCloseUnsupportedFeedback(action.edge, action.targetItem)
                        }
                    }
                    is SwitcherCommitAction.RemoveSlidebarMruItem,
                    is SwitcherCommitAction.TogglePinItem,
                    is SwitcherCommitAction.OpenItemInSplitScreen,
                    is SwitcherCommitAction.OpenAppInfo,
                    is SwitcherCommitAction.LaunchQuickSearchApp,
                    SwitcherCommitAction.None,
                    -> Unit
                }
            },
            onCancelRollback = { originPkg, originIsHome, hadLive ->
                rollbacks += Triple(originPkg, originIsHome, hadLive)
                if (hadLive) {
                    if (originIsHome) {
                        actionCoordinator.performSystemAction(SystemGlobalAction.HOME)
                    } else if (!originPkg.isNullOrBlank()) {
                        actionCoordinator.switchToApp(originPkg)
                    }
                }
            },
            onLiveSwitchTrigger = { item ->
                liveSwitches += item
                actionCoordinator.switchToItem(item) is LaunchAppResult.Launched
            },
            onTelemetryChanged = { _, _, _, kind ->
                if (kind != null) telemetryEvents += kind
            },
            liveForegroundAppProvider = { liveForegroundAppOverride },
            onCloseUnsupportedFeedback = { edge, targetItem ->
                closeUnsupportedEvents += edge to targetItem
                renderer.triggerCloseUnsupportedFeedback(edge, targetItem)
            },
            onDelegatedBackVisualChanged = { visual, returnFrom ->
                delegatedBackHistory += visual
                delegatedBackReturnHistory += returnFrom
                renderer.renderDelegatedBack(visual)
            },
        )

        fun advanceTo(targetMs: Long) {
            clock.nowMs = targetMs
            timers.advanceAndFireDue(clock) { token, at ->
                stateMachine.onTimerTick(token, at)
            }
        }
    }

    private fun item(
        pkg: String,
        label: String = pkg.substringAfterLast('.'),
        pinned: Boolean = false,
        secondaryPkg: String? = null,
        taskId: Int? = null,
    ) = SwitcherItemModel(
        packageName = pkg,
        label = label,
        isPinned = pinned,
        secondaryPackageName = secondaryPkg,
        accentColorArgb = 0xFF336699.toInt(),
        taskId = taskId,
    )

    private fun sampleItems(count: Int, pinnedCount: Int = 0): List<SwitcherItemModel> =
        (0 until count).map { idx ->
            item(
                pkg = "com.app.item$idx",
                label = "App $idx",
                pinned = idx < pinnedCount,
                taskId = 100 + idx,
            )
        }

    private fun mruSnapshot(
        items: List<SwitcherItemModel>,
        foreground: String? = items.firstOrNull()?.packageName,
        quickSwitchTarget: SwitcherItemModel? = items.getOrNull(1),
    ) = MruRuntimeSnapshot(
        isHydrated = true,
        currentExternalForegroundPackage = foreground,
        quickSwitchTarget = quickSwitchTarget,
        leftSwitcherItems = items,
        rightSwitcherItems = items,
    )

    private fun dp(value: Float): Float = value * pixel9Density

    @Test
    fun contractsAndNoOpRendererEnforceValidationAndResetOnDismiss() {
        val defaultCfg = SwitcherConfig()
        assertEquals(SlideVisualPreset.MATERIAL_YOU_TONAL, defaultCfg.slidePreset)
        assertEquals(SlideVerticalAction.HOME, defaultCfg.swipeDownAction)
        assertEquals(SlideVerticalAction.CANCEL, defaultCfg.swipeUpAction)
        assertFalse(defaultCfg.liveSwitchingEnabled)
        assertFalse(defaultCfg.bottomUpOrder)
        assertTrue(defaultCfg.quickFlipEnabled)

        val edited = defaultCfg.copy(
            slidePreset = SlideVisualPreset.FROSTED_GLASS,
            swipeUpAction = SlideVerticalAction.LOCK_SCREEN,
        )
        assertEquals(SlideVisualPreset.FROSTED_GLASS, edited.slidePreset)
        assertEquals(SlideVerticalAction.LOCK_SCREEN, edited.swipeUpAction)

        assertThrowsIllegalArgument("DelegatedBackVisualState progress > 1") {
            DelegatedBackVisualState(progress = 1.05f)
        }
        assertThrowsIllegalArgument("DelegatedBackVisualState anchorY NaN") {
            DelegatedBackVisualState(anchorY = Float.NaN)
        }
        assertThrowsIllegalArgument("SlidebarViewportSnapshot negative maxScrollPx") {
            SlidebarViewportSnapshot(maxScrollPx = -1f)
        }
        assertThrowsIllegalArgument("SlidebarViewportSnapshot slideCardRightPx < slideCardLeftPx") {
            SlidebarViewportSnapshot(slideCardLeftPx = 100f, slideCardRightPx = 50f)
        }
        assertThrowsIllegalArgument("SlidebarViewportSnapshot slideCardBottomPx < slideCardTopPx") {
            SlidebarViewportSnapshot(slideCardTopPx = 100f, slideCardBottomPx = 50f)
        }
        assertThrowsIllegalArgument("SlidebarViewportSnapshot negative cycleHeightPx") {
            SlidebarViewportSnapshot(cycleHeightPx = -1f)
        }
        assertThrowsIllegalArgument("SlidebarViewportSnapshot NaN slideCardLeftPx") {
            SlidebarViewportSnapshot(slideCardLeftPx = Float.NaN)
        }
        assertThrowsIllegalArgument("SlidebarViewportSnapshot mruAnchorItemIndex < -1") {
            SlidebarViewportSnapshot(mruAnchorItemIndex = -2)
        }
        assertEquals(-1, SlidebarViewportSnapshot().mruAnchorItemIndex)
        assertThrowsIllegalArgument("SwitcherTelemetryState negative closeAttempts") {
            SwitcherTelemetryState(closeAttempts = -1)
        }

        val renderer = NoOpSwitcherRenderer()
        val sample = item("com.example.app", "App")
        renderer.applyVisualConfig(edited)
        renderer.setOverlayInteractive(true)
        renderer.renderDelegatedBack(DelegatedBackVisualState(isActive = true, progress = 0.5f))
        renderer.triggerCloseUnsupportedFeedback(EdgeSide.LEFT, sample)
        renderer.renderFrame(
            SwitcherRenderState(mode = SwitcherMode.SLIDE, items = listOf(sample), selectedIndex = 0),
            SlidebarViewportSnapshot(isLatchedInteractive = true),
        )
        assertTrue(renderer.isOverlayInteractive)
        assertTrue(renderer.lastDelegatedBackState.isActive)
        assertNotNull(renderer.lastCloseUnsupportedItem)
        assertEquals(SwitcherMode.SLIDE, renderer.currentState.mode)
        assertTrue(renderer.lastViewportState.isLatchedInteractive)

        renderer.dismiss()
        assertFalse(renderer.isOverlayInteractive)
        assertFalse(renderer.lastDelegatedBackState.isActive)
        assertNull(renderer.lastCloseUnsupportedItem)
        assertEquals(SlidebarViewportSnapshot(), renderer.lastViewportState)
    }

    @Test
    fun actionCoordinatorCloseAppAndCloseItemHandleStandardShizukuAppPairsAndErrors() {
        // Standard mode returns UnsupportedInStandardMode
        val stdCoord = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { true },
            privilegedController = StandardController(
                object : AppLaunchStrategy {
                    override fun resolveLaunchTarget(packageName: String): Any? = null
                    override fun startResolvedTarget(target: Any, flags: Int) = Unit
                },
            ),
        )
        assertFalse(stdCoord.isForceCloseSupported)
        assertEquals(
            CloseAppResult.UnsupportedInStandardMode("com.app.one"),
            stdCoord.closeApp("com.app.one", 12),
        )
        assertEquals(
            CloseAppResult.UnsupportedInStandardMode("com.app.one"),
            stdCoord.closeItem(item("com.app.one", secondaryPkg = "com.app.two")),
        )

        // Shizuku mode closes single item + both packages of AppPair
        val h = Harness(
            forceCloseSupported = true,
            closeOverrides = { _, _ -> CloseAppResult.Closed(removedFromRecents = true) },
        )
        assertTrue(h.actionCoordinator.isForceCloseSupported)
        assertEquals(
            CloseAppResult.Closed(removedFromRecents = true),
            h.actionCoordinator.closeItem(item("com.app.one", taskId = 77)),
        )
        assertEquals(listOf("com.app.one" to 77), h.closedCalls)

        h.closedCalls.clear()
        assertEquals(
            CloseAppResult.Closed(removedFromRecents = true),
            h.actionCoordinator.closeItem(item("com.app.one", secondaryPkg = "com.app.two", taskId = 88)),
        )
        assertEquals(listOf("com.app.one" to 88, "com.app.two" to null), h.closedCalls)

        // Counterexamples: disconnected session, blank package, exception isolation
        h.isSessionActiveFlag = false
        assertTrue(h.actionCoordinator.closeApp("com.app.one") is CloseAppResult.FailedSafe)
        h.isSessionActiveFlag = true
        assertTrue(h.actionCoordinator.closeApp("   ") is CloseAppResult.FailedSafe)

        val throwingHarness = Harness(forceCloseSupported = true, throwOnClose = true)
        val failRes = throwingHarness.actionCoordinator.closeApp("com.app.boom", taskId = -5)
        assertTrue(failRes is CloseAppResult.FailedSafe)
        assertEquals(listOf("com.app.boom" to null), throwingHarness.closedCalls)
        val failItemRes = throwingHarness.actionCoordinator.closeItem(item("com.app.boom", taskId = 5))
        assertTrue(failItemRes is CloseAppResult.FailedSafe)
    }

    @Test
    fun springValue1DSupportsAllDampingRegimesAndClampsOvershootIntoRenderState() {
        val critical = SpringValue1D(0f, SpringValue1D.STIFFNESS_MORPH, SpringValue1D.DAMPING_CRITICAL)
        critical.animateTo(1f)
        repeat(60) {
            critical.advanceByNanos(8_333_333L)
            assertTrue("Critical damped must not overshoot 1.0: ${critical.value}", critical.value <= 1.0001f)
        }
        assertEquals(1f, critical.value, 0.01f)

        val underdamped = SpringValue1D(0f, 1600f, 0.60f)
        underdamped.animateTo(1f)
        var observedOvershoot = false
        repeat(40) {
            underdamped.advanceByNanos(8_333_333L)
            if (underdamped.value > 1f) observedOvershoot = true
            // Clamping into SwitcherRenderState never violates 0f..1f
            SwitcherRenderState(
                mode = SwitcherMode.MORPHING_TO_SLIDEBAR,
                morphProgress = underdamped.value.coerceIn(0f, 1f),
            )
        }
        assertTrue("Expected underdamped spring to overshoot 1.0", observedOvershoot)

        val overdamped = SpringValue1D(0f, 1200f, 1.8f)
        overdamped.animateTo(1f)
        // Huge dt and non-positive dt counterexamples remain finite and converge
        assertTrue(overdamped.advanceByNanos(-50L))
        overdamped.advanceByNanos(5_000_000_000L) // clamped to 64 ms single step
        assertTrue(overdamped.value.isFinite() && overdamped.value in 0f..1f)
        repeat(60) {
            overdamped.advanceByNanos(16_000_000L)
        }
        assertEquals(1f, overdamped.value, 0.01f)
    }

    @Test
    fun stateMachineShuffleWrapAroundEmptySingleAndAntiFalseBumpCounterexamples() {
        val h = Harness()
        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])

        // Start Slide on LEFT edge (past 108 dp originDetachPx)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, h.clock.nowMs, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = true),
        )
        h.clock.nowMs += 90L
        h.stateMachine.onEdgeTouchMove(dp(110f), 1000f, h.clock.nowMs)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        assertEquals(0, h.stateMachine.selectedIndex) // App_1 (item0 demoted to end)

        // 4 Alt-Tab Shuffle cycles via wall contact (<= 92 dp, preserves selection) and detach (> 92 dp -> SHUFFLE_BUMP): 0 -> 1 -> 2 -> 3 -> 0
        val expectedOrder = listOf(1, 2, 3, 0)
        for (expectedIdx in expectedOrder) {
            val prevIdx = h.stateMachine.selectedIndex
            h.clock.nowMs += 20L
            h.stateMachine.onEdgeTouchMove(dp(70f), 1000f, h.clock.nowMs)
            assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
            assertEquals(prevIdx, h.stateMachine.selectedIndex)
            h.clock.nowMs += 20L
            h.stateMachine.onEdgeTouchMove(dp(110f), 1000f, h.clock.nowMs)
            assertEquals(SwitcherGesturePhase.SHUFFLE_BUMP, h.stateMachine.phase)
            assertEquals(expectedIdx, h.stateMachine.selectedIndex)
            h.clock.nowMs += 10L
            h.stateMachine.onEdgeTouchMove(dp(115f), 1000f, h.clock.nowMs)
            assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
            assertEquals(expectedIdx, h.stateMachine.selectedIndex)
        }
        assertEquals(4, h.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })

        // Anti-false-bump counterexample: drag to opposite limit close zone and retreat back to mid-screen Slide zone (>= 108 dp)
        h.clock.nowMs += 20L
        h.stateMachine.onEdgeTouchMove(pixel9Screen.width - dp(60f), 1000f, h.clock.nowMs)
        assertEquals(1f, h.renderer.currentState.closeGestureProgress, 0.001f)
        h.clock.nowMs += 20L
        h.stateMachine.onEdgeTouchMove(dp(150f), 1000f, h.clock.nowMs)
        assertEquals(0f, h.renderer.currentState.closeGestureProgress, 0.001f)
        assertEquals(0, h.stateMachine.selectedIndex) // Must NOT shuffle!

        h.stateMachine.onEdgeTouchUp(dp(150f), 1000f, h.clock.nowMs)
        assertEquals(listOf("com.app.item1"), h.launchedApps)

        // Counterexample: empty MRU list never throws on wall-contact shuffle; neutral release cancels cleanly
        val emptySnap = mruSnapshot(emptyList(), foreground = null, quickSwitchTarget = null)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, h.clock.nowMs, pixel9Screen, pixel9Density, emptySnap, emptySet(),
            SwitcherConfig(),
        )
        h.clock.nowMs += 100L
        h.stateMachine.onEdgeTouchMove(dp(110f), 1000f, h.clock.nowMs)
        assertEquals(-1, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(70f), 1000f, h.clock.nowMs + 20L)
        h.stateMachine.onEdgeTouchMove(dp(110f), 1000f, h.clock.nowMs + 40L)
        assertEquals(-1, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchUp(dp(110f), 1000f, h.clock.nowMs + 50L)
        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)

        // Single-item MRU stays at index 0 after wall-contact shuffle
        val singleSnap = mruSnapshot(sampleItems(1), foreground = "com.app.other", quickSwitchTarget = null)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.RIGHT, EdgeRole.SLIDE, 1070f, 1000f, h.clock.nowMs, pixel9Screen, pixel9Density, singleSnap, emptySet(),
            SwitcherConfig(),
        )
        h.clock.nowMs += 100L
        h.stateMachine.onEdgeTouchMove(1080f - dp(110f), 1000f, h.clock.nowMs)
        assertEquals(0, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(1080f - dp(70f), 1000f, h.clock.nowMs + 20L)
        h.stateMachine.onEdgeTouchMove(1080f - dp(110f), 1000f, h.clock.nowMs + 40L)
        assertEquals(0, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchCancel()
    }

    @Test
    fun edgeDwellMorphsToSlidebarAndAbortingDwellReturnsToSlide() {
        val h = Harness()
        val items = sampleItems(5)
        val snap = mruSnapshot(items)

        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(),
        )
        h.advanceTo(1090L)
        h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 1090L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)

        // Return to origin limit (<= 92 dp) and hold still vertically -> 140 ms -> EDGE_DWELL keeping crisp SLIDE (0f morph)
        h.advanceTo(1110L)
        h.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 1110L)
        h.advanceTo(1110L + SwitcherStateMachine.DWELL_START_MS)
        assertEquals(SwitcherGesturePhase.EDGE_DWELL, h.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDE, h.renderer.currentState.mode)
        assertEquals(0f, h.renderer.currentState.morphProgress, 0.001f)
        assertFalse(h.frames.isRunning)

        // Drift > 12 dp vertically inside origin wall at +200 ms -> abort dwell back to SLIDE_ACTIVE
        h.advanceTo(1110L + 200L)
        h.stateMachine.onEdgeTouchMove(dp(70f), 1200f + dp(18f), 1310L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDE, h.renderer.currentState.mode)
        assertEquals(0f, h.renderer.currentState.morphProgress, 0.001f)

        // Hold still at new position inside origin wall -> 140 ms EDGE_DWELL (still SLIDE), 320 ms SLIDEBAR_OPEN
        h.advanceTo(1310L + SwitcherStateMachine.DWELL_START_MS)
        assertEquals(SwitcherGesturePhase.EDGE_DWELL, h.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDE, h.renderer.currentState.mode)
        assertEquals(0f, h.renderer.currentState.morphProgress, 0.001f)
        h.advanceTo(1310L + SwitcherStateMachine.DWELL_COMPLETE_MS)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDEBAR, h.renderer.currentState.mode)
        assertEquals(1f, h.renderer.currentState.morphProgress, 0.001f)
        assertTrue(h.haptics.contains(SwitcherHapticCue.DWELL_SLIDEBAR_CLICK))

        h.stateMachine.onEdgeTouchCancel()
    }

    @Test
    fun edgeRoleSlidebarOpensDirectlyAndLatchesOrCommits() {
        val h = Harness()
        val items = sampleItems(5)
        val snap = mruSnapshot(items)

        // Direct SLIDEBAR opening without passing through Slide
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(),
        )
        h.clock.nowMs = 1030L
        h.stateMachine.onEdgeTouchMove(10f + dp(20f), 1200f, 1030L)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDEBAR, h.renderer.currentState.mode)

        // Release without scrub -> latches open interactive
        h.stateMachine.onEdgeTouchUp(10f + dp(20f), 1200f, 1050L)
        assertTrue(h.stateMachine.isLatchedInteractive)
        assertTrue(h.renderer.isOverlayInteractive)

        // Tap outside expanded 216 dp capsule (12..228 dp) -> cancels cleanly
        assertTrue(h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, dp(240f), 1200f, 1100L))
        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)
        assertFalse(h.renderer.isOverlayInteractive)

        // Scrub vertically >= 16 dp near edge (<= 180 dp) -> commits selected item
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(),
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(30f), 1200f, 2020L)
        h.stateMachine.onEdgeTouchMove(10f + dp(30f), 1200f + dp(60f), 2040L)
        h.stateMachine.onEdgeTouchUp(10f + dp(30f), 1200f + dp(60f), 2060L)
        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)
        assertEquals(1, h.launchedApps.size)

        // End-to-end SwitcherSessionCoordinator: direct SLIDEBAR latch sets overlayTouchListener & interactive=true,
        // tapping Home anchor commits HOME and resets interactive=false
        val coordRenderer = NoOpSwitcherRenderer()
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = coordRenderer,
            actionCoordinator = h.actionCoordinator,
            triggerRuntimeHub = h.triggerHub,
            switcherRuntimeHub = h.switcherHub,
            clock = h.clock,
            timerScheduler = h.timers,
            frameClockDriver = h.frames,
            hapticPerformer = { cue -> h.haptics += cue },
            scrollerPort = h.scroller,
            onDelegatedBack = { true },
            mruSnapshotProvider = { snap },
            homePackagesProvider = { emptySet() },
        )
        val strip = ScreenRect(0, 500, 53, 1600)
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_DOWN,
                10f, 1200f, 3000L, strip, emptyList(), pixel9Screen, pixel9Density,
            ),
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_MOVE,
            10f + dp(20f), 1200f, 3020L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_UP,
            10f + dp(20f), 1200f, 3040L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        assertTrue(coordRenderer.isOverlayInteractive)
        val vp = coordRenderer.lastViewportState
        val homeX = (vp.capsuleLeftPx + vp.capsuleRightPx) * 0.5f
        val homeY = vp.capsuleBottomPx - dp(10f)
        val listener = coordRenderer.overlayTouchListener!!
        assertTrue(listener.onOverlayTouch(OverlayTouchListener.ACTION_DOWN, homeX, homeY, 3100L))
        assertTrue(listener.onOverlayTouch(OverlayTouchListener.ACTION_UP, homeX, homeY, 3120L))
        assertFalse(coordRenderer.isOverlayInteractive)
        assertEquals(SwitcherMode.HIDDEN, coordRenderer.currentState.mode)
        assertEquals(listOf(SystemGlobalAction.HOME), h.globalActions)
    }

    @Test
    fun liveSwitching110MsDebounceFreezesMidGestureListAvoidsDoubleLaunchAndRollsBackCleanly() {
        val h = Harness()
        val items = sampleItems(5)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val liveCfg = SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = false)

        // 1. Scrub quickly (< 110 ms per app) across 3 items -> 0 intermediate switches; pause 110 ms on item 4 -> 1 switch
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            liveCfg,
        )
        h.advanceTo(1020L)
        h.stateMachine.onEdgeTouchMove(dp(110f), 1000f, 1020L) // selects item 1
        h.advanceTo(1080L) // +60ms (< 110ms)
        assertTrue(h.liveSwitches.isEmpty())

        // Shuffle -> item 2 via wall contact (<= 92 dp, preserves 0) then detach (>= 108 dp -> advances to 1)
        h.stateMachine.onEdgeTouchMove(dp(70f), 1000f, 1080L)
        assertEquals(0, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(110f), 1000f, 1090L)
        assertEquals(1, h.stateMachine.selectedIndex)
        h.advanceTo(1150L) // +60ms (< 110ms)
        assertTrue(h.liveSwitches.isEmpty())

        // Shuffle -> item 3 via wall contact (<= 92 dp) then detach (>= 108 dp -> advances to 2)
        h.stateMachine.onEdgeTouchMove(dp(70f), 1000f, 1150L)
        assertEquals(1, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(110f), 1000f, 1160L)
        assertEquals(2, h.stateMachine.selectedIndex)

        // Pause 110ms -> launches item 3
        h.advanceTo(1160L + 110L)
        assertEquals(listOf("com.app.item3"), h.liveSwitches.map { it.packageName })
        assertEquals(listOf("com.app.item3"), h.launchedApps)

        // Counterexample: MruEngine emits reordered snapshot because of Live Switch -> list MUST stay frozen mid-gesture!
        val expectedFrozen = listOf(items[1], items[2], items[3], items[4], items[0])
        val reordered = listOf(items[3], items[0], items[1], items[2], items[4])
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(reordered, foreground = "com.app.item3"))
        assertEquals(expectedFrozen, h.stateMachine.gestureItems)

        // Release on item 3 -> COMMIT must NOT launch item 3 a second time!
        h.stateMachine.onEdgeTouchUp(dp(110f), 1000f, 1300L)
        assertEquals(listOf("com.app.item3"), h.launchedApps)
        assertTrue((h.commits.last() as SwitcherCommitAction.LaunchItem).alreadyLiveSwitched)

        // 2. Rollback to regular App_0 on CANCEL (release at origin wall <= 92 dp) after Live Switch
        h.launchedApps.clear()
        h.liveSwitches.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(),
            liveCfg,
        )
        h.stateMachine.onEdgeTouchMove(dp(110f), 1000f, 2020L)
        h.advanceTo(2130L)
        assertEquals(listOf("com.app.item1"), h.launchedApps)

        // Return to origin limit <= 92 dp and release -> CANCEL -> restores App_0 (com.app.item0)
        h.stateMachine.onEdgeTouchMove(dp(70f), 1000f, 2150L)
        h.stateMachine.onEdgeTouchUp(dp(70f), 1000f, 2160L)
        assertEquals(listOf("com.app.item1", "com.app.item0"), h.launchedApps)

        // 3. Rollback to CATEGORY_HOME launcher via GLOBAL_ACTION_HOME (0 startActivity to launcher!)
        h.launchedApps.clear()
        h.globalActions.clear()
        val novaPkg = "com.teslacoilsw.launcher"
        val homeOriginSnap = mruSnapshot(items, foreground = novaPkg, quickSwitchTarget = items[0])
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 3000L, pixel9Screen, pixel9Density, homeOriginSnap, setOf(novaPkg),
            liveCfg,
        )
        h.stateMachine.onEdgeTouchMove(dp(110f), 1000f, 3020L)
        h.advanceTo(3130L)
        assertEquals(listOf("com.app.item0"), h.launchedApps)
        h.stateMachine.onEdgeTouchCancel()
        assertEquals(listOf("com.app.item0"), h.launchedApps) // never launched Nova!
        assertEquals(listOf(SystemGlobalAction.HOME), h.globalActions)

        // 4. Cancel BEFORE 110ms executes 0 live switches and 0 rollbacks
        h.launchedApps.clear()
        h.globalActions.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 4000L, pixel9Screen, pixel9Density, snap, emptySet(),
            liveCfg,
        )
        h.stateMachine.onEdgeTouchMove(dp(110f), 1000f, 4020L)
        h.advanceTo(4090L) // < 110ms
        h.stateMachine.onEdgeTouchCancel()
        assertTrue(h.launchedApps.isEmpty())
        assertTrue(h.globalActions.isEmpty())
    }

    @Test
    fun quickFlip1AEnforcesTimeDistanceLivenessAndIneligibleListCounterexamples() {
        val h = Harness()
        val items = sampleItems(3)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])

        // 1. Happy path: 24 dp flick released in 65 ms -> QuickFlip App_1, 0 SLIDE renders
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = true),
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(24f), 1000f, 1040L)
        assertEquals(SwitcherGesturePhase.EDGE_TRACKING, h.stateMachine.phase)
        assertTrue(h.renderHistory.none { it.mode == SwitcherMode.SLIDE })
        assertTrue(h.timers.isScheduled(TimerToken.QUICK_FLIP_HOLD))

        h.stateMachine.onEdgeTouchUp(10f + dp(24f), 1000f, 1065L)
        assertEquals(1, h.quickFlips.size)
        assertEquals("com.app.item1", h.quickFlips.single().second.packageName)
        assertEquals(listOf("com.app.item1"), h.launchedApps)
        assertTrue(h.haptics.contains(SwitcherHapticCue.QUICK_FLIP_TICK))
        assertTrue(h.renderHistory.none { it.mode == SwitcherMode.SLIDE })

        // 2. Counterexample distance < 18 dp cancels without launching
        h.quickFlips.clear()
        h.launchedApps.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = true),
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(15f), 1000f, 2020L)
        h.stateMachine.onEdgeTouchUp(10f + dp(15f), 1000f, 2040L)
        assertTrue(h.quickFlips.isEmpty())
        assertTrue(h.launchedApps.isEmpty())

        // 3. Liveness G1: holding thumb still at 24 dp past 80 ms wakes EDGE_TRACKING -> SLIDE_ACTIVE via timer!
        h.renderHistory.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 3000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = true),
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(24f), 1000f, 3030L)
        assertEquals(SwitcherGesturePhase.EDGE_TRACKING, h.stateMachine.phase)
        h.advanceTo(3081L) // 0 additional move events!
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDE, h.renderer.currentState.mode)
        h.stateMachine.onEdgeTouchCancel()

        // 4. Counterexample: ineligible list (single item == foreground) never fires Quick Flip
        h.quickFlips.clear()
        val onlyForegroundSnap = mruSnapshot(listOf(items[0]), foreground = items[0].packageName, quickSwitchTarget = null)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 4000L, pixel9Screen, pixel9Density, onlyForegroundSnap, emptySet(),
            SwitcherConfig(quickFlipEnabled = true),
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(24f), 1000f, 4040L)
        // Immediately enters SLIDE_ACTIVE rather than waiting for quick flip
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        h.stateMachine.onEdgeTouchUp(10f + dp(24f), 1000f, 4060L)
        assertTrue(h.quickFlips.isEmpty())

        // 5. Counterexample: retreating below 14 dp before 81 ms prevents spurious SLIDE_ACTIVE on QUICK_FLIP_HOLD
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 5000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = true),
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(24f), 1000f, 5020L)
        assertEquals(SwitcherGesturePhase.EDGE_TRACKING, h.stateMachine.phase)
        h.stateMachine.onEdgeTouchMove(10f + dp(8f), 1000f, 5050L)
        h.advanceTo(5081L)
        assertEquals(SwitcherGesturePhase.EDGE_TRACKING, h.stateMachine.phase)
        assertEquals(SwitcherMode.HIDDEN, h.renderer.currentState.mode)
        h.stateMachine.onEdgeTouchUp(10f + dp(8f), 1000f, 5090L)
        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)
    }

    @Test
    fun directionalGestures2CCloseHysteresisAndSwipeUpDownConfigurable() {
        // 1. 2C close progress (48 dp prior to opposite card clamp limit), PRIMITIVE_THUD hysteresis (12 dp), and clean StandardController degradation
        val stdHarness = Harness(forceCloseSupported = false)
        val items = sampleItems(4)
        val snap = mruSnapshot(items)

        val zones = SlideCardGeometryMath.computeHorizontalZones(pixel9Screen, pixel9Density)
        val rampSpan = zones.oppositeLimitInwardPx - zones.closeRampStartPx

        stdHarness.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(),
        )
        stdHarness.stateMachine.onEdgeTouchMove(dp(110f), 1000f, 1090L)
        // Progress across 50% of 48 dp close ramp
        stdHarness.stateMachine.onEdgeTouchMove(zones.closeRampStartPx + 0.50f * rampSpan, 1000f, 1120L)
        val midProgress = stdHarness.renderer.currentState.closeGestureProgress
        assertTrue(midProgress in 0.4f..0.6f)

        // Hit opposite card clamp limit (screenWidth - 92 dp) -> 1.0f + single PRIMITIVE_THUD
        val oppositeEdgeHitX = zones.oppositeLimitInwardPx + dp(2f)
        stdHarness.stateMachine.onEdgeTouchMove(oppositeEdgeHitX, 1000f, 1140L)
        assertEquals(1f, stdHarness.renderer.currentState.closeGestureProgress, 0.001f)
        stdHarness.stateMachine.onEdgeTouchMove(oppositeEdgeHitX + dp(4f), 1000f, 1150L)
        assertEquals(1, stdHarness.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })

        // Retreat slightly within 12 dp disarm hysteresis (>= closeDisarmPx) -> stays armed, no second THUD on return
        stdHarness.stateMachine.onEdgeTouchMove(zones.closeDisarmPx + dp(2f), 1000f, 1160L)
        stdHarness.stateMachine.onEdgeTouchMove(oppositeEdgeHitX, 1000f, 1170L)
        assertEquals(1, stdHarness.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })

        // Retreat below closeDisarmPx -> disarms; crossing opposite limit again emits second THUD
        stdHarness.stateMachine.onEdgeTouchMove(zones.closeDisarmPx - dp(10f), 1000f, 1180L)
        stdHarness.stateMachine.onEdgeTouchMove(oppositeEdgeHitX, 1000f, 1190L)
        assertEquals(2, stdHarness.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })

        // Release at opposite limit -> executes CLOSE_APP, degrades cleanly under StandardController
        stdHarness.stateMachine.onEdgeTouchUp(oppositeEdgeHitX, 1000f, 1200L)
        assertTrue(stdHarness.commits.single() is SwitcherCommitAction.CloseItem)
        assertNotNull(stdHarness.renderer.lastCloseUnsupportedItem)

        // 2. Configurable Swipe Down and Swipe Up across all 7 options in 1/4 top/bottom screen bands
        val bottomQuarterY = pixel9Screen.height * 0.85f
        val topQuarterY = pixel9Screen.height * 0.15f
        for (action in SlideVerticalAction.entries) {
            for (targetY in listOf(bottomQuarterY, topQuarterY)) {
                val h = Harness()
                val cfg = SwitcherConfig(swipeDownAction = action, swipeUpAction = action)
                h.stateMachine.onEdgeTouchDown(
                    EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
                    cfg,
                )
                h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 1090L)
                h.stateMachine.onEdgeTouchMove(dp(110f), targetY, 1120L)
                h.stateMachine.onEdgeTouchUp(dp(110f), targetY, 1140L)

                when (action) {
                    SlideVerticalAction.NONE -> {
                        assertEquals(listOf("com.app.item1"), h.launchedApps)
                    }
                    SlideVerticalAction.CANCEL -> {
                        assertTrue(h.launchedApps.isEmpty())
                        assertTrue(h.globalActions.isEmpty())
                        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)
                    }
                    SlideVerticalAction.OPEN_SLIDEBAR -> {
                        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
                        assertTrue(h.stateMachine.isLatchedInteractive)
                        h.stateMachine.onEdgeTouchCancel()
                    }
                    else -> {
                        assertEquals(listOf(action.toSystemGlobalActionOrNull()), h.globalActions)
                    }
                }
            }
        }
    }

    @Test
    fun slidebar1DThumbAnchoredBottomUpClampingInertialScrollAutoScrollAndLiveUninstall() {
        // 1. N=1 and N=4 finite non-circular lists have 0 maxScrollPx and 0 fade strength
        val shortClock = FakeClock(1000L)
        val singleScroll = SlidebarScrollEngine(DeterministicInertialScroller(shortClock))
        singleScroll.recomputeLayout(
            edge = EdgeSide.LEFT,
            items = sampleItems(1),
            anchorY = 1200f,
            bottomUpOrder = false,
            screenBounds = pixel9Screen,
            density = pixel9Density,
            resetScroll = true,
            mruAnchorItemIndex = 0,
        )
        assertFalse(singleScroll.metrics.isCircular)
        assertEquals(0f, singleScroll.maxScrollPx, 0.001f)
        val singleSnap = singleScroll.snapshot(SlideVerticalAction.NONE, false)
        assertFalse(singleSnap.isCircularCarousel)
        assertEquals(0f, singleSnap.topFadeStrength, 0.001f)
        assertEquals(0f, singleSnap.bottomFadeStrength, 0.001f)

        val fourScroll = SlidebarScrollEngine(DeterministicInertialScroller(shortClock))
        fourScroll.recomputeLayout(
            edge = EdgeSide.LEFT,
            items = sampleItems(4),
            anchorY = 1200f,
            bottomUpOrder = false,
            screenBounds = pixel9Screen,
            density = pixel9Density,
            resetScroll = true,
            mruAnchorItemIndex = 1,
        )
        assertFalse(fourScroll.metrics.isCircular)
        assertEquals(0f, fourScroll.maxScrollPx, 0.001f)
        val fourSnap = fourScroll.snapshot(SlideVerticalAction.NONE, false)
        assertFalse(fourSnap.isCircularCarousel)
        assertEquals(0f, fourSnap.topFadeStrength, 0.001f)
        assertEquals(0f, fourSnap.bottomFadeStrength, 0.001f)

        // 2. Permanent vertical centering across extreme downY = 0f, 1200f, 2424f + enlarged 76/64/58 dp dimensions
        val longItems = sampleItems(25, pinnedCount = 3)
        val safeMarginPx = SlidebarGeometryMath.SCREEN_VERTICAL_SAFE_MARGIN_DP * pixel9Density
        val expectedCenterY = (pixel9Screen.top + pixel9Screen.bottom) * 0.5f
        for (bottomUp in listOf(false, true)) {
            for (downY in listOf(0f, 1200f, 2424f)) {
                val m = SlidebarGeometryMath.computeMetrics(
                    edge = EdgeSide.RIGHT,
                    items = longItems,
                    anchorY = downY,
                    bottomUpOrder = bottomUp,
                    screenBounds = pixel9Screen,
                    density = pixel9Density,
                    mruAnchorItemIndex = 5,
                )
                assertFalse(m.isCircular)
                assertTrue(m.hasDivider)
                assertEquals(3, m.pinnedCount)
                assertEquals(22, m.mruCount)
                assertEquals(5, m.rotatedMruItemIndices[m.midMruDisplayPos])
                assertEquals(dp(76f), m.capsuleRightPx - m.capsuleLeftPx, 0.5f)
                assertEquals(dp(64f), m.itemSlotHeightPx, 0.5f)
                assertEquals(dp(58f), m.homeFooterHeightPx, 0.5f)
                assertEquals(expectedCenterY, (m.capsuleTopPx + m.capsuleBottomPx) * 0.5f, 1f)
                assertTrue(m.capsuleTopPx >= pixel9Screen.top + safeMarginPx - 0.5f)
                assertTrue(m.capsuleBottomPx <= pixel9Screen.bottom - safeMarginPx + 0.5f)
                assertTrue(m.maxScrollPx > 0f)
            }
        }

        // 3. Finite 48 dp continuous auto-scroll stopping cleanly at maxScrollPx, and finite OverScroller fling
        val h = Harness()
        val longSnap = mruSnapshot(longItems)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, longSnap, emptySet(),
            SwitcherConfig(bottomUpOrder = false),
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(24f), 1200f, 1020L)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
        val initialVp = h.viewportHistory.last()
        assertFalse(initialVp.isCircularCarousel)
        assertTrue(initialVp.maxScrollPx > 0f)
        assertTrue(initialVp.topFadeStrength > 0f)
        assertTrue(initialVp.bottomFadeStrength > 0f)

        // Move thumb into bottom 48 dp auto-scroll zone of Section B -> FrameClock runs and scrolls monotonically to maxScrollPx
        val bottomAutoScrollY = initialVp.capsuleBottomPx - dp(SlidebarGeometryMath.HOME_FOOTER_HEIGHT_DP) - dp(20f)
        h.stateMachine.onEdgeTouchMove(10f + dp(24f), bottomAutoScrollY, 1040L)
        assertTrue(h.frames.isRunning)
        val startScroll = h.viewportHistory.last().scrollOffsetPx
        h.frames.stepFrames(25, stepNanos = 16_000_000L)
        val midScroll = h.viewportHistory.last().scrollOffsetPx
        assertTrue(
            "Expected continuous 48dp auto-scroll to advance scrollOffsetPx ($startScroll -> $midScroll)",
            midScroll > startScroll + 100f,
        )

        // Release without scrub -> latched mode; finite drag & fling stay strictly within 0..maxScrollPx
        h.stateMachine.onEdgeTouchUp(10f + dp(200f), bottomAutoScrollY, 1500L)
        assertTrue(h.stateMachine.isLatchedInteractive)
        val capCx = (initialVp.capsuleLeftPx + initialVp.capsuleRightPx) * 0.5f
        val capCy = (initialVp.capsuleTopPx + initialVp.capsuleBottomPx) * 0.5f

        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, capCy, 1600L)
        h.clock.nowMs = 1620L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, capCx, capCy + dp(120f), 1620L)
        h.clock.nowMs = 1630L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, capCx, capCy + dp(240f), 1630L)
        val preFlingOffset = h.viewportHistory.last().scrollOffsetPx
        h.clock.nowMs = 1640L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, capCx, capCy + dp(240f), 1640L)
        assertFalse(h.scroller.isFinished)
        h.clock.nowMs = 1750L
        h.frames.stepFrames(10, stepNanos = 16_000_000L)
        val flungOffset = h.viewportHistory.last().scrollOffsetPx
        assertTrue(flungOffset != preFlingOffset && flungOffset in 0f..initialVp.maxScrollPx)

        // 4. Counterexample: Live uninstall removing selected item and shrinking list 25 -> 1 -> 0 while latched never throws
        val currentIdx = h.stateMachine.selectedIndex.coerceIn(0, longItems.lastIndex)
        val withoutSelected = longItems.filterIndexed { i, _ -> i != currentIdx }
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(withoutSelected, foreground = "com.app.item0"))
        assertTrue(h.stateMachine.selectedIndex in withoutSelected.indices)
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(sampleItems(1), foreground = "com.app.item0"))
        assertEquals(0, h.stateMachine.selectedIndex)
        assertFalse(h.viewportHistory.last().isCircularCarousel)
        assertEquals(0f, h.viewportHistory.last().scrollOffsetPx, 0.001f)
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(emptyList(), foreground = null, quickSwitchTarget = null))
        assertEquals(-1, h.stateMachine.selectedIndex)
        assertEquals(0f, h.viewportHistory.last().scrollOffsetPx, 0.001f)
        h.stateMachine.onEdgeTouchCancel()
    }

    @Test
    fun delegatedBackTrackerEnforcesProgressTickBeforeActionHysteresisAndCancel() {
        val h = Harness()
        val orderedEvents = mutableListOf<String>()
        var backCalls = 0
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = h.renderer,
            actionCoordinator = h.actionCoordinator,
            triggerRuntimeHub = h.triggerHub,
            switcherRuntimeHub = h.switcherHub,
            clock = h.clock,
            timerScheduler = h.timers,
            frameClockDriver = h.frames,
            hapticPerformer = { cue ->
                orderedEvents += "HAPTIC:${cue.name}"
            },
            scrollerPort = h.scroller,
            onDelegatedBack = {
                backCalls++
                orderedEvents += "GLOBAL_BACK"
                true
            },
            mruSnapshotProvider = { MruRuntimeSnapshot() },
            homePackagesProvider = { emptySet() },
        )
        val backZone = listOf(ScreenRect(0, 1616, 53, 2360))

        // 1. Slow pull >= 48 dp emits DELEGATED_BACK_TICK before GLOBAL_BACK
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 1800f, 1000L, ScreenRect.EMPTY, backZone, pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            10f + dp(28f), 1800f, 1030L, ScreenRect.EMPTY, backZone, pixel9Screen, pixel9Density,
        )
        assertTrue(h.renderer.lastDelegatedBackState.progress in 0.4f..0.6f)
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            10f + dp(52f), 1800f, 1060L, ScreenRect.EMPTY, backZone, pixel9Screen, pixel9Density,
        )
        assertTrue(h.renderer.lastDelegatedBackState.isArmed)
        assertEquals(listOf("HAPTIC:DELEGATED_BACK_TICK"), orderedEvents)

        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            10f + dp(52f), 1800f, 1080L, ScreenRect.EMPTY, backZone, pixel9Screen, pixel9Density,
        )
        assertEquals(listOf("HAPTIC:DELEGATED_BACK_TICK", "GLOBAL_BACK"), orderedEvents)
        assertEquals(1, backCalls)
        assertEquals(1, h.switcherHub.telemetryFlow.value.delegatedBackCommits)

        // 2. Quick flick (>= 16 dp in <= 160 ms) also emits TICK strictly BEFORE GLOBAL_ACTION_BACK
        orderedEvents.clear()
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 1800f, 2000L, ScreenRect.EMPTY, backZone, pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            10f + dp(22f), 1800f, 2040L, ScreenRect.EMPTY, backZone, pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            10f + dp(22f), 1800f, 2060L, ScreenRect.EMPTY, backZone, pixel9Screen, pixel9Density,
        )
        assertEquals(listOf("HAPTIC:DELEGATED_BACK_TICK", "GLOBAL_BACK"), orderedEvents)
        assertEquals(2, backCalls)

        // 3. Counterexample: retreat below 0.72 hysteresis before ACTION_UP cancels cleanly (0 GLOBAL_BACK)
        orderedEvents.clear()
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 1800f, 3000L, ScreenRect.EMPTY, backZone, pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            10f + dp(52f), 1800f, 3030L, ScreenRect.EMPTY, backZone, pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            10f + dp(20f), 1800f, 3060L, ScreenRect.EMPTY, backZone, pixel9Screen, pixel9Density,
        )
        assertFalse(h.renderer.lastDelegatedBackState.isArmed)
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            10f + dp(20f), 1800f, 3080L, ScreenRect.EMPTY, backZone, pixel9Screen, pixel9Density,
        )
        assertEquals(2, backCalls)
        assertEquals(1, h.switcherHub.telemetryFlow.value.delegatedBackCancels)

        // Spring return animation settles back to 0f
        h.frames.stepFrames(25, stepNanos = 16_000_000L)
        assertFalse(h.renderer.lastDelegatedBackState.isActive)
        assertEquals(0f, h.renderer.lastDelegatedBackState.progress, 0.001f)
    }

    @Test
    fun switcherConfigRepositoryPersistsCodecAndRollsBackAtomicallyOnWriteFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var diskConfig = SwitcherConfig(
            slidePreset = SlideVisualPreset.FROSTED_GLASS,
            swipeDownAction = SlideVerticalAction.RECENTS,
            swipeUpAction = SlideVerticalAction.LOCK_SCREEN,
            liveSwitchingEnabled = true,
            bottomUpOrder = true,
            quickFlipEnabled = false,
        )
        var throwOnWrite = false
        val hub = SwitcherRuntimeHub()

        val repo = SwitcherConfigRepository(
            persistence = object : SwitcherConfigPersistenceStore {
                override suspend fun readConfig(): SwitcherConfig = diskConfig
                override suspend fun writeConfig(config: SwitcherConfig) {
                    if (throwOnWrite) throw IOException("Disk full")
                    diskConfig = config
                }
            },
            ioDispatcher = dispatcher,
            onConfigPublished = { cfg -> hub.publishConfig(cfg) },
            onPersistenceHealthChanged = { hydrated, degraded ->
                hub.publishPersistenceHealth(hydrated, degraded)
            },
        )

        val hydrated = repo.hydrate()
        assertEquals(diskConfig, hydrated)
        assertEquals(diskConfig, hub.configFlow.value)
        assertTrue(hub.telemetryFlow.value.isHydrated)
        assertFalse(hub.telemetryFlow.value.isPersistenceDegraded)

        // Counterexample: IOException on write rolls back committedConfig & hub.configFlow
        throwOnWrite = true
        val failed = repo.updateConfig { it.copy(slidePreset = SlideVisualPreset.PURE_ICON) }
        assertTrue(failed is SwitcherConfigMutationResult.PersistenceFailed)
        assertEquals(SlideVisualPreset.FROSTED_GLASS, repo.state.value.slidePreset)
        assertEquals(SlideVisualPreset.FROSTED_GLASS, hub.configFlow.value.slidePreset)
        assertEquals(SlideVisualPreset.FROSTED_GLASS, diskConfig.slidePreset)

        // Recovery + resetConfig works cleanly
        throwOnWrite = false
        assertEquals(SwitcherConfigMutationResult.Committed, repo.resetConfig())
        assertEquals(SwitcherConfig(), repo.state.value)
        assertEquals(SwitcherConfig(), diskConfig)

        // Codec roundtrip + corrupt token fallback check
        val prefs = mutablePreferencesOf()
        SwitcherPreferencesCodec.writeConfig(prefs, hydrated)
        assertEquals(hydrated, SwitcherPreferencesCodec.decodeConfig(prefs))
        assertEquals(SwitcherConfig(), SwitcherPreferencesCodec.decodeConfig(emptyPreferences()))

        // Counterexample: read failure rejects mutations without clobbering disk
        var wroteOnFailedHydration = false
        val brokenRepo = SwitcherConfigRepository(
            persistence = object : SwitcherConfigPersistenceStore {
                override suspend fun readConfig(): SwitcherConfig = throw IOException("Corrupt pb")
                override suspend fun writeConfig(config: SwitcherConfig) {
                    wroteOnFailedHydration = true
                }
            },
            ioDispatcher = dispatcher,
        )
        val res = brokenRepo.updateConfig { it.copy(liveSwitchingEnabled = true) }
        assertTrue(res is SwitcherConfigMutationResult.PersistenceFailed)
        assertFalse(wroteOnFailedHydration)
    }

    @Test
    fun choreographerFrameClockDriverHandlesReentrantSwapAndStopRestartWithoutDeadlockOrDuplicateSchedule() {
        val scheduler = FakeChoreographerScheduler()
        val driver = ChoreographerFrameClockDriver(scheduler = scheduler)

        // (a) Reentrant swap: cb1.onFrame calls driver.start(cb2)
        var cb1Calls = 0
        var cb2Calls = 0
        lateinit var cb2: FrameTickCallback
        val cb1 = FrameTickCallback { _ ->
            cb1Calls++
            driver.start(cb2)
        }
        cb2 = FrameTickCallback { _ ->
            cb2Calls++
        }

        driver.start(cb1)
        assertTrue(driver.isRunning)
        assertEquals(1, scheduler.pendingCallbacks.size)

        scheduler.dispatchNextVsync(10_000_000L)
        assertEquals(1, cb1Calls)
        assertEquals(0, cb2Calls)
        assertTrue(driver.isRunning)
        assertEquals(1, scheduler.pendingCallbacks.size)

        scheduler.dispatchNextVsync(18_333_333L)
        assertEquals(1, cb1Calls)
        assertEquals(1, cb2Calls)
        assertEquals(1, scheduler.pendingCallbacks.size)

        driver.stop()
        assertFalse(driver.isRunning)
        assertEquals(0, scheduler.pendingCallbacks.size)

        // (b) Reentrant stop() + start(cb1): must post strictly once per VSYNC
        var restartCalls = 0
        var didRestart = false
        lateinit var restartCb: FrameTickCallback
        restartCb = FrameTickCallback { _ ->
            restartCalls++
            if (!didRestart) {
                didRestart = true
                driver.stop()
                driver.start(restartCb)
            }
        }
        driver.start(restartCb)
        assertEquals(1, scheduler.pendingCallbacks.size)

        scheduler.dispatchNextVsync(30_000_000L)
        assertEquals(1, restartCalls)
        assertTrue(driver.isRunning)
        assertEquals(1, scheduler.pendingCallbacks.size)

        scheduler.dispatchNextVsync(38_333_333L)
        assertEquals(2, restartCalls)
        assertEquals(1, scheduler.pendingCallbacks.size)
        driver.stop()
        assertEquals(0, scheduler.pendingCallbacks.size)

        // (c) Uncaught exception in onFrame: driver cleans up and allows future restart
        driver.start(FrameTickCallback { throw IllegalStateException("frame callback crash") })
        assertTrue(driver.isRunning)
        assertEquals(1, scheduler.pendingCallbacks.size)
        var caught = false
        try {
            scheduler.dispatchNextVsync(50_000_000L)
        } catch (_: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
        assertFalse(driver.isRunning)
        assertEquals(0, scheduler.pendingCallbacks.size)

        var recoveredCalls = 0
        driver.start(FrameTickCallback { recoveredCalls++ })
        assertTrue(driver.isRunning)
        assertEquals(1, scheduler.pendingCallbacks.size)
        scheduler.dispatchNextVsync(58_333_333L)
        assertEquals(1, recoveredCalls)
        assertEquals(1, scheduler.pendingCallbacks.size)
        driver.stop()
    }

    @Test
    fun switcherGestureImmediatelyDuringDelegatedBackReturnSpringDoesNotKillStateMachineFrameClock() {
        val h = Harness()
        val items = sampleItems(20, pinnedCount = 2)
        val snap = mruSnapshot(items)
        val coordRenderer = NoOpSwitcherRenderer()
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = coordRenderer,
            actionCoordinator = h.actionCoordinator,
            triggerRuntimeHub = h.triggerHub,
            switcherRuntimeHub = h.switcherHub,
            clock = h.clock,
            timerScheduler = h.timers,
            frameClockDriver = h.frames,
            hapticPerformer = { cue -> h.haptics += cue },
            scrollerPort = h.scroller,
            onDelegatedBack = { true },
            mruSnapshotProvider = { snap },
            homePackagesProvider = { emptySet() },
        )
        val switchrZone = ScreenRect(0, 500, 53, 1500)
        val backZone = listOf(ScreenRect(0, 1500, 53, 2360))

        // 1. Trigger Delegated Back swipe and release so backArrowSpring is running
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 1800f, 1000L, switchrZone, backZone, pixel9Screen, pixel9Density,
            ),
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            10f + dp(52f), 1800f, 1030L, switchrZone, backZone, pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            10f + dp(52f), 1800f, 1050L, switchrZone, backZone, pixel9Screen, pixel9Density,
        )
        assertTrue(h.frames.isRunning)
        assertTrue(coordRenderer.lastDelegatedBackState.isActive)
        h.frames.stepFrames(1, stepNanos = 8_333_333L)
        assertTrue(h.frames.isRunning)
        assertTrue(coordRenderer.lastDelegatedBackState.progress > 0f)

        // 2. Immediately on next frame, begin a SWITCHER gesture before backArrowSpring completes
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 1000f, 1066L, switchrZone, backZone, pixel9Screen, pixel9Density,
            ),
        )
        assertFalse(coordRenderer.lastDelegatedBackState.isActive)
        assertEquals(0f, coordRenderer.lastDelegatedBackState.progress, 0.001f)
        assertFalse(h.frames.isRunning)

        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            dp(110f), 1000f, 1150L, switchrZone, backZone, pixel9Screen, pixel9Density,
        )
        assertEquals(SwitcherMode.SLIDE, coordRenderer.currentState.mode)

        // 3. Return to origin wall <= 92 dp and dwell -> stays crisp SLIDE (0f morph, 0 FrameClock pre-morph)
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            dp(70f), 1000f, 1160L, switchrZone, backZone, pixel9Screen, pixel9Density,
        )
        h.clock.nowMs = 1160L + SwitcherStateMachine.DWELL_START_MS
        h.timers.advanceAndFireDue(h.clock) { token, at -> coord.onTimerTick(token, at) }
        assertEquals(SwitcherMode.SLIDE, coordRenderer.currentState.mode)
        assertEquals(0f, coordRenderer.currentState.morphProgress, 0.001f)
        assertFalse(h.frames.isRunning)
        assertFalse(coordRenderer.lastDelegatedBackState.isActive)

        // 4. Complete dwell into SLIDEBAR_OPEN and verify shared FrameClockDriver drives 120 Hz finite auto-scroll smoothly
        h.clock.nowMs = 1160L + SwitcherStateMachine.DWELL_COMPLETE_MS
        h.timers.advanceAndFireDue(h.clock) { token, at -> coord.onTimerTick(token, at) }
        assertEquals(SwitcherMode.SLIDEBAR, coordRenderer.currentState.mode)
        assertEquals(1f, coordRenderer.currentState.morphProgress, 0.001f)

        val vpStart = coordRenderer.lastViewportState
        assertFalse(vpStart.isCircularCarousel)
        val bottomAutoScrollY = vpStart.capsuleBottomPx - dp(SlidebarGeometryMath.HOME_FOOTER_HEIGHT_DP) - dp(20f)
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            dp(110f), bottomAutoScrollY, 1490L, switchrZone, backZone, pixel9Screen, pixel9Density,
        )
        assertTrue(h.frames.isRunning)

        val startOffset = coordRenderer.lastViewportState.scrollOffsetPx
        repeat(15) {
            h.frames.stepFrames(1, stepNanos = 8_333_333L)
        }
        val totalAutoDelta = coordRenderer.lastViewportState.scrollOffsetPx - startOffset
        assertTrue("Expected auto-scroll progress (> 40 px), got $totalAutoDelta", totalAutoDelta > 40f)
        assertTrue(h.frames.isRunning)

        coord.cancelAllActive()
        assertFalse(h.frames.isRunning)
    }

    @Test
    fun liveSwitchingReschedulesAfterAbortedCloseRampAndDisarmedVerticalAction() {
        val h = Harness()
        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val cfg = SwitcherConfig(
            liveSwitchingEnabled = true,
            swipeDownAction = SlideVerticalAction.HOME,
            quickFlipEnabled = false,
        )

        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), cfg,
        )
        h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 1020L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        assertEquals(0, h.stateMachine.selectedIndex)
        assertTrue(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        // (a) Aborted close ramp cancels LIVE_SWITCH_DEBOUNCE and reschedules on retreat back to Slide zone
        val zones = SlideCardGeometryMath.computeHorizontalZones(pixel9Screen, pixel9Density)
        h.stateMachine.onEdgeTouchMove(zones.closeRampStartPx + dp(24f), 1200f, 1060L)
        assertTrue(h.renderer.currentState.closeGestureProgress in 0.4f..0.6f)
        assertFalse(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        h.advanceTo(1260L) // +200ms inside close ramp -> 0 live switches
        assertTrue(h.liveSwitches.isEmpty())
        assertTrue(h.launchedApps.isEmpty())

        h.stateMachine.onEdgeTouchMove(dp(150f), 1200f, 1280L)
        assertEquals(0f, h.renderer.currentState.closeGestureProgress, 0.001f)
        assertEquals(0, h.stateMachine.selectedIndex)
        assertEquals(
            1280L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS,
            h.timers.scheduledTime(TimerToken.LIVE_SWITCH_DEBOUNCE) ?: -1L,
        )

        h.advanceTo(1280L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS - 1L)
        assertTrue(h.launchedApps.isEmpty())
        h.advanceTo(1280L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS)
        assertEquals(listOf("com.app.item1"), h.launchedApps)
        assertEquals(listOf("com.app.item1"), h.liveSwitches.map { it.packageName })

        // (b) Armed vertical action (Swipe Down = HOME) cancels LIVE_SWITCH_DEBOUNCE and reschedules when disarmed
        h.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 1410L)
        assertEquals(0, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(150f), 1200f, 1430L)
        assertEquals(1, h.stateMachine.selectedIndex)
        assertTrue(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        h.stateMachine.onEdgeTouchMove(dp(150f), pixel9Screen.height * 0.85f, 1470L)
        assertEquals(SlideVerticalAction.HOME, h.viewportHistory.last().activeVerticalActionPreview)
        assertFalse(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        h.advanceTo(1670L) // +200ms while vertical action armed -> no switch to App_2
        assertEquals(listOf("com.app.item1"), h.launchedApps)
        assertTrue(h.globalActions.isEmpty())

        h.stateMachine.onEdgeTouchMove(dp(150f), 1200f, 1690L)
        assertEquals(SlideVerticalAction.NONE, h.viewportHistory.last().activeVerticalActionPreview)
        assertEquals(
            1690L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS,
            h.timers.scheduledTime(TimerToken.LIVE_SWITCH_DEBOUNCE) ?: -1L,
        )

        h.advanceTo(1690L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS - 1L)
        assertEquals(listOf("com.app.item1"), h.launchedApps)
        h.advanceTo(1690L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS)
        assertEquals(listOf("com.app.item1", "com.app.item2"), h.launchedApps)
        assertEquals(listOf("com.app.item1", "com.app.item2"), h.liveSwitches.map { it.packageName })

        // Dynamic config toggle mid-gesture cancels and reschedules LIVE_SWITCH_DEBOUNCE properly
        h.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 1820L)
        assertEquals(1, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(150f), 1200f, 1840L)
        assertEquals(2, h.stateMachine.selectedIndex)
        assertTrue(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))
        h.clock.nowMs = 1860L
        h.stateMachine.onConfigUpdated(cfg.copy(liveSwitchingEnabled = false))
        assertFalse(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))
        h.clock.nowMs = 1900L
        h.stateMachine.onConfigUpdated(cfg.copy(liveSwitchingEnabled = true))
        assertEquals(
            1900L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS,
            h.timers.scheduledTime(TimerToken.LIVE_SWITCH_DEBOUNCE) ?: -1L,
        )
        h.advanceTo(1900L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS)
        assertEquals(listOf("com.app.item1", "com.app.item2", "com.app.item3"), h.launchedApps)

        h.stateMachine.onEdgeTouchUp(dp(150f), 1200f, 2030L)
        assertEquals(listOf("com.app.item1", "com.app.item2", "com.app.item3"), h.launchedApps)
    }

    @Test
    fun slideCardTracksHorizontallyWithFingerWhileStayingLockedVerticallyAtAnchorY() {
        val h = Harness()
        val snap = mruSnapshot(sampleItems(4))
        val anchorY = 900f
        val expectedCenterY = pixel9Screen.top + pixel9Screen.height * 0.5f

        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, anchorY, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        h.stateMachine.onEdgeTouchMove(dp(120f), anchorY, 1020L)
        val firstVp = h.viewportHistory.last()
        val lockedTop = firstVp.slideCardTopPx
        val lockedBottom = firstVp.slideCardBottomPx
        assertEquals(dp(160f), firstVp.slideCardRightPx - firstVp.slideCardLeftPx, 0.5f)
        assertEquals(dp(196f), lockedBottom - lockedTop, 0.5f)
        assertEquals(expectedCenterY, (lockedTop + lockedBottom) * 0.5f, 0.5f)
        assertEquals(dp(120f), (firstVp.slideCardLeftPx + firstVp.slideCardRightPx) * 0.5f, 0.5f)

        // Move finger wildly in Y and across X -> card X tracks finger while Y stays centered permanently on screen
        for ((x, y) in listOf(dp(220f) to 700f, dp(310f) to 1750f, dp(110f) to 300f)) {
            h.stateMachine.onEdgeTouchMove(x, y, 1040L)
            val vp = h.viewportHistory.last()
            assertEquals(lockedTop, vp.slideCardTopPx, 0.001f)
            assertEquals(lockedBottom, vp.slideCardBottomPx, 0.001f)
            assertEquals(x, (vp.slideCardLeftPx + vp.slideCardRightPx) * 0.5f, 0.5f)
        }

        // Clamping counterexample near screen horizontal edges
        h.stateMachine.onEdgeTouchMove(dp(30f), 1200f, 1050L)
        val leftClamped = h.viewportHistory.last()
        assertEquals(dp(SlideCardGeometryMath.CARD_HORIZONTAL_MARGIN_DP), leftClamped.slideCardLeftPx, 0.5f)
        assertEquals(lockedTop, leftClamped.slideCardTopPx, 0.001f)

        h.stateMachine.onEdgeTouchMove(pixel9Screen.right.toFloat(), 1200f, 1060L)
        val rightClamped = h.viewportHistory.last()
        assertTrue(rightClamped.slideCardRightPx <= pixel9Screen.right - dp(SlideCardGeometryMath.CARD_HORIZONTAL_MARGIN_DP) + 0.5f)
        assertEquals(lockedTop, rightClamped.slideCardTopPx, 0.001f)
        h.stateMachine.onEdgeTouchCancel()

        // Extreme top downY still centers vertically on screen (ignoring downY for Y positioning)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.RIGHT, EdgeRole.SLIDE, 1070f, 10f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        h.stateMachine.onEdgeTouchMove(1070f - dp(100f), 10f, 2020L)
        val extremeTopVp = h.viewportHistory.last()
        assertEquals(expectedCenterY, (extremeTopVp.slideCardTopPx + extremeTopVp.slideCardBottomPx) * 0.5f, 0.5f)
        h.stateMachine.onEdgeTouchMove(1070f - dp(150f), 1900f, 2040L)
        assertEquals(extremeTopVp.slideCardTopPx, h.viewportHistory.last().slideCardTopPx, 0.001f)
        h.stateMachine.onEdgeTouchCancel()
    }

    @Test
    fun midAirWiggleAndMidScreenHoldNeverShuffleOrOpenSlidebar() {
        val h = Harness()
        val snap = mruSnapshot(sampleItems(4), foreground = "com.app.item0")

        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        h.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 1020L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        assertEquals(0, h.stateMachine.selectedIndex)

        // Multiple back-and-forth wiggles in mid-air (never entering <= 92 dp) produce ZERO shuffles
        var t = 1040L
        repeat(5) {
            t += 20L
            h.stateMachine.onEdgeTouchMove(dp(105f), 1200f, t)
            t += 20L
            h.stateMachine.onEdgeTouchMove(dp(200f), 1200f, t)
            assertEquals(0, h.stateMachine.selectedIndex)
            assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        }
        assertEquals(0, h.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })

        // Hold still at 150 dp for 2000 ms -> NEVER triggers EDGE_DWELL or SLIDEBAR_OPEN
        h.stateMachine.onEdgeTouchMove(dp(150f), 1200f, t + 20L)
        h.advanceTo(t + 2020L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDE, h.renderer.currentState.mode)
        assertEquals(0f, h.renderer.currentState.morphProgress, 0.001f)

        // Touching origin card clamp limit (<= 92 dp) arms pending shuffle; detaching (> 92 dp) shuffles 0 -> 1
        h.stateMachine.onEdgeTouchMove(dp(70f), 1200f, t + 2040L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        assertEquals(0, h.stateMachine.selectedIndex)
        assertEquals(0, h.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })
        h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, t + 2060L)
        assertEquals(SwitcherGesturePhase.SHUFFLE_BUMP, h.stateMachine.phase)
        assertEquals(1, h.stateMachine.selectedIndex)
        assertEquals(1, h.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })
        h.stateMachine.onEdgeTouchCancel()
    }

    @Test
    fun originEdgeQuickReleaseCancelsCleanlyAndRollsBackLiveSwitchWhileHoldOpensSlidebar() {
        val h = Harness()
        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val liveCfg = SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = false)

        // 1. Live switch to App_1, return to origin wall (<= 92 dp) -> cancels debounce; release < 320 ms -> cancels & rolls back
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 1020L)
        h.advanceTo(1130L)
        assertEquals(listOf("com.app.item1"), h.launchedApps)

        h.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 1150L)
        assertFalse(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))
        assertTrue(h.timers.isScheduled(TimerToken.EDGE_DWELL_START))
        assertTrue(h.timers.isScheduled(TimerToken.EDGE_DWELL_COMPLETE))

        h.advanceTo(1250L) // +100ms < 320ms
        h.stateMachine.onEdgeTouchUp(dp(70f), 1200f, 1250L)
        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)
        assertTrue(h.commits.isEmpty())
        assertEquals(listOf("com.app.item1", "com.app.item0"), h.launchedApps)

        // 2. Holding in origin wall (<= 92 dp) for 140 ms -> EDGE_DWELL (SLIDE), 320 ms -> SLIDEBAR_OPEN
        h.launchedApps.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 2020L)
        h.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 2050L)
        h.advanceTo(2050L + SwitcherStateMachine.DWELL_START_MS)
        assertEquals(SwitcherGesturePhase.EDGE_DWELL, h.stateMachine.phase)
        h.advanceTo(2050L + SwitcherStateMachine.DWELL_COMPLETE_MS)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDEBAR, h.renderer.currentState.mode)
        h.stateMachine.onEdgeTouchCancel()
    }

    @Test
    fun slidebarMiddleAnchoredCircularCarouselCentersActiveAppAndWrapsInfinitelyInBothDirections() {
        val h = Harness()
        val items25 = sampleItems(25, pinnedCount = 3)
        val snap25 = mruSnapshot(items25, foreground = "com.app.item0", quickSwitchTarget = items25[5])

        // Open Slide -> pull past detach -> dwell at origin wall to open 3-section finite Slidebar centered on item 5
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap25, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 1020L)
        assertEquals(5, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 1040L) // Wall contact preserves item 5 for dwell!
        assertEquals(5, h.stateMachine.selectedIndex)
        h.advanceTo(1040L + SwitcherStateMachine.DWELL_COMPLETE_MS)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
        assertEquals(5, h.stateMachine.selectedIndex)

        val vp = h.viewportHistory.last()
        assertFalse(vp.isCircularCarousel)
        assertEquals(5, vp.mruAnchorItemIndex)
        val metrics = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, items25, 1200f, false, pixel9Screen, pixel9Density, mruAnchorItemIndex = 5,
        )
        val capsuleCenterY = (metrics.capsuleTopPx + metrics.capsuleBottomPx) * 0.5f
        assertEquals((pixel9Screen.top + pixel9Screen.bottom) * 0.5f, capsuleCenterY, 1f)
        assertEquals(dp(76f), metrics.capsuleRightPx - metrics.capsuleLeftPx, 0.5f)
        assertEquals(dp(64f), metrics.itemSlotHeightPx, 0.5f)
        assertEquals(dp(58f), metrics.homeFooterHeightPx, 0.5f)

        // Verify rotated finite Section B order: active MRU (5) at midPos, +1 -> 6, -1 -> 4
        assertEquals(5, metrics.rotatedMruItemIndices[metrics.midMruDisplayPos])
        assertEquals(6, metrics.rotatedMruItemIndices[metrics.midMruDisplayPos + 1])
        assertEquals(4, metrics.rotatedMruItemIndices[metrics.midMruDisplayPos - 1])

        // Auto-scroll in top 48 dp zone of Section B stops cleanly at 0f (never wraps)
        val topAutoY = metrics.mruViewportTopPx + dp(4f)
        h.stateMachine.onEdgeTouchMove(dp(32f), topAutoY, 1400L)
        assertTrue(h.frames.isRunning)
        h.frames.stepFrames(240, stepNanos = 16_000_000L)
        assertEquals(0f, h.viewportHistory.last().scrollOffsetPx, 0.001f)
        assertFalse(h.frames.isRunning)

        // Latch interactive and fling cleanly within 0..maxScrollPx; Home footer stays fixed
        h.stateMachine.onEdgeTouchUp(dp(200f), topAutoY, 4000L)
        assertTrue(h.stateMachine.isLatchedInteractive)
        val capCx = (vp.capsuleLeftPx + vp.capsuleRightPx) * 0.5f
        val capCy = (vp.capsuleTopPx + vp.capsuleBottomPx) * 0.5f
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, capCy, 4100L)
        h.clock.nowMs = 4120L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, capCx, capCy - dp(120f), 4120L)
        h.clock.nowMs = 4140L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, capCx, capCy - dp(120f), 4140L)
        assertFalse(h.scroller.isFinished)
        h.clock.nowMs = 4400L
        h.frames.stepFrames(20, stepNanos = 16_000_000L)
        assertTrue(h.viewportHistory.last().scrollOffsetPx in 0f..vp.maxScrollPx)
        assertEquals(metrics.homeFooterTopPx, metrics.capsuleBottomPx - dp(SlidebarGeometryMath.HOME_FOOTER_HEIGHT_DP), 0.5f)

        // Live shrink 25 -> 1 -> 0 while latched stays bounded
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(sampleItems(1), foreground = "com.app.item0"))
        assertEquals(0, h.stateMachine.selectedIndex)
        assertFalse(h.viewportHistory.last().isCircularCarousel)
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(emptyList(), foreground = null, quickSwitchTarget = null))
        assertEquals(-1, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchCancel()
    }

    @Test
    fun spatialVerticalGesturesTriggerStrictlyOutsideLockedSquareWithCancelDefaultOnSwipeUp() {
        assertEquals(SlideVerticalAction.CANCEL, SwitcherConfig().swipeUpAction)
        assertEquals(
            SwitcherConfig.DEFAULT_SWIPE_UP_THRESHOLD_DP,
            SwitcherConfig().swipeUpThresholdDp,
            0.0001f,
        )
        assertEquals(SlideVerticalAction.CANCEL, SwitcherPreferencesCodec.decodeConfig(emptyPreferences()).swipeUpAction)

        val h = Harness()
        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val liveDefaultCfg = SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = false)
        val swipeUpArmY = 1200f - dp(SwitcherConfig.DEFAULT_SWIPE_UP_THRESHOLD_DP)
        val swipeUpDisarmY = 1200f - dp(
            SwitcherConfig.DEFAULT_SWIPE_UP_THRESHOLD_DP - SwitcherStateMachine.SWIPE_UP_DISARM_HYSTERESIS_DP,
        )

        // 1. Inside central neutral region (upDelta < 96 dp and downDelta < 152 dp) -> NONE and release commits App_1
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), liveDefaultCfg,
        )
        h.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 1020L)
        val vp = h.viewportHistory.last()
        val cardTop = vp.slideCardTopPx
        val cardBottom = vp.slideCardBottomPx
        assertEquals(dp(160f), vp.slideCardRightPx - vp.slideCardLeftPx, 0.5f)
        assertEquals(dp(196f), cardBottom - cardTop, 0.5f)

        h.stateMachine.onEdgeTouchMove(dp(120f), swipeUpArmY + dp(2f), 1030L)
        assertEquals(SlideVerticalAction.NONE, h.viewportHistory.last().activeVerticalActionPreview)
        h.stateMachine.onEdgeTouchMove(dp(120f), 1200f + dp(150f), 1040L)
        assertEquals(SlideVerticalAction.NONE, h.viewportHistory.last().activeVerticalActionPreview)
        h.stateMachine.onEdgeTouchUp(dp(120f), 1200f + dp(150f), 1050L)
        assertEquals(listOf("com.app.item1"), h.launchedApps)

        // 2. Relative upDelta >= 96 dp arms CANCEL, cancels LIVE_SWITCH_DEBOUNCE, respects 16 dp disarm hysteresis, and rolls back on release
        h.launchedApps.clear()
        h.haptics.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(), liveDefaultCfg,
        )
        h.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 2020L)
        h.advanceTo(2130L) // Live switch App_1 executed
        assertEquals(listOf("com.app.item1"), h.launchedApps)

        h.stateMachine.onEdgeTouchMove(dp(120f), swipeUpArmY - dp(2f), 2150L)
        assertEquals(SlideVerticalAction.CANCEL, h.viewportHistory.last().activeVerticalActionPreview)
        assertFalse(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))
        assertEquals(1, h.haptics.count { it == SwitcherHapticCue.DIRECTIONAL_ARM_TICK })

        // Staying inside 16 dp hysteresis band keeps CANCEL armed without re-emitting DIRECTIONAL_ARM_TICK
        h.stateMachine.onEdgeTouchMove(dp(120f), swipeUpDisarmY - dp(2f), 2160L)
        assertEquals(SlideVerticalAction.CANCEL, h.viewportHistory.last().activeVerticalActionPreview)
        // Crossing below disarm threshold disarms to NONE; re-arming emits second tick
        h.stateMachine.onEdgeTouchMove(dp(120f), swipeUpDisarmY + dp(4f), 2165L)
        assertEquals(SlideVerticalAction.NONE, h.viewportHistory.last().activeVerticalActionPreview)
        h.stateMachine.onEdgeTouchMove(dp(120f), swipeUpArmY - dp(5f), 2170L)
        assertEquals(2, h.haptics.count { it == SwitcherHapticCue.DIRECTIONAL_ARM_TICK })

        // Release while Swipe Up armed -> CANCEL + rollback to App_0
        h.stateMachine.onEdgeTouchUp(dp(120f), swipeUpArmY - dp(5f), 2180L)
        assertEquals(listOf("com.app.item1", "com.app.item0"), h.launchedApps)

        // 3. Relative downDelta >= 152 dp arms HOME and commits SystemGlobalAction.HOME on release
        h.globalActions.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 3000L, pixel9Screen, pixel9Density, snap, emptySet(), SwitcherConfig(),
        )
        h.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 3020L)
        h.stateMachine.onEdgeTouchMove(dp(120f), 1200f + dp(152f), 3040L)
        assertEquals(SlideVerticalAction.HOME, h.viewportHistory.last().activeVerticalActionPreview)
        h.stateMachine.onEdgeTouchUp(dp(120f), 1200f + dp(152f), 3060L)
        assertEquals(listOf(SystemGlobalAction.HOME), h.globalActions)
    }

    @Test
    fun oppositeEdgeCloseNeverArmsMidScreenAndCommitsOnlyAtOppositeEdgeHit() {
        val h = Harness(
            forceCloseSupported = true,
            closeOverrides = { _, _ -> CloseAppResult.Closed(removedFromRecents = true) },
        )
        val snap = mruSnapshot(sampleItems(4), foreground = "com.app.item0")
        val zones = SlideCardGeometryMath.computeHorizontalZones(pixel9Screen, pixel9Density)

        // 40%, 50%, 65% width (< closeRampStartPx) keep closeGestureProgress == 0f and release commits App_1 (NOT close!)
        for (fraction in listOf(0.40f, 0.50f, 0.65f)) {
            h.launchedApps.clear()
            h.closedCalls.clear()
            h.stateMachine.onEdgeTouchDown(
                EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
                SwitcherConfig(quickFlipEnabled = false),
            )
            h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 1020L)
            h.stateMachine.onEdgeTouchMove(pixel9Screen.width * fraction, 1200f, 1050L)
            assertEquals(0f, h.renderer.currentState.closeGestureProgress, 0.001f)
            h.stateMachine.onEdgeTouchUp(pixel9Screen.width * fraction, 1200f, 1070L)
            assertEquals(listOf("com.app.item1"), h.launchedApps)
            assertTrue(h.closedCalls.isEmpty())
        }

        // Ramp rises inside last 48 dp, hits 1.0f + THUD only at opposite card clamp limit (screenWidth - 86 dp), retreats cleanly, and commits CloseItem
        h.launchedApps.clear()
        h.haptics.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 2015L)
        h.stateMachine.onEdgeTouchMove(zones.closeRampStartPx + dp(24f), 1200f, 2030L)
        assertTrue(h.renderer.currentState.closeGestureProgress in 0.4f..0.6f)
        assertEquals(0, h.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })

        val oppositeHitX = zones.oppositeLimitInwardPx + dp(4f)
        h.stateMachine.onEdgeTouchMove(oppositeHitX, 1200f, 2060L)
        assertEquals(1f, h.renderer.currentState.closeGestureProgress, 0.001f)
        assertEquals(1, h.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })

        // Retreat back to 50% disarms close without shuffling index
        h.stateMachine.onEdgeTouchMove(pixel9Screen.width * 0.50f, 1200f, 2090L)
        assertEquals(0f, h.renderer.currentState.closeGestureProgress, 0.001f)
        assertEquals(0, h.stateMachine.selectedIndex)

        // Return to opposite card clamp limit and release -> executes CloseItem
        h.stateMachine.onEdgeTouchMove(oppositeHitX, 1200f, 2120L)
        h.stateMachine.onEdgeTouchUp(oppositeHitX, 1200f, 2140L)
        assertEquals(listOf("com.app.item1" to 101), h.closedCalls)
        assertTrue(h.commits.last() is SwitcherCommitAction.CloseItem)
    }

    @Test
    fun renderFrameCoalescesSinglePassAndTelemetryFlowThrottlesRedundantMoveEmissions() = runTest {
        val h = Harness()
        val snap = mruSnapshot(sampleItems(4), foreground = "com.app.item0")
        val spyHub = object : SwitcherRuntimeHub() {
            var updateTelemetryCalls = 0
            override fun updateTelemetry(transform: (SwitcherTelemetryState) -> SwitcherTelemetryState) {
                updateTelemetryCalls++
                super.updateTelemetry(transform)
            }
        }
        val spyRenderer = object : SwitcherRenderer {
            override var currentState: SwitcherRenderState = SwitcherRenderState()
                private set
            var renderFrameCalls = 0
            var renderCalls = 0
            var viewportCalls = 0

            override fun render(state: SwitcherRenderState) {
                renderCalls++
                currentState = state
            }

            override fun setSlidebarViewportState(viewport: SlidebarViewportSnapshot) {
                viewportCalls++
            }

            override fun renderFrame(state: SwitcherRenderState, viewport: SlidebarViewportSnapshot) {
                renderFrameCalls++
                currentState = state
            }

            override fun triggerQuickFlipFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) = Unit
            override fun dismiss() { currentState = SwitcherRenderState() }
        }

        val collectedTelemetry = mutableListOf<SwitcherTelemetryState>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            spyHub.telemetryFlow.collect { collectedTelemetry += it }
        }

        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = spyRenderer,
            actionCoordinator = h.actionCoordinator,
            triggerRuntimeHub = h.triggerHub,
            switcherRuntimeHub = spyHub,
            clock = h.clock,
            timerScheduler = h.timers,
            frameClockDriver = h.frames,
            hapticPerformer = {},
            scrollerPort = h.scroller,
            onDelegatedBack = { true },
            mruSnapshotProvider = { snap },
            homePackagesProvider = { emptySet() },
        )

        val strip = ScreenRect(0, 500, 53, 1600)
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 1200f, 1000L, strip, emptyList(), pixel9Screen, pixel9Density,
            ),
        )
        // Enter SLIDE_ACTIVE cleanly
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            dp(110f), 1200f, 1090L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        assertEquals(1, spyRenderer.renderFrameCalls)
        assertEquals(0, spyRenderer.renderCalls)
        assertEquals(0, spyRenderer.viewportCalls)

        val updatesAtSlideEnter = spyHub.updateTelemetryCalls
        val emissionsAtSlideEnter = collectedTelemetry.size

        // Burst of 60 ACTION_MOVE events inside SLIDE_ACTIVE between originDetachPx and closeRampStartPx
        repeat(60) { step ->
            val x = dp(120f + step * 2f)
            coord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
                x, 1200f + (step % 5), 1100L + step * 8L, strip, emptyList(), pixel9Screen, pixel9Density,
            )
        }

        assertEquals(61, spyRenderer.renderFrameCalls)
        assertEquals(0, spyRenderer.renderCalls)
        assertEquals(0, spyRenderer.viewportCalls)
        assertEquals(updatesAtSlideEnter, spyHub.updateTelemetryCalls)
        assertEquals(emissionsAtSlideEnter, collectedTelemetry.size)

        coord.cancelAllActive()
        collectJob.cancel()
    }

    @Test
    fun squareLimitWallContactAdvancesImmediatelyOnOriginHitCancelsOnWallReleaseAndCommitsOnSlightPullAway() {
        val h = Harness()
        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val liveCfg = SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = true)

        // 1. Moderate initial pull (< 108 dp, e.g. 24 dp -> 80 dp) preserves App_1, does NOT dwell/shuffle, and COMMITS App_1 on release
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(24f), 1200f, 1030L)
        h.advanceTo(1081L) // QUICK_FLIP_HOLD wakes SLIDE_ACTIVE at ~28 dp (< 108 dp)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        assertEquals(0, h.stateMachine.selectedIndex)
        assertFalse(h.timers.isScheduled(TimerToken.EDGE_DWELL_START))
        assertFalse(h.timers.isScheduled(TimerToken.EDGE_DWELL_COMPLETE))

        h.stateMachine.onEdgeTouchMove(dp(80f), 1200f, 1100L)
        assertEquals(0, h.stateMachine.selectedIndex)
        assertFalse(h.timers.isScheduled(TimerToken.EDGE_DWELL_START))
        assertTrue(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        h.stateMachine.onEdgeTouchUp(dp(80f), 1200f, 1120L)
        assertEquals(listOf("com.app.item1"), h.launchedApps)
        assertTrue(h.commits.last() is SwitcherCommitAction.LaunchItem)

        // 2. After clearing >= 108 dp, touching <= 92 dp preserves selection and releasing at <= 92 dp CANCELS + rolls back without shuffle
        h.launchedApps.clear()
        h.haptics.clear()
        h.commits.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        h.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 2090L)
        h.advanceTo(2200L) // Live switch App_1 executed
        assertEquals(listOf("com.app.item1"), h.launchedApps)

        // Touch origin wall at 90 dp (<= 92 dp) -> arms pending shuffle without advancing yet
        h.stateMachine.onEdgeTouchMove(dp(90f), 1200f, 2220L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        assertEquals(0, h.stateMachine.selectedIndex)
        assertEquals(0, h.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })
        assertFalse(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        // Release at wall (<= 92 dp) before 320 ms -> CANCELS cleanly + rolls back Live Switch to App_0
        h.stateMachine.onEdgeTouchUp(dp(90f), 1200f, 2300L)
        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)
        assertTrue(h.commits.isEmpty())
        assertEquals(listOf("com.app.item1", "com.app.item0"), h.launchedApps)

        // 3. Pulling away (> 92 dp) after wall contact advances App_1 -> App_2, reschedules Live Switching, and COMMITS App_2; second cycle advances to App_3
        h.launchedApps.clear()
        h.haptics.clear()
        h.commits.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 3000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        h.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 3090L)
        h.stateMachine.onEdgeTouchMove(dp(90f), 1200f, 3110L)
        assertEquals(0, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 3130L)
        assertEquals(SwitcherGesturePhase.SHUFFLE_BUMP, h.stateMachine.phase)
        assertEquals(1, h.stateMachine.selectedIndex)
        assertEquals(1, h.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })
        assertEquals(
            3130L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS,
            h.timers.scheduledTime(TimerToken.LIVE_SWITCH_DEBOUNCE) ?: -1L,
        )

        // Second contact at 90 dp preserves 1, then pull to 112 dp advances 1 -> 2 and release commits App_3
        h.stateMachine.onEdgeTouchMove(dp(90f), 1200f, 3150L)
        assertEquals(1, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 3170L)
        assertEquals(2, h.stateMachine.selectedIndex)
        assertEquals(2, h.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })
        h.stateMachine.onEdgeTouchUp(dp(112f), 1200f, 3190L)
        assertEquals(listOf("com.app.item3"), h.launchedApps)
    }

    @Test
    fun originWallHorizontalOverPushNeverResetsDwellWhileVerticalDriftAboveSlopResetsDwell() {
        val h = Harness()
        val items = sampleItems(6)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])

        // 1. Horizontal over-push inside <= 92 dp keeping Y within <= 12 dp NEVER resets dwell timers and preserves selection
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 1020L)
        h.stateMachine.onEdgeTouchMove(dp(85f), 1200f, 1100L) // Wall contact at t=1100L preserves App_1
        assertEquals(0, h.stateMachine.selectedIndex)
        val expectedStartAt = 1100L + SwitcherStateMachine.DWELL_START_MS
        val expectedCompleteAt = 1100L + SwitcherStateMachine.DWELL_COMPLETE_MS
        assertEquals(expectedStartAt, h.timers.scheduledTime(TimerToken.EDGE_DWELL_START))
        assertEquals(expectedCompleteAt, h.timers.scheduledTime(TimerToken.EDGE_DWELL_COMPLETE))

        // Over-push deeply towards bezel with minor vertical tremor <= 12 dp
        for ((xDp, yOffsetDp, t) in listOf(
            Triple(35f, 4f, 1140L),
            Triple(10f, -6f, 1180L),
            Triple(75f, 8f, 1220L),
        )) {
            h.stateMachine.onEdgeTouchMove(dp(xDp), 1200f + dp(yOffsetDp), t)
            assertEquals(expectedStartAt, h.timers.scheduledTime(TimerToken.EDGE_DWELL_START))
            assertEquals(expectedCompleteAt, h.timers.scheduledTime(TimerToken.EDGE_DWELL_COMPLETE))
        }

        h.advanceTo(expectedStartAt)
        assertEquals(SwitcherGesturePhase.EDGE_DWELL, h.stateMachine.phase)
        h.advanceTo(expectedCompleteAt) // Opens at exact 320 ms from initial wall contact preserving App_1!
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
        assertEquals(0, h.viewportHistory.last().mruAnchorItemIndex)
        h.stateMachine.onEdgeTouchCancel()

        // 2. Vertical drift > 12 dp DOES reset dwell window and reverts EDGE_DWELL -> SLIDE_ACTIVE
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 2020L)
        h.stateMachine.onEdgeTouchMove(dp(80f), 1200f, 2100L)
        h.advanceTo(2100L + SwitcherStateMachine.DWELL_START_MS)
        assertEquals(SwitcherGesturePhase.EDGE_DWELL, h.stateMachine.phase)

        h.stateMachine.onEdgeTouchMove(dp(80f), 1200f + dp(18f), 2260L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        h.advanceTo(2100L + SwitcherStateMachine.DWELL_COMPLETE_MS) // Original 320 ms must NOT open yet!
        assertEquals(SwitcherGesturePhase.EDGE_DWELL, h.stateMachine.phase)
        h.advanceTo(2260L + SwitcherStateMachine.DWELL_COMPLETE_MS)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
        h.stateMachine.onEdgeTouchCancel()
    }

    @Test
    fun squareLimitOppositeCloseTriggersAtCardClampLimitWith48DpRampAndNarrowScreenSafety() {
        val h = Harness(
            forceCloseSupported = true,
            closeOverrides = { _, _ -> CloseAppResult.Closed(removedFromRecents = true) },
        )
        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val liveCfg = SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = false)
        val zones = SlideCardGeometryMath.computeHorizontalZones(pixel9Screen, pixel9Density)

        assertEquals(dp(92f), zones.originLimitInwardPx, 0.5f)
        assertEquals(dp(108f), zones.originDetachPx, 0.5f)
        assertEquals(pixel9Screen.width - dp(140f), zones.closeRampStartPx, 0.5f)
        assertEquals(pixel9Screen.width - dp(104f), zones.closeDisarmPx, 0.5f)
        assertEquals(pixel9Screen.width - dp(92f), zones.oppositeLimitInwardPx, 0.5f)

        // 1. 48 dp ramp progression, THUD at opposite limit, 12 dp disarm hysteresis + Live Switch reschedule on ramp exit
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        h.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 1020L)
        h.stateMachine.onEdgeTouchMove(zones.closeRampStartPx - dp(2f), 1200f, 1040L)
        assertEquals(0f, h.renderer.currentState.closeGestureProgress, 0.001f)
        assertTrue(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        h.stateMachine.onEdgeTouchMove(zones.oppositeLimitInwardPx - dp(24f), 1200f, 1060L)
        assertEquals(0.5f, h.renderer.currentState.closeGestureProgress, 0.02f)
        assertEquals(0, h.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })
        assertFalse(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        h.stateMachine.onEdgeTouchMove(zones.oppositeLimitInwardPx, 1200f, 1080L)
        assertEquals(1f, h.renderer.currentState.closeGestureProgress, 0.001f)
        assertEquals(1, h.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })

        // Retreat within 12 dp stays armed; retreat below closeDisarmPx disarms without false shuffle
        h.stateMachine.onEdgeTouchMove(zones.oppositeLimitInwardPx - dp(6f), 1200f, 1100L)
        h.stateMachine.onEdgeTouchMove(zones.oppositeLimitInwardPx, 1200f, 1110L)
        assertEquals(1, h.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })

        h.stateMachine.onEdgeTouchMove(zones.oppositeLimitInwardPx - dp(20f), 1200f, 1120L)
        assertEquals(0, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(zones.closeRampStartPx - dp(2f), 1200f, 1140L)
        assertEquals(0f, h.renderer.currentState.closeGestureProgress, 0.001f)
        assertTrue(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        h.stateMachine.onEdgeTouchMove(zones.oppositeLimitInwardPx, 1200f, 1160L)
        assertEquals(2, h.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })
        h.stateMachine.onEdgeTouchUp(zones.oppositeLimitInwardPx, 1200f, 1180L)
        assertEquals(listOf("com.app.item1" to 101), h.closedCalls)

        // 2. Narrow-screen / split-screen safety (width = 180 dp < 160 + 48 dp) preserves monotonic ordering & >= 1f ramp denominator
        val narrowScreen = ScreenRect(0, 0, dp(180f).toInt(), 1200)
        val narrowZones = SlideCardGeometryMath.computeHorizontalZones(narrowScreen, pixel9Density)
        assertTrue(narrowZones.originLimitInwardPx < narrowZones.originDetachPx)
        assertTrue(narrowZones.originDetachPx < narrowZones.closeRampStartPx)
        assertTrue(narrowZones.closeRampStartPx <= narrowZones.closeDisarmPx)
        assertTrue(narrowZones.closeDisarmPx < narrowZones.oppositeLimitInwardPx)
        assertTrue((narrowZones.oppositeLimitInwardPx - narrowZones.closeRampStartPx) >= 1f)

        h.closedCalls.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 5f, 600f, 2000L, narrowScreen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        h.stateMachine.onEdgeTouchMove(narrowZones.originDetachPx + dp(2f), 600f, 2020L)
        assertEquals(0f, h.renderer.currentState.closeGestureProgress, 0.001f)
        h.stateMachine.onEdgeTouchMove(narrowZones.oppositeLimitInwardPx, 600f, 2040L)
        assertEquals(1f, h.renderer.currentState.closeGestureProgress, 0.001f)
        h.stateMachine.onEdgeTouchUp(narrowZones.oppositeLimitInwardPx, 600f, 2060L)
        assertEquals(listOf("com.app.item1" to 101), h.closedCalls)
    }

    @Test
    fun threeSectionFiniteRotatedSlidebarKeepsPinnedFixedTopCentersActiveMruAndStopsAtFiniteBounds() {
        val h = Harness()
        val items25 = sampleItems(25, pinnedCount = 3)
        val snap25 = mruSnapshot(items25, foreground = "com.app.item0", quickSwitchTarget = items25[5])

        // (a) Open Slidebar centered on MRU item 5 -> Section A (3 fixed pins top), Section B (22 rotated finite MRU), Section C (Home footer)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap25, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 1020L)
        assertEquals(5, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 1030L) // Wall contact preserves 5
        assertEquals(5, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 1040L) // Detach shuffles -> 6
        assertEquals(6, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 1050L) // Wall hold preserves 6 -> dwell
        h.advanceTo(1050L + SwitcherStateMachine.DWELL_COMPLETE_MS)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
        assertEquals(6, h.stateMachine.selectedIndex)

        val vp = h.viewportHistory.last()
        assertFalse(vp.isCircularCarousel)
        assertEquals(6, vp.mruAnchorItemIndex)
        val m = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, items25, 1200f, false, pixel9Screen, pixel9Density, mruAnchorItemIndex = 6,
        )
        assertEquals(3, m.pinnedCount)
        assertEquals(22, m.mruCount)
        assertTrue(m.hasDivider)
        assertEquals(10, m.midMruDisplayPos)
        assertEquals(6, m.rotatedMruItemIndices[10])
        assertEquals(7, m.rotatedMruItemIndices[11])
        assertEquals(8, m.rotatedMruItemIndices[12])
        assertEquals(5, m.rotatedMruItemIndices[9])
        assertEquals(4, m.rotatedMruItemIndices[8])

        // Verify bottomUpOrder keeps active MRU centered at midPos while inverting progression
        val mBottomUp = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, items25, 1200f, true, pixel9Screen, pixel9Density, mruAnchorItemIndex = 6,
        )
        assertEquals(6, mBottomUp.rotatedMruItemIndices[10])
        assertEquals(5, mBottomUp.rotatedMruItemIndices[11])
        assertEquals(7, mBottomUp.rotatedMruItemIndices[9])

        // Hovering over Section A (Pinned Header) selects pinned item directly and pauses MRU auto-scroll
        h.stateMachine.onEdgeTouchMove(dp(32f), m.pinnedHeaderTopPx + m.pinnedSlotHeightPx * 0.5f, 1400L)
        assertEquals(0, h.stateMachine.selectedIndex)
        assertFalse(h.frames.isRunning)

        // (b) Auto-scroll in bottom 48 dp of Section B stops cleanly at maxScrollPx (bottomFadeStrength == 0f)
        h.stateMachine.onEdgeTouchMove(dp(32f), m.mruViewportBottomPx - dp(6f), 1450L)
        assertTrue(h.frames.isRunning)
        h.frames.stepFrames(240, stepNanos = 16_000_000L)
        val atBottomVp = h.viewportHistory.last()
        assertEquals(atBottomVp.maxScrollPx, atBottomVp.scrollOffsetPx, 0.001f)
        assertEquals(0f, atBottomVp.bottomFadeStrength, 0.001f)
        assertFalse(h.frames.isRunning)

        // Latch while at bottom maxScrollPx and pull up -> bottomOverscrollPull > 0f while clamped at maxScrollPx
        val capCx = (m.capsuleLeftPx + m.capsuleRightPx) * 0.5f
        val mruMidY = (m.mruViewportTopPx + m.mruViewportBottomPx) * 0.5f
        h.stateMachine.onEdgeTouchUp(dp(200f), m.mruViewportBottomPx - dp(6f), 3800L)
        assertTrue(h.stateMachine.isLatchedInteractive)
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, mruMidY, 3850L)
        h.clock.nowMs = 3870L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, capCx, mruMidY - dp(40f), 3870L)
        assertEquals(m.maxScrollPx, h.viewportHistory.last().scrollOffsetPx, 0.001f)
        assertTrue(h.viewportHistory.last().bottomOverscrollPull > 0f)
        h.clock.nowMs = 3890L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_CANCEL, capCx, mruMidY - dp(40f), 3890L)
        // Dismiss latched mode via outside tap so we can test top 48 dp auto-scroll cleanly
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, dp(300f), mruMidY, 3920L)
        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)

        // Re-open and test auto-scroll in top 48 dp of Section B stopping cleanly at 0f (topFadeStrength == 0f)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 3950L, pixel9Screen, pixel9Density, snap25, emptySet(),
            SwitcherConfig(),
        )
        h.stateMachine.onEdgeTouchMove(dp(32f), 1200f, 4000L)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
        h.stateMachine.onEdgeTouchMove(dp(32f), m.mruViewportTopPx + dp(6f), 4020L)
        assertTrue(h.frames.isRunning)
        h.frames.stepFrames(240, stepNanos = 16_000_000L)
        val atTopVp = h.viewportHistory.last()
        assertEquals(0f, atTopVp.scrollOffsetPx, 0.001f)
        assertEquals(0f, atTopVp.topFadeStrength, 0.001f)
        assertFalse(h.frames.isRunning)

        // (c) Latched stretch overscroll at top (0f) + finite OverScroller fling
        h.stateMachine.onEdgeTouchUp(dp(200f), m.mruViewportTopPx + dp(6f), 6500L)
        assertTrue(h.stateMachine.isLatchedInteractive)

        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, mruMidY, 6600L)
        h.clock.nowMs = 6620L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, capCx, mruMidY + dp(40f), 6620L)
        assertEquals(0f, h.viewportHistory.last().scrollOffsetPx, 0.001f)
        assertTrue(h.viewportHistory.last().topOverscrollPull > 0f)
        h.clock.nowMs = 6640L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_CANCEL, capCx, mruMidY + dp(40f), 6640L)

        // Drag up (fling toward bottom maxScrollPx) and verify bounded fling
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, mruMidY, 6700L)
        h.clock.nowMs = 6720L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, capCx, mruMidY - dp(120f), 6720L)
        h.clock.nowMs = 6740L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, capCx, mruMidY - dp(120f), 6740L)
        assertFalse(h.scroller.isFinished)
        h.clock.nowMs = 7000L
        h.frames.stepFrames(25, stepNanos = 16_000_000L)
        assertTrue(h.viewportHistory.last().scrollOffsetPx in 0f..m.maxScrollPx)

        // (d) Live uninstall removing anchored MRU item, then pins-only, then empty list -> zero OOB
        val anchorToRemove = h.viewportHistory.last().mruAnchorItemIndex
        val anchorPkg = items25[anchorToRemove].packageName
        val withoutAnchor = items25.filterIndexed { i, _ -> i != anchorToRemove }
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(withoutAnchor, foreground = "com.app.item0"))
        val afterRemoveVp = h.viewportHistory.last()
        assertTrue(afterRemoveVp.scrollOffsetPx in 0f..afterRemoveVp.maxScrollPx)
        assertTrue(afterRemoveVp.mruAnchorItemIndex in withoutAnchor.indices)
        assertFalse(withoutAnchor[afterRemoveVp.mruAnchorItemIndex].isPinned)
        assertTrue(withoutAnchor.none { it.packageName == anchorPkg })

        val pinsOnly = sampleItems(3, pinnedCount = 3)
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(pinsOnly, foreground = "com.app.item0"))
        assertEquals(-1, h.viewportHistory.last().mruAnchorItemIndex)
        assertEquals(0f, h.viewportHistory.last().scrollOffsetPx, 0.001f)

        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(emptyList(), foreground = null, quickSwitchTarget = null))
        assertEquals(-1, h.stateMachine.selectedIndex)
        assertEquals(-1, h.viewportHistory.last().mruAnchorItemIndex)
        assertEquals(0f, h.viewportHistory.last().scrollOffsetPx, 0.001f)
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, dp(300f), mruMidY, 7100L)
        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)

        // (e) Extreme pin overflow (8 pins + 17 MRU) stays strictly inside [safeTop .. safeBottom] without clipping Home
        val safeMarginPx = SlidebarGeometryMath.SCREEN_VERTICAL_SAFE_MARGIN_DP * pixel9Density
        val overflowItems = sampleItems(25, pinnedCount = 8)
        val overflowMetrics = SlidebarGeometryMath.computeMetrics(
            EdgeSide.RIGHT, overflowItems, 1200f, false, pixel9Screen, pixel9Density, mruAnchorItemIndex = 10,
        )
        assertEquals(8, overflowMetrics.pinnedCount)
        assertEquals(17, overflowMetrics.mruCount)
        assertTrue(overflowMetrics.capsuleTopPx >= pixel9Screen.top + safeMarginPx - 0.5f)
        assertTrue(overflowMetrics.capsuleBottomPx <= pixel9Screen.bottom - safeMarginPx + 0.5f)
        assertEquals(
            overflowMetrics.homeFooterTopPx,
            overflowMetrics.capsuleBottomPx - dp(SlidebarGeometryMath.HOME_FOOTER_HEIGHT_DP),
            0.5f,
        )
        assertTrue(overflowMetrics.mruViewportHeightPx >= 3f * overflowMetrics.itemSlotHeightPx - 1f)
    }

    @Test
    fun originDwellNeverMorphsSlideCardAndOpensCenteredSlidebarDirectlyAt320Ms() {
        val h = Harness()
        val items = sampleItems(18, pinnedCount = 2)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])

        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        h.stateMachine.onEdgeTouchMove(dp(115f), 200f, 1020L)
        h.stateMachine.onEdgeTouchMove(dp(85f), 200f, 1100L) // Wall contact at t = 1100L -> App_2

        // Check every 20 ms across 0..319 ms (including EDGE_DWELL 140..319 ms): ZERO morph distortion
        for (offset in 20L..310L step 20L) {
            h.advanceTo(1100L + offset)
            assertEquals(SwitcherMode.SLIDE, h.renderer.currentState.mode)
            assertEquals(0f, h.renderer.currentState.morphProgress, 0.001f)
            assertFalse(h.frames.isRunning)
        }
        assertTrue(h.renderHistory.none { it.mode == SwitcherMode.MORPHING_TO_SLIDEBAR })
        assertEquals(SwitcherGesturePhase.EDGE_DWELL, h.stateMachine.phase)

        // Exactly at 320 ms -> opens SLIDEBAR directly centered vertically in [safeTop .. safeBottom]
        h.advanceTo(1100L + SwitcherStateMachine.DWELL_COMPLETE_MS)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDEBAR, h.renderer.currentState.mode)
        assertEquals(1f, h.renderer.currentState.morphProgress, 0.001f)
        val vp = h.viewportHistory.last()
        assertEquals(
            (pixel9Screen.top + pixel9Screen.bottom) * 0.5f,
            (vp.capsuleTopPx + vp.capsuleBottomPx) * 0.5f,
            1f,
        )
        h.stateMachine.onEdgeTouchCancel()
    }

    @Test
    fun slideCardAndSlidebarBothCenterVerticallyRegardlessOfHighOrLowDownY() {
        val items = sampleItems(16, pinnedCount = 2)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val expectedCenterY = (pixel9Screen.top + pixel9Screen.bottom) * 0.5f

        val cardTops = mutableListOf<Float>()
        val cardBottoms = mutableListOf<Float>()
        val barTops = mutableListOf<Float>()
        val barBottoms = mutableListOf<Float>()

        for (downY in listOf(120f, 2280f)) {
            val h = Harness()
            h.stateMachine.onEdgeTouchDown(
                EdgeSide.LEFT, EdgeRole.SLIDE, 10f, downY, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
                SwitcherConfig(quickFlipEnabled = false),
            )
            h.stateMachine.onEdgeTouchMove(dp(120f), downY, 1020L)
            val slideVp = h.viewportHistory.last()
            assertEquals(dp(160f), slideVp.slideCardRightPx - slideVp.slideCardLeftPx, 0.5f)
            assertEquals(dp(196f), slideVp.slideCardBottomPx - slideVp.slideCardTopPx, 0.5f)
            assertEquals(expectedCenterY, (slideVp.slideCardTopPx + slideVp.slideCardBottomPx) * 0.5f, 0.5f)
            cardTops += slideVp.slideCardTopPx
            cardBottoms += slideVp.slideCardBottomPx

            // Return to origin wall and dwell to open Slidebar -> also centered identically
            h.stateMachine.onEdgeTouchMove(dp(85f), downY, 1060L)
            h.advanceTo(1060L + SwitcherStateMachine.DWELL_COMPLETE_MS)
            val barVp = h.viewportHistory.last()
            assertEquals(SwitcherMode.SLIDEBAR, h.renderer.currentState.mode)
            assertEquals(dp(76f), barVp.capsuleRightPx - barVp.capsuleLeftPx, 0.5f)
            assertEquals(expectedCenterY, (barVp.capsuleTopPx + barVp.capsuleBottomPx) * 0.5f, 1f)
            barTops += barVp.capsuleTopPx
            barBottoms += barVp.capsuleBottomPx
            h.stateMachine.onEdgeTouchCancel()
        }

        assertEquals(cardTops[0], cardTops[1], 0.001f)
        assertEquals(cardBottoms[0], cardBottoms[1], 0.001f)
        assertEquals(barTops[0], barTops[1], 0.5f)
        assertEquals(barBottoms[0], barBottoms[1], 0.5f)
    }

    @Test
    fun quarterScreenVerticalZonesRequire48DpPushWhenStartingInsideTopOrBottomZone() {
        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val liveCfg = SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = false)

        // 1. Starting inside top 1/3 (450f < 808f): horizontal pull + < 48 dp upward drift does NOT arm CANCEL; commits App_1
        val hTop = Harness()
        hTop.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 450f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hTop.stateMachine.onEdgeTouchMove(dp(120f), 450f, 1020L)
        assertEquals(SlideVerticalAction.NONE, hTop.viewportHistory.last().activeVerticalActionPreview)
        assertTrue(hTop.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        hTop.stateMachine.onEdgeTouchMove(dp(130f), 450f - dp(40f), 1040L) // < 48 dp push
        assertEquals(SlideVerticalAction.NONE, hTop.viewportHistory.last().activeVerticalActionPreview)
        hTop.stateMachine.onEdgeTouchUp(dp(130f), 450f - dp(40f), 1060L)
        assertEquals(listOf("com.app.item1"), hTop.launchedApps)

        // 2. Starting at 450f: -48 dp stays NONE; pushing -96 dp arms CANCEL & rolls back Live Switch
        val hTopPush = Harness()
        hTopPush.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 450f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hTopPush.stateMachine.onEdgeTouchMove(dp(120f), 450f, 1020L)
        hTopPush.advanceTo(1130L)
        assertEquals(listOf("com.app.item1"), hTopPush.launchedApps)

        hTopPush.stateMachine.onEdgeTouchMove(dp(120f), 450f - dp(48f), 1140L)
        assertEquals(SlideVerticalAction.NONE, hTopPush.viewportHistory.last().activeVerticalActionPreview)
        hTopPush.stateMachine.onEdgeTouchMove(dp(120f), 450f - dp(96f), 1150L)
        assertEquals(SlideVerticalAction.CANCEL, hTopPush.viewportHistory.last().activeVerticalActionPreview)
        assertFalse(hTopPush.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))
        hTopPush.stateMachine.onEdgeTouchUp(dp(120f), 450f - dp(96f), 1170L)
        assertEquals(listOf("com.app.item1", "com.app.item0"), hTopPush.launchedApps)

        // 3. Starting at 450f: arming CANCEL (-96 dp) then returning to center (1200f) disarms to NONE and reschedules Live Switching
        val hTopCenter = Harness()
        hTopCenter.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 450f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hTopCenter.stateMachine.onEdgeTouchMove(dp(120f), 450f, 1020L)
        hTopCenter.stateMachine.onEdgeTouchMove(dp(120f), 450f - dp(96f), 1040L)
        assertEquals(SlideVerticalAction.CANCEL, hTopCenter.viewportHistory.last().activeVerticalActionPreview)
        assertFalse(hTopCenter.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))
        hTopCenter.stateMachine.onEdgeTouchMove(dp(120f), 450f, 1080L) // returns to verticalAnchorY (450f) -> reschedules Live Switching
        assertEquals(SlideVerticalAction.NONE, hTopCenter.viewportHistory.last().activeVerticalActionPreview)
        assertEquals(
            1080L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS,
            hTopCenter.timers.scheduledTime(TimerToken.LIVE_SWITCH_DEBOUNCE) ?: -1L,
        )
        hTopCenter.stateMachine.onEdgeTouchCancel()

        // 4. Alt-Tab wall contact + detach at 450f re-anchors verticalAnchorY at 450f so horizontal exit commits shuffled app cleanly
        val hAltTabTop = Harness()
        hAltTabTop.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        hAltTabTop.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 1020L)
        hAltTabTop.stateMachine.onEdgeTouchMove(dp(120f), 450f, 1030L) // arms CANCEL while out at 120 dp
        assertEquals(SlideVerticalAction.CANCEL, hAltTabTop.viewportHistory.last().activeVerticalActionPreview)
        hAltTabTop.stateMachine.onEdgeTouchMove(dp(80f), 450f, 1040L) // wall contact refreshes verticalAnchorY at 450f
        assertEquals(0, hAltTabTop.stateMachine.selectedIndex)
        assertEquals(SlideVerticalAction.NONE, hAltTabTop.viewportHistory.last().activeVerticalActionPreview)
        hAltTabTop.stateMachine.onEdgeTouchMove(dp(120f), 450f, 1060L) // detach -> App_2, re-anchored at 450f -> stays NONE!
        assertEquals(1, hAltTabTop.stateMachine.selectedIndex)
        assertEquals(SlideVerticalAction.NONE, hAltTabTop.viewportHistory.last().activeVerticalActionPreview)
        hAltTabTop.stateMachine.onEdgeTouchUp(dp(120f), 450f, 1080L)
        assertEquals(listOf("com.app.item2"), hAltTabTop.launchedApps)

        // 5. Bottom 1/5 start (1950f > 1939.2f): < 48 dp & < 152 dp commit App_1; pushing +152 dp unlocks & commits HOME
        val hBottom = Harness()
        hBottom.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1950f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hBottom.stateMachine.onEdgeTouchMove(dp(120f), 1950f, 1020L)
        hBottom.stateMachine.onEdgeTouchMove(dp(120f), 1950f + dp(40f), 1040L) // < 48 dp & < 152 dp
        assertEquals(SlideVerticalAction.NONE, hBottom.viewportHistory.last().activeVerticalActionPreview)
        hBottom.stateMachine.onEdgeTouchUp(dp(120f), 1950f + dp(40f), 1060L)
        assertEquals(listOf("com.app.item1"), hBottom.launchedApps)
        assertTrue(hBottom.globalActions.isEmpty())

        val hBottomPush = Harness()
        hBottomPush.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1950f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hBottomPush.stateMachine.onEdgeTouchMove(dp(120f), 1950f, 2020L)
        hBottomPush.stateMachine.onEdgeTouchMove(dp(120f), 1950f + dp(152f), 2040L)
        assertEquals(SlideVerticalAction.HOME, hBottomPush.viewportHistory.last().activeVerticalActionPreview)
        assertFalse(hBottomPush.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))
        hBottomPush.stateMachine.onEdgeTouchUp(dp(120f), 1950f + dp(152f), 2060L)
        assertEquals(listOf(SystemGlobalAction.HOME), hBottomPush.globalActions)
    }

    @Test
    fun enlargedSlideSquareLimitsUse92DpOriginAnd108DpDetachWithNarrowScreenGuard() {
        val zones = SlideCardGeometryMath.computeHorizontalZones(pixel9Screen, pixel9Density)
        assertEquals(dp(92f), zones.originLimitInwardPx, 0.5f)
        assertEquals(dp(108f), zones.originDetachPx, 0.5f)
        assertEquals(pixel9Screen.width - dp(92f), zones.oppositeLimitInwardPx, 0.5f)
        assertEquals(zones.oppositeLimitInwardPx - dp(48f), zones.closeRampStartPx, 0.5f)
        assertEquals(zones.oppositeLimitInwardPx - dp(12f), zones.closeDisarmPx, 0.5f)

        // Hysteresis counterexample between 92..108 dp: pulling to 100 dp (< 108 dp) does NOT re-arm second shuffle
        val h = Harness()
        val snap = mruSnapshot(sampleItems(5), foreground = "com.app.item0")
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        h.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 1020L) // >= 108 dp -> cleared & armed
        assertEquals(0, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(85f), 1200f, 1040L) // <= 92 dp -> arms pending shuffle (still 0)
        assertEquals(0, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(100f), 1200f, 1060L) // 92..108 dp: detaches & advances 0 -> 1 without re-arming
        assertEquals(1, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(85f), 1200f, 1080L) // back to wall without >= 108 dp -> MUST NOT arm!
        h.stateMachine.onEdgeTouchMove(dp(100f), 1200f, 1090L) // detach -> MUST NOT double shuffle!
        assertEquals(1, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 1100L) // >= 108 dp -> re-arms!
        h.stateMachine.onEdgeTouchMove(dp(85f), 1200f, 1120L) // hits wall -> arms pending shuffle
        assertEquals(1, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(dp(100f), 1200f, 1140L) // detaches -> advances 1 -> 2
        assertEquals(2, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchCancel()

        // Narrow screens (< 160 + 48 = 208 dp) & tiny screen keep monotonic bounds without division by zero
        for (widthDp in listOf(180f, 40f)) {
            val tiny = ScreenRect(0, 0, dp(widthDp).toInt(), 1200)
            val nz = SlideCardGeometryMath.computeHorizontalZones(tiny, pixel9Density)
            assertTrue(nz.originLimitInwardPx > 0f)
            assertTrue(nz.originLimitInwardPx < nz.originDetachPx)
            assertTrue(nz.originDetachPx < nz.closeRampStartPx)
            assertTrue(nz.closeRampStartPx <= nz.closeDisarmPx)
            assertTrue(nz.closeDisarmPx < nz.oppositeLimitInwardPx)
            assertTrue((nz.oppositeLimitInwardPx - nz.closeRampStartPx) >= 1f)
        }
    }

    @Test
    fun asymmetricRelativeSwipeUpOneFifthBottomZonesWithReachabilityClampedOriginGuard() {
        assertEquals(0.20f, SwitcherStateMachine.VERTICAL_DOWN_SCREEN_FRACTION, 0.0001f)
        assertEquals(96f, SwitcherConfig.DEFAULT_SWIPE_UP_THRESHOLD_DP, 0.0001f)

        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val liveCfg = SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = false)

        // 1. Relative ΔY Swipe Up (-96 dp from 1200f) vs neutral band (+110/+150 dp < 152 dp) vs Swipe Down (+152 dp):
        val hUpDelta = Harness()
        hUpDelta.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hUpDelta.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 1020L)
        hUpDelta.advanceTo(1130L)
        assertEquals(listOf("com.app.item1"), hUpDelta.launchedApps)
        hUpDelta.stateMachine.onEdgeTouchMove(dp(120f), 1200f - dp(95f), 1140L)
        assertEquals(SlideVerticalAction.NONE, hUpDelta.viewportHistory.last().activeVerticalActionPreview)
        hUpDelta.stateMachine.onEdgeTouchMove(dp(120f), 1200f - dp(96f), 1150L)
        assertEquals(SlideVerticalAction.CANCEL, hUpDelta.viewportHistory.last().activeVerticalActionPreview)
        hUpDelta.stateMachine.onEdgeTouchUp(dp(120f), 1200f - dp(96f), 1170L)
        assertEquals(listOf("com.app.item1", "com.app.item0"), hUpDelta.launchedApps)
        assertTrue(hUpDelta.globalActions.isEmpty())

        val hNeutralOldQuarter = Harness()
        hNeutralOldQuarter.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(), SwitcherConfig(quickFlipEnabled = false),
        )
        hNeutralOldQuarter.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 2020L)
        hNeutralOldQuarter.stateMachine.onEdgeTouchMove(dp(120f), 1200f + dp(110f), 2040L)
        assertEquals(SlideVerticalAction.NONE, hNeutralOldQuarter.viewportHistory.last().activeVerticalActionPreview)
        hNeutralOldQuarter.stateMachine.onEdgeTouchMove(dp(120f), 1200f + dp(150f), 2050L)
        assertEquals(SlideVerticalAction.NONE, hNeutralOldQuarter.viewportHistory.last().activeVerticalActionPreview)
        hNeutralOldQuarter.stateMachine.onEdgeTouchUp(dp(120f), 1200f + dp(150f), 2060L)
        assertEquals(listOf("com.app.item1"), hNeutralOldQuarter.launchedApps)
        assertTrue(hNeutralOldQuarter.globalActions.isEmpty())

        // Crossing relative +152 dp anywhere (even above bottom 1/5!) arms HOME and commits HOME
        val hBottomFifth = Harness()
        hBottomFifth.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 3000L, pixel9Screen, pixel9Density, snap, emptySet(), SwitcherConfig(quickFlipEnabled = false),
        )
        hBottomFifth.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 3020L)
        hBottomFifth.stateMachine.onEdgeTouchMove(dp(120f), 1200f + dp(152f), 3040L)
        assertEquals(SlideVerticalAction.HOME, hBottomFifth.viewportHistory.last().activeVerticalActionPreview)
        hBottomFifth.stateMachine.onEdgeTouchUp(dp(120f), 1200f + dp(152f), 3060L)
        assertEquals(listOf(SystemGlobalAction.HOME), hBottomFifth.globalActions)

        // 2. Reachability-clamped Swipe Up threshold near top bezel (downRawY = 28 dp, swipeUpThresholdDp = 140 dp -> clamped to 24 dp):
        val topBezelY = dp(28f)
        val clampedCfg = liveCfg.copy(swipeUpThresholdDp = 140f)
        val hTopBezelHorizontal = Harness()
        hTopBezelHorizontal.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, topBezelY, 4000L, pixel9Screen, pixel9Density, snap, emptySet(), clampedCfg,
        )
        hTopBezelHorizontal.stateMachine.onEdgeTouchMove(dp(120f), topBezelY, 4020L)
        assertEquals(SlideVerticalAction.NONE, hTopBezelHorizontal.viewportHistory.last().activeVerticalActionPreview)
        hTopBezelHorizontal.stateMachine.onEdgeTouchMove(dp(130f), topBezelY - dp(14f), 4040L) // -14 dp < 24 dp
        assertEquals(SlideVerticalAction.NONE, hTopBezelHorizontal.viewportHistory.last().activeVerticalActionPreview)
        hTopBezelHorizontal.stateMachine.onEdgeTouchUp(dp(130f), topBezelY - dp(14f), 4060L)
        assertEquals(listOf("com.app.item1"), hTopBezelHorizontal.launchedApps)

        val hTopBezelUnlock = Harness()
        hTopBezelUnlock.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, topBezelY, 5000L, pixel9Screen, pixel9Density, snap, emptySet(), clampedCfg,
        )
        hTopBezelUnlock.stateMachine.onEdgeTouchMove(dp(120f), topBezelY, 5020L)
        hTopBezelUnlock.advanceTo(5130L)
        assertEquals(listOf("com.app.item1"), hTopBezelUnlock.launchedApps)
        hTopBezelUnlock.stateMachine.onEdgeTouchMove(dp(120f), topBezelY - dp(24f), 5150L) // -24 dp reaches clamped threshold!
        assertEquals(SlideVerticalAction.CANCEL, hTopBezelUnlock.viewportHistory.last().activeVerticalActionPreview)
        assertFalse(hTopBezelUnlock.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))
        hTopBezelUnlock.stateMachine.onEdgeTouchUp(dp(120f), topBezelY - dp(24f), 5170L)
        assertEquals(listOf("com.app.item1", "com.app.item0"), hTopBezelUnlock.launchedApps)

        // 3. Symmetrically near bottom bezel (downRawY = height - 24 dp):
        //    effectiveDownPushPx = min(48 dp, max(16 dp, (height - 12 dp) - (height - 24 dp))) = 16 dp!
        val bottomBezelY = pixel9Screen.bottom - dp(24f)
        val hBottomBezelHorizontal = Harness()
        hBottomBezelHorizontal.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, bottomBezelY, 6000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hBottomBezelHorizontal.stateMachine.onEdgeTouchMove(dp(120f), bottomBezelY, 6020L)
        assertEquals(SlideVerticalAction.NONE, hBottomBezelHorizontal.viewportHistory.last().activeVerticalActionPreview)
        hBottomBezelHorizontal.stateMachine.onEdgeTouchMove(dp(130f), pixel9Screen.bottom - dp(12f), 6040L) // 12 dp down (< 16 dp)
        assertEquals(SlideVerticalAction.NONE, hBottomBezelHorizontal.viewportHistory.last().activeVerticalActionPreview)
        hBottomBezelHorizontal.stateMachine.onEdgeTouchUp(dp(130f), pixel9Screen.bottom - dp(12f), 6060L)
        assertEquals(listOf("com.app.item1"), hBottomBezelHorizontal.launchedApps)
        assertTrue(hBottomBezelHorizontal.globalActions.isEmpty())

        val hBottomBezelUnlock = Harness()
        hBottomBezelUnlock.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, bottomBezelY, 7000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hBottomBezelUnlock.stateMachine.onEdgeTouchMove(dp(120f), bottomBezelY, 7020L)
        hBottomBezelUnlock.stateMachine.onEdgeTouchMove(dp(120f), pixel9Screen.bottom - dp(8f), 7040L) // 16 dp down -> unlocks guard!
        assertEquals(SlideVerticalAction.HOME, hBottomBezelUnlock.viewportHistory.last().activeVerticalActionPreview)
        assertFalse(hBottomBezelUnlock.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))
        hBottomBezelUnlock.stateMachine.onEdgeTouchUp(dp(120f), pixel9Screen.bottom - dp(8f), 7060L)
        assertEquals(listOf(SystemGlobalAction.HOME), hBottomBezelUnlock.globalActions)
    }

    @Test
    fun latchedSlidebarExpandsCapsuleWidthTo216DpWithFullRowHitTestingWhileContinuousStays76Dp() {
        assertEquals(216f, SlidebarGeometryMath.LATCHED_CAPSULE_WIDTH_DP, 0.001f)
        val items = sampleItems(22, pinnedCount = 3)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[5])

        // 1. LEFT edge: continuous stays 76 dp (12..88 dp); releasing to latch expands to 216 dp (12..228 dp) preserving scroll & sections
        val hLeft = Harness()
        hLeft.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(),
        )
        hLeft.stateMachine.onEdgeTouchMove(10f + dp(24f), 1200f, 1020L)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, hLeft.stateMachine.phase)
        val contLeftVp = hLeft.viewportHistory.last()
        assertFalse(contLeftVp.isLatchedInteractive)
        assertEquals(dp(12f), contLeftVp.capsuleLeftPx, 0.5f)
        assertEquals(dp(88f), contLeftVp.capsuleRightPx, 0.5f)
        assertEquals(dp(76f), contLeftVp.capsuleRightPx - contLeftVp.capsuleLeftPx, 0.5f)

        hLeft.stateMachine.onEdgeTouchUp(dp(200f), 1200f, 1040L)
        assertTrue(hLeft.stateMachine.isLatchedInteractive)
        val latchedLeftVp = hLeft.viewportHistory.last()
        assertTrue(latchedLeftVp.isLatchedInteractive)
        assertEquals(dp(12f), latchedLeftVp.capsuleLeftPx, 0.5f)
        assertEquals(dp(228f), latchedLeftVp.capsuleRightPx, 0.5f)
        assertEquals(dp(216f), latchedLeftVp.capsuleRightPx - latchedLeftVp.capsuleLeftPx, 0.5f)
        assertEquals(contLeftVp.scrollOffsetPx, latchedLeftVp.scrollOffsetPx, 0.001f)
        assertEquals(contLeftVp.mruAnchorItemIndex, latchedLeftVp.mruAnchorItemIndex)
        assertEquals(contLeftVp.capsuleTopPx, latchedLeftVp.capsuleTopPx, 0.001f)
        assertEquals(contLeftVp.capsuleBottomPx, latchedLeftVp.capsuleBottomPx, 0.001f)

        val leftMetrics = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, items, 1200f, false, pixel9Screen, pixel9Density,
            mruAnchorItemIndex = latchedLeftVp.mruAnchorItemIndex, isLatched = true,
        )
        assertTrue(leftMetrics.isLatched)
        assertEquals(dp(216f), leftMetrics.capsuleRightPx - leftMetrics.capsuleLeftPx, 0.5f)

        // Full-row hit testing in the expanded text column (x = 180 dp)
        val leftTextColX = dp(180f)
        // (a) Tap pinned slot 1 in Section A at x = 180 dp -> commits com.app.item1
        val pinnedRow1Y = leftMetrics.pinnedHeaderTopPx + leftMetrics.pinnedSlotHeightPx * 1.5f
        assertTrue(hLeft.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, leftTextColX, pinnedRow1Y, 1100L))
        assertTrue(hLeft.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, leftTextColX, pinnedRow1Y, 1120L))
        assertEquals(listOf("com.app.item1"), hLeft.launchedApps)
        assertEquals(SwitcherGesturePhase.IDLE, hLeft.stateMachine.phase)

        // (b) Open via OPEN_SLIDEBAR -> immediately latched at 216 dp; drag & fling in text column, then tap MRU row, then Home, then DismissOutside
        hLeft.launchedApps.clear()
        val openBarCfg = SwitcherConfig(swipeDownAction = SlideVerticalAction.OPEN_SLIDEBAR, quickFlipEnabled = false)
        hLeft.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(), openBarCfg,
        )
        hLeft.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 2020L)
        hLeft.stateMachine.onEdgeTouchMove(dp(120f), pixel9Screen.bottom * 0.88f, 2040L)
        hLeft.stateMachine.onEdgeTouchUp(dp(120f), pixel9Screen.bottom * 0.88f, 2060L)
        assertTrue(hLeft.stateMachine.isLatchedInteractive)
        val openBarVp = hLeft.viewportHistory.last()
        assertEquals(dp(12f), openBarVp.capsuleLeftPx, 0.5f)
        assertEquals(dp(228f), openBarVp.capsuleRightPx, 0.5f)

        val mruMidY = (leftMetrics.mruViewportTopPx + leftMetrics.mruViewportBottomPx) * 0.5f
        assertTrue(hLeft.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, leftTextColX, mruMidY, 2100L))
        hLeft.clock.nowMs = 2115L
        hLeft.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, leftTextColX, mruMidY - dp(90f), 2115L)
        val afterDragScroll = hLeft.viewportHistory.last().scrollOffsetPx
        assertTrue(afterDragScroll > openBarVp.scrollOffsetPx)
        hLeft.clock.nowMs = 2130L
        hLeft.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, leftTextColX, mruMidY - dp(90f), 2130L)
        hLeft.clock.nowMs = 2250L
        hLeft.frames.stepFrames(15, stepNanos = 16_000_000L)
        assertTrue(hLeft.viewportHistory.last().scrollOffsetPx > afterDragScroll)

        // Tap MRU slot at x = 180 dp -> launches that app
        assertTrue(hLeft.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, leftTextColX, mruMidY, 2400L))
        assertTrue(hLeft.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, leftTextColX, mruMidY, 2420L))
        assertEquals(1, hLeft.launchedApps.size)
        assertEquals(SwitcherGesturePhase.IDLE, hLeft.stateMachine.phase)

        // Re-open latched and tap Home footer at x = 180 dp -> executes HOME
        hLeft.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 3000L, pixel9Screen, pixel9Density, snap, emptySet(), SwitcherConfig(),
        )
        hLeft.stateMachine.onEdgeTouchMove(10f + dp(20f), 1200f, 3020L)
        hLeft.stateMachine.onEdgeTouchUp(10f + dp(20f), 1200f, 3040L)
        val homeY = leftMetrics.homeFooterTopPx + dp(20f)
        assertTrue(hLeft.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, leftTextColX, homeY, 3100L))
        assertTrue(hLeft.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, leftTextColX, homeY, 3120L))
        assertEquals(listOf(SystemGlobalAction.HOME), hLeft.globalActions)

        // Re-open latched and tap outside 228 dp (x = 235 dp) -> DismissOutside
        hLeft.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 4000L, pixel9Screen, pixel9Density, snap, emptySet(), SwitcherConfig(),
        )
        hLeft.stateMachine.onEdgeTouchMove(10f + dp(20f), 1200f, 4020L)
        hLeft.stateMachine.onEdgeTouchUp(10f + dp(20f), 1200f, 4040L)
        assertTrue(hLeft.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, dp(235f), mruMidY, 4100L))
        assertEquals(SwitcherGesturePhase.IDLE, hLeft.stateMachine.phase)

        // 2. RIGHT edge: continuous 76 dp (width - 88 .. width - 12), latched 216 dp (width - 228 .. width - 12) + text-column hit-testing
        val hRight = Harness()
        val rightEdgeX = pixel9Screen.right - 10f
        hRight.stateMachine.onEdgeTouchDown(
            EdgeSide.RIGHT, EdgeRole.SLIDEBAR, rightEdgeX, 1200f, 5000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(),
        )
        hRight.stateMachine.onEdgeTouchMove(rightEdgeX - dp(24f), 1200f, 5020L)
        val contRightVp = hRight.viewportHistory.last()
        assertFalse(contRightVp.isLatchedInteractive)
        assertEquals(pixel9Screen.width - dp(88f), contRightVp.capsuleLeftPx, 0.5f)
        assertEquals(pixel9Screen.width - dp(12f), contRightVp.capsuleRightPx, 0.5f)

        hRight.stateMachine.onEdgeTouchUp(rightEdgeX - dp(200f), 1200f, 5040L)
        assertTrue(hRight.stateMachine.isLatchedInteractive)
        val latchedRightVp = hRight.viewportHistory.last()
        assertEquals(pixel9Screen.width - dp(228f), latchedRightVp.capsuleLeftPx, 0.5f)
        assertEquals(pixel9Screen.width - dp(12f), latchedRightVp.capsuleRightPx, 0.5f)
        assertEquals(dp(216f), latchedRightVp.capsuleRightPx - latchedRightVp.capsuleLeftPx, 0.5f)

        val rightTextColX = pixel9Screen.width - dp(180f)
        assertTrue(hRight.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, rightTextColX, pinnedRow1Y, 5100L))
        assertTrue(hRight.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, rightTextColX, pinnedRow1Y, 5120L))
        assertEquals(listOf("com.app.item1"), hRight.launchedApps)

        // Tap outside on RIGHT (width - 235 dp < width - 228 dp) -> DismissOutside
        hRight.stateMachine.onEdgeTouchDown(
            EdgeSide.RIGHT, EdgeRole.SLIDEBAR, rightEdgeX, 1200f, 6000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(),
        )
        hRight.stateMachine.onEdgeTouchMove(rightEdgeX - dp(24f), 1200f, 6020L)
        hRight.stateMachine.onEdgeTouchUp(rightEdgeX - dp(24f), 1200f, 6040L)
        assertTrue(
            hRight.stateMachine.onLatchedOverlayTouch(
                OverlayTouchListener.ACTION_DOWN, pixel9Screen.width - dp(235f), mruMidY, 6100L,
            ),
        )
        assertEquals(SwitcherGesturePhase.IDLE, hRight.stateMachine.phase)
    }

    @Test
    fun latchedSlidebarNarrowScreenClampsExpandedWidthSafelyAndHandlesUninstallWithoutOob() {
        val narrowScreen = ScreenRect(0, 0, dp(180f).toInt(), 1600)
        val expectedClampedW = narrowScreen.width.toFloat() - dp(24f) // 156 dp (>= 76 dp, <= 216 dp)
        val items25 = sampleItems(25, pinnedCount = 3)

        for (edge in listOf(EdgeSide.LEFT, EdgeSide.RIGHT)) {
            val unlatchedM = SlidebarGeometryMath.computeMetrics(
                edge = edge, items = items25, anchorY = 800f, bottomUpOrder = false,
                screenBounds = narrowScreen, density = pixel9Density, mruAnchorItemIndex = 5, isLatched = false,
            )
            assertFalse(unlatchedM.isLatched)
            assertEquals(dp(76f), unlatchedM.capsuleRightPx - unlatchedM.capsuleLeftPx, 0.5f)

            val latchedM = SlidebarGeometryMath.computeMetrics(
                edge = edge, items = items25, anchorY = 800f, bottomUpOrder = false,
                screenBounds = narrowScreen, density = pixel9Density, mruAnchorItemIndex = 5, isLatched = true,
            )
            assertTrue(latchedM.isLatched)
            assertEquals(expectedClampedW, latchedM.capsuleRightPx - latchedM.capsuleLeftPx, 0.5f)
            assertEquals(dp(12f), latchedM.capsuleLeftPx, 0.5f)
            assertEquals(narrowScreen.width - dp(12f), latchedM.capsuleRightPx, 0.5f)
        }

        // End-to-end latched narrow-screen live uninstall preserving isLatchedInteractive, clamped 156 dp width, and valid bounds
        val h = Harness()
        val snap25 = mruSnapshot(items25, foreground = "com.app.item0", quickSwitchTarget = items25[5])
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.RIGHT, EdgeRole.SLIDEBAR, narrowScreen.right - 10f, 800f, 1000L,
            narrowScreen, pixel9Density, snap25, emptySet(), SwitcherConfig(),
        )
        h.stateMachine.onEdgeTouchMove(narrowScreen.right - dp(24f), 800f, 1020L)
        h.stateMachine.onEdgeTouchUp(narrowScreen.right - dp(24f), 800f, 1040L)

        assertTrue(h.stateMachine.isLatchedInteractive)
        val latchedVp = h.viewportHistory.last()
        assertTrue(latchedVp.isLatchedInteractive)
        assertEquals(dp(12f), latchedVp.capsuleLeftPx, 0.5f)
        assertEquals(narrowScreen.width - dp(12f), latchedVp.capsuleRightPx, 0.5f)
        assertEquals(expectedClampedW, latchedVp.capsuleRightPx - latchedVp.capsuleLeftPx, 0.5f)

        // Uninstall anchored/selected item -> 24 items
        val selectedPkg = items25[h.stateMachine.selectedIndex.coerceIn(0, items25.lastIndex)].packageName
        val remaining24 = items25.filterNot { it.packageName == selectedPkg }
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(remaining24, foreground = "com.app.item0"))
        val vp24 = h.viewportHistory.last()
        assertTrue(h.stateMachine.isLatchedInteractive)
        assertTrue(vp24.isLatchedInteractive)
        assertEquals(expectedClampedW, vp24.capsuleRightPx - vp24.capsuleLeftPx, 0.5f)
        assertTrue(h.stateMachine.selectedIndex in remaining24.indices)
        assertTrue(vp24.scrollOffsetPx in 0f..vp24.maxScrollPx)

        // Shrink to 1 item -> clamped width preserved, 0 scroll, valid index
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(sampleItems(1), foreground = "com.app.item0"))
        val vp1 = h.viewportHistory.last()
        assertTrue(h.stateMachine.isLatchedInteractive)
        assertTrue(vp1.isLatchedInteractive)
        assertEquals(expectedClampedW, vp1.capsuleRightPx - vp1.capsuleLeftPx, 0.5f)
        assertEquals(0, h.stateMachine.selectedIndex)
        assertEquals(0f, vp1.scrollOffsetPx, 0.001f)

        // Shrink to 0 items -> clamped width preserved, selectedIndex == -1, 0 OOB
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(emptyList(), foreground = null, quickSwitchTarget = null))
        val vp0 = h.viewportHistory.last()
        assertTrue(h.stateMachine.isLatchedInteractive)
        assertTrue(vp0.isLatchedInteractive)
        assertEquals(expectedClampedW, vp0.capsuleRightPx - vp0.capsuleLeftPx, 0.5f)
        assertEquals(-1, h.stateMachine.selectedIndex)
        assertEquals(0f, vp0.scrollOffsetPx, 0.001f)

        // Outside tap in narrow margin (x = 4 dp < 12 dp) dismisses cleanly
        assertTrue(h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, dp(4f), 800f, 1200L))
        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)
    }

    @Test
    fun switcherConfigExtensionsDefaultsValidationAndCodecRoundTrip() {
        val defaultCfg = SwitcherConfig()
        assertEquals(SlideVisualPreset.MATERIAL_YOU_TONAL, defaultCfg.slidePreset)
        assertEquals(SlideVerticalAction.CANCEL, defaultCfg.swipeUpAction)
        assertEquals(SlideVerticalAction.HOME, defaultCfg.swipeDownAction)
        assertEquals(1.0f, defaultCfg.overlayOpacity, 0.0001f)
        assertEquals(320L, defaultCfg.slidebarDwellMs)
        assertTrue(defaultCfg.dynamicAppAccentEnabled)
        assertTrue(defaultCfg.slidebarTransitionAnimationEnabled)
        assertTrue(defaultCfg.slidebarHomeButtonEnabled)
        assertTrue(defaultCfg.thumbAnchorEnabled)
        assertEquals(96f, defaultCfg.swipeUpThresholdDp, 0.0001f)
        assertEquals(AppLaunchTransitionMode.SYSTEM_DEFAULT, defaultCfg.appLaunchTransitionMode)

        assertThrowsIllegalArgument("overlayOpacity < 0.40") { SwitcherConfig(overlayOpacity = 0.39f) }
        assertThrowsIllegalArgument("overlayOpacity > 1.0") { SwitcherConfig(overlayOpacity = 1.01f) }
        assertThrowsIllegalArgument("overlayOpacity NaN") { SwitcherConfig(overlayOpacity = Float.NaN) }
        assertThrowsIllegalArgument("slidebarDwellMs < 180") { SwitcherConfig(slidebarDwellMs = 179L) }
        assertThrowsIllegalArgument("slidebarDwellMs > 800") { SwitcherConfig(slidebarDwellMs = 801L) }
        assertThrowsIllegalArgument("swipeUpThresholdDp < 64") { SwitcherConfig(swipeUpThresholdDp = 63.9f) }
        assertThrowsIllegalArgument("swipeUpThresholdDp > 160") { SwitcherConfig(swipeUpThresholdDp = 160.1f) }
        assertThrowsIllegalArgument("swipeUpThresholdDp NaN") { SwitcherConfig(swipeUpThresholdDp = Float.NaN) }

        val custom = SwitcherConfig(
            slidePreset = SlideVisualPreset.PURE_ICON,
            swipeDownAction = SlideVerticalAction.LOCK_SCREEN,
            swipeUpAction = SlideVerticalAction.RECENTS,
            liveSwitchingEnabled = true,
            bottomUpOrder = true,
            quickFlipEnabled = false,
            overlayOpacity = 0.65f,
            slidebarDwellMs = 540L,
            dynamicAppAccentEnabled = false,
            slidebarTransitionAnimationEnabled = false,
            slidebarHomeButtonEnabled = false,
            thumbAnchorEnabled = false,
            swipeUpThresholdDp = 132f,
            appLaunchTransitionMode = AppLaunchTransitionMode.INSTANT_NONE,
        )
        val encoded = emptyPreferences().toMutablePreferences()
        SwitcherPreferencesCodec.writeConfig(encoded, custom)
        assertEquals(custom, SwitcherPreferencesCodec.decodeConfig(encoded))

        // Backwards-compatible DataStore migration: retired custom presets ("FADE", "SLIDE_HORIZONTAL", "ZOOM_REVEAL")
        // plus whitespace-padded INSTANT_NONE and unknown/blank values decode safely preserving all other fields
        val migrationTokens = listOf(
            "FADE" to AppLaunchTransitionMode.SYSTEM_DEFAULT,
            "SLIDE_HORIZONTAL" to AppLaunchTransitionMode.SYSTEM_DEFAULT,
            "ZOOM_REVEAL" to AppLaunchTransitionMode.SYSTEM_DEFAULT,
            "  INSTANT_NONE  " to AppLaunchTransitionMode.INSTANT_NONE,
            "" to AppLaunchTransitionMode.SYSTEM_DEFAULT,
            "UNKNOWN_MODE" to AppLaunchTransitionMode.SYSTEM_DEFAULT,
        )
        for ((rawToken, expectedMode) in migrationTokens) {
            val prefsForMigration = emptyPreferences().toMutablePreferences()
            SwitcherPreferencesCodec.writeConfig(prefsForMigration, custom)
            prefsForMigration[SwitcherPreferencesCodec.KEY_APP_LAUNCH_TRANSITION_MODE] = rawToken
            val migrated = SwitcherPreferencesCodec.decodeConfig(prefsForMigration)
            assertEquals("token='$rawToken'", expectedMode, migrated.appLaunchTransitionMode)
            assertEquals(custom.copy(appLaunchTransitionMode = expectedMode), migrated)
        }

        // Counterexample: corrupt DataStore values fall back cleanly preserving CANCEL/HOME/96dp/SYSTEM_DEFAULT
        val corrupt = mutablePreferencesOf(
            SwitcherPreferencesCodec.KEY_SLIDE_PRESET to "UNKNOWN_PRESET",
            SwitcherPreferencesCodec.KEY_SWIPE_UP_ACTION to "BAD_UP",
            SwitcherPreferencesCodec.KEY_SWIPE_DOWN_ACTION to "BAD_DOWN",
            SwitcherPreferencesCodec.KEY_OVERLAY_OPACITY to Float.NaN,
            SwitcherPreferencesCodec.KEY_SLIDEBAR_DWELL_MS to 9999L,
            SwitcherPreferencesCodec.KEY_SWIPE_UP_THRESHOLD_DP to 20f,
            SwitcherPreferencesCodec.KEY_APP_LAUNCH_TRANSITION_MODE to "INVALID_TRANSITION",
        )
        val decoded = SwitcherPreferencesCodec.decodeConfig(corrupt)
        assertEquals(SlideVisualPreset.MATERIAL_YOU_TONAL, decoded.slidePreset)
        assertEquals(SlideVerticalAction.CANCEL, decoded.swipeUpAction)
        assertEquals(SlideVerticalAction.HOME, decoded.swipeDownAction)
        assertEquals(SwitcherConfig.DEFAULT_OVERLAY_OPACITY, decoded.overlayOpacity, 0.0001f)
        assertEquals(SwitcherConfig.MAX_SLIDEBAR_DWELL_MS, decoded.slidebarDwellMs)
        assertEquals(SwitcherConfig.MIN_SWIPE_UP_THRESHOLD_DP, decoded.swipeUpThresholdDp, 0.0001f)
        assertEquals(AppLaunchTransitionMode.SYSTEM_DEFAULT, decoded.appLaunchTransitionMode)
        assertTrue(decoded.dynamicAppAccentEnabled)
        assertTrue(decoded.slidebarTransitionAnimationEnabled)
        assertTrue(decoded.slidebarHomeButtonEnabled)
        assertTrue(decoded.thumbAnchorEnabled)

        val corruptNaNAndOverMax = mutablePreferencesOf(
            SwitcherPreferencesCodec.KEY_SWIPE_UP_THRESHOLD_DP to Float.NaN,
        )
        assertEquals(
            SwitcherConfig.DEFAULT_SWIPE_UP_THRESHOLD_DP,
            SwitcherPreferencesCodec.decodeConfig(corruptNaNAndOverMax).swipeUpThresholdDp,
            0.0001f,
        )
        val corruptHigh = mutablePreferencesOf(
            SwitcherPreferencesCodec.KEY_SWIPE_UP_THRESHOLD_DP to 500f,
        )
        assertEquals(
            SwitcherConfig.MAX_SWIPE_UP_THRESHOLD_DP,
            SwitcherPreferencesCodec.decodeConfig(corruptHigh).swipeUpThresholdDp,
            0.0001f,
        )
    }

    @Test
    fun customSlidebarDwellHomeButtonDisabledAndThumbAnchorDisabledPreserveGeometryAndLiveness() {
        val items = sampleItems(6, pinnedCount = 1)
        val snap = mruSnapshot(items)

        // 1. slidebarDwellMs = 200 ms completes promptly without hanging
        val fastHarness = Harness()
        fastHarness.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(slidebarDwellMs = 200L),
        )
        fastHarness.advanceTo(1090L)
        fastHarness.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 1090L)
        fastHarness.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 1110L)
        fastHarness.advanceTo(1110L + 200L)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, fastHarness.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDEBAR, fastHarness.renderer.currentState.mode)
        fastHarness.stateMachine.onEdgeTouchCancel()

        // 2. slidebarDwellMs = 600 ms stays in EDGE_DWELL at +350 ms and wakes cleanly at +600 ms
        val slowHarness = Harness()
        slowHarness.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(slidebarDwellMs = 600L),
        )
        slowHarness.advanceTo(2090L)
        slowHarness.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 2090L)
        slowHarness.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 2110L)
        slowHarness.advanceTo(2110L + 350L)
        assertEquals(SwitcherGesturePhase.EDGE_DWELL, slowHarness.stateMachine.phase)
        slowHarness.advanceTo(2110L + 600L)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, slowHarness.stateMachine.phase)
        slowHarness.stateMachine.onEdgeTouchCancel()

        // 3. slidebarHomeButtonEnabled = false hides Home footer & blocks Home hit-test while keeping app launch & centering
        val noHomeMetrics = SlidebarGeometryMath.computeMetrics(
            edge = EdgeSide.LEFT,
            items = items,
            anchorY = 400f,
            bottomUpOrder = false,
            screenBounds = pixel9Screen,
            density = pixel9Density,
            mruAnchorItemIndex = 1,
            showHomeFooter = false,
            thumbAnchorEnabled = true,
        )
        assertEquals(0f, noHomeMetrics.homeFooterHeightPx, 0.001f)
        assertEquals(
            (pixel9Screen.top + pixel9Screen.bottom) * 0.5f,
            (noHomeMetrics.capsuleTopPx + noHomeMetrics.capsuleBottomPx) * 0.5f,
            1f,
        )

        val noHomeHarness = Harness()
        val coordRenderer = NoOpSwitcherRenderer()
        val noHomeCoord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = coordRenderer,
            actionCoordinator = noHomeHarness.actionCoordinator,
            triggerRuntimeHub = noHomeHarness.triggerHub,
            switcherRuntimeHub = noHomeHarness.switcherHub,
            clock = noHomeHarness.clock,
            timerScheduler = noHomeHarness.timers,
            frameClockDriver = noHomeHarness.frames,
            hapticPerformer = { cue -> noHomeHarness.haptics += cue },
            scrollerPort = noHomeHarness.scroller,
            onDelegatedBack = { true },
            mruSnapshotProvider = { snap },
            homePackagesProvider = { emptySet() },
        )
        val noHomeCfg = SwitcherConfig(slidebarHomeButtonEnabled = false)
        noHomeHarness.switcherHub.publishConfig(noHomeCfg)
        noHomeCoord.onSwitcherConfigUpdated(noHomeCfg)
        val strip = ScreenRect(0, 500, 53, 1600)
        assertTrue(
            noHomeCoord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_DOWN,
                10f, 1200f, 3000L, strip, emptyList(), pixel9Screen, pixel9Density,
            ),
        )
        noHomeCoord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_MOVE,
            10f + dp(20f), 1200f, 3020L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        noHomeCoord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_UP,
            10f + dp(20f), 1200f, 3040L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        assertTrue(coordRenderer.isOverlayInteractive)
        val vp = coordRenderer.lastViewportState
        val listener = coordRenderer.overlayTouchListener!!
        val capsuleX = (vp.capsuleLeftPx + vp.capsuleRightPx) * 0.5f
        val bottomSlotY = vp.capsuleBottomPx - dp(12f)
        assertTrue(listener.onOverlayTouch(OverlayTouchListener.ACTION_DOWN, capsuleX, bottomSlotY, 3100L))
        assertTrue(listener.onOverlayTouch(OverlayTouchListener.ACTION_UP, capsuleX, bottomSlotY, 3120L))
        // Must NOT trigger SystemGlobalAction.HOME when Home button is disabled; launches bottom slot cleanly!
        assertTrue(noHomeHarness.globalActions.isEmpty())
        assertEquals(1, noHomeHarness.launchedApps.size)

        // 4. thumbAnchorEnabled = false keeps capsule vertically centered without midPos circular rotation
        val unanchoredLinear = SlidebarGeometryMath.computeMetrics(
            edge = EdgeSide.RIGHT,
            items = items,
            anchorY = 200f,
            bottomUpOrder = false,
            screenBounds = pixel9Screen,
            density = pixel9Density,
            mruAnchorItemIndex = 2,
            showHomeFooter = true,
            thumbAnchorEnabled = false,
        )
        assertEquals(
            (pixel9Screen.top + pixel9Screen.bottom) * 0.5f,
            (unanchoredLinear.capsuleTopPx + unanchoredLinear.capsuleBottomPx) * 0.5f,
            1f,
        )
        assertEquals(listOf(1, 2, 3, 4, 5), unanchoredLinear.rotatedMruItemIndices.toList())
        assertEquals(1, unanchoredLinear.midMruDisplayPos)

        val unanchoredBottomUp = SlidebarGeometryMath.computeMetrics(
            edge = EdgeSide.RIGHT,
            items = items,
            anchorY = 200f,
            bottomUpOrder = true,
            screenBounds = pixel9Screen,
            density = pixel9Density,
            mruAnchorItemIndex = 2,
            showHomeFooter = true,
            thumbAnchorEnabled = false,
        )
        assertEquals(listOf(5, 4, 3, 2, 1), unanchoredBottomUp.rotatedMruItemIndices.toList())
        assertEquals(3, unanchoredBottomUp.midMruDisplayPos)
    }

    @Test
    fun reconcileItemsForLiveForegroundHandlesAllFourDirectionsAndHardenedInitialSelection() {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.teslacoilsw.launcher"
        val homePkgs = setOf(homePkg)
        val app0 = item("com.app.zero", "Zero")
        val app1 = item("com.app.one", "One")
        val app2 = item("com.app.two", "Two")
        val pinnedApp = item("com.app.pinned", "Pinned", pinned = true)
        val pair = item("com.app.zero", "Pair", pinned = true, secondaryPkg = "com.app.other")

        var liveFg: String? = null
        val hClock = FakeClock(1000L)
        val hTimers = FakeTimerScheduler()
        val launched = mutableListOf<String>()
        val sm = SwitcherStateMachine(
            clock = hClock,
            timerScheduler = hTimers,
            frameClockDriver = FakeFrameClockDriver(),
            hapticPerformer = {},
            scrollerPort = DeterministicInertialScroller(hClock),
            ownPackageName = ownPkg,
            liveForegroundPackageProvider = { liveFg },
            onCommitAction = { act ->
                when (act) {
                    is SwitcherCommitAction.LaunchItem -> launched += act.item.packageName
                    is SwitcherCommitAction.QuickFlip -> launched += act.targetItem.packageName
                    else -> Unit
                }
            },
        )

        // Direction 1: App_0 -> App_1 race (snapshot had App_0 as newest + demoted, live switched to App_1)
        val snapFromApp0 = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = app0.packageName,
            mruHistory = listOf(
                com.switchr.app.mru.MruEntry(app0.packageName, lastActiveEpochMs = 300L),
                com.switchr.app.mru.MruEntry(app1.packageName, lastActiveEpochMs = 200L),
                com.switchr.app.mru.MruEntry(app2.packageName, lastActiveEpochMs = 100L),
            ),
            quickSwitchTarget = app1,
            leftSwitcherItems = listOf(app1, app2, app0),
        )
        liveFg = app1.packageName
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density,
            snapFromApp0, homePkgs, SwitcherConfig(quickFlipEnabled = false),
        )
        assertEquals(listOf(app0.packageName, app2.packageName, app1.packageName), sm.gestureItems.map { it.packageName })
        assertEquals(0, sm.selectedIndex)
        sm.onEdgeTouchCancel()

        // Direction 2: App_0 -> Home race (snapshot demoted App_0, live is NovaLauncher -> App_0 restored first!)
        liveFg = homePkg
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1500L, pixel9Screen, pixel9Density,
            snapFromApp0, homePkgs, SwitcherConfig(quickFlipEnabled = false),
        )
        assertEquals(listOf(app0.packageName, app1.packageName, app2.packageName), sm.gestureItems.map { it.packageName })
        assertEquals(0, sm.selectedIndex)
        sm.onEdgeTouchCancel()

        // Direction 3: Home -> App_0 race (snapshot still on Home with [App_0, App_1, App_2], live is App_0 -> App_0 demoted to end!)
        val snapFromHome = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = homePkg,
            mruHistory = listOf(
                com.switchr.app.mru.MruEntry(app0.packageName, lastActiveEpochMs = 300L),
                com.switchr.app.mru.MruEntry(app1.packageName, lastActiveEpochMs = 200L),
                com.switchr.app.mru.MruEntry(app2.packageName, lastActiveEpochMs = 100L),
            ),
            quickSwitchTarget = app0,
            leftSwitcherItems = listOf(app0, app1, app2),
        )
        liveFg = app0.packageName
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density,
            snapFromHome, homePkgs, SwitcherConfig(quickFlipEnabled = false),
        )
        assertEquals(listOf(app1.packageName, app2.packageName, app0.packageName), sm.gestureItems.map { it.packageName })
        assertEquals(0, sm.selectedIndex)
        sm.onEdgeTouchMove(dp(140f), 1200f, 2020L)
        sm.onEdgeTouchUp(dp(140f), 1200f, 2040L)
        assertEquals(listOf(app1.packageName), launched)

        // Direction 4: PinnedApp -> App_1 race (snapshot has PinnedApp as newest MRU & fg -> PinnedApp stays intact in Section A!)
        val snapFromPinned = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = pinnedApp.packageName,
            mruHistory = listOf(
                com.switchr.app.mru.MruEntry(pinnedApp.packageName, lastActiveEpochMs = 300L),
                com.switchr.app.mru.MruEntry(app2.packageName, lastActiveEpochMs = 200L),
                com.switchr.app.mru.MruEntry(app1.packageName, lastActiveEpochMs = 100L),
            ),
            quickSwitchTarget = app2,
            leftSwitcherItems = listOf(pinnedApp, app2, app1),
        )
        liveFg = app1.packageName
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2500L, pixel9Screen, pixel9Density,
            snapFromPinned, homePkgs, SwitcherConfig(quickFlipEnabled = false),
        )
        assertEquals(listOf(pinnedApp.packageName, app2.packageName, app1.packageName), sm.gestureItems.map { it.packageName })
        assertTrue(sm.gestureItems[0].isPinned)
        assertFalse(sm.gestureItems[1].isPinned)
        sm.onEdgeTouchCancel()

        // Hardened resolveInitialSelectedIndex counterexample: stale quickSwitchTarget == activeFg skips activeFg;
        // AppPair sharing primary package stays eligible when no non-matching single item exists first.
        val selSkipped = SwitcherStateMachine.resolveInitialSelectedIndex(
            items = listOf(app0, app1),
            originForegroundPackage = app0.packageName,
            quickSwitchTarget = app0,
            originIsHome = false,
        )
        assertEquals(1, selSkipped)

        val selPairEligible = SwitcherStateMachine.resolveInitialSelectedIndex(
            items = listOf(pair, app0),
            originForegroundPackage = app0.packageName,
            quickSwitchTarget = app0,
            originIsHome = false,
        )
        assertEquals(0, selPairEligible)
    }

    @Test
    fun scaleCustomizationConfigValidatesRoundTripsClampsAndSafelyBoundsSlideAndSlidebarGeometry() {
        // 1. Range + non-finite validation counterexamples for all 7 scale fields
        val badConfigs = listOf(
            "slideCardScale low" to { SwitcherConfig(slideCardScale = 0.69f) },
            "slideCardScale high" to { SwitcherConfig(slideCardScale = 1.41f) },
            "slideCardScale NaN" to { SwitcherConfig(slideCardScale = Float.NaN) },
            "slideIconScale Inf" to { SwitcherConfig(slideIconScale = Float.POSITIVE_INFINITY) },
            "slideTextScale low" to { SwitcherConfig(slideTextScale = 0.74f) },
            "slidebarWidthScale high" to { SwitcherConfig(slidebarWidthScale = 1.41f) },
            "slidebarMaxHeightFraction high" to { SwitcherConfig(slidebarMaxHeightFraction = 0.93f) },
            "slidebarMaxHeightFraction low" to { SwitcherConfig(slidebarMaxHeightFraction = 0.44f) },
            "slidebarItemScale low" to { SwitcherConfig(slidebarItemScale = 0.74f) },
            "slidebarTextScale -Inf" to { SwitcherConfig(slidebarTextScale = Float.NEGATIVE_INFINITY) },
        )
        for ((name, builder) in badConfigs) {
            assertThrowsIllegalArgument(name) {
                builder()
                Unit
            }
        }

        // 2. DataStore codec round-trip & defensive clamping
        val prefs = mutablePreferencesOf()
        val custom = SwitcherConfig(
            slideCardScale = 1.35f,
            slideIconScale = 0.80f,
            slideTextScale = 1.25f,
            slidebarWidthScale = 1.30f,
            slidebarMaxHeightFraction = 0.92f,
            slidebarItemScale = 1.25f,
            slidebarTextScale = 1.15f,
        )
        SwitcherPreferencesCodec.writeConfig(prefs, custom)
        assertEquals(custom, SwitcherPreferencesCodec.decodeConfig(prefs))

        val corrupt = mutablePreferencesOf(
            SwitcherPreferencesCodec.KEY_SLIDE_CARD_SCALE to 99f,
            SwitcherPreferencesCodec.KEY_SLIDE_ICON_SCALE to 0.01f,
            SwitcherPreferencesCodec.KEY_SLIDE_TEXT_SCALE to Float.NaN,
            SwitcherPreferencesCodec.KEY_SLIDEBAR_WIDTH_SCALE to 5f,
            SwitcherPreferencesCodec.KEY_SLIDEBAR_MAX_HEIGHT_FRACTION to 2f,
            SwitcherPreferencesCodec.KEY_SLIDEBAR_ITEM_SCALE to 0.1f,
            SwitcherPreferencesCodec.KEY_SLIDEBAR_TEXT_SCALE to Float.POSITIVE_INFINITY,
        )
        val clamped = SwitcherPreferencesCodec.decodeConfig(corrupt)
        assertEquals(SwitcherConfig.MAX_SLIDE_CARD_SCALE, clamped.slideCardScale, 0.0001f)
        assertEquals(SwitcherConfig.MIN_SLIDE_ICON_SCALE, clamped.slideIconScale, 0.0001f)
        assertEquals(SwitcherConfig.DEFAULT_SLIDE_TEXT_SCALE, clamped.slideTextScale, 0.0001f)
        assertEquals(SwitcherConfig.MAX_SLIDEBAR_WIDTH_SCALE, clamped.slidebarWidthScale, 0.0001f)
        assertEquals(SwitcherConfig.MAX_SLIDEBAR_MAX_HEIGHT_FRACTION, clamped.slidebarMaxHeightFraction, 0.0001f)
        assertEquals(SwitcherConfig.MIN_SLIDEBAR_ITEM_SCALE, clamped.slidebarItemScale, 0.0001f)
        assertEquals(SwitcherConfig.DEFAULT_SLIDEBAR_TEXT_SCALE, clamped.slidebarTextScale, 0.0001f)

        // 3. SlideCardGeometryMath scaling & narrow-screen (180 dp / 40 dp) safety at max cardScale = 1.40f
        val largeBounds = SlideCardGeometryMath.computeBounds(0f, 1200f, pixel9Screen, pixel9Density, cardScale = 1.40f)
        val largeZones = SlideCardGeometryMath.computeHorizontalZones(pixel9Screen, pixel9Density, cardScale = 1.40f)
        assertEquals(dp(160f * 1.40f), largeBounds.rightPx - largeBounds.leftPx, 0.5f)
        assertEquals(dp(196f * 1.40f), largeBounds.bottomPx - largeBounds.topPx, 0.5f)
        assertEquals((largeBounds.leftPx + largeBounds.rightPx) * 0.5f, largeZones.originLimitInwardPx, 0.5f)

        for (wDp in listOf(180f, 40f)) {
            val tiny = ScreenRect(0, 0, dp(wDp).toInt(), 1200)
            val nz = SlideCardGeometryMath.computeHorizontalZones(tiny, pixel9Density, cardScale = 1.40f)
            assertTrue(nz.originLimitInwardPx < nz.originDetachPx)
            assertTrue(nz.originDetachPx < nz.closeRampStartPx)
            assertTrue(nz.closeRampStartPx <= nz.closeDisarmPx)
            assertTrue(nz.closeDisarmPx < nz.oppositeLimitInwardPx)
        }

        // 4. SlidebarGeometryMath: 92% max height exceeds 600 dp, widthScale updates both states,
        //    and short split-screen viewport with itemScale = 1.35f stays bounded inside screenBounds
        val twentyItems = sampleItems(20)
        val tallMetrics = SlidebarGeometryMath.computeMetrics(
            edge = EdgeSide.LEFT,
            items = twentyItems,
            anchorY = 1200f,
            bottomUpOrder = false,
            screenBounds = pixel9Screen,
            density = pixel9Density,
            isLatched = true,
            widthScale = 1.30f,
            maxHeightFraction = 0.92f,
            itemScale = 1.20f,
        )
        assertTrue((tallMetrics.capsuleBottomPx - tallMetrics.capsuleTopPx) > dp(600f))
        assertEquals(dp(216f * 1.30f), tallMetrics.capsuleRightPx - tallMetrics.capsuleLeftPx, 0.5f)

        val clock = FakeClock(1000L)
        val scrollEngine = SlidebarScrollEngine(DeterministicInertialScroller(clock))
        scrollEngine.recomputeLayout(
            edge = EdgeSide.LEFT,
            items = twentyItems,
            anchorY = 1200f,
            bottomUpOrder = false,
            screenBounds = pixel9Screen,
            density = pixel9Density,
            resetScroll = true,
            isLatched = false,
            widthScale = 1.30f,
            maxHeightFraction = 0.92f,
            itemScale = 1.20f,
        )
        assertEquals(dp(76f * 1.30f), scrollEngine.metrics.capsuleRightPx - scrollEngine.metrics.capsuleLeftPx, 0.5f)
        scrollEngine.setLatchedInteractive(true)
        assertEquals(dp(216f * 1.30f), scrollEngine.metrics.capsuleRightPx - scrollEngine.metrics.capsuleLeftPx, 0.5f)

        // Short split-screen counterexample (height = 300 px with density = 2.625f, itemScale = 1.35f)
        val shortSplit = ScreenRect(0, 0, 1080, 300)
        val shortMetrics = SlidebarGeometryMath.computeMetrics(
            edge = EdgeSide.RIGHT,
            items = twentyItems,
            anchorY = 150f,
            bottomUpOrder = false,
            screenBounds = shortSplit,
            density = pixel9Density,
            isLatched = false,
            showHomeFooter = true,
            widthScale = 1.25f,
            maxHeightFraction = 0.92f,
            itemScale = 1.35f,
        )
        assertTrue(shortMetrics.capsuleTopPx >= shortSplit.top)
        assertTrue(shortMetrics.capsuleBottomPx <= shortSplit.bottom)
        assertTrue(shortMetrics.capsuleBottomPx - shortMetrics.capsuleTopPx <= 300f)
    }

    @Test
    fun swipeUpRelativeDeltaYHonorsCustomThreshold16DpDisarmHysteresisTopBezelClampBottomStartLivenessAndWallReanchor() {
        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val liveCfg = SwitcherConfig(
            liveSwitchingEnabled = true,
            quickFlipEnabled = false,
            swipeUpThresholdDp = 96f,
            swipeUpAction = SlideVerticalAction.CANCEL,
            swipeDownAction = SlideVerticalAction.HOME,
        )

        // 1. Happy path + 16 dp disarm hysteresis + hot config update
        val h1 = Harness()
        h1.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1800f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        h1.stateMachine.onEdgeTouchMove(dp(120f), 1800f, 1020L)
        h1.advanceTo(1130L)
        assertEquals(listOf("com.app.item1"), h1.launchedApps)

        // Up by 96 dp arms CANCEL once, cancels LIVE_SWITCH_DEBOUNCE
        h1.stateMachine.onEdgeTouchMove(dp(120f), 1800f - dp(96f), 1150L)
        assertEquals(SlideVerticalAction.CANCEL, h1.viewportHistory.last().activeVerticalActionPreview)
        assertEquals(1, h1.haptics.count { it == SwitcherHapticCue.DIRECTIONAL_ARM_TICK })
        assertFalse(h1.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        // Counterexample: drop 10 dp (-86 dp >= -80 dp disarm) stays armed with 0 re-ticks
        h1.stateMachine.onEdgeTouchMove(dp(120f), 1800f - dp(86f), 1160L)
        assertEquals(SlideVerticalAction.CANCEL, h1.viewportHistory.last().activeVerticalActionPreview)
        assertEquals(1, h1.haptics.count { it == SwitcherHapticCue.DIRECTIONAL_ARM_TICK })

        // Drop past 16 dp hysteresis (-75 dp < -80 dp) disarms to NONE & reschedules LIVE_SWITCH_DEBOUNCE
        h1.stateMachine.onEdgeTouchMove(dp(120f), 1800f - dp(75f), 1170L)
        assertEquals(SlideVerticalAction.NONE, h1.viewportHistory.last().activeVerticalActionPreview)
        assertTrue(h1.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        // Hot config update raising threshold to 64 dp wakes swipeUpArmed immediately
        h1.clock.nowMs = 1180L
        h1.stateMachine.onConfigUpdated(liveCfg.copy(swipeUpThresholdDp = 64f))
        assertEquals(SlideVerticalAction.CANCEL, h1.viewportHistory.last().activeVerticalActionPreview)
        h1.stateMachine.onEdgeTouchUp(dp(120f), 1800f - dp(75f), 1190L)
        assertEquals(listOf("com.app.item1", "com.app.item0"), h1.launchedApps)

        // 2. Critical counterexample: starting in bottom 20% (bottom - 50 dp), swiping up to arm Swipe Up,
        //    and returning down to downRawY MUST settle in NONE (launching App_1, NOT triggering HOME!),
        //    while pushing down from bottom - 50 dp still reaches HOME.
        val bottomStartY = pixel9Screen.bottom - dp(50f)
        val hBottomReturn = Harness()
        hBottomReturn.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, bottomStartY, 2000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hBottomReturn.stateMachine.onEdgeTouchMove(dp(120f), bottomStartY, 2020L)
        // Drag up well above bottomZoneTopPx (1939.2 px) and arm Swipe Up
        hBottomReturn.stateMachine.onEdgeTouchMove(dp(120f), 1850f, 2040L)
        assertEquals(SlideVerticalAction.CANCEL, hBottomReturn.viewportHistory.last().activeVerticalActionPreview)
        // Return back down to bottomStartY -> Swipe Up disarms and MUST return to NONE (NOT HOME!)
        hBottomReturn.stateMachine.onEdgeTouchMove(dp(120f), bottomStartY, 2060L)
        assertEquals(SlideVerticalAction.NONE, hBottomReturn.viewportHistory.last().activeVerticalActionPreview)
        hBottomReturn.stateMachine.onEdgeTouchUp(dp(120f), bottomStartY, 2080L)
        assertEquals(listOf("com.app.item1"), hBottomReturn.launchedApps)
        assertTrue(hBottomReturn.globalActions.isEmpty())

        // Pushing down from bottomStartY (>= 38 dp physical push) still unlocks HOME
        val hBottomDown = Harness()
        hBottomDown.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, bottomStartY, 3000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hBottomDown.stateMachine.onEdgeTouchMove(dp(120f), bottomStartY, 3020L)
        hBottomDown.stateMachine.onEdgeTouchMove(dp(120f), pixel9Screen.bottom - dp(10f), 3040L)
        assertEquals(SlideVerticalAction.HOME, hBottomDown.viewportHistory.last().activeVerticalActionPreview)
        hBottomDown.stateMachine.onEdgeTouchUp(dp(120f), pixel9Screen.bottom - dp(10f), 3060L)
        assertEquals(listOf(SystemGlobalAction.HOME), hBottomDown.globalActions)

        // 3. Top-bezel reachability clamp (downRawY = 28 dp, threshold = 140 dp -> clamped to 24 dp)
        val hClamp = Harness()
        hClamp.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, dp(28f), 4000L, pixel9Screen, pixel9Density, snap, emptySet(),
            liveCfg.copy(swipeUpThresholdDp = 140f),
        )
        hClamp.stateMachine.onEdgeTouchMove(dp(120f), dp(28f), 4020L)
        hClamp.stateMachine.onEdgeTouchMove(dp(120f), dp(28f) - dp(14f), 4040L)
        assertEquals(SlideVerticalAction.NONE, hClamp.viewportHistory.last().activeVerticalActionPreview)
        hClamp.stateMachine.onEdgeTouchMove(dp(120f), dp(28f) - dp(24f), 4060L)
        assertEquals(SlideVerticalAction.CANCEL, hClamp.viewportHistory.last().activeVerticalActionPreview)
        hClamp.stateMachine.onEdgeTouchCancel()

        // 4. Re-anchor verticalAnchorY at origin wall pin & exit: slide vertically along wall 1400f -> 900f -> detach at 900f
        val hWallReanchor = Harness()
        hWallReanchor.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1400f, 5000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hWallReanchor.stateMachine.onEdgeTouchMove(dp(120f), 1400f, 5020L)
        hWallReanchor.stateMachine.onEdgeTouchMove(dp(80f), 1400f, 5040L) // enters origin pin at 1400f
        hWallReanchor.stateMachine.onEdgeTouchMove(dp(80f), 900f, 5060L)  // moves vertically while pinned
        assertEquals(SlideVerticalAction.NONE, hWallReanchor.viewportHistory.last().activeVerticalActionPreview)
        hWallReanchor.stateMachine.onEdgeTouchMove(dp(120f), 900f, 5080L) // detaches at 900f -> re-anchors verticalAnchorY=900f
        assertEquals(SlideVerticalAction.NONE, hWallReanchor.viewportHistory.last().activeVerticalActionPreview)
        hWallReanchor.stateMachine.onEdgeTouchMove(dp(120f), 900f - dp(96f), 5100L) // relative -96 dp from 900f arms CANCEL!
        assertEquals(SlideVerticalAction.CANCEL, hWallReanchor.viewportHistory.last().activeVerticalActionPreview)
        hWallReanchor.stateMachine.onEdgeTouchCancel()
    }

    @Test
    fun altTabShuffleAdvancesStrictlyOnOriginWallDetachPreservingSelectionOnFastWallCancelAndDwell() {
        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])

        // 1. Fast pull >= 108 dp -> return to origin wall (<= 92 dp) -> release in <= 80 ms:
        //    MUST cancel cleanly with 0 SHUFFLE_LOW_TICK, 0 QuickFlip, 0 LaunchItem!
        val hFastCancel = Harness()
        hFastCancel.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = true),
        )
        hFastCancel.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 1030L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, hFastCancel.stateMachine.phase)
        assertEquals(0, hFastCancel.stateMachine.selectedIndex)

        hFastCancel.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 1055L) // Wall contact -> pendingShuffleOnDetach, index STILL 0
        assertEquals(0, hFastCancel.stateMachine.selectedIndex)
        assertEquals(0, hFastCancel.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })

        hFastCancel.stateMachine.onEdgeTouchUp(dp(70f), 1200f, 1070L) // Released <= 80 ms at origin wall
        assertEquals(SwitcherGesturePhase.IDLE, hFastCancel.stateMachine.phase)
        assertTrue(hFastCancel.quickFlips.isEmpty())
        assertTrue(hFastCancel.launchedApps.isEmpty())
        assertTrue(hFastCancel.commits.isEmpty())
        assertEquals(0, hFastCancel.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })

        // 2. Pull >= 108 dp (App_1), hit origin wall -> index stays 0 -> dwell 320 ms opens Slidebar anchored on App_1 (index 0)
        val hDwell = Harness()
        hDwell.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        hDwell.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 2020L)
        hDwell.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 2040L)
        assertEquals(0, hDwell.stateMachine.selectedIndex)
        hDwell.advanceTo(2040L + SwitcherStateMachine.DWELL_START_MS)
        assertEquals(SwitcherGesturePhase.EDGE_DWELL, hDwell.stateMachine.phase)
        assertEquals(0, hDwell.stateMachine.selectedIndex)
        hDwell.advanceTo(2040L + SwitcherStateMachine.DWELL_COMPLETE_MS)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, hDwell.stateMachine.phase)
        assertEquals(0, hDwell.stateMachine.selectedIndex)
        assertEquals(0, hDwell.viewportHistory.last().mruAnchorItemIndex)
        hDwell.stateMachine.onEdgeTouchCancel()

        // 3. Detach shuffle + 92..108 dp anti-jitter + empty list 0-division safety
        val hDetach = Harness()
        val liveCfg = SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = false)
        hDetach.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 3000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hDetach.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 3020L)
        hDetach.stateMachine.onEdgeTouchMove(dp(85f), 1200f, 3040L)
        assertEquals(0, hDetach.stateMachine.selectedIndex)
        hDetach.stateMachine.onEdgeTouchMove(dp(98f), 1200f, 3060L) // Detach (> 92 dp) -> advances 0 -> 1!
        assertEquals(SwitcherGesturePhase.SHUFFLE_BUMP, hDetach.stateMachine.phase)
        assertEquals(1, hDetach.stateMachine.selectedIndex)
        assertEquals(1, hDetach.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })
        assertEquals(
            3060L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS,
            hDetach.timers.scheduledTime(TimerToken.LIVE_SWITCH_DEBOUNCE) ?: -1L,
        )

        // Jitter 98 -> 88 -> 98 dp without reaching 108 dp does NOT duplicate shuffle
        hDetach.stateMachine.onEdgeTouchMove(dp(88f), 1200f, 3080L)
        hDetach.stateMachine.onEdgeTouchMove(dp(98f), 1200f, 3100L)
        assertEquals(1, hDetach.stateMachine.selectedIndex)
        assertEquals(1, hDetach.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })

        // Cross >= 108 dp -> touch 88 dp -> detach -> advances 1 -> 2
        hDetach.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 3120L)
        hDetach.stateMachine.onEdgeTouchMove(dp(88f), 1200f, 3140L)
        assertEquals(1, hDetach.stateMachine.selectedIndex)
        hDetach.stateMachine.onEdgeTouchMove(dp(98f), 1200f, 3160L)
        assertEquals(2, hDetach.stateMachine.selectedIndex)
        assertEquals(2, hDetach.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })
        hDetach.stateMachine.onEdgeTouchCancel()

        // Empty MRU list never divides by zero on wall contact + detach
        val emptySnap = mruSnapshot(emptyList(), foreground = null, quickSwitchTarget = null)
        hDetach.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 4000L, pixel9Screen, pixel9Density, emptySnap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        hDetach.stateMachine.onEdgeTouchMove(dp(112f), 1200f, 4020L)
        hDetach.stateMachine.onEdgeTouchMove(dp(85f), 1200f, 4040L)
        hDetach.stateMachine.onEdgeTouchMove(dp(100f), 1200f, 4060L)
        assertEquals(-1, hDetach.stateMachine.selectedIndex)
        hDetach.stateMachine.onEdgeTouchCancel()
    }

    @Test
    fun switcherSessionCoordinatorPropagatesAppLaunchTransitionModeAcrossLiveCommitQuickFlipAndRollback() {
        val h = Harness()
        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val coordRenderer = NoOpSwitcherRenderer()
        val confirmedLaunches = mutableListOf<Triple<String, String?, Long>>()
        val confirmedHomes = mutableListOf<Long>()
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = coordRenderer,
            actionCoordinator = h.actionCoordinator,
            triggerRuntimeHub = h.triggerHub,
            switcherRuntimeHub = h.switcherHub,
            clock = h.clock,
            timerScheduler = h.timers,
            frameClockDriver = h.frames,
            hapticPerformer = { cue -> h.haptics += cue },
            scrollerPort = h.scroller,
            onDelegatedBack = { true },
            mruSnapshotProvider = { snap },
            homePackagesProvider = { emptySet() },
            onLaunchAttemptConfirmed = { primary, secondary, at ->
                confirmedLaunches += Triple(primary, secondary, at)
            },
            onGlobalHomeConfirmed = { at ->
                confirmedHomes += at
            },
        )
        val strip = ScreenRect(0, 500, 53, 1600)

        // 1. QuickFlip propagates INSTANT_NONE and fires onLaunchAttemptConfirmed
        val instantCfg = SwitcherConfig(
            quickFlipEnabled = true,
            appLaunchTransitionMode = AppLaunchTransitionMode.INSTANT_NONE,
        )
        h.switcherHub.publishConfig(instantCfg)
        coord.onSwitcherConfigUpdated(instantCfg)
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 1200f, 1000L, strip, emptyList(), pixel9Screen, pixel9Density,
            ),
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            10f + dp(24f), 1200f, 1020L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        h.clock.nowMs = 1040L
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            10f + dp(24f), 1200f, 1040L, strip, emptyList(), pixel9Screen, pixel9Density,
        )

        // 2. Commit LaunchItem propagates SYSTEM_DEFAULT and fires onLaunchAttemptConfirmed
        val defaultCfg = SwitcherConfig(
            quickFlipEnabled = false,
            appLaunchTransitionMode = AppLaunchTransitionMode.SYSTEM_DEFAULT,
        )
        coord.onSwitcherConfigUpdated(defaultCfg)
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 1200f, 2000L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            dp(120f), 1200f, 2020L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        h.clock.nowMs = 2040L
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            dp(120f), 1200f, 2040L, strip, emptyList(), pixel9Screen, pixel9Density,
        )

        // 3. LiveSwitch does NOT fire onLaunchAttemptConfirmed mid-gesture; CancelRollback fires onGlobalHome/launch confirm
        val liveInstantCfg = SwitcherConfig(
            quickFlipEnabled = false,
            liveSwitchingEnabled = true,
            appLaunchTransitionMode = AppLaunchTransitionMode.INSTANT_NONE,
        )
        coord.onSwitcherConfigUpdated(liveInstantCfg)
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 1200f, 3000L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            dp(120f), 1200f, 3020L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        h.clock.nowMs = 3020L + SwitcherStateMachine.LIVE_SWITCH_DEBOUNCE_MS
        h.timers.advanceAndFireDue(h.clock) { token, at -> coord.onTimerTick(token, at) }
        assertEquals(2, confirmedLaunches.size)
        h.clock.nowMs = 3200L
        coord.cancelAllActive()

        // 4. GlobalAction(HOME) via Swipe Down fires onGlobalHomeConfirmed
        h.clock.nowMs = 4000L
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 1200f, 4000L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            dp(120f), 1200f, 4020L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            dp(120f), pixel9Screen.height * 0.90f, 4040L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        h.clock.nowMs = 4060L
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            dp(120f), pixel9Screen.height * 0.90f, 4060L, strip, emptyList(), pixel9Screen, pixel9Density,
        )

        assertEquals(
            listOf(
                "com.app.item1" to AppLaunchTransitionMode.INSTANT_NONE,
                "com.app.item1" to AppLaunchTransitionMode.SYSTEM_DEFAULT,
                "com.app.item1" to AppLaunchTransitionMode.INSTANT_NONE,
                "com.app.item0" to AppLaunchTransitionMode.INSTANT_NONE,
            ),
            h.launchedTransitions,
        )
        assertEquals(
            listOf(
                Triple("com.app.item1", null, 1040L),
                Triple("com.app.item1", null, 2040L),
                Triple("com.app.item0", null, 3200L),
            ),
            confirmedLaunches,
        )
        assertEquals(listOf(4060L), confirmedHomes)

        // 5. Counterexample: failed/missing launch does NOT fire onLaunchAttemptConfirmed
        confirmedLaunches.clear()
        confirmedHomes.clear()
        val missingSnap = mruSnapshot(
            listOf(item("com.missing.app", "Missing"), items[0]),
            foreground = items[0].packageName,
            quickSwitchTarget = item("com.missing.app", "Missing"),
        )
        val failH = Harness()
        val failActionCoord = AppSwitcherActionCoordinator(
            sessionId = 2L,
            isSessionActive = { true },
            globalActionPerformer = { false },
            privilegedController = object : com.switchr.app.privileged.PrivilegedController {
                override val capabilityState = com.switchr.app.privileged.PrivilegedCapabilityState.StandardOnly
                override val isForceCloseSupported = false
                override fun launchApp(packageName: String) =
                    com.switchr.app.privileged.LaunchAppResult.NotFound(packageName)
                override fun launchAppAdjacent(packageName: String) =
                    com.switchr.app.privileged.LaunchAppResult.FailedSafe(packageName, "err")
                override fun queryRunningPackages() = emptySet<String>()
                override fun closeApp(packageName: String, taskId: Int?) =
                    com.switchr.app.privileged.CloseAppResult.UnsupportedInStandardMode(packageName)
            },
        )
        val failCoord = SwitcherSessionCoordinator(
            sessionId = 2L,
            isSessionActive = { true },
            renderer = NoOpSwitcherRenderer(),
            actionCoordinator = failActionCoord,
            triggerRuntimeHub = failH.triggerHub,
            switcherRuntimeHub = failH.switcherHub,
            clock = failH.clock,
            timerScheduler = failH.timers,
            frameClockDriver = failH.frames,
            hapticPerformer = {},
            scrollerPort = failH.scroller,
            onDelegatedBack = { true },
            mruSnapshotProvider = { missingSnap },
            homePackagesProvider = { emptySet() },
            onLaunchAttemptConfirmed = { primary, secondary, at ->
                confirmedLaunches += Triple(primary, secondary, at)
            },
            onGlobalHomeConfirmed = { at ->
                confirmedHomes += at
            },
        )
        failCoord.onSwitcherConfigUpdated(SwitcherConfig(quickFlipEnabled = true))
        failCoord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 1200f, 5000L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        failCoord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            10f + dp(24f), 1200f, 5020L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        failCoord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            10f + dp(24f), 1200f, 5040L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        assertTrue(confirmedLaunches.isEmpty())
        assertTrue(confirmedHomes.isEmpty())
    }

    @Test
    fun debugTracingFlagRoundTripsRollsBackOnIoErrorAndSkipsProvidersWhenDisabled() = runTest {
        val defaultCfg = SwitcherConfig()
        assertFalse(defaultCfg.debugTracingEnabled)
        assertFalse(SwitcherPreferencesCodec.decodeConfig(emptyPreferences()).debugTracingEnabled)

        val prefs = mutablePreferencesOf()
        val enabledCfg = defaultCfg.copy(debugTracingEnabled = true)
        SwitcherPreferencesCodec.writeConfig(prefs, enabledCfg)
        assertTrue(SwitcherPreferencesCodec.decodeConfig(prefs).debugTracingEnabled)
        assertEquals(enabledCfg, SwitcherPreferencesCodec.decodeConfig(prefs))

        // Counterexample: IOException on writeConfig rolls back in-memory state & SwitcherRuntimeHub
        val dispatcher = StandardTestDispatcher(testScheduler)
        var diskConfig = SwitcherConfig()
        var throwOnWrite = false
        var hubCallbackCount = 0
        val hub = SwitcherRuntimeHub(onConfigChanged = { hubCallbackCount++ })
        val repo = SwitcherConfigRepository(
            persistence = object : SwitcherConfigPersistenceStore {
                override suspend fun readConfig(): SwitcherConfig = diskConfig
                override suspend fun writeConfig(config: SwitcherConfig) {
                    if (throwOnWrite) throw IOException("Read-only filesystem")
                    diskConfig = config
                }
            },
            ioDispatcher = dispatcher,
            onConfigPublished = { cfg -> hub.publishConfig(cfg) },
            onPersistenceHealthChanged = { hydrated, degraded ->
                hub.publishPersistenceHealth(hydrated, degraded)
            },
        )
        repo.hydrate()
        assertFalse(repo.state.value.debugTracingEnabled)
        assertEquals(1, hubCallbackCount)

        throwOnWrite = true
        val failed = repo.updateConfig { it.copy(debugTracingEnabled = true) }
        assertTrue(failed is SwitcherConfigMutationResult.PersistenceFailed)
        assertFalse(repo.state.value.debugTracingEnabled)
        assertFalse(hub.configFlow.value.debugTracingEnabled)
        assertFalse(diskConfig.debugTracingEnabled)
        assertEquals(1, hubCallbackCount)

        throwOnWrite = false
        assertEquals(SwitcherConfigMutationResult.Committed, repo.updateConfig { it.copy(debugTracingEnabled = true) })
        assertTrue(repo.state.value.debugTracingEnabled)
        assertTrue(hub.configFlow.value.debugTracingEnabled)
        assertTrue(diskConfig.debugTracingEnabled)
        assertEquals(2, hubCallbackCount)

        // Reset restores debugTracingEnabled = false
        assertEquals(SwitcherConfigMutationResult.Committed, repo.resetConfig())
        assertFalse(repo.state.value.debugTracingEnabled)
        assertFalse(hub.configFlow.value.debugTracingEnabled)
    }

    @Test
    fun gestureTraceSinkEmitsZeroEventsWhenDisabledAndAllSixOutcomesWhenEnabled() {
        val items = listOf(
            item(pkg = "com.spotify.music", label = "Spotify", pinned = true),
            item(pkg = "com.app.a", label = "AppPair", pinned = true, secondaryPkg = "com.app.b"),
            item(pkg = "com.twitter.android", label = "Twitter"),
            item(pkg = "com.android.chrome", label = "Chrome"),
            item(pkg = "org.telegram.messenger", label = "Telegram"),
        )
        val homePkg = "com.google.android.apps.nexuslauncher"
        val homePkgs = setOf(homePkg)

        var tier1Value: String? = "com.twitter.android"
        var tier2Value: String? = "com.twitter.android"
        var tierProviderCalls = 0
        val downEvents = mutableListOf<GestureDownTracePayload>()
        val endEvents = mutableListOf<Triple<EdgeSide, EdgeRole, GestureEndTraceOutcome>>()
        var sinkEnabledFlag = true

        val sink = object : SwitcherGestureTraceSink {
            override val isEnabled: Boolean
                get() = sinkEnabledFlag

            override fun onGestureDown(payload: GestureDownTracePayload) {
                downEvents += payload
            }

            override fun onGestureEnd(
                edge: EdgeSide,
                role: EdgeRole,
                outcome: GestureEndTraceOutcome,
            ) {
                endEvents += Triple(edge, role, outcome)
            }
        }

        val h = Harness(forceCloseSupported = true)
        val sm = SwitcherStateMachine(
            clock = h.clock,
            timerScheduler = h.timers,
            frameClockDriver = h.frames,
            hapticPerformer = { cue -> h.haptics += cue },
            scrollerPort = h.scroller,
            liveForegroundPackageProvider = { tier1Value ?: tier2Value },
            isForceCloseSupported = { h.actionCoordinator.isForceCloseSupported },
            onRenderStateChanged = { state, viewport ->
                h.renderHistory += state
                h.viewportHistory += viewport
            },
            onQuickFlipFeedback = { edge, it -> h.quickFlips += edge to it },
            onCommitAction = { act -> h.commits += act },
            onCancelRollback = { _, _, _ -> },
            onLiveSwitchTrigger = { false },
            debugTier1Provider = {
                tierProviderCalls++
                tier1Value
            },
            debugTier2Provider = {
                tierProviderCalls++
                tier2Value
            },
            gestureTraceSink = sink,
        )

        val snapStale = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = "com.android.chrome",
            quickSwitchTarget = items[3],
            leftSwitcherItems = items,
            rightSwitcherItems = items,
        )

        // 1. Counterexample: debugTracingEnabled = false -> 0 sink events & 0 tier provider calls
        val disabledCfg = SwitcherConfig(debugTracingEnabled = false, quickFlipEnabled = true)
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density,
            snapStale, homePkgs, disabledCfg,
        )
        sm.onEdgeTouchMove(10f + dp(24f), 1200f, 1020L)
        sm.onEdgeTouchUp(10f + dp(24f), 1200f, 1040L)
        assertTrue(downEvents.isEmpty())
        assertTrue(endEvents.isEmpty())
        assertEquals(0, tierProviderCalls)

        // 2. Enabled: QuickFlip -> QUICK_FLIP(com.android.chrome) + stale snapshot payload verification
        val enabledCfg = SwitcherConfig(debugTracingEnabled = true, quickFlipEnabled = true)
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density,
            snapStale, homePkgs, enabledCfg,
        )
        assertEquals(1, downEvents.size)
        val down1 = downEvents.last()
        assertEquals(EdgeSide.LEFT, down1.edge)
        assertEquals(EdgeRole.SLIDE, down1.role)
        assertEquals("com.twitter.android", down1.tier1Foreground)
        assertEquals("com.twitter.android", down1.tier2ShizukuTopTask)
        assertEquals("com.android.chrome", down1.snapshotForeground)
        assertEquals("com.twitter.android", down1.effectiveForeground)
        assertFalse(down1.originIsHome)
        assertTrue(down1.quickSwitchIsStale)
        assertEquals(
            listOf(
                "pin:com.spotify.music",
                "pin:com.app.a+com.app.b",
                "mru:com.android.chrome",
                "mru:org.telegram.messenger",
            ),
            down1.top4Items,
        )
        assertEquals(2, down1.selectedIndex)
        assertEquals("com.android.chrome", down1.offeredPackage)

        sm.onEdgeTouchMove(10f + dp(24f), 1200f, 2020L)
        sm.onEdgeTouchUp(10f + dp(24f), 1200f, 2040L)
        assertEquals(
            Triple(EdgeSide.LEFT, EdgeRole.SLIDE, GestureEndTraceOutcome.QuickFlip("com.android.chrome")),
            endEvents.last(),
        )
        assertEquals("QUICK_FLIP(com.android.chrome)", endEvents.last().third.formatToken())

        // 3. Commit in Slide -> COMMIT(com.android.chrome)
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 3000L, pixel9Screen, pixel9Density,
            snapStale, homePkgs, enabledCfg.copy(quickFlipEnabled = false),
        )
        sm.onEdgeTouchMove(dp(120f), 1200f, 3020L)
        sm.onEdgeTouchUp(dp(120f), 1200f, 3120L)
        assertEquals(GestureEndTraceOutcome.Commit("com.android.chrome"), endEvents.last().third)
        assertEquals("COMMIT(com.android.chrome)", endEvents.last().third.formatToken())

        // 4. CloseApp on opposite edge -> CLOSE_APP(com.android.chrome)
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 4000L, pixel9Screen, pixel9Density,
            snapStale, homePkgs, enabledCfg.copy(quickFlipEnabled = false),
        )
        sm.onEdgeTouchMove(dp(120f), 1200f, 4020L)
        sm.onEdgeTouchMove(pixel9Screen.right - dp(20f), 1200f, 4040L)
        sm.onEdgeTouchUp(pixel9Screen.right - dp(20f), 1200f, 4060L)
        assertEquals(GestureEndTraceOutcome.CloseApp("com.android.chrome"), endEvents.last().third)
        assertEquals("CLOSE_APP(com.android.chrome)", endEvents.last().third.formatToken())

        // 5. GlobalAction(HOME) via swipe down + GlobalAction(RECENTS) via swipe up
        sm.onEdgeTouchDown(
            EdgeSide.RIGHT, EdgeRole.SLIDE, pixel9Screen.right - 10f, 1200f, 5000L, pixel9Screen, pixel9Density,
            snapStale, homePkgs, enabledCfg.copy(quickFlipEnabled = false, swipeUpAction = SlideVerticalAction.RECENTS),
        )
        sm.onEdgeTouchMove(pixel9Screen.right - dp(120f), 1200f, 5020L)
        sm.onEdgeTouchMove(pixel9Screen.right - dp(120f), pixel9Screen.height * 0.90f, 5040L)
        sm.onEdgeTouchUp(pixel9Screen.right - dp(120f), pixel9Screen.height * 0.90f, 5060L)
        assertEquals(
            Triple(EdgeSide.RIGHT, EdgeRole.SLIDE, GestureEndTraceOutcome.GlobalAction(SystemGlobalAction.HOME)),
            endEvents.last(),
        )

        sm.onEdgeTouchDown(
            EdgeSide.RIGHT, EdgeRole.SLIDE, pixel9Screen.right - 10f, 1200f, 6000L, pixel9Screen, pixel9Density,
            snapStale, homePkgs, enabledCfg.copy(quickFlipEnabled = false, swipeUpAction = SlideVerticalAction.RECENTS),
        )
        sm.onEdgeTouchMove(pixel9Screen.right - dp(120f), 1200f, 6020L)
        sm.onEdgeTouchMove(pixel9Screen.right - dp(120f), 1200f - dp(110f), 6040L)
        sm.onEdgeTouchUp(pixel9Screen.right - dp(120f), 1200f - dp(110f), 6060L)
        assertEquals(GestureEndTraceOutcome.GlobalAction(SystemGlobalAction.RECENTS), endEvents.last().third)
        assertEquals("GLOBAL_ACTION(RECENTS)", endEvents.last().third.formatToken())

        // 6. Cancel via origin wall release + Cancel via empty MRU list
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 7000L, pixel9Screen, pixel9Density,
            snapStale, homePkgs, enabledCfg.copy(quickFlipEnabled = false),
        )
        sm.onEdgeTouchMove(dp(120f), 1200f, 7020L)
        sm.onEdgeTouchMove(dp(60f), 1200f, 7040L)
        sm.onEdgeTouchUp(dp(60f), 1200f, 7060L)
        assertEquals(GestureEndTraceOutcome.Cancel, endEvents.last().third)

        val emptySnap = mruSnapshot(emptyList(), foreground = null, quickSwitchTarget = null)
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 8000L, pixel9Screen, pixel9Density,
            emptySnap, homePkgs, enabledCfg.copy(quickFlipEnabled = false),
        )
        sm.onEdgeTouchMove(dp(120f), 1200f, 8020L)
        sm.onEdgeTouchUp(dp(120f), 1200f, 8040L)
        assertEquals(GestureEndTraceOutcome.Cancel, endEvents.last().third)

        // 7. OPEN_SLIDEBAR does NOT emit GESTURE_END when latching; DismissOutside emits DISMISS_OUTSIDE
        val countBeforeLatch = endEvents.size
        tier1Value = homePkg
        tier2Value = null
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 9000L, pixel9Screen, pixel9Density,
            snapStale.copy(currentExternalForegroundPackage = homePkg), homePkgs, enabledCfg,
        )
        assertTrue(downEvents.last().originIsHome)
        sm.onEdgeTouchMove(10f + dp(20f), 1200f, 9020L)
        sm.onEdgeTouchUp(10f + dp(20f), 1200f, 9040L)
        assertTrue(sm.isLatchedInteractive)
        assertEquals("Latching Slidebar must NOT prematurely emit GESTURE_END", countBeforeLatch, endEvents.size)

        assertTrue(sm.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, 900f, 200f, 9100L))
        assertEquals(
            Triple(EdgeSide.LEFT, EdgeRole.SLIDEBAR, GestureEndTraceOutcome.DismissOutside),
            endEvents.last(),
        )
        assertEquals("DISMISS_OUTSIDE", endEvents.last().third.formatToken())

        // 8. Sink toggled off mid-session suppresses further events
        sinkEnabledFlag = false
        val downBefore = downEvents.size
        val endBefore = endEvents.size
        sm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 10000L, pixel9Screen, pixel9Density,
            snapStale, homePkgs, enabledCfg,
        )
        sm.onEdgeTouchCancel()
        assertEquals(downBefore, downEvents.size)
        assertEquals(endBefore, endEvents.size)
    }

    @Test
    fun tkt015AsymmetricSwipeDownThresholdHysteresisReanchorAndCodecCounterexamples() {
        assertEquals(152f, SwitcherConfig.DEFAULT_SWIPE_DOWN_THRESHOLD_DP, 0.0001f)
        assertThrowsIllegalArgument("swipeDownThresholdDp < 120") { SwitcherConfig(swipeDownThresholdDp = 119.9f) }
        assertThrowsIllegalArgument("swipeDownThresholdDp > 220") { SwitcherConfig(swipeDownThresholdDp = 220.1f) }
        assertThrowsIllegalArgument("swipeDownThresholdDp NaN") { SwitcherConfig(swipeDownThresholdDp = Float.NaN) }

        val cfg = SwitcherConfig(swipeDownThresholdDp = 184f)
        val prefs = emptyPreferences().toMutablePreferences()
        SwitcherPreferencesCodec.writeConfig(prefs, cfg)
        assertEquals(184f, SwitcherPreferencesCodec.decodeConfig(prefs).swipeDownThresholdDp, 0.0001f)
        assertEquals(
            152f,
            SwitcherPreferencesCodec.decodeConfig(emptyPreferences()).swipeDownThresholdDp,
            0.0001f,
        )
        assertEquals(
            SwitcherConfig.MIN_SWIPE_DOWN_THRESHOLD_DP,
            SwitcherPreferencesCodec.decodeConfig(
                mutablePreferencesOf(SwitcherPreferencesCodec.KEY_SWIPE_DOWN_THRESHOLD_DP to 100f),
            ).swipeDownThresholdDp,
            0.0001f,
        )
        assertEquals(
            SwitcherConfig.MAX_SWIPE_DOWN_THRESHOLD_DP,
            SwitcherPreferencesCodec.decodeConfig(
                mutablePreferencesOf(SwitcherPreferencesCodec.KEY_SWIPE_DOWN_THRESHOLD_DP to 260f),
            ).swipeDownThresholdDp,
            0.0001f,
        )
        assertEquals(
            SwitcherConfig.DEFAULT_SWIPE_DOWN_THRESHOLD_DP,
            SwitcherPreferencesCodec.decodeConfig(
                mutablePreferencesOf(SwitcherPreferencesCodec.KEY_SWIPE_DOWN_THRESHOLD_DP to Float.NaN),
            ).swipeDownThresholdDp,
            0.0001f,
        )

        val items = sampleItems(4)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val liveCfg = SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = false)

        // 1. Natural thumb drop (+110 dp & +150 dp from 1200f) after horizontal entry stays NONE and commits App_1
        val hDrop = Harness()
        hDrop.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hDrop.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 1010L)
        hDrop.stateMachine.onEdgeTouchMove(dp(120f), 1200f + dp(110f), 1020L)
        assertEquals(SlideVerticalAction.NONE, hDrop.viewportHistory.last().activeVerticalActionPreview)
        hDrop.stateMachine.onEdgeTouchMove(dp(120f), 1200f + dp(150f), 1040L)
        assertEquals(SlideVerticalAction.NONE, hDrop.viewportHistory.last().activeVerticalActionPreview)
        hDrop.stateMachine.onEdgeTouchUp(dp(120f), 1200f + dp(150f), 1060L)
        assertEquals(listOf("com.app.item1"), hDrop.launchedApps)
        assertTrue(hDrop.globalActions.isEmpty())

        // 2. +154 dp from upper half (y = 400f -> ~920 px) arms HOME + 20 dp hysteresis keeps at +140 dp and disarms at +128 dp
        val hUpper = Harness()
        hUpper.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 400f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hUpper.stateMachine.onEdgeTouchMove(dp(120f), 400f, 2020L)
        hUpper.stateMachine.onEdgeTouchMove(dp(120f), 400f + dp(154f), 2040L)
        assertEquals(SlideVerticalAction.HOME, hUpper.viewportHistory.last().activeVerticalActionPreview)
        assertEquals(1, hUpper.haptics.count { it == SwitcherHapticCue.DIRECTIONAL_ARM_TICK })
        assertFalse(hUpper.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        hUpper.stateMachine.onEdgeTouchMove(dp(120f), 400f + dp(140f), 2060L)
        assertEquals(SlideVerticalAction.HOME, hUpper.viewportHistory.last().activeVerticalActionPreview)
        assertEquals(1, hUpper.haptics.count { it == SwitcherHapticCue.DIRECTIONAL_ARM_TICK })

        hUpper.stateMachine.onEdgeTouchMove(dp(120f), 400f + dp(128f), 2080L)
        assertEquals(SlideVerticalAction.NONE, hUpper.viewportHistory.last().activeVerticalActionPreview)
        assertTrue(hUpper.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))
        hUpper.stateMachine.onEdgeTouchCancel()

        // 3. Guard when swipeDownAction == NONE: never arms, never cancels LIVE_SWITCH_DEBOUNCE, hot toggle wakes cleanly
        val hNone = Harness()
        val noneCfg = liveCfg.copy(swipeDownAction = SlideVerticalAction.NONE)
        hNone.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 400f, 3000L, pixel9Screen, pixel9Density, snap, emptySet(), noneCfg,
        )
        hNone.stateMachine.onEdgeTouchMove(dp(120f), 400f, 3010L) // enter SLIDE_ACTIVE horizontally first
        hNone.stateMachine.onEdgeTouchMove(dp(120f), 400f + dp(170f), 3020L)
        assertEquals(SlideVerticalAction.NONE, hNone.viewportHistory.last().activeVerticalActionPreview)
        assertEquals(0, hNone.haptics.count { it == SwitcherHapticCue.DIRECTIONAL_ARM_TICK })
        assertTrue(hNone.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))
        hNone.clock.nowMs = 3030L
        hNone.stateMachine.onConfigUpdated(liveCfg)
        assertEquals(SlideVerticalAction.HOME, hNone.viewportHistory.last().activeVerticalActionPreview)
        hNone.clock.nowMs = 3040L
        hNone.stateMachine.onConfigUpdated(noneCfg)
        assertEquals(SlideVerticalAction.NONE, hNone.viewportHistory.last().activeVerticalActionPreview)
        hNone.stateMachine.onEdgeTouchCancel()

        // 4. Start inside bottom 20% (1980f) -> drag up to mid-screen (1000f) -> Alt-Tab wall shuffle (reanchorVerticalAxis) ->
        //    push down +154 dp from 1000f arms HOME with zero phantom verticalDownOriginGuarded lock!
        val hReanchor = Harness()
        hReanchor.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1980f, 4000L, pixel9Screen, pixel9Density, snap, emptySet(), liveCfg,
        )
        hReanchor.stateMachine.onEdgeTouchMove(dp(120f), 1980f, 4020L)
        hReanchor.stateMachine.onEdgeTouchMove(dp(120f), 1000f, 4040L) // drag up to mid-screen (arms CANCEL)
        hReanchor.stateMachine.onEdgeTouchMove(dp(80f), 1000f, 4060L) // touch origin wall at 1000f -> re-anchors
        hReanchor.stateMachine.onEdgeTouchMove(dp(120f), 1000f, 4080L) // detach -> shuffled to item 1, anchor=1000f
        assertEquals(1, hReanchor.stateMachine.selectedIndex)
        assertEquals(SlideVerticalAction.NONE, hReanchor.viewportHistory.last().activeVerticalActionPreview)
        hReanchor.stateMachine.onEdgeTouchMove(dp(120f), 1000f + dp(154f), 4100L)
        assertEquals(SlideVerticalAction.HOME, hReanchor.viewportHistory.last().activeVerticalActionPreview)
        hReanchor.stateMachine.onEdgeTouchUp(dp(120f), 1000f + dp(154f), 4120L)
        assertEquals(listOf(SystemGlobalAction.HOME), hReanchor.globalActions)

        // 5. Work-profile reconciliation on gesture down preserves userId in AppProfileKey!
        val hWork = Harness()
        val slack0 = SwitcherItemModel(packageName = "com.slack", label = "Slack", userId = 0, isWorkProfile = false)
        val slack10 = SwitcherItemModel(packageName = "com.slack", label = "Slack Work", userId = 10, isWorkProfile = true)
        val snapWork = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = null,
            currentExternalForegroundUserId = 0,
            leftSwitcherItems = listOf(slack0, slack10),
            rightSwitcherItems = listOf(slack0, slack10),
            quickSwitchTarget = slack0,
        )
        hWork.liveForegroundAppOverride = AppProfileKey("com.slack", 0)
        hWork.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 5000L, pixel9Screen, pixel9Density, snapWork, emptySet(),
            liveCfg.copy(liveSwitchingEnabled = false),
        )
        hWork.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 5020L)
        hWork.stateMachine.onEdgeTouchUp(dp(120f), 1200f, 5040L)
        assertEquals(AppProfileKey("com.slack", 10), hWork.launchedAppsWithUser.single())
        assertEquals(10, (hWork.commits.single() as SwitcherCommitAction.LaunchItem).item.userId)
    }

    private fun assertThrowsIllegalArgument(caseName: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException for: $caseName")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun slidebarHorizontalSwipeArmsHysteresisRemovesMruOrClosesAndSpringsBackPinnedInStandard() {
        val items = listOf(
            item("com.pin.one", "Pin 1", pinned = true, taskId = 1),
            item("com.mru.one", "MRU 1", pinned = false, taskId = 2),
            item("com.mru.two", "MRU 2", pinned = false, taskId = 3),
        )
        val snap = mruSnapshot(items, foreground = null, quickSwitchTarget = items[1])

        // 1. Standard mode: MRU swipe outward >= 56 dp arms, -10 dp hysteresis keeps at 49 dp, disarms at 40 dp,
        //    re-arms at 60 dp -> RemoveSlidebarMruItem; pinned item fires onCloseUnsupportedFeedback and springs back to 0f.
        val hStd = Harness(forceCloseSupported = false)
        hStd.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(),
        )
        hStd.stateMachine.onEdgeTouchMove(10f + dp(24f), 1200f, 1020L)
        hStd.stateMachine.onEdgeTouchUp(dp(200f), 1200f, 1040L)
        assertTrue(hStd.stateMachine.isLatchedInteractive)

        val metrics = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, items, 1200f, false, pixel9Screen, pixel9Density,
            mruAnchorItemIndex = hStd.viewportHistory.last().mruAnchorItemIndex, isLatched = true,
        )
        val mruDisplay0CenterY = metrics.mruViewportTopPx + metrics.itemSlotHeightPx * 0.5f
        val startX = dp(120f)
        hStd.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, startX, mruDisplay0CenterY, 1100L)
        hStd.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, startX + dp(60f), mruDisplay0CenterY, 1120L)
        assertTrue(hStd.viewportHistory.last().swipingItemArmed)
        assertEquals(1, hStd.haptics.count { it == SwitcherHapticCue.SLIDEBAR_SWIPE_CLOSE_ARM })

        // Back off to +49 dp (within 56 - 10 = 46 dp hysteresis) -> remains armed!
        hStd.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, startX + dp(49f), mruDisplay0CenterY, 1130L)
        assertTrue(hStd.viewportHistory.last().swipingItemArmed)

        // Back off to +40 dp -> disarms!
        hStd.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, startX + dp(40f), mruDisplay0CenterY, 1140L)
        assertFalse(hStd.viewportHistory.last().swipingItemArmed)

        // Re-arm at +60 dp and release -> RemoveSlidebarMruItem on com.mru.one (index 1 since mruAnchor == 1)
        hStd.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, startX + dp(60f), mruDisplay0CenterY, 1150L)
        hStd.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, startX + dp(60f), mruDisplay0CenterY, 1160L)
        val removed = hStd.commits.filterIsInstance<SwitcherCommitAction.RemoveSlidebarMruItem>().single()
        assertEquals("com.mru.one", removed.targetItem.packageName)
        assertTrue(hStd.stateMachine.isLatchedInteractive)

        // Swipe pinned item (index 0) in Standard mode -> triggers closeUnsupportedFeedback & spring return to 0f
        val pinnedCenterY = metrics.pinnedHeaderTopPx + metrics.pinnedSlotHeightPx * 0.5f
        hStd.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, startX, pinnedCenterY, 1200L)
        hStd.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, startX + dp(62f), pinnedCenterY, 1220L)
        hStd.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, startX + dp(62f), pinnedCenterY, 1240L)
        assertEquals(1, hStd.closeUnsupportedEvents.size)
        assertEquals("com.pin.one", hStd.closeUnsupportedEvents.single().second.packageName)
        assertFalse(hStd.viewportHistory.last().swipingItemArmed)
        assertTrue(hStd.frames.isRunning)
        hStd.frames.stepFrames(80)
        assertEquals(0f, hStd.viewportHistory.last().swipingItemOffsetXPx, 0.5f)
        assertEquals(-1, hStd.viewportHistory.last().swipingItemIndex)

        // 2. Shizuku mode: swiping pinned item arms CloseSlidebarItem
        val hPriv = Harness(forceCloseSupported = true, closeOverrides = { _, _ -> CloseAppResult.Closed(true) })
        hPriv.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(),
        )
        hPriv.stateMachine.onEdgeTouchMove(10f + dp(24f), 1200f, 2020L)
        hPriv.stateMachine.onEdgeTouchUp(dp(200f), 1200f, 2040L)
        hPriv.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, startX, pinnedCenterY, 2100L)
        hPriv.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, startX + dp(62f), pinnedCenterY, 2120L)
        hPriv.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, startX + dp(62f), pinnedCenterY, 2140L)
        val closed = hPriv.commits.filterIsInstance<SwitcherCommitAction.CloseSlidebarItem>().single()
        assertEquals("com.pin.one", closed.targetItem.packageName)
        assertEquals(listOf("com.pin.one" to 1), hPriv.closedCalls)
    }

    @Test
    fun slidebarLongPressPopoverDispatchesActionsAndReconcilesIdentityAcrossMruUpdates() {
        val pin0 = item("com.pin.zero", "Pin 0", pinned = true)
        val mru1 = item("com.mru.one", "MRU 1", pinned = false)
        val mru2 = item("com.mru.two", "MRU 2", pinned = false)
        val extraPin = item("com.pin.extra", "Extra Pin", pinned = true)
        val initialItems = listOf(pin0, mru1, mru2)
        val initialSnap = mruSnapshot(initialItems, foreground = null, quickSwitchTarget = mru1)

        val h = Harness()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, initialSnap, emptySet(),
            SwitcherConfig(),
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(24f), 1200f, 1020L)
        h.stateMachine.onEdgeTouchUp(dp(200f), 1200f, 1040L)
        assertTrue(h.stateMachine.isLatchedInteractive)

        val metrics = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, initialItems, 1200f, false, pixel9Screen, pixel9Density,
            mruAnchorItemIndex = 1, isLatched = true,
        )
        val mru1CenterY = metrics.mruViewportTopPx + metrics.itemSlotHeightPx * 0.5f
        val capCx = (metrics.capsuleLeftPx + metrics.capsuleRightPx) * 0.5f

        // 1. Long-press 420 ms opens popover for mru1 (index 1)
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, mru1CenterY, 1100L)
        assertTrue(h.timers.isScheduled(TimerToken.SLIDEBAR_LONG_PRESS))
        h.advanceTo(1100L + 420L)
        val openedPop = h.viewportHistory.last().popoverState!!
        assertEquals(1, openedPop.itemIndex)
        assertEquals(mru1.identityKey(), openedPop.targetIdentity)
        assertEquals(1, h.haptics.count { it == SwitcherHapticCue.SLIDEBAR_LONG_PRESS_TICK })

        // 2. Counterexample (iii-a): MRU snapshot prepends extraPin shifting mru1 from 1 -> 2; identity reconciles!
        val shiftedItems = listOf(extraPin, pin0, mru1, mru2)
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(shiftedItems, foreground = null, quickSwitchTarget = mru1))
        val shiftedPop = h.viewportHistory.last().popoverState!!
        assertEquals(2, shiftedPop.itemIndex)
        assertEquals(mru1.identityKey(), shiftedPop.targetIdentity)

        // 3. Tap TOGGLE_PIN row -> emits TogglePinItem(LEFT, mru1), dismisses popover, keeps Slidebar open
        val popRect = SlidebarPopoverGeometryMath.computeRect(shiftedPop, pixel9Screen, pixel9Density)
        val toggleIdx = SlidebarPopoverAction.entries.indexOf(SlidebarPopoverAction.TOGGLE_PIN)
        val popCx = (popRect.left + popRect.right) * 0.5f
        val toggleCy = popRect.top + popRect.verticalPaddingPx + (toggleIdx + 0.5f) * popRect.rowHeightPx
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, popCx, toggleCy, 1600L)
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, popCx, toggleCy, 1620L)
        val pinCommit = h.commits.filterIsInstance<SwitcherCommitAction.TogglePinItem>().single()
        assertEquals(EdgeSide.LEFT, pinCommit.edge)
        assertEquals(mru1.identityKey(), pinCommit.targetItem.identityKey())
        assertNull(h.viewportHistory.last().popoverState)
        assertTrue(h.stateMachine.isLatchedInteractive)

        // 4. Counterexample (iii-b): active swipe target disappears in onMruSnapshotUpdated -> clean reset (0 OOB)
        val shiftedMetrics = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, shiftedItems, 1200f, false, pixel9Screen, pixel9Density,
            mruAnchorItemIndex = h.viewportHistory.last().mruAnchorItemIndex, isLatched = true,
        )
        // Find mru2 vertical position via hit-test or anchored slot (shiftedItems MRU: [mru1, mru2])
        val mru2Y = shiftedMetrics.mruViewportTopPx + shiftedMetrics.itemSlotHeightPx * 1.5f
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, mru2Y, 1700L)
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, capCx + dp(58f), mru2Y, 1720L)
        assertEquals(3, h.viewportHistory.last().swipingItemIndex)
        assertTrue(h.viewportHistory.last().swipingItemArmed)

        val droppedMru2 = listOf(extraPin, pin0, mru1)
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(droppedMru2, foreground = null, quickSwitchTarget = mru1))
        val afterDropVp = h.viewportHistory.last()
        assertEquals(-1, afterDropVp.swipingItemIndex)
        assertEquals(0f, afterDropVp.swipingItemOffsetXPx, 0.001f)
        assertFalse(afterDropVp.swipingItemArmed)

        // 5. Open popover on pin0, press Back -> popover closes keeping Slidebar open; reopen -> OPEN_SPLIT_SCREEN resets PASSIVE before commit
        val dropMetrics = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, droppedMru2, 1200f, false, pixel9Screen, pixel9Density,
            mruAnchorItemIndex = afterDropVp.mruAnchorItemIndex, isLatched = true,
        )
        val pin0Y = dropMetrics.pinnedHeaderTopPx + dropMetrics.pinnedSlotHeightPx * 1.5f
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, pin0Y, 1800L)
        h.advanceTo(1800L + 420L)
        assertNotNull(h.viewportHistory.last().popoverState)
        assertTrue(h.stateMachine.onOverlayBackPressed())
        assertNull(h.viewportHistory.last().popoverState)
        assertTrue(h.stateMachine.isLatchedInteractive)

        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, pin0Y, 2300L)
        h.advanceTo(2300L + 420L)
        val pop2 = h.viewportHistory.last().popoverState!!
        val pop2Rect = SlidebarPopoverGeometryMath.computeRect(pop2, pixel9Screen, pixel9Density)
        val splitIdx = SlidebarPopoverAction.entries.indexOf(SlidebarPopoverAction.OPEN_SPLIT_SCREEN)
        val splitCy = pop2Rect.top + pop2Rect.verticalPaddingPx + (splitIdx + 0.5f) * pop2Rect.rowHeightPx
        val pop2Cx = (pop2Rect.left + pop2Rect.right) * 0.5f
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, pop2Cx, splitCy, 2760L)
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, pop2Cx, splitCy, 2780L)
        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)
        assertEquals(SwitcherMode.HIDDEN, h.renderHistory.last().mode)
        assertNull(h.viewportHistory.last().popoverState)
        assertEquals(
            "com.pin.zero",
            h.commits.filterIsInstance<SwitcherCommitAction.OpenItemInSplitScreen>().single().targetItem.packageName,
        )
    }

    @Test
    fun quickSearchHeaderResetsStateOnCommitAndRollsBackLiveSwitchOnDismiss() {
        val items = sampleItems(4, pinnedCount = 1)
        val snap = mruSnapshot(items, foreground = null, quickSwitchTarget = items[1])
        val searchLiveCfg = SwitcherConfig(
            slidebarQuickSearchEnabled = true,
            liveSwitchingEnabled = true,
            quickFlipEnabled = false,
            slidebarDwellMs = 320L,
        )

        // 1. Live switch in SLIDE -> dwell into SLIDEBAR -> tap 🔍 header -> Back dismisses & rolls back Live Switch!
        val hRollback = Harness()
        hRollback.liveForegroundAppOverride = AppProfileKey("com.origin.app", 0)
        hRollback.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), searchLiveCfg,
        )
        hRollback.stateMachine.onEdgeTouchMove(dp(120f), 1200f, 1020L)
        hRollback.advanceTo(1140L) // LIVE_SWITCH_DEBOUNCE fires (110 ms)
        assertEquals(1, hRollback.liveSwitches.size)

        // Dwell on origin wall 320 ms -> SLIDEBAR_OPEN -> lift finger -> latched interactive
        hRollback.stateMachine.onEdgeTouchMove(dp(40f), 1200f, 1150L)
        hRollback.advanceTo(1480L)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, hRollback.stateMachine.phase)
        hRollback.stateMachine.onEdgeTouchUp(dp(40f), 1200f, 1500L)
        assertTrue(hRollback.stateMachine.isLatchedInteractive)

        val metricsWithSearch = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, items, 1200f, false, pixel9Screen, pixel9Density,
            mruAnchorItemIndex = hRollback.viewportHistory.last().mruAnchorItemIndex,
            isLatched = true,
            showQuickSearchHeader = true,
        )
        assertTrue(metricsWithSearch.searchHeaderHeightPx > 0f)
        val headerCy = (metricsWithSearch.searchHeaderTopPx + metricsWithSearch.searchHeaderBottomPx) * 0.5f
        val capCx = (metricsWithSearch.capsuleLeftPx + metricsWithSearch.capsuleRightPx) * 0.5f

        hRollback.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, headerCy, 1550L)
        hRollback.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, capCx, headerCy, 1570L)
        assertTrue(hRollback.stateMachine.isQuickSearchOpen)
        assertTrue(hRollback.viewportHistory.last().isQuickSearchOpen)
        assertEquals(-1, hRollback.renderHistory.last().selectedIndex)

        // Back closes Quick Search AND executes Live Switching rollback to com.origin.app
        assertTrue(hRollback.stateMachine.onOverlayBackPressed())
        assertFalse(hRollback.stateMachine.isQuickSearchOpen)
        assertEquals(SwitcherGesturePhase.IDLE, hRollback.stateMachine.phase)
        assertEquals(Triple("com.origin.app", false, true), hRollback.rollbacks.single())

        // 2. Scrub directly onto 🔍 header in SLIDEBAR -> commit search result -> PASSIVE before LaunchQuickSearchApp!
        val hCommit = Harness()
        val orderedEvents = mutableListOf<String>()
        val probeSm = SwitcherStateMachine(
            clock = hCommit.clock,
            timerScheduler = hCommit.timers,
            frameClockDriver = hCommit.frames,
            hapticPerformer = { hCommit.haptics += it },
            scrollerPort = hCommit.scroller,
            onRenderStateChanged = { state, vp ->
                orderedEvents += "RENDER:${state.mode}:qs=${vp.isQuickSearchOpen}"
                hCommit.renderHistory += state
                hCommit.viewportHistory += vp
            },
            onCommitAction = { act ->
                orderedEvents += "COMMIT:${act.javaClass.simpleName}"
                hCommit.commits += act
            },
        )
        probeSm.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(), searchLiveCfg,
        )
        probeSm.onEdgeTouchMove(10f + dp(24f), 1200f, 2020L)
        // Scrub up to 🔍 header near edge and lift -> opens Quick Search directly
        val scrubSearchM = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, items, 1200f, false, pixel9Screen, pixel9Density,
            mruAnchorItemIndex = hCommit.viewportHistory.last().mruAnchorItemIndex,
            isLatched = false,
            showQuickSearchHeader = true,
        )
        val scrubHeaderCy = (scrubSearchM.searchHeaderTopPx + scrubSearchM.searchHeaderBottomPx) * 0.5f
        probeSm.onEdgeTouchUp(dp(40f), scrubHeaderCy, 2040L)
        assertTrue(probeSm.isQuickSearchOpen)

        orderedEvents.clear()
        val targetApp = item("com.target.searchapp", "Target")
        probeSm.onQuickSearchAppCommitted(targetApp)
        assertFalse(probeSm.isQuickSearchOpen)
        assertEquals(SwitcherGesturePhase.IDLE, probeSm.phase)
        assertEquals(
            listOf("RENDER:HIDDEN:qs=false", "COMMIT:LaunchQuickSearchApp", "RENDER:HIDDEN:qs=false"),
            orderedEvents,
        )
    }

    @Test
    fun slidebarLongPressPopoverPersistsAcrossInitialFingerReleaseAndHandlesSplitUnsupportedBanner() {
        val pin0 = item("com.pin.zero", "Pin 0", pinned = true)
        val mru1 = item("com.mru.one", "MRU 1", pinned = false)
        val mru2 = item("com.mru.two", "MRU 2", pinned = false)
        val pair = item("com.pair.one", "Pair 1 + 2", pinned = true, secondaryPkg = "com.pair.two")
        val items = listOf(pin0, pair, mru1, mru2)
        val snap = mruSnapshot(items, foreground = null, quickSwitchTarget = mru1)

        // 1. State machine QA-3 counterexample: ACTION_DOWN -> 420 ms -> ACTION_MOVE jitter -> ACTION_UP outside popover keeps popover OPEN!
        val h = Harness()
        h.liveForegroundAppOverride = AppProfileKey("com.origin.app", 0)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(),
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(24f), 1200f, 1020L)
        h.stateMachine.onEdgeTouchUp(dp(200f), 1200f, 1040L)
        assertTrue(h.stateMachine.isLatchedInteractive)

        val metrics = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, items, 1200f, false, pixel9Screen, pixel9Density,
            mruAnchorItemIndex = h.viewportHistory.last().mruAnchorItemIndex,
            isLatched = true,
        )
        val mru1CenterY = metrics.mruViewportTopPx + metrics.itemSlotHeightPx * 0.5f
        val capCx = (metrics.capsuleLeftPx + metrics.capsuleRightPx) * 0.5f

        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, mru1CenterY, 1100L)
        h.advanceTo(1100L + 420L)
        val openedPop = h.viewportHistory.last().popoverState!!
        assertEquals(mru1.identityKey(), openedPop.targetIdentity)
        assertEquals(
            OverlayWindowFocusMode.POPOVER_BACK_FOCUSABLE,
            deriveOverlayWindowFocusMode(h.renderHistory.last(), h.viewportHistory.last()),
        )

        // Initial finger jitter + release OUTSIDE popover rect -> popover MUST remain open!
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, capCx + dp(4f), mru1CenterY + dp(2f), 1530L)
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, capCx, mru1CenterY, 1550L)
        assertNotNull(h.viewportHistory.last().popoverState)
        assertEquals(mru1.identityKey(), h.viewportHistory.last().popoverState!!.targetIdentity)
        assertEquals(
            OverlayWindowFocusMode.POPOVER_BACK_FOCUSABLE,
            deriveOverlayWindowFocusMode(h.renderHistory.last(), h.viewportHistory.last()),
        )

        // Second tap outside popover DOES dismiss popover cleanly preserving Slidebar
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, dp(360f), dp(120f), 1650L)
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, dp(360f), dp(120f), 1670L)
        assertNull(h.viewportHistory.last().popoverState)
        assertTrue(h.stateMachine.isLatchedInteractive)
        assertEquals(
            OverlayWindowFocusMode.TOUCH_INTERACTIVE,
            deriveOverlayWindowFocusMode(h.renderHistory.last(), h.viewportHistory.last()),
        )

        // Reopen popover, lift initial finger (stays open!), then tap OPEN_SPLIT_SCREEN on second touch -> propagates originForegroundApp
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, mru1CenterY, 1800L)
        h.advanceTo(1800L + 420L)
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, capCx, mru1CenterY, 2240L)
        val popSplit = h.viewportHistory.last().popoverState!!
        val popRect = SlidebarPopoverGeometryMath.computeRect(popSplit, pixel9Screen, pixel9Density)
        val splitIdx = SlidebarPopoverAction.entries.indexOf(SlidebarPopoverAction.OPEN_SPLIT_SCREEN)
        val popCx = (popRect.left + popRect.right) * 0.5f
        val splitCy = popRect.top + popRect.verticalPaddingPx + (splitIdx + 0.5f) * popRect.rowHeightPx
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, popCx, splitCy, 2300L)
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, popCx, splitCy, 2320L)

        val splitCommit = h.commits.filterIsInstance<SwitcherCommitAction.OpenItemInSplitScreen>().single()
        assertEquals(mru1.identityKey(), splitCommit.targetItem.identityKey())
        assertEquals(AppProfileKey("com.origin.app", 0), splitCommit.originForegroundApp)

        // 2. End-to-end Coordinator QA-4: fullscreen split rejection without Shizuku triggers banner feedback & aborts adjacent secondary launch
        val hCoord = Harness()
        val launchedAppsLog = mutableListOf<String>()
        val adjacentAppsLog = mutableListOf<String>()
        val confirmedAttempts = mutableListOf<Pair<AppProfileKey, AppProfileKey?>>()
        val stdPriv = object : PrivilegedController {
            override val capabilityState = PrivilegedCapabilityState.StandardOnly
            override val isForceCloseSupported = false
            override fun launchApp(packageName: String) = LaunchAppResult.Launched(false).also {
                launchedAppsLog += packageName
            }
            override fun launchApp(packageName: String, transitionMode: AppLaunchTransitionMode) =
                launchApp(packageName, transitionMode, 0, null)
            override fun launchApp(packageName: String, transitionMode: AppLaunchTransitionMode, userId: Int, activityName: String?): LaunchAppResult {
                launchedAppsLog += packageName
                return LaunchAppResult.Launched(false)
            }
            override fun launchAppAdjacent(packageName: String) = LaunchAppResult.Launched(false).also {
                adjacentAppsLog += packageName
            }
            override fun launchAppAdjacent(packageName: String, transitionMode: AppLaunchTransitionMode) =
                launchAppAdjacent(packageName, transitionMode, 0, null)
            override fun launchAppAdjacent(packageName: String, transitionMode: AppLaunchTransitionMode, userId: Int, activityName: String?): LaunchAppResult {
                adjacentAppsLog += packageName
                return LaunchAppResult.Launched(false)
            }
            override fun queryRunningPackages(): Set<String> = emptySet()
            override fun closeApp(packageName: String, taskId: Int?) = CloseAppResult.UnsupportedInStandardMode(packageName)
        }
        val coordAction = AppSwitcherActionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            globalActionPerformer = { false }, // TOGGLE_SPLIT_SCREEN rejected on Pixel 9 Android 17 fullscreen
            privilegedController = stdPriv,
        )
        val coordRenderer = NoOpSwitcherRenderer()
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = coordRenderer,
            actionCoordinator = coordAction,
            triggerRuntimeHub = hCoord.triggerHub,
            switcherRuntimeHub = hCoord.switcherHub,
            clock = hCoord.clock,
            timerScheduler = hCoord.timers,
            frameClockDriver = hCoord.frames,
            hapticPerformer = {},
            scrollerPort = hCoord.scroller,
            onDelegatedBack = { true },
            mruSnapshotProvider = { snap },
            homePackagesProvider = { emptySet() },
            liveForegroundAppProvider = { AppProfileKey("com.origin.app", 0) },
            onLaunchAttemptConfirmedApp = { pri, sec, _ -> confirmedAttempts += pri to sec },
            isSplitScreenActiveProvider = { false },
        )
        val strip = ScreenRect(0, 500, 53, 1600)
        // Open Slidebar interactive -> long press mru1 -> lift finger (keeps open) -> tap OPEN_SPLIT_SCREEN -> banner fires!
        coord.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_DOWN, 10f, 1200f, 2500L, strip, emptyList(), pixel9Screen, pixel9Density)
        coord.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_MOVE, 10f + dp(24f), 1200f, 2520L, strip, emptyList(), pixel9Screen, pixel9Density)
        coord.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_UP, dp(200f), 1200f, 2540L, strip, emptyList(), pixel9Screen, pixel9Density)
        val cMetrics = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, items, 1200f, false, pixel9Screen, pixel9Density,
            mruAnchorItemIndex = coordRenderer.lastViewportState.mruAnchorItemIndex,
            isLatched = true,
        )
        val cCapCx = (cMetrics.capsuleLeftPx + cMetrics.capsuleRightPx) * 0.5f
        val cMru1Y = cMetrics.mruViewportTopPx + cMetrics.itemSlotHeightPx * 0.5f
        val coordListener = coordRenderer.overlayTouchListener!!
        assertTrue(coordListener.onOverlayTouch(OverlayTouchListener.ACTION_DOWN, cCapCx, cMru1Y, 2600L))
        hCoord.clock.nowMs = 2600L + 420L
        hCoord.timers.advanceAndFireDue(hCoord.clock) { token, at -> coord.onTimerTick(token, at) }
        assertNotNull(coordRenderer.lastViewportState.popoverState)
        assertTrue(coordListener.onOverlayTouch(OverlayTouchListener.ACTION_UP, cCapCx, cMru1Y, 3030L))
        val cPop = coordRenderer.lastViewportState.popoverState!!
        val cPopRect = SlidebarPopoverGeometryMath.computeRect(cPop, pixel9Screen, pixel9Density)
        val cSplitCy = cPopRect.top + cPopRect.verticalPaddingPx + (splitIdx + 0.5f) * cPopRect.rowHeightPx
        val cPopCx = (cPopRect.left + cPopRect.right) * 0.5f
        assertTrue(coordListener.onOverlayTouch(OverlayTouchListener.ACTION_DOWN, cPopCx, cSplitCy, 3080L))
        assertTrue(coordListener.onOverlayTouch(OverlayTouchListener.ACTION_UP, cPopCx, cSplitCy, 3100L))
        assertTrue("Single-app adjacent launch MUST be aborted from fullscreen without Shizuku", adjacentAppsLog.isEmpty())
        assertEquals("com.mru.one", coordRenderer.lastSplitUnsupportedItem?.packageName)

        // QuickFlip onto AppPair in fullscreen without Shizuku -> launches com.pair.one only (never com.pair.two!) and fires banner!
        launchedAppsLog.clear()
        adjacentAppsLog.clear()
        confirmedAttempts.clear()
        val pairOnlySnap = mruSnapshot(listOf(pair), foreground = null, quickSwitchTarget = pair)
        val coordPairRenderer = NoOpSwitcherRenderer()
        val coordPair = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = coordPairRenderer,
            actionCoordinator = coordAction,
            triggerRuntimeHub = hCoord.triggerHub,
            switcherRuntimeHub = hCoord.switcherHub,
            clock = hCoord.clock,
            timerScheduler = hCoord.timers,
            frameClockDriver = hCoord.frames,
            hapticPerformer = {},
            scrollerPort = hCoord.scroller,
            onDelegatedBack = { true },
            mruSnapshotProvider = { pairOnlySnap },
            homePackagesProvider = { emptySet() },
            liveForegroundAppProvider = { AppProfileKey("com.origin.app", 0) },
            onLaunchAttemptConfirmedApp = { pri, sec, _ -> confirmedAttempts += pri to sec },
            isSplitScreenActiveProvider = { false },
        )
        coordPair.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN, 10f, 1200f, 3200L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordPair.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE, dp(24f), 1200f, 3215L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordPair.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP, dp(40f), 1200f, 3230L, strip, emptyList(), pixel9Screen, pixel9Density)
        assertEquals(listOf("com.pair.one"), launchedAppsLog)
        assertTrue("Secondary adjacent launch MUST be aborted from fullscreen without Shizuku", adjacentAppsLog.isEmpty())
        assertEquals("com.pair.one", coordPairRenderer.lastSplitUnsupportedItem?.packageName)
        assertEquals(listOf(AppProfileKey("com.pair.one", 0) to null), confirmedAttempts)
    }

    @Test
    fun dualSplitScreenAwarenessPrioritizesThirdAppAcrossQuickFlipSlideSlidebarAndInstantFullscreenRecovery() = runTest(StandardTestDispatcher()) {
        val appA = AppProfileKey("com.app.a", 0)
        val appB = AppProfileKey("com.app.b", 0)
        val appC = AppProfileKey("com.app.c", 0)
        val appD = AppProfileKey("com.app.d", 0)
        val itemA = item(appA.packageName, "App A", pinned = false, taskId = 1)
        val itemBUnpinned = item(appB.packageName, "App B", pinned = false, taskId = 2)
        val itemBPinned = item(appB.packageName, "App B", pinned = true, taskId = 2)
        val itemC = item(appC.packageName, "App C", pinned = false, taskId = 3)
        val itemD = item(appD.packageName, "App D", pinned = false, taskId = 4)
        val pairAB = item(appA.packageName, "A + B", pinned = true, secondaryPkg = appB.packageName, taskId = 9)

        val h = Harness()
        val launchedTargets = mutableListOf<AppProfileKey>()
        val splitDetailedEvents = mutableListOf<Triple<Boolean, AppProfileKey, AppProfileKey?>>()
        val launchOrigins = mutableListOf<Triple<AppProfileKey, AppProfileKey?, Boolean>>()
        var liveVisibleSplit: Set<AppProfileKey> = setOf(appA, appB)
        var liveFgApp: AppProfileKey? = appA
        var currentSnap = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = appA.packageName,
            // Stale quickSwitchTarget pointing at already-visible appB!
            quickSwitchTarget = itemBUnpinned,
            mruHistory = listOf(
                MruEntry(appA.packageName, lastActiveEpochMs = 4000L),
                MruEntry(appB.packageName, lastActiveEpochMs = 3000L),
                MruEntry(appC.packageName, lastActiveEpochMs = 2000L),
                MruEntry(appD.packageName, lastActiveEpochMs = 1000L),
            ),
            leftSwitcherItems = listOf(itemBUnpinned, itemC, itemD, itemA),
            rightSwitcherItems = listOf(itemBUnpinned, itemC, itemD, itemA),
            visibleSplitForegroundApps = emptySet(),
        )
        val coordinator = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = h.renderer,
            actionCoordinator = AppSwitcherActionCoordinator(
                sessionId = 1L,
                isSessionActive = { true },
                globalActionPerformer = { true },
                privilegedController = object : PrivilegedController {
                    override val capabilityState = PrivilegedCapabilityState.ShizukuReady
                    override val isForceCloseSupported = false
                    override fun tryLaunchSingleAppSplitScreenPrivileged(
                        targetPackageName: String,
                        targetActivityName: String?,
                        targetUserId: Int,
                        originPackageName: String?,
                        originUserId: Int,
                        transitionMode: AppLaunchTransitionMode,
                    ) = com.switchr.app.privileged.SingleAppPrivilegedSplitResult(
                        targetResult = LaunchAppResult.Launched(true),
                        splitConfirmed = true,
                    )
                    override fun launchApp(packageName: String) = launchApp(
                        packageName,
                        AppLaunchTransitionMode.SYSTEM_DEFAULT,
                        AppProfileKey.PERSONAL_USER_ID,
                        null,
                    )
                    override fun launchApp(packageName: String, transitionMode: AppLaunchTransitionMode) =
                        launchApp(packageName, transitionMode, AppProfileKey.PERSONAL_USER_ID, null)
                    override fun launchApp(
                        packageName: String,
                        transitionMode: AppLaunchTransitionMode,
                        userId: Int,
                        activityName: String?,
                    ): LaunchAppResult {
                        launchedTargets += AppProfileKey(packageName, userId)
                        return LaunchAppResult.Launched(false)
                    }
                    override fun launchAppAdjacent(packageName: String) = LaunchAppResult.Launched(false)
                    override fun launchAppAdjacent(packageName: String, transitionMode: AppLaunchTransitionMode) =
                        LaunchAppResult.Launched(false)
                    override fun launchAppAdjacent(
                        packageName: String,
                        transitionMode: AppLaunchTransitionMode,
                        userId: Int,
                        activityName: String?,
                    ) = LaunchAppResult.Launched(false)
                    override fun queryRunningPackages(): Set<String> = emptySet()
                    override fun closeApp(packageName: String, taskId: Int?): CloseAppResult =
                        CloseAppResult.UnsupportedInStandardMode(packageName)
                },
            ),
            triggerRuntimeHub = h.triggerHub,
            switcherRuntimeHub = h.switcherHub,
            clock = h.clock,
            timerScheduler = h.timers,
            frameClockDriver = h.frames,
            hapticPerformer = { h.haptics += it },
            scrollerPort = h.scroller,
            onDelegatedBack = { true },
            mruSnapshotProvider = { currentSnap },
            homePackagesProvider = { emptySet() },
            liveForegroundAppProvider = { liveFgApp },
            liveVisibleForegroundAppsProvider = { liveVisibleSplit },
            onSplitScreenLaunchResultDetailed = { outcome, pri, _, orig ->
                splitDetailedEvents += Triple(outcome.splitEntryConfirmed, pri, orig)
            },
            onLaunchAttemptConfirmedWithOriginApp = { pri, _, orig, _, confirmedSplit ->
                launchOrigins += Triple(pri, orig, confirmedSplit)
            },
        )

        val strip = ScreenRect(0, 500, 53, 1600)
        // 1. QuickFlip (< 80ms) while {appA, appB} are visible -> must pick appC despite stale quickSwitchTarget=itemBUnpinned!
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN, 10f, 1200f, 1000L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE, dp(24f), 1200f, 1020L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP, dp(40f), 1200f, 1045L, strip, emptyList(), pixel9Screen, pixel9Density)
        assertEquals(listOf(appC), launchedTargets)
        assertEquals(listOf(Triple(appC, appA, false)), launchOrigins)

        // 2. Slide + Dwell -> Slidebar: starts on appC, dwells at origin -> Slidebar stays focused on appC with [C, D, A, B]
        launchedTargets.clear()
        h.renderer.dismiss()
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN, 10f, 1200f, 2000L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE, dp(120f), 1200f, 2100L, strip, emptyList(), pixel9Screen, pixel9Density)
        assertEquals(appC, h.renderer.currentState.items[h.renderer.currentState.selectedIndex].primaryProfileKey)
        assertEquals(listOf(appC, appD, appA, appB), h.renderer.currentState.items.map { it.primaryProfileKey })
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE, dp(40f), 1200f, 2120L, strip, emptyList(), pixel9Screen, pixel9Density)
        h.clock.nowMs = 2120L + 330L
        h.timers.advanceAndFireDue(h.clock) { token, at -> coordinator.onTimerTick(token, at) }
        assertEquals(SwitcherMode.SLIDEBAR, h.renderer.currentState.mode)
        assertEquals(appC, h.renderer.currentState.items[h.renderer.currentState.selectedIndex].primaryProfileKey)
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP, dp(40f), 1200f, 2460L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordinator.cancelAllActive()

        // 3. Counterexample: immediate exit to Fullscreen appA BEFORE MruEngine republishes, when appB is UNPINNED
        currentSnap = currentSnap.copy(
            visibleSplitForegroundApps = setOf(appA, appB),
            leftSwitcherItems = listOf(itemC, itemD, itemA, itemBUnpinned),
            quickSwitchTarget = itemC,
        )
        liveVisibleSplit = emptySet()
        liveFgApp = appA
        launchedTargets.clear()
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN, 10f, 1200f, 3000L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE, dp(24f), 1200f, 3020L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP, dp(40f), 1200f, 3045L, strip, emptyList(), pixel9Screen, pixel9Density)
        assertEquals(listOf(appB), launchedTargets)

        // 4. Counterexample: immediate exit to Fullscreen appA BEFORE MruEngine republishes, when appB IS PINNED (recovers pinned priority via mruHistory!)
        currentSnap = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = appA.packageName,
            quickSwitchTarget = itemC,
            mruHistory = listOf(
                MruEntry(appA.packageName, lastActiveEpochMs = 4000L),
                MruEntry(appB.packageName, lastActiveEpochMs = 3000L),
                MruEntry(appC.packageName, lastActiveEpochMs = 2000L),
                MruEntry(appD.packageName, lastActiveEpochMs = 1000L),
            ),
            leftSwitcherItems = listOf(itemBPinned, itemC, itemD, itemA),
            rightSwitcherItems = listOf(itemBPinned, itemC, itemD, itemA),
            visibleSplitForegroundApps = setOf(appA, appB),
        )
        launchedTargets.clear()
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN, 10f, 1200f, 4000L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE, dp(24f), 1200f, 4020L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP, dp(40f), 1200f, 4045L, strip, emptyList(), pixel9Screen, pixel9Density)
        assertEquals(listOf(appB), launchedTargets)

        // 5. Same visible AppPair(A+B) skipped when 3rd app exists, and <= 2 fallback selects B cleanly without -1
        assertEquals(
            1,
            SwitcherStateMachine.resolveInitialSelectedIndex(
                items = listOf(pairAB, itemC, itemA, itemBUnpinned),
                originForegroundPackage = appA.packageName,
                quickSwitchTarget = itemBUnpinned,
                visibleForegroundApps = setOf(appA, appB),
            ),
        )
        assertEquals(
            0,
            SwitcherStateMachine.resolveInitialSelectedIndex(
                items = listOf(itemBUnpinned, itemA),
                originForegroundPackage = appA.packageName,
                quickSwitchTarget = itemBUnpinned,
                visibleForegroundApps = setOf(appA, appB),
            ),
        )

        // 6. Popover 3A Single-App Split from Slidebar reports (splitConfirmed=true, target, originApp) via detailed callback & confirmedSplit=true
        splitDetailedEvents.clear()
        launchOrigins.clear()
        liveVisibleSplit = emptySet()
        liveFgApp = appA
        val singleSnap = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = appA.packageName,
            quickSwitchTarget = itemC,
            leftSwitcherItems = listOf(itemC, itemA),
            rightSwitcherItems = listOf(itemC, itemA),
        )
        currentSnap = singleSnap
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_DOWN, 10f, 1200f, 5000L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_MOVE, 10f + dp(24f), 1200f, 5020L, strip, emptyList(), pixel9Screen, pixel9Density)
        coordinator.onEdgeTouch(EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_UP, dp(200f), 1200f, 5040L, strip, emptyList(), pixel9Screen, pixel9Density)
        val latchedItems = h.renderer.currentState.items
        val sMetrics = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT,
            latchedItems,
            1200f,
            false,
            pixel9Screen,
            pixel9Density,
            mruAnchorItemIndex = h.renderer.lastViewportState.mruAnchorItemIndex,
            isLatched = true,
        )
        val capCx = (sMetrics.capsuleLeftPx + sMetrics.capsuleRightPx) * 0.5f
        val anchorIdx = latchedItems.indexOfFirst { it.primaryProfileKey == appC }
        assertTrue(anchorIdx >= 0)
        val anchorDisplayPos = sMetrics.itemIndexToMruDisplayPos[anchorIdx]
        assertTrue(anchorDisplayPos >= 0)
        val item0Y = sMetrics.mruViewportTopPx +
            (anchorDisplayPos + 0.5f) * sMetrics.itemSlotHeightPx -
            h.renderer.lastViewportState.scrollOffsetPx
        val overlayListener = h.renderer.overlayTouchListener!!
        assertTrue(overlayListener.onOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, item0Y, 5100L))
        h.clock.nowMs = 5100L + 420L
        h.timers.advanceAndFireDue(h.clock) { token, at -> coordinator.onTimerTick(token, at) }
        assertTrue(overlayListener.onOverlayTouch(OverlayTouchListener.ACTION_UP, capCx, item0Y, 5530L))
        val popState = h.renderer.lastViewportState.popoverState!!
        val popRect = SlidebarPopoverGeometryMath.computeRect(popState, pixel9Screen, pixel9Density)
        val splitActionIdx = SlidebarPopoverAction.entries.indexOf(SlidebarPopoverAction.OPEN_SPLIT_SCREEN)
        val splitCy = popRect.top + popRect.verticalPaddingPx + (splitActionIdx + 0.5f) * popRect.rowHeightPx
        val popCx = (popRect.left + popRect.right) * 0.5f
        assertTrue(overlayListener.onOverlayTouch(OverlayTouchListener.ACTION_DOWN, popCx, splitCy, 5580L))
        assertTrue(overlayListener.onOverlayTouch(OverlayTouchListener.ACTION_UP, popCx, splitCy, 5600L))
        assertEquals(listOf(Triple(true, appC, appA)), splitDetailedEvents)
        assertEquals(listOf(Triple(appC, appA, true)), launchOrigins)
    }

    @Test
    fun tkt017DiagonalDownBackPolarClassificationQuickFlickAndLivenessCounterexamples() {
        val items = sampleItems(5)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])

        // 1. Happy path LEFT & RIGHT via SwitcherSessionCoordinator: 48 deg pull >= 48 dp -> HIDDEN, tick strictly before BACK, spring return
        for (edge in listOf(EdgeSide.LEFT, EdgeSide.RIGHT)) {
            val h = Harness()
            val coordRenderer = NoOpSwitcherRenderer()
            val coord = SwitcherSessionCoordinator(
                sessionId = 1L,
                isSessionActive = { true },
                renderer = coordRenderer,
                actionCoordinator = h.actionCoordinator,
                triggerRuntimeHub = h.triggerHub,
                switcherRuntimeHub = h.switcherHub,
                clock = h.clock,
                timerScheduler = h.timers,
                frameClockDriver = h.frames,
                hapticPerformer = { cue ->
                    h.orderedEvents += "HAPTIC:${cue.name}"
                    h.haptics += cue
                },
                scrollerPort = h.scroller,
                onDelegatedBack = { true },
                mruSnapshotProvider = { snap },
                homePackagesProvider = { emptySet() },
            )
            val cfg = SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = true)
            coord.onSwitcherConfigUpdated(cfg)
            val strip = if (edge == EdgeSide.LEFT) ScreenRect(0, 500, 53, 1800) else ScreenRect(1027, 500, 1080, 1800)
            val startX = if (edge == EdgeSide.LEFT) 10f else 1070f
            val dir = if (edge == EdgeSide.LEFT) 1f else -1f
            val downY = 1200f

            assertTrue(
                coord.onEdgeTouch(
                    edge, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                    startX, downY, 1000L, strip, emptyList(), pixel9Screen, pixel9Density,
                ),
            )
            val rad48 = Math.toRadians(48.0)
            // Step 1: R = 24 dp -> engages diagonal back keeping Slide HIDDEN (0 Live Switch, 0 QuickFlip)
            val dx24 = dp(24f) * cos(rad48).toFloat()
            val dy24 = dp(24f) * sin(rad48).toFloat()
            coord.onEdgeTouch(
                edge, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
                startX + dir * dx24, downY + dy24, 1100L, strip, emptyList(), pixel9Screen, pixel9Density,
            )
            assertEquals(SwitcherMode.HIDDEN, coordRenderer.currentState.mode)
            assertTrue(coordRenderer.lastDelegatedBackState.isActive)
            assertFalse(coordRenderer.lastDelegatedBackState.isArmed)
            assertTrue(coordRenderer.lastDelegatedBackState.progress in 0.25f..0.55f)
            assertTrue(h.liveSwitches.isEmpty())

            // Step 2: R = 52 dp -> progress == 1.0f, armed, single DELEGATED_BACK_TICK
            val dx52 = dp(52f) * cos(rad48).toFloat()
            val dy52 = dp(52f) * sin(rad48).toFloat()
            coord.onEdgeTouch(
                edge, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
                startX + dir * dx52, downY + dy52, 1220L, strip, emptyList(), pixel9Screen, pixel9Density,
            )
            assertEquals(SwitcherMode.HIDDEN, coordRenderer.currentState.mode)
            assertTrue(coordRenderer.lastDelegatedBackState.isActive)
            assertTrue(coordRenderer.lastDelegatedBackState.isArmed)
            assertEquals(1f, coordRenderer.lastDelegatedBackState.progress, 0.001f)
            assertEquals(1, h.haptics.count { it == SwitcherHapticCue.DELEGATED_BACK_TICK })

            // Step 3: Release -> BACK committed, telemetry incremented, 120 Hz return spring returns to 0f
            coord.onEdgeTouch(
                edge, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
                startX + dir * dx52, downY + dy52, 1260L, strip, emptyList(), pixel9Screen, pixel9Density,
            )
            assertEquals(listOf(SystemGlobalAction.BACK), h.globalActions)
            assertTrue(h.quickFlips.isEmpty())
            assertTrue(h.liveSwitches.isEmpty())
            assertEquals(1, h.switcherHub.telemetryFlow.value.delegatedBackCommits)
            assertEquals(0, h.switcherHub.telemetryFlow.value.delegatedBackCancels)
            assertTrue(h.frames.isRunning)
            h.frames.stepFrames(60, stepNanos = 8_333_333L)
            assertFalse(h.frames.isRunning)
            assertFalse(coordRenderer.lastDelegatedBackState.isActive)
            assertEquals(0f, coordRenderer.lastDelegatedBackState.progress, 0.001f)
        }

        // 2. Quick Diagonal Flick (45 deg, 28 dp in 90 ms) AND 2-sample flick + short 23 dp counterexample
        val hFlick = Harness()
        val flickCfg = SwitcherConfig(quickFlipEnabled = true)
        hFlick.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), flickCfg,
        )
        val dx20 = dp(20f)
        hFlick.stateMachine.onEdgeTouchMove(10f + dx20, 1200f + dx20, 1045L) // R = 28.28 dp
        hFlick.stateMachine.onEdgeTouchUp(10f + dx20, 1200f + dx20, 1090L)
        assertEquals(listOf(SystemGlobalAction.BACK), hFlick.globalActions)
        assertTrue(hFlick.quickFlips.isEmpty())
        val tickPos = hFlick.orderedEvents.indexOf("HAPTIC:DELEGATED_BACK_TICK")
        val commitPos = hFlick.orderedEvents.indexOf("COMMIT_GLOBAL:BACK")
        assertTrue(tickPos >= 0 && commitPos > tickPos)

        // 2-sample flick: short move R=10 dp -> UP at R=28.28 dp, 45 deg, 45 ms -> BACK with 0 QuickFlip
        val h2Sample = Harness()
        h2Sample.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(), flickCfg,
        )
        h2Sample.stateMachine.onEdgeTouchMove(10f + dp(7f), 1200f + dp(7f), 2020L)
        h2Sample.stateMachine.onEdgeTouchUp(10f + dp(20f), 1200f + dp(20f), 2045L)
        assertEquals(listOf(SystemGlobalAction.BACK), h2Sample.globalActions)
        assertTrue(h2Sample.quickFlips.isEmpty())
        assertTrue(h2Sample.haptics.contains(SwitcherHapticCue.DELEGATED_BACK_TICK))

        // Zero-move 2-sample flick: DOWN -> UP directly at (20 dp, 20 dp) in 45 ms -> BACK with 0 QuickFlip
        val hZeroMove = Harness()
        hZeroMove.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 2500L, pixel9Screen, pixel9Density, snap, emptySet(), flickCfg,
        )
        hZeroMove.stateMachine.onEdgeTouchUp(10f + dp(20f), 1200f + dp(20f), 2545L)
        assertEquals(listOf(SystemGlobalAction.BACK), hZeroMove.globalActions)
        assertTrue(hZeroMove.quickFlips.isEmpty())

        // Counterexample short 2-sample diagonal (R=23 dp < 24 dp, theta=36 deg, inwardDx=18.6 dp >= 18 dp) -> cancels with 0 BACK and 0 QuickFlip
        val hShort2Sample = Harness()
        val r23 = dp(23f)
        val rad36 = Math.toRadians(36.0)
        hShort2Sample.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 3000L, pixel9Screen, pixel9Density, snap, emptySet(), flickCfg,
        )
        hShort2Sample.stateMachine.onEdgeTouchUp(
            10f + r23 * cos(rad36).toFloat(),
            1200f + r23 * sin(rad36).toFloat(),
            3045L,
        )
        assertTrue(hShort2Sample.globalActions.isEmpty())
        assertTrue(hShort2Sample.quickFlips.isEmpty())
        assertEquals(SwitcherGesturePhase.IDLE, hShort2Sample.stateMachine.phase)

        // 3. Liveness counterexample in R < 18 dp with dy > 2 dp: (16 dp, 4 dp) with 120 Hz jitter keeps single-shot timer & wakes at 81 ms
        val hJitter = Harness()
        hJitter.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 4000L, pixel9Screen, pixel9Density, snap, emptySet(), flickCfg,
        )
        hJitter.stateMachine.onEdgeTouchMove(10f + dp(16f), 1200f + dp(4f), 4020L)
        assertEquals(SwitcherGesturePhase.EDGE_TRACKING, hJitter.stateMachine.phase)
        assertEquals(4081L, hJitter.timers.scheduledTime(TimerToken.QUICK_FLIP_HOLD))
        hJitter.stateMachine.onEdgeTouchMove(10f + dp(16.1f), 1200f + dp(4.1f), 4040L)
        hJitter.stateMachine.onEdgeTouchMove(10f + dp(15.9f), 1200f + dp(3.9f), 4065L)
        assertEquals(4081L, hJitter.timers.scheduledTime(TimerToken.QUICK_FLIP_HOLD))
        assertEquals(SwitcherGesturePhase.EDGE_TRACKING, hJitter.stateMachine.phase)
        hJitter.advanceTo(4081L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, hJitter.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDE, hJitter.renderer.currentState.mode)
        hJitter.stateMachine.onEdgeTouchCancel()

        // Fast flick releasing at (19 dp, 4 dp) in < 80 ms still fires 1A QuickFlip
        val hLowAngleFlip = Harness()
        hLowAngleFlip.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 4500L, pixel9Screen, pixel9Density, snap, emptySet(), flickCfg,
        )
        hLowAngleFlip.stateMachine.onEdgeTouchMove(10f + dp(16f), 1200f + dp(4f), 4520L)
        hLowAngleFlip.stateMachine.onEdgeTouchUp(10f + dp(19f), 1200f + dp(4f), 4560L)
        assertEquals(1, hLowAngleFlip.quickFlips.size)
        assertTrue(hLowAngleFlip.globalActions.isEmpty())

        // 4. Steep valid diagonal 76 deg (70.53..82 deg): waits in HIDDEN at R=18..22 dp (< 6 dp inwardDx), latches at R=28 dp, arms at R=50 dp
        val hSteep = Harness()
        val rad76 = Math.toRadians(76.0)
        hSteep.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 5000L, pixel9Screen, pixel9Density, snap, emptySet(), flickCfg,
        )
        for (rDp in listOf(18f, 22f)) {
            hSteep.stateMachine.onEdgeTouchMove(
                10f + dp(rDp) * cos(rad76).toFloat(),
                1200f + dp(rDp) * sin(rad76).toFloat(),
                5020L + rDp.toLong(),
            )
            assertEquals(SwitcherGesturePhase.EDGE_TRACKING, hSteep.stateMachine.phase)
            assertEquals(SwitcherMode.HIDDEN, hSteep.renderer.currentState.mode)
            assertFalse(hSteep.renderer.lastDelegatedBackState.isActive)
        }
        hSteep.stateMachine.onEdgeTouchMove(
            10f + dp(28f) * cos(rad76).toFloat(),
            1200f + dp(28f) * sin(rad76).toFloat(),
            5060L,
        )
        assertTrue(hSteep.renderer.lastDelegatedBackState.isActive)
        hSteep.stateMachine.onEdgeTouchMove(
            10f + dp(50f) * cos(rad76).toFloat(),
            1200f + dp(50f) * sin(rad76).toFloat(),
            5180L,
        )
        assertTrue(hSteep.renderer.lastDelegatedBackState.isArmed)
        assertEquals(1f, hSteep.renderer.lastDelegatedBackState.progress, 0.001f)
        hSteep.stateMachine.onEdgeTouchUp(
            10f + dp(50f) * cos(rad76).toFloat(),
            1200f + dp(50f) * sin(rad76).toFloat(),
            5200L,
        )
        assertEquals(listOf(SystemGlobalAction.BACK), hSteep.globalActions)

        // 5. Counterexample horizontalTrackingLocked set with inwardDx < 14 dp for high theta_min (55 deg & 60 deg) -> no deadlock; L-turn down cancels
        val hLock55 = Harness()
        val rad46 = Math.toRadians(46.0)
        hLock55.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 6000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(diagonalMinAngleDeg = 55f, quickFlipEnabled = false),
        )
        hLock55.stateMachine.onEdgeTouchMove(
            10f + dp(19f) * cos(rad46).toFloat(),
            1200f + dp(19f) * sin(rad46).toFloat(),
            6020L,
        )
        assertEquals(SwitcherGesturePhase.EDGE_TRACKING, hLock55.stateMachine.phase)
        hLock55.stateMachine.onEdgeTouchMove(
            10f + dp(30f) * cos(rad46).toFloat(),
            1200f + dp(30f) * sin(rad46).toFloat(),
            6100L,
        )
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, hLock55.stateMachine.phase)
        hLock55.stateMachine.onEdgeTouchCancel()

        // High theta_min = 60f, theta = 56 deg (exceeds MAX_DRIFT_RATIO=1.35f, below 60 deg): R=25 dp (dx=13.98 dp) -> R=30 dp -> SLIDE_ACTIVE!
        val hLock60 = Harness()
        val rad56 = Math.toRadians(56.0)
        hLock60.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 6500L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(diagonalMinAngleDeg = 60f, quickFlipEnabled = false),
        )
        hLock60.stateMachine.onEdgeTouchMove(
            10f + dp(25f) * cos(rad56).toFloat(),
            1200f + dp(25f) * sin(rad56).toFloat(),
            6520L,
        )
        assertEquals(SwitcherGesturePhase.EDGE_TRACKING, hLock60.stateMachine.phase)
        hLock60.stateMachine.onEdgeTouchMove(
            10f + dp(30f) * cos(rad56).toFloat(),
            1200f + dp(30f) * sin(rad56).toFloat(),
            6600L,
        )
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, hLock60.stateMachine.phase)
        hLock60.stateMachine.onEdgeTouchCancel()

        // L-turn down after horizontalTrackingLocked=true cancels cleanly instead of staying stuck
        val hLTurn = Harness()
        hLTurn.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 7000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(diagonalMinAngleDeg = 55f, quickFlipEnabled = false),
        )
        hLTurn.stateMachine.onEdgeTouchMove(
            10f + dp(19f) * cos(rad46).toFloat(),
            1200f + dp(19f) * sin(rad46).toFloat(),
            7020L,
        )
        hLTurn.stateMachine.onEdgeTouchMove(10f + dp(13f), 1200f + dp(40f), 7050L)
        assertEquals(SwitcherGesturePhase.IDLE, hLTurn.stateMachine.phase)
    }

    @Test
    fun tkt017DiagonalDownBackCounterexamplesFlatteningHysteresisMicroBandClampingAnd1C() {
        val items = sampleItems(5)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[1])
        val cfg = SwitcherConfig(liveSwitchingEnabled = true, quickFlipEnabled = true)

        // 1. Flattening attenuation in Caso A: latch at (14 dp, 14 dp) -> flatten to (55 dp, 4 dp) -> progress drops to 0f, cancels with 0 BACK / 0 Slide
        val hFlatten = Harness()
        hFlatten.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(), cfg,
        )
        hFlatten.stateMachine.onEdgeTouchMove(10f + dp(14f), 1200f + dp(14f), 1020L)
        assertTrue(hFlatten.delegatedBackHistory.last().isActive)
        hFlatten.stateMachine.onEdgeTouchMove(10f + dp(55f), 1200f + dp(4f), 1060L)
        assertFalse(hFlatten.delegatedBackHistory.last().isArmed)
        assertEquals(0f, hFlatten.delegatedBackHistory.last().progress, 0.001f)
        hFlatten.stateMachine.onEdgeTouchUp(10f + dp(55f), 1200f + dp(4f), 1120L)
        assertTrue(hFlatten.globalActions.isEmpty())
        assertTrue(hFlatten.renderHistory.none { it.mode == SwitcherMode.SLIDE })
        assertTrue(hFlatten.telemetryEvents.contains(TelemetryCounterKind.DIAGONAL_BACK_CANCEL))

        // 2. Hysteresis < 72% beats Quick Flick window (<= 160 ms, >= 24 dp): arm at 52 dp (60 ms) -> retreat to 26 dp (120 ms) -> 0 BACK, cancel incremented
        val hHyst = Harness()
        val coordRenderer = NoOpSwitcherRenderer()
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = coordRenderer,
            actionCoordinator = hHyst.actionCoordinator,
            triggerRuntimeHub = hHyst.triggerHub,
            switcherRuntimeHub = hHyst.switcherHub,
            clock = hHyst.clock,
            timerScheduler = hHyst.timers,
            frameClockDriver = hHyst.frames,
            hapticPerformer = { hHyst.haptics += it },
            scrollerPort = hHyst.scroller,
            onDelegatedBack = { true },
            mruSnapshotProvider = { snap },
            homePackagesProvider = { emptySet() },
        )
        coord.onSwitcherConfigUpdated(cfg)
        val strip = ScreenRect(0, 500, 53, 1800)
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
            10f, 1200f, 2000L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            10f + dp(37f), 1200f + dp(37f), 2060L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        assertTrue(coordRenderer.lastDelegatedBackState.isArmed)
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            10f + dp(18.5f), 1200f + dp(18.5f), 2120L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        assertFalse(coordRenderer.lastDelegatedBackState.isArmed)
        assertTrue(coordRenderer.lastDelegatedBackState.progress < SwitcherStateMachine.DIAGONAL_DISARM_HYSTERESIS_PROGRESS)
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            10f + dp(18.5f), 1200f + dp(18.5f), 2130L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        assertTrue(hHyst.globalActions.isEmpty())
        assertEquals(0, hHyst.switcherHub.telemetryFlow.value.delegatedBackCommits)
        assertEquals(1, hHyst.switcherHub.telemetryFlow.value.delegatedBackCancels)

        // 3. Anti-scroll vertical filter (> 82 deg): (4 dp, 50 dp) cancels immediately at R >= 18 dp with 0 arrow, 0 Slide, 0 BACK
        val hVert = Harness()
        hVert.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 3000L, pixel9Screen, pixel9Density, snap, emptySet(), cfg,
        )
        hVert.stateMachine.onEdgeTouchMove(10f + dp(4f), 1200f + dp(50f), 3020L)
        assertEquals(SwitcherGesturePhase.IDLE, hVert.stateMachine.phase)
        assertTrue(hVert.delegatedBackHistory.isEmpty())
        assertTrue(hVert.renderHistory.none { it.mode == SwitcherMode.SLIDE })
        assertTrue(hVert.globalActions.isEmpty())

        // 4. Micro-band (30..36 deg at R=20 dp, theta=33 deg): stays HIDDEN; curve to 40 deg -> Back; flatten to 25 deg -> Slide; pause > 81 ms -> Slide
        val rad33 = Math.toRadians(33.0)
        val rad40 = Math.toRadians(40.0)
        val rad25 = Math.toRadians(25.0)

        val hBandCurve = Harness()
        hBandCurve.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 4000L, pixel9Screen, pixel9Density, snap, emptySet(), cfg,
        )
        hBandCurve.stateMachine.onEdgeTouchMove(
            10f + dp(20f) * cos(rad33).toFloat(),
            1200f + dp(20f) * sin(rad33).toFloat(),
            4020L,
        )
        assertEquals(SwitcherGesturePhase.EDGE_TRACKING, hBandCurve.stateMachine.phase)
        assertTrue(hBandCurve.delegatedBackHistory.isEmpty())
        hBandCurve.stateMachine.onEdgeTouchMove(
            10f + dp(26f) * cos(rad40).toFloat(),
            1200f + dp(26f) * sin(rad40).toFloat(),
            4050L,
        )
        assertTrue(hBandCurve.delegatedBackHistory.last().isActive)
        hBandCurve.stateMachine.onEdgeTouchCancel()
        assertTrue(hBandCurve.telemetryEvents.contains(TelemetryCounterKind.DIAGONAL_BACK_CANCEL))

        val hBandFlat = Harness()
        hBandFlat.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 4200L, pixel9Screen, pixel9Density, snap, emptySet(), cfg,
        )
        hBandFlat.stateMachine.onEdgeTouchMove(
            10f + dp(20f) * cos(rad33).toFloat(),
            1200f + dp(20f) * sin(rad33).toFloat(),
            4220L,
        )
        hBandFlat.stateMachine.onEdgeTouchMove(
            10f + dp(26f) * cos(rad25).toFloat(),
            1200f + dp(26f) * sin(rad25).toFloat(),
            4300L,
        )
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, hBandFlat.stateMachine.phase)
        hBandFlat.stateMachine.onEdgeTouchCancel()

        val hBandWait = Harness()
        hBandWait.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 4500L, pixel9Screen, pixel9Density, snap, emptySet(), cfg,
        )
        hBandWait.stateMachine.onEdgeTouchMove(
            10f + dp(20f) * cos(rad33).toFloat(),
            1200f + dp(20f) * sin(rad33).toFloat(),
            4520L,
        )
        hBandWait.advanceTo(4581L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, hBandWait.stateMachine.phase)
        hBandWait.stateMachine.onEdgeTouchCancel()

        // 5. Bottom chin clamping: downRawY = bottom - 22 dp with diagonalBackCommitDistanceDp = 64f -> reaches 1.0f and executes BACK
        val hBottom = Harness()
        val downBottomY = pixel9Screen.bottom - dp(22f)
        hBottom.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, downBottomY, 5000L, pixel9Screen, pixel9Density, snap, emptySet(),
            cfg.copy(diagonalBackCommitDistanceDp = 64f),
        )
        hBottom.stateMachine.onEdgeTouchMove(10f + dp(14f), downBottomY + dp(14f), 5040L)
        assertTrue(hBottom.delegatedBackHistory.last().isActive)
        hBottom.stateMachine.onEdgeTouchMove(10f + dp(26f), downBottomY + dp(16f), 5100L)
        assertEquals(1f, hBottom.delegatedBackHistory.last().progress, 0.001f)
        assertTrue(hBottom.delegatedBackHistory.last().isArmed)
        hBottom.stateMachine.onEdgeTouchUp(10f + dp(26f), downBottomY + dp(16f), 5120L)
        assertEquals(listOf(SystemGlobalAction.BACK), hBottom.globalActions)

        // 6. EdgeRole.SLIDEBAR 1C policy: false -> opens Slidebar (0 BACK); true -> executes BACK (0 Slidebar)
        val rad50 = Math.toRadians(50.0)
        val hBarDefault = Harness()
        hBarDefault.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 6000L, pixel9Screen, pixel9Density, snap, emptySet(),
            cfg.copy(diagonalGestureApplyOnSlidebarEdge = false),
        )
        hBarDefault.stateMachine.onEdgeTouchMove(
            10f + dp(35f) * cos(rad50).toFloat(),
            1200f + dp(35f) * sin(rad50).toFloat(),
            6040L,
        )
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, hBarDefault.stateMachine.phase)
        assertTrue(hBarDefault.globalActions.isEmpty())
        hBarDefault.stateMachine.onEdgeTouchCancel()

        val hBarOptIn = Harness()
        hBarOptIn.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 6500L, pixel9Screen, pixel9Density, snap, emptySet(),
            cfg.copy(diagonalGestureApplyOnSlidebarEdge = true),
        )
        hBarOptIn.stateMachine.onEdgeTouchMove(
            10f + dp(55f) * cos(rad50).toFloat(),
            1200f + dp(55f) * sin(rad50).toFloat(),
            6580L,
        )
        assertTrue(hBarOptIn.delegatedBackHistory.last().isArmed)
        hBarOptIn.stateMachine.onEdgeTouchUp(
            10f + dp(55f) * cos(rad50).toFloat(),
            1200f + dp(55f) * sin(rad50).toFloat(),
            6620L,
        )
        assertEquals(listOf(SystemGlobalAction.BACK), hBarOptIn.globalActions)
        assertTrue(hBarOptIn.renderHistory.none { it.mode == SwitcherMode.SLIDEBAR })

        // 7. Zero regressions: horizontal QuickFlip, Slide natural thumb drop, and Swipe Down HOME (+154 dp) after SLIDE_ACTIVE
        val hReg = Harness()
        hReg.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 400f, 7000L, pixel9Screen, pixel9Density, snap, emptySet(),
            cfg.copy(quickFlipEnabled = false),
        )
        hReg.stateMachine.onEdgeTouchMove(dp(120f), 400f, 7020L)
        hReg.stateMachine.onEdgeTouchMove(dp(120f), 400f + dp(154f), 7060L)
        hReg.stateMachine.onEdgeTouchUp(dp(120f), 400f + dp(154f), 7080L)
        assertEquals(listOf(SystemGlobalAction.HOME), hReg.globalActions)
    }

    @Test
    fun tkt017DirectExpandedLatchedSlidebarAndEdgeTouchStreamIsolation() {
        val items = sampleItems(20, pinnedCount = 2)
        val snap = mruSnapshot(items, foreground = "com.app.item0", quickSwitchTarget = items[2])
        val directCfg = SwitcherConfig(
            slidebarOpenDirectlyExpanded = true,
            liveSwitchingEnabled = true,
            quickFlipEnabled = false,
            slidebarQuickSearchEnabled = true,
        )

        // 1. Coordinator end-to-end via EDGE_DWELL (320 ms): enters SLIDEBAR latched directly (216 dp, TOUCH_INTERACTIVE) and ignores remaining opening finger stream
        val h = Harness()
        val coordRenderer = NoOpSwitcherRenderer()
        val coord = SwitcherSessionCoordinator(
            sessionId = 1L,
            isSessionActive = { true },
            renderer = coordRenderer,
            actionCoordinator = h.actionCoordinator,
            triggerRuntimeHub = h.triggerHub,
            switcherRuntimeHub = h.switcherHub,
            clock = h.clock,
            timerScheduler = h.timers,
            frameClockDriver = h.frames,
            hapticPerformer = { h.haptics += it },
            scrollerPort = h.scroller,
            onDelegatedBack = { true },
            mruSnapshotProvider = { snap },
            homePackagesProvider = { emptySet() },
        )
        coord.onSwitcherConfigUpdated(directCfg)
        val strip = ScreenRect(0, 500, 53, 1800)

        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_DOWN,
                10f, 1200f, 1000L, strip, emptyList(), pixel9Screen, pixel9Density,
            ),
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            dp(120f), 1200f, 1020L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        // Return to origin wall and complete dwell -> opens latched directly!
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            dp(70f), 1200f, 1040L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        h.clock.nowMs = 1040L + SwitcherStateMachine.DWELL_COMPLETE_MS
        h.timers.advanceAndFireDue(h.clock) { token, at -> coord.onTimerTick(token, at) }

        assertEquals(SwitcherMode.SLIDEBAR, coordRenderer.currentState.mode)
        assertTrue(coordRenderer.lastViewportState.isLatchedInteractive)
        assertTrue(coordRenderer.isOverlayInteractive)
        assertEquals(
            OverlayWindowFocusMode.TOUCH_INTERACTIVE,
            deriveOverlayWindowFocusMode(coordRenderer.currentState, coordRenderer.lastViewportState),
        )
        assertEquals(
            dp(SlidebarGeometryMath.LATCHED_CAPSULE_WIDTH_DP),
            coordRenderer.lastViewportState.capsuleRightPx - coordRenderer.lastViewportState.capsuleLeftPx,
            0.5f,
        )
        assertFalse(h.timers.isScheduled(TimerToken.LIVE_SWITCH_DEBOUNCE))

        val selBeforeDrag = coordRenderer.currentState.selectedIndex
        val scrollBeforeDrag = coordRenderer.lastViewportState.scrollOffsetPx

        // Remaining finger drags +300 px into bottom auto-scroll zone and lifts -> ZERO auto-scroll, ZERO selection change, ZERO launch, bar stays open
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_MOVE,
            dp(70f), 1200f + 300f, 1400L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDE, OverlayTouchListener.ACTION_UP,
            dp(70f), 1200f + 300f, 1430L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        assertEquals(SwitcherMode.SLIDEBAR, coordRenderer.currentState.mode)
        assertTrue(coordRenderer.lastViewportState.isLatchedInteractive)
        assertEquals(selBeforeDrag, coordRenderer.currentState.selectedIndex)
        assertEquals(scrollBeforeDrag, coordRenderer.lastViewportState.scrollOffsetPx, 0.001f)
        assertFalse(h.frames.isRunning)
        assertTrue(h.launchedApps.isEmpty())

        // Latched interactions: onOverlayBackPressed closes cleanly
        assertTrue(coord.onOverlayBackPressed())
        assertEquals(SwitcherMode.HIDDEN, coordRenderer.currentState.mode)
        assertFalse(coordRenderer.isOverlayInteractive)

        // 2. Direct opening via EdgeRole.SLIDEBAR + multi-touch interleaving counterexample:
        //    Second finger dismisses Slidebar BEFORE opening finger lifts -> late ACTION_MOVE / ACTION_UP of opening finger do nothing!
        h.launchedApps.clear()
        h.liveSwitches.clear()
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_DOWN,
                10f, 1200f, 2000L, strip, emptyList(), pixel9Screen, pixel9Density,
            ),
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_MOVE,
            10f + dp(20f), 1200f, 2020L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        assertEquals(SwitcherMode.SLIDEBAR, coordRenderer.currentState.mode)
        assertTrue(coordRenderer.lastViewportState.isLatchedInteractive)

        val vp2 = coordRenderer.lastViewportState
        val listener = coordRenderer.overlayTouchListener!!
        // Tap outside capsule with second finger BEFORE opening finger sends ACTION_UP
        assertTrue(listener.onOverlayTouch(OverlayTouchListener.ACTION_DOWN, dp(300f), 1200f, 2040L))
        assertEquals(SwitcherMode.HIDDEN, coordRenderer.currentState.mode)
        assertFalse(coord.isGestureActive)
        assertFalse(coordRenderer.isOverlayInteractive)

        // Now late ACTION_MOVE and ACTION_UP from the original opening finger arrive -> discarded cleanly!
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_MOVE,
                10f + dp(40f), 1400f, 2060L, strip, emptyList(), pixel9Screen, pixel9Density,
            ),
        )
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_UP,
                10f + dp(40f), 1400f, 2080L, strip, emptyList(), pixel9Screen, pixel9Density,
            ),
        )
        assertEquals(SwitcherMode.HIDDEN, coordRenderer.currentState.mode)
        assertTrue(h.launchedApps.isEmpty())

        // Fresh subsequent touch opens normally and allows tap Home / Popover 3A / Quick Search 3C
        assertTrue(
            coord.onEdgeTouch(
                EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_DOWN,
                10f, 1200f, 3000L, strip, emptyList(), pixel9Screen, pixel9Density,
            ),
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_MOVE,
            10f + dp(20f), 1200f, 3020L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        coord.onEdgeTouch(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, OverlayTouchListener.ACTION_UP,
            10f + dp(20f), 1200f, 3040L, strip, emptyList(), pixel9Screen, pixel9Density,
        )
        assertTrue(coordRenderer.lastViewportState.isLatchedInteractive)
        val capCx = (vp2.capsuleLeftPx + vp2.capsuleRightPx) * 0.5f
        val homeY = vp2.capsuleBottomPx - dp(10f)
        assertTrue(listener.onOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, homeY, 3100L))
        assertTrue(listener.onOverlayTouch(OverlayTouchListener.ACTION_UP, capCx, homeY, 3120L))
        assertEquals(listOf(SystemGlobalAction.HOME), h.globalActions)
    }

    @Test
    fun tkt017ContinuousSlidebarAnchorAlignmentAntiPhantomAutoScrollAndCodecRollback() = runTest {
        // 1. Finger anchor alignment in both long list (25 items, maxScrollPx > 0) and short list (5 items, maxScrollPx == 0),
        //    plus bottomUpOrder = false/true, plus EDGE_DWELL where openRawY != downRawY!
        val longItems = sampleItems(25, pinnedCount = 3)
        val shortItems = sampleItems(5, pinnedCount = 1)
        val scrollerPort = DeterministicInertialScroller(FakeClock(1000L))
        val scrollEngine = SlidebarScrollEngine(scrollerPort)

        for (bottomUp in listOf(false, true)) {
            for (items in listOf(longItems, shortItems)) {
                val baseM = SlidebarGeometryMath.computeMetrics(
                    edge = EdgeSide.LEFT,
                    items = items,
                    anchorY = 1200f,
                    bottomUpOrder = bottomUp,
                    screenBounds = pixel9Screen,
                    density = pixel9Density,
                    mruAnchorItemIndex = if (items === longItems) 5 else 2,
                )
                val probeYs = listOf(
                    baseM.mruViewportTopPx + dp(24f),
                    (baseM.mruViewportTopPx + baseM.mruViewportBottomPx) * 0.5f,
                    baseM.mruViewportBottomPx - dp(24f),
                )
                val anchorIdx = if (items === longItems) 5 else 2
                for (openY in probeYs) {
                    scrollEngine.recomputeLayout(
                        edge = EdgeSide.LEFT,
                        items = items,
                        anchorY = openY,
                        bottomUpOrder = bottomUp,
                        screenBounds = pixel9Screen,
                        density = pixel9Density,
                        resetScroll = true,
                        mruAnchorItemIndex = anchorIdx,
                    )
                    val hit = scrollEngine.hitTestContinuous(openY)
                    assertEquals(
                        "Expected MRU anchor under finger at openY=$openY (mruCount=${baseM.mruCount}, bottomUp=$bottomUp)",
                        anchorIdx,
                        hit.selectedIndex,
                    )
                }
            }
        }

        // EDGE_DWELL where openRawY != downRawY: down at 1200f, dwell at mruViewportTopPx + 24 dp -> renderState.anchorY == openRawY & aligned under finger
        val longSnap = mruSnapshot(longItems, foreground = "com.app.item0", quickSwitchTarget = longItems[5])
        val baseLongM = SlidebarGeometryMath.computeMetrics(
            EdgeSide.LEFT, longItems, 1200f, false, pixel9Screen, pixel9Density, mruAnchorItemIndex = 5,
        )
        val dwellOpenY = baseLongM.mruViewportTopPx + dp(24f)
        val hDwell = Harness()
        hDwell.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, longSnap, emptySet(),
            SwitcherConfig(quickFlipEnabled = false),
        )
        hDwell.stateMachine.onEdgeTouchMove(dp(110f), 1200f, 1020L)
        hDwell.stateMachine.onEdgeTouchMove(dp(70f), 1200f, 1040L)
        hDwell.stateMachine.onEdgeTouchMove(dp(70f), dwellOpenY, 1060L)
        hDwell.advanceTo(1060L + SwitcherStateMachine.DWELL_COMPLETE_MS)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, hDwell.stateMachine.phase)
        assertEquals(dwellOpenY, hDwell.renderer.currentState.anchorY, 0.01f)
        assertEquals(5, hDwell.stateMachine.selectedIndex)
        val verifyEngine = SlidebarScrollEngine(DeterministicInertialScroller(FakeClock(1000L)))
        verifyEngine.recomputeLayout(
            EdgeSide.LEFT, longItems, hDwell.renderer.currentState.anchorY, false, pixel9Screen, pixel9Density,
            resetScroll = true, mruAnchorItemIndex = hDwell.viewportHistory.last().mruAnchorItemIndex,
        )
        assertEquals(5, verifyEngine.hitTestContinuous(dwellOpenY).selectedIndex)
        hDwell.stateMachine.onEdgeTouchCancel()

        // 2. Anti-phantom auto-scroll inside top & bottom zones
        val zonePx = minOf(
            SlidebarGeometryMath.AUTO_SCROLL_EDGE_ZONE_DP * pixel9Density,
            baseLongM.mruViewportHeightPx * 0.35f,
        )
        val topZoneEnd = baseLongM.mruViewportTopPx + zonePx
        val bottomZoneStart = baseLongM.mruViewportBottomPx - zonePx

        // Top zone entry at mruViewportTopPx + 20 dp
        val topEntryY = baseLongM.mruViewportTopPx + dp(20f)
        val hTopGuard = Harness()
        hTopGuard.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, topEntryY, 2000L, pixel9Screen, pixel9Density, longSnap, emptySet(),
            SwitcherConfig(),
        )
        hTopGuard.stateMachine.onEdgeTouchMove(10f + dp(24f), topEntryY, 2020L)
        val selAtTopEntry = hTopGuard.stateMachine.selectedIndex
        // Micro-moves < 16 dp -> 0 auto-scroll, selection intact
        hTopGuard.stateMachine.onEdgeTouchMove(10f + dp(24f), topEntryY - dp(10f), 2040L)
        assertFalse(hTopGuard.frames.isRunning)
        assertEquals(selAtTopEntry, hTopGuard.stateMachine.selectedIndex)
        // Drag DOWN +20 dp (still < topZoneEnd = 48 dp) -> updates selection WITHOUT upward auto-scroll
        hTopGuard.stateMachine.onEdgeTouchMove(10f + dp(24f), topEntryY + dp(20f), 2060L)
        assertFalse(hTopGuard.frames.isRunning)
        // Exit >= topZoneEnd, then return < topZoneEnd -> activates upward auto-scroll!
        hTopGuard.stateMachine.onEdgeTouchMove(10f + dp(24f), topZoneEnd + dp(6f), 2080L)
        assertFalse(hTopGuard.frames.isRunning)
        hTopGuard.stateMachine.onEdgeTouchMove(10f + dp(24f), topEntryY, 2100L)
        assertTrue(hTopGuard.frames.isRunning)
        hTopGuard.stateMachine.onEdgeTouchCancel()

        // Push UP >= 16 dp from mruViewportTopPx + 30 dp -> unlocks suppressTopAutoScrollOnEntry
        val topPushEntryY = baseLongM.mruViewportTopPx + dp(30f)
        val hTopPush = Harness()
        hTopPush.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, topPushEntryY, 2200L, pixel9Screen, pixel9Density, longSnap, emptySet(),
            SwitcherConfig(),
        )
        hTopPush.stateMachine.onEdgeTouchMove(10f + dp(24f), topPushEntryY, 2220L)
        hTopPush.stateMachine.onEdgeTouchMove(10f + dp(24f), topPushEntryY - dp(18f), 2240L)
        assertTrue(hTopPush.frames.isRunning)
        hTopPush.stateMachine.onEdgeTouchCancel()

        // Symmetric bottom zone entry at mruViewportBottomPx - 20 dp
        val botEntryY = baseLongM.mruViewportBottomPx - dp(20f)
        val hBotGuard = Harness()
        hBotGuard.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, botEntryY, 3000L, pixel9Screen, pixel9Density, longSnap, emptySet(),
            SwitcherConfig(),
        )
        hBotGuard.stateMachine.onEdgeTouchMove(10f + dp(24f), botEntryY, 3020L)
        hBotGuard.stateMachine.onEdgeTouchMove(10f + dp(24f), botEntryY - dp(20f), 3040L) // up 20 dp, still > bottomZoneStart
        assertFalse(hBotGuard.frames.isRunning)
        hBotGuard.stateMachine.onEdgeTouchMove(10f + dp(24f), bottomZoneStart - dp(6f), 3060L)
        assertFalse(hBotGuard.frames.isRunning)
        hBotGuard.stateMachine.onEdgeTouchMove(10f + dp(24f), botEntryY, 3080L)
        assertTrue(hBotGuard.frames.isRunning)
        hBotGuard.stateMachine.onEdgeTouchCancel()

        // 3. Out-of-viewport unlock counterexample: slidebarAnchorRawY > mruViewportBottomPx (on 58 dp Home footer)
        val homeAnchorY = baseLongM.homeFooterTopPx + dp(20f)
        assertTrue(homeAnchorY > baseLongM.mruViewportBottomPx)

        // Direct SlidebarScrollEngine check + StateMachine integration:
        val outEngine = SlidebarScrollEngine(DeterministicInertialScroller(FakeClock(1000L)))
        outEngine.recomputeLayout(
            EdgeSide.LEFT, longItems, homeAnchorY, false, pixel9Screen, pixel9Density,
            resetScroll = true, mruAnchorItemIndex = 5,
        )
        assertTrue(outEngine.suppressBottomAutoScrollOnEntry)
        val scrollStart = outEngine.scrollOffsetPx
        // Scrub up into last MRU slot (bottomZoneStart < rawY < mruViewportBottomPx) -> stays suppressed, 0f velocity
        outEngine.updateAutoScrollVelocity(baseLongM.mruViewportBottomPx - dp(10f))
        assertTrue(outEngine.suppressBottomAutoScrollOnEntry)
        assertEquals(0f, outEngine.autoScrollVelocityPxPerSec, 0.001f)
        // Push >= 16 dp further down relative to homeAnchorY -> unlocks and runs downward auto-scroll toward maxScrollPx
        outEngine.updateAutoScrollVelocity(homeAnchorY + dp(20f))
        assertFalse(outEngine.suppressBottomAutoScrollOnEntry)
        assertTrue(outEngine.autoScrollVelocityPxPerSec > 0f)
        outEngine.stepFrame(32_000_000L)
        assertTrue(outEngine.scrollOffsetPx > scrollStart)

        // Same out-of-viewport flow through SwitcherStateMachine
        val hHomeEntry = Harness()
        hHomeEntry.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, homeAnchorY, 4000L, pixel9Screen, pixel9Density, longSnap, emptySet(),
            SwitcherConfig(),
        )
        hHomeEntry.stateMachine.onEdgeTouchMove(10f + dp(24f), homeAnchorY, 4020L)
        val startScrollHm = hHomeEntry.viewportHistory.last().scrollOffsetPx
        hHomeEntry.stateMachine.onEdgeTouchMove(10f + dp(24f), homeAnchorY + dp(8f), 4040L) // < 16 dp slop
        assertFalse(hHomeEntry.frames.isRunning)
        hHomeEntry.stateMachine.onEdgeTouchMove(10f + dp(24f), baseLongM.mruViewportBottomPx - dp(10f), 4060L)
        assertFalse(hHomeEntry.frames.isRunning)
        // Re-open and push >= 16 dp below homeAnchorY -> advances scrollOffsetPx toward maxScrollPx
        hHomeEntry.stateMachine.onEdgeTouchCancel()
        hHomeEntry.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, homeAnchorY, 4200L, pixel9Screen, pixel9Density, longSnap, emptySet(),
            SwitcherConfig(),
        )
        hHomeEntry.stateMachine.onEdgeTouchMove(10f + dp(24f), homeAnchorY, 4220L)
        hHomeEntry.stateMachine.onEdgeTouchMove(10f + dp(24f), homeAnchorY + dp(20f), 4240L)
        assertTrue(hHomeEntry.frames.isRunning)
        hHomeEntry.frames.stepFrames(10, stepNanos = 16_000_000L)
        assertTrue(hHomeEntry.viewportHistory.last().scrollOffsetPx > startScrollHm)
        hHomeEntry.stateMachine.onEdgeTouchCancel()

        // 4. DataStore Codec roundtrip, corrupt clamping, Turkish locale, and SwitcherConfigRepository rollback on IOException
        val customCfg = SwitcherConfig(
            diagonalDownAction = EdgeDiagonalAction.NONE,
            diagonalMinAngleDeg = 44f,
            diagonalBackCommitDistanceDp = 62f,
            diagonalGestureApplyOnSlidebarEdge = true,
            slidebarOpenDirectlyExpanded = true,
        )
        val encodedPrefs = emptyPreferences().toMutablePreferences()
        SwitcherPreferencesCodec.writeConfig(encodedPrefs, customCfg)
        val decodedCustom = SwitcherPreferencesCodec.decodeConfig(encodedPrefs)
        assertEquals(customCfg, decodedCustom)

        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"))
            val corruptPrefs = mutablePreferencesOf(
                SwitcherPreferencesCodec.KEY_DIAGONAL_DOWN_ACTION to "none",
                SwitcherPreferencesCodec.KEY_DIAGONAL_MIN_ANGLE_DEG to 10f,
                SwitcherPreferencesCodec.KEY_DIAGONAL_BACK_COMMIT_DISTANCE_DP to 120f,
                SwitcherPreferencesCodec.KEY_DIAGONAL_APPLY_ON_SLIDEBAR_EDGE to true,
                SwitcherPreferencesCodec.KEY_SLIDEBAR_OPEN_DIRECTLY_EXPANDED to true,
            )
            val clampedLowHigh = SwitcherPreferencesCodec.decodeConfig(corruptPrefs)
            assertEquals(EdgeDiagonalAction.NONE, clampedLowHigh.diagonalDownAction)
            assertEquals(SwitcherConfig.MIN_DIAGONAL_MIN_ANGLE_DEG, clampedLowHigh.diagonalMinAngleDeg, 0.0001f)
            assertEquals(
                SwitcherConfig.MAX_DIAGONAL_COMMIT_DISTANCE_DP,
                clampedLowHigh.diagonalBackCommitDistanceDp,
                0.0001f,
            )
            assertTrue(clampedLowHigh.diagonalGestureApplyOnSlidebarEdge)
            assertTrue(clampedLowHigh.slidebarOpenDirectlyExpanded)
        } finally {
            Locale.setDefault(previousLocale)
        }

        val nanAndUnknownPrefs = mutablePreferencesOf(
            stringPreferencesKey("diagonal_down_action_v1") to "FUTURE_ACTION_V9",
            floatPreferencesKey("diagonal_min_angle_deg_v1") to Float.NaN,
            floatPreferencesKey("diagonal_back_commit_distance_dp_v1") to Float.POSITIVE_INFINITY,
        )
        val safeFallback = SwitcherPreferencesCodec.decodeConfig(nanAndUnknownPrefs)
        assertEquals(EdgeDiagonalAction.BACK, safeFallback.diagonalDownAction)
        assertEquals(SwitcherConfig.DEFAULT_DIAGONAL_MIN_ANGLE_DEG, safeFallback.diagonalMinAngleDeg, 0.0001f)
        assertEquals(
            SwitcherConfig.DEFAULT_DIAGONAL_COMMIT_DISTANCE_DP,
            safeFallback.diagonalBackCommitDistanceDp,
            0.0001f,
        )

        var persistedOnDisk = customCfg
        var throwWrite = true
        val failingStore = object : SwitcherConfigPersistenceStore {
            override suspend fun readConfig(): SwitcherConfig = persistedOnDisk
            override suspend fun writeConfig(config: SwitcherConfig) {
                if (throwWrite) throw IOException("simulated disk full")
                persistedOnDisk = config
            }
        }
        val repo = SwitcherConfigRepository(
            persistence = failingStore,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        assertEquals(customCfg, repo.hydrate())
        val mutationResult = repo.updateConfig {
            it.copy(
                diagonalDownAction = EdgeDiagonalAction.BACK,
                diagonalMinAngleDeg = 30f,
                slidebarOpenDirectlyExpanded = false,
            )
        }
        assertTrue(mutationResult is SwitcherConfigMutationResult.PersistenceFailed)
        assertEquals(customCfg, repo.state.value)
        assertEquals(customCfg, persistedOnDisk)

        throwWrite = false
        assertTrue(
            repo.updateConfig { it.copy(diagonalMinAngleDeg = 30f) } is SwitcherConfigMutationResult.Committed,
        )
        assertEquals(30f, repo.state.value.diagonalMinAngleDeg, 0.0001f)
        assertEquals(30f, persistedOnDisk.diagonalMinAngleDeg, 0.0001f)
    }

    @Test
    fun unresolvedExternalOriginRestoresNonWebApkToFirstAndPreservesDemotedWebApk() {
        val ownPkg = "com.switchr.app"
        val homePkgs = setOf("com.google.android.apps.nexuslauncher")
        val spotify = item("com.spotify.music", "Spotify")
        val slack = item("com.slack", "Slack")
        val pwaA = item("org.chromium.webapk.a1b2c3", "PWA A")
        assertTrue(WebApkIdentityResolver.isWebApkPackage(pwaA.packageName))

        val globalActions = mutableListOf<SystemGlobalAction>()
        val hClock = FakeClock(1000L)
        val hTimers = FakeTimerScheduler()
        val sm = SwitcherStateMachine(
            clock = hClock,
            timerScheduler = hTimers,
            frameClockDriver = FakeFrameClockDriver(),
            hapticPerformer = {},
            scrollerPort = DeterministicInertialScroller(hClock),
            ownPackageName = ownPkg,
            liveForegroundAppProvider = { null },
            liveOriginIsHomeProvider = { false },
            liveOriginIsUnresolvedExternalAppProvider = { true },
            onCancelRollbackApp = { _, originIsHome, _ ->
                if (originIsHome) globalActions += SystemGlobalAction.HOME
            },
        )

        // Counterexample 1: snapshot had Slack demoted -> effectiveApp = null, Slack restored to index 0,
        // originIsHome = false (CANCEL never invokes GLOBAL_ACTION_HOME).
        val slackSnap = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = slack.packageName,
            currentExternalForegroundUserId = 0,
            mruHistory = listOf(
                MruEntry(slack.packageName, lastActiveEpochMs = 200L),
                MruEntry(spotify.packageName, lastActiveEpochMs = 100L),
            ),
            quickSwitchTarget = spotify,
            leftSwitcherItems = listOf(spotify, slack),
        )
        sm.onEdgeTouchDown(
            EdgeSide.LEFT,
            EdgeRole.SLIDE,
            10f,
            1200f,
            1000L,
            pixel9Screen,
            pixel9Density,
            slackSnap,
            homePkgs,
            SwitcherConfig(quickFlipEnabled = false, liveSwitchingEnabled = false),
        )
        assertEquals(listOf(slack.packageName, spotify.packageName), sm.gestureItems.map { it.packageName })
        assertEquals(0, sm.selectedIndex)
        assertEquals(slack.packageName, sm.gestureItems[sm.selectedIndex].packageName)
        sm.onEdgeTouchCancel()
        assertTrue(globalActions.isEmpty())

        // Counterexample 2: snapshot had pwaA demoted -> effectiveApp preserved as pwaA, Spotify stays at index 0.
        val pwaSnap = MruRuntimeSnapshot(
            isHydrated = true,
            currentExternalForegroundPackage = pwaA.packageName,
            currentExternalForegroundUserId = 0,
            mruHistory = listOf(
                MruEntry(pwaA.packageName, lastActiveEpochMs = 200L),
                MruEntry(spotify.packageName, lastActiveEpochMs = 100L),
            ),
            quickSwitchTarget = spotify,
            leftSwitcherItems = listOf(spotify, pwaA),
        )
        sm.onEdgeTouchDown(
            EdgeSide.LEFT,
            EdgeRole.SLIDE,
            10f,
            1200f,
            1200L,
            pixel9Screen,
            pixel9Density,
            pwaSnap,
            homePkgs,
            SwitcherConfig(quickFlipEnabled = false, liveSwitchingEnabled = false),
        )
        assertEquals(listOf(spotify.packageName, pwaA.packageName), sm.gestureItems.map { it.packageName })
        assertEquals(0, sm.selectedIndex)
        assertEquals(spotify.packageName, sm.gestureItems[sm.selectedIndex].packageName)
        assertEquals(pwaA.primaryProfileKey, sm.activeOriginForegroundApp)
        sm.onEdgeTouchCancel()
        assertTrue(globalActions.isEmpty())
    }
}
