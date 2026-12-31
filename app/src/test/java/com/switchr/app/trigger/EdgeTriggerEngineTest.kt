package com.switchr.app.trigger

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.HostedAppIdentityResolver
import com.switchr.app.model.WebApkIdentityResolver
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
        foregroundUserId: Int = 0,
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
        foregroundUserId = foregroundUserId,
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
    fun resolveForegroundAppPackageRejectsOwnPackageOverlayHideAndTransientUnlaunchablePackagesWhenWindowMissing() {
        val telegramPkg = "org.telegram.messenger"
        val chromePkg = "com.android.chrome"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val transientPkg = "com.android.permissioncontroller"
        val ownPkg = "com.switchr.app"
        val knownValid = setOf(telegramPkg, chromePkg, homePkg)

        // 1. Pre-hydration (knownValid = null) and post-hydration (knownValid != null):
        //    ownPackageName with matchingWindow == null (View.GONE / overlay hide) never clobbers foreground
        assertEquals(
            telegramPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = -1,
                eventPackageName = ownPkg,
                windows = emptyList(),
                ownPackageName = ownPkg,
                knownValidForegroundPackages = null,
            ),
        )
        assertEquals(
            telegramPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 900,
                eventPackageName = ownPkg,
                windows = listOf(ObservedWindow(id = 10, kind = WindowKind.APPLICATION, bounds = pixel9Portrait)),
                ownPackageName = ownPkg,
                knownValidForegroundPackages = knownValid,
            ),
        )

        // 2. ACCESSIBILITY_OVERLAY window for ownPackageName never clobbers foreground
        assertEquals(
            telegramPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 901,
                eventPackageName = ownPkg,
                windows = listOf(ObservedWindow(id = 901, kind = WindowKind.ACCESSIBILITY_OVERLAY, bounds = pixel9Portrait)),
                ownPackageName = ownPkg,
                knownValidForegroundPackages = knownValid,
            ),
        )

        // 3. Genuine MainActivity (WindowKind.APPLICATION) DOES update foreground to ownPkg
        assertEquals(
            ownPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 902,
                eventPackageName = ownPkg,
                windows = listOf(ObservedWindow(id = 902, kind = WindowKind.APPLICATION, bounds = pixel9Portrait)),
                ownPackageName = ownPkg,
                knownValidForegroundPackages = knownValid,
            ),
        )

        // 4. Transient unlaunchable package with matchingWindow == null is rejected when catalog is hydrated
        assertEquals(
            telegramPkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 903,
                eventPackageName = transientPkg,
                windows = emptyList(),
                ownPackageName = ownPkg,
                knownValidForegroundPackages = knownValid,
            ),
        )

        // 5. Known launchable apps and CATEGORY_HOME launchers with matchingWindow == null are accepted
        assertEquals(
            chromePkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 904,
                eventPackageName = chromePkg,
                windows = emptyList(),
                ownPackageName = ownPkg,
                knownValidForegroundPackages = knownValid,
            ),
        )
        assertEquals(
            homePkg,
            WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = chromePkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 905,
                eventPackageName = homePkg,
                windows = emptyList(),
                ownPackageName = ownPkg,
                knownValidForegroundPackages = knownValid,
            ),
        )
    }

    @Test
    fun swipeDetectorZonesMultipleMovesDriftAndNonFiniteCounterexamples() {
        val leftDetector = EdgeSwipeGestureDetector(EdgeSide.LEFT)
        val leftStrip = ScreenRect(0, 0, 53, 1616)
        val threshold = 36f

        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 10f,
                rawY = 300f,
                eventTimeMs = 100L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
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
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.UP,
                rawX = 210f,
                rawY = 300f,
                eventTimeMs = 300L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )

        val rightDetector = EdgeSwipeGestureDetector(EdgeSide.RIGHT)
        val rightStrip = ScreenRect(1027, 0, 1080, 1616)
        assertNull(
            rightDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 1070f,
                rawY = 1200f,
                eventTimeMs = 400L,
                stripBounds = rightStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        val upperCenter = rightDetector.onTouchEvent(
            action = TouchAction.MOVE,
            rawX = 1020f,
            rawY = 1205f,
            eventTimeMs = 440L,
            stripBounds = rightStrip,
            screenHeightPx = 2424,
            triggerThresholdPx = threshold,
        )
        assertEquals(VerticalHitZone.UPPER_CENTER, upperCenter?.verticalZone)
        assertNull(
            rightDetector.onTouchEvent(
                action = TouchAction.CANCEL,
                rawX = 1020f,
                rawY = 1205f,
                eventTimeMs = 450L,
                stripBounds = rightStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )

        assertNull(
            rightDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 1070f,
                rawY = 1616f,
                eventTimeMs = 500L,
                stripBounds = rightStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        val center = rightDetector.onTouchEvent(
            action = TouchAction.MOVE,
            rawX = 1020f,
            rawY = 1616f,
            eventTimeMs = 532L,
            stripBounds = rightStrip,
            screenHeightPx = 2424,
            triggerThresholdPx = threshold,
        )
        assertEquals(VerticalHitZone.CENTER, center?.verticalZone)
        rightDetector.onTouchEvent(
            action = TouchAction.UP,
            rawX = 1020f,
            rawY = 1616f,
            eventTimeMs = 550L,
            stripBounds = rightStrip,
            screenHeightPx = 2424,
            triggerThresholdPx = threshold,
        )

        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 20f,
                rawY = 500f,
                eventTimeMs = 600L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.MOVE,
                rawX = 22f,
                rawY = 580f,
                eventTimeMs = 616L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.MOVE,
                rawX = 120f,
                rawY = 580f,
                eventTimeMs = 632L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        leftDetector.onTouchEvent(
            action = TouchAction.UP,
            rawX = 120f,
            rawY = 580f,
            eventTimeMs = 640L,
            stripBounds = leftStrip,
            screenHeightPx = 2424,
            triggerThresholdPx = threshold,
        )

        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 10f,
                rawY = 400f,
                eventTimeMs = 700L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.MOVE,
                rawX = Float.NaN,
                rawY = 400f,
                eventTimeMs = 710L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.MOVE,
                rawX = 90f,
                rawY = 400f,
                eventTimeMs = 720L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = Float.POSITIVE_INFINITY,
                rawY = 400f,
                eventTimeMs = 730L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 10f,
                rawY = Float.NEGATIVE_INFINITY,
                eventTimeMs = 740L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 10f,
                rawY = 400f,
                eventTimeMs = 750L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = 0f,
            ),
        )
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 10f,
                rawY = 400f,
                eventTimeMs = 760L,
                stripBounds = leftStrip,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
                maxDriftRatio = Float.NaN,
            ),
        )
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
            EdgeSwipeRecord(
                sequenceId = 1L,
                edge = EdgeSide.LEFT,
                role = EdgeRole.SLIDE,
                targetZone = SwipeTargetZone.SWITCHER,
                touchYRatioInScreen = 0.3f,
                touchYRatioInStrip = 0.2f,
                verticalZone = VerticalHitZone.TOP,
                inwardDeltaXPx = 40f,
                durationMs = 12L,
            ),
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
            EdgeSwipeRecord(
                sequenceId = 1L,
                edge = EdgeSide.LEFT,
                role = EdgeRole.SLIDE,
                targetZone = SwipeTargetZone.SWITCHER,
                touchYRatioInScreen = 1.2f,
                touchYRatioInStrip = 0.5f,
                verticalZone = VerticalHitZone.TOP,
                inwardDeltaXPx = 40f,
                durationMs = 10L,
            )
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
                val hasWindow = strip.isVisible && !strip.windowBounds.isEmpty
                val desiredLayout = if (hasWindow) {
                    StripWindowLayout(
                        x = strip.windowBounds.left - env.screenBounds.left,
                        y = strip.windowBounds.top - env.screenBounds.top,
                        width = strip.windowBounds.width,
                        height = strip.windowBounds.height,
                    )
                } else {
                    null
                }
                val failed = synchronizer.sync(
                    isVisible = hasWindow,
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

    @Test
    fun standard200DpCapDoesNotDelegateBackEvenWhenDelegationModeIsBothEdges() {
        val config = EdgeTriggerConfig(
            coexistenceMode = BackCoexistenceMode.STANDARD_200DP_CAP,
            extendedBackDelegationMode = ExtendedBackDelegationMode.BOTH_EDGES,
        )
        val eval = EdgeTriggerGeometryCalculator.evaluate(config, env())

        assertTrue(eval.leftStrip.isVisible)
        assertTrue(eval.leftStrip.isSwitcherActive)
        assertEquals(eval.leftStrip.bounds, eval.leftStrip.windowBounds)
        assertTrue(eval.leftStrip.delegatedBackZones.isEmpty())
        assertTrue(eval.rightStrip.delegatedBackZones.isEmpty())
        assertEquals(525, eval.leftStrip.bounds.height)
    }

    @Test
    fun extendedAbove200DpBottomSplitRespects24DpMarginAndDisjointness() {
        val config = EdgeTriggerConfig(
            coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
            extendedBackDelegationMode = ExtendedBackDelegationMode.BOTH_EDGES,
            portraitProfile = OrientationTriggerProfile(
                topOffsetFraction = 0f,
                extendedHeightFraction = OrientationTriggerProfile.TWO_THIRDS_FRACTION,
            ),
        )
        val eval = EdgeTriggerGeometryCalculator.evaluate(config, env())
        // 24 dp * 2.625 = 63 px -> 2424 - 63 = 2361
        assertTrue(eval.leftStrip.isVisible)
        assertTrue(eval.leftStrip.isSwitcherActive)
        assertEquals(ScreenRect(0, 0, 53, 1616), eval.leftStrip.bounds)
        assertEquals(listOf(ScreenRect(0, 1616, 53, 2361)), eval.leftStrip.delegatedBackZones)
        assertEquals(ScreenRect(0, 0, 53, 2361), eval.leftStrip.windowBounds)
        assertNull(eval.leftStrip.bounds.intersect(eval.leftStrip.delegatedBackZones.single()))
        assertEquals(listOf(ScreenRect(1027, 1616, 1080, 2361)), eval.rightStrip.delegatedBackZones)
        assertEquals(ScreenRect(1027, 0, 1080, 2361), eval.rightStrip.windowBounds)
    }

    @Test
    fun extendedAbove200DpMiddleStripGeneratesDisjointUpperAndLowerBackZones() {
        val config = EdgeTriggerConfig(
            coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
            extendedBackDelegationMode = ExtendedBackDelegationMode.BOTH_EDGES,
            portraitProfile = OrientationTriggerProfile(
                topOffsetFraction = 0.20f,
                extendedHeightFraction = 0.40f,
            ),
        )
        val eval = EdgeTriggerGeometryCalculator.evaluate(config, env())
        // top = 484, height = round(0.40 * 2424) = 970 -> bottom = 1454; bottom margin = 2361
        assertTrue(eval.leftStrip.isVisible)
        assertTrue(eval.leftStrip.isSwitcherActive)
        assertEquals(ScreenRect(0, 484, 53, 1454), eval.leftStrip.bounds)
        assertEquals(
            listOf(
                ScreenRect(0, 0, 53, 484),
                ScreenRect(0, 1454, 53, 2361),
            ),
            eval.leftStrip.delegatedBackZones,
        )
        assertEquals(ScreenRect(0, 0, 53, 2361), eval.leftStrip.windowBounds)
        for (zone in eval.leftStrip.delegatedBackZones) {
            assertNull(eval.leftStrip.bounds.intersect(zone))
            assertTrue(eval.leftStrip.windowBounds.contains(zone))
        }
        assertNull(eval.leftStrip.delegatedBackZones[0].intersect(eval.leftStrip.delegatedBackZones[1]))
    }

    @Test
    fun extendedSplitWithGboardOpenUnderTrimAboveImeEndsStrictlyAtImeTop() {
        val config = EdgeTriggerConfig(
            coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
            extendedBackDelegationMode = ExtendedBackDelegationMode.BOTH_EDGES,
            imeBehavior = ImeBehavior.TRIM_ABOVE_IME,
            imeBackGapDp = 100,
            portraitProfile = OrientationTriggerProfile(
                topOffsetFraction = 0f,
                extendedHeightFraction = OrientationTriggerProfile.TWO_THIRDS_FRACTION,
            ),
        )
        val imeBounds = ScreenRect(0, 1500, 1080, 2424)
        val imeEnv = env(isImeVisible = true, imeBounds = imeBounds)
        val eval = EdgeTriggerGeometryCalculator.evaluate(config, imeEnv)

        // availableBottom = 1500 - 263 = 1237 -> Switcher 0..1237, Back corridor 1237..1500
        assertTrue(eval.leftStrip.isVisible)
        assertTrue(eval.leftStrip.isSwitcherActive)
        assertTrue(eval.leftStrip.isShiftedByIme)
        assertEquals(ScreenRect(0, 0, 53, 1237), eval.leftStrip.bounds)
        assertEquals(listOf(ScreenRect(0, 1237, 53, 1500)), eval.leftStrip.delegatedBackZones)
        assertEquals(ScreenRect(0, 0, 53, 1500), eval.leftStrip.windowBounds)
        assertNull(eval.leftStrip.windowBounds.intersect(imeBounds))
    }

    @Test
    fun extendedDelegationSurvivesInBackOnlyModeOverImeAndRestoresSwitcherOnClose() {
        val hideConfig = EdgeTriggerConfig(
            coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
            extendedBackDelegationMode = ExtendedBackDelegationMode.BOTH_EDGES,
            imeBehavior = ImeBehavior.HIDE,
            portraitProfile = OrientationTriggerProfile(
                topOffsetFraction = 0f,
                extendedHeightFraction = OrientationTriggerProfile.TWO_THIRDS_FRACTION,
            ),
        )
        val imeEnv = env(isImeVisible = true, imeBounds = ScreenRect(0, 1500, 1080, 2424))
        val backOnlyHide = EdgeTriggerGeometryCalculator.evaluate(hideConfig, imeEnv)

        assertTrue(backOnlyHide.leftStrip.isVisible)
        assertFalse(backOnlyHide.leftStrip.isSwitcherActive)
        assertEquals(ScreenRect.EMPTY, backOnlyHide.leftStrip.bounds)
        assertEquals(ScreenRect(0, 0, 53, 1500), backOnlyHide.leftStrip.windowBounds)
        assertEquals(listOf(ScreenRect(0, 0, 53, 1500)), backOnlyHide.leftStrip.delegatedBackZones)
        assertEquals(StripSuppressionReason.IME_HIDDEN, backOnlyHide.leftStrip.suppressionReason)

        // Tall IME forcing < 48 dp Switcher still keeps Back-only strip alive above imeTop
        val trimConfig = hideConfig.copy(imeBehavior = ImeBehavior.TRIM_ABOVE_IME, imeBackGapDp = 100)
        val tallImeEnv = env(isImeVisible = true, imeBounds = ScreenRect(0, 363, 1080, 2424))
        val backOnlyTallIme = EdgeTriggerGeometryCalculator.evaluate(trimConfig, tallImeEnv)

        assertTrue(backOnlyTallIme.leftStrip.isVisible)
        assertFalse(backOnlyTallIme.leftStrip.isSwitcherActive)
        assertEquals(ScreenRect.EMPTY, backOnlyTallIme.leftStrip.bounds)
        assertEquals(ScreenRect(0, 0, 53, 363), backOnlyTallIme.leftStrip.windowBounds)
        assertEquals(listOf(ScreenRect(0, 0, 53, 363)), backOnlyTallIme.leftStrip.delegatedBackZones)
        assertEquals(StripSuppressionReason.IME_TRIMMED_BELOW_MIN_HEIGHT, backOnlyTallIme.leftStrip.suppressionReason)

        // Closing IME restores full Switcher + Back split
        val restored = EdgeTriggerGeometryCalculator.evaluate(trimConfig, env())
        assertTrue(restored.leftStrip.isVisible)
        assertTrue(restored.leftStrip.isSwitcherActive)
        assertEquals(ScreenRect(0, 0, 53, 1616), restored.leftStrip.bounds)
        assertEquals(ScreenRect(0, 0, 53, 2361), restored.leftStrip.windowBounds)
        assertEquals(listOf(ScreenRect(0, 1616, 53, 2361)), restored.leftStrip.delegatedBackZones)
        assertEquals(StripSuppressionReason.NONE, restored.leftStrip.suppressionReason)
    }

    @Test
    fun fullEdgeGuardsHideBothSwitcherAndDelegatedBackAndPerEdgeDelegationApplies() {
        val rightOnlyDelegation = EdgeTriggerConfig(
            coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP,
            extendedBackDelegationMode = ExtendedBackDelegationMode.RIGHT_ONLY,
            portraitProfile = OrientationTriggerProfile(
                topOffsetFraction = 0f,
                extendedHeightFraction = OrientationTriggerProfile.TWO_THIRDS_FRACTION,
            ),
            appExclusions = mapOf("org.telegram.messenger" to EdgeExclusionMode.LEFT_ONLY),
        )

        // Non-excluded app: LEFT has no Back delegation, RIGHT has Back delegation
        val chromeEval = EdgeTriggerGeometryCalculator.evaluate(
            rightOnlyDelegation,
            env(foregroundAppPackage = "com.android.chrome"),
        )
        assertTrue(chromeEval.leftStrip.delegatedBackZones.isEmpty())
        assertEquals(chromeEval.leftStrip.bounds, chromeEval.leftStrip.windowBounds)
        assertEquals(listOf(ScreenRect(1027, 1616, 1080, 2361)), chromeEval.rightStrip.delegatedBackZones)

        // 5A LEFT_ONLY on Telegram hides entire LEFT window (Switcher + Back) while keeping RIGHT active
        val bothEdgesTelegramCfg = rightOnlyDelegation.copy(
            extendedBackDelegationMode = ExtendedBackDelegationMode.BOTH_EDGES,
        )
        val telegramEval = EdgeTriggerGeometryCalculator.evaluate(
            bothEdgesTelegramCfg,
            env(foregroundAppPackage = "org.telegram.messenger"),
        )
        assertFalse(telegramEval.leftStrip.isVisible)
        assertFalse(telegramEval.leftStrip.isSwitcherActive)
        assertTrue(telegramEval.leftStrip.delegatedBackZones.isEmpty())
        assertEquals(StripSuppressionReason.EXCLUDED_APP, telegramEval.leftStrip.suppressionReason)
        assertTrue(telegramEval.rightStrip.isVisible)
        assertTrue(telegramEval.rightStrip.delegatedBackZones.isNotEmpty())

        // Fullscreen, Landscape auto-pause, and ROLE_DISABLED hide entire windows
        val fullscreenEval = EdgeTriggerGeometryCalculator.evaluate(
            bothEdgesTelegramCfg,
            env(foregroundAppPackage = "com.android.chrome", isFullscreen = true),
        )
        assertFalse(fullscreenEval.leftStrip.isVisible)
        assertTrue(fullscreenEval.leftStrip.delegatedBackZones.isEmpty())
        assertFalse(fullscreenEval.rightStrip.isVisible)
        assertTrue(fullscreenEval.rightStrip.delegatedBackZones.isEmpty())

        val landscapePausedCfg = bothEdgesTelegramCfg.copy(autoPauseInLandscape = true)
        val landscapePausedEval = EdgeTriggerGeometryCalculator.evaluate(
            landscapePausedCfg,
            env(screenBounds = pixel9Landscape, foregroundAppPackage = "com.android.chrome"),
        )
        assertFalse(landscapePausedEval.leftStrip.isVisible)
        assertTrue(landscapePausedEval.leftStrip.delegatedBackZones.isEmpty())
        assertFalse(landscapePausedEval.rightStrip.isVisible)
    }

    @Test
    fun gestureDetectorLocksTargetZoneOnDownAndIsolatesDelegatedBackFailures() {
        val leftDetector = EdgeSwipeGestureDetector(EdgeSide.LEFT)
        val switchrBounds = ScreenRect(0, 0, 53, 1616)
        val backZones = listOf(ScreenRect(0, 1616, 53, 2361))
        val threshold = 36f

        // (a) DOWN in DELEGATED_BACK (y=1900), diagonal MOVE into SWITCHER (y=1500) stays DELEGATED_BACK
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 10f,
                rawY = 1900f,
                eventTimeMs = 100L,
                stripBounds = switchrBounds,
                delegatedBackZones = backZones,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        val backCapture = leftDetector.onTouchEvent(
            action = TouchAction.MOVE,
            rawX = 500f,
            rawY = 1500f,
            eventTimeMs = 150L,
            stripBounds = switchrBounds,
            delegatedBackZones = backZones,
            screenHeightPx = 2424,
            triggerThresholdPx = threshold,
        )
        assertEquals(SwipeTargetZone.DELEGATED_BACK, backCapture?.targetZone)
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.UP,
                rawX = 500f,
                rawY = 1500f,
                eventTimeMs = 160L,
                stripBounds = switchrBounds,
                delegatedBackZones = backZones,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )

        // (b) DOWN in SWITCHER (y=1500), diagonal MOVE into DELEGATED_BACK (y=1900) stays SWITCHER
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 10f,
                rawY = 1500f,
                eventTimeMs = 200L,
                stripBounds = switchrBounds,
                delegatedBackZones = backZones,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        val switcherCapture = leftDetector.onTouchEvent(
            action = TouchAction.MOVE,
            rawX = 500f,
            rawY = 1900f,
            eventTimeMs = 250L,
            stripBounds = switchrBounds,
            delegatedBackZones = backZones,
            screenHeightPx = 2424,
            triggerThresholdPx = threshold,
        )
        assertEquals(SwipeTargetZone.SWITCHER, switcherCapture?.targetZone)
        leftDetector.onTouchEvent(TouchAction.UP, 500f, 1900f, 260L, switchrBounds, backZones, 2424, threshold)

        // (c) DOWN in 24 dp dead bottom nav margin (y=2400 > 2361) is ignored
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 10f,
                rawY = 2400f,
                eventTimeMs = 300L,
                stripBounds = switchrBounds,
                delegatedBackZones = backZones,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.MOVE,
                rawX = 90f,
                rawY = 2400f,
                eventTimeMs = 330L,
                stripBounds = switchrBounds,
                delegatedBackZones = backZones,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )

        // (d) Back-only mode over IME (stripBounds = EMPTY, delegatedBackZones = [0..1500]) captures DELEGATED_BACK
        val imeBackOnly = listOf(ScreenRect(0, 0, 53, 1500))
        assertNull(
            leftDetector.onTouchEvent(
                action = TouchAction.DOWN,
                rawX = 10f,
                rawY = 1000f,
                eventTimeMs = 400L,
                stripBounds = ScreenRect.EMPTY,
                delegatedBackZones = imeBackOnly,
                screenHeightPx = 2424,
                triggerThresholdPx = threshold,
            ),
        )
        val backOnlyCapture = leftDetector.onTouchEvent(
            action = TouchAction.MOVE,
            rawX = 80f,
            rawY = 1000f,
            eventTimeMs = 430L,
            stripBounds = ScreenRect.EMPTY,
            delegatedBackZones = imeBackOnly,
            screenHeightPx = 2424,
            triggerThresholdPx = threshold,
        )
        assertEquals(SwipeTargetZone.DELEGATED_BACK, backOnlyCapture?.targetZone)
        leftDetector.onTouchEvent(TouchAction.UP, 80f, 1000f, 440L, ScreenRect.EMPTY, imeBackOnly, 2424, threshold)

        // (e) Coordinator isolates exceptions in onDelegatedBack, tracks counters separately, and resets all to 0
        val hub = EdgeTriggerRuntimeHub()
        val loggedErrors = mutableListOf<String>()
        var backCalls = 0
        hub.onSessionConnected(sessionId = 1L)
        val coordinator = EdgeTriggerOverlayCoordinator(
            sessionId = 1L,
            runtimeHub = hub,
            bridge = object : OverlayStripPlatformBridge {
                override fun applyOverlayState(
                    config: EdgeTriggerConfig,
                    env: WindowEnvironmentSnapshot,
                    evaluation: EdgeTriggerEvaluation,
                ): OverlayApplyOutcome = OverlayApplyOutcome()

                override fun detachViews() = Unit
            },
            onDelegatedBack = {
                backCalls++
                throw IllegalStateException("Service IPC failed during GLOBAL_ACTION_BACK")
            },
            onErrorLogger = { msg, _ -> loggedErrors += msg },
        )

        coordinator.onSwipeCaptured(backCapture!!, EdgeRole.SLIDE)
        assertEquals(1, backCalls)
        assertEquals(1, loggedErrors.size)
        assertEquals(0, hub.diagnosticsFlow.value.totalCapturedSwipes)
        assertEquals(1, hub.diagnosticsFlow.value.delegatedBackSwipes)
        assertEquals(SwipeTargetZone.DELEGATED_BACK, hub.diagnosticsFlow.value.lastSwipe?.targetZone)

        coordinator.onSwipeCaptured(switcherCapture!!, EdgeRole.SLIDE)
        assertEquals(1, backCalls) // Switcher swipe must NEVER fire onDelegatedBack
        assertEquals(1, hub.diagnosticsFlow.value.totalCapturedSwipes)
        assertEquals(1, hub.diagnosticsFlow.value.leftCapturedSwipes)
        assertEquals(1, hub.diagnosticsFlow.value.delegatedBackSwipes)
        assertEquals(SwipeTargetZone.SWITCHER, hub.diagnosticsFlow.value.lastSwipe?.targetZone)

        hub.resetSwipeTelemetry()
        assertEquals(0, hub.diagnosticsFlow.value.totalCapturedSwipes)
        assertEquals(0, hub.diagnosticsFlow.value.leftCapturedSwipes)
        assertEquals(0, hub.diagnosticsFlow.value.rightCapturedSwipes)
        assertEquals(0, hub.diagnosticsFlow.value.delegatedBackSwipes)
        assertNull(hub.diagnosticsFlow.value.lastSwipe)
        assertTrue(hub.diagnosticsFlow.value.recentSwipes.isEmpty())
    }

    @Test
    fun edgeStripRuntimeStateDisjointValidationDefensiveCopiesAndEquality() {
        val externalZones = mutableListOf(ScreenRect(0, 1616, 53, 2361))
        val stripState = EdgeStripRuntimeState(
            edge = EdgeSide.LEFT,
            isVisible = true,
            isSwitcherActive = true,
            bounds = ScreenRect(0, 0, 53, 1616),
            windowBounds = ScreenRect(0, 0, 53, 2361),
            delegatedBackZones = externalZones,
            suppressionReason = StripSuppressionReason.NONE,
        )
        externalZones.clear()
        assertEquals(1, stripState.delegatedBackZones.size)
        assertEquals(stripState, stripState.copy())
        assertEquals(stripState.hashCode(), stripState.copy().hashCode())

        val cfg1 = EdgeTriggerConfig(extendedBackDelegationMode = ExtendedBackDelegationMode.LEFT_ONLY)
        val cfg2 = EdgeTriggerConfig().copy(extendedBackDelegationMode = ExtendedBackDelegationMode.LEFT_ONLY)
        assertEquals(cfg1, cfg2)
        assertEquals(cfg1.hashCode(), cfg2.hashCode())

        val diag1 = EdgeTriggerDiagnosticsState(delegatedBackSwipes = 3)
        val diag2 = EdgeTriggerDiagnosticsState().copy(delegatedBackSwipes = 3)
        assertEquals(diag1, diag2)
        assertEquals(diag1.hashCode(), diag2.hashCode())

        // Counterexamples violating disjointness/containment
        assertThrowsIllegalArgument("hidden strip with delegatedBackZones") {
            EdgeStripRuntimeState(
                edge = EdgeSide.LEFT,
                isVisible = false,
                delegatedBackZones = listOf(ScreenRect(0, 0, 53, 500)),
            )
        }
        assertThrowsIllegalArgument("back-only with empty delegatedBackZones") {
            EdgeStripRuntimeState(
                edge = EdgeSide.LEFT,
                isVisible = true,
                isSwitcherActive = false,
                bounds = ScreenRect.EMPTY,
                windowBounds = ScreenRect(0, 0, 53, 500),
                delegatedBackZones = emptyList(),
            )
        }
        assertThrowsIllegalArgument("delegatedBackZone overlapping Switcher bounds") {
            EdgeStripRuntimeState(
                edge = EdgeSide.LEFT,
                isVisible = true,
                isSwitcherActive = true,
                bounds = ScreenRect(0, 0, 53, 1616),
                windowBounds = ScreenRect(0, 0, 53, 2361),
                delegatedBackZones = listOf(ScreenRect(0, 1500, 53, 2361)),
            )
        }
        assertThrowsIllegalArgument("mutually overlapping delegatedBackZones") {
            EdgeStripRuntimeState(
                edge = EdgeSide.LEFT,
                isVisible = true,
                isSwitcherActive = true,
                bounds = ScreenRect(0, 500, 53, 1000),
                windowBounds = ScreenRect(0, 0, 53, 2361),
                delegatedBackZones = listOf(
                    ScreenRect(0, 0, 53, 500),
                    ScreenRect(0, 400, 53, 500),
                ),
            )
        }
        assertThrowsIllegalArgument("delegatedBackZone outside windowBounds") {
            EdgeStripRuntimeState(
                edge = EdgeSide.LEFT,
                isVisible = true,
                isSwitcherActive = true,
                bounds = ScreenRect(0, 0, 53, 1616),
                windowBounds = ScreenRect(0, 0, 53, 2000),
                delegatedBackZones = listOf(ScreenRect(0, 1616, 53, 2361)),
            )
        }
        assertThrowsIllegalArgument("negative delegatedBackSwipes") {
            EdgeTriggerDiagnosticsState(delegatedBackSwipes = -1)
        }
    }

    @Test
    fun resolveForegroundAppPackageDetailedReportsAllReasonsAndMatchesLegacyParity() {
        val ownPkg = "com.switchr.app"
        val telegramPkg = "org.telegram.messenger"
        val chromePkg = "com.android.chrome"
        val gboardPkg = "com.google.android.inputmethod.latin"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val transientPkg = "com.android.permissioncontroller"
        val knownNonApps = setOf(WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE, gboardPkg)
        val homePackages = setOf(homePkg)
        val knownValid = setOf(telegramPkg, chromePkg, homePkg)

        data class Case(
            val name: String,
            val currentFg: String?,
            val eventType: Int,
            val windowId: Int,
            val eventPkg: String?,
            val windows: List<ObservedWindow>,
            val knownValidPkgs: Set<String>?,
            val expectedPkg: String?,
            val expectedReason: String,
            val expectedKind: WindowKind?,
        )

        val appWin = ObservedWindow(id = 10, kind = WindowKind.APPLICATION, bounds = pixel9Portrait)
        val imeWin = ObservedWindow(id = 20, kind = WindowKind.INPUT_METHOD, bounds = ScreenRect(0, 1500, 1080, 2424))
        val overlayWin = ObservedWindow(id = 30, kind = WindowKind.ACCESSIBILITY_OVERLAY, bounds = pixel9Portrait)
        val sysWin = ObservedWindow(id = 40, kind = WindowKind.SYSTEM, bounds = ScreenRect(0, 0, 1080, 120))

        val cases = listOf(
            Case(
                name = "non window state changed event",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOWS_CHANGED_EVENT,
                windowId = 10,
                eventPkg = chromePkg,
                windows = listOf(appWin),
                knownValidPkgs = knownValid,
                expectedPkg = telegramPkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_IGNORED_EVENT_TYPE,
                expectedKind = null,
            ),
            Case(
                name = "empty package name",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = 10,
                eventPkg = "   ",
                windows = listOf(appWin),
                knownValidPkgs = knownValid,
                expectedPkg = telegramPkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_IGNORED_EMPTY,
                expectedKind = null,
            ),
            Case(
                name = "systemui ignored even with app window",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = 10,
                eventPkg = WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE,
                windows = listOf(appWin),
                knownValidPkgs = knownValid,
                expectedPkg = telegramPkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_IGNORED_SYSTEM_UI,
                expectedKind = null,
            ),
            Case(
                name = "matching ime window ignored",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = 20,
                eventPkg = gboardPkg,
                windows = listOf(appWin, imeWin),
                knownValidPkgs = knownValid,
                expectedPkg = telegramPkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_IGNORED_NON_APP_WINDOW,
                expectedKind = WindowKind.INPUT_METHOD,
            ),
            Case(
                name = "matching accessibility overlay window ignored",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = 30,
                eventPkg = ownPkg,
                windows = listOf(appWin, overlayWin),
                knownValidPkgs = knownValid,
                expectedPkg = telegramPkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_IGNORED_NON_APP_WINDOW,
                expectedKind = WindowKind.ACCESSIBILITY_OVERLAY,
            ),
            Case(
                name = "matching system window ignored",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = 40,
                eventPkg = gboardPkg,
                windows = listOf(appWin, sysWin),
                knownValidPkgs = knownValid,
                expectedPkg = telegramPkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_IGNORED_NON_APP_WINDOW,
                expectedKind = WindowKind.SYSTEM,
            ),
            Case(
                name = "own package MainActivity with APPLICATION window accepted",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = 10,
                eventPkg = ownPkg,
                windows = listOf(appWin),
                knownValidPkgs = knownValid,
                expectedPkg = ownPkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_ACCEPTED_APP,
                expectedKind = WindowKind.APPLICATION,
            ),
            Case(
                name = "ime package opening real APPLICATION window accepted",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = 10,
                eventPkg = gboardPkg,
                windows = listOf(appWin),
                knownValidPkgs = knownValid,
                expectedPkg = gboardPkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_ACCEPTED_APP,
                expectedKind = WindowKind.APPLICATION,
            ),
            Case(
                name = "home launcher with APPLICATION window accepted as home",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = 10,
                eventPkg = homePkg,
                windows = listOf(appWin),
                knownValidPkgs = knownValid,
                expectedPkg = homePkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_ACCEPTED_HOME,
                expectedKind = WindowKind.APPLICATION,
            ),
            Case(
                name = "own package missing window rejected",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = 999,
                eventPkg = ownPkg,
                windows = listOf(appWin),
                knownValidPkgs = knownValid,
                expectedPkg = telegramPkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_REJECTED_OWN_MISSING_WINDOW,
                expectedKind = null,
            ),
            Case(
                name = "known non-app missing window rejected",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = -1,
                eventPkg = gboardPkg,
                windows = listOf(appWin),
                knownValidPkgs = knownValid,
                expectedPkg = telegramPkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_REJECTED_NON_APP,
                expectedKind = null,
            ),
            Case(
                name = "transient unlaunchable missing window rejected",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = -1,
                eventPkg = transientPkg,
                windows = listOf(appWin),
                knownValidPkgs = knownValid,
                expectedPkg = telegramPkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_REJECTED_UNLAUNCHABLE,
                expectedKind = null,
            ),
            Case(
                name = "known launchable app missing window accepted",
                currentFg = telegramPkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = -1,
                eventPkg = chromePkg,
                windows = emptyList(),
                knownValidPkgs = knownValid,
                expectedPkg = chromePkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_ACCEPTED_APP,
                expectedKind = null,
            ),
            Case(
                name = "home package missing window accepted as home",
                currentFg = chromePkg,
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                windowId = -1,
                eventPkg = homePkg,
                windows = emptyList(),
                knownValidPkgs = knownValid,
                expectedPkg = homePkg,
                expectedReason = WindowSnapshotAnalyzer.REASON_ACCEPTED_HOME,
                expectedKind = null,
            ),
        )

        for (c in cases) {
            val detailed = WindowSnapshotAnalyzer.resolveForegroundAppPackageDetailed(
                currentForegroundPackage = c.currentFg,
                eventType = c.eventType,
                eventWindowId = c.windowId,
                eventPackageName = c.eventPkg,
                windows = c.windows,
                knownNonAppPackages = knownNonApps,
                ownPackageName = ownPkg,
                knownValidForegroundPackages = c.knownValidPkgs,
                homePackages = homePackages,
            )
            val legacy = WindowSnapshotAnalyzer.resolveForegroundAppPackage(
                currentForegroundPackage = c.currentFg,
                eventType = c.eventType,
                eventWindowId = c.windowId,
                eventPackageName = c.eventPkg,
                windows = c.windows,
                knownNonAppPackages = knownNonApps,
                ownPackageName = ownPkg,
                knownValidForegroundPackages = c.knownValidPkgs,
            )
            assertEquals("packageName mismatch on ${c.name}", c.expectedPkg, detailed.packageName)
            assertEquals("reason mismatch on ${c.name}", c.expectedReason, detailed.reason)
            assertEquals("matchedWindowKind mismatch on ${c.name}", c.expectedKind, detailed.matchedWindowKind)
            assertEquals("legacy parity mismatch on ${c.name}", legacy, detailed.packageName)
        }
    }

    @Test
    fun windowPackageTrackerEnforcesBoundedLruAndPurgesNonAppIdCollisions() {
        val tracker = WindowPackageTracker(maxTrackedPackages = 3, maxSeenAppWindowIds = 4)

        // 1. LRU eviction on package mappings (capacity = 3)
        tracker.recordApplicationWindow(101, "com.app.a")
        tracker.recordApplicationWindow(102, "com.app.b")
        tracker.recordApplicationWindow(103, "com.app.c")
        // Refresh 101 so 102 becomes least-recently-used
        assertEquals("com.app.a", tracker.packageForApplicationWindow(101))
        tracker.recordApplicationWindow(101, "com.app.a")
        tracker.recordApplicationWindow(104, "com.app.d")
        assertNull(tracker.packageForApplicationWindow(102))
        assertEquals("com.app.a", tracker.packageForApplicationWindow(101))
        assertEquals("com.app.c", tracker.packageForApplicationWindow(103))
        assertEquals("com.app.d", tracker.packageForApplicationWindow(104))

        // 2. LRU eviction on seenAppWindowIds (capacity = 4) + ID collision purge on non-APPLICATION kind
        assertTrue(tracker.wasPreviouslySeenAsApplicationWindow(101))
        assertTrue(tracker.wasPreviouslySeenAsApplicationWindow(102))
        tracker.observeWindowsSnapshot(
            listOf(
                ObservedWindow(105, WindowKind.APPLICATION, pixel9Portrait),
                // Reused windowId 101 now hosts INPUT_METHOD -> purged from both package and seen tables!
                ObservedWindow(101, WindowKind.INPUT_METHOD, ScreenRect(0, 1500, 1080, 2424)),
                // Reused windowId 103 now hosts ACCESSIBILITY_OVERLAY -> purged from both tables!
                ObservedWindow(103, WindowKind.ACCESSIBILITY_OVERLAY, pixel9Portrait),
            ),
        )
        assertNull(tracker.packageForApplicationWindow(101))
        assertFalse(tracker.wasPreviouslySeenAsApplicationWindow(101))
        assertNull(tracker.packageForApplicationWindow(103))
        assertFalse(tracker.wasPreviouslySeenAsApplicationWindow(103))
        assertTrue(tracker.wasPreviouslySeenAsApplicationWindow(105))

        // 3. recordPackageIfUnmapped does NOT overwrite existing mapping and ignores negative IDs
        tracker.recordPackageIfUnmapped(104, "com.app.other")
        assertEquals("com.app.d", tracker.packageForApplicationWindow(104))
        tracker.recordPackageIfUnmapped(-1, "com.app.neg")
        tracker.recordPackageIfUnmapped(106, "com.app.e")
        assertEquals("com.app.e", tracker.packageForApplicationWindow(106))

        // 4. removePackage removes package mapping while clear() resets everything
        tracker.removePackage("com.app.d")
        assertNull(tracker.packageForApplicationWindow(104))
        tracker.clear()
        assertNull(tracker.packageForApplicationWindow(106))
        assertFalse(tracker.wasPreviouslySeenAsApplicationWindow(105))
    }

    @Test
    fun resolveActiveApplicationWindowAndStaleMissingWindowFilterHandleEmpiricalCasesAndSplitScreen() {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val whatsappPkg = "com.whatsapp"
        val twitterPkg = "com.twitter.android"
        val chromePkg = "com.android.chrome"
        val youtubePkg = "com.google.android.youtube"
        val homePackages = setOf(homePkg)
        val knownValid = setOf(homePkg, whatsappPkg, twitterPkg, chromePkg, youtubePkg)

        // 1. resolveActiveApplicationWindow: prefers highest-layer active APPLICATION window;
        //    falls back to inactive sole APPLICATION window only when count == 1; returns null when >= 2 inactive (split-screen)
        val splitTop = ObservedWindow(201, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 1200), layer = 10, isActive = false)
        val splitBottom = ObservedWindow(202, WindowKind.APPLICATION, ScreenRect(0, 1200, 1080, 2424), layer = 20, isActive = false)
        assertNull(WindowSnapshotAnalyzer.resolveActiveApplicationWindow(listOf(splitTop, splitBottom)))

        val splitBottomActive = splitBottom.copy(isActive = true)
        assertEquals(splitBottomActive, WindowSnapshotAnalyzer.resolveActiveApplicationWindow(listOf(splitTop, splitBottomActive)))

        val soleInactive = ObservedWindow(203, WindowKind.APPLICATION, pixel9Portrait, isActive = false)
        val overlay = ObservedWindow(204, WindowKind.ACCESSIBILITY_OVERLAY, pixel9Portrait, isActive = true)
        assertEquals(soleInactive, WindowSnapshotAnalyzer.resolveActiveApplicationWindow(listOf(soleInactive, overlay)))

        // 2. Starting windows #37 (WhatsApp) and #43 (Twitter) from Launcher (winId=47500) -> ACCEPTED
        val tracker = WindowPackageTracker()
        val launcherWin = ObservedWindow(47500, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        tracker.observeWindowsSnapshot(listOf(launcherWin))
        tracker.recordApplicationWindow(47500, homePkg)

        val res37 = WindowSnapshotAnalyzer.resolveForegroundAppPackageDetailed(
            currentForegroundPackage = homePkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 47516,
            eventPackageName = whatsappPkg,
            windows = listOf(launcherWin),
            ownPackageName = ownPkg,
            knownValidForegroundPackages = knownValid,
            homePackages = homePackages,
            windowHistory = tracker,
        )
        assertEquals(whatsappPkg, res37.packageName)
        assertEquals(WindowSnapshotAnalyzer.REASON_ACCEPTED_APP, res37.reason)

        val res43 = WindowSnapshotAnalyzer.resolveForegroundAppPackageDetailed(
            currentForegroundPackage = homePkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 47518,
            eventPackageName = twitterPkg,
            windows = listOf(launcherWin),
            ownPackageName = ownPkg,
            knownValidForegroundPackages = knownValid,
            homePackages = homePackages,
            windowHistory = tracker,
        )
        assertEquals(twitterPkg, res43.packageName)
        assertEquals(WindowSnapshotAnalyzer.REASON_ACCEPTED_APP, res43.reason)

        // 3. App-to-app deep-link starting window (Chrome 47501 -> YouTube 47599) -> ACCEPTED
        val chromeWin = ObservedWindow(47501, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        tracker.observeWindowsSnapshot(listOf(chromeWin))
        tracker.recordApplicationWindow(47501, chromePkg)
        val resDeepLink = WindowSnapshotAnalyzer.resolveForegroundAppPackageDetailed(
            currentForegroundPackage = chromePkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 47599,
            eventPackageName = youtubePkg,
            windows = listOf(chromeWin),
            ownPackageName = ownPkg,
            knownValidForegroundPackages = knownValid,
            homePackages = homePackages,
            windowHistory = tracker,
        )
        assertEquals(youtubePkg, resDeepLink.packageName)
        assertEquals(WindowSnapshotAnalyzer.REASON_ACCEPTED_APP, resDeepLink.reason)

        // 4. Phantom closes #45 (WhatsApp winId=47517 while Twitter winId=47520 active)
        //    and #87 (WhatsApp winId=47517 while MainActivity winId=47509 active) -> REJECTED_STALE_MISSING_WINDOW
        val whatsappWin = ObservedWindow(47517, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        tracker.observeWindowsSnapshot(listOf(whatsappWin))
        tracker.recordApplicationWindow(47517, whatsappPkg)

        val twitterWin = ObservedWindow(47520, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        tracker.observeWindowsSnapshot(listOf(twitterWin))
        tracker.recordApplicationWindow(47520, twitterPkg)

        val res45 = WindowSnapshotAnalyzer.resolveForegroundAppPackageDetailed(
            currentForegroundPackage = twitterPkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 47517,
            eventPackageName = whatsappPkg,
            windows = listOf(twitterWin),
            ownPackageName = ownPkg,
            knownValidForegroundPackages = knownValid,
            homePackages = homePackages,
            windowHistory = tracker,
        )
        assertEquals(twitterPkg, res45.packageName)
        assertEquals(WindowSnapshotAnalyzer.REASON_REJECTED_STALE_MISSING_WINDOW, res45.reason)

        val mainWin = ObservedWindow(47509, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        tracker.observeWindowsSnapshot(listOf(mainWin))
        tracker.recordApplicationWindow(47509, ownPkg)

        val res87 = WindowSnapshotAnalyzer.resolveForegroundAppPackageDetailed(
            currentForegroundPackage = ownPkg,
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 47517,
            eventPackageName = whatsappPkg,
            windows = listOf(mainWin),
            ownPackageName = ownPkg,
            knownValidForegroundPackages = knownValid,
            homePackages = homePackages,
            windowHistory = tracker,
        )
        assertEquals(ownPkg, res87.packageName)
        assertEquals(WindowSnapshotAnalyzer.REASON_REJECTED_STALE_MISSING_WINDOW, res87.reason)

        // 5. Counterexample: sole inactive APPLICATION window (isActive == false) MUST NOT auto-bind unmapped windowId
        val coord = ForegroundResolutionCoordinator()
        coord.onLaunchConfirmed(
            primaryPackage = whatsappPkg,
            secondaryPackage = null,
            launchStartedAtUptimeMs = 1_000L,
            confirmedAtUptimeMs = 1_000L,
            currentWindows = emptyList(),
            ownPackageName = ownPkg,
        )
        val unmappedInactive = ObservedWindow(48000, WindowKind.APPLICATION, pixel9Portrait, isActive = false)
        assertNull(
            coord.reconcileFromObservedWindows(
                windows = listOf(unmappedInactive),
                nowUptimeMs = 1_100L,
                ownPackageName = ownPkg,
                homePackages = homePackages,
                knownNonAppPackages = WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES,
                knownValidForegroundPackages = knownValid,
            ),
        )
        // Only when isActive == true does it auto-bind 48000 -> whatsappPkg
        coord.reconcileFromObservedWindows(
            windows = listOf(unmappedInactive.copy(isActive = true)),
            nowUptimeMs = 1_150L,
            ownPackageName = ownPkg,
            homePackages = homePackages,
            knownNonAppPackages = WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES,
            knownValidForegroundPackages = knownValid,
        )
        assertNull(coord.state.pendingLaunch)
    }

    @Test
    fun workProfileAndWebApkForegroundDisambiguationInternalDialogsAnd5aIsolation() {
        val ownPkg = "com.switchr.app"
        val homePkgs = setOf("com.google.android.apps.nexuslauncher")
        val nonApps = WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES
        val pwaA = "org.chromium.webapk.a1b2c3"
        val pwaB = "org.chromium.webapk.d4e5f6"
        val chromePkg = WebApkIdentityResolver.CHROME_PACKAGE
        val workPortal = "com.corp.portal"
        val slackPkg = "com.slack"
        val validPkgs = setOf(workPortal, slackPkg, pwaA, pwaB, chromePkg)

        // 1. 5A EdgeExclusionConfig isolates (com.slack, 0) from (com.slack, 10)
        val envWork = env(
            foregroundAppPackage = slackPkg,
            foregroundUserId = 10,
        )
        val trigCfg = EdgeTriggerConfig(
            appExclusions = mapOf("com.slack@10" to EdgeExclusionMode.LEFT_ONLY),
        )
        assertEquals(EdgeExclusionMode.LEFT_ONLY, trigCfg.exclusionForApp(slackPkg, 10))
        assertEquals(EdgeExclusionMode.NONE, trigCfg.exclusionForApp(slackPkg, 0))
        val trigEval = EdgeTriggerGeometryCalculator.evaluate(trigCfg, envWork)
        assertFalse(trigEval.leftStrip.isVisible)
        assertTrue(trigEval.rightStrip.isVisible)

        // 2. Work-only app attribution without Shizuku via uniqueProfileUserIdResolver
        val coord = ForegroundResolutionCoordinator()
        val portalWin = ObservedWindow(601, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        val workOutcome = coord.onWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 601,
            eventPackageName = workPortal,
            windows = listOf(portalWin),
            knownNonAppPackages = nonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = validPkgs,
            homePackages = homePkgs,
            nowUptimeMs = 1_000L,
            uniqueProfileUserIdResolver = { pkg -> if (pkg == workPortal) 10 else null },
        )
        assertEquals(workPortal, workOutcome.packageName)
        assertEquals(10, workOutcome.userId)
        assertEquals(AppProfileKey(workPortal, 10), coord.state.currentForegroundApp)

        // 3. Cross-profile interleaving (com.slack, 0) -> (com.slack, 10):
        //    origin window of (com.slack, 0) is suppressed even though originPackage == targetPackage!
        val slack0Win = ObservedWindow(602, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        val slack10Win = ObservedWindow(603, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            602,
            slackPkg,
            listOf(slack0Win),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 2_000L,
            uniqueProfileUserIdResolver = { null },
        )
        coord.onLaunchConfirmed(
            primaryPackage = slackPkg,
            secondaryPackage = null,
            launchStartedAtUptimeMs = 2_100L,
            confirmedAtUptimeMs = 2_100L,
            currentWindows = listOf(slack0Win),
            ownPackageName = ownPkg,
            primaryUserId = 10,
        )
        val suppressedOrigin = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            602,
            slackPkg,
            listOf(slack0Win, slack10Win),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 2_150L,
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_SUPPRESSED_PENDING_LAUNCH_ORIGIN, suppressedOrigin.reason)
        assertEquals(10, coord.state.currentForegroundUserId)
        val acceptedWork = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            603,
            slackPkg,
            listOf(slack10Win),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 2_180L,
        )
        assertEquals(AppProfileKey(slackPkg, 10), acceptedWork.foregroundApp)
        assertNull(coord.state.pendingLaunch)

        // 4. WebAPK trampoline + SameTaskWebApkActivity disambiguation + internal Dialog + ChromeTabbedActivity
        val webWin = ObservedWindow(610, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        val trampoline = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            -1,
            pwaA,
            listOf(webWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_000L,
        )
        assertEquals(pwaA, trampoline.packageName)

        val hostRes = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            610,
            chromePkg,
            listOf(webWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_080L,
            eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
        )
        assertEquals(pwaA, hostRes.packageName)

        // Internal dialog on PWA window preserves pwaA instead of overwriting MRU with com.android.chrome
        val pwaDialogRes = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            610,
            chromePkg,
            listOf(webWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_200L,
            eventClassName = "android.app.Dialog",
        )
        assertEquals(pwaA, pwaDialogRes.packageName)

        // 5. Multiple WebAPKs with no hint -> REASON_DEFERRED_WEBAPK_DISAMBIGUATION, internal dialog stays deferred,
        //    and both onPrivilegedTopTaskObserved + onExternalWebApkResolved wake it up cleanly!
        coord.clear()
        val deferredWin = ObservedWindow(620, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        val deferredRes = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            listOf(deferredWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 10_000L,
            eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            uniqueInstalledWebApkResolver = { null },
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_DEFERRED_WEBAPK_DISAMBIGUATION, deferredRes.reason)
        assertFalse(deferredRes.shouldPropagateToMru)
        assertTrue(deferredRes.requiresAsyncWebApkRefresh)
        assertNull(coord.state.currentForegroundPackage)

        val deferredDialogRes = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            listOf(deferredWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 10_100L,
            eventClassName = "android.widget.PopupWindow",
            uniqueInstalledWebApkResolver = { null },
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_DEFERRED_WEBAPK_DISAMBIGUATION, deferredDialogRes.reason)
        assertFalse(deferredDialogRes.shouldPropagateToMru)

        val wokePriv = coord.onPrivilegedTopTaskObserved(
            topPackageName = pwaB,
            topUserId = 0,
            isVisible = true,
            topActivityIsWebApkHost = true,
            nowUptimeMs = 10_150L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
        )
        assertEquals(AppProfileKey(pwaB, 0), wokePriv.deferredResolvedApp)
        assertEquals(pwaB, coord.state.currentForegroundPackage)

        // Fallback wakeup via UsageStats resolver on a second deferred window
        coord.clear()
        val deferredWin2 = ObservedWindow(621, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            621,
            chromePkg,
            listOf(deferredWin2),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 20_000L,
            eventClassName = "org.chromium.chrome.browser.webapps.WebappActivity0",
            uniqueInstalledWebApkResolver = { null },
        )
        assertEquals(AppProfileKey(pwaA, 0), coord.onExternalWebApkResolved(AppProfileKey(pwaA, 0), 20_200L))
        assertEquals(pwaA, coord.state.currentForegroundPackage)

        // Explicit browser activity (ChromeTabbedActivity) transitions cleanly to Chrome
        val chromeTabRes = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            622,
            chromePkg,
            listOf(ObservedWindow(622, WindowKind.APPLICATION, pixel9Portrait, isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 21_000L,
            eventClassName = "org.chromium.chrome.browser.ChromeTabbedActivity",
        )
        assertEquals(chromePkg, chromeTabRes.packageName)
        assertEquals(WindowSnapshotAnalyzer.REASON_ACCEPTED_APP, chromeTabRes.reason)
    }

    @Test
    fun splitScreenMultiWindowDetectionIgnoresPipSmallOverlaysAndStackedDialogs() {
        val portrait = ScreenRect(0, 0, 1080, 2424)
        // True split-screen top + bottom
        val splitTop = ObservedWindow(10, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 1200), isActive = true)
        val splitBottom = ObservedWindow(11, WindowKind.APPLICATION, ScreenRect(0, 1224, 1080, 2424), isActive = false)
        assertTrue(WindowSnapshotAnalyzer.isSplitScreenMultiWindowActive(portrait, listOf(splitTop, splitBottom)))

        // Counterexample 1: second APPLICATION window is Picture-in-Picture -> NOT split-screen!
        val fullApp = ObservedWindow(20, WindowKind.APPLICATION, portrait, isActive = true)
        val pipWin = ObservedWindow(
            id = 21,
            kind = WindowKind.APPLICATION,
            bounds = ScreenRect(520, 1300, 1060, 2150), // >15% area if counted, but PiP flag must exclude it
            isActive = false,
            isInPictureInPicture = true,
        )
        assertFalse(WindowSnapshotAnalyzer.isSplitScreenMultiWindowActive(portrait, listOf(fullApp, pipWin)))

        // Counterexample 2: small floating app window < 15% of screen area -> NOT split-screen!
        val smallOverlay = ObservedWindow(
            id = 22,
            kind = WindowKind.APPLICATION,
            bounds = ScreenRect(800, 300, 1060, 700),
            isActive = false,
            isInPictureInPicture = false,
        )
        assertFalse(WindowSnapshotAnalyzer.isSplitScreenMultiWindowActive(portrait, listOf(fullApp, smallOverlay)))

        // Counterexample 3: stacked dialog/sheet overlapping >= 50% of base app -> NOT split-screen!
        val stackedDialog = ObservedWindow(
            id = 23,
            kind = WindowKind.APPLICATION,
            bounds = ScreenRect(40, 200, 1040, 2200),
            isActive = true,
        )
        assertFalse(WindowSnapshotAnalyzer.isSplitScreenMultiWindowActive(portrait, listOf(fullApp, stackedDialog)))

        // Counterexample 4: large IME window alongside 1 APPLICATION window -> NOT split-screen!
        val imeWindow = ObservedWindow(
            id = 24,
            kind = WindowKind.INPUT_METHOD,
            bounds = ScreenRect(0, 1450, 1080, 2424),
        )
        assertFalse(WindowSnapshotAnalyzer.isSplitScreenMultiWindowActive(portrait, listOf(fullApp, imeWindow)))
    }

    @Test
    fun splitWindowIdsOrderingAndVisibleAppsTrackerHandlePanelReplacementWorkProfilesAndInstantExit() {
        val portrait = ScreenRect(0, 0, 1080, 2424)
        val ownPkg = "com.switchr.app"
        val homePkgs = setOf("com.google.android.apps.nexuslauncher")
        val nonApps = setOf("com.android.systemui", "com.google.android.inputmethod.latin")

        val splitBottomInactive = ObservedWindow(101, WindowKind.APPLICATION, ScreenRect(0, 1224, 1080, 2424), layer = 2, isActive = false)
        val splitTopActive = ObservedWindow(100, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 1200), layer = 1, isActive = true)
        val pipWin = ObservedWindow(102, WindowKind.APPLICATION, ScreenRect(600, 1300, 1060, 2150), layer = 5, isActive = false, isInPictureInPicture = true)
        val tinyFloat = ObservedWindow(103, WindowKind.APPLICATION, ScreenRect(800, 200, 1050, 500), layer = 6, isActive = false)

        // Ordering prioritizes active split window (100) then inactive split partner (101), filtering PiP/tiny windows
        val splitWindows = listOf(splitBottomInactive, pipWin, tinyFloat, splitTopActive)
        assertEquals(listOf(100, 101), WindowSnapshotAnalyzer.resolveVisibleSplitScreenWindowIds(portrait, splitWindows))

        // Counterexample: stacked full-overlap dialog alongside 1 full window yields empty list
        val fullBase = ObservedWindow(200, WindowKind.APPLICATION, portrait, layer = 1, isActive = false)
        val dialog = ObservedWindow(201, WindowKind.APPLICATION, ScreenRect(40, 200, 1040, 2200), layer = 3, isActive = true)
        assertEquals(emptyList<Int>(), WindowSnapshotAnalyzer.resolveVisibleSplitScreenWindowIds(portrait, listOf(fullBase, dialog)))

        // WindowPackageTracker.appForApplicationWindow & ForegroundResolutionCoordinator.peekTrackedWindowApp
        val windowTracker = WindowPackageTracker()
        val fgCoordinator = ForegroundResolutionCoordinator(windowTracker = windowTracker)
        val appA = AppProfileKey("com.app.a", 0)
        val appBWork = AppProfileKey("com.app.a", 10) // homonym Work profile
        val appC = AppProfileKey("com.app.c", 0)
        windowTracker.recordApplicationWindow(100, appA.packageName, appA.userId)
        windowTracker.recordApplicationWindow(101, appBWork.packageName, appBWork.userId)
        assertEquals(appA, fgCoordinator.peekTrackedWindowApp(100))
        assertEquals(appBWork, fgCoordinator.peekTrackedWindowApp(101))

        val tracker = SplitScreenVisibleAppsTracker()

        // Variant (i): Entered via onSplitPairConfirmed(App_A, App_B@10), then App_A -> App_C while windowLookup & Shizuku are stale!
        tracker.onSplitPairConfirmed(appA, appBWork, nowUptimeMs = 1_000L)
        tracker.onSingleAppLaunchedInContext(
            target = appC,
            replacedOrigin = appA,
            isSplitScreenActive = true,
            nowUptimeMs = 2_000L,
        )
        val resolvedReplacedConfirmed = tracker.resolveVisibleSplitApps(
            screenBounds = portrait,
            windows = splitWindows,
            effectiveForegroundApp = appC,
            windowAppLookup = { winId -> fgCoordinator.peekTrackedWindowApp(winId) },
            shizukuVisibleApps = setOf(appA, appBWork),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = null,
            nowUptimeMs = 2_100L,
        )
        assertEquals(listOf(appC, appBWork), resolvedReplacedConfirmed.toList())

        // Focusing already-visible pane (App_C -> App_BWork) preserves {App_C, App_BWork} cleanly without clearing!
        tracker.onSingleAppLaunchedInContext(
            target = appBWork,
            replacedOrigin = appC,
            isSplitScreenActive = true,
            nowUptimeMs = 2_300L,
        )
        windowTracker.recordApplicationWindow(100, appC.packageName, appC.userId)
        val resolvedFocusOtherPane = tracker.resolveVisibleSplitApps(
            screenBounds = portrait,
            windows = splitWindows,
            effectiveForegroundApp = appBWork,
            windowAppLookup = { winId -> fgCoordinator.peekTrackedWindowApp(winId) },
            shizukuVisibleApps = setOf(appC, appBWork),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = null,
            nowUptimeMs = 2_350L,
        )
        assertEquals(setOf(appBWork, appC), resolvedFocusOtherPane)

        // Variant (ii): Entering from Recents / after > 10_000ms (optimisticPair expired), using lastResolvedPair!
        val trackerRecents = SplitScreenVisibleAppsTracker()
        val initialRecents = trackerRecents.resolveVisibleSplitApps(
            screenBounds = portrait,
            windows = splitWindows,
            effectiveForegroundApp = appA,
            windowAppLookup = { winId -> if (winId == 100) appA else appBWork },
            shizukuVisibleApps = setOf(appA, appBWork),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = null,
            nowUptimeMs = 5_000L,
        )
        assertEquals(listOf(appA, appBWork), initialRecents.toList())
        // 20 seconds later (> OPTIMISTIC_SPLIT_TTL_MS), replace App_A -> App_C with null replacedOrigin
        trackerRecents.onSingleAppLaunchedInContext(
            target = appC,
            replacedOrigin = null,
            isSplitScreenActive = true,
            nowUptimeMs = 25_000L,
        )
        val resolvedFromRecents = trackerRecents.resolveVisibleSplitApps(
            screenBounds = portrait,
            windows = splitWindows,
            effectiveForegroundApp = appC,
            windowAppLookup = { winId -> if (winId == 100) appA else appBWork },
            shizukuVisibleApps = setOf(appA, appBWork),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = null,
            nowUptimeMs = 25_200L,
        )
        assertEquals(listOf(appC, appBWork), resolvedFromRecents.toList())

        // Counterexample: if effectiveForegroundApp genuinely returns to App_A while still < 2500ms, suppression clears immediately!
        val returnedToA = trackerRecents.resolveVisibleSplitApps(
            screenBounds = portrait,
            windows = splitWindows,
            effectiveForegroundApp = appA,
            windowAppLookup = { winId -> if (winId == 100) appA else appBWork },
            shizukuVisibleApps = setOf(appA, appBWork),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = null,
            nowUptimeMs = 25_400L,
        )
        assertEquals(setOf(appA, appBWork), returnedToA)

        // Counterexample: onAppsInvalidated drops invalidated app without leaving a 1-element pair
        tracker.onAppsInvalidated(appBWork)
        val afterInvalidated = tracker.resolveVisibleSplitApps(
            screenBounds = portrait,
            windows = splitWindows,
            effectiveForegroundApp = appC,
            windowAppLookup = { null },
            shizukuVisibleApps = emptySet(),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = null,
            nowUptimeMs = 2_450L,
        )
        assertTrue(afterInvalidated.isEmpty())

        // Counterexample: immediate exit to Fullscreen / PiP clears all tracked state within < 1s
        tracker.onSplitPairConfirmed(appA, appBWork, nowUptimeMs = 3_000L)
        val afterExit = tracker.resolveVisibleSplitApps(
            screenBounds = portrait,
            windows = listOf(fullBase, pipWin),
            effectiveForegroundApp = appA,
            windowAppLookup = { appA },
            shizukuVisibleApps = setOf(appA, appBWork),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = null,
            nowUptimeMs = 3_100L,
        )
        assertTrue(afterExit.isEmpty())
        // Re-opening two split windows right after exit must NOT resurrect old optimisticPair
        val reopenedEmptyLookups = tracker.resolveVisibleSplitApps(
            screenBounds = portrait,
            windows = splitWindows,
            effectiveForegroundApp = appC,
            windowAppLookup = { null },
            shizukuVisibleApps = emptySet(),
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = null,
            nowUptimeMs = 3_200L,
        )
        assertTrue(reopenedEmptyLookups.isEmpty())
    }

    @Test
    fun hostedGoogleAppsDisambiguationHandlesGeminiLensAssistantWalletAndCounterexamples() {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val whatsappPkg = "com.whatsapp"
        val gsa = HostedAppIdentityResolver.GSA_PACKAGE
        val gms = HostedAppIdentityResolver.GMS_PACKAGE
        val gemini = HostedAppIdentityResolver.GEMINI_STUB_PACKAGE
        val lens = HostedAppIdentityResolver.LENS_STUB_PACKAGE
        val assistant = HostedAppIdentityResolver.ASSISTANT_STUB_PACKAGE
        val wallet = HostedAppIdentityResolver.WALLET_STUB_PACKAGE

        val nonApps = WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES
        val homePkgs = setOf(homePkg)
        val validPkgs = setOf(whatsappPkg, gsa, gemini, lens, assistant, wallet, homePkg)
        val validApps = setOf(
            AppProfileKey(whatsappPkg, 0),
            AppProfileKey(gsa, 0),
            AppProfileKey(gemini, 0),
            AppProfileKey(lens, 0),
            AppProfileKey(assistant, 0),
            AppProfileKey(wallet, 0),
            AppProfileKey(homePkg, 0),
        )

        val coord = ForegroundResolutionCoordinator()

        // 1. Flow: Gemini trampoline -> GSA/RobinActivity -> internal Dialog -> CustomTabsActivity -> WhatsApp -> Gemini
        val geminiWin = ObservedWindow(42, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        val trampoline = coord.onWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = -1,
            eventPackageName = gemini,
            windows = listOf(geminiWin),
            knownNonAppPackages = nonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = validPkgs,
            homePackages = homePkgs,
            nowUptimeMs = 1_000L,
            knownValidForegroundApps = validApps,
        )
        assertEquals(gemini, trampoline.packageName)
        assertEquals(WindowSnapshotAnalyzer.REASON_ACCEPTED_APP, trampoline.reason)

        val robinRes = coord.onWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 42,
            eventPackageName = gsa,
            windows = listOf(geminiWin),
            knownNonAppPackages = nonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = validPkgs,
            homePackages = homePkgs,
            nowUptimeMs = 1_040L,
            eventClassName = "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity",
            knownValidForegroundApps = validApps,
        )
        assertEquals(gemini, robinRes.packageName)
        assertEquals(AppProfileKey(gemini, 0), coord.peekTrackedWindowApp(42))

        val dialogRes = coord.onWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 42,
            eventPackageName = gsa,
            windows = listOf(geminiWin),
            knownNonAppPackages = nonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = validPkgs,
            homePackages = homePkgs,
            nowUptimeMs = 1_100L,
            eventClassName = "android.app.Dialog",
            knownValidForegroundApps = validApps,
        )
        assertEquals(gemini, dialogRes.packageName)

        val customTabsRes = coord.onWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 43,
            eventPackageName = gsa,
            windows = listOf(
                geminiWin.copy(isActive = false),
                ObservedWindow(43, WindowKind.APPLICATION, pixel9Portrait, isActive = true),
            ),
            knownNonAppPackages = nonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = validPkgs,
            homePackages = homePkgs,
            nowUptimeMs = 1_150L,
            eventClassName = "com.google.android.apps.gsa.customtabs.CustomTabsActivity",
            knownValidForegroundApps = validApps,
        )
        assertEquals(gemini, customTabsRes.packageName)
        // Branch 3(e) must NOT poison secondary window 43 with gemini
        assertNull(coord.peekTrackedWindowApp(43))

        val waWin = ObservedWindow(50, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        val waRes = coord.onWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 50,
            eventPackageName = whatsappPkg,
            windows = listOf(waWin),
            knownNonAppPackages = nonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = validPkgs,
            homePackages = homePkgs,
            nowUptimeMs = 1_300L,
            knownValidForegroundApps = validApps,
        )
        assertEquals(whatsappPkg, waRes.packageName)

        coord.onLaunchConfirmed(
            primaryPackage = gemini,
            launchStartedAtUptimeMs = 1_400L,
            confirmedAtUptimeMs = 1_400L,
            currentWindows = listOf(waWin),
            ownPackageName = ownPkg,
        )
        val geminiSplashWin = ObservedWindow(51, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        val geminiSplashRes = coord.onWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 51,
            eventPackageName = gsa,
            windows = listOf(geminiSplashWin),
            knownNonAppPackages = nonApps,
            ownPackageName = ownPkg,
            knownValidForegroundPackages = validPkgs,
            homePackages = homePkgs,
            nowUptimeMs = 1_460L,
            eventClassName = null,
            knownValidForegroundApps = validApps,
        )
        assertEquals(gemini, geminiSplashRes.packageName)
        assertEquals(AppProfileKey(gemini, 0), coord.peekTrackedWindowApp(51))

        // Lens, Assistant & Wallet (even though GMS is NOT in validPkgs/validApps)
        val lensWin = ObservedWindow(52, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        assertEquals(
            lens,
            coord.onWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                52,
                gsa,
                listOf(lensWin),
                nonApps,
                ownPkg,
                validPkgs,
                homePkgs,
                nowUptimeMs = 2_000L,
                eventClassName = "com.google.android.apps.search.lens.LensActivity",
                knownValidForegroundApps = validApps,
            ).packageName,
        )
        val opaWin = ObservedWindow(53, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        assertEquals(
            assistant,
            coord.onWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                53,
                gsa,
                listOf(opaWin),
                nonApps,
                ownPkg,
                validPkgs,
                homePkgs,
                nowUptimeMs = 2_500L,
                eventClassName = "com.google.android.apps.gsa.staticplugins.opa.OpaActivity",
                knownValidForegroundApps = validApps,
            ).packageName,
        )
        val walletWin = ObservedWindow(54, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        assertEquals(
            wallet,
            coord.onWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                54,
                gms,
                listOf(walletWin),
                nonApps,
                ownPkg,
                validPkgs,
                homePkgs,
                nowUptimeMs = 3_000L,
                eventClassName = "com.google.android.gms.pay.main.PayActivity",
                knownValidForegroundApps = validApps,
            ).packageName,
        )
        // Return to WhatsApp before merchant in-app checkout sheet in GMS:
        // GMS/.gms.wallet.PaymentSheetActivity MUST be rejected as UNLAUNCHABLE (GMS not in catalog)
        assertEquals(
            whatsappPkg,
            coord.onWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                50,
                whatsappPkg,
                listOf(waWin),
                nonApps,
                ownPkg,
                validPkgs,
                homePkgs,
                nowUptimeMs = 3_050L,
                knownValidForegroundApps = validApps,
            ).packageName,
        )
        val merchantSheetRes = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            55,
            gms,
            listOf(ObservedWindow(55, WindowKind.APPLICATION, pixel9Portrait, isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_100L,
            eventClassName = "com.google.android.gms.wallet.PaymentSheetActivity",
            knownValidForegroundApps = validApps,
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_REJECTED_UNLAUNCHABLE, merchantSheetRes.reason)
        assertFalse(merchantSheetRes.shouldPropagateToMru)
        assertEquals(whatsappPkg, coord.state.currentForegroundPackage)

        // Counterexample #2: Back < 3,000 ms from Gemini (winId=42) to GSA CustomTabsActivity / Settings (winId=60)
        // Binding winId=42 consumes lastObservedHostedTrampoline immediately -> 3(c) NEVER poisons winId=60;
        // when winId=60 is mapped to GSA or fresh 4B reports GSA, it yields immediately to GSA_PACKAGE.
        coord.clear()
        val gsaWin60 = ObservedWindow(60, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            60,
            gsa,
            listOf(gsaWin60),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 10_000L,
            eventClassName = HostedAppIdentityResolver.GSA_PRIMARY_SEARCH_ACTIVITY,
            knownValidForegroundApps = validApps,
        )
        assertEquals(AppProfileKey(gsa, 0), coord.peekTrackedWindowApp(60))

        // Open Gemini via trampoline + winId=42
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            -1,
            gemini,
            listOf(gsaWin60),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 10_200L,
            knownValidForegroundApps = validApps,
        )
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            42,
            gsa,
            listOf(geminiWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 10_250L,
            eventClassName = "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity",
            knownValidForegroundApps = validApps,
        )
        // Also test unmapped winId=61 within <3,000ms: MUST NOT get poisoned with bard by 3(c)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            61,
            gsa,
            listOf(ObservedWindow(61, WindowKind.APPLICATION, pixel9Portrait, isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 10_500L,
            eventClassName = "com.google.android.apps.gsa.customtabs.CustomTabsActivity",
            knownValidForegroundApps = validApps,
        )
        assertNull(coord.peekTrackedWindowApp(61))

        // Returning to mapped GSA window 60 within < 3,000 ms yields immediately to GSA_PACKAGE
        val backTo60 = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            60,
            gsa,
            listOf(gsaWin60),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 10_600L,
            eventClassName = "com.google.android.apps.gsa.customtabs.CustomTabsActivity",
            knownValidForegroundApps = validApps,
        )
        assertEquals(gsa, backTo60.packageName)

        // Fresh 4B reporting GSA on unmapped winId=61 also yields immediately to GSA_PACKAGE
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            42,
            gsa,
            listOf(geminiWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 11_000L,
            eventClassName = "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity",
            knownValidForegroundApps = validApps,
        )
        coord.onPrivilegedTopTaskObserved(
            topPackageName = gsa,
            topUserId = 0,
            isVisible = true,
            nowUptimeMs = 11_050L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            topActivityIsExplicitHostOwn = true,
        )
        val backToUnmapped61With4b = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            61,
            gsa,
            listOf(ObservedWindow(61, WindowKind.APPLICATION, pixel9Portrait, isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 11_100L,
            eventClassName = "com.google.android.apps.gsa.customtabs.CustomTabsActivity",
            knownValidForegroundApps = validApps,
        )
        assertEquals(gsa, backToUnmapped61With4b.packageName)

        // Counterexample #3: reconcileFromObservedWindows with underlying GSA window winId=40
        coord.clear()
        val gsaWin40 = ObservedWindow(40, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            40,
            gsa,
            listOf(gsaWin40),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 20_000L,
            eventClassName = HostedAppIdentityResolver.GSA_PRIMARY_SEARCH_ACTIVITY,
            knownValidForegroundApps = validApps,
        )
        // Trampoline activates Gemini over underlying winId=40 (GSA)
        val geminiOverGsa = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            -1,
            gemini,
            listOf(gsaWin40),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 20_100L,
            knownValidForegroundApps = validApps,
        )
        assertEquals(gemini, geminiOverGsa.packageName)
        assertEquals(WindowSnapshotAnalyzer.REASON_ACCEPTED_APP, geminiOverGsa.reason)
        // TYPE_WINDOWS_CHANGED within TTL MUST NOT overwrite Gemini with GSA
        assertNull(
            coord.reconcileFromObservedWindows(
                windows = listOf(gsaWin40),
                nowUptimeMs = 20_500L,
                ownPackageName = ownPkg,
                homePackages = homePkgs,
                knownNonAppPackages = nonApps,
                knownValidForegroundPackages = validPkgs,
                knownValidForegroundApps = validApps,
            ),
        )
        assertEquals(gemini, coord.state.currentForegroundPackage)

        // Once trampoline expires (> 3,000ms) & no 4B confirms stub, reconcile yields cleanly to GSA
        val reconciledAfterExpiry = coord.reconcileFromObservedWindows(
            windows = listOf(gsaWin40),
            nowUptimeMs = 23_500L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = validPkgs,
            knownValidForegroundApps = validApps,
        )
        assertEquals(gsa, reconciledAfterExpiry?.nextForeground)
        assertEquals(gsa, coord.state.currentForegroundPackage)

        // Same protection with pendingLaunch(bard) launched from WhatsApp over underlying winId=40 (GSA),
        // yielding cleanly when 4B flips to explicit host own (SearchActivity)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            50,
            whatsappPkg,
            listOf(waWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 23_900L,
            knownValidForegroundApps = validApps,
        )
        coord.onLaunchConfirmed(
            primaryPackage = gemini,
            launchStartedAtUptimeMs = 24_000L,
            confirmedAtUptimeMs = 24_000L,
            currentWindows = listOf(waWin),
            ownPackageName = ownPkg,
        )
        assertNull(
            coord.reconcileFromObservedWindows(
                windows = listOf(gsaWin40),
                nowUptimeMs = 24_200L,
                ownPackageName = ownPkg,
                homePackages = homePkgs,
                knownNonAppPackages = nonApps,
                knownValidForegroundPackages = validPkgs,
                knownValidForegroundApps = validApps,
            ),
        )
        assertEquals(gemini, coord.state.currentForegroundPackage)
        coord.onPrivilegedTopTaskObserved(
            topPackageName = gsa,
            topUserId = 0,
            isVisible = true,
            nowUptimeMs = 24_300L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            topActivityIsExplicitHostOwn = true,
        )
        val reconciledAfter4bFlip = coord.reconcileFromObservedWindows(
            windows = listOf(gsaWin40),
            nowUptimeMs = 24_400L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = validPkgs,
            knownValidForegroundApps = validApps,
        )
        assertEquals(gsa, reconciledAfter4bFlip?.nextForeground)

        // Counterexample #4: Multi-profile isolation (u0 vs u10)
        coord.clear()
        val u0OnlyValidApps = setOf(
            AppProfileKey(gemini, 0),
            AppProfileKey(gsa, 0),
            AppProfileKey(gsa, 10),
        )
        val u0OnlyValidPkgs = setOf(gemini, gsa)
        val gsaWorkWin = ObservedWindow(70, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        val workEventExplicit = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            70,
            gsa,
            listOf(gsaWorkWin),
            nonApps,
            ownPkg,
            u0OnlyValidPkgs,
            homePkgs,
            nowUptimeMs = 30_000L,
            eventClassName = "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity",
            eventUserId = 10,
            knownValidForegroundApps = u0OnlyValidApps,
        )
        assertEquals(AppProfileKey(gsa, 10), workEventExplicit.foregroundApp)

        // Same when GSA@10 is identified via 4B or windowTracker (bard@0 MUST NOT be synthesized!)
        coord.onPrivilegedTopTaskObserved(
            topPackageName = gsa,
            topUserId = 10,
            isVisible = true,
            nowUptimeMs = 30_200L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
        )
        val workEventFrom4b = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            70,
            gsa,
            listOf(gsaWorkWin),
            nonApps,
            ownPkg,
            u0OnlyValidPkgs,
            homePkgs,
            nowUptimeMs = 30_300L,
            eventClassName = "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity",
            knownValidForegroundApps = u0OnlyValidApps,
        )
        assertEquals(AppProfileKey(gsa, 10), workEventFrom4b.foregroundApp)

        // When bard exists ONLY in u10, Standard Mode (eventUserId=null) resolves bard@10 cleanly
        coord.clear()
        val u10OnlyValidApps = setOf(
            AppProfileKey(gemini, 10),
            AppProfileKey(gsa, 0),
            AppProfileKey(gsa, 10),
        )
        val u10StandardRes = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            71,
            gsa,
            listOf(ObservedWindow(71, WindowKind.APPLICATION, pixel9Portrait, isActive = true)),
            nonApps,
            ownPkg,
            u0OnlyValidPkgs,
            homePkgs,
            nowUptimeMs = 31_000L,
            eventClassName = "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity",
            uniqueProfileUserIdResolver = { pkg -> if (pkg == gemini) 10 else null },
            knownValidForegroundApps = u10OnlyValidApps,
        )
        assertEquals(AppProfileKey(gemini, 10), u10StandardRes.foregroundApp)

        // Counterexamples: uninstalled Lens breaks Gemini stickiness; launch TTL restores origin; stale backfill
        coord.clear()
        val validWithoutLens = setOf(
            AppProfileKey(gemini, 0),
            AppProfileKey(gsa, 0),
            AppProfileKey(whatsappPkg, 0),
        )
        val pkgsWithoutLens = setOf(gemini, gsa, whatsappPkg)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            80,
            gsa,
            listOf(ObservedWindow(80, WindowKind.APPLICATION, pixel9Portrait, isActive = true)),
            nonApps,
            ownPkg,
            pkgsWithoutLens,
            homePkgs,
            nowUptimeMs = 40_000L,
            eventClassName = "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity",
            knownValidForegroundApps = validWithoutLens,
        )
        assertEquals(gemini, coord.state.currentForegroundPackage)
        val uninstalledLensRes = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            81,
            gsa,
            listOf(ObservedWindow(81, WindowKind.APPLICATION, pixel9Portrait, isActive = true)),
            nonApps,
            ownPkg,
            pkgsWithoutLens,
            homePkgs,
            nowUptimeMs = 40_100L,
            eventClassName = "com.google.android.apps.search.lens.LensActivity",
            knownValidForegroundApps = validWithoutLens,
        )
        assertEquals(gsa, uninstalledLensRes.packageName)

        // Stale backfill maps RobinActivity -> bard, while ambiguous GSA event (null className) is ignored
        val activeWa = ObservedWindow(82, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            82,
            whatsappPkg,
            listOf(activeWa),
            nonApps,
            ownPkg,
            pkgsWithoutLens,
            homePkgs,
            nowUptimeMs = 41_000L,
            knownValidForegroundApps = validWithoutLens,
        )
        // Seen window 83 (< 82) with RobinActivity -> rejected stale, backfills bard
        val staleRobin = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            79,
            gsa,
            listOf(activeWa),
            nonApps,
            ownPkg,
            pkgsWithoutLens,
            homePkgs,
            nowUptimeMs = 41_100L,
            eventClassName = "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity",
            knownValidForegroundApps = validWithoutLens,
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_REJECTED_STALE_MISSING_WINDOW, staleRobin.reason)
        assertEquals(AppProfileKey(gemini, 0), coord.peekTrackedWindowApp(79))

        // Ambiguous stale GSA event on unmapped winId=78 MUST NOT backfill
        val staleAmbiguousGsa = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            78,
            gsa,
            listOf(activeWa),
            nonApps,
            ownPkg,
            pkgsWithoutLens,
            homePkgs,
            nowUptimeMs = 41_200L,
            eventClassName = null,
            knownValidForegroundApps = validWithoutLens,
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_REJECTED_STALE_MISSING_WINDOW, staleAmbiguousGsa.reason)
        assertNull(coord.peekTrackedWindowApp(78))
    }

    @Test
    fun unresolvedWebApkHostWindowsPersistPostTtlPreventChromePoisoningAndHonorEpochAndLru() {
        val ownPkg = "com.switchr.app"
        val homePkgs = setOf("com.google.android.apps.nexuslauncher")
        val nonApps = WindowSnapshotAnalyzer.DEFAULT_NON_APP_PACKAGES
        val chromePkg = WebApkIdentityResolver.CHROME_PACKAGE
        val pwaA = "org.chromium.webapk.a1b2c3"
        val pwaB = "org.chromium.webapk.d4e5f6"
        val slackPkg = "com.slack"
        val validPkgs = setOf(pwaA, pwaB, chromePkg, slackPkg)

        // 1. Post-TTL (> 3_000 ms) persistence of unresolved host winId=620, expireStaleStateLocked epoch reset,
        //    and protection against Dialog / PopupWindow / stacked Dialog / null className poisoning.
        val coord = ForegroundResolutionCoordinator()
        val hostWin = ObservedWindow(620, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        val slackWin = ObservedWindow(615, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            615,
            slackPkg,
            listOf(slackWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 9_000L,
        )
        assertEquals(slackPkg, coord.state.currentForegroundPackage)

        val deferred = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            listOf(hostWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 10_000L,
            eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            uniqueInstalledWebApkResolver = { null },
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_DEFERRED_WEBAPK_DISAMBIGUATION, deferred.reason)
        assertTrue(deferred.shouldClearExternalForegroundInMru)
        assertEquals(620, deferred.deferredWebApkWindowId)
        assertTrue(deferred.deferredWebApkEpoch > 0L)
        assertNull(coord.state.currentForegroundPackage)
        assertEquals(620, coord.state.pendingDeferredWebApkWindowId)
        assertEquals(620, coord.state.activeUnresolvedWebApkHostWindowId)
        assertTrue(coord.isUnresolvedWebApkHostWindow(620))

        // At t = 13_500 (> 3_000 ms TTL), expireStaleStateLocked via non-app event clears pending/epoch
        // while keeping activeUnresolvedWebApkHostWindowId == 620.
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            -1,
            WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE,
            listOf(hostWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 13_500L,
        )
        assertEquals(-1, coord.state.pendingDeferredWebApkWindowId)
        assertEquals(620, coord.state.activeUnresolvedWebApkHostWindowId)
        assertNull(
            coord.onExternalWebApkResolved(
                AppProfileKey(pwaA, 0),
                nowUptimeMs = 13_550L,
                expectedWindowId = 620,
                expectedEpoch = deferred.deferredWebApkEpoch,
            ),
        )

        // Dialog on 620, PopupWindow on -1, stacked Dialog APPLICATION 625 (>= 50% overlap), and null className
        // must all stay deferred and never bind com.android.chrome into WindowPackageTracker.
        val dialog620 = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            listOf(hostWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 14_000L,
            eventClassName = "android.app.Dialog",
            uniqueInstalledWebApkResolver = { null },
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_DEFERRED_WEBAPK_DISAMBIGUATION, dialog620.reason)
        assertNull(coord.peekLatestTrackedWindowPackage(620))

        val popupWindowless = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            -1,
            chromePkg,
            listOf(hostWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 17_500L,
            eventClassName = "android.widget.PopupWindow",
            uniqueInstalledWebApkResolver = { null },
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_DEFERRED_WEBAPK_DISAMBIGUATION, popupWindowless.reason)
        assertEquals(620, popupWindowless.deferredWebApkWindowId)
        assertNull(coord.peekLatestTrackedWindowPackage(620))

        val stackedDialog625 = ObservedWindow(
            625,
            WindowKind.APPLICATION,
            ScreenRect(60, 200, 1020, 2100),
            layer = 2,
            isActive = true,
        )
        val stackedRes = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            625,
            chromePkg,
            listOf(hostWin, stackedDialog625),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 21_000L,
            eventClassName = "android.app.Dialog",
            uniqueInstalledWebApkResolver = { null },
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_DEFERRED_WEBAPK_DISAMBIGUATION, stackedRes.reason)
        assertEquals(620, stackedRes.deferredWebApkWindowId)
        assertNull(coord.peekLatestTrackedWindowPackage(620))
        assertNull(coord.peekLatestTrackedWindowPackage(625))

        val nullClassRes = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            listOf(hostWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 25_000L,
            eventClassName = null,
            uniqueInstalledWebApkResolver = { null },
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_DEFERRED_WEBAPK_DISAMBIGUATION, nullClassRes.reason)
        assertNull(coord.peekLatestTrackedWindowPackage(620))
        assertNull(coord.state.currentForegroundPackage)

        // 2. Interleaving: onPackagesInvalidated("com.android.chrome") while 620 is alive must NOT strip
        //    its unresolved marker or allow Dialog to bind com.android.chrome.
        coord.onPackagesInvalidated(chromePkg)
        assertTrue(coord.isUnresolvedWebApkHostWindow(620))
        val afterInvalidateDialog = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            listOf(hostWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 29_000L,
            eventClassName = "android.app.Dialog",
            uniqueInstalledWebApkResolver = { null },
        )
        assertEquals(WindowSnapshotAnalyzer.REASON_DEFERRED_WEBAPK_DISAMBIGUATION, afterInvalidateDialog.reason)
        assertNull(coord.peekLatestTrackedWindowPackage(620))

        // 3. Empty windows snapshot on eventWindowId=-1 must NOT prune live unresolved host 620.
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            -1,
            WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE,
            emptyList(),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 33_000L,
        )
        assertTrue(coord.isUnresolvedWebApkHostWindow(620))
        assertEquals(620, coord.state.activeUnresolvedWebApkHostWindowId)

        // 4. Negative test: windowTracker[620] already mapped to pwaA receiving SameTaskWebApkActivity
        //    without hints must preserve pwaA and must NOT mark 620 unresolved.
        coord.clear()
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            pwaA,
            listOf(hostWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 40_000L,
        )
        assertEquals(pwaA, coord.peekLatestTrackedWindowPackage(620))
        val reEmitHost = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            listOf(hostWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 45_000L,
            eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            uniqueInstalledWebApkResolver = { null },
        )
        assertEquals(pwaA, reEmitHost.packageName)
        assertEquals(WindowSnapshotAnalyzer.REASON_ACCEPTED_APP, reEmitHost.reason)
        assertEquals(pwaA, coord.peekLatestTrackedWindowPackage(620))
        assertFalse(coord.isUnresolvedWebApkHostWindow(620))

        // 5. Starting-window grace survives <= 3_000 ms without APPLICATION window and prunes > 3_000 ms.
        coord.clear()
        val otherWin = ObservedWindow(700, WindowKind.APPLICATION, pixel9Portrait, isActive = false)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            listOf(hostWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 50_000L,
            eventClassName = "org.chromium.chrome.browser.webapps.WebappActivity0",
            uniqueInstalledWebApkResolver = { null },
        )
        coord.reconcileFromObservedWindows(
            windows = listOf(otherWin),
            nowUptimeMs = 52_500L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = validPkgs,
        )
        assertTrue(coord.isUnresolvedWebApkHostWindow(620))
        coord.reconcileFromObservedWindows(
            windows = listOf(otherWin),
            nowUptimeMs = 53_100L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = validPkgs,
        )
        assertFalse(coord.isUnresolvedWebApkHostWindow(620))

        // 6. LRU eviction with 33 unresolved windows drops oldest (winId=1000) and retains newest (winId=1032).
        coord.clear()
        val all33 = (1000..1032).map { id ->
            ObservedWindow(id, WindowKind.APPLICATION, pixel9Portrait, isActive = (id == 1032))
        }
        var tLru = 60_000L
        for (id in 1000..1032) {
            coord.onWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                id,
                chromePkg,
                all33,
                nonApps,
                ownPkg,
                validPkgs,
                homePkgs,
                nowUptimeMs = tLru,
                eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
                uniqueInstalledWebApkResolver = { null },
            )
            tLru += 10L
        }
        assertFalse(coord.isUnresolvedWebApkHostWindow(1000))
        assertTrue(coord.isUnresolvedWebApkHostWindow(1001))
        assertTrue(coord.isUnresolvedWebApkHostWindow(1032))

        // 7. Monotonic epoch across clear() rejects stale in-flight onExternalWebApkResolved on windowId=-1.
        coord.clear()
        val firstWindowless = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            -1,
            chromePkg,
            emptyList(),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 70_000L,
            eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            uniqueInstalledWebApkResolver = { null },
        )
        coord.clear()
        val secondWindowless = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            -1,
            chromePkg,
            emptyList(),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 70_100L,
            eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            uniqueInstalledWebApkResolver = { null },
        )
        assertTrue(secondWindowless.deferredWebApkEpoch > firstWindowless.deferredWebApkEpoch)
        assertNull(
            coord.onExternalWebApkResolved(
                AppProfileKey(pwaB, 0),
                nowUptimeMs = 70_150L,
                expectedWindowId = -1,
                expectedEpoch = firstWindowless.deferredWebApkEpoch,
            ),
        )
        assertEquals(
            AppProfileKey(pwaA, 0),
            coord.onExternalWebApkResolved(
                AppProfileKey(pwaA, 0),
                nowUptimeMs = 70_160L,
                expectedWindowId = -1,
                expectedEpoch = secondWindowless.deferredWebApkEpoch,
            ),
        )
        assertEquals(pwaA, coord.state.currentForegroundPackage)

        // 8. Split-Screen (620 unresolved + 700 ChromeTabbedActivity active) keeps Chrome foreground & 620 unmarked-free.
        coord.clear()
        val split620 = ObservedWindow(620, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 1200), isActive = false)
        val split700 = ObservedWindow(700, WindowKind.APPLICATION, ScreenRect(0, 1224, 1080, 2424), isActive = true)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            listOf(split620, split700),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 80_000L,
            eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            uniqueInstalledWebApkResolver = { null },
        )
        val realChrome = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            700,
            chromePkg,
            listOf(split620, split700),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 80_100L,
            eventClassName = "org.chromium.chrome.browser.ChromeTabbedActivity",
            uniqueInstalledWebApkResolver = { null },
        )
        assertEquals(chromePkg, realChrome.packageName)
        assertEquals(chromePkg, coord.peekLatestTrackedWindowPackage(700))
        assertTrue(coord.isUnresolvedWebApkHostWindow(620))
        assertEquals(-1, coord.state.activeUnresolvedWebApkHostWindowId)
        val bgDialogOn620 = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            listOf(split620, split700),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 80_200L,
            eventClassName = "android.app.Dialog",
            uniqueInstalledWebApkResolver = { null },
        )
        assertFalse(bgDialogOn620.shouldClearExternalForegroundInMru)
        assertEquals(chromePkg, coord.state.currentForegroundPackage)
        assertNull(coord.peekLatestTrackedWindowPackage(620))

        // 9. 5A cleanup when entering unresolved host from com.slack with LEFT_ONLY exclusion on Slack.
        coord.clear()
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            615,
            slackPkg,
            listOf(slackWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 90_000L,
        )
        val trigCfg5a = EdgeTriggerConfig(appExclusions = mapOf(slackPkg to EdgeExclusionMode.LEFT_ONLY))
        assertFalse(
            EdgeTriggerGeometryCalculator.evaluate(
                trigCfg5a,
                env(foregroundAppPackage = coord.state.currentForegroundPackage),
            ).leftStrip.isVisible,
        )
        val leftSlackForPwa = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            listOf(hostWin),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 90_100L,
            eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            uniqueInstalledWebApkResolver = { null },
        )
        assertTrue(leftSlackForPwa.shouldClearExternalForegroundInMru)
        assertNull(coord.state.currentForegroundPackage)
        assertTrue(
            EdgeTriggerGeometryCalculator.evaluate(
                trigCfg5a,
                env(foregroundAppPackage = coord.state.currentForegroundPackage),
            ).leftStrip.isVisible,
        )
    }

    @Test
    fun dualProfileChainsStampContinuouslyUpgradeCaseBAndSurviveLongStartingWindow() {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val dualPkg = "com.pedidosya"
        val slackPkg = "com.slack"
        val nonApps = setOf(WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE)
        val homePkgs = setOf(homePkg)
        val validPkgs = setOf(dualPkg, slackPkg, homePkg)
        val validApps = setOf(
            AppProfileKey(dualPkg, 0),
            AppProfileKey(dualPkg, 10),
            AppProfileKey(slackPkg, 0),
            AppProfileKey(homePkg, 0),
        )
        val dualResolver: (String) -> Int? = { if (it == dualPkg) 10 else null }
        val coord = ForegroundResolutionCoordinator()
        val win758 = ObservedWindow(758, WindowKind.APPLICATION, pixel9Portrait, isActive = true)

        // 1. Caso A (FrameLayout) -> intermediate FrameLayout stamps chainId -> Caso B (MainActivity) bumps epoch, keeps chainId
        val caseA = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 1_000L,
            eventClassName = "android.widget.FrameLayout",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 60_000L,
        )
        assertTrue(caseA.requiresDualProfileDisambiguation)
        assertTrue(caseA.isDualProfileStartingWindow)
        assertTrue(caseA.dualProfileChainId > 0L)
        assertEquals(10, caseA.dualProfileSecondaryUserId)

        val mid = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 1_200L,
            eventClassName = "android.widget.FrameLayout",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 60_200L,
        )
        assertFalse(mid.requiresDualProfileDisambiguation)
        assertEquals(caseA.dualProfileChainId, mid.dualProfileChainId)
        assertEquals(caseA.dualProfileEpoch, mid.dualProfileEpoch)

        // Survives > 4_000 ms (4_500 ms) while win 758 stays present
        coord.reconcileFromObservedWindows(
            windows = listOf(win758),
            nowUptimeMs = 5_500L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = validPkgs,
            knownValidForegroundApps = validApps,
        )
        assertTrue(coord.isDualProfileEpochActive(caseA.dualProfileEpoch))

        // Caso B upgrades to MainActivity keeping chainId & startedAtWallEpochMs while incrementing epoch
        val caseB = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 5_600L,
            eventClassName = "com.pedidosya.MainActivity",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 64_600L,
        )
        assertTrue(caseB.requiresDualProfileDisambiguation)
        assertFalse(caseB.isDualProfileStartingWindow)
        assertEquals(caseA.dualProfileChainId, caseB.dualProfileChainId)
        assertTrue(caseB.dualProfileEpoch > caseA.dualProfileEpoch)
        assertEquals(60_000L, caseB.dualProfileTransitionStartedEpochMs)
        assertFalse(coord.isDualProfileEpochActive(caseA.dualProfileEpoch))
        assertTrue(coord.isDualProfileEpochActive(caseB.dualProfileEpoch))

        // Background resolution after switching to Slack@0 corrects win 758 without stealing Slack@0 foreground
        val winSlack = ObservedWindow(800, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            800,
            slackPkg,
            listOf(winSlack, win758.copy(isActive = false)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 5_700L,
            eventClassName = "com.slack.Main",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 64_700L,
        )
        val bgResolved = coord.onExternalDualProfileResolved(
            packageName = dualPkg,
            resolvedUserId = 10,
            nowUptimeMs = 5_750L,
            expectedWindowId = 758,
            expectedEpoch = caseB.dualProfileEpoch,
            windows = listOf(winSlack, win758.copy(isActive = false)),
        )
        assertEquals(AppProfileKey(dualPkg, 10), bgResolved?.correctedApp)
        assertEquals(0, bgResolved?.previousUserId)
        assertFalse(bgResolved?.targetWindowIsActive ?: true)
        assertEquals(AppProfileKey(slackPkg, 0), coord.state.currentForegroundApp)
        assertEquals(AppProfileKey(dualPkg, 10), coord.peekTrackedWindowApp(758))

        // reconcileFromObservedWindows when returning to 758 keeps u10 without reverting to u0
        val backTo758 = coord.reconcileFromObservedWindows(
            windows = listOf(win758),
            nowUptimeMs = 6_000L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = validPkgs,
            knownValidForegroundApps = validApps,
        )
        assertEquals(dualPkg, backTo758?.nextForeground)
        assertEquals(10, backTo758?.userId)

        // Windowless Caso A + pendingStartingWindowBind.withUserId stays u10 after reconcile
        coord.clear()
        assertFalse(coord.isDualProfileEpochActive(caseB.dualProfileEpoch))
        val windowlessA = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            -1,
            dualPkg,
            emptyList(),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 10_000L,
            eventClassName = "com.pedidosya.MainActivity",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 70_000L,
        )
        assertTrue(windowlessA.dualProfileEpoch > caseB.dualProfileEpoch)
        val resolvedWindowless = coord.onExternalDualProfileResolved(
            packageName = dualPkg,
            resolvedUserId = 10,
            nowUptimeMs = 10_150L,
            expectedWindowId = -1,
            expectedEpoch = windowlessA.dualProfileEpoch,
        )
        assertEquals(AppProfileKey(dualPkg, 10), resolvedWindowless?.correctedApp)
        coord.reconcileFromObservedWindows(
            windows = listOf(ObservedWindow(900, WindowKind.APPLICATION, pixel9Portrait, isActive = true)),
            nowUptimeMs = 10_200L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = validPkgs,
            knownValidForegroundApps = validApps,
        )
        assertEquals(AppProfileKey(dualPkg, 10), coord.peekTrackedWindowApp(900))
        assertEquals(AppProfileKey(dualPkg, 10), coord.state.currentForegroundApp)
    }

    @Test
    fun dualProfileMultiWindowIsolationSplitScreenTaintedLaunchAndSibling4b() {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val dualPkg = "com.pedidosya"
        val nonApps = setOf(WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE)
        val homePkgs = setOf(homePkg)
        val validPkgs = setOf(dualPkg, homePkg)
        val validApps = setOf(
            AppProfileKey(dualPkg, 0),
            AppProfileKey(dualPkg, 10),
            AppProfileKey(homePkg, 0),
        )
        val dualResolver: (String) -> Int? = { if (it == dualPkg) 10 else null }
        val topHalf = ScreenRect(0, 0, 1080, 1200)
        val botHalf = ScreenRect(0, 1224, 1080, 2424)
        val win758 = ObservedWindow(758, WindowKind.APPLICATION, topHalf, isActive = true)
        val win790 = ObservedWindow(790, WindowKind.APPLICATION, botHalf, isActive = false)

        // 1. pkg@u10 (758) -> pkg@u0 (790) resolves 790 to 0 while popup -1 & stacked dialog >=50% inherit 10
        val coord = ForegroundResolutionCoordinator()
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 1_000L,
            eventClassName = "com.pedidosya.MainActivity",
            eventUserId = 10,
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 50_000L,
        )
        val popup = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            -1,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 1_100L,
            eventClassName = "android.app.Dialog",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 50_100L,
        )
        assertEquals(10, popup.userId)
        assertFalse(popup.requiresDualProfileDisambiguation)

        val stackedDialog = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            760,
            dualPkg,
            listOf(win758, ObservedWindow(760, WindowKind.APPLICATION, ScreenRect(100, 100, 980, 1100), isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 1_200L,
            eventClassName = "android.app.Dialog",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 50_200L,
        )
        assertEquals(10, stackedDialog.userId)
        assertFalse(stackedDialog.requiresDualProfileDisambiguation)

        val fresh790 = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            790,
            dualPkg,
            listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 1_300L,
            eventClassName = "com.pedidosya.MainActivity",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 50_300L,
        )
        assertEquals(0, fresh790.userId)
        assertTrue(fresh790.requiresDualProfileDisambiguation)

        // Fullscreen FrameLayout starting window covering previous pkg@u10 must NOT inherit u10
        coord.clear()
        val fsPrev757 = ObservedWindow(757, WindowKind.APPLICATION, pixel9Portrait, isActive = false)
        val fsNew795 = ObservedWindow(795, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            757,
            dualPkg,
            listOf(fsPrev757.copy(isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 1_400L,
            eventClassName = "com.pedidosya.MainActivity",
            eventUserId = 10,
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 51_000L,
        )
        val fsStarting795 = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            795,
            dualPkg,
            listOf(fsPrev757, fsNew795),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 1_500L,
            eventClassName = "android.widget.FrameLayout",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 51_100L,
        )
        assertEquals(0, fsStarting795.userId)
        assertTrue(fsStarting795.requiresDualProfileDisambiguation)
        assertTrue(fsStarting795.isDualProfileStartingWindow)
        assertTrue(fsStarting795.dualProfileChainId > 0L)

        // 2. Split-Screen pkg@u0 (758) + pkg@u10 (790) with user touching 758 before 790 resolves (UsageStats & 4B)
        coord.clear()
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 2_000L,
            eventClassName = "com.pedidosya.MainActivity",
            eventUserId = 0,
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 60_000L,
        )
        val split790 = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            790,
            dualPkg,
            listOf(win758, win790),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 2_100L,
            eventClassName = "com.pedidosya.MainActivity",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 60_100L,
        )
        val inactiveRes = coord.onExternalDualProfileResolved(
            packageName = dualPkg,
            resolvedUserId = 10,
            nowUptimeMs = 2_250L,
            expectedWindowId = 790,
            expectedEpoch = split790.dualProfileEpoch,
            windows = listOf(win758, win790),
        )
        assertEquals(AppProfileKey(dualPkg, 10), inactiveRes?.correctedApp)
        assertFalse(inactiveRes?.targetWindowIsActive ?: true)
        assertEquals(0, coord.state.currentForegroundUserId)
        assertEquals(AppProfileKey(dualPkg, 0), coord.peekTrackedWindowApp(758))
        assertEquals(AppProfileKey(dualPkg, 10), coord.peekTrackedWindowApp(790))

        // Same Split-Screen check for 4B + sibling N(758) starting window + M(790) resolved first
        coord.clear()
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_000L,
            eventClassName = "android.widget.FrameLayout",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 70_000L,
        )
        val siblingM = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            790,
            dualPkg,
            listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_100L,
            eventClassName = "com.pedidosya.MainActivity",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 70_100L,
        )
        val mRes = coord.onExternalDualProfileResolved(
            packageName = dualPkg,
            resolvedUserId = 10,
            nowUptimeMs = 3_250L,
            expectedWindowId = 790,
            expectedEpoch = siblingM.dualProfileEpoch,
            windows = listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
        )
        assertEquals(AppProfileKey(dualPkg, 10), mRes?.correctedApp)
        // 790 is ALREADY confirmed at (dualPkg, 10), so 4B reporting (dualPkg, 10) must NOT poison or consume sibling N(758)
        val privNBlocked = coord.onPrivilegedTopTaskObserved(
            topPackageName = dualPkg,
            topUserId = 10,
            isVisible = true,
            nowUptimeMs = 3_300L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            observedWindows = listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
        )
        assertNull(privNBlocked.correctedWorkProfileApp)
        assertEquals(0L, privNBlocked.confirmedChainId)
        assertEquals(AppProfileKey(dualPkg, 0), coord.peekTrackedWindowApp(758))

        // When 790 is NOT confirmed at (dualPkg, 10) (e.g. confirmed at u0), 4B(dualPkg, 10) corrects inactive 758 with targetWindowIsActive = false
        coord.clear()
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_400L,
            eventClassName = "android.widget.FrameLayout",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 71_000L,
        )
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            790,
            dualPkg,
            listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_500L,
            eventClassName = "com.pedidosya.MainActivity",
            eventUserId = 0,
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 71_100L,
        )
        val privN = coord.onPrivilegedTopTaskObserved(
            topPackageName = dualPkg,
            topUserId = 10,
            isVisible = true,
            nowUptimeMs = 3_600L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            observedWindows = listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
        )
        assertEquals(AppProfileKey(dualPkg, 10), privN.correctedWorkProfileApp)
        assertEquals(0, privN.correctedPreviousUserId)
        assertEquals(0L, privN.confirmedChainId)
        assertFalse(privN.targetWindowIsActive)
        assertEquals(AppProfileKey(dualPkg, 10), coord.peekTrackedWindowApp(758))
        assertEquals(AppProfileKey(dualPkg, 0), coord.peekTrackedWindowApp(790))
        assertEquals(0, coord.state.currentForegroundUserId)

        // 3. Tainted by later same-pkg proven launch degrades starting window (null) and real activity (provisionalUserId)
        coord.clear()
        val taintedStart = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 4_000L,
            eventClassName = "android.widget.FrameLayout",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 80_000L,
        )
        coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            790,
            dualPkg,
            listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 4_100L,
            eventClassName = "com.pedidosya.MainActivity",
            eventUserId = 0,
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 80_100L,
        )
        assertNull(
            coord.onExternalDualProfileResolved(
                packageName = dualPkg,
                resolvedUserId = 0,
                nowUptimeMs = 4_200L,
                expectedWindowId = 758,
                expectedEpoch = taintedStart.dualProfileEpoch,
                windows = listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
            ),
        )
        val taintedReal = coord.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758, win790),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 4_300L,
            eventClassName = "com.pedidosya.MainActivity",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 80_300L,
        )
        val taintedOut = coord.onExternalDualProfileResolved(
            packageName = dualPkg,
            resolvedUserId = 10,
            nowUptimeMs = 4_450L,
            expectedWindowId = 758,
            expectedEpoch = taintedReal.dualProfileEpoch,
            windows = listOf(win758, win790),
        )
        assertNull(taintedOut?.correctedApp)
        assertEquals(0, taintedOut?.resolvedUserId)
        assertEquals(taintedReal.dualProfileChainId, taintedOut?.confirmedChainId)
    }

    @Test
    fun dualProfileCrossInstanceMonotonicIdsSymmetric4bAntiPoisoningAndLruEviction() {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val dualPkg = "com.pedidosya"
        val nonApps = setOf(WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE)
        val homePkgs = setOf(homePkg)
        val validPkgs = setOf(dualPkg, homePkg)
        val validApps = setOf(
            AppProfileKey(dualPkg, 0),
            AppProfileKey(dualPkg, 10),
            AppProfileKey(homePkg, 0),
        )
        val dualResolver: (String) -> Int? = { if (it == dualPkg) 10 else null }
        val topHalf = ScreenRect(0, 0, 1080, 1200)
        val botHalf = ScreenRect(0, 1224, 1080, 2424)
        val win758 = ObservedWindow(758, WindowKind.APPLICATION, topHalf, isActive = true)
        val win790 = ObservedWindow(790, WindowKind.APPLICATION, botHalf, isActive = false)

        // (a) Cross-instance monotonic process-wide chainId & epoch across reconnects
        val coord1 = ForegroundResolutionCoordinator()
        val first = coord1.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 1_000L,
            eventClassName = "com.pedidosya.MainActivity",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 50_000L,
        )
        val coord2 = ForegroundResolutionCoordinator()
        val second = coord2.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 2_000L,
            eventClassName = "com.pedidosya.MainActivity",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 51_000L,
        )
        assertTrue(second.dualProfileChainId > first.dualProfileChainId)
        assertTrue(second.dualProfileEpoch > first.dualProfileEpoch)

        // (d)(i) Split-Screen 4B: 758 confirmed pkg@u0, 790 pending chain -> 4B(pkg, 0) must NOT consume 790 (for activeWinId = 758 or 790)
        val coordSplit = ForegroundResolutionCoordinator()
        coordSplit.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_000L,
            eventClassName = "com.pedidosya.MainActivity",
            eventUserId = 0,
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 60_000L,
        )
        val pending790 = coordSplit.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            790,
            dualPkg,
            listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 3_100L,
            eventClassName = "com.pedidosya.MainActivity",
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 60_100L,
        )
        val noOpOn758 = coordSplit.onPrivilegedTopTaskObserved(
            topPackageName = dualPkg,
            topUserId = 0,
            isVisible = true,
            nowUptimeMs = 3_150L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            observedWindows = listOf(win758.copy(isActive = true), win790.copy(isActive = false)),
        )
        assertNull(noOpOn758.correctedWorkProfileApp)
        assertEquals(0L, noOpOn758.confirmedChainId)
        assertTrue(coordSplit.isDualProfileEpochActive(pending790.dualProfileEpoch))

        val noOpOn790 = coordSplit.onPrivilegedTopTaskObserved(
            topPackageName = dualPkg,
            topUserId = 0,
            isVisible = true,
            nowUptimeMs = 3_200L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            observedWindows = listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
        )
        assertNull(noOpOn790.correctedWorkProfileApp)
        assertEquals(0L, noOpOn790.confirmedChainId)
        assertTrue(coordSplit.isDualProfileEpochActive(pending790.dualProfileEpoch))

        // (d)(ii) Both panes already resolved (758@u0, 790@u10, matchedChain == null): tapping 758 + 4B(pkg, 10) must NOT overwrite 758
        val coordBoth = ForegroundResolutionCoordinator()
        coordBoth.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            758,
            dualPkg,
            listOf(win758),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 4_000L,
            eventClassName = "com.pedidosya.MainActivity",
            eventUserId = 0,
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 70_000L,
        )
        coordBoth.onWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            790,
            dualPkg,
            listOf(win758.copy(isActive = false), win790.copy(isActive = true)),
            nonApps,
            ownPkg,
            validPkgs,
            homePkgs,
            nowUptimeMs = 4_100L,
            eventClassName = "com.pedidosya.MainActivity",
            eventUserId = 10,
            knownValidForegroundApps = validApps,
            dualSecondaryProfileUserIdResolver = dualResolver,
            wallClockEpochMs = 70_100L,
        )
        val focus758 = coordBoth.reconcileFromObservedWindows(
            windows = listOf(win758.copy(isActive = true), win790.copy(isActive = false)),
            nowUptimeMs = 4_200L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            knownNonAppPackages = nonApps,
            knownValidForegroundPackages = validPkgs,
            knownValidForegroundApps = validApps,
        )
        assertEquals(0, focus758?.userId)
        val noOpBoth = coordBoth.onPrivilegedTopTaskObserved(
            topPackageName = dualPkg,
            topUserId = 10,
            isVisible = true,
            nowUptimeMs = 4_250L,
            ownPackageName = ownPkg,
            homePackages = homePkgs,
            observedWindows = listOf(win758.copy(isActive = true), win790.copy(isActive = false)),
        )
        assertNull(noOpBoth.correctedWorkProfileApp)
        assertEquals(0L, noOpBoth.confirmedChainId)
        assertEquals(AppProfileKey(dualPkg, 0), coordBoth.peekTrackedWindowApp(758))
        assertEquals(AppProfileKey(dualPkg, 10), coordBoth.peekTrackedWindowApp(790))
        assertEquals(0, coordBoth.state.currentForegroundUserId)

        // (f) Explicit LRU eviction at MAX_PENDING_DUAL_PROFILE_CHAINS (4)
        val coordEvict = ForegroundResolutionCoordinator()
        val extraDualPkgs = (1..5).map { "com.dual.evict$it" }
        val extraValidApps = extraDualPkgs.flatMap { listOf(AppProfileKey(it, 0), AppProfileKey(it, 10)) }.toSet()
        val extraValidPkgs = extraDualPkgs.toSet() + homePkg
        val extraResolver: (String) -> Int? = { if (it in extraDualPkgs) 10 else null }
        val epochs = extraDualPkgs.mapIndexed { idx, pkg ->
            val win = ObservedWindow(800 + idx, WindowKind.APPLICATION, pixel9Portrait, isActive = true)
            coordEvict.onWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                800 + idx,
                pkg,
                listOf(win),
                nonApps,
                ownPkg,
                extraValidPkgs,
                homePkgs,
                nowUptimeMs = 5_000L + idx * 10L,
                eventClassName = "$pkg.Main",
                knownValidForegroundApps = extraValidApps,
                dualSecondaryProfileUserIdResolver = extraResolver,
                wallClockEpochMs = 80_000L + idx * 10L,
            ).dualProfileEpoch
        }
        assertFalse(coordEvict.isDualProfileEpochActive(epochs[0]))
        for (i in 1..4) {
            assertTrue(coordEvict.isDualProfileEpochActive(epochs[i]))
        }
    }
}
