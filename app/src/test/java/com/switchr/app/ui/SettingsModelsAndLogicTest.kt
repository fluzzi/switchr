package com.switchr.app.ui

import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.mru.LaunchableAppInfo
import com.switchr.app.mru.MruRuntimeSnapshot
import com.switchr.app.mru.PinnedAppsConfig
import com.switchr.app.mru.PinnedItemSpec
import com.switchr.app.mru.UsageStatsPermissionState
import com.switchr.app.privileged.AppLaunchTransitionMode
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.render.EdgeDiagonalAction
import com.switchr.app.render.SlideVerticalAction
import com.switchr.app.render.SlideVisualPreset
import com.switchr.app.render.SwitcherConfig
import com.switchr.app.trigger.BackCoexistenceMode
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.EdgeTriggerConfig
import com.switchr.app.trigger.EdgeTriggerPersistedState
import com.switchr.app.trigger.EdgeTriggerPersistenceSnapshot
import com.switchr.app.trigger.ImeBehavior
import com.switchr.app.trigger.OrientationTriggerProfile
import com.switchr.app.trigger.PinnedSetBinding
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

    @Test
    fun draftCommitControllerHandlesSameFrameTapCommitFailureRollbackAndNewerGenerationInterleaving() {
        val controller = DraftCommitController(initialAuthoritative = 1.0f)
        assertNull(controller.beginCommit())

        // Counterexample A: same-frame Slider tap + onValueChangeFinished without recomposition
        val staleCaptured = controller.effectiveValue
        assertEquals(1.0f, staleCaptured, 0.0001f)
        controller.beginOrUpdateDraft { 0.55f }
        val token = controller.beginCommit()
        assertNotNull(token)
        assertEquals(0.55f, token!!.value, 0.0001f)
        assertTrue(controller.hasInFlightCommit)
        assertTrue(controller.hasActiveDraft)
        assertEquals(0.55f, controller.effectiveValue, 0.0001f)

        assertEquals(0.55f, controller.finishCommit(token, committed = true), 0.0001f)
        assertEquals(0.55f, controller.authoritativeValue, 0.0001f)
        assertFalse(controller.hasActiveDraft)
        assertFalse(controller.hasInFlightCommit)

        // Counterexample B: persistence write failure rolls back to last committed value
        controller.beginOrUpdateDraft { 0.42f }
        val failToken = controller.beginCommit()!!
        assertEquals(0.55f, controller.finishCommit(failToken, committed = false), 0.0001f)
        assertEquals(0.55f, controller.authoritativeValue, 0.0001f)
        assertFalse(controller.hasActiveDraft)
        assertFalse(controller.hasInFlightCommit)

        // Counterexample C: older in-flight commit completes while user already started a newer draft
        controller.beginOrUpdateDraft { 0.70f }
        val olderToken = controller.beginCommit()!!
        controller.beginOrUpdateDraft { 0.88f }
        assertEquals(0.88f, controller.finishCommit(olderToken, committed = true), 0.0001f)
        assertEquals(0.88f, controller.effectiveValue, 0.0001f)
        assertTrue(controller.hasActiveDraft)
        assertFalse(controller.hasInFlightCommit)

        // Cancelling the newer draft falls back to 0.70f (real persisted state), not stale 0.55f
        assertEquals(0.70f, controller.cancelDraft(), 0.0001f)
        assertEquals(0.70f, controller.authoritativeValue, 0.0001f)
        assertFalse(controller.hasActiveDraft)

        // Failing a newer commit after an older out-of-order commit also falls back to 0.70f
        controller.beginOrUpdateDraft { 0.75f }
        val token75 = controller.beginCommit()!!
        controller.beginOrUpdateDraft { 0.91f }
        assertEquals(0.91f, controller.finishCommit(token75, committed = true), 0.0001f)
        val failToken91 = controller.beginCommit()!!
        assertEquals(0.75f, controller.finishCommit(failToken91, committed = false), 0.0001f)
        assertFalse(controller.hasActiveDraft)

        // Authoritative emission matching in-flight draft clears draft with zero snap-back
        controller.beginOrUpdateDraft { 0.65f }
        val token65 = controller.beginCommit()!!
        assertEquals(0.65f, controller.onAuthoritativeUpdated(0.65f), 0.0001f)
        assertFalse(controller.hasActiveDraft)
        assertFalse(controller.hasInFlightCommit)
        assertEquals(0.65f, controller.finishCommit(token65, committed = true), 0.0001f)
    }

    @Test
    fun draftCommitControllerPreservesConcurrentMruExclusionsAndPinnedBindingAcrossFinishCommit() {
        val initialConfig = EdgeTriggerConfig()
        assertEquals(0.22f, initialConfig.portraitProfile.topOffsetFraction, 0.0001f)
        assertTrue(initialConfig.appExclusions.isEmpty())
        assertEquals(PinnedSetBinding.SHARED, initialConfig.leftEdge.pinnedSetBinding)

        val controller = DraftCommitController(
            initialAuthoritative = initialConfig,
            mergeCommittedOntoAuthoritative = { committedDraft, currentAuth ->
                EdgeTriggerPersistedState.fromConfig(
                    config = committedDraft,
                    onboardingCompleted = false,
                ).applyToConfig(currentAuth)
            },
        )

        controller.beginOrUpdateDraft { cfg ->
            cfg.copy(portraitProfile = cfg.portraitProfile.copy(topOffsetFraction = 0.62f))
        }
        val token = controller.beginCommit()!!
        assertEquals(0L, token.baseAuthoritativeEpoch)

        // Concurrent MRU update arrives while trigger drag commit is still in flight
        val mruUpdatedAuth = initialConfig.copy(
            leftEdge = initialConfig.leftEdge.copy(pinnedSetBinding = PinnedSetBinding.PER_EDGE),
            rightEdge = initialConfig.rightEdge.copy(pinnedSetBinding = PinnedSetBinding.PER_EDGE),
            appExclusions = mapOf("com.google.android.gm" to EdgeExclusionMode.RIGHT_ONLY),
        )
        val rebased = controller.onAuthoritativeUpdated(mruUpdatedAuth)
        assertEquals(0.62f, rebased.portraitProfile.topOffsetFraction, 0.0001f)
        assertEquals(PinnedSetBinding.PER_EDGE, rebased.leftEdge.pinnedSetBinding)
        assertEquals(PinnedSetBinding.PER_EDGE, rebased.rightEdge.pinnedSetBinding)
        assertEquals(mapOf("com.google.android.gm" to EdgeExclusionMode.RIGHT_ONLY), rebased.appExclusions)

        // Finish commit without another onAuthoritativeUpdated: both trigger and MRU fields survive
        val finished = controller.finishCommit(token, committed = true)
        assertEquals(0.62f, finished.portraitProfile.topOffsetFraction, 0.0001f)
        assertEquals(PinnedSetBinding.PER_EDGE, finished.leftEdge.pinnedSetBinding)
        assertEquals(PinnedSetBinding.PER_EDGE, finished.rightEdge.pinnedSetBinding)
        assertEquals(mapOf("com.google.android.gm" to EdgeExclusionMode.RIGHT_ONLY), finished.appExclusions)
        assertEquals(finished, controller.authoritativeValue)

        // Interleaving: commit 0.48f in flight + concurrent MRU exclusion + second drag 0.80f cancelled
        controller.beginOrUpdateDraft { cfg ->
            cfg.copy(portraitProfile = cfg.portraitProfile.copy(topOffsetFraction = 0.48f))
        }
        val token48 = controller.beginCommit()!!
        val secondMruExclusions = mapOf(
            "com.google.android.gm" to EdgeExclusionMode.RIGHT_ONLY,
            "com.slack" to EdgeExclusionMode.LEFT_ONLY,
        )
        controller.onAuthoritativeUpdated(
            finished.copy(appExclusions = secondMruExclusions),
        )
        controller.beginOrUpdateDraft { cfg ->
            cfg.copy(portraitProfile = cfg.portraitProfile.copy(topOffsetFraction = 0.80f))
        }
        val afterFirstCommit = controller.finishCommit(token48, committed = true)
        assertEquals(0.80f, afterFirstCommit.portraitProfile.topOffsetFraction, 0.0001f)
        assertEquals(secondMruExclusions, afterFirstCommit.appExclusions)

        val afterSecondCancel = controller.cancelDraft()
        assertEquals(0.48f, afterSecondCancel.portraitProfile.topOffsetFraction, 0.0001f)
        assertEquals(secondMruExclusions, afterSecondCancel.appExclusions)
        assertEquals(PinnedSetBinding.PER_EDGE, afterSecondCancel.leftEdge.pinnedSetBinding)
        assertEquals(PinnedSetBinding.PER_EDGE, afterSecondCancel.rightEdge.pinnedSetBinding)
    }

    @Test
    fun switcherLivePreviewModelPreservesPrimaryMruTargetAcross20ItemsInAllOrderingModes() {
        val items = buildList {
            add(SwitcherItemModel(packageName = "com.pin0", label = "Pin 0", isPinned = true))
            add(SwitcherItemModel(packageName = "com.pin1", label = "Pin 1", isPinned = true))
            for (i in 0 until 20) {
                add(SwitcherItemModel(packageName = "com.mru$i", label = "MRU $i", isPinned = false))
            }
        }
        val snapshot20 = MruRuntimeSnapshot(
            pinnedApps = PinnedAppsConfig(
                sharedPinned = listOf(PinnedItemSpec("com.pin0"), PinnedItemSpec("com.pin1")),
            ),
            leftSwitcherItems = items,
        )

        val cases = listOf(
            Triple(true, false, listOf("com.mru18", "com.mru19", "com.mru0", "com.mru1", "com.mru2") to 2),
            Triple(true, true, listOf("com.mru2", "com.mru1", "com.mru0", "com.mru19", "com.mru18") to 2),
            Triple(false, true, listOf("com.mru4", "com.mru3", "com.mru2", "com.mru1", "com.mru0") to 4),
            Triple(false, false, listOf("com.mru0", "com.mru1", "com.mru2", "com.mru3", "com.mru4") to 0),
        )

        for ((thumbAnchored, bottomUp, expected) in cases) {
            val (expectedWindow, expectedHighlightIdx) = expected
            val preview = SwitcherLivePreviewModel.build(
                config = SwitcherConfig(
                    thumbAnchorEnabled = thumbAnchored,
                    bottomUpOrder = bottomUp,
                ),
                capability = PrivilegedCapabilityState.StandardOnly,
                mruSnapshot = snapshot20,
            )
            assertEquals("com.mru0", preview.activeSlidePreviewItem?.packageName)
            assertEquals(
                SwitcherLivePreviewModel.MAX_PREVIEW_MRU_WINDOW,
                preview.visibleSlidebarMruWindow.size,
            )
            assertTrue(preview.highlightedVisibleMruIndex in preview.visibleSlidebarMruWindow.indices)
            assertEquals(expectedHighlightIdx, preview.highlightedVisibleMruIndex)
            assertEquals(
                "com.mru0",
                preview.visibleSlidebarMruWindow[preview.highlightedVisibleMruIndex].packageName,
            )
            assertEquals(
                expectedWindow,
                preview.visibleSlidebarMruWindow.map { it.packageName },
            )
        }

        // Edge case: 0 MRU items, only 1 pinned item
        val pinnedOnlySnapshot = MruRuntimeSnapshot(
            pinnedApps = PinnedAppsConfig(sharedPinned = listOf(PinnedItemSpec("com.pin0"))),
            leftSwitcherItems = listOf(
                SwitcherItemModel(packageName = "com.pin0", label = "Pin 0", isPinned = true),
            ),
        )
        val pinnedOnlyPreview = SwitcherLivePreviewModel.build(
            config = SwitcherConfig(),
            capability = PrivilegedCapabilityState.StandardOnly,
            mruSnapshot = pinnedOnlySnapshot,
        )
        assertEquals("com.pin0", pinnedOnlyPreview.activeSlidePreviewItem?.packageName)
        assertTrue(pinnedOnlyPreview.visibleSlidebarMruWindow.isEmpty())
        assertEquals(-1, pinnedOnlyPreview.highlightedVisibleMruIndex)
    }

    @Test
    fun switcherLivePreviewAndOnboardingStep4PropagateScaleFactorsAndShizukuReadiness() {
        val customCfg = SwitcherConfig(
            slideCardScale = 1.32f,
            slideIconScale = 1.24f,
            slideTextScale = 0.88f,
            slidebarWidthScale = 1.28f,
            slidebarMaxHeightFraction = 0.90f,
            slidebarItemScale = 1.18f,
            slidebarTextScale = 1.22f,
            swipeUpThresholdDp = 128f,
            appLaunchTransitionMode = AppLaunchTransitionMode.INSTANT_NONE,
        )
        val preview = SwitcherLivePreviewModel.build(
            config = customCfg,
            capability = PrivilegedCapabilityState.ShizukuReady,
            mruSnapshot = MruRuntimeSnapshot(),
        )
        assertEquals(1.32f, preview.slideCardScale, 0.0001f)
        assertEquals(1.24f, preview.slideIconScale, 0.0001f)
        assertEquals(0.88f, preview.slideTextScale, 0.0001f)
        assertEquals(1.28f, preview.slidebarWidthScale, 0.0001f)
        assertEquals(0.90f, preview.slidebarMaxHeightFraction, 0.0001f)
        assertEquals(1.18f, preview.slidebarItemScale, 0.0001f)
        assertEquals(1.22f, preview.slidebarTextScale, 0.0001f)
        assertEquals(128f, preview.swipeUpThresholdDp, 0.0001f)
        assertEquals(AppLaunchTransitionMode.INSTANT_NONE, preview.appLaunchTransitionMode)
        assertTrue(preview.closeActionSupported)

        assertFalse(
            OnboardingUiStateResolver.isStepSatisfied(
                step = OnboardingStep.SHIZUKU_OPTIONAL,
                isServiceConnected = true,
                usageStatsPermission = UsageStatsPermissionState.GRANTED,
                privilegedCapability = PrivilegedCapabilityState.StandardOnly,
            ),
        )
        assertFalse(
            OnboardingUiStateResolver.isStepSatisfied(
                step = OnboardingStep.SHIZUKU_OPTIONAL,
                isServiceConnected = true,
                usageStatsPermission = UsageStatsPermissionState.GRANTED,
                privilegedCapability = PrivilegedCapabilityState.Degraded("binder_dead"),
            ),
        )
        assertTrue(
            OnboardingUiStateResolver.isStepSatisfied(
                step = OnboardingStep.SHIZUKU_OPTIONAL,
                isServiceConnected = false,
                usageStatsPermission = UsageStatsPermissionState.DENIED,
                privilegedCapability = PrivilegedCapabilityState.ShizukuReady,
            ),
        )
    }

    @Test
    fun appsCatalogFilterAndPreviewPropagateWorkProfileStorageKeysAndSwipeDownThreshold() {
        val slack0 = LaunchableAppInfo(packageName = "com.slack", label = "Slack", userId = 0, isWorkProfile = false)
        val slack10 = LaunchableAppInfo(packageName = "com.slack", label = "Slack", userId = 10, isWorkProfile = true)

        val rows = AppsCatalogFilter.buildExclusionAndBlacklistRows(
            launchableApps = listOf(slack0, slack10),
            blacklistedPackages = setOf("com.slack@10", "com.deleted@10"),
            edgeExclusions = mapOf("com.slack" to EdgeExclusionMode.LEFT_ONLY),
        )
        assertEquals(3, rows.size)
        val personalRow = rows.first { it.packageName == "com.slack" && it.userId == 0 }
        val workRow = rows.first { it.packageName == "com.slack" && it.userId == 10 }
        val orphanWorkRow = rows.first { it.packageName == "com.deleted" }

        assertFalse(personalRow.isWorkProfile)
        assertFalse(personalRow.isBlacklisted)
        assertEquals(EdgeExclusionMode.LEFT_ONLY, personalRow.edgeExclusion)
        assertEquals("com.slack", personalRow.storageKey)

        assertTrue(workRow.isWorkProfile)
        assertTrue(workRow.isBlacklisted)
        assertEquals(EdgeExclusionMode.NONE, workRow.edgeExclusion)
        assertEquals("com.slack@10", workRow.storageKey)

        assertFalse(orphanWorkRow.isInstalled)
        assertTrue(orphanWorkRow.isWorkProfile)
        assertTrue(orphanWorkRow.isBlacklisted)
        assertEquals(10, orphanWorkRow.userId)

        val customDownCfg = SwitcherConfig(
            swipeDownThresholdDp = 188f,
            diagonalDownAction = EdgeDiagonalAction.NONE,
            diagonalMinAngleDeg = 48f,
            diagonalBackCommitDistanceDp = 66f,
            diagonalGestureApplyOnSlidebarEdge = true,
            slidebarOpenDirectlyExpanded = true,
        )
        val preview = SwitcherLivePreviewModel.build(
            config = customDownCfg,
            capability = PrivilegedCapabilityState.StandardOnly,
            mruSnapshot = MruRuntimeSnapshot(),
        )
        assertEquals(188f, preview.swipeDownThresholdDp, 0.0001f)
        assertEquals(EdgeDiagonalAction.NONE, preview.diagonalDownAction)
        assertEquals(48f, preview.diagonalMinAngleDeg, 0.0001f)
        assertEquals(66f, preview.diagonalBackCommitDistanceDp, 0.0001f)
        assertTrue(preview.diagonalGestureApplyOnSlidebarEdge)
        assertTrue(preview.slidebarOpenDirectlyExpanded)

        val defaultPreview = SwitcherLivePreviewModel.build(
            config = SwitcherConfig(),
            capability = PrivilegedCapabilityState.StandardOnly,
            mruSnapshot = MruRuntimeSnapshot(),
        )
        assertEquals(EdgeDiagonalAction.BACK, defaultPreview.diagonalDownAction)
        assertEquals(36f, defaultPreview.diagonalMinAngleDeg, 0.0001f)
        assertEquals(48f, defaultPreview.diagonalBackCommitDistanceDp, 0.0001f)
        assertFalse(defaultPreview.diagonalGestureApplyOnSlidebarEdge)
        assertFalse(defaultPreview.slidebarOpenDirectlyExpanded)

        val draftController = DraftCommitController(SwitcherConfig())
        val drafted = draftController.beginOrUpdateDraft {
            it.copy(
                diagonalMinAngleDeg = 45f,
                diagonalBackCommitDistanceDp = 60f,
                slidebarOpenDirectlyExpanded = true,
            )
        }
        assertEquals(45f, drafted.diagonalMinAngleDeg, 0.0001f)
        val token = draftController.beginCommit()!!
        val committed = draftController.finishCommit(token, committed = true)
        assertEquals(45f, committed.diagonalMinAngleDeg, 0.0001f)
        assertEquals(60f, committed.diagonalBackCommitDistanceDp, 0.0001f)
        assertTrue(committed.slidebarOpenDirectlyExpanded)
    }

    @Test
    fun notificationListenerPermissionCheckerEnforcesExactMatchingAgainstPrefixSpoofing() {
        val ownPkg = "com.switchr.app"
        val svcClass = "com.switchr.app.service.SwitchrNotificationListenerService"

        assertTrue(
            NotificationListenerPermissionChecker.isServiceEnabled(
                enabledListenersFlat = "com.other/Svc:$ownPkg/$svcClass",
                ownPackageName = ownPkg,
                serviceClassName = svcClass,
            ),
        )
        assertTrue(
            NotificationListenerPermissionChecker.isServiceEnabled(
                enabledListenersFlat = " $ownPkg/.service.SwitchrNotificationListenerService : com.other/A",
                ownPackageName = ownPkg,
                serviceClassName = svcClass,
            ),
        )

        // Counterexamples: spoofing similar package prefixes or class suffixes must fail closed
        assertFalse(
            NotificationListenerPermissionChecker.isServiceEnabled(
                enabledListenersFlat = "com.switchr.app.evil/$svcClass",
                ownPackageName = ownPkg,
                serviceClassName = svcClass,
            ),
        )
        assertFalse(
            NotificationListenerPermissionChecker.isServiceEnabled(
                enabledListenersFlat = "$ownPkg/${svcClass}Fake",
                ownPackageName = ownPkg,
                serviceClassName = svcClass,
            ),
        )
        assertFalse(NotificationListenerPermissionChecker.isServiceEnabled(null, ownPkg, svcClass))
        assertFalse(NotificationListenerPermissionChecker.isServiceEnabled("", ownPkg, svcClass))
        assertFalse(NotificationListenerPermissionChecker.isServiceEnabled("$ownPkg/$svcClass", "", svcClass))
    }

    @Test
    fun rankQuickSearchResultsPrioritizesMatchTiersMruAndWorkProfilesWithinLimit() {
        val ownPkgCatalog = (1..30).map { i ->
            LaunchableAppInfo(
                packageName = "com.batch.app$i",
                activityName = "com.batch.app$i.Main",
                label = "App $i",
                userId = 0,
            )
        }
        val slack0 = LaunchableAppInfo("com.slack", "com.slack.Main", "Slack", userId = 0, isWorkProfile = false)
        val slack10 = LaunchableAppInfo("com.slack", "com.slack.Main", "Slack", userId = 10, isWorkProfile = true)
        val wordSlack = LaunchableAppInfo("com.notes.app", "com.notes.Main", "My Slack Notes", userId = 0)
        val substringApp = LaunchableAppInfo("com.sub", "com.sub.Main", "Unislackish", userId = 0)
        val pkgMatch = LaunchableAppInfo("org.slack.bridge", "org.slack.Main", "Workspace Bridge", userId = 0)

        val catalog = listOf(pkgMatch, substringApp, wordSlack, slack10, slack0) + ownPkgCatalog

        // Empty query puts MRU keys first (keeping u10 separate from u0) and respects default limit 24
        val emptyQueryRanked = AppsCatalogFilter.rankQuickSearchResults(
            catalog = catalog,
            mruKeys = listOf(slack10.profileKey, pkgMatch.profileKey),
            query = "   ",
        )
        assertEquals(24, emptyQueryRanked.size)
        assertEquals(slack10.profileKey, emptyQueryRanked[0].profileKey)
        assertEquals(pkgMatch.profileKey, emptyQueryRanked[1].profileKey)

        // Query "slack" ranks: Tier 0 startsWith (slack0 vs slack10 by userId/MRU) -> Tier 1 word -> Tier 2 substring -> Tier 3 pkg
        val queried = AppsCatalogFilter.rankQuickSearchResults(
            catalog = catalog,
            mruKeys = listOf(slack0.profileKey),
            query = "  SlAcK ",
            limit = 10,
        )
        assertEquals(
            listOf(
                slack0.profileKey,
                slack10.profileKey,
                wordSlack.profileKey,
                substringApp.profileKey,
                pkgMatch.profileKey,
            ),
            queried.map { it.profileKey },
        )
    }
}
