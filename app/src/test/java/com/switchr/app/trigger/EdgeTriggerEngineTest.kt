package com.switchr.app.trigger

import com.switchr.app.model.EdgeSide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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

    private fun assertThrowsIllegalArgument(caseName: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException for: $caseName")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun standard200DpCapEnforcesFloorAndSupportsFreeVerticalPositioningWithoutCrashing() {
        // Default Portrait: topOffsetFraction = 0.22f, standardHeightDp = 200 -> 525 px at 2.625f
        val defaultEval = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(), env())
        assertEquals(ScreenOrientation.PORTRAIT, defaultEval.orientation)
        assertTrue(defaultEval.leftStrip.isVisible)
        assertTrue(defaultEval.rightStrip.isVisible)
        assertEquals(StripSuppressionReason.NONE, defaultEval.leftStrip.suppressionReason)
        assertEquals(ScreenRect(0, 533, 53, 1058), defaultEval.leftStrip.bounds)
        assertEquals(ScreenRect(1027, 533, 1080, 1058), defaultEval.rightStrip.bounds)
        assertEquals(525, defaultEval.leftStrip.bounds.height)
        assertEquals(200, defaultEval.leftStrip.effectiveHeightDp)
        assertFalse(defaultEval.leftStrip.isShiftedByIme)
        assertEquals(533f / 2424f, defaultEval.leftStrip.effectiveTopRatio, 0.001f)
        assertEquals(1058f / 2424f, defaultEval.leftStrip.effectiveBottomRatio, 0.001f)

        // Default Landscape: topOffsetFraction = 0.0f -> 0..525
        val defaultLandscapeEval = EdgeTriggerGeometryCalculator.evaluate(
            EdgeTriggerConfig(),
            env(screenBounds = pixel9Landscape),
        )
        assertEquals(ScreenOrientation.LANDSCAPE, defaultLandscapeEval.orientation)
        assertEquals(ScreenRect(0, 0, 53, 525), defaultLandscapeEval.leftStrip.bounds)

        // Strict floor across integer and fractional densities: never exceed floor(200 * density)
        for (density in listOf(2.625f, 2.628f, 2.75f, 3.0f)) {
            val eval = EdgeTriggerGeometryCalculator.evaluate(
                EdgeTriggerConfig(),
                env(density = density),
            )
            val floorMaxPx = (200 * density).toInt()
            assertEquals(floorMaxPx, eval.leftStrip.bounds.height)
            assertTrue(eval.leftStrip.bounds.height <= floorMaxPx)
        }

        // Free vertical positioning across 0.0, 0.22, 0.50, 0.85 preserves full 525 px height
        val expectedBoundsByOffset = listOf(
            0.0f to ScreenRect(0, 0, 53, 525),
            0.22f to ScreenRect(0, 533, 53, 1058),
            0.50f to ScreenRect(0, 1212, 53, 1737),
            0.85f to ScreenRect(0, 1899, 53, 2424), // Clamped bottom, preserves 525 px
        )
        for ((offset, expectedRect) in expectedBoundsByOffset) {
            val cfg = EdgeTriggerConfig(
                portraitProfile = OrientationTriggerProfile(topOffsetFraction = offset),
            )
            val eval = EdgeTriggerGeometryCalculator.evaluate(cfg, env())
            assertEquals("offset=$offset", expectedRect, eval.leftStrip.bounds)
            assertEquals("height preserved at offset=$offset", 525, eval.leftStrip.bounds.height)
        }

        // Switching from topOffsetFraction = 0.85f to EXTENDED_ABOVE_200DP (2/3 height) never throws
        val bottomExtendedCfg = EdgeTriggerConfig(
            coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
            portraitProfile = OrientationTriggerProfile(
                topOffsetFraction = 0.85f,
                extendedHeightFraction = OrientationTriggerProfile.TWO_THIRDS_FRACTION,
            ),
        )
        val bottomExtendedEval = EdgeTriggerGeometryCalculator.evaluate(bottomExtendedCfg, env())
        assertTrue(bottomExtendedEval.leftStrip.isVisible)
        assertEquals(ScreenRect(0, 808, 53, 2424), bottomExtendedEval.leftStrip.bounds)
        assertEquals(1616, bottomExtendedEval.leftStrip.bounds.height)
    }

    @Test
    fun extendedAbove200DpModeAllowsFractionalHeightsAbove200Dp() {
        val extendedConfig = EdgeTriggerConfig(
            coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
            portraitProfile = OrientationTriggerProfile(
                topOffsetFraction = 0f,
                extendedHeightFraction = OrientationTriggerProfile.TWO_THIRDS_FRACTION,
            ),
        )
        val eval = EdgeTriggerGeometryCalculator.evaluate(extendedConfig, env())
        assertTrue(eval.leftStrip.isVisible)
        assertEquals(ScreenRect(0, 0, 53, 1616), eval.leftStrip.bounds)
        assertEquals(616, eval.leftStrip.effectiveHeightDp)

        val bottomThird = ScreenRect(0, 1616, 1080, 2424)
        assertNull(eval.leftStrip.bounds.intersect(bottomThird))
        assertNull(eval.rightStrip.bounds.intersect(bottomThird))

        val fullHeightCfg = extendedConfig.copy(
            portraitProfile = OrientationTriggerProfile(
                topOffsetFraction = 0f,
                extendedHeightFraction = 1.0f,
            ),
        )
        val fullEval = EdgeTriggerGeometryCalculator.evaluate(fullHeightCfg, env())
        assertEquals(ScreenRect(0, 0, 53, 2424), fullEval.leftStrip.bounds)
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
        for (mode in BackCoexistenceMode.entries) {
            val cfg = EdgeTriggerConfig(coexistenceMode = mode)
            for (badEnv in degenerates) {
                val eval = EdgeTriggerGeometryCalculator.evaluate(cfg, badEnv)
                assertFalse(eval.leftStrip.isVisible)
                assertFalse(eval.rightStrip.isVisible)
                assertEquals(StripSuppressionReason.INVALID_SCREEN_BOUNDS, eval.leftStrip.suppressionReason)
                assertEquals(StripSuppressionReason.INVALID_SCREEN_BOUNDS, eval.rightStrip.suppressionReason)
            }

            // Liveness: valid bounds restore visible strips immediately
            val recovered = EdgeTriggerGeometryCalculator.evaluate(cfg, env())
            assertTrue(recovered.leftStrip.isVisible)
            assertTrue(recovered.rightStrip.isVisible)
        }
    }

    @Test
    fun nonZeroOriginScreenBoundsAnchorStripsAndEffectiveRatios() {
        val offsetScreen = ScreenRect(10, 20, 1090, 2444)
        val eval = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(), env(screenBounds = offsetScreen))

        assertTrue(eval.leftStrip.isVisible)
        assertTrue(eval.rightStrip.isVisible)
        assertEquals(ScreenRect(10, 553, 63, 1078), eval.leftStrip.bounds)
        assertEquals(ScreenRect(1037, 553, 1090, 1078), eval.rightStrip.bounds)
        assertEquals(533f / 2424f, eval.leftStrip.effectiveTopRatio, 0.001f)
        assertEquals(1058f / 2424f, eval.leftStrip.effectiveBottomRatio, 0.001f)
    }

    @Test
    fun orientationProfilesAndAutoPauseInLandscapeRestoreOnPortrait() {
        val customLandscape = OrientationTriggerProfile(
            enabled = true,
            topOffsetFraction = 0.1f,
            standardHeightDp = 150,
            thicknessDp = 24,
        )
        val config = EdgeTriggerConfig(
            landscapeProfile = customLandscape,
            autoPauseInLandscape = false,
        )

        val landscapeEval = EdgeTriggerGeometryCalculator.evaluate(config, env(screenBounds = pixel9Landscape))
        assertEquals(ScreenOrientation.LANDSCAPE, landscapeEval.orientation)
        assertTrue(landscapeEval.leftStrip.isVisible)
        // 150 dp * 2.625 = 393.75 -> floor 393 px; 0.1 * 1080 = 108 -> 108..501
        assertEquals(ScreenRect(0, 108, 63, 501), landscapeEval.leftStrip.bounds)
        assertEquals(ScreenRect(2361, 108, 2424, 501), landscapeEval.rightStrip.bounds)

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
        val disabledPortrait = autoPausedConfig.copy(
            portraitProfile = OrientationTriggerProfile(enabled = false),
        )
        val profileDisabledEval = EdgeTriggerGeometryCalculator.evaluate(disabledPortrait, env(screenBounds = pixel9Portrait))
        assertEquals(StripSuppressionReason.PROFILE_DISABLED, profileDisabledEval.leftStrip.suppressionReason)
    }

    @Test
    fun imeBackGapAndShiftUpPreserveHeightTrimOnlyAgainstTopAndRestoreOnClose() {
        // 1. Strip positioned lower (0.45 -> 1090..1615, 525 px) shifts up above Gboard (imeTop=1500, gap=100dp=263px)
        val lowStripConfig = EdgeTriggerConfig(
            portraitProfile = OrientationTriggerProfile(topOffsetFraction = 0.45f),
            imeBehavior = ImeBehavior.TRIM_ABOVE_IME,
            imeBackGapDp = 100,
        )
        val imeAt1500Env = WindowSnapshotAnalyzer.analyze(
            screenBounds = pixel9Portrait,
            density = pixel9Density,
            foregroundAppPackage = "org.telegram.messenger",
            windows = listOf(
                ObservedWindow(id = 1, kind = WindowKind.APPLICATION, bounds = pixel9Portrait),
                ObservedWindow(id = 2, kind = WindowKind.SYSTEM, bounds = ScreenRect(0, 0, 1080, 132)),
                ObservedWindow(id = 3, kind = WindowKind.INPUT_METHOD, bounds = ScreenRect(0, 1500, 1080, 2424)),
            ),
            statusBarInsetVisible = true,
        )
        assertTrue(imeAt1500Env.isImeVisible)
        assertEquals(ScreenRect(0, 1500, 1080, 2424), imeAt1500Env.imeBounds)

        val shiftedEval = EdgeTriggerGeometryCalculator.evaluate(lowStripConfig, imeAt1500Env)
        assertTrue(shiftedEval.leftStrip.isVisible)
        assertTrue(shiftedEval.leftStrip.isShiftedByIme)
        // availableBottom = 1500 - 263 = 1237; full height 525 preserved -> 712..1237
        assertEquals(ScreenRect(0, 712, 53, 1237), shiftedEval.leftStrip.bounds)
        assertEquals(ScreenRect(1027, 712, 1080, 1237), shiftedEval.rightStrip.bounds)
        assertEquals(525, shiftedEval.leftStrip.bounds.height)
        assertEquals(263, 1500 - shiftedEval.leftStrip.bounds.bottom)

        // Liveness: closing IME restores original 1090..1615 and clears isShiftedByIme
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
        val restored = EdgeTriggerGeometryCalculator.evaluate(lowStripConfig, afterCloseEnv)
        assertEquals(ScreenRect(0, 1090, 53, 1615), restored.leftStrip.bounds)
        assertFalse(restored.leftStrip.isShiftedByIme)

        // 2. Default strip (0.22 -> 533..1058) already above availableBottom (1237) stays unshifted
        val unshiftedEval = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(), imeAt1500Env)
        assertTrue(unshiftedEval.leftStrip.isVisible)
        assertFalse(unshiftedEval.leftStrip.isShiftedByIme)
        assertEquals(ScreenRect(0, 533, 53, 1058), unshiftedEval.leftStrip.bounds)

        // 3. Landscape short screen: shift-up hits top=0 and trims against top edge (imeTop=580 -> available=317 >= 126)
        val landscapeImeEnv = env(
            screenBounds = pixel9Landscape,
            isImeVisible = true,
            imeBounds = ScreenRect(0, 580, 2424, 1080),
        )
        val landscapeShifted = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(), landscapeImeEnv)
        assertTrue(landscapeShifted.leftStrip.isVisible)
        assertTrue(landscapeShifted.leftStrip.isShiftedByIme)
        assertEquals(ScreenRect(0, 0, 53, 317), landscapeShifted.leftStrip.bounds)

        // 4. Tall IME leaving < 48 dp (126 px) above corridor suppresses with IME_TRIMMED_BELOW_MIN_HEIGHT
        val tallImeEnv = env(isImeVisible = true, imeBounds = ScreenRect(0, 363, 1080, 2424)) // 363 - 263 = 100 < 126
        val tallImeEval = EdgeTriggerGeometryCalculator.evaluate(lowStripConfig, tallImeEnv)
        assertFalse(tallImeEval.leftStrip.isVisible)
        assertEquals(StripSuppressionReason.IME_TRIMMED_BELOW_MIN_HEIGHT, tallImeEval.leftStrip.suppressionReason)

        // 5. HIDE and DISABLED IME policies
        val hiddenEval = EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(imeBehavior = ImeBehavior.HIDE), imeAt1500Env)
        assertFalse(hiddenEval.leftStrip.isVisible)
        assertEquals(StripSuppressionReason.IME_HIDDEN, hiddenEval.leftStrip.suppressionReason)

        val disabledPolicyEval = EdgeTriggerGeometryCalculator.evaluate(lowStripConfig.copy(imeBehavior = ImeBehavior.DISABLED), imeAt1500Env)
        assertTrue(disabledPolicyEval.leftStrip.isVisible)
        assertFalse(disabledPolicyEval.leftStrip.isShiftedByIme)
        assertEquals(ScreenRect(0, 1090, 53, 1615), disabledPolicyEval.leftStrip.bounds)

        // 6. Ghost IME counterexamples (0 px or < 64 dp = 168 px) and multi-subwindow enclosing top
        val ghostEnv = WindowSnapshotAnalyzer.analyze(
            screenBounds = pixel9Portrait,
            density = pixel9Density,
            foregroundAppPackage = "org.telegram.messenger",
            windows = listOf(
                ObservedWindow(id = 1, kind = WindowKind.APPLICATION, bounds = pixel9Portrait),
                ObservedWindow(id = 2, kind = WindowKind.INPUT_METHOD, bounds = ScreenRect(0, 2424, 1080, 2424)),
                ObservedWindow(id = 3, kind = WindowKind.INPUT_METHOD, bounds = ScreenRect(0, 2324, 1080, 2424)),
            ),
            statusBarInsetVisible = true,
        )
        assertFalse(ghostEnv.isImeVisible)
        assertNull(ghostEnv.imeBounds)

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
    }

    @Test
    fun android17EdgeToEdgeAppNotMistakenForFullscreen() {
        val edgeToEdgeInsetTrue = WindowSnapshotAnalyzer.analyze(
            screenBounds = pixel9Portrait,
            density = pixel9Density,
            foregroundAppPackage = "com.android.chrome",
            windows = listOf(ObservedWindow(id = 1, kind = WindowKind.APPLICATION, bounds = pixel9Portrait)),
            statusBarInsetVisible = true,
        )
        assertFalse(edgeToEdgeInsetTrue.isFullscreen)
        assertTrue(EdgeTriggerGeometryCalculator.evaluate(EdgeTriggerConfig(), edgeToEdgeInsetTrue).leftStrip.isVisible)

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

        val telegramEval = EdgeTriggerGeometryCalculator.evaluate(config, env(foregroundAppPackage = telegramPkg))
        assertEquals(EdgeRole.SLIDEBAR, telegramEval.leftStrip.role)
        assertEquals(PinnedSetSlot.LEFT, telegramEval.leftStrip.pinnedSetSlot)
        assertFalse(telegramEval.leftStrip.isVisible)
        assertEquals(StripSuppressionReason.EXCLUDED_APP, telegramEval.leftStrip.suppressionReason)
        assertTrue(telegramEval.rightStrip.isVisible)
        assertEquals(EdgeRole.SLIDE, telegramEval.rightStrip.role)
        assertEquals(PinnedSetSlot.RIGHT, telegramEval.rightStrip.pinnedSetSlot)

        // Opening Gboard IME (matchingWindow = INPUT_METHOD) must NOT clobber Telegram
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

        // Closing Gboard or popup where matchingWindow == null must NOT clobber Telegram
        assertEquals(
            telegramPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = -1,
                eventPackageName = gboardPkg,
                windows = listOf(ObservedWindow(id = 10, kind = WindowKind.APPLICATION, bounds = pixel9Portrait)),
                knownNonAppPackages = knownNonApps,
            ),
        )
        assertEquals(
            telegramPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 20,
                eventPackageName = gboardPkg,
                windows = emptyList(),
                knownNonAppPackages = knownNonApps,
            ),
        )

        // When Gboard opens a real APPLICATION window (e.g. Gboard Settings), matchingWindow.kind == APPLICATION
        // takes precedence over knownNonAppPackages and wakes up LEFT strip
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

        // WindowKind.SYSTEM with gboardPkg or user overlay does not clobber nor poison knownNonAppPackages
        assertEquals(
            telegramPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 31,
                eventPackageName = gboardPkg,
                windows = listOf(ObservedWindow(id = 31, kind = WindowKind.SYSTEM, bounds = ScreenRect(0, 1800, 1080, 2424))),
                knownNonAppPackages = knownNonApps,
            ),
        )
        assertEquals(
            telegramPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 40,
                eventPackageName = fbOverlayPkg,
                windows = listOf(ObservedWindow(id = 40, kind = WindowKind.SYSTEM, bounds = ScreenRect(0, 200, 200, 400))),
                knownNonAppPackages = knownNonApps,
            ),
        )
        assertEquals(
            fbOverlayPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = -1,
                eventPackageName = fbOverlayPkg,
                windows = emptyList(),
                knownNonAppPackages = knownNonApps,
            ),
        )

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
        hub.onSessionConnected(sessionId = 1L)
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
    fun swipeDetectorZonesMultipleMovesDriftAndNonFiniteCounterexamples() {
        val leftDetector = EdgeSwipeGestureDetector(EdgeSide.LEFT)
        val leftStrip = ScreenRect(0, 0, 53, 1616)
        val threshold = 36f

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

        val rightDetector = EdgeSwipeGestureDetector(EdgeSide.RIGHT)
        val rightStrip = ScreenRect(1027, 0, 1080, 1616)
        assertNull(rightDetector.onTouchEvent(TouchAction.DOWN, 1070f, 1200f, 400L, rightStrip, 2424, threshold))
        val upperCenter = rightDetector.onTouchEvent(TouchAction.MOVE, 1020f, 1205f, 440L, rightStrip, 2424, threshold)
        assertEquals(VerticalHitZone.UPPER_CENTER, upperCenter?.verticalZone)
        assertNull(rightDetector.onTouchEvent(TouchAction.CANCEL, 1020f, 1205f, 450L, rightStrip, 2424, threshold))

        assertNull(rightDetector.onTouchEvent(TouchAction.DOWN, 1070f, 1616f, 500L, rightStrip, 2424, threshold))
        val center = rightDetector.onTouchEvent(TouchAction.MOVE, 1020f, 1616f, 532L, rightStrip, 2424, threshold)
        assertEquals(VerticalHitZone.CENTER, center?.verticalZone)
        rightDetector.onTouchEvent(TouchAction.UP, 1020f, 1616f, 550L, rightStrip, 2424, threshold)

        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, 20f, 500f, 600L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.MOVE, 22f, 580f, 616L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.MOVE, 120f, 580f, 632L, leftStrip, 2424, threshold))
        leftDetector.onTouchEvent(TouchAction.UP, 120f, 580f, 640L, leftStrip, 2424, threshold)

        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, 10f, 400f, 700L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.MOVE, Float.NaN, 400f, 710L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.MOVE, 90f, 400f, 720L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, Float.POSITIVE_INFINITY, 400f, 730L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, 10f, Float.NEGATIVE_INFINITY, 740L, leftStrip, 2424, threshold))
        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, 10f, 400f, 750L, leftStrip, 2424, 0f))
        assertNull(leftDetector.onTouchEvent(TouchAction.DOWN, 10f, 400f, 760L, leftStrip, 2424, threshold, maxDriftRatio = Float.NaN))
    }

    @Test
    fun modelsCanonicalEqualityValidationDefensiveCopiesAndBridgeFaultIsolation() {
        val defaultCfg = EdgeTriggerConfig()
        val withNoneCfg = EdgeTriggerConfig(appExclusions = mapOf("org.telegram.messenger" to EdgeExclusionMode.NONE))
        val copiedNoneCfg = defaultCfg.copy(appExclusions = mapOf("com.android.chrome" to EdgeExclusionMode.NONE))
        assertEquals(defaultCfg, withNoneCfg)
        assertEquals(defaultCfg.hashCode(), withNoneCfg.hashCode())
        assertEquals(defaultCfg, copiedNoneCfg)
        assertTrue(withNoneCfg.appExclusions.isEmpty())

        val externalExclusions = mutableMapOf("org.telegram.messenger" to EdgeExclusionMode.LEFT_ONLY)
        val cfg = EdgeTriggerConfig(appExclusions = externalExclusions)
        externalExclusions["com.android.chrome"] = EdgeExclusionMode.BOTH
        externalExclusions.clear()
        assertEquals(EdgeExclusionMode.LEFT_ONLY, cfg.exclusionForPackage("org.telegram.messenger"))
        assertEquals(EdgeExclusionMode.NONE, cfg.exclusionForPackage("com.android.chrome"))

        val externalSwipes = mutableListOf(
            EdgeSwipeRecord(1L, EdgeSide.LEFT, EdgeRole.SLIDE, 0.3f, 0.2f, VerticalHitZone.TOP, 40f, 12L),
        )
        val diag = EdgeTriggerDiagnosticsState(recentSwipes = externalSwipes)
        externalSwipes.clear()
        assertEquals(1, diag.recentSwipes.size)

        // Validation failures across profile, config, record, and diagnostics
        assertThrowsIllegalArgument("inverted ScreenRect") { ScreenRect(10, 0, 5, 10) }
        assertThrowsIllegalArgument("NaN topOffsetFraction") { OrientationTriggerProfile(topOffsetFraction = Float.NaN) }
        assertThrowsIllegalArgument("topOffsetFraction > 0.90f") { OrientationTriggerProfile(topOffsetFraction = 0.91f) }
        assertThrowsIllegalArgument("standardHeightDp < 48") { OrientationTriggerProfile(standardHeightDp = 47) }
        assertThrowsIllegalArgument("standardHeightDp > 200") { OrientationTriggerProfile(standardHeightDp = 201) }
        assertThrowsIllegalArgument("extendedHeightFraction < 0.10f") { OrientationTriggerProfile(extendedHeightFraction = 0.09f) }
        assertThrowsIllegalArgument("extendedHeightFraction > 1.0f") { OrientationTriggerProfile(extendedHeightFraction = 1.01f) }
        assertThrowsIllegalArgument("thicknessDp < 8") { OrientationTriggerProfile(thicknessDp = 7) }
        assertThrowsIllegalArgument("thicknessDp > 64") { OrientationTriggerProfile(thicknessDp = 65) }
        assertThrowsIllegalArgument("imeBackGapDp < 0") { EdgeTriggerConfig(imeBackGapDp = -1) }
        assertThrowsIllegalArgument("imeBackGapDp > 200") { EdgeTriggerConfig(imeBackGapDp = 201) }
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
        assertThrowsIllegalArgument("DiagnosticsState negative imeBackGapDp") {
            EdgeTriggerDiagnosticsState(imeBackGapDp = -1)
        }

        // Failed updateConfig leaves existing config intact
        val hub = EdgeTriggerRuntimeHub()
        val initial = hub.configFlow.value
        assertThrowsIllegalArgument("invalid updateConfig") {
            hub.updateConfig { it.copy(imeBackGapDp = 250) }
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

            override fun detachViews() {
                throw IllegalStateException("View already detached")
            }
        }
        hub.onSessionConnected(sessionId = 1L)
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

        coordinator.teardown()
        assertEquals(2, loggedErrors.size)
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
        hub.onSessionConnected(sessionId = 1L)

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
                )
            }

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
        val config = EdgeTriggerConfig(
            portraitProfile = OrientationTriggerProfile(topOffsetFraction = 0.45f),
            imeBehavior = ImeBehavior.TRIM_ABOVE_IME,
            imeBackGapDp = 100,
        )

        // 1. Initial attach succeeds with 200 dp height (1090..1615)
        harness.coordinator.evaluateAndApply(env(), config)
        val initialLp = harness.synchronizer.committedParams!!
        assertEquals(1, harness.getAddCalls())
        assertEquals(0, harness.getUpdateCalls())
        assertEquals(StripWindowLayout(0, 1090, 53, 525), initialLp.layout)
        assertTrue(harness.fakeView.visible)
        assertEquals(1, harness.fakeView.applyStateCallCount)
        assertFalse(harness.synchronizer.needsLayoutSync)
        assertEquals(StripSuppressionReason.NONE, harness.hub.diagnosticsFlow.value.leftStrip.suppressionReason)

        // 2. Geometry shifts up on IME (imeTop=1500 -> 712..1237) and updateViewLayout throws
        harness.setThrowOnUpdate(true)
        val imeEnv = env(isImeVisible = true, imeBounds = ScreenRect(0, 1500, 1080, 2424))
        harness.coordinator.evaluateAndApply(imeEnv, config)

        assertEquals(1, harness.getUpdateCalls())
        assertEquals(1, harness.errors.size)
        assertSame(initialLp, harness.synchronizer.committedParams)
        assertEquals(StripWindowLayout(0, 1090, 53, 525), harness.synchronizer.committedParams?.layout)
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
        assertEquals(StripWindowLayout(0, 712, 53, 525), updatedLp.layout)
        assertTrue(harness.fakeView.visible)
        assertEquals(2, harness.fakeView.applyStateCallCount)
        assertEquals(2, harness.fakeView.applyStateWhileVisibleCount)
        assertFalse(harness.synchronizer.needsLayoutSync)
        assertEquals(StripSuppressionReason.NONE, harness.hub.diagnosticsFlow.value.leftStrip.suppressionReason)

        // 4. Detach cleans up attached state cleanly
        harness.coordinator.teardown()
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

        // 1. Initial attach succeeds (533..1058)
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

        // 3. IME closes (identical bounds 0,533,53,525), transient updateViewLayout failure during GONE -> VISIBLE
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
}
