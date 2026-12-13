package com.switchr.app.trigger

import com.switchr.app.model.EdgeSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EdgeTriggerEngineTest {

    private val pixel9Portrait = ScreenRect(0, 0, 1080, 2424)
    private val pixel9Landscape = ScreenRect(0, 0, 2424, 1080)
    private val pixel9Density = 2.625f

    private fun env(
        screenBounds: ScreenRect = pixel9Portrait,
        density: Float = pixel9Density,
        foregroundAppPackage: String? = "org.telegram.messenger",
        isImeVisible: Boolean = false,
        imeBounds: ScreenRect? = null,
        isFullscreen: Boolean = false,
    ): WindowEnvironmentSnapshot = WindowEnvironmentSnapshot(
        screenBounds = screenBounds,
        density = density,
        foregroundAppPackage = foregroundAppPackage,
        isImeVisible = isImeVisible,
        imeBounds = imeBounds,
        isFullscreen = isFullscreen,
    )

    private fun assertExactPartition(
        screenBounds: ScreenRect,
        leftVisible: ScreenRect?,
        rightVisible: ScreenRect?,
        passthroughRects: List<ScreenRect>,
    ) {
        for (rect in passthroughRects) {
            assertFalse("Passthrough rect must not be empty: $rect", rect.isEmpty)
            assertTrue("Passthrough rect $rect must lie inside $screenBounds", screenBounds.contains(rect))
            if (leftVisible != null) {
                assertNull("Passthrough $rect overlaps left strip $leftVisible", rect.intersect(leftVisible))
            }
            if (rightVisible != null) {
                assertNull("Passthrough $rect overlaps right strip $rightVisible", rect.intersect(rightVisible))
            }
        }
        for (i in passthroughRects.indices) {
            for (j in (i + 1) until passthroughRects.size) {
                assertNull(
                    "Passthrough rects ${passthroughRects[i]} and ${passthroughRects[j]} overlap",
                    passthroughRects[i].intersect(passthroughRects[j]),
                )
            }
        }
        val leftArea = leftVisible?.area ?: 0L
        val rightArea = rightVisible?.area ?: 0L
        val passArea = passthroughRects.sumOf { it.area }
        assertEquals(screenBounds.area, leftArea + rightArea + passArea)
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
    fun pixel9PortraitUpperTwoThirdsLeavesBottomOneThirdUntouched() {
        val eval = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(), env())

        assertEquals(ScreenOrientation.PORTRAIT, eval.orientation)
        assertTrue(eval.leftStrip.isVisible)
        assertTrue(eval.rightStrip.isVisible)
        assertEquals(StripSuppressionReason.NONE, eval.leftStrip.suppressionReason)
        assertEquals(StripSuppressionReason.NONE, eval.rightStrip.suppressionReason)
        // 20 dp * 2.625 = 52.5 -> 53 px; 2/3 * 2424 = 1616 px
        assertEquals(ScreenRect(0, 0, 53, 1616), eval.leftStrip.bounds)
        assertEquals(ScreenRect(1027, 0, 1080, 1616), eval.rightStrip.bounds)

        val bottomThird = ScreenRect(0, 1616, 1080, 2424)
        assertNull(eval.leftStrip.bounds.intersect(bottomThird))
        assertNull(eval.rightStrip.bounds.intersect(bottomThird))
    }

    @Test
    fun degenerateScreenBoundsAndDensityReturnInvalidScreenBoundsAndRecoverOnValidBounds() {
        val degenerates = listOf(
            env(screenBounds = ScreenRect(0, 0, 1, 2424)),
            env(screenBounds = ScreenRect(0, 0, 0, 2424)),
            env(screenBounds = ScreenRect(0, 0, 1080, 0)),
            env(density = 0f),
            env(density = Float.NaN),
        )
        val planBConfig = EdgeTriggerConfig(coexistenceMode = BackCoexistenceMode.PLAN_B_PASSTHROUGH_CALIBRATED)

        for (badEnv in degenerates) {
            val eval = EdgeTriggerGeometryCalculator.evaluate(planBConfig, badEnv)
            assertFalse(eval.leftStrip.isVisible)
            assertFalse(eval.rightStrip.isVisible)
            assertEquals(StripSuppressionReason.INVALID_SCREEN_BOUNDS, eval.leftStrip.suppressionReason)
            assertEquals(StripSuppressionReason.INVALID_SCREEN_BOUNDS, eval.rightStrip.suppressionReason)
            assertFalse(eval.shouldApplyPassthroughRegion)
            assertTrue(eval.passthroughRects.isEmpty())
        }

        // Liveness: valid bounds restore visible strips immediately
        val recovered = EdgeTriggerGeometryCalculator.evaluate(planBConfig, env())
        assertTrue(recovered.leftStrip.isVisible)
        assertTrue(recovered.rightStrip.isVisible)
        assertTrue(recovered.shouldApplyPassthroughRegion)
    }

    @Test
    fun nonZeroOriginScreenBoundsAnchorStripsAndPassthroughPartitions() {
        val offsetScreen = ScreenRect(10, 20, 1090, 2444)
        val config = EdgeTriggerConfig(coexistenceMode = BackCoexistenceMode.PLAN_B_PASSTHROUGH_CALIBRATED)
        val eval = EdgeTriggerGeometryCalculator.evaluate(config, env(screenBounds = offsetScreen))

        assertTrue(eval.leftStrip.isVisible)
        assertTrue(eval.rightStrip.isVisible)
        assertEquals(ScreenRect(10, 20, 63, 1636), eval.leftStrip.bounds)
        assertEquals(ScreenRect(1037, 20, 1090, 1636), eval.rightStrip.bounds)
        assertExactPartition(
            screenBounds = offsetScreen,
            leftVisible = eval.leftStrip.bounds,
            rightVisible = eval.rightStrip.bounds,
            passthroughRects = eval.passthroughRects,
        )
    }

    @Test
    fun orientationProfilesAndAutoPauseInLandscapeRestoreOnPortrait() {
        val customLandscape = OrientationTriggerProfile(
            enabled = true,
            topOffsetFraction = 0.1f,
            heightFraction = 0.5f,
            thicknessDp = 24,
        )
        val config = EdgeTriggerConfig(
            landscapeProfile = customLandscape,
            autoPauseInLandscape = false,
        )

        val landscapeEval = EdgeTriggerGeometryCalculator.evaluate(config, env(screenBounds = pixel9Landscape))
        assertEquals(ScreenOrientation.LANDSCAPE, landscapeEval.orientation)
        assertTrue(landscapeEval.leftStrip.isVisible)
        assertEquals(ScreenRect(0, 108, 63, 648), landscapeEval.leftStrip.bounds)
        assertEquals(ScreenRect(2361, 108, 2424, 648), landscapeEval.rightStrip.bounds)

        val autoPausedConfig = config.copy(autoPauseInLandscape = true)
        val pausedEval = EdgeTriggerGeometryCalculator.evaluate(autoPausedConfig, env(screenBounds = pixel9Landscape))
        assertFalse(pausedEval.leftStrip.isVisible)
        assertFalse(pausedEval.rightStrip.isVisible)
        assertEquals(StripSuppressionReason.LANDSCAPE_AUTO_PAUSED, pausedEval.leftStrip.suppressionReason)

        // Liveness on rotating back to portrait
        val restoredPortrait = EdgeTriggerGeometryCalculator.evaluate(autoPausedConfig, env(screenBounds = pixel9Portrait))
        assertTrue(restoredPortrait.leftStrip.isVisible)
        assertTrue(restoredPortrait.rightStrip.isVisible)

        // Profile disabled suppression
        val disabledPortrait = autoPausedConfig.copy(portraitProfile = OrientationTriggerProfile(enabled = false))
        val profileDisabledEval = EdgeTriggerGeometryCalculator.evaluate(disabledPortrait, env(screenBounds = pixel9Portrait))
        assertEquals(StripSuppressionReason.PROFILE_DISABLED, profileDisabledEval.leftStrip.suppressionReason)
    }

    @Test
    fun imePoliciesAndGhostOrTallImeCounterexamplesBehaveCorrectly() {
        // 1. Valid IME trimmed above top (1400 < 1616)
        val imeEnv = WindowSnapshotAnalyzer.analyze(
            screenBounds = pixel9Portrait,
            density = pixel9Density,
            foregroundAppPackage = "org.telegram.messenger",
            windows = listOf(
                ObservedWindow(id = 1, kind = WindowKind.APPLICATION, bounds = pixel9Portrait),
                ObservedWindow(id = 2, kind = WindowKind.SYSTEM, bounds = ScreenRect(0, 0, 1080, 132)),
                ObservedWindow(id = 3, kind = WindowKind.INPUT_METHOD, bounds = ScreenRect(0, 1400, 1080, 2424)),
            ),
            statusBarInsetVisible = true,
        )
        assertTrue(imeEnv.isImeVisible)
        assertEquals(ScreenRect(0, 1400, 1080, 2424), imeEnv.imeBounds)

        val trimmed = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(imeBehavior = ImeBehavior.TRIM_ABOVE_IME), imeEnv)
        assertTrue(trimmed.leftStrip.isVisible)
        assertEquals(ScreenRect(0, 0, 53, 1400), trimmed.leftStrip.bounds)
        assertEquals(ScreenRect(1027, 0, 1080, 1400), trimmed.rightStrip.bounds)

        // Closing IME restores full 2/3
        val afterCloseEnv = WindowSnapshotAnalyzer.analyze(
            screenBounds = pixel9Portrait,
            density = pixel9Density,
            foregroundAppPackage = "org.telegram.messenger",
            windows = listOf(
                ObservedWindow(id = 1, kind = WindowKind.APPLICATION, bounds = pixel9Portrait),
                ObservedWindow(id = 2, kind = WindowKind.SYSTEM, bounds = ScreenRect(0, 0, 1080, 132)),
            ),
            statusBarInsetVisible = true,
        )
        val restored = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(imeBehavior = ImeBehavior.TRIM_ABOVE_IME), afterCloseEnv)
        assertEquals(ScreenRect(0, 0, 53, 1616), restored.leftStrip.bounds)

        // 2. HIDE and DISABLED policies
        val hiddenEval = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(imeBehavior = ImeBehavior.HIDE), imeEnv)
        assertFalse(hiddenEval.leftStrip.isVisible)
        assertEquals(StripSuppressionReason.IME_HIDDEN, hiddenEval.leftStrip.suppressionReason)

        val disabledPolicyEval = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(imeBehavior = ImeBehavior.DISABLED), imeEnv)
        assertTrue(disabledPolicyEval.leftStrip.isVisible)
        assertEquals(1616, disabledPolicyEval.leftStrip.bounds.bottom)

        // 3. Ghost IME counterexamples (0 px or < 64 dp = 168 px)
        val ghostEnv = WindowSnapshotAnalyzer.analyze(
            screenBounds = pixel9Portrait,
            density = pixel9Density,
            foregroundAppPackage = "org.telegram.messenger",
            windows = listOf(
                ObservedWindow(id = 1, kind = WindowKind.APPLICATION, bounds = pixel9Portrait),
                ObservedWindow(id = 2, kind = WindowKind.INPUT_METHOD, bounds = ScreenRect(0, 2424, 1080, 2424)),
                ObservedWindow(id = 3, kind = WindowKind.INPUT_METHOD, bounds = ScreenRect(0, 2324, 1080, 2424)), // 100px < 168px
            ),
            statusBarInsetVisible = true,
        )
        assertFalse(ghostEnv.isImeVisible)
        assertNull(ghostEnv.imeBounds)

        // 4. Multiple valid IME sub-windows combine into enclosing top
        val multiImeEnv = WindowSnapshotAnalyzer.analyze(
            screenBounds = pixel9Portrait,
            density = pixel9Density,
            foregroundAppPackage = "org.telegram.messenger",
            windows = listOf(
                ObservedWindow(id = 1, kind = WindowKind.APPLICATION, bounds = pixel9Portrait),
                ObservedWindow(id = 2, kind = WindowKind.INPUT_METHOD, bounds = ScreenRect(0, 1500, 1080, 2424)),
                ObservedWindow(id = 3, kind = WindowKind.INPUT_METHOD, bounds = ScreenRect(0, 1250, 1080, 1500)),
            ),
            statusBarInsetVisible = true,
        )
        assertTrue(multiImeEnv.isImeVisible)
        assertEquals(ScreenRect(0, 1250, 1080, 2424), multiImeEnv.imeBounds)

        // 5. Tall IME leaving < 48 dp (126 px) suppresses with IME_TRIMMED_BELOW_MIN_HEIGHT
        val tallImeEnv = env(isImeVisible = true, imeBounds = ScreenRect(0, 100, 1080, 2424))
        val tallImeEval = EdgeTriggerGeometryCalculator.evaluate(
            EdgeTriggerConfig(imeBehavior = ImeBehavior.TRIM_ABOVE_IME),
            tallImeEnv,
        )
        assertFalse(tallImeEval.leftStrip.isVisible)
        assertEquals(StripSuppressionReason.IME_TRIMMED_BELOW_MIN_HEIGHT, tallImeEval.leftStrip.suppressionReason)
    }

    @Test
    fun android17EdgeToEdgeAppNotMistakenForFullscreen() {
        // Edge-to-edge normal app with full screen APPLICATION window AND statusBarInsetVisible = true
        val edgeToEdgeInsetTrue = WindowSnapshotAnalyzer.analyze(
            screenBounds = pixel9Portrait,
            density = pixel9Density,
            foregroundAppPackage = "com.android.chrome",
            windows = listOf(ObservedWindow(id = 1, kind = WindowKind.APPLICATION, bounds = pixel9Portrait)),
            statusBarInsetVisible = true,
        )
        assertFalse(edgeToEdgeInsetTrue.isFullscreen)
        assertTrue(EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(), edgeToEdgeInsetTrue).leftStrip.isVisible)

        // Fallback when statusBarInsetVisible is null but SYSTEM status bar window is present
        val edgeToEdgeSystemWindow = WindowSnapshotAnalyzer.analyze(
            screenBounds = pixel9Portrait,
            density = pixel9Density,
            foregroundAppPackage = "com.android.chrome",
            windows = listOf(
                ObservedWindow(id = 1, kind = WindowKind.APPLICATION, bounds = pixel9Portrait),
                ObservedWindow(id = 2, kind = WindowKind.SYSTEM, bounds = ScreenRect(0, 0, 1080, 132)),
            ),
            statusBarInsetVisible = null,
        )
        assertFalse(edgeToEdgeSystemWindow.isFullscreen)

        // True immersive fullscreen (status bar hidden)
        val immersiveEnv = WindowSnapshotAnalyzer.analyze(
            screenBounds = pixel9Portrait,
            density = pixel9Density,
            foregroundAppPackage = "com.example.video",
            windows = listOf(ObservedWindow(id = 1, kind = WindowKind.APPLICATION, bounds = pixel9Portrait)),
            statusBarInsetVisible = false,
        )
        assertTrue(immersiveEnv.isFullscreen)
        val suppressed = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(autoHideInFullscreen = true), immersiveEnv)
        assertFalse(suppressed.leftStrip.isVisible)
        assertEquals(StripSuppressionReason.FULLSCREEN, suppressed.leftStrip.suppressionReason)

        // Opt-out autoHideInFullscreen = false keeps strips visible
        val overrideEval = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(autoHideInFullscreen = false), immersiveEnv)
        assertTrue(overrideEval.leftStrip.isVisible)
    }

    @Test
    fun perEdgeRoles5AExclusionMatchingWindowPrecedenceAndExternalPackagePreservation() {
        val gboardPkg = "com.google.android.inputmethod.latin"
        val telegramPkg = "org.telegram.messenger"
        val chromePkg = "com.android.chrome"
        val fbOverlayPkg = "com.facebook.orca"
        val knownNonApps = setOf(WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE, gboardPkg)

        val config = EdgeTriggerConfig(
            leftEdge = EdgeBehaviorConfig(role = EdgeRole.SLIDEBAR, pinnedSetBinding = PinnedSetBinding.PER_EDGE),
            rightEdge = EdgeBehaviorConfig(role = EdgeRole.SLIDE, pinnedSetBinding = PinnedSetBinding.PER_EDGE),
            appExclusions = mapOf(telegramPkg to EdgeExclusionMode.LEFT_ONLY),
        )

        // 1C slots + 5A LEFT_ONLY exclusion on Telegram
        val telegramEval = EdgeTriggerGeometryCalculator.evaluate(config, env(foregroundAppPackage = telegramPkg))
        assertEquals(EdgeRole.SLIDEBAR, telegramEval.leftStrip.role)
        assertEquals(PinnedSetSlot.LEFT, telegramEval.leftStrip.pinnedSetSlot)
        assertFalse(telegramEval.leftStrip.isVisible)
        assertEquals(StripSuppressionReason.EXCLUDED_APP, telegramEval.leftStrip.suppressionReason)
        assertTrue(telegramEval.rightStrip.isVisible)
        assertEquals(EdgeRole.SLIDE, telegramEval.rightStrip.role)
        assertEquals(PinnedSetSlot.RIGHT, telegramEval.rightStrip.pinnedSetSlot)

        // Counterexample: Opening Gboard IME (matchingWindow = INPUT_METHOD) must NOT clobber Telegram
        val imeOpenPkg = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
            currentForegroundPackage = telegramPkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 20,
            eventPackageName = gboardPkg,
            windows = listOf(
                ObservedWindow(id = 10, kind = WindowKind.APPLICATION, bounds = pixel9Portrait),
                ObservedWindow(id = 20, kind = WindowKind.INPUT_METHOD, bounds = ScreenRect(0, 1400, 1080, 2424)),
            ),
            knownNonAppPackages = knownNonApps,
        )
        assertEquals(telegramPkg, imeOpenPkg)

        // Counterexample: Closing Gboard or popup where matchingWindow == null (eventWindowId = -1 or window already gone)
        val imeClosingNoWindow = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
            currentForegroundPackage = telegramPkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = -1,
            eventPackageName = gboardPkg,
            windows = listOf(ObservedWindow(id = 10, kind = WindowKind.APPLICATION, bounds = pixel9Portrait)),
            knownNonAppPackages = knownNonApps,
        )
        assertEquals(telegramPkg, imeClosingNoWindow)

        val imeRemovedWindow = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
            currentForegroundPackage = telegramPkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 20,
            eventPackageName = gboardPkg,
            windows = emptyList(),
            knownNonAppPackages = knownNonApps,
        )
        assertEquals(telegramPkg, imeRemovedWindow)

        // CRITICAL COUNTEREXAMPLE (Ronda 3): When Gboard opens a real APPLICATION window (e.g. Gboard Settings),
        // matchingWindow.kind == APPLICATION takes precedence over knownNonAppPackages and wakes up LEFT strip!
        val gboardSettingsPkg = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
            currentForegroundPackage = telegramPkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 30,
            eventPackageName = gboardPkg,
            windows = listOf(ObservedWindow(id = 30, kind = WindowKind.APPLICATION, bounds = pixel9Portrait)),
            knownNonAppPackages = knownNonApps,
        )
        assertEquals(gboardPkg, gboardSettingsPkg)
        val gboardSettingsEval = EdgeTriggerGeometryCalculator.evaluate(config, env(foregroundAppPackage = gboardSettingsPkg))
        assertTrue(gboardSettingsEval.leftStrip.isVisible)
        assertEquals(StripSuppressionReason.NONE, gboardSettingsEval.leftStrip.suppressionReason)

        // Meanwhile, WindowKind.SYSTEM with gboardPkg still does not clobber
        val gboardSystemIgnored = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
            currentForegroundPackage = telegramPkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 31,
            eventPackageName = gboardPkg,
            windows = listOf(ObservedWindow(id = 31, kind = WindowKind.SYSTEM, bounds = ScreenRect(0, 1800, 1080, 2424))),
            knownNonAppPackages = knownNonApps,
        )
        assertEquals(telegramPkg, gboardSystemIgnored)

        // WindowKind.SYSTEM overlay from a user app (chat head) does not clobber Telegram,
        // and because it is not added to knownNonAppPackages, its real Activity later works even if matchingWindow == null
        val afterSystemOverlay = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
            currentForegroundPackage = telegramPkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 40,
            eventPackageName = fbOverlayPkg,
            windows = listOf(ObservedWindow(id = 40, kind = WindowKind.SYSTEM, bounds = ScreenRect(0, 200, 200, 400))),
            knownNonAppPackages = knownNonApps,
        )
        assertEquals(telegramPkg, afterSystemOverlay)

        val fbRealActivityWithNullWindow = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
            currentForegroundPackage = telegramPkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = -1,
            eventPackageName = fbOverlayPkg,
            windows = emptyList(),
            knownNonAppPackages = knownNonApps,
        )
        assertEquals(fbOverlayPkg, fbRealActivityWithNullWindow)

        // SystemUI and non-WINDOW_STATE_CHANGED events never clobber
        assertEquals(
            telegramPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 50,
                eventPackageName = WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE,
                windows = listOf(ObservedWindow(id = 50, kind = WindowKind.APPLICATION, bounds = pixel9Portrait)),
                knownNonAppPackages = knownNonApps,
            ),
        )
        assertEquals(
            telegramPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOWS_CHANGED_EVENT,
                eventWindowId = 51,
                eventPackageName = chromePkg,
                windows = listOf(ObservedWindow(id = 51, kind = WindowKind.APPLICATION, bounds = pixel9Portrait)),
                knownNonAppPackages = knownNonApps,
            ),
        )

        // RuntimeHub preserves lastExternalForegroundPackage across MainActivity visit
        val hub = EdgeTriggerRuntimeHub(ownPackageName = "com.switchr.app")
        hub.onSessionConnected(sessionId = 1L, passthroughApiSupported = true)
        val coordinator = EdgeTriggerOverlayCoordinator(
            sessionId = 1L,
            ownPackageName = "com.switchr.app",
            runtimeHub = hub,
            bridge = object : OverlayStripPlatformBridge {
                override fun applyOverlayState(
                    config: EdgeTriggerConfig,
                    env: WindowEnvironmentSnapshot,
                    evaluation: EdgeTriggerEvaluation,
                ): OverlayApplyOutcome = OverlayApplyOutcome()

                override fun clearPassthroughRegions() = Unit
                override fun detachViews() = Unit
            },
        )
        coordinator.evaluateAndApply(env(foregroundAppPackage = telegramPkg), config)
        coordinator.evaluateAndApply(env(foregroundAppPackage = "com.switchr.app"), config)

        assertEquals("com.switchr.app", hub.diagnosticsFlow.value.foregroundAppPackage)
        assertEquals(telegramPkg, hub.diagnosticsFlow.value.lastExternalForegroundPackage)

        hub.onSessionDisconnected(1L)
        assertNull(hub.diagnosticsFlow.value.lastExternalForegroundPackage)
    }

    @Test
    fun planAAndPlanBPartitionConservesExactAreaAcrossAllStripCombinations() {
        val planAConfig = EdgeTriggerConfig(coexistenceMode = BackCoexistenceMode.PLAN_A_OVERLAY_EXCLUSION)
        val planAEval = EdgeTriggerGeometryCalculator.evaluate(planAConfig, env())
        assertFalse(planAEval.shouldApplyPassthroughRegion)
        assertTrue(planAEval.passthroughRects.isEmpty())

        val configs = listOf(
            // Both visible, 0 dp buffer
            EdgeTriggerConfig(
                coexistenceMode = BackCoexistenceMode.PLAN_B_PASSTHROUGH_CALIBRATED,
                planBBottomExtraBufferDp = 0,
            ),
            // Both visible, 48 dp buffer
            EdgeTriggerConfig(
                coexistenceMode = BackCoexistenceMode.PLAN_B_PASSTHROUGH_CALIBRATED,
                planBBottomExtraBufferDp = 48,
            ),
            // Left only (Right disabled)
            EdgeTriggerConfig(
                rightEdge = EdgeBehaviorConfig(role = EdgeRole.DISABLED),
                coexistenceMode = BackCoexistenceMode.PLAN_B_PASSTHROUGH_CALIBRATED,
            ),
            // Right only (Left excluded via 5A)
            EdgeTriggerConfig(
                coexistenceMode = BackCoexistenceMode.PLAN_B_PASSTHROUGH_CALIBRATED,
                appExclusions = mapOf("org.telegram.messenger" to EdgeExclusionMode.LEFT_ONLY),
            ),
            // Neither visible (BOTH excluded)
            EdgeTriggerConfig(
                coexistenceMode = BackCoexistenceMode.PLAN_B_PASSTHROUGH_CALIBRATED,
                appExclusions = mapOf("org.telegram.messenger" to EdgeExclusionMode.BOTH),
            ),
        )

        val bottomThird = ScreenRect(0, 1616, 1080, 2424)
        for (cfg in configs) {
            val eval = EdgeTriggerGeometryCalculator.evaluate(cfg, env())
            assertTrue(eval.shouldApplyPassthroughRegion)
            val leftVisible = eval.leftStrip.bounds.takeIf { eval.leftStrip.isVisible }
            val rightVisible = eval.rightStrip.bounds.takeIf { eval.rightStrip.isVisible }
            assertExactPartition(pixel9Portrait, leftVisible, rightVisible, eval.passthroughRects)

            // Confirm bottom 1/3 area is 100% covered by passthrough rects
            val bottomCoveredArea = eval.passthroughRects.mapNotNull { it.intersect(bottomThird) }.sumOf { it.area }
            assertEquals(bottomThird.area, bottomCoveredArea)
        }
    }

    @Test
    fun swipeDetectorZonesMultipleMovesDriftAndNonFiniteCounterexamples() {
        val leftDetector = EdgeSwipeGestureDetector(EdgeSide.LEFT)
        val leftStrip = ScreenRect(0, 0, 53, 1616)
        val threshold = 36f

        // TOP zone (< 1/3 = 808) with 20 MOVE events -> strictly 1 capture
        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, 10f, 300f, 100L, leftStrip, 2424, threshold))
        var captures = 0
        for (i in 1..20) {
            val res = leftDetector.onTouchEvent(
                action = TouchAction.MOVE,
                rawX = 10f + i * 10f,
                rawY = 300f,
                eventTimeMs = 100L + i * 8L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            )
            if (res != null) {
                captures++
                assertEquals(EdgeSide.LEFT, res.edge)
                assertEquals(VerticalHitZone.TOP, res.verticalZone)
                assertTrue(res.inwardDeltaXPx >= threshold)
            }
        }
        assertEquals(1, captures)
        assertNull(leftDetector.onTouchEvent(TouchAction.UP, 210f, 300f, 300L, leftStrip, 2424, threshold))

        // UPPER_CENTER zone on RIGHT edge
        val rightDetector = EdgeSwipeGestureDetector(EdgeSide.RIGHT)
        val rightStrip = ScreenRect(1027, 0, 1080, 1616)
        assertNull(rightDetector.onTouchEvent(TouchAction.DOWN, 1070f, 1200f, 400L, rightStrip, 2424, threshold))
        val upperCenter = rightDetector.onTouchEvent(TouchAction.MOVE, 1020f, 1205f, 440L, rightStrip, 2424, threshold)
        assertEquals(VerticalHitZone.UPPER_CENTER, upperCenter?.verticalZone)
        assertNull(rightDetector.onTouchEvent(TouchAction.CANCEL, 1020f, 1205f, 450L, rightStrip, 2424, threshold))

        // CENTER zone (>= 2/3)
        assertNull(rightDetector.onTouchEvent(TouchAction.DOWN, 1070f, 1616f, 500L, rightStrip, 2424, threshold))
        val center = rightDetector.onTouchEvent(TouchAction.MOVE, 1020f, 1616f, 532L, rightStrip, 2424, threshold)
        assertEquals(VerticalHitZone.CENTER, center?.verticalZone)
        rightDetector.onTouchEvent(TouchAction.UP, 1020f, 1616f, 550L, rightStrip, 2424, threshold)

        // Vertical scroll drift cancels gesture even if later moving inward
        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, 20f, 500f, 600L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.MOVE, 22f, 580f, 616L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.MOVE, 120f, 580f, 632L, leftStrip, 2424, threshold))
        leftDetector.onTouchEvent(TouchAction.UP, 120f, 580f, 640L, leftStrip, 2424, threshold)

        // Non-finite counterexamples: NaN / Infinity / non-positive threshold must return null and reset safely
        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, 10f, 400f, 700L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.MOVE, Float.NaN, 400f, 710L, leftStrip, 2424, threshold))
        // Tracking was reset by NaN, so subsequent MOVE without DOWN does not fire
        assertNull(leftDetector.onTouchEvent(TouchAction.MOVE, 90f, 400f, 720L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, Float.POSITIVE_INFINITY, 400f, 730L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, 10f, Float.NEGATIVE_INFINITY, 740L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, 10f, 400f, 750L, leftStrip, 2424, 0f))
        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, 10f, 400f, 760L, leftStrip, 2424, threshold, maxDriftRatio = Float.NaN))
    }

    @Test
    fun modelsCanonicalEqualityValidationDefensiveCopiesAndBridgeFaultIsolation() {
        // Canonical normalization of EdgeExclusionMode.NONE
        val defaultCfg = EdgeTriggerConfig()
        val withNoneCfg = EdgeTriggerConfig(appExclusions = mapOf("org.telegram.messenger" to EdgeExclusionMode.NONE))
        val copiedNoneCfg = defaultCfg.copy(appExclusions = mapOf("com.android.chrome" to EdgeExclusionMode.NONE))
        assertEquals(defaultCfg, withNoneCfg)
        assertEquals(defaultCfg.hashCode(), withNoneCfg.hashCode())
        assertEquals(defaultCfg, copiedNoneCfg)
        assertTrue(withNoneCfg.appExclusions.isEmpty())

        // Defensive copy immunity against external collection mutations
        val externalExclusions = mutableMapOf("org.telegram.messenger" to EdgeExclusionMode.LEFT_ONLY)
        val cfg = EdgeTriggerConfig(appExclusions = externalExclusions)
        externalExclusions["com.android.chrome"] = EdgeExclusionMode.BOTH
        externalExclusions.clear()
        assertEquals(EdgeExclusionMode.LEFT_ONLY, cfg.exclusionForPackage("org.telegram.messenger"))
        assertEquals(EdgeExclusionMode.NONE, cfg.exclusionForPackage("com.android.chrome"))

        val externalRects = mutableListOf(ScreenRect(0, 1616, 1080, 2424))
        val diag = EdgeTriggerDiagnosticsState(passthroughRects = externalRects)
        externalRects.clear()
        assertEquals(1, diag.passthroughRects.size)

        // Validation failures
        assertThrowsIllegalArgument("inverted ScreenRect") { ScreenRect(10, 0, 5, 10) }
        assertThrowsIllegalArgument("NaN topOffsetFraction") { OrientationTriggerProfile(topOffsetFraction = Float.NaN) }
        assertThrowsIllegalArgument("sum > 1.0") { OrientationTriggerProfile(topOffsetFraction = 0.6f, heightFraction = 0.6f) }
        assertThrowsIllegalArgument("thicknessDp > 64") { OrientationTriggerProfile(thicknessDp = 65) }
        assertThrowsIllegalArgument("buffer > 120") { EdgeTriggerConfig(planBBottomExtraBufferDp = 121) }
        assertThrowsIllegalArgument("blank exclusion key") {
            EdgeTriggerConfig(appExclusions = mapOf("   " to EdgeExclusionMode.NONE))
        }
        assertThrowsIllegalArgument("untrimmed exclusion key") {
            EdgeTriggerConfig(appExclusions = mapOf(" com.app " to EdgeExclusionMode.LEFT_ONLY))
        }
        assertThrowsIllegalArgument("SwipeRecord ratio > 1") {
            EdgeSwipeRecord(1L, EdgeSide.LEFT, EdgeRole.SLIDE, 1.2f, 0.5f, VerticalHitZone.TOP, 40f, 10L)
        }
        assertThrowsIllegalArgument("DiagnosticsState NaN density") {
            EdgeTriggerDiagnosticsState(density = Float.NaN)
        }

        // Failed updateConfig must leave existing config intact
        val hub = EdgeTriggerRuntimeHub()
        val initial = hub.configFlow.value
        assertThrowsIllegalArgument("invalid updateConfig") {
            hub.updateConfig { it.copy(planBBottomExtraBufferDp = 200) }
        }
        assertEquals(initial, hub.configFlow.value)

        // Pure JVM fault injection on OverlayStripPlatformBridge without android.util.Log
        val loggedErrors = mutableListOf<String>()
        val throwingBridge = object : OverlayStripPlatformBridge {
            override fun applyOverlayState(
                config: EdgeTriggerConfig,
                env: WindowEnvironmentSnapshot,
                evaluation: EdgeTriggerEvaluation,
            ): OverlayApplyOutcome {
                throw IllegalStateException("WindowManager died")
            }

            override fun clearPassthroughRegions() {
                throw IllegalStateException("Binder dead on clear")
            }

            override fun detachViews() {
                throw IllegalStateException("View already detached")
            }
        }
        hub.onSessionConnected(sessionId = 1L, passthroughApiSupported = true)
        val coordinator = EdgeTriggerOverlayCoordinator(
            sessionId = 1L,
            runtimeHub = hub,
            bridge = throwingBridge,
            onErrorLogger = { msg, _ -> loggedErrors += msg },
        )

        coordinator.evaluateAndApply(env(), EdgeTriggerConfig())
        assertEquals(1, loggedErrors.size)
        assertEquals(StripSuppressionReason.ATTACHMENT_FAILED, hub.diagnosticsFlow.value.leftStrip.suppressionReason)
        assertEquals(StripSuppressionReason.ATTACHMENT_FAILED, hub.diagnosticsFlow.value.rightStrip.suppressionReason)

        coordinator.teardown(clearPassthrough = true)
        assertEquals(3, loggedErrors.size)
    }

    private class FakeStripView {
        var visible: Boolean = false
        var exclusionClearedCount: Int = 0
        var applyStateCallCount: Int = 0
        var applyStateWhileVisibleCount: Int = 0
    }

    private class FakeWindowParams(
        val layout: StripWindowLayout,
    )

    private class SynchronizerHarness(
        val synchronizer: StripOverlaySynchronizer<FakeStripView, FakeWindowParams>,
        val fakeView: FakeStripView,
        val hub: EdgeTriggerRuntimeHub,
        val coordinator: EdgeTriggerOverlayCoordinator,
        val errors: MutableList<String>,
        val getAddCalls: () -> Int,
        val getUpdateCalls: () -> Int,
        val getDetachCalls: () -> Int,
        val setThrowOnUpdate: (Boolean) -> Unit,
    )

    private fun createSynchronizerHarness(): SynchronizerHarness {
        val fakeView = FakeStripView()
        var addCalls = 0
        var updateCalls = 0
        var detachCalls = 0
        var throwOnUpdate = false
        val errors = mutableListOf<String>()

        val synchronizer = StripOverlaySynchronizer<FakeStripView, FakeWindowParams>(
            createView = { fakeView },
            createLayoutParams = { layout -> FakeWindowParams(layout) },
            extractLayout = { lp -> lp.layout },
            isViewVisible = { view -> view.visible },
            setViewVisible = { view, isVisible -> view.visible = isVisible },
            clearExclusionAndResetGesture = { view -> view.exclusionClearedCount++ },
            addView = { _, _ -> addCalls++ },
            updateViewLayout = { _, _ ->
                updateCalls++
                if (throwOnUpdate) {
                    throw IllegalStateException("WindowManager updateViewLayout failed")
                }
            },
            removeViewImmediate = { _ -> detachCalls++ },
            onErrorLogger = { msg, _ -> errors += msg },
        )

        val hub = EdgeTriggerRuntimeHub()
        hub.onSessionConnected(sessionId = 1L, passthroughApiSupported = true)

        val bridge = object : OverlayStripPlatformBridge {
            override fun applyOverlayState(
                config: EdgeTriggerConfig,
                env: WindowEnvironmentSnapshot,
                evaluation: EdgeTriggerEvaluation,
            ): OverlayApplyOutcome {
                val strip = evaluation.leftStrip
                val desiredLayout = if (strip.isVisible) {
                    StripWindowLayout(
                        x = strip.bounds.left - env.screenBounds.left,
                        y = strip.bounds.top - env.screenBounds.top,
                        width = strip.bounds.width,
                        height = strip.bounds.height,
                    )
                } else {
                    null
                }
                val failed = synchronizer.sync(
                    isVisible = strip.isVisible,
                    desiredLayout = desiredLayout,
                    edgeLabel = strip.edge.name,
                    applyStripState = { v ->
                        v.applyStateCallCount++
                        if (v.visible) {
                            v.applyStateWhileVisibleCount++
                        }
                    },
                )
                return OverlayApplyOutcome(
                    leftAttachmentFailed = failed,
                    rightAttachmentFailed = false,
                    passthroughApiSupported = true,
                    passthroughApplied = false,
                )
            }

            override fun clearPassthroughRegions() = Unit

            override fun detachViews() {
                synchronizer.detach(EdgeSide.LEFT.name)
            }
        }

        val coordinator = EdgeTriggerOverlayCoordinator(
            sessionId = 1L,
            runtimeHub = hub,
            bridge = bridge,
            onErrorLogger = { msg, _ -> errors += msg },
        )

        return SynchronizerHarness(
            synchronizer = synchronizer,
            fakeView = fakeView,
            hub = hub,
            coordinator = coordinator,
            errors = errors,
            getAddCalls = { addCalls },
            getUpdateCalls = { updateCalls },
            getDetachCalls = { detachCalls },
            setThrowOnUpdate = { value -> throwOnUpdate = value },
        )
    }

    @Test
    fun stripOverlaySynchronizerUpdateLayoutFailureRollsBackAndRecoversOnIdenticalBounds() {
        val harness = createSynchronizerHarness()
        val config = EdgeTriggerConfig(imeBehavior = ImeBehavior.TRIM_ABOVE_IME)

        // 1. Initial attach succeeds with full 2/3 height (1616 px)
        harness.coordinator.evaluateAndApply(env(), config)
        val initialLp = harness.synchronizer.committedParams!!
        assertEquals(1, harness.getAddCalls())
        assertEquals(0, harness.getUpdateCalls())
        assertEquals(StripWindowLayout(0, 0, 53, 1616), initialLp.layout)
        assertTrue(harness.fakeView.visible)
        assertEquals(1, harness.fakeView.applyStateCallCount)
        assertFalse(harness.synchronizer.needsLayoutSync)
        assertEquals(StripSuppressionReason.NONE, harness.hub.diagnosticsFlow.value.leftStrip.suppressionReason)

        // 2. Geometry changes (IME trims to 1400 px) and updateViewLayout throws
        harness.setThrowOnUpdate(true)
        val imeEnv = env(isImeVisible = true, imeBounds = ScreenRect(0, 1400, 1080, 2424))
        harness.coordinator.evaluateAndApply(imeEnv, config)

        assertEquals(1, harness.getUpdateCalls())
        assertEquals(1, harness.errors.size)
        assertSame(initialLp, harness.synchronizer.committedParams)
        assertEquals(StripWindowLayout(0, 0, 53, 1616), harness.synchronizer.committedParams?.layout)
        assertFalse(harness.fakeView.visible)
        assertEquals(1, harness.fakeView.exclusionClearedCount)
        assertEquals(1, harness.fakeView.applyStateCallCount)
        assertTrue(harness.synchronizer.needsLayoutSync)
        assertEquals(
            StripSuppressionReason.ATTACHMENT_FAILED,
            harness.hub.diagnosticsFlow.value.leftStrip.suppressionReason,
        )

        // 3. Next tick with identical IME bounds succeeds and recovers via needsLayoutSync
        harness.setThrowOnUpdate(false)
        harness.coordinator.evaluateAndApply(imeEnv, config)

        assertEquals(2, harness.getUpdateCalls())
        val updatedLp = harness.synchronizer.committedParams!!
        assertNotSame(initialLp, updatedLp)
        assertEquals(StripWindowLayout(0, 0, 53, 1400), updatedLp.layout)
        assertTrue(harness.fakeView.visible)
        assertEquals(2, harness.fakeView.applyStateCallCount)
        assertEquals(2, harness.fakeView.applyStateWhileVisibleCount)
        assertFalse(harness.synchronizer.needsLayoutSync)
        assertEquals(StripSuppressionReason.NONE, harness.hub.diagnosticsFlow.value.leftStrip.suppressionReason)

        // 4. Detach cleans up attached state cleanly
        harness.coordinator.teardown(clearPassthrough = true)
        assertEquals(1, harness.getDetachCalls())
        assertNull(harness.synchronizer.view)
        assertNull(harness.synchronizer.committedParams)
        assertFalse(harness.synchronizer.isAttached)
        assertFalse(harness.synchronizer.needsLayoutSync)
    }

    @Test
    fun stripOverlaySynchronizerGoneToVisibleTransientFailureRecoversOnIdenticalBounds() {
        val harness = createSynchronizerHarness()
        val config = EdgeTriggerConfig(imeBehavior = ImeBehavior.HIDE)

        // 1. Initial attach succeeds
        harness.coordinator.evaluateAndApply(env(), config)
        val initialLp = harness.synchronizer.committedParams!!
        assertTrue(harness.fakeView.visible)
        assertEquals(1, harness.fakeView.applyStateCallCount)

        // 2. IME opens under HIDE -> transitions to GONE and clears exclusion
        harness.coordinator.evaluateAndApply(
            env(isImeVisible = true, imeBounds = ScreenRect(0, 1400, 1080, 2424)),
            config,
        )
        assertFalse(harness.fakeView.visible)
        assertEquals(1, harness.fakeView.exclusionClearedCount)
        assertSame(initialLp, harness.synchronizer.committedParams)

        // 3. IME closes (identical bounds 0,0,53,1616), transient updateViewLayout failure during GONE -> VISIBLE
        harness.setThrowOnUpdate(true)
        harness.coordinator.evaluateAndApply(env(), config)

        assertEquals(1, harness.getUpdateCalls())
        assertFalse(harness.fakeView.visible)
        assertEquals(2, harness.fakeView.exclusionClearedCount)
        assertEquals(1, harness.fakeView.applyStateCallCount)
        assertSame(initialLp, harness.synchronizer.committedParams)
        assertTrue(harness.synchronizer.needsLayoutSync)
        assertEquals(
            StripSuppressionReason.ATTACHMENT_FAILED,
            harness.hub.diagnosticsFlow.value.leftStrip.suppressionReason,
        )

        // 4. Next tick with identical bounds recovers VISIBLE, exclusion state, and NONE
        harness.setThrowOnUpdate(false)
        harness.coordinator.evaluateAndApply(env(), config)

        assertEquals(2, harness.getUpdateCalls())
        assertTrue(harness.fakeView.visible)
        assertEquals(2, harness.fakeView.applyStateCallCount)
        assertEquals(2, harness.fakeView.applyStateWhileVisibleCount)
        assertFalse(harness.synchronizer.needsLayoutSync)
        assertEquals(StripSuppressionReason.NONE, harness.hub.diagnosticsFlow.value.leftStrip.suppressionReason)
    }

    @Test
    fun passthroughRegionTransactionRollbackAndIndependentClearCounterexamples() {
        // Case A: apply rolls back gesture detection when touch exploration throws
        var rollbackCalls = 0
        try {
            PassthroughRegionTransaction.apply(
                applyGestureDetection = { },
                applyTouchExploration = { throw IllegalStateException("touch failed") },
                rollbackGestureDetection = { rollbackCalls++ },
            )
            fail("Expected IllegalStateException from apply")
        } catch (e: IllegalStateException) {
            assertEquals("touch failed", e.message)
        }
        assertEquals(1, rollbackCalls)

        // Case B: rollback exception is added as suppressed and never masks primary exception
        try {
            PassthroughRegionTransaction.apply(
                applyGestureDetection = { },
                applyTouchExploration = { throw IllegalStateException("primary touch") },
                rollbackGestureDetection = { throw IllegalArgumentException("rollback failed") },
            )
            fail("Expected primary IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("primary touch", e.message)
            assertEquals(1, e.suppressed.size)
            assertTrue(e.suppressed[0] is IllegalArgumentException)
            assertEquals("rollback failed", e.suppressed[0].message)
        }

        // Case C: clear invokes touch exploration clear even when gesture detection clear throws
        var touchClearCalls = 0
        try {
            PassthroughRegionTransaction.clear(
                clearGestureDetection = { throw IllegalStateException("gesture clear failed") },
                clearTouchExploration = { touchClearCalls++ },
            )
            fail("Expected IllegalStateException from clear")
        } catch (e: IllegalStateException) {
            assertEquals("gesture clear failed", e.message)
        }
        assertEquals(1, touchClearCalls)

        // Case D: clear invokes both and suppresses secondary failure if both throw
        var secondTouchClearCalls = 0
        try {
            PassthroughRegionTransaction.clear(
                clearGestureDetection = { throw IllegalStateException("gesture clear failed") },
                clearTouchExploration = {
                    secondTouchClearCalls++
                    throw IllegalArgumentException("touch clear failed")
                },
            )
            fail("Expected first IllegalStateException from clear")
        } catch (e: IllegalStateException) {
            assertEquals("gesture clear failed", e.message)
            assertEquals(1, secondTouchClearCalls)
            assertEquals(1, e.suppressed.size)
            assertTrue(e.suppressed[0] is IllegalArgumentException)
        }
    }
}
