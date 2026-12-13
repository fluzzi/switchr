@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.switchr.app.render

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherMode
import com.switchr.app.model.SwitcherRenderState
import com.switchr.app.mru.AppSwitcherActionCoordinator
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.SystemGlobalAction
import com.switchr.app.privileged.AppLaunchStrategy
import com.switchr.app.privileged.CloseAppResult
import com.switchr.app.privileged.LaunchAppResult
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.PrivilegedController
import com.switchr.app.privileged.StandardController
import com.switchr.app.trigger.EdgeRole
import com.switchr.app.trigger.EdgeTriggerRuntimeHub
import com.switchr.app.trigger.ScreenRect
import java.io.IOException
import kotlinx.coroutines.test.StandardTestDispatcher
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
        val rollbacks = mutableListOf<Triple<String?, Boolean, Boolean>>()
        val liveSwitches = mutableListOf<SwitcherItemModel>()
        val telemetryEvents = mutableListOf<TelemetryCounterKind>()

        val renderer = NoOpSwitcherRenderer()
        val triggerHub = EdgeTriggerRuntimeHub().apply { onSessionConnected(1L) }
        val switcherHub = SwitcherRuntimeHub()
        val launchedApps = mutableListOf<String>()
        val adjacentApps = mutableListOf<String>()
        val globalActions = mutableListOf<SystemGlobalAction>()
        val closedCalls = mutableListOf<Pair<String, Int?>>()
        var isSessionActiveFlag = true

        private val privController = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState =
                if (forceCloseSupported) PrivilegedCapabilityState.ShizukuReady else PrivilegedCapabilityState.StandardOnly
            override val isForceCloseSupported: Boolean = forceCloseSupported
            override fun launchApp(packageName: String): LaunchAppResult {
                launchedApps += packageName
                return LaunchAppResult.Launched(usedPrivilegedBypass = forceCloseSupported)
            }
            override fun launchAppAdjacent(packageName: String): LaunchAppResult {
                adjacentApps += packageName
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
            hapticPerformer = { cue -> haptics += cue },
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
                    is SwitcherCommitAction.QuickFlip -> actionCoordinator.switchToItem(action.targetItem)
                    is SwitcherCommitAction.LaunchItem -> if (!action.alreadyLiveSwitched) {
                        actionCoordinator.switchToItem(action.item)
                    }
                    is SwitcherCommitAction.CloseItem -> {
                        val res = actionCoordinator.closeItem(action.targetItem)
                        if (res is CloseAppResult.UnsupportedInStandardMode) {
                            renderer.triggerCloseUnsupportedFeedback(action.edge, action.targetItem)
                        }
                    }
                    is SwitcherCommitAction.GlobalAction -> actionCoordinator.performSystemAction(action.action)
                    SwitcherCommitAction.None -> Unit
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
        assertEquals(SlideVerticalAction.NONE, defaultCfg.swipeUpAction)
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
        assertThrowsIllegalArgument("SwitcherTelemetryState negative closeAttempts") {
            SwitcherTelemetryState(closeAttempts = -1)
        }

        val renderer = NoOpSwitcherRenderer()
        val sample = item("com.example.app", "App")
        renderer.applyVisualConfig(edited)
        renderer.setOverlayInteractive(true)
        renderer.renderDelegatedBack(DelegatedBackVisualState(isActive = true, progress = 0.5f))
        renderer.triggerCloseUnsupportedFeedback(EdgeSide.LEFT, sample)
        renderer.setSlidebarViewportState(SlidebarViewportSnapshot(isLatchedInteractive = true))
        assertTrue(renderer.isOverlayInteractive)
        assertTrue(renderer.lastDelegatedBackState.isActive)
        assertNotNull(renderer.lastCloseUnsupportedItem)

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

        // Start Slide on LEFT edge (past 96 dp immediate expand)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, h.clock.nowMs, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(quickFlipEnabled = true),
        )
        h.clock.nowMs += 90L
        h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1000f, h.clock.nowMs)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        assertEquals(1, h.stateMachine.selectedIndex) // App_1

        // 4 Alt-Tab Shuffle cycles: 1 -> 2 -> 3 -> 0 -> 1
        val expectedOrder = listOf(2, 3, 0, 1)
        for (expectedIdx in expectedOrder) {
            h.clock.nowMs += 20L
            // Retreat by >= 24 dp
            h.stateMachine.onEdgeTouchMove(10f + dp(70f), 1000f, h.clock.nowMs)
            h.clock.nowMs += 20L
            // Re-advance by >= 18 dp -> SHUFFLE_BUMP
            h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1000f, h.clock.nowMs)
            assertEquals(SwitcherGesturePhase.SHUFFLE_BUMP, h.stateMachine.phase)
            assertEquals(expectedIdx, h.stateMachine.selectedIndex)
        }
        assertEquals(4, h.haptics.count { it == SwitcherHapticCue.SHUFFLE_LOW_TICK })

        // Anti-false-bump counterexample: drag into close ramp (55% width -> closeGestureProgress > 0) and retreat back to Slide zone
        h.clock.nowMs += 20L
        h.stateMachine.onEdgeTouchMove(pixel9Screen.width * 0.62f, 1000f, h.clock.nowMs)
        assertTrue(h.renderer.currentState.closeGestureProgress > 0.5f)
        h.clock.nowMs += 20L
        h.stateMachine.onEdgeTouchMove(10f + dp(60f), 1000f, h.clock.nowMs)
        assertEquals(0f, h.renderer.currentState.closeGestureProgress, 0.001f)
        assertEquals(1, h.stateMachine.selectedIndex) // Must NOT shuffle!

        h.stateMachine.onEdgeTouchUp(10f + dp(60f), 1000f, h.clock.nowMs)
        assertEquals(listOf("com.app.item1"), h.launchedApps)

        // Counterexample: empty MRU list never throws on shuffle, Swipe Down executes HOME
        val emptySnap = mruSnapshot(emptyList(), foreground = null, quickSwitchTarget = null)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, h.clock.nowMs, pixel9Screen, pixel9Density, emptySnap, emptySet(),
            SwitcherConfig(),
        )
        h.clock.nowMs += 100L
        h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1000f, h.clock.nowMs)
        assertEquals(-1, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(10f + dp(60f), 1000f, h.clock.nowMs + 20L)
        h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1000f, h.clock.nowMs + 40L)
        assertEquals(-1, h.stateMachine.selectedIndex)
        // Neutral release cancels cleanly
        h.stateMachine.onEdgeTouchUp(10f + dp(100f), 1000f, h.clock.nowMs + 50L)
        assertEquals(SwitcherGesturePhase.IDLE, h.stateMachine.phase)

        // Single-item MRU stays at index 0 after shuffle attempt
        val singleSnap = mruSnapshot(sampleItems(1), foreground = "com.app.other", quickSwitchTarget = null)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.RIGHT, EdgeRole.SLIDE, 1070f, 1000f, h.clock.nowMs, pixel9Screen, pixel9Density, singleSnap, emptySet(),
            SwitcherConfig(),
        )
        h.clock.nowMs += 100L
        h.stateMachine.onEdgeTouchMove(1070f - dp(100f), 1000f, h.clock.nowMs)
        assertEquals(0, h.stateMachine.selectedIndex)
        h.stateMachine.onEdgeTouchMove(1070f - dp(60f), 1000f, h.clock.nowMs + 20L)
        h.stateMachine.onEdgeTouchMove(1070f - dp(100f), 1000f, h.clock.nowMs + 40L)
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
        h.stateMachine.onEdgeTouchMove(10f + dp(50f), 1200f, 1090L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)

        // Hold still -> 140 ms -> EDGE_DWELL (MORPHING_TO_SLIDEBAR with morphProgress > 0)
        h.advanceTo(1090L + SwitcherStateMachine.DWELL_START_MS)
        assertEquals(SwitcherGesturePhase.EDGE_DWELL, h.stateMachine.phase)
        assertEquals(SwitcherMode.MORPHING_TO_SLIDEBAR, h.renderer.currentState.mode)
        assertTrue(h.renderer.currentState.morphProgress > 0f)

        // Move > 12 dp at +200 ms -> abort dwell back to SLIDE_ACTIVE
        h.advanceTo(1090L + 200L)
        h.stateMachine.onEdgeTouchMove(10f + dp(68f), 1200f, 1290L)
        assertEquals(SwitcherGesturePhase.SLIDE_ACTIVE, h.stateMachine.phase)
        assertEquals(SwitcherMode.SLIDE, h.renderer.currentState.mode)

        // Hold still at new position -> 140 ms EDGE_DWELL, 320 ms SLIDEBAR_OPEN
        h.advanceTo(1290L + SwitcherStateMachine.DWELL_START_MS)
        assertEquals(SwitcherGesturePhase.EDGE_DWELL, h.stateMachine.phase)
        h.advanceTo(1290L + SwitcherStateMachine.DWELL_COMPLETE_MS)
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

        // Tap outside capsule -> cancels cleanly
        assertTrue(h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, 600f, 1200f, 1100L))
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
        h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1000f, 1020L) // selects item 1
        h.advanceTo(1080L) // +60ms (< 110ms)
        assertTrue(h.liveSwitches.isEmpty())

        // Shuffle -> item 2 at 1080ms
        h.stateMachine.onEdgeTouchMove(10f + dp(70f), 1000f, 1080L)
        h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1000f, 1090L)
        assertEquals(2, h.stateMachine.selectedIndex)
        h.advanceTo(1150L) // +60ms (< 110ms)
        assertTrue(h.liveSwitches.isEmpty())

        // Shuffle -> item 3 at 1150ms
        h.stateMachine.onEdgeTouchMove(10f + dp(70f), 1000f, 1150L)
        h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1000f, 1160L)
        assertEquals(3, h.stateMachine.selectedIndex)

        // Pause 110ms -> launches item 3
        h.advanceTo(1160L + 110L)
        assertEquals(listOf("com.app.item3"), h.liveSwitches.map { it.packageName })
        assertEquals(listOf("com.app.item3"), h.launchedApps)

        // Counterexample: MruEngine emits reordered snapshot because of Live Switch -> list MUST stay frozen mid-gesture!
        val reordered = listOf(items[3], items[0], items[1], items[2], items[4])
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(reordered, foreground = "com.app.item3"))
        assertEquals(items, h.stateMachine.gestureItems)

        // Release on item 3 -> COMMIT must NOT launch item 3 a second time!
        h.stateMachine.onEdgeTouchUp(10f + dp(100f), 1000f, 1300L)
        assertEquals(listOf("com.app.item3"), h.launchedApps)
        assertTrue((h.commits.last() as SwitcherCommitAction.LaunchItem).alreadyLiveSwitched)

        // 2. Rollback to regular App_0 on CANCEL after Live Switch
        h.launchedApps.clear()
        h.liveSwitches.clear()
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 2000L, pixel9Screen, pixel9Density, snap, emptySet(),
            liveCfg,
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1000f, 2020L)
        h.advanceTo(2130L)
        assertEquals(listOf("com.app.item1"), h.launchedApps)

        // Retreat to bezel <= 4 dp -> CANCEL -> restores App_0 (com.app.item0)
        h.stateMachine.onEdgeTouchMove(dp(3f), 1000f, 2150L)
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
        h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1000f, 3020L)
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
        h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1000f, 4020L)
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
    }

    @Test
    fun directionalGestures2CCloseHysteresisAndSwipeUpDownConfigurable() {
        // 1. 2C close progress, PRIMITIVE_THUD hysteresis (0.85f), and clean StandardController degradation
        val stdHarness = Harness(forceCloseSupported = false)
        val items = sampleItems(4)
        val snap = mruSnapshot(items)

        stdHarness.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1000f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
            SwitcherConfig(),
        )
        stdHarness.stateMachine.onEdgeTouchMove(10f + dp(100f), 1000f, 1090L)
        // Progress across 38%..72%
        stdHarness.stateMachine.onEdgeTouchMove(pixel9Screen.width * 0.55f, 1000f, 1120L)
        val midProgress = stdHarness.renderer.currentState.closeGestureProgress
        assertTrue(midProgress in 0.4f..0.6f)

        // Cross 72% -> 1.0f + single PRIMITIVE_THUD
        stdHarness.stateMachine.onEdgeTouchMove(pixel9Screen.width * 0.75f, 1000f, 1140L)
        assertEquals(1f, stdHarness.renderer.currentState.closeGestureProgress, 0.001f)
        stdHarness.stateMachine.onEdgeTouchMove(pixel9Screen.width * 0.78f, 1000f, 1150L)
        assertEquals(1, stdHarness.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })

        // Retreat slightly to 0.88 (>= 0.85 hysteresis) -> stays armed, no second THUD on return
        stdHarness.stateMachine.onEdgeTouchMove(pixel9Screen.width * 0.68f, 1000f, 1160L)
        stdHarness.stateMachine.onEdgeTouchMove(pixel9Screen.width * 0.75f, 1000f, 1170L)
        assertEquals(1, stdHarness.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })

        // Retreat below 0.85 (to 0.60) -> disarms; crossing 1.0f again emits second THUD
        stdHarness.stateMachine.onEdgeTouchMove(pixel9Screen.width * 0.58f, 1000f, 1180L)
        stdHarness.stateMachine.onEdgeTouchMove(pixel9Screen.width * 0.75f, 1000f, 1190L)
        assertEquals(2, stdHarness.haptics.count { it == SwitcherHapticCue.CLOSE_THRESHOLD_THUD })

        // Release at opposite edge -> executes CLOSE_APP, degrades cleanly under StandardController
        stdHarness.stateMachine.onEdgeTouchUp(pixel9Screen.width * 0.75f, 1000f, 1200L)
        assertTrue(stdHarness.commits.single() is SwitcherCommitAction.CloseItem)
        assertNotNull(stdHarness.renderer.lastCloseUnsupportedItem)

        // 2. Configurable Swipe Down (default HOME) and Swipe Up (default NONE, plus all 6 options)
        for (action in SlideVerticalAction.entries) {
            val h = Harness()
            val cfg = SwitcherConfig(swipeDownAction = action, swipeUpAction = action)
            h.stateMachine.onEdgeTouchDown(
                EdgeSide.LEFT, EdgeRole.SLIDE, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, snap, emptySet(),
                cfg,
            )
            h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1200f, 1090L)
            h.stateMachine.onEdgeTouchMove(10f + dp(100f), 1200f + dp(80f), 1120L)
            h.stateMachine.onEdgeTouchUp(10f + dp(100f), 1200f + dp(80f), 1140L)

            when (action) {
                SlideVerticalAction.NONE -> {
                    // NONE does not override normal release -> launches selected item
                    assertEquals(listOf("com.app.item1"), h.launchedApps)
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

    @Test
    fun slidebar1DThumbAnchoredBottomUpClampingInertialScrollAutoScrollAndLiveUninstall() {
        // 1. Short list (4 items): maxScrollPx == 0f, fadingEdges == 0f
        val shortClock = FakeClock(1000L)
        val shortScroll = SlidebarScrollEngine(DeterministicInertialScroller(shortClock))
        shortScroll.recomputeLayout(
            edge = EdgeSide.LEFT,
            items = sampleItems(4),
            anchorY = 1200f,
            bottomUpOrder = false,
            screenBounds = pixel9Screen,
            density = pixel9Density,
            resetScroll = true,
        )
        assertEquals(0f, shortScroll.maxScrollPx, 0.001f)
        val shortSnap = shortScroll.snapshot(SlideVerticalAction.NONE, false)
        assertEquals(0f, shortSnap.topFadeStrength, 0.001f)
        assertEquals(0f, shortSnap.bottomFadeStrength, 0.001f)

        // 2. Clamping at extreme downY = 0f and downY = 2424f + bottomUpOrder positioning
        val longItems = sampleItems(25, pinnedCount = 3)
        val safeMarginPx = SlidebarGeometryMath.SCREEN_VERTICAL_SAFE_MARGIN_DP * pixel9Density
        for (bottomUp in listOf(false, true)) {
            for (downY in listOf(0f, 1200f, 2424f)) {
                val m = SlidebarGeometryMath.computeMetrics(
                    edge = EdgeSide.RIGHT,
                    items = longItems,
                    anchorY = downY,
                    bottomUpOrder = bottomUp,
                    screenBounds = pixel9Screen,
                    density = pixel9Density,
                )
                assertTrue(m.hasDivider)
                assertTrue(m.capsuleTopPx >= pixel9Screen.top + safeMarginPx - 0.5f)
                assertTrue(m.capsuleBottomPx <= pixel9Screen.bottom - safeMarginPx + 0.5f)
                assertTrue(m.maxScrollPx > 0f)
                if (bottomUp) {
                    // Item 0 sits in the lowest content slot right above Home footer
                    val item0Bottom = m.slotTopInContentPx(0) + m.itemSlotHeightPx
                    assertEquals(m.appsContentHeightPx, item0Bottom, 0.5f)
                }
            }
        }

        // 3. Fling inertia, overscroll pull, and 48 dp continuous auto-scroll via StateMachine
        val h = Harness()
        val longSnap = mruSnapshot(longItems)
        h.stateMachine.onEdgeTouchDown(
            EdgeSide.LEFT, EdgeRole.SLIDEBAR, 10f, 1200f, 1000L, pixel9Screen, pixel9Density, longSnap, emptySet(),
            SwitcherConfig(bottomUpOrder = false),
        )
        h.stateMachine.onEdgeTouchMove(10f + dp(24f), 1200f, 1020L)
        assertEquals(SwitcherGesturePhase.SLIDEBAR_OPEN, h.stateMachine.phase)
        val initialVp = h.viewportHistory.last()
        assertEquals(0f, initialVp.scrollOffsetPx, 0.5f)
        assertTrue(initialVp.maxScrollPx > 0f)
        assertEquals(0f, initialVp.topFadeStrength, 0.01f)
        assertEquals(1f, initialVp.bottomFadeStrength, 0.01f)

        // Move thumb into bottom 48 dp auto-scroll zone -> FrameClock runs and scrolls down continuously
        val bottomAutoScrollY = initialVp.capsuleBottomPx - dp(SlidebarGeometryMath.HOME_FOOTER_HEIGHT_DP) - dp(20f)
        h.stateMachine.onEdgeTouchMove(10f + dp(24f), bottomAutoScrollY, 1040L)
        assertTrue(h.frames.isRunning)
        h.frames.stepFrames(25, stepNanos = 16_000_000L) // ~400ms
        val afterAutoScrollVp = h.viewportHistory.last()
        assertTrue(
            "Expected continuous 48dp auto-scroll to advance scrollOffsetPx (${afterAutoScrollVp.scrollOffsetPx})",
            afterAutoScrollVp.scrollOffsetPx > 100f,
        )
        assertTrue(afterAutoScrollVp.topFadeStrength > 0f)

        // Release without scrub -> latched mode; fling upward + overscroll clamping
        h.stateMachine.onEdgeTouchUp(10f + dp(200f), bottomAutoScrollY, 1500L)
        assertTrue(h.stateMachine.isLatchedInteractive)
        val capCx = (afterAutoScrollVp.capsuleLeftPx + afterAutoScrollVp.capsuleRightPx) * 0.5f
        val capCy = (afterAutoScrollVp.capsuleTopPx + afterAutoScrollVp.capsuleBottomPx) * 0.5f

        // Drag downward past scroll=0 to trigger topOverscrollPull
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, capCy, 1600L)
        h.clock.nowMs = 1620L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, capCx, capCy + dp(350f), 1620L)
        assertEquals(0f, h.viewportHistory.last().scrollOffsetPx, 0.001f)
        assertTrue(h.viewportHistory.last().topOverscrollPull > 0f)

        // Fling upward quickly after reversing from top overscroll (finger moves up -> content scrolls down)
        h.clock.nowMs = 1630L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, capCx, capCy + dp(330f), 1630L)
        val preFlingOffset = h.viewportHistory.last().scrollOffsetPx
        h.clock.nowMs = 1640L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, capCx, capCy + dp(330f), 1640L)
        assertFalse(h.scroller.isFinished)
        h.clock.nowMs = 1750L
        h.frames.stepFrames(10, stepNanos = 16_000_000L)
        val flungOffset = h.viewportHistory.last().scrollOffsetPx
        assertTrue(
            "Expected fling inertia to advance scroll beyond $preFlingOffset ($flungOffset)",
            flungOffset > preFlingOffset && flungOffset <= afterAutoScrollVp.maxScrollPx,
        )

        // Drag upward past maxScrollPx to trigger bottomOverscrollPull clamped strictly to maxScrollPx
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_DOWN, capCx, capCy, 1800L)
        h.clock.nowMs = 1820L
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_MOVE, capCx, capCy - dp(1200f), 1820L)
        assertEquals(afterAutoScrollVp.maxScrollPx, h.viewportHistory.last().scrollOffsetPx, 0.001f)
        assertTrue(h.viewportHistory.last().bottomOverscrollPull > 0f)
        h.stateMachine.onLatchedOverlayTouch(OverlayTouchListener.ACTION_UP, capCx, capCy - dp(1200f), 1850L)

        // 4. Counterexample: Live uninstall removing selected item and shrinking list 25 -> 0 while latched never throws
        val currentIdx = h.stateMachine.selectedIndex.coerceIn(0, longItems.lastIndex)
        val withoutSelected = longItems.filterIndexed { i, _ -> i != currentIdx }
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(withoutSelected, foreground = "com.app.item0"))
        assertTrue(h.stateMachine.selectedIndex in withoutSelected.indices)
        h.stateMachine.onMruSnapshotUpdated(mruSnapshot(sampleItems(1), foreground = "com.app.item0"))
        assertEquals(0, h.stateMachine.selectedIndex)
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

    private fun assertThrowsIllegalArgument(caseName: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException for: $caseName")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
