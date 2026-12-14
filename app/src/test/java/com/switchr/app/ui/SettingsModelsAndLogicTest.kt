package com.switchr.app.ui

import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.mru.LaunchableAppInfo
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.PinnedAppsConfig
import com.switchr.app.mru.PinnedItemSpec
import com.switchr.app.mru.UsageStatsPermissionState
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.render.SlideVerticalAction
import com.switchr.app.render.SlideVisualPreset
import com.switchr.app.render.SwitcherConfig
import com.switchr.app.trigger.BackCoexistenceMode
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.EdgeTriggerConfig
import com.switchr.app.trigger.EdgeTriggerPersistenceSnapshot
import com.switchr.app.trigger.ImeBehavior
import com.switchr.app.trigger.OrientationTriggerProfile
import com.switchr.app.trigger.PinnedSetSlot
import com.switchr.app.trigger.ScreenOrientation
import com.switchr.app.trigger.StripSuppressionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsModelsAndLogicTest {

    @Test
    fun onboardingResolverLivenessHandlesUnhydratedDegradedAndManualReopen() {
        // 1. Before DataStore hydration -> blocked to prevent 1-frame flash
        val unhydrated = EdgeTriggerPersistenceSnapshot(
            isHydrated = false,
            isPersistenceDegraded = false,
            onboardingCompleted = false,
        )
        assertFalse(OnboardingUiStateResolver.shouldShowOnboarding(unhydrated, false, false))

        // 2. Hydration completes with onboardingCompleted = false -> wakes up
        val hydratedPending = unhydrated.copy(isHydrated = true, onboardingCompleted = false)
        assertTrue(OnboardingUiStateResolver.shouldShowOnboarding(hydratedPending, false, false))

        // 3. Session dismiss hides until explicit reopen
        assertFalse(OnboardingUiStateResolver.shouldShowOnboarding(hydratedPending, true, false))

        // 4. Completion hides permanently unless manually opened
        val completed = hydratedPending.copy(onboardingCompleted = true)
        assertFalse(OnboardingUiStateResolver.shouldShowOnboarding(completed, false, false))
        assertTrue(OnboardingUiStateResolver.shouldShowOnboarding(completed, true, true))

        // 5. Counterexample: initial DataStore read failure -> wakes up despite !isHydrated
        val degraded = EdgeTriggerPersistenceSnapshot(
            isHydrated = false,
            isPersistenceDegraded = true,
            onboardingCompleted = false,
        )
        assertTrue(OnboardingUiStateResolver.shouldShowOnboarding(degraded, false, false))
        assertFalse(OnboardingUiStateResolver.shouldShowOnboarding(degraded, true, false))

        // 6. Step satisfaction matrix
        assertFalse(
            OnboardingUiStateResolver.isStepSatisfied(
                OnboardingStep.RESTRICTED_SETTINGS,
                isServiceConnected = false,
                usageStatsPermission = UsageStatsPermissionState.DENIED,
                privilegedCapability = PrivilegedCapabilityState.StandardOnly,
            ),
        )
        assertTrue(
            OnboardingUiStateResolver.isStepSatisfied(
                OnboardingStep.RESTRICTED_SETTINGS,
                isServiceConnected = false,
                usageStatsPermission = UsageStatsPermissionState.GRANTED,
                privilegedCapability = PrivilegedCapabilityState.StandardOnly,
            ),
        )
        assertTrue(
            OnboardingUiStateResolver.isStepSatisfied(
                OnboardingStep.ACCESSIBILITY_SERVICE,
                isServiceConnected = true,
                usageStatsPermission = UsageStatsPermissionState.DENIED,
                privilegedCapability = PrivilegedCapabilityState.StandardOnly,
            ),
        )
        assertTrue(
            OnboardingUiStateResolver.isStepSatisfied(
                OnboardingStep.USAGE_ACCESS,
                isServiceConnected = false,
                usageStatsPermission = UsageStatsPermissionState.GRANTED,
                privilegedCapability = PrivilegedCapabilityState.StandardOnly,
            ),
        )
        assertFalse(
            OnboardingUiStateResolver.isStepSatisfied(
                OnboardingStep.SHIZUKU_OPTIONAL,
                isServiceConnected = true,
                usageStatsPermission = UsageStatsPermissionState.GRANTED,
                privilegedCapability = PrivilegedCapabilityState.Degraded("dead_binder"),
            ),
        )
        assertTrue(
            OnboardingUiStateResolver.isStepSatisfied(
                OnboardingStep.SHIZUKU_OPTIONAL,
                isServiceConnected = true,
                usageStatsPermission = UsageStatsPermissionState.GRANTED,
                privilegedCapability = PrivilegedCapabilityState.ShizukuReady,
            ),
        )
    }

    @Test
    fun triggerEditorDragMathClampsSafelyAndMatchesGeometryEvaluation() {
        assertEquals(4, TriggerEditorDragMath.EXTENDED_PRESETS.size)
        assertEquals(1f / 3f, TriggerEditorDragMath.EXTENDED_PRESETS[0], 0.0001f)
        assertEquals(0.5f, TriggerEditorDragMath.EXTENDED_PRESETS[1], 0.0001f)
        assertEquals(2f / 3f, TriggerEditorDragMath.EXTENDED_PRESETS[2], 0.0001f)
        assertEquals(1.0f, TriggerEditorDragMath.EXTENDED_PRESETS[3], 0.0001f)

        // Normal drag down & up clamping
        val movedDown = TriggerEditorDragMath.computeDraggedTopOffsetFraction(
            startTopOffsetFraction = 0.20f,
            deltaYPx = 100f,
            previewScreenHeightPx = 400f,
        )
        assertEquals(0.45f, movedDown, 0.001f)

        assertEquals(
            OrientationTriggerProfile.MAX_TOP_OFFSET_FRACTION,
            TriggerEditorDragMath.computeDraggedTopOffsetFraction(0.5f, 1000f, 400f),
            0.0001f,
        )
        assertEquals(
            0f,
            TriggerEditorDragMath.computeDraggedTopOffsetFraction(0.2f, -500f, 400f),
            0.0001f,
        )

        // Standard and Extended resize math
        assertEquals(
            OrientationTriggerProfile.MAX_STANDARD_HEIGHT_DP,
            TriggerEditorDragMath.computeResizedStandardHeightDp(150, 400f, 400f),
        )
        assertEquals(
            OrientationTriggerProfile.MIN_STANDARD_HEIGHT_DP,
            TriggerEditorDragMath.computeResizedStandardHeightDp(100, -400f, 400f),
        )
        assertEquals(
            0.75f,
            TriggerEditorDragMath.computeResizedExtendedHeightFraction(0.50f, 100f, 400f),
            0.001f,
        )

        // Counterexamples: 0, negative, NaN preview dimensions / deltas
        assertEquals(0.25f, TriggerEditorDragMath.computeDraggedTopOffsetFraction(0.25f, 50f, 0f), 0.0001f)
        assertEquals(0.25f, TriggerEditorDragMath.computeDraggedTopOffsetFraction(0.25f, 50f, -100f), 0.0001f)
        assertEquals(0.25f, TriggerEditorDragMath.computeDraggedTopOffsetFraction(0.25f, Float.NaN, 400f), 0.0001f)
        assertEquals(0f, TriggerEditorDragMath.computeDraggedTopOffsetFraction(Float.NaN, 50f, 400f), 0.0001f)
        assertEquals(120, TriggerEditorDragMath.computeResizedStandardHeightDp(120, Float.NaN, 400f))
        assertEquals(120, TriggerEditorDragMath.computeResizedStandardHeightDp(120, 50f, 0f))
        assertEquals(0.5f, TriggerEditorDragMath.computeResizedExtendedHeightFraction(0.5f, Float.POSITIVE_INFINITY, 400f), 0.0001f)

        // IME simulation evaluates shift-up and hide identically to EdgeTriggerGeometryCalculator
        val shiftConfig = EdgeTriggerConfig(
            portraitProfile = OrientationTriggerProfile(topOffsetFraction = 0.65f, standardHeightDp = 200),
            imeBehavior = ImeBehavior.TRIM_ABOVE_IME,
            imeBackGapDp = 100,
        )
        val (imeEnv, imeEval) = TriggerEditorDragMath.evaluatePreview(
            config = shiftConfig,
            orientation = ScreenOrientation.PORTRAIT,
            simulateIme = true,
        )
        assertNotNull(imeEnv.imeBounds)
        assertTrue(imeEval.leftStrip.isVisible)
        assertTrue(imeEval.leftStrip.isShiftedByIme)

        val (_, hiddenEval) = TriggerEditorDragMath.evaluatePreview(
            config = shiftConfig.copy(imeBehavior = ImeBehavior.HIDE),
            orientation = ScreenOrientation.PORTRAIT,
            simulateIme = true,
        )
        assertFalse(hiddenEval.leftStrip.isVisible)
        assertEquals(StripSuppressionReason.IME_HIDDEN, hiddenEval.leftStrip.suppressionReason)

        val (_, extEval) = TriggerEditorDragMath.evaluatePreview(
            config = shiftConfig.copy(coexistenceMode = BackCoexistenceMode.EXTENDED_ABOVE_200DP),
            orientation = ScreenOrientation.PORTRAIT,
            simulateIme = false,
        )
        assertTrue(extEval.leftStrip.delegatedBackZones.isNotEmpty())
    }

    @Test
    fun pinnedReorderControllerHandlesDragReorderExtremeDeltasAndMidDragRemoval() {
        val controller = PinnedReorderController()
        val a = PinnedItemSpec("com.a")
        val b = PinnedItemSpec("com.b", secondaryPackageName = "com.b2")
        val c = PinnedItemSpec("com.c")
        val initial = listOf(a, b, c)

        // Counterexample: empty list or invalid index cannot start drag
        assertEquals(emptyList<PinnedItemSpec>(), controller.beginDrag(PinnedSetSlot.SHARED, emptyList(), 0))
        assertFalse(controller.isDragging)
        assertEquals(initial, controller.beginDrag(PinnedSetSlot.SHARED, initial, 99))
        assertFalse(controller.isDragging)
        assertNull(controller.finishDrag())

        // Drag 'c' up by 2 rows -> [c, a, b] preserving AppPair 'b'
        controller.beginDrag(PinnedSetSlot.LEFT, initial, 2)
        assertTrue(controller.isDragging)
        val step1 = controller.moveDragBy(deltaYPx = -120f, rowHeightPx = 60f)
        assertEquals(listOf(c, a, b), step1)
        assertEquals(0, controller.draggedIndex)

        // Counterexample: extreme negative/positive deltas + NaN + 0 rowHeight clamp cleanly without OOB
        controller.moveDragBy(deltaYPx = -5000f, rowHeightPx = 60f)
        assertEquals(0, controller.draggedIndex)
        controller.moveDragBy(deltaYPx = Float.NaN, rowHeightPx = 60f)
        controller.moveDragBy(deltaYPx = 60f, rowHeightPx = 0f)
        controller.moveDragBy(deltaYPx = 5000f, rowHeightPx = 60f)
        assertEquals(2, controller.draggedIndex)
        assertEquals(listOf(a, b, c), controller.workingItems)

        val finished = controller.finishDrag()
        assertEquals(PinnedSetSlot.LEFT to listOf(a, b, c), finished)
        assertFalse(controller.isDragging)

        // Counterexample: concurrent uninstall shrinks authoritative list mid-drag
        controller.beginDrag(PinnedSetSlot.RIGHT, initial, 1)
        val afterUninstall = controller.reconcileExternalItems(listOf(a, c))
        assertEquals(listOf(a, c), afterUninstall)
        assertFalse(controller.isDragging)
        assertNull(controller.finishDrag())
    }

    @Test
    fun appsCatalogFilterMatchesQueryAndRetainsOrphanExclusionsAndBlacklist() {
        val chrome = LaunchableAppInfo("com.android.chrome", "com.android.chrome.Main", "Chrome")
        val slack = LaunchableAppInfo("com.slack", "com.slack.Home", "Slack")
        val apps = listOf(chrome, slack)

        assertEquals(listOf(chrome), AppsCatalogFilter.filterLaunchableApps(apps, "chr"))
        assertEquals(listOf(slack), AppsCatalogFilter.filterLaunchableApps(apps, "SLACK"))
        assertEquals(apps, AppsCatalogFilter.filterLaunchableApps(apps, "   "))

        val allRows = AppsCatalogFilter.buildExclusionAndBlacklistRows(
            launchableApps = apps,
            blacklistedPackages = setOf("com.slack", "com.uninstalled.old"),
            edgeExclusions = mapOf(
                "com.android.chrome" to EdgeExclusionMode.LEFT_ONLY,
                "com.uninstalled.drawer" to EdgeExclusionMode.RIGHT_ONLY,
            ),
            filterChip = ExclusionFilterChip.ALL,
        )
        assertEquals(4, allRows.size)
        val orphanBlacklisted = allRows.first { it.packageName == "com.uninstalled.old" }
        assertFalse(orphanBlacklisted.isInstalled)
        assertTrue(orphanBlacklisted.isBlacklisted)

        val only5A = AppsCatalogFilter.buildExclusionAndBlacklistRows(
            launchableApps = apps,
            blacklistedPackages = setOf("com.slack", "com.uninstalled.old"),
            edgeExclusions = mapOf(
                "com.android.chrome" to EdgeExclusionMode.LEFT_ONLY,
                "com.uninstalled.drawer" to EdgeExclusionMode.RIGHT_ONLY,
            ),
            filterChip = ExclusionFilterChip.WITH_EXCLUSION_5A,
        )
        assertEquals(
            setOf("com.android.chrome", "com.uninstalled.drawer"),
            only5A.map { it.packageName }.toSet(),
        )

        val onlyBlacklistedOrphanSearch = AppsCatalogFilter.buildExclusionAndBlacklistRows(
            launchableApps = apps,
            blacklistedPackages = setOf("com.slack", "com.uninstalled.old"),
            edgeExclusions = emptyMap(),
            query = "uninstalled",
            filterChip = ExclusionFilterChip.BLACKLISTED,
        )
        assertEquals(listOf("com.uninstalled.old"), onlyBlacklistedOrphanSearch.map { it.packageName })
    }

    @Test
    fun switcherLivePreviewModelReflectsAllVerticalActionsPresetsAndCapabilities() {
        val emptySnapshot = MruRuntimeSnapshot()
        for (action in SlideVerticalAction.entries) {
            val cfg = SwitcherConfig(
                slidePreset = SlideVisualPreset.FROSTED_GLASS,
                swipeUpAction = action,
                swipeDownAction = action,
                overlayOpacity = 0.72f,
                dynamicAppAccentEnabled = false,
                bottomUpOrder = false,
                slidebarHomeButtonEnabled = false,
                thumbAnchorEnabled = false,
            )
            val preview = SwitcherLivePreviewModel.build(
                config = cfg,
                capability = PrivilegedCapabilityState.StandardOnly,
                mruSnapshot = emptySnapshot,
            )
            assertEquals(action, preview.upAction)
            assertEquals(action, preview.downAction)
            assertFalse(preview.closeActionSupported)
            assertFalse(preview.slidebarHomeVisible)
            assertEquals(0.72f, preview.overlayOpacity, 0.0001f)
            assertTrue(preview.orderedSlidebarMruItems.isNotEmpty())
        }

        // Thumb-anchor rotation vs non-anchored bottom-up ordering with real items
        val mruSnapshot = MruRuntimeSnapshot(
            pinnedApps = PinnedAppsConfig(sharedPinned = listOf(PinnedItemSpec("com.pin"))),
            leftSwitcherItems = listOf(
                SwitcherItemModel(packageName = "com.pin", label = "Pin", isPinned = true),
                SwitcherItemModel(packageName = "com.mru0", label = "MRU 0", isPinned = false),
                SwitcherItemModel(packageName = "com.mru1", label = "MRU 1", isPinned = false),
                SwitcherItemModel(packageName = "com.mru2", label = "MRU 2", isPinned = false),
                SwitcherItemModel(packageName = "com.mru3", label = "MRU 3", isPinned = false),
            ),
        )
        val anchored = SwitcherLivePreviewModel.build(
            config = SwitcherConfig(thumbAnchorEnabled = true, bottomUpOrder = false),
            capability = PrivilegedCapabilityState.ShizukuReady,
            mruSnapshot = mruSnapshot,
        )
        assertTrue(anchored.closeActionSupported)
        assertEquals(listOf("com.pin"), anchored.pinnedPreviewItems.map { it.packageName })
        // midPos for size 4 is (4 - 1) / 2 = 1 -> MRU 0 sits at index 1
        assertEquals("com.mru0", anchored.orderedSlidebarMruItems[1].packageName)

        val degradedLinearBottomUp = SwitcherLivePreviewModel.build(
            config = SwitcherConfig(thumbAnchorEnabled = false, bottomUpOrder = true),
            capability = PrivilegedCapabilityState.Degraded("binder_dead"),
            mruSnapshot = mruSnapshot,
        )
        assertFalse(degradedLinearBottomUp.closeActionSupported)
        assertTrue(degradedLinearBottomUp.closeCapabilityStatus is PrivilegedCapabilityState.Degraded)
        assertEquals(
            listOf("com.mru3", "com.mru2", "com.mru1", "com.mru0"),
            degradedLinearBottomUp.orderedSlidebarMruItems.map { it.packageName },
        )
    }
}
