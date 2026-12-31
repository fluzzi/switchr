@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.switchr.app.mru

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.HostedAppIdentityResolver
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.WebApkIdentityResolver
import com.switchr.app.privileged.CloseAppResult
import com.switchr.app.privileged.LaunchAppResult
import com.switchr.app.privileged.PrivilegedCapabilityState
import com.switchr.app.privileged.PrivilegedController
import com.switchr.app.privileged.RunningTasksSnapshot
import com.switchr.app.privileged.ShizukuDiagnosticsSnapshot
import com.switchr.app.trigger.EdgeBehaviorConfig
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.EdgeTriggerConfig
import com.switchr.app.trigger.EdgeTriggerGeometryCalculator
import com.switchr.app.trigger.EdgeTriggerRuntimeHub
import com.switchr.app.trigger.ObservedWindow
import com.switchr.app.trigger.PinnedSetBinding
import com.switchr.app.trigger.PinnedSetSlot
import com.switchr.app.trigger.ScreenRect
import com.switchr.app.trigger.StripSuppressionReason
import com.switchr.app.trigger.WindowEnvironmentSnapshot
import com.switchr.app.trigger.WindowKind
import com.switchr.app.trigger.WindowSnapshotAnalyzer
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MruEngineTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private class FakeCatalog(
        var snapshot: CatalogSnapshot,
    ) : LaunchableAppCatalog {
        override fun queryLaunchableApps(): CatalogSnapshot = snapshot
    }

    private class FakeImeResolver(
        var packages: Set<String> = emptySet(),
    ) : ImePackageResolver {
        override fun queryImePackages(): Set<String> = packages
    }

    private class FakeHomeResolver(
        var packages: Set<String> = emptySet(),
        var throwOnQuery: Boolean = false,
    ) : HomePackageResolver {
        override fun queryHomePackages(): Set<String> {
            if (throwOnQuery) throw IllegalStateException("PackageManager binder error")
            return packages
        }
    }

    private class FakeUsageStatsGateway(
        var permissionState: UsageStatsPermissionState = UsageStatsPermissionState.GRANTED,
        var events: List<UsageResumeEvent> = emptyList(),
        var throwOnQuery: Boolean = false,
    ) : UsageStatsGateway {
        var queryCallCount: Int = 0
            private set

        override fun checkPermission(): UsageStatsPermissionState = permissionState

        override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> {
            queryCallCount++
            if (throwOnQuery) throw SecurityException("usage stats disabled")
            return events
        }
    }

    private class FakePersistenceStore(
        initialState: MruPersistedState = MruPersistedState(),
    ) : MruPersistenceStore {
        var state: MruPersistedState = initialState
        var readDelayMs: Long = 0L
        var readError: Exception? = null
        var writeStateError: Exception? = null
        var writeMruError: Exception? = null
        var readCount: Int = 0
            private set
        var writeStateCount: Int = 0
            private set
        var writeMruCount: Int = 0
            private set

        override suspend fun readState(): MruPersistedState {
            readCount++
            if (readDelayMs > 0L) delay(readDelayMs)
            readError?.let { throw it }
            return state
        }

        override suspend fun writeState(state: MruPersistedState) {
            writeStateCount++
            writeStateError?.let { throw it }
            this.state = state
        }

        override suspend fun writeMruEntries(entries: List<MruEntry>) {
            writeMruCount++
            writeMruError?.let { throw it }
            this.state = this.state.copy(mruEntries = entries)
        }
    }

    private fun appInfo(pkg: String, label: String = pkg.substringAfterLast('.')) =
        LaunchableAppInfo(packageName = pkg, activityName = "$pkg.MainActivity", label = label)

    private fun standardCatalog(vararg packages: String): CatalogSnapshot = CatalogSnapshot(
        appsByPackage = packages.associateWith { appInfo(it) },
        isAuthoritative = true,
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
    fun combinerFixesV5ReturnVoidBugAndValidatesPinnedSpecs() {
        val catalog = mapOf(
            "com.app.a" to appInfo("com.app.a", "AppA"),
            "com.app.b" to appInfo("com.app.b", "AppB"),
            "com.app.c" to appInfo("com.app.c", "AppC"),
            "com.rec.1" to appInfo("com.rec.1", "Rec1"),
            "com.rec.2" to appInfo("com.rec.2", "Rec2"),
            "com.rec.3" to appInfo("com.rec.3", "Rec3"),
        )
        val pinned = PinnedAppsConfig(
            sharedPinned = listOf(
                PinnedItemSpec("com.app.a"),
                PinnedItemSpec("com.app.b"),
                PinnedItemSpec("com.app.a", secondaryPackageName = "com.app.c"),
            ),
        )
        val mru = listOf(
            MruEntry("com.rec.1", lastActiveEpochMs = 5000L),
            MruEntry("com.app.b", lastActiveEpochMs = 4000L),
            MruEntry("com.rec.2", lastActiveEpochMs = 3000L),
            MruEntry("com.app.a", lastActiveEpochMs = 2000L),
            MruEntry("com.rec.3", lastActiveEpochMs = 1000L),
        )

        val combined = MruListCombiner.buildItems(
            pinnedSlot = PinnedSetSlot.SHARED,
            pinnedApps = pinned,
            mruEntries = mru,
            blacklistedPackages = emptySet(),
            catalog = catalog,
            ownPackageName = "com.switchr.app",
        )

        // Deduplicates AppB and AppA with continue (preserving Rec2 and Rec3) AND keeps AppPair(AppA+AppC)
        assertEquals(
            listOf("com.app.a", "com.app.b", "com.app.a", "com.rec.1", "com.rec.2", "com.rec.3"),
            combined.map { it.packageName },
        )
        assertTrue(combined[0].isPinned)
        assertTrue(combined[1].isPinned)
        assertTrue(combined[2].isAppPair)
        assertEquals("com.app.c", combined[2].secondaryPackageName)
        assertFalse(combined[3].isPinned)
        assertFalse(combined[4].isPinned)
        assertFalse(combined[5].isPinned)

        // Validation counterexamples on PinnedItemSpec
        assertThrowsIllegalArgument("degenerate AppPair") {
            PinnedItemSpec("com.app.a", secondaryPackageName = "com.app.a")
        }
        assertThrowsIllegalArgument("blank activityName") {
            PinnedItemSpec("com.app.a", activityName = "   ")
        }
        assertThrowsIllegalArgument("untrimmed activityName") {
            PinnedItemSpec("com.app.a", activityName = " com.app.a.Main ")
        }
        assertThrowsIllegalArgument("blank packageName") {
            PinnedItemSpec("  ")
        }
    }

    @Test
    fun idleOver12HoursPreservesHistoryClampsFutureTimestampsAndRespectsPermission() = runTest {
        val cat = FakeCatalog(standardCatalog("com.a", "com.b", "com.c", "com.d", "com.e"))
        val diskInitial = MruPersistedState(
            mruEntries = listOf(
                MruEntry("com.a", lastActiveEpochMs = 1000L),
                MruEntry("com.b", lastActiveEpochMs = 900L),
                MruEntry("com.c", lastActiveEpochMs = 800L),
                MruEntry("com.d", lastActiveEpochMs = 700L),
            ),
        )

        // 1. 14h idle with empty UsageStatsGateway -> preserves [A, B, C, D] intact
        val now14h = 14L * 60L * 60L * 1000L + 1000L
        val persistence1 = FakePersistenceStore(diskInitial)
        val gateway1 = FakeUsageStatsGateway(
            permissionState = UsageStatsPermissionState.GRANTED,
            events = emptyList(),
        )
        val engine1 = MruEngine(
            catalog = cat,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = gateway1,
            persistence = persistence1,
            clock = { now14h },
            engineScope = backgroundScope,
        )
        val snap1 = engine1.hydrate()
        assertEquals(listOf("com.a", "com.b", "com.c", "com.d"), snap1.mruHistory.map { it.packageName })
        assertEquals(0, snap1.lastBootstrapMergedCount)
        assertEquals(listOf("com.a", "com.b", "com.c", "com.d"), persistence1.state.mruEntries.map { it.packageName })
        engine1.close()

        // 2. Partial UsageStats + negative timestamp (dropped) + future timestamp (clamped to nowMs)
        var currentClock = 60_000_000L
        val persistence2 = FakePersistenceStore(diskInitial)
        val gateway2 = FakeUsageStatsGateway(
            permissionState = UsageStatsPermissionState.GRANTED,
            events = listOf(
                UsageResumeEvent("com.d", timestampEpochMs = -50L), // discarded
                UsageResumeEvent("com.c", timestampEpochMs = 52_000_000L),
                UsageResumeEvent("com.e", timestampEpochMs = currentClock + 86_400_000L), // clamped to 60_000_000L
            ),
        )
        val engine2 = MruEngine(
            catalog = cat,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = gateway2,
            persistence = persistence2,
            clock = { currentClock },
            engineScope = backgroundScope,
        )
        val snap2 = engine2.hydrate()
        assertEquals(listOf("com.e", "com.c", "com.a", "com.b", "com.d"), snap2.mruHistory.map { it.packageName })
        assertEquals(currentClock, snap2.mruHistory.first().lastActiveEpochMs)
        assertEquals(2, snap2.lastBootstrapMergedCount)

        // Subsequent real transition at nowMs + 10L overtakes clamped future event at index 0
        currentClock += 10L
        engine2.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 1,
            eventPackageName = "com.a",
            observedWindows = listOf(ObservedWindow(1, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 2400))),
        )
        assertEquals("com.a", engine2.state.value.mruHistory.first().packageName)
        assertEquals(currentClock, engine2.state.value.mruHistory.first().lastActiveEpochMs)
        engine2.close()

        // 3. DENIED permission never calls queryResumeEvents; throwing gateway degrades cleanly
        val deniedGateway = FakeUsageStatsGateway(permissionState = UsageStatsPermissionState.DENIED)
        val deniedEngine = MruEngine(
            catalog = cat,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = deniedGateway,
            persistence = FakePersistenceStore(diskInitial),
            clock = { now14h },
            engineScope = backgroundScope,
        )
        val deniedSnap = deniedEngine.hydrate()
        assertEquals(0, deniedGateway.queryCallCount)
        assertEquals(UsageStatsPermissionState.DENIED, deniedSnap.usageStatsPermission)
        assertEquals(listOf("com.a", "com.b", "com.c", "com.d"), deniedSnap.mruHistory.map { it.packageName })
        deniedEngine.close()

        val throwingGateway = FakeUsageStatsGateway(
            permissionState = UsageStatsPermissionState.GRANTED,
            throwOnQuery = true,
        )
        val throwingEngine = MruEngine(
            catalog = cat,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = throwingGateway,
            persistence = FakePersistenceStore(diskInitial),
            clock = { now14h },
            engineScope = backgroundScope,
        )
        val throwSnap = throwingEngine.hydrate()
        assertEquals(1, throwingGateway.queryCallCount)
        assertEquals(listOf("com.a", "com.b", "com.c", "com.d"), throwSnap.mruHistory.map { it.packageName })
        throwingEngine.close()
    }

    @Test
    fun nonAuthoritativeCatalogRejectsNonLaunchableUsageEventsWhilePreservingPersistedHistory() = runTest {
        val persistence = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(
                    MruEntry("com.app.a", activityName = "com.app.a.Main", lastActiveEpochMs = 1000L),
                    MruEntry("com.app.b", activityName = "com.app.b.Main", lastActiveEpochMs = 900L),
                ),
            ),
        )
        val gateway = FakeUsageStatsGateway(
            permissionState = UsageStatsPermissionState.GRANTED,
            events = listOf(
                UsageResumeEvent("com.android.permissioncontroller", timestampEpochMs = 5000L),
                UsageResumeEvent("com.google.android.gms", timestampEpochMs = 6000L),
                UsageResumeEvent("com.app.b", activityName = "com.app.b.Dialog", timestampEpochMs = 7000L),
            ),
        )
        val engine = MruEngine(
            catalog = FakeCatalog(CatalogSnapshot(emptyMap(), isAuthoritative = false)),
            imeResolver = FakeImeResolver(),
            usageStatsGateway = gateway,
            persistence = persistence,
            clock = { 10_000L },
            engineScope = backgroundScope,
        )

        val snap = engine.hydrate()
        assertEquals(listOf("com.app.b", "com.app.a"), snap.mruHistory.map { it.packageName })
        assertEquals(7000L, snap.mruHistory[0].lastActiveEpochMs)
        assertEquals("com.app.b.Main", snap.mruHistory[0].activityName)
        assertEquals(1, snap.lastBootstrapMergedCount)
        assertTrue(snap.mruHistory.none { it.packageName == "com.android.permissioncontroller" || it.packageName == "com.google.android.gms" })
        engine.close()
    }

    @Test
    fun preHydrationConfigMutationsAndConcurrentBurstPreservePersistedHistory() = runTest {
        val catalog = FakeCatalog(standardCatalog("com.app.a", "com.app.b", "com.app.c", "org.telegram.messenger"))
        val persistence = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(
                    MruEntry("com.app.a", lastActiveEpochMs = 1000L),
                    MruEntry("com.app.b", lastActiveEpochMs = 900L),
                ),
                edgeExclusions = mapOf("org.telegram.messenger" to EdgeExclusionMode.LEFT_ONLY),
            ),
        )

        // Mutate config BEFORE calling hydrate(): ensureHydratedLocked() must hydrate first under mutex
        val earlyEngine = MruEngine(
            catalog = catalog,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = persistence,
            clock = { 2000L },
            engineScope = backgroundScope,
        )
        assertEquals(MruMutationResult.Committed, earlyEngine.pinApp(PinnedSetSlot.SHARED, "com.app.c"))
        assertEquals(MruMutationResult.Committed, earlyEngine.setPackageBlacklisted("com.app.b", true))

        assertTrue(earlyEngine.state.value.isHydrated)
        assertEquals(listOf("com.app.a", "com.app.b"), earlyEngine.state.value.mruHistory.map { it.packageName })
        assertEquals(
            mapOf("org.telegram.messenger" to EdgeExclusionMode.LEFT_ONLY),
            earlyEngine.state.value.edgeExclusions,
        )
        assertEquals(listOf("com.app.a", "com.app.b"), persistence.state.mruEntries.map { it.packageName })
        assertEquals(listOf("com.app.c"), persistence.state.pinnedApps.sharedPinned.map { it.packageName })
        assertEquals(setOf("com.app.b"), persistence.state.blacklistedPackages)
        earlyEngine.close()

        // Concurrent burst of 50 coroutines mixing hydrate, recordWindowStateChanged, pinApp, and setBlacklist
        val burstPersistence = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(MruEntry("com.app.a", lastActiveEpochMs = 1000L)),
            ),
        ).apply { readDelayMs = 15L }
        val tick = AtomicLong(2000L)
        val burstEngine = MruEngine(
            catalog = catalog,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = burstPersistence,
            clock = { tick.incrementAndGet() },
            engineScope = backgroundScope,
        )
        val jobs = (0 until 50).map { idx ->
            async(Dispatchers.Default) {
                when (idx % 4) {
                    0 -> burstEngine.hydrate()
                    1 -> burstEngine.recordWindowStateChanged(
                        eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                        eventWindowId = idx,
                        eventPackageName = if (idx % 8 == 1) "com.app.b" else "com.app.c",
                    )
                    2 -> burstEngine.pinApp(PinnedSetSlot.SHARED, "com.app.c")
                    else -> burstEngine.setPackageBlacklisted("org.telegram.messenger", idx % 2 == 0)
                }
            }
        }
        jobs.awaitAll()

        assertTrue(burstEngine.state.value.isHydrated)
        assertTrue(burstPersistence.state.mruEntries.any { it.packageName == "com.app.a" })
        assertTrue(burstPersistence.state.pinnedApps.sharedPinned.any { it.packageName == "com.app.c" })
        burstEngine.close()
    }

    @Test
    fun enqueueWindowStateChangedPreservesStrictFifoOrderUnderMultiThreadedBurst() = runTest {
        val catalog = FakeCatalog(standardCatalog("com.app.a", "com.app.b", "com.app.c", "com.app.d"))

        for (fixedTimestamp in listOf(false, true)) {
            val counter = AtomicLong(1000L)
            val engineJob = SupervisorJob()
            val engineScope = CoroutineScope(engineJob + Dispatchers.Default)
            val engine = MruEngine(
                catalog = catalog,
                imeResolver = FakeImeResolver(),
                usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
                persistence = FakePersistenceStore(),
                clock = { if (fixedTimestamp) 1000L else counter.incrementAndGet() },
                engineScope = engineScope,
            )
            try {
                engine.hydrate()
                val win = listOf(ObservedWindow(1, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 2400)))
                assertTrue(engine.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, "com.app.a", observedWindows = win))
                assertTrue(engine.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, "com.app.b", observedWindows = win))
                assertTrue(engine.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, "com.app.c", observedWindows = win))
                assertTrue(engine.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, "com.app.d", observedWindows = win))

                engine.awaitEventQueueIdle()

                val snap = engine.state.value
                assertEquals(
                    "fixedTimestamp=$fixedTimestamp",
                    listOf("com.app.d", "com.app.c", "com.app.b", "com.app.a"),
                    snap.mruHistory.map { it.packageName },
                )
                assertEquals("com.app.d", snap.currentExternalForegroundPackage)
                assertEquals("com.app.c", snap.quickSwitchTarget?.packageName)
            } finally {
                engine.close()
                engineJob.cancelAndJoin()
            }
        }
    }

    @Test
    fun windowFilteringIgnoresNonAppsImesNonApplicationWindowsAndNormalizesActivity() = runTest {
        val gboard = "com.google.android.inputmethod.latin"
        val catalog = FakeCatalog(
            standardCatalog("com.app.a", "com.app.b", gboard),
        )
        val engine = MruEngine(
            ownPackageName = "com.switchr.app",
            catalog = catalog,
            imeResolver = FakeImeResolver(setOf(gboard)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(),
            clock = { 5000L },
            engineScope = backgroundScope,
        )
        engine.hydrate()

        // Valid app A with noisy dialog class name -> activity normalized from catalog
        engine.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 10,
            eventPackageName = "com.app.a",
            eventClassName = "android.app.AlertDialog",
            observedWindows = listOf(ObservedWindow(10, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 2400))),
        )
        assertEquals(listOf("com.app.a"), engine.state.value.mruHistory.map { it.packageName })
        assertEquals("com.app.a.MainActivity", engine.state.value.mruHistory.single().activityName)

        // Ignored signals: blank, null, ownPackage, SystemUI, TYPE_WINDOWS_CHANGED, dynamic IME, non-launchable, non-APPLICATION windows
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, "  ")
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, null)
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, "com.switchr.app")
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, WindowSnapshotAnalyzer.SYSTEM_UI_PACKAGE)
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOWS_CHANGED_EVENT, 1, "com.app.b")
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, -1, gboard)
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, "com.uninstalled.or.hidden")
        for (nonAppKind in listOf(WindowKind.INPUT_METHOD, WindowKind.SYSTEM, WindowKind.ACCESSIBILITY_OVERLAY, WindowKind.OTHER)) {
            engine.recordWindowStateChanged(
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 99,
                eventPackageName = "com.app.b",
                observedWindows = listOf(ObservedWindow(99, nonAppKind, ScreenRect(0, 0, 1080, 2400))),
            )
        }

        assertEquals(listOf("com.app.a"), engine.state.value.mruHistory.map { it.packageName })

        // ImePackageExtractor edge cases
        assertEquals("com.google.android.inputmethod.latin", ImePackageExtractor.extractPackageFromComponent("com.google.android.inputmethod.latin/.LatinIME"))
        assertEquals("com.pkg", ImePackageExtractor.extractPackageFromComponent("com.pkg/com.pkg.ImeService"))
        assertNull(ImePackageExtractor.extractPackageFromComponent("/.Bad"))
        assertNull(ImePackageExtractor.extractPackageFromComponent("com.bad /.Ime"))
        assertNull(ImePackageExtractor.extractPackageFromComponent("   "))
        assertNull(ImePackageExtractor.extractPackageFromComponent(null))
        engine.close()
    }

    @Test
    fun hotUninstallPrunesMruAndPinnedWhereasReplacingPreservesBoth() = runTest {
        val telegram = "org.telegram.messenger"
        val chrome = "com.android.chrome"
        val signal = "org.signal.android"
        val catalog = FakeCatalog(standardCatalog(telegram, chrome, signal))
        val persistence = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(
                    MruEntry(telegram, lastActiveEpochMs = 3000L),
                    MruEntry(chrome, lastActiveEpochMs = 2000L),
                    MruEntry(signal, lastActiveEpochMs = 1000L),
                ),
                pinnedApps = PinnedAppsConfig(
                    sharedPinned = listOf(
                        PinnedItemSpec(telegram),
                        PinnedItemSpec(chrome, secondaryPackageName = telegram),
                        PinnedItemSpec(signal),
                    ),
                    leftPinned = listOf(PinnedItemSpec(telegram)),
                    rightPinned = listOf(PinnedItemSpec(chrome), PinnedItemSpec(telegram, secondaryPackageName = signal)),
                ),
            ),
        )
        val engine = MruEngine(
            catalog = catalog,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = persistence,
            clock = { 4000L },
            engineScope = backgroundScope,
        )
        engine.hydrate()

        // replacing = true (in-place update) must preserve both mruHistory and pinnedApps
        engine.onPackagesUnavailable(listOf(telegram), replacing = true)
        assertTrue(engine.state.value.mruHistory.any { it.packageName == telegram })
        assertTrue(engine.state.value.pinnedApps.sharedPinned.any { it.referencesPackage(telegram) })

        // Real uninstall (onPackageRemoved) prunes mruHistory, pinnedApps across all slots, and DataStore
        catalog.snapshot = standardCatalog(chrome, signal)
        engine.onPackageRemoved(telegram)

        val snap = engine.state.value
        assertEquals(listOf(chrome, signal), snap.mruHistory.map { it.packageName })
        assertEquals(listOf(PinnedItemSpec(signal)), snap.pinnedApps.sharedPinned)
        assertTrue(snap.pinnedApps.leftPinned.isEmpty())
        assertEquals(listOf(PinnedItemSpec(chrome)), snap.pinnedApps.rightPinned)
        assertTrue(snap.leftSwitcherItems.none { it.packageName == telegram || it.secondaryPackageName == telegram })
        assertTrue(snap.rightSwitcherItems.none { it.packageName == telegram || it.secondaryPackageName == telegram })
        assertEquals(snap.mruHistory, persistence.state.mruEntries)
        assertEquals(snap.pinnedApps, persistence.state.pinnedApps)

        // Package losing MAIN/LAUNCHER activity on onPackageChanged is pruned from mruHistory
        catalog.snapshot = standardCatalog(chrome)
        engine.onPackageChanged(signal)
        assertEquals(listOf(chrome), engine.state.value.mruHistory.map { it.packageName })
        engine.close()
    }

    @Test
    fun perEdge1CBlacklistAnd5AExclusionsIntegrateWithGeometryCalculator() = runTest {
        val catalog = FakeCatalog(standardCatalog("com.left.pin", "com.right.pin", "com.shared.pin", "com.rec.1", "com.rec.2"))
        val engine = MruEngine(
            catalog = catalog,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(
                MruPersistedState(
                    mruEntries = listOf(
                        MruEntry("com.rec.1", lastActiveEpochMs = 2000L),
                        MruEntry("com.rec.2", lastActiveEpochMs = 1000L),
                    ),
                ),
            ),
            clock = { 3000L },
            engineScope = backgroundScope,
        )
        engine.hydrate()

        engine.pinApp(PinnedSetSlot.SHARED, "com.shared.pin")
        engine.pinApp(PinnedSetSlot.LEFT, "com.left.pin")
        engine.pinApp(PinnedSetSlot.RIGHT, "com.right.pin")

        // SHARED mode serves sharedPinned to both edges
        assertEquals(listOf("com.shared.pin", "com.rec.1", "com.rec.2"), engine.state.value.itemsForEdge(EdgeSide.LEFT).map { it.packageName })
        assertEquals(listOf("com.shared.pin", "com.rec.1", "com.rec.2"), engine.state.value.itemsForEdge(EdgeSide.RIGHT).map { it.packageName })

        // PER_EDGE mode serves distinct pinned lists per edge
        engine.setPinnedSetBinding(PinnedSetBinding.PER_EDGE)
        assertEquals(listOf("com.left.pin", "com.rec.1", "com.rec.2"), engine.state.value.itemsForEdge(EdgeSide.LEFT).map { it.packageName })
        assertEquals(listOf("com.right.pin", "com.rec.1", "com.rec.2"), engine.state.value.itemsForEdge(EdgeSide.RIGHT).map { it.packageName })

        // Blacklist rejects blank names and removes/restores apps cleanly
        assertTrue(engine.setPackageBlacklisted("   ", true) is MruMutationResult.ValidationRejected)
        assertTrue(engine.setEdgeExclusion("   ", EdgeExclusionMode.LEFT_ONLY) is MruMutationResult.ValidationRejected)
        engine.setPackageBlacklisted("com.rec.1", true)
        assertFalse(engine.state.value.leftSwitcherItems.any { it.packageName == "com.rec.1" })
        engine.setPackageBlacklisted("com.rec.1", false)
        assertTrue(engine.state.value.leftSwitcherItems.any { it.packageName == "com.rec.1" })

        // 5A O(1) exclusion modes integrated with EdgeTriggerGeometryCalculator
        engine.setEdgeExclusion("com.rec.1", EdgeExclusionMode.LEFT_ONLY)
        engine.setEdgeExclusion("com.rec.2", EdgeExclusionMode.BOTH)
        assertEquals(EdgeExclusionMode.LEFT_ONLY, engine.exclusionForPackage("com.rec.1"))
        assertEquals(EdgeExclusionMode.BOTH, engine.exclusionForPackage("com.rec.2"))
        assertEquals(EdgeExclusionMode.NONE, engine.exclusionForPackage("com.other"))

        val triggerConfig = EdgeTriggerConfig(
            leftEdge = EdgeBehaviorConfig(pinnedSetBinding = PinnedSetBinding.PER_EDGE),
            rightEdge = EdgeBehaviorConfig(pinnedSetBinding = PinnedSetBinding.PER_EDGE),
            appExclusions = engine.state.value.edgeExclusions,
        )
        val envLeftExcl = WindowEnvironmentSnapshot(
            screenBounds = ScreenRect(0, 0, 1080, 2424),
            density = 2.625f,
            foregroundAppPackage = "com.rec.1",
            isImeVisible = false,
            imeBounds = null,
            isFullscreen = false,
        )
        val evalLeftExcl = EdgeTriggerGeometryCalculator.evaluate(triggerConfig, envLeftExcl)
        assertFalse(evalLeftExcl.leftStrip.isVisible)
        assertEquals(StripSuppressionReason.EXCLUDED_APP, evalLeftExcl.leftStrip.suppressionReason)
        assertTrue(evalLeftExcl.rightStrip.isVisible)

        val evalBothExcl = EdgeTriggerGeometryCalculator.evaluate(
            triggerConfig,
            envLeftExcl.copy(foregroundAppPackage = "com.rec.2"),
        )
        assertFalse(evalBothExcl.leftStrip.isVisible)
        assertFalse(evalBothExcl.rightStrip.isVisible)
        engine.close()
    }

    @Test
    fun realFileDataStorePersistsRecoversCorruptionAndRollsBackOnIoException() = runTest {
        val cat = FakeCatalog(standardCatalog("com.a", "com.b", "com.c"))
        val storeFile = File(tempFolder.root, "nested/sub/switchr_mru.preferences_pb")

        // 1. Real DataStore persistence across engine/DataStore restart
        val job1 = SupervisorJob()
        val scope1 = CoroutineScope(job1 + Dispatchers.IO)
        val ds1 = createFileBackedMruDataStore(storeFile, scope1)
        val engine1 = MruEngine(
            catalog = cat,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = DataStoreMruPersistence(ds1),
            clock = { 10_000L },
            engineScope = scope1,
        )
        engine1.hydrate()
        engine1.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, "com.a")
        engine1.pinApp(PinnedSetSlot.LEFT, PinnedItemSpec("com.b", secondaryPackageName = "com.c"))
        engine1.setPinnedSetBinding(PinnedSetBinding.PER_EDGE)
        engine1.setPackageBlacklisted("com.c", true)
        engine1.setEdgeExclusion("com.a", EdgeExclusionMode.RIGHT_ONLY)
        engine1.close()
        job1.cancelAndJoin()

        assertTrue(storeFile.isFile && storeFile.length() > 0L)

        val job2 = SupervisorJob()
        val scope2 = CoroutineScope(job2 + Dispatchers.IO)
        val ds2 = createFileBackedMruDataStore(storeFile, scope2)
        val engine2 = MruEngine(
            catalog = cat,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = DataStoreMruPersistence(ds2),
            clock = { 11_000L },
            engineScope = scope2,
        )
        val reopened = engine2.hydrate()
        assertEquals(listOf("com.a"), reopened.mruHistory.map { it.packageName })
        assertEquals(listOf(PinnedItemSpec("com.b", secondaryPackageName = "com.c")), reopened.pinnedApps.leftPinned)
        assertEquals(PinnedSetBinding.PER_EDGE, reopened.pinnedSetBinding)
        assertEquals(setOf("com.c"), reopened.blacklistedPackages)
        assertEquals(mapOf("com.a" to EdgeExclusionMode.RIGHT_ONLY), reopened.edgeExclusions)
        engine2.close()
        job2.cancelAndJoin()

        // 2. Corrupt protobuf file recovers via ReplaceFileCorruptionHandler without throwing
        storeFile.writeBytes(byteArrayOf(0x00, 0xFF.toByte(), 0x13, 0x37, 0x7F))
        val job3 = SupervisorJob()
        val scope3 = CoroutineScope(job3 + Dispatchers.IO)
        val ds3 = createFileBackedMruDataStore(storeFile, scope3)
        val engine3 = MruEngine(
            catalog = cat,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = DataStoreMruPersistence(ds3),
            clock = { 12_000L },
            engineScope = scope3,
        )
        val recovered = engine3.hydrate()
        assertTrue(recovered.isHydrated)
        assertTrue(recovered.mruHistory.isEmpty())
        engine3.close()
        job3.cancelAndJoin()

        // 3. Partial line corruption tolerance in MruPreferencesCodec
        val badB64 = "!!!not-base64!!!"
        val decodedMru = MruPreferencesCodec.decodeMruEntries(
            "${MruPreferencesCodec.encodeMruEntries(listOf(MruEntry("com.a", lastActiveEpochMs = 50L)))}\n" +
                "$badB64::100\n" +
                "onlytwo:parts\n" +
                "Y29tLmI::not_a_long\n" +
                "Y29tLmI::-5",
        )
        assertEquals(listOf(MruEntry("com.a", lastActiveEpochMs = 50L)), decodedMru)

        val decodedPinned = MruPreferencesCodec.decodePinnedList(
            "${MruPreferencesCodec.encodePinnedList(listOf(PinnedItemSpec("com.a", secondaryPackageName = "com.b")))}\n" +
                "${MruPreferencesCodec.encodePinnedList(listOf(PinnedItemSpec("com.a")))}:extra\n" +
                "Y29tLmE:Y29tLmE:\n" + // degenerate AppPair
                "$badB64::",
        )
        assertEquals(listOf(PinnedItemSpec("com.a", secondaryPackageName = "com.b")), decodedPinned)

        val decodedExcl = MruPreferencesCodec.decodeEdgeExclusions(
            "${MruPreferencesCodec.encodeEdgeExclusions(mapOf("com.a" to EdgeExclusionMode.LEFT_ONLY))}\n" +
                "Y29tLmI:UNKNOWN_MODE\n" +
                "bad_line",
        )
        assertEquals(mapOf("com.a" to EdgeExclusionMode.LEFT_ONLY), decodedExcl)

        // 4. Atomic rollback on IOException("disk_full") + failed initial readState never overwrites disk
        val initialDisk = MruPersistedState(
            mruEntries = listOf(MruEntry("com.a", lastActiveEpochMs = 100L)),
            blacklistedPackages = setOf("com.c"),
        )
        val failingReadStore = FakePersistenceStore(initialDisk).apply {
            readError = IOException("read_io_error")
        }
        val unhydratedEngine = MruEngine(
            catalog = cat,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = failingReadStore,
            engineScope = backgroundScope,
        )
        val readFailRes = unhydratedEngine.pinApp(PinnedSetSlot.SHARED, "com.b")
        assertTrue(readFailRes is MruMutationResult.PersistenceFailed)
        assertEquals(0, failingReadStore.writeStateCount)
        assertEquals(initialDisk, failingReadStore.state)
        assertFalse(unhydratedEngine.state.value.isHydrated)
        assertTrue(unhydratedEngine.state.value.isPersistenceDegraded)
        unhydratedEngine.close()

        // 5. Write failure on config mutation keeps BOTH memory and disk unchanged; live MRU degradation heals on refreshBootstrap
        val ioStore = FakePersistenceStore(initialDisk)
        var clockMs = 500L
        val rollbackEngine = MruEngine(
            catalog = cat,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = ioStore,
            clock = { clockMs },
            engineScope = backgroundScope,
        )
        rollbackEngine.hydrate()

        ioStore.writeStateError = IOException("disk_full")
        val mutationRes = rollbackEngine.setPackageBlacklisted("com.b", true)
        assertTrue(mutationRes is MruMutationResult.PersistenceFailed)
        assertEquals(setOf("com.c"), rollbackEngine.state.value.blacklistedPackages)
        assertEquals(setOf("com.c"), ioStore.state.blacklistedPackages)
        ioStore.writeStateError = null

        // Live MRU transition fails to persist -> keeps in-memory MRU live and marks isPersistenceDegraded = true
        ioStore.writeMruError = IOException("disk_full")
        clockMs = 1000L
        rollbackEngine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, "com.b")
        assertTrue(rollbackEngine.state.value.isPersistenceDegraded)
        assertEquals(listOf("com.b", "com.a"), rollbackEngine.state.value.mruHistory.map { it.packageName })
        assertEquals(listOf("com.a"), ioStore.state.mruEntries.map { it.packageName })

        // Disk recovers -> refreshBootstrap preserves degraded in-memory entries and heals disk
        ioStore.writeMruError = null
        val healedSnap = rollbackEngine.refreshBootstrap()
        assertFalse(healedSnap.isPersistenceDegraded)
        assertEquals(listOf("com.b", "com.a"), healedSnap.mruHistory.map { it.packageName })
        assertEquals(listOf("com.b", "com.a"), ioStore.state.mruEntries.map { it.packageName })
        rollbackEngine.close()
    }

    @Test
    fun triggerMruSyncCoordinatorAbortsSafelyWhenInitialHydrationFails() = runTest {
        val initialDisk = MruPersistedState(
            mruEntries = listOf(MruEntry("com.a", lastActiveEpochMs = 100L)),
            edgeExclusions = mapOf("com.a" to EdgeExclusionMode.LEFT_ONLY),
        )
        val failingStore = FakePersistenceStore(initialDisk).apply {
            readError = IOException("cold_start_read_failed")
        }
        val coordinatorSupervisor = SupervisorJob(coroutineContext[Job])
        val coordinatorScope = CoroutineScope(coroutineContext + coordinatorSupervisor)
        val engine = MruEngine(
            catalog = FakeCatalog(standardCatalog("com.a")),
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = failingStore,
            engineScope = coordinatorScope,
        )
        try {
            val hub = EdgeTriggerRuntimeHub()
            val job = TriggerMruSyncCoordinator.start(
                scope = coordinatorScope,
                mruEngine = engine,
                triggerHub = hub,
                isSessionValid = { true },
            )
            advanceUntilIdle()

            assertTrue(job.isCompleted)
            assertFalse(engine.state.value.isHydrated)
            assertTrue(engine.state.value.isPersistenceDegraded)
            assertEquals(0, failingStore.writeStateCount)
            assertEquals(initialDisk, failingStore.state)
            assertNotNull(hub.configFlow.value)
            assertTrue(hub.configFlow.value.appExclusions.isEmpty())
        } finally {
            engine.close()
            coordinatorSupervisor.cancelAndJoin()
        }
    }

    @Test
    fun homePackagesAreExcludedFromCatalogPinnedMruUsageStatsAndQuickSwitchTargetsApp0OnHomeReturn() = runTest {
        val nova = "com.teslacoilsw.launcher"
        val pixelLauncher = "com.google.android.apps.nexuslauncher"
        val chrome = "com.android.chrome"
        val telegram = "org.telegram.messenger"

        // Simulate Nova Launcher declaring CATEGORY_LAUNCHER + CATEGORY_HOME and already persisted in DataStore.
        val catalog = FakeCatalog(standardCatalog(nova, chrome, telegram))
        val homeResolver = FakeHomeResolver(setOf(nova, pixelLauncher))
        val persistence = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(
                    MruEntry(nova, lastActiveEpochMs = 4000L),
                    MruEntry(chrome, lastActiveEpochMs = 3000L),
                    MruEntry(telegram, lastActiveEpochMs = 2000L),
                ),
                pinnedApps = PinnedAppsConfig(
                    sharedPinned = listOf(PinnedItemSpec(nova), PinnedItemSpec(telegram)),
                    leftPinned = listOf(PinnedItemSpec(nova)),
                    rightPinned = listOf(PinnedItemSpec(chrome, secondaryPackageName = nova)),
                ),
            ),
        )
        val usageGateway = FakeUsageStatsGateway(
            permissionState = UsageStatsPermissionState.GRANTED,
            events = listOf(
                UsageResumeEvent(nova, timestampEpochMs = 4500L),
                UsageResumeEvent(chrome, timestampEpochMs = 3500L),
            ),
        )
        var nowMs = 5000L
        val engine = MruEngine(
            catalog = catalog,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = usageGateway,
            persistence = persistence,
            homeResolver = homeResolver,
            clock = { nowMs },
            engineScope = backgroundScope,
        )

        // 1. Hydration prunes Nova from mruHistory, ALL 3 pinned slots, installedLaunchableCount, and DataStore.
        val hydrated = engine.hydrate()
        assertEquals(listOf(chrome, telegram), hydrated.mruHistory.map { it.packageName })
        assertEquals(listOf(PinnedItemSpec(telegram)), hydrated.pinnedApps.sharedPinned)
        assertTrue(hydrated.pinnedApps.leftPinned.isEmpty())
        assertTrue(hydrated.pinnedApps.rightPinned.isEmpty())
        assertEquals(2, hydrated.installedLaunchableCount)
        assertTrue(hydrated.leftSwitcherItems.none { it.packageName == nova || it.secondaryPackageName == nova })
        assertTrue(hydrated.rightSwitcherItems.none { it.packageName == nova || it.secondaryPackageName == nova })
        assertEquals(hydrated.mruHistory, persistence.state.mruEntries)
        assertEquals(hydrated.pinnedApps, persistence.state.pinnedApps)

        // 2. UsageStats with !isAuthoritative catalog still blocks CATEGORY_HOME packages.
        catalog.snapshot = CatalogSnapshot(emptyMap(), isAuthoritative = false)
        usageGateway.events = listOf(UsageResumeEvent(nova, timestampEpochMs = 4800L))
        val nonAuthSnap = engine.refreshBootstrap()
        assertEquals(listOf(chrome, telegram), nonAuthSnap.mruHistory.map { it.packageName })

        // Restore authoritative catalog
        catalog.snapshot = standardCatalog(nova, chrome, telegram)
        engine.refreshBootstrap()

        // 3. pinApp and setPinnedApps reject Nova (single or AppPair) without writing to DataStore.
        val writesBeforePin = persistence.writeStateCount
        assertTrue(engine.pinApp(PinnedSetSlot.SHARED, nova) is MruMutationResult.ValidationRejected)
        assertTrue(
            engine.pinApp(PinnedSetSlot.LEFT, chrome, secondaryPackageName = nova) is MruMutationResult.ValidationRejected,
        )
        assertTrue(
            engine.setPinnedApps(
                PinnedAppsConfig(sharedPinned = listOf(PinnedItemSpec(nova))),
            ) is MruMutationResult.ValidationRejected,
        )
        assertEquals(writesBeforePin, persistence.writeStateCount)
        assertEquals(listOf(PinnedItemSpec(telegram)), engine.state.value.pinnedApps.sharedPinned)

        // 4. Open Chrome (App_0 = Chrome, App_1 = Telegram -> quickSwitchTarget = Telegram).
        val appWindow = listOf(ObservedWindow(10, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 2400)))
        nowMs = 6000L
        engine.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 10,
            eventPackageName = chrome,
            observedWindows = appWindow,
        )
        assertEquals(chrome, engine.state.value.currentExternalForegroundPackage)
        assertEquals(telegram, engine.state.value.quickSwitchTarget?.packageName)

        // 5. Non-APPLICATION window from Nova (e.g., SYSTEM overlay) is ignored.
        nowMs = 6500L
        engine.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 11,
            eventPackageName = nova,
            observedWindows = listOf(ObservedWindow(11, WindowKind.SYSTEM, ScreenRect(0, 0, 1080, 2400))),
        )
        assertEquals(chrome, engine.state.value.currentExternalForegroundPackage)

        // 6. Returning to Nova Launcher (APPLICATION window): updates foreground without inserting into mruHistory or writing DataStore,
        //    and switches quickSwitchTarget immediately to App_0 (Chrome).
        val mruWritesBeforeHome = persistence.writeMruCount
        val stateWritesBeforeHome = persistence.writeStateCount
        nowMs = 7000L
        engine.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 12,
            eventPackageName = nova,
            observedWindows = listOf(ObservedWindow(12, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 2400))),
        )
        val onHomeSnap = engine.state.value
        assertEquals(nova, onHomeSnap.currentExternalForegroundPackage)
        assertEquals(listOf(chrome, telegram), onHomeSnap.mruHistory.map { it.packageName })
        assertEquals(chrome, onHomeSnap.quickSwitchTarget?.packageName)
        assertEquals(mruWritesBeforeHome, persistence.writeMruCount)
        assertEquals(stateWritesBeforeHome, persistence.writeStateCount)

        // MruListCombiner directly excludes homePackages as well
        val combinedDirect = MruListCombiner.buildItems(
            pinnedSlot = PinnedSetSlot.SHARED,
            pinnedApps = PinnedAppsConfig(sharedPinned = listOf(PinnedItemSpec(nova), PinnedItemSpec(telegram))),
            mruEntries = listOf(MruEntry(nova, lastActiveEpochMs = 9999L), MruEntry(chrome, lastActiveEpochMs = 9000L)),
            blacklistedPackages = emptySet(),
            catalog = mapOf(
                nova to appInfo(nova, "Nova"),
                chrome to appInfo(chrome, "Chrome"),
                telegram to appInfo(telegram, "Telegram"),
            ),
            ownPackageName = "com.switchr.app",
            homePackages = setOf(nova),
        )
        assertEquals(listOf(telegram, chrome), combinedDirect.map { it.packageName })
        engine.close()
    }

    @Test
    fun homePackageResolverRecoveryAutoPrunesInHotPathAndRetainsCacheAcrossTransientEmptyQueries() = runTest {
        val nova = "com.teslacoilsw.launcher"
        val chrome = "com.android.chrome"

        // t=0: HomePackageResolver fails / returns empty during cold start -> Nova temporarily visible in catalog
        val catalog = FakeCatalog(standardCatalog(nova, chrome))
        val homeResolver = FakeHomeResolver(packages = emptySet(), throwOnQuery = true)
        val persistence = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(MruEntry(nova, lastActiveEpochMs = 1000L), MruEntry(chrome, lastActiveEpochMs = 900L)),
                pinnedApps = PinnedAppsConfig(sharedPinned = listOf(PinnedItemSpec(nova))),
            ),
        )
        var nowMs = 2000L
        val engine = MruEngine(
            catalog = catalog,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = persistence,
            homeResolver = homeResolver,
            clock = { nowMs },
            engineScope = backgroundScope,
        )
        val initialSnap = engine.hydrate()
        assertTrue(initialSnap.mruHistory.any { it.packageName == nova })
        assertTrue(initialSnap.pinnedApps.sharedPinned.any { it.packageName == nova })

        // t=1: HomePackageResolver recovers -> live window event auto-prunes Nova from memory and DataStore!
        homeResolver.throwOnQuery = false
        homeResolver.packages = setOf(nova)
        nowMs = 3000L
        engine.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 1,
            eventPackageName = nova,
            observedWindows = listOf(ObservedWindow(1, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 2400))),
        )
        val hotRecoveredSnap = engine.state.value
        assertEquals(nova, hotRecoveredSnap.currentExternalForegroundPackage)
        assertEquals(listOf(chrome), hotRecoveredSnap.mruHistory.map { it.packageName })
        assertTrue(hotRecoveredSnap.pinnedApps.sharedPinned.isEmpty())
        assertEquals(chrome, hotRecoveredSnap.quickSwitchTarget?.packageName)
        assertEquals(listOf(chrome), persistence.state.mruEntries.map { it.packageName })
        assertTrue(persistence.state.pinnedApps.sharedPinned.isEmpty())

        // t=2: Transient empty/throwing HomePackageResolver preserves cachedHomePackages and blocks Nova from re-entering!
        homeResolver.packages = emptySet()
        homeResolver.throwOnQuery = true
        nowMs = 4000L
        engine.onPackageChanged(nova)
        engine.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 2,
            eventPackageName = nova,
            observedWindows = listOf(ObservedWindow(2, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 2400))),
        )
        assertEquals(listOf(chrome), engine.state.value.mruHistory.map { it.packageName })
        assertTrue(engine.pinApp(PinnedSetSlot.SHARED, nova) is MruMutationResult.ValidationRejected)
        engine.close()
    }

    @Test
    fun updateAccentColorsPerformsCompleteReplacementAndUninstallPrunesStaleAccents() = runTest {
        val chrome = "com.android.chrome"
        val telegram = "org.telegram.messenger"
        val signal = "org.signal.android"
        val nova = "com.teslacoilsw.launcher"
        val catalog = FakeCatalog(standardCatalog(chrome, telegram, signal))
        val homeResolver = FakeHomeResolver(setOf(nova))
        val persistence = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(
                    MruEntry(chrome, lastActiveEpochMs = 3000L),
                    MruEntry(telegram, lastActiveEpochMs = 2000L),
                    MruEntry(signal, lastActiveEpochMs = 1000L),
                ),
                pinnedApps = PinnedAppsConfig(
                    sharedPinned = listOf(PinnedItemSpec(chrome, secondaryPackageName = signal)),
                ),
            ),
        )
        val engine = MruEngine(
            ownPackageName = "com.switchr.app",
            catalog = catalog,
            imeResolver = FakeImeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = persistence,
            homeResolver = homeResolver,
            clock = { 4000L },
            engineScope = backgroundScope,
        )
        engine.hydrate()

        val initialWrites = persistence.writeStateCount
        val initialMruWrites = persistence.writeMruCount

        // 1. Initial accent population filters out ownPackageName and CATEGORY_HOME packages.
        engine.updateAccentColors(
            mapOf(
                chrome to 0xFF112233.toInt(),
                telegram to 0xFF445566.toInt(),
                "com.switchr.app" to 0xFFAAAAAA.toInt(),
                nova to 0xFFBBBBBB.toInt(),
            ),
        )
        assertEquals(initialWrites, persistence.writeStateCount)
        assertEquals(initialMruWrites, persistence.writeMruCount)

        val snap1 = engine.state.value
        assertEquals(0xFF112233.toInt(), snap1.leftSwitcherItems.first { it.packageName == chrome && it.isAppPair }.accentColorArgb)
        assertEquals(0xFF445566.toInt(), snap1.leftSwitcherItems.first { it.packageName == telegram }.accentColorArgb)
        assertNull(snap1.leftSwitcherItems.first { it.packageName == signal }.accentColorArgb)
        assertEquals(0xFF112233.toInt(), snap1.quickSwitchTarget?.accentColorArgb)

        // 2. Complete replacement (omitting chrome) purges chrome's stale accent immediately.
        engine.updateAccentColors(
            mapOf(
                telegram to 0xFFABCDEF.toInt(),
                signal to 0xFF654321.toInt(),
            ),
        )
        val snap2 = engine.state.value
        assertNull(snap2.leftSwitcherItems.first { it.packageName == chrome && it.isAppPair }.accentColorArgb)
        assertNull(snap2.quickSwitchTarget?.accentColorArgb)
        assertEquals(0xFFABCDEF.toInt(), snap2.leftSwitcherItems.first { it.packageName == telegram }.accentColorArgb)
        assertEquals(0xFF654321.toInt(), snap2.leftSwitcherItems.first { it.packageName == signal }.accentColorArgb)

        // 3. Uninstalling telegram removes it and clears cached accent even if re-installed before accent re-resolves.
        catalog.snapshot = standardCatalog(chrome, signal)
        engine.onPackageRemoved(telegram)
        catalog.snapshot = standardCatalog(chrome, telegram, signal)
        engine.onPackageAdded(telegram)
        engine.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 1,
            eventPackageName = telegram,
            observedWindows = listOf(ObservedWindow(1, WindowKind.APPLICATION, ScreenRect(0, 0, 1080, 2400))),
        )
        assertNull(engine.state.value.leftSwitcherItems.first { it.packageName == telegram }.accentColorArgb)
        engine.close()
    }

    @Test
    fun launchableAppsSortedDeterministicallyAndExcludesLaunchersAndOwnPackage() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.teslacoilsw.launcher"
        val zApp = appInfo("com.z.first", label = "alpha")
        val aApp = appInfo("com.a.second", label = "alpha")
        val bApp = appInfo("com.beta.app", label = "Beta")
        val catalog = FakeCatalog(
            CatalogSnapshot(
                appsByPackage = mapOf(
                    ownPkg to appInfo(ownPkg, label = "Switchr"),
                    homePkg to appInfo(homePkg, label = "Nova Launcher"),
                    zApp.packageName to zApp,
                    aApp.packageName to aApp,
                    bApp.packageName to bApp,
                ),
                isAuthoritative = true,
            ),
        )
        val engine = MruEngine(
            ownPackageName = ownPkg,
            catalog = catalog,
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(packages = setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(),
            engineScope = backgroundScope,
        )
        val hydrated = engine.hydrate()
        assertEquals(
            listOf(aApp.packageName, zApp.packageName, bApp.packageName),
            hydrated.launchableApps.map { it.packageName },
        )
        assertFalse(hydrated.launchableApps.any { it.packageName == ownPkg || it.packageName == homePkg })
        engine.close()
    }

    @Test
    fun reorderAndReplacePinnedSlotPreserveAppPairsAndRollBackOnValidationOrIoError() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val appA = "com.app.a"
        val appB = "com.app.b"
        val appC = "com.app.c"
        val appD = "com.app.d"
        val pairB = PinnedItemSpec(packageName = appB, secondaryPackageName = appC, activityName = "$appB.Split")

        val store = FakePersistenceStore(
            MruPersistedState(
                pinnedApps = PinnedAppsConfig(
                    leftPinned = listOf(PinnedItemSpec(appA), pairB, PinnedItemSpec(appD)),
                    rightPinned = listOf(PinnedItemSpec(appD)),
                ),
                pinnedSetBinding = PinnedSetBinding.PER_EDGE,
            ),
        )
        val engine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(standardCatalog(appA, appB, appC, appD, homePkg)),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(packages = setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = store,
            engineScope = backgroundScope,
        )
        engine.hydrate()

        // Reorder preserves AppPair metadata and leaves other slot intact
        val moved = engine.reorderPinnedSlot(PinnedSetSlot.LEFT, fromIndex = 1, toIndex = 0)
        assertTrue(moved is MruMutationResult.Committed)
        assertEquals(
            listOf(pairB, PinnedItemSpec(appA), PinnedItemSpec(appD)),
            engine.state.value.pinnedApps.leftPinned,
        )
        assertEquals(listOf(PinnedItemSpec(appD)), engine.state.value.pinnedApps.rightPinned)

        // Replace reorders whole slot atomically while keeping AppPair
        val replaced = engine.replacePinnedSlot(
            PinnedSetSlot.LEFT,
            listOf(PinnedItemSpec(appD), pairB),
        )
        assertTrue(replaced is MruMutationResult.Committed)
        assertEquals(
            listOf(PinnedItemSpec(appD), pairB),
            engine.state.value.pinnedApps.leftPinned,
        )

        // Counterexamples: out-of-bounds indices
        assertTrue(engine.reorderPinnedSlot(PinnedSetSlot.LEFT, -1, 0) is MruMutationResult.ValidationRejected)
        assertTrue(engine.reorderPinnedSlot(PinnedSetSlot.LEFT, 0, 99) is MruMutationResult.ValidationRejected)

        // Counterexamples: CATEGORY_HOME launcher and own package rejected
        val homeRejected = engine.replacePinnedSlot(PinnedSetSlot.LEFT, listOf(PinnedItemSpec(homePkg)))
        assertTrue(homeRejected is MruMutationResult.ValidationRejected)
        val ownRejected = engine.replacePinnedSlot(PinnedSetSlot.LEFT, listOf(PinnedItemSpec(ownPkg)))
        assertTrue(ownRejected is MruMutationResult.ValidationRejected)

        // Counterexample: IOException on write rolls back BOTH memory and disk
        val beforeError = store.state.pinnedApps.leftPinned
        store.writeStateError = IOException("disk_full")
        val ioRes1 = engine.reorderPinnedSlot(PinnedSetSlot.LEFT, 0, 1)
        val ioRes2 = engine.replacePinnedSlot(PinnedSetSlot.LEFT, listOf(PinnedItemSpec(appA)))
        assertTrue(ioRes1 is MruMutationResult.PersistenceFailed)
        assertTrue(ioRes2 is MruMutationResult.PersistenceFailed)
        assertEquals(beforeError, engine.state.value.pinnedApps.leftPinned)
        assertEquals(beforeError, store.state.pinnedApps.leftPinned)
        engine.close()
    }

    @Test
    fun foregroundFailsafeDemotesActiveAppToEndPreservesChronologicalHistorySupportsHomeAndBootstrapAndGuardsClockSkew() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.teslacoilsw.launcher"
        val app0 = "com.app.zero"
        val app1 = "com.app.one"
        val app2 = "com.app.two"
        var nowMs = 10_000L

        // 1. Live transition App2 -> App1 -> App0 preserves [App0, App1, App2] in mruHistory while
        //    demoting current foreground App0 to the LAST position of Switcher items ([App1, App2, App0]).
        val persistence = FakePersistenceStore()
        val engine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(standardCatalog(app0, app1, app2, homePkg)),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(packages = setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = persistence,
            clock = MruClock { nowMs },
            engineScope = backgroundScope,
        )
        engine.hydrate()

        nowMs = 11_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, app2)
        nowMs = 12_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 2, app1)
        nowMs = 13_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 3, app0)

        val inAppSnap = engine.state.value
        assertEquals(listOf(app0, app1, app2), inAppSnap.mruHistory.map { it.packageName })
        assertEquals(app0, inAppSnap.currentExternalForegroundPackage)
        assertEquals(listOf(app1, app2, app0), inAppSnap.leftSwitcherItems.map { it.packageName })
        assertEquals(listOf(app1, app2, app0), inAppSnap.rightSwitcherItems.map { it.packageName })
        assertEquals(app1, inAppSnap.quickSwitchTarget?.packageName)

        // 2. Returning to CATEGORY_HOME launcher must NOT demote App0 (stays first so user can switch right back)
        nowMs = 14_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 4, homePkg)
        val onHomeSnap = engine.state.value
        assertEquals(homePkg, onHomeSnap.currentExternalForegroundPackage)
        assertEquals(listOf(app0, app1, app2), onHomeSnap.mruHistory.map { it.packageName })
        assertEquals(listOf(app0, app1, app2), onHomeSnap.leftSwitcherItems.map { it.packageName })
        assertEquals(app0, onHomeSnap.quickSwitchTarget?.packageName)

        // 3. Clock-skew guard: switching to App2 even if clock reports timestamp < existing head promotes App2 to MRU head
        nowMs = 9_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 5, app2)
        val afterSkewSnap = engine.state.value
        assertEquals(listOf(app2, app0, app1), afterSkewSnap.mruHistory.map { it.packageName })
        assertEquals(app2, afterSkewSnap.currentExternalForegroundPackage)
        assertEquals(listOf(app0, app1, app2), afterSkewSnap.leftSwitcherItems.map { it.packageName })

        // 4. Boundary sizes (0 and 1 unpinned MRU item) stay intact without errors
        val catMap = standardCatalog(app0, homePkg).appsByPackage
        assertEquals(
            emptyList<String>(),
            MruListCombiner.buildItems(
                pinnedSlot = PinnedSetSlot.SHARED,
                pinnedApps = PinnedAppsConfig(),
                mruEntries = emptyList(),
                blacklistedPackages = emptySet(),
                catalog = catMap,
                ownPackageName = ownPkg,
                homePackages = setOf(homePkg),
                currentExternalForegroundPackage = app0,
            ).map { it.packageName },
        )
        assertEquals(
            listOf(app0),
            MruListCombiner.buildItems(
                pinnedSlot = PinnedSetSlot.SHARED,
                pinnedApps = PinnedAppsConfig(),
                mruEntries = listOf(MruEntry(app0, lastActiveEpochMs = 1000L)),
                blacklistedPackages = emptySet(),
                catalog = catMap,
                ownPackageName = ownPkg,
                homePackages = setOf(homePkg),
                currentExternalForegroundPackage = app0,
            ).map { it.packageName },
        )
        engine.close()

        // 5. Cold-start bootstrap from UsageStatsManager sets currentExternalForegroundPackage to latest app OR Home
        val appBootstrapEngine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(standardCatalog(app0, app1, app2, homePkg)),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(packages = setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(
                permissionState = UsageStatsPermissionState.GRANTED,
                events = listOf(
                    UsageResumeEvent(app0, timestampEpochMs = 5_000L),
                    UsageResumeEvent(app2, timestampEpochMs = 6_000L),
                ),
            ),
            persistence = FakePersistenceStore(),
            clock = MruClock { 7_000L },
            engineScope = backgroundScope,
        )
        val bootAppSnap = appBootstrapEngine.hydrate()
        assertEquals(app2, bootAppSnap.currentExternalForegroundPackage)
        assertEquals(listOf(app0, app2), bootAppSnap.leftSwitcherItems.map { it.packageName })
        appBootstrapEngine.close()

        val homeBootstrapEngine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(standardCatalog(app0, app1, app2, homePkg)),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(packages = setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(
                permissionState = UsageStatsPermissionState.GRANTED,
                events = listOf(
                    UsageResumeEvent(app0, timestampEpochMs = 5_000L),
                    UsageResumeEvent(app2, timestampEpochMs = 6_000L),
                    UsageResumeEvent(homePkg, timestampEpochMs = 6_500L),
                ),
            ),
            persistence = FakePersistenceStore(),
            clock = MruClock { 7_000L },
            engineScope = backgroundScope,
        )
        val bootHomeSnap = homeBootstrapEngine.hydrate()
        assertEquals(homePkg, bootHomeSnap.currentExternalForegroundPackage)
        assertEquals(listOf(app2, app0), bootHomeSnap.leftSwitcherItems.map { it.packageName })
        homeBootstrapEngine.close()
    }

    @Test
    fun onAppForceClosedRemovesFromMruAndRunningMetadataPreservesPinsAndHandlesPersistenceErrors() = runTest {
        val ownPkg = "com.switchr.app"
        val appA = "com.app.a"
        val appB = "com.app.b"
        val appC = "com.app.c"
        val store = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(
                    MruEntry(appA, lastActiveEpochMs = 3_000L),
                    MruEntry(appB, lastActiveEpochMs = 2_000L),
                    MruEntry(appC, lastActiveEpochMs = 1_000L),
                ),
                pinnedApps = PinnedAppsConfig(sharedPinned = listOf(PinnedItemSpec(appA))),
            ),
        )
        val engine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(standardCatalog(appA, appB, appC)),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = store,
            clock = MruClock { 4_000L },
            engineScope = backgroundScope,
        )
        engine.hydrate()
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, appB)
        engine.updateRunningTasksSnapshot(
            runningPackages = setOf(appA, appB, appC),
            taskIdsByPackage = mapOf(appA to 10, appB to 20, appC to 30),
        )
        assertEquals(appB, engine.state.value.currentExternalForegroundPackage)

        // Force-close AppB (current foreground + running): removed from MRU, running set, taskIds, and foreground
        engine.onAppForceClosed(appB)
        val afterCloseB = engine.state.value
        assertNull(afterCloseB.currentExternalForegroundPackage)
        assertFalse(afterCloseB.mruHistory.any { it.packageName == appB })
        assertFalse(afterCloseB.leftSwitcherItems.any { it.packageName == appB })
        assertFalse(store.state.mruEntries.any { it.packageName == appB })

        // Force-close AppA (also pinned): removed from running/taskId & MRU, while PinnedAppsConfig stays intact!
        engine.onAppForceClosed(appA)
        val afterCloseA = engine.state.value
        assertEquals(listOf(PinnedItemSpec(appA)), afterCloseA.pinnedApps.sharedPinned)
        val pinnedItemA = afterCloseA.leftSwitcherItems.first { it.packageName == appA }
        assertTrue(pinnedItemA.isPinned)
        assertFalse(pinnedItemA.isRunningInMemory)
        assertNull(pinnedItemA.taskId)

        // Counterexample: IOException on write sets isPersistenceDegraded without losing in-memory prune
        store.writeMruError = IOException("disk_io_error")
        engine.onAppForceClosed(appC)
        assertTrue(engine.state.value.isPersistenceDegraded)
        assertTrue(engine.state.value.mruHistory.isEmpty())

        // Counterexample: CancellationException re-throws cleanly
        store.writeMruError = null
        store.writeStateError = CancellationException("cancelled_force_close")
        var caughtCancel = false
        try {
            engine.onAppForceClosed("com.app.other")
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue(caughtCancel)
        engine.close()
    }

    @Test
    fun privilegedMruSyncCoordinatorSyncs4BReactivelyAndClearsMetadataOnLeavingShizukuReady() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val appA = "com.app.a"
        val appB = "com.app.b"
        val persistence = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(
                    MruEntry(appA, lastActiveEpochMs = 2_000L),
                    MruEntry(appB, lastActiveEpochMs = 1_000L),
                ),
            ),
        )
        val syncSupervisor = SupervisorJob(coroutineContext[Job])
        val syncScope = CoroutineScope(coroutineContext + syncSupervisor)
        val engine = MruEngine(
            catalog = FakeCatalog(standardCatalog(appA, appB)),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = persistence,
            engineScope = syncScope,
        )
        engine.hydrate()

        var nextRunningSnap = RunningTasksSnapshot(
            runningPackages = setOf(appA),
            taskIdsByPackage = mapOf(appA to 101),
            topTaskPackage = appA,
            capturedAtUptimeMs = 500L,
        )
        val fakePriv = object : PrivilegedController {
            override val capabilityState: PrivilegedCapabilityState = PrivilegedCapabilityState.ShizukuReady
            override val isForceCloseSupported: Boolean = true
            override fun launchApp(packageName: String): LaunchAppResult = LaunchAppResult.Launched(true)
            override fun launchAppAdjacent(packageName: String): LaunchAppResult = LaunchAppResult.Launched(true)
            override fun queryRunningPackages(): Set<String> = nextRunningSnap.runningPackages
            override fun queryRunningTasksSnapshot(): RunningTasksSnapshot = nextRunningSnap
            override fun closeApp(packageName: String, taskId: Int?): CloseAppResult =
                CloseAppResult.UnsupportedInStandardMode(packageName)
        }

        val diagnosticsFlow = MutableStateFlow(ShizukuDiagnosticsSnapshot())
        val externalSignals = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        var sessionValid = true

        val syncJob = PrivilegedMruSyncCoordinator.start(
            scope = syncScope,
            ioDispatcher = testDispatcher,
            mruEngine = engine,
            privilegedController = fakePriv,
            diagnosticsFlow = diagnosticsFlow,
            externalRefreshSignals = externalSignals,
            isSessionValid = { sessionValid },
        )

        // 1. Starts StandardOnly -> zero running indicators
        advanceUntilIdle()
        assertTrue(engine.state.value.leftSwitcherItems.none { it.isRunningInMemory || it.taskId != null })

        // 2. Transition -> ShizukuReady wakes coordinator and hydrates 4B taskId / isRunningInMemory
        diagnosticsFlow.value = ShizukuDiagnosticsSnapshot(
            shizukuEnabled = true,
            capabilityState = PrivilegedCapabilityState.ShizukuReady,
        )
        advanceUntilIdle()
        val readyItemA = engine.state.value.leftSwitcherItems.first { it.packageName == appA }
        val readyItemB = engine.state.value.leftSwitcherItems.first { it.packageName == appB }
        assertTrue(readyItemA.isRunningInMemory)
        assertEquals(101, readyItemA.taskId)
        assertFalse(readyItemB.isRunningInMemory)

        // 3. External refresh signal updates 4B metadata
        nextRunningSnap = RunningTasksSnapshot(
            runningPackages = setOf(appA, appB),
            taskIdsByPackage = mapOf(appA to 101, appB to 202),
            topTaskPackage = appB,
            capturedAtUptimeMs = 2_600L,
        )
        assertTrue(externalSignals.tryEmit(Unit))
        advanceUntilIdle()
        assertEquals(202, engine.state.value.leftSwitcherItems.first { it.packageName == appB }.taskId)

        // 4. Leaving ShizukuReady (e.g. Circuit Breaker -> Degraded) clears running indicators immediately
        diagnosticsFlow.value = ShizukuDiagnosticsSnapshot(
            shizukuEnabled = true,
            capabilityState = PrivilegedCapabilityState.Degraded("binder_dead"),
            isCircuitBreakerOpen = true,
        )
        advanceUntilIdle()
        assertTrue(engine.state.value.leftSwitcherItems.none { it.isRunningInMemory || it.taskId != null })

        // 5. Recover -> ShizukuReady then opt-out -> StandardOnly also clears immediately
        diagnosticsFlow.value = ShizukuDiagnosticsSnapshot(
            shizukuEnabled = true,
            capabilityState = PrivilegedCapabilityState.ShizukuReady,
        )
        advanceUntilIdle()
        assertTrue(engine.state.value.leftSwitcherItems.any { it.isRunningInMemory })

        diagnosticsFlow.value = ShizukuDiagnosticsSnapshot(
            shizukuEnabled = false,
            capabilityState = PrivilegedCapabilityState.StandardOnly,
        )
        advanceUntilIdle()
        assertTrue(engine.state.value.leftSwitcherItems.none { it.isRunningInMemory || it.taskId != null })

        sessionValid = false
        syncJob.cancelAndJoin()
        syncSupervisor.cancelAndJoin()
        engine.close()
    }

    @Test
    fun homeForegroundUpdatesAndClearsActiveForegroundWithoutMutatingMruEntriesOrDisk() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val app0 = "com.app.zero"
        val app1 = "com.app.one"
        val store = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(
                    MruEntry(app0, lastActiveEpochMs = 2_000L),
                    MruEntry(app1, lastActiveEpochMs = 1_000L),
                ),
            ),
        )
        val engine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(standardCatalog(app0, app1, homePkg)),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(packages = setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = store,
            clock = MruClock { 3_000L },
            engineScope = backgroundScope,
        )
        engine.hydrate()
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, app0)
        assertEquals(app0, engine.state.value.currentExternalForegroundPackage)
        assertEquals(listOf(app1, app0), engine.state.value.leftSwitcherItems.map { it.packageName })
        assertEquals(app1, engine.state.value.quickSwitchTarget?.packageName)

        val writesBeforeHome = store.writeMruCount + store.writeStateCount
        val historyBeforeHome = engine.state.value.mruHistory

        // 1. recordHomeForeground(homePkg) sets Home without writing disk or mutating mruHistory -> App_0 back at index 0
        engine.recordHomeForeground(homePkg)
        assertEquals(homePkg, engine.state.value.currentExternalForegroundPackage)
        assertEquals(historyBeforeHome, engine.state.value.mruHistory)
        assertEquals(listOf(app0, app1), engine.state.value.leftSwitcherItems.map { it.packageName })
        assertEquals(app0, engine.state.value.quickSwitchTarget?.packageName)
        assertEquals(writesBeforeHome, store.writeMruCount + store.writeStateCount)

        // 2. Return to app0, then enqueueHomeForeground(null) and enqueueHomeForeground("   ") clear to null cleanly
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 2, app0)
        assertEquals(listOf(app1, app0), engine.state.value.leftSwitcherItems.map { it.packageName })
        val writesBeforeNullHome = store.writeMruCount + store.writeStateCount

        assertTrue(engine.enqueueHomeForeground(null))
        engine.awaitEventQueueIdle()
        assertNull(engine.state.value.currentExternalForegroundPackage)
        assertEquals(listOf(app0, app1), engine.state.value.leftSwitcherItems.map { it.packageName })
        assertEquals(app0, engine.state.value.quickSwitchTarget?.packageName)
        assertEquals(writesBeforeNullHome, store.writeMruCount + store.writeStateCount)

        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 3, app1)
        engine.recordHomeForeground("   ")
        assertNull(engine.state.value.currentExternalForegroundPackage)
        assertEquals(listOf(app1, app0), engine.state.value.leftSwitcherItems.map { it.packageName })
        assertEquals(app1, engine.state.value.quickSwitchTarget?.packageName)

        // 3. Pre-hydration enqueueHomeForeground(null) preserves null foreground on hydrate instead of promoting pending entries
        val preHydrationStore = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(
                    MruEntry(app0, lastActiveEpochMs = 2_000L),
                    MruEntry(app1, lastActiveEpochMs = 1_000L),
                ),
            ),
        )
        val preEngine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(standardCatalog(app0, app1, homePkg)),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(packages = setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = preHydrationStore,
            clock = MruClock { 4_000L },
            engineScope = backgroundScope,
        )
        preEngine.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 10, app0)
        preEngine.enqueueHomeForeground(null)
        preEngine.awaitEventQueueIdle()
        val hydrated = preEngine.hydrate()
        assertNull(hydrated.currentExternalForegroundPackage)
        assertEquals(listOf(app0, app1), hydrated.leftSwitcherItems.map { it.packageName })
        preEngine.close()
        engine.close()
    }

    @Test
    fun multiProfileAndWebApkIsolationFailsafeCodecV1CompatAndIoRollback() = runTest {
        val slack0 = LaunchableAppInfo(
            packageName = "com.slack",
            activityName = "com.slack.MainActivity",
            label = "Slack",
            userId = 0,
            isWorkProfile = false,
        )
        val slack10 = LaunchableAppInfo(
            packageName = "com.slack",
            activityName = "com.slack.MainActivity",
            label = "Slack (Work)",
            userId = 10,
            isWorkProfile = true,
        )
        val pwa = LaunchableAppInfo(
            packageName = "org.chromium.webapk.a1b2c3",
            activityName = "org.chromium.webapk.shell_apk.h2o.H2OOpaqueMainActivity",
            label = "PWA Docs",
            userId = 0,
            isWorkProfile = false,
        )
        val chrome = appInfo("com.android.chrome", "Chrome")
        val homePkg = "com.google.android.apps.nexuslauncher"
        val multiCatalog = CatalogSnapshot.fromApps(listOf(slack0, slack10, pwa, chrome), isAuthoritative = true)
        assertEquals(slack10, multiCatalog.find(AppProfileKey("com.slack", 10)))
        assertNull(multiCatalog.findUniqueForPackageOrNull("com.slack"))
        assertEquals(pwa, multiCatalog.uniqueInstalledWebApkOrNull())

        // 1. Legacy v1 3-field MRU & 3/4-field Pinned decode cleanly as userId = 0, while v2 round-trips u10
        val v1MruRaw = "Y29tLnNsYWNr:Y29tLnNsYWNrLk1haW5BY3Rpdml0eQ:1500"
        assertEquals(
            listOf(MruEntry("com.slack", "com.slack.MainActivity", 1500L, userId = 0)),
            MruPreferencesCodec.decodeMruEntries(v1MruRaw),
        )
        val v2Entries = listOf(
            MruEntry("com.slack", "com.slack.MainActivity", 3000L, userId = 10),
            MruEntry("com.slack", "com.slack.MainActivity", 2000L, userId = 0),
        )
        assertEquals(v2Entries, MruPreferencesCodec.decodeMruEntries(MruPreferencesCodec.encodeMruEntries(v2Entries)))

        val crossPin = PinnedItemSpec(
            packageName = "com.slack",
            secondaryPackageName = "com.slack",
            activityName = "com.slack.MainActivity",
            userId = 0,
            secondaryUserId = 10,
        )
        assertEquals(
            listOf(crossPin),
            MruPreferencesCodec.decodePinnedList(MruPreferencesCodec.encodePinnedList(listOf(crossPin))),
        )
        assertEquals(
            listOf(PinnedItemSpec("com.slack", activityName = "com.slack.MainActivity", userId = 10)),
            MruPreferencesCodec.decodePinnedList("Y29tLnNsYWNr::Y29tLnNsYWNrLk1haW5BY3Rpdml0eQ:10"),
        )

        // 2. Blacklist/5A/Failsafe MRU/ForceClose/Uninstall isolation between (com.slack, 0) and (com.slack, 10)
        var nowEpoch = 10_000L
        val store = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(
                    MruEntry("com.slack", "com.slack.MainActivity", 9_000L, userId = 10),
                    MruEntry("com.slack", "com.slack.MainActivity", 8_000L, userId = 0),
                ),
            ),
        )
        val usageGateway = FakeUsageStatsGateway(
            permissionState = UsageStatsPermissionState.GRANTED,
            events = listOf(
                UsageResumeEvent("com.slack", timestampEpochMs = 8_500L),
                UsageResumeEvent(pwa.packageName, timestampEpochMs = 9_500L),
            ),
        )
        val engine = MruEngine(
            ownPackageName = "com.switchr.app",
            catalog = FakeCatalog(multiCatalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(packages = setOf(homePkg)),
            usageStatsGateway = usageGateway,
            persistence = store,
            clock = MruClock { nowEpoch },
            engineScope = backgroundScope,
        )
        engine.hydrate()
        // Bootstrap UsageStats did not wipe existing u10 entry, preserved chronological order, and attributed WebAPK foreground
        assertEquals(
            listOf(
                AppProfileKey(pwa.packageName, 0),
                AppProfileKey("com.slack", 10),
                AppProfileKey("com.slack", 0),
            ),
            engine.state.value.mruHistory.map { it.profileKey },
        )
        assertEquals(AppProfileKey(pwa.packageName, 0), engine.state.value.currentExternalForegroundApp)
        assertEquals(AppProfileKey(pwa.packageName, 0), engine.resolveRecentWebApkFromUsageStats())

        // Blacklisting com.slack@10 blocks only u10 and preserves u0 + PWA (with active foreground PWA demoted to end by failsafe)
        assertEquals(MruMutationResult.Committed, engine.setPackageBlacklisted("com.slack", true, userId = 10))
        assertEquals(
            listOf(AppProfileKey("com.slack", 0), AppProfileKey(pwa.packageName, 0)),
            engine.state.value.leftSwitcherItems.map { it.primaryProfileKey },
        )
        assertEquals(MruMutationResult.Committed, engine.setPackageBlacklisted("com.slack", false, userId = 10))

        // 5A exclusion is isolated by userId
        assertEquals(
            MruMutationResult.Committed,
            engine.setEdgeExclusion("com.slack", EdgeExclusionMode.LEFT_ONLY, userId = 10),
        )
        assertEquals(EdgeExclusionMode.LEFT_ONLY, engine.exclusionForApp("com.slack", 10))
        assertEquals(EdgeExclusionMode.NONE, engine.exclusionForApp("com.slack", 0))
        assertEquals(EdgeExclusionMode.LEFT_ONLY, engine.state.value.edgeExclusions["com.slack@10"])

        // Failsafe MRU when (com.slack, 0) is active in foreground keeps (com.slack, 10) first!
        nowEpoch = 10_500L
        engine.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 4,
            eventPackageName = "com.slack",
            eventUserId = 10,
        )
        nowEpoch = 11_000L
        engine.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 5,
            eventPackageName = "com.slack",
            eventUserId = 0,
        )
        assertEquals(AppProfileKey("com.slack", 10), engine.state.value.quickSwitchTarget?.primaryProfileKey)

        // IOException rollback leaves memory/StateFlow unchanged
        store.writeStateError = IOException("disk_full")
        val failedPin = engine.pinApp(PinnedSetSlot.SHARED, "com.slack", userId = 10)
        assertTrue(failedPin is MruMutationResult.PersistenceFailed)
        assertTrue(engine.state.value.pinnedApps.sharedPinned.isEmpty())
        store.writeStateError = null

        // onAppForceClosed and onPackageRemoved for u10 preserve (com.slack, 0)
        assertEquals(MruMutationResult.Committed, engine.pinApp(PinnedSetSlot.SHARED, "com.slack", userId = 0))
        assertEquals(MruMutationResult.Committed, engine.pinApp(PinnedSetSlot.SHARED, "com.slack", userId = 10))
        engine.onAppForceClosed("com.slack", userId = 10)
        assertTrue(engine.state.value.pinnedApps.sharedPinned.any { it.primaryProfileKey == AppProfileKey("com.slack", 10) })
        engine.onPackageRemoved("com.slack", userId = 10)
        assertEquals(listOf(AppProfileKey("com.slack", 0)), engine.state.value.pinnedApps.sharedPinned.map { it.primaryProfileKey })
        engine.close()
    }

    @Test
    fun badgesIsolateProfilesPairPinsRespectCrossProfile1CSlotsAndUninstallPrunesSecondaryPairMember() = runTest {
        val slack0 = AppProfileKey("com.slack", 0)
        val slack10 = AppProfileKey("com.slack", 10)
        val discord10 = AppProfileKey("com.discord", 10)
        val chrome0 = AppProfileKey("com.android.chrome", 0)
        val homePkg = "com.google.android.apps.nexuslauncher"

        val catalogMap = mapOf(
            slack0 to LaunchableAppInfo("com.slack", "com.slack.Main", "Slack", userId = 0, isWorkProfile = false),
            slack10 to LaunchableAppInfo("com.slack", "com.slack.Main", "Slack", userId = 10, isWorkProfile = true),
            discord10 to LaunchableAppInfo("com.discord", "com.discord.Main", "Discord", userId = 10, isWorkProfile = true),
            chrome0 to LaunchableAppInfo("com.android.chrome", "com.android.chrome.Main", "Chrome", userId = 0, isWorkProfile = false),
        )
        val legacyCat = mapOf(
            "com.slack" to catalogMap.getValue(slack0),
            "com.android.chrome" to catalogMap.getValue(chrome0),
        )
        val catSnapshot = CatalogSnapshot.fromKeyedApps(appsByKey = catalogMap, isAuthoritative = true)

        // Counterexample (ii): MruListCombiner strictly isolates unreadBadgesByApp and legacy unreadBadgesByPackage from u10
        val combinerPinned = PinnedAppsConfig(
            sharedPinned = listOf(
                PinnedItemSpec("com.slack", userId = 0),
                PinnedItemSpec("com.slack", userId = 10),
                PinnedItemSpec("com.slack", secondaryPackageName = "com.slack", userId = 0, secondaryUserId = 10),
            ),
        )
        val authItems = MruListCombiner.buildItems(
            pinnedSlot = PinnedSetSlot.SHARED,
            pinnedApps = combinerPinned,
            mruEntries = emptyList(),
            blacklistedPackages = emptySet(),
            catalog = legacyCat,
            ownPackageName = "com.switchr.app",
            catalogSnapshot = catSnapshot,
            unreadBadgesByApp = mapOf(slack0 to 5),
            unreadBadgesByPackage = mapOf("com.slack" to 9),
            hasAuthoritativeAppBadges = true,
        )
        assertEquals(5, authItems[0].unreadBadgeCount)
        assertEquals(0, authItems[1].unreadBadgeCount)
        assertEquals(5, authItems[2].unreadBadgeCount)

        val legacyOnlyItems = MruListCombiner.buildItems(
            pinnedSlot = PinnedSetSlot.SHARED,
            pinnedApps = combinerPinned,
            mruEntries = emptyList(),
            blacklistedPackages = emptySet(),
            catalog = legacyCat,
            ownPackageName = "com.switchr.app",
            catalogSnapshot = catSnapshot,
            unreadBadgesByApp = emptyMap(),
            unreadBadgesByPackage = mapOf("com.slack" to 5),
            hasAuthoritativeAppBadges = false,
        )
        assertEquals(5, legacyOnlyItems[0].unreadBadgeCount)
        assertEquals(0, legacyOnlyItems[1].unreadBadgeCount)
        assertEquals(5, legacyOnlyItems[2].unreadBadgeCount)

        val suppressedLegacyWhenAuthoritativeEmpty = MruListCombiner.buildItems(
            pinnedSlot = PinnedSetSlot.SHARED,
            pinnedApps = combinerPinned,
            mruEntries = emptyList(),
            blacklistedPackages = emptySet(),
            catalog = legacyCat,
            ownPackageName = "com.switchr.app",
            catalogSnapshot = catSnapshot,
            unreadBadgesByApp = emptyMap(),
            unreadBadgesByPackage = mapOf("com.slack" to 5),
            hasAuthoritativeAppBadges = true,
        )
        assertTrue(suppressedLegacyWhenAuthoritativeEmpty.all { it.unreadBadgeCount == 0 })

        // Engine level 2E + 3B cross-profile AppPair + 1C PER_EDGE slot isolation + uninstall prune
        val store = FakePersistenceStore(
            MruPersistedState(
                pinnedSetBinding = PinnedSetBinding.PER_EDGE,
                mruEntries = listOf(
                    MruEntry("com.slack", lastActiveEpochMs = 4000L, userId = 0),
                    MruEntry("com.slack", lastActiveEpochMs = 3000L, userId = 10),
                    MruEntry("com.android.chrome", lastActiveEpochMs = 2000L, userId = 0),
                ),
            ),
        )
        val catalog = FakeCatalog(catSnapshot)
        val engine = MruEngine(
            catalog = catalog,
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = store,
            engineScope = backgroundScope,
        )
        engine.hydrate()

        // MruEngine filters ownPackageName & homePackages and never leaks slack@0 badge onto slack@10
        engine.updateUnreadBadges(
            mapOf(
                slack0 to 5,
                AppProfileKey("com.switchr.app", 0) to 99,
                AppProfileKey(homePkg, 0) to 12,
            ),
        )
        val mruLeftAfterBadges = engine.state.value.leftSwitcherItems
        assertEquals(5, mruLeftAfterBadges.first { it.primaryProfileKey == slack0 }.unreadBadgeCount)
        assertEquals(0, mruLeftAfterBadges.first { it.primaryProfileKey == slack10 }.unreadBadgeCount)

        // Cross-profile pair (slack@0 + slack@10) is valid, identical (slack@10 + slack@10) is rejected, and I/O failure rolls back
        assertTrue(engine.pinAppPair(PinnedSetSlot.LEFT, slack10, slack10) is MruMutationResult.ValidationRejected)
        store.writeStateError = IOException("disk_full")
        assertTrue(engine.pinAppPair(PinnedSetSlot.LEFT, slack0, slack10) is MruMutationResult.PersistenceFailed)
        assertTrue(engine.state.value.pinnedApps.leftPinned.isEmpty())
        store.writeStateError = null

        assertEquals(MruMutationResult.Committed, engine.pinApp(PinnedSetSlot.LEFT, "com.slack", userId = 0))
        assertEquals(MruMutationResult.Committed, engine.pinAppPair(PinnedSetSlot.LEFT, slack0, slack10))
        assertEquals(MruMutationResult.Committed, engine.pinAppPair(PinnedSetSlot.RIGHT, chrome0, discord10))
        assertEquals(2, engine.state.value.pinnedApps.leftPinned.size)
        assertEquals(1, engine.state.value.pinnedApps.rightPinned.size)

        // Toggling off the AppPair from LEFT slot preserves single homonym pin slack@0 on LEFT and preserves RIGHT slot!
        assertEquals(
            MruMutationResult.Committed,
            engine.togglePinFromEdge(
                edge = EdgeSide.LEFT,
                packageName = "com.slack",
                userId = 0,
                secondaryPackageName = "com.slack",
                secondaryUserId = 10,
            ),
        )
        assertEquals(1, engine.state.value.pinnedApps.leftPinned.size)
        assertFalse(engine.state.value.pinnedApps.leftPinned.single().isAppPair)
        assertEquals(slack0, engine.state.value.pinnedApps.leftPinned.single().primaryProfileKey)
        assertEquals(1, engine.state.value.pinnedApps.rightPinned.size)

        // Uninstalling secondary AppPair member discord@10 prunes chrome0+discord10 pair from RIGHT without touching LEFT!
        engine.onPackageRemoved("com.discord", userId = 10)
        assertTrue(engine.state.value.pinnedApps.rightPinned.isEmpty())
        assertEquals(1, engine.state.value.pinnedApps.leftPinned.size)
        engine.close()
    }

    @Test
    fun dualSplitScreenDemotionPrioritizesThirdAppSupportsMultiProfileFallbackAndCleansOnExitOrHome() = runTest {
        val slack0 = AppProfileKey("com.slack", 0)
        val slack10 = AppProfileKey("com.slack", 10)
        val chrome0 = AppProfileKey("com.android.chrome", 0)
        val docs0 = AppProfileKey("com.google.android.apps.docs", 0)
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val homeSet = setOf(homePkg)

        val catalogMap = mapOf(
            slack0 to LaunchableAppInfo("com.slack", "com.slack.Main", "Slack", userId = 0, isWorkProfile = false),
            slack10 to LaunchableAppInfo("com.slack", "com.slack.Main", "Slack Work", userId = 10, isWorkProfile = true),
            chrome0 to LaunchableAppInfo("com.android.chrome", "com.android.chrome.Main", "Chrome", userId = 0, isWorkProfile = false),
            docs0 to LaunchableAppInfo("com.google.android.apps.docs", "com.google.android.apps.docs.Main", "Docs", userId = 0, isWorkProfile = false),
        )
        val catSnapshot = CatalogSnapshot.fromKeyedApps(catalogMap, isAuthoritative = true)
        val fourEntries = listOf(
            MruEntry(slack0.packageName, lastActiveEpochMs = 4000L, userId = slack0.userId),
            MruEntry(slack10.packageName, lastActiveEpochMs = 3000L, userId = slack10.userId),
            MruEntry(chrome0.packageName, lastActiveEpochMs = 2000L, userId = chrome0.userId),
            MruEntry(docs0.packageName, lastActiveEpochMs = 1000L, userId = docs0.userId),
        )

        // 1. Happy path + Work Profile: {slack@0, slack@10} visible -> both demoted preserving relative order, Chrome first!
        val splitItems = MruListCombiner.buildItems(
            pinnedSlot = PinnedSetSlot.SHARED,
            pinnedApps = PinnedAppsConfig(),
            mruEntries = fourEntries,
            blacklistedPackages = emptySet(),
            catalog = emptyMap(),
            ownPackageName = ownPkg,
            homePackages = homeSet,
            currentExternalForegroundPackage = slack0.packageName,
            currentExternalForegroundUserId = slack0.userId,
            catalogSnapshot = catSnapshot,
            additionalVisibleForegroundApps = setOf(slack0, slack10),
        )
        assertEquals(listOf(chrome0, docs0, slack0, slack10), splitItems.map { it.primaryProfileKey })
        val splitQuick = MruListCombiner.resolveQuickSwitchTarget(
            mruEntries = fourEntries,
            currentExternalForegroundPackage = slack0.packageName,
            currentExternalForegroundUserId = slack0.userId,
            blacklistedPackages = emptySet(),
            catalog = emptyMap(),
            ownPackageName = ownPkg,
            homePackages = homeSet,
            catalogSnapshot = catSnapshot,
            additionalVisibleForegroundApps = setOf(slack0, slack10),
        )
        assertEquals(chrome0, splitQuick?.primaryProfileKey)

        // Work profile offered as 3rd app when {slack@0, chrome0} are the 2 visible split apps
        val crossProfileQuick = MruListCombiner.resolveQuickSwitchTarget(
            mruEntries = fourEntries,
            currentExternalForegroundPackage = slack0.packageName,
            currentExternalForegroundUserId = slack0.userId,
            blacklistedPackages = emptySet(),
            catalog = emptyMap(),
            ownPackageName = ownPkg,
            homePackages = homeSet,
            catalogSnapshot = catSnapshot,
            additionalVisibleForegroundApps = setOf(slack0, chrome0),
        )
        assertEquals(slack10, crossProfileQuick?.primaryProfileKey)

        // 2. Counterexample <= 2 eligible apps: falls back to demoting primary foreground only -> Slack@10 offered
        val twoEntries = fourEntries.take(2)
        val twoAppSplitItems = MruListCombiner.buildItems(
            pinnedSlot = PinnedSetSlot.SHARED,
            pinnedApps = PinnedAppsConfig(),
            mruEntries = twoEntries,
            blacklistedPackages = emptySet(),
            catalog = emptyMap(),
            ownPackageName = ownPkg,
            homePackages = homeSet,
            currentExternalForegroundPackage = slack0.packageName,
            currentExternalForegroundUserId = slack0.userId,
            catalogSnapshot = catSnapshot,
            additionalVisibleForegroundApps = setOf(slack0, slack10),
        )
        assertEquals(listOf(slack10, slack0), twoAppSplitItems.map { it.primaryProfileKey })
        assertEquals(
            slack10,
            MruListCombiner.resolveQuickSwitchTarget(
                mruEntries = twoEntries,
                currentExternalForegroundPackage = slack0.packageName,
                currentExternalForegroundUserId = slack0.userId,
                blacklistedPackages = emptySet(),
                catalog = emptyMap(),
                ownPackageName = ownPkg,
                homePackages = homeSet,
                catalogSnapshot = catSnapshot,
                additionalVisibleForegroundApps = setOf(slack0, slack10),
            )?.primaryProfileKey,
        )

        // 3. Reconcile two-phase synchronous recovery when exiting Split-Screen to Fullscreen slack@0 BEFORE MruEngine republishes
        val reconciledOnExitToA = MruListCombiner.reconcileItemsForLiveForeground(
            snapshotItems = splitItems,
            snapshotForegroundPackage = slack0.packageName,
            mostRecentChronologicalPackage = slack0.packageName,
            effectiveForegroundPackage = slack0.packageName,
            ownPackageName = ownPkg,
            homePackages = homeSet,
            snapshotForegroundUserId = slack0.userId,
            mostRecentChronologicalUserId = slack0.userId,
            effectiveForegroundUserId = slack0.userId,
            additionalVisibleForegroundApps = emptySet(),
            chronologicalMruOrder = listOf(slack0, slack10, chrome0, docs0),
            snapshotAdditionalVisibleApps = setOf(slack0, slack10),
        )
        assertEquals(listOf(slack10, chrome0, docs0, slack0), reconciledOnExitToA.map { it.primaryProfileKey })

        // resolveLiveQuickSwitchTargetKey preserves pinned App_B priority upon exit
        val pinnedBKey = MruListCombiner.resolveLiveQuickSwitchTargetKey(
            mruEntries = fourEntries,
            effectiveForegroundPackage = slack0.packageName,
            blacklistedPackages = emptySet(),
            ownPackageName = ownPkg,
            homePackages = homeSet,
            effectiveForegroundUserId = slack0.userId,
            additionalVisibleForegroundApps = emptySet(),
        )
        assertEquals(slack10, pinnedBKey)

        // 4. MruEngine integration: updateVisibleSplitApps normalizes < 2 valid apps, updates snapshot, and clears on Home / force-close
        val store = FakePersistenceStore(MruPersistedState(mruEntries = fourEntries))
        val engine = MruEngine(
            catalog = FakeCatalog(catSnapshot),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(homeSet),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = store,
            engineScope = backgroundScope,
        )
        engine.hydrate()
        engine.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 1,
            eventPackageName = slack0.packageName,
            eventUserId = slack0.userId,
        )

        // Only 1 valid app after filtering home/own -> normalized to emptySet()
        engine.updateVisibleSplitApps(setOf(slack0, AppProfileKey(homePkg, 0)))
        assertEquals(emptySet<AppProfileKey>(), engine.state.value.visibleSplitForegroundApps)

        // Valid pair {slack0, slack10} demotes both and makes chrome0 quickSwitchTarget
        engine.updateVisibleSplitApps(linkedSetOf(slack0, slack10))
        assertEquals(setOf(slack0, slack10), engine.state.value.visibleSplitForegroundApps)
        assertEquals(chrome0, engine.state.value.quickSwitchTarget?.primaryProfileKey)
        assertEquals(listOf(chrome0, docs0, slack0, slack10), engine.state.value.leftSwitcherItems.map { it.primaryProfileKey })

        // Returning Home clears visibleSplitForegroundApps cleanly and preserves newest chrome/slack0 in MRU
        engine.recordHomeForeground(homePkg)
        assertEquals(emptySet<AppProfileKey>(), engine.state.value.visibleSplitForegroundApps)
        assertEquals(slack0, engine.state.value.leftSwitcherItems.first().primaryProfileKey)

        // Re-arm split then force-close slack@10 -> drops below 2 -> normalized back to emptySet()
        engine.recordWindowStateChanged(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 1,
            eventPackageName = slack0.packageName,
            eventUserId = slack0.userId,
        )
        engine.updateVisibleSplitApps(linkedSetOf(slack0, slack10))
        assertEquals(setOf(slack0, slack10), engine.state.value.visibleSplitForegroundApps)
        engine.onAppForceClosed(slack10.packageName, slack10.userId)
        assertEquals(emptySet<AppProfileKey>(), engine.state.value.visibleSplitForegroundApps)
        engine.close()
    }

    @Test
    fun usageStatsBootstrapAndMergeConsolidateHostedGoogleComponentsWithoutPollutingWithHostOrMerchantSheets() = runTest {
        val gemini = HostedAppIdentityResolver.GEMINI_STUB_PACKAGE
        val lens = HostedAppIdentityResolver.LENS_STUB_PACKAGE
        val wallet = HostedAppIdentityResolver.WALLET_STUB_PACKAGE
        val assistant = HostedAppIdentityResolver.ASSISTANT_STUB_PACKAGE
        val gsa = HostedAppIdentityResolver.GSA_PACKAGE
        val gms = HostedAppIdentityResolver.GMS_PACKAGE
        val slackWork = AppProfileKey("com.slack", 10)

        val catalogMap = linkedMapOf(
            AppProfileKey(gemini, 0) to LaunchableAppInfo(
                packageName = gemini,
                activityName = "com.google.android.apps.bard.shellapp.BardEntryPointActivity",
                label = "Gemini",
            ),
            AppProfileKey(lens, 0) to LaunchableAppInfo(
                packageName = lens,
                activityName = "com.google.ar.lens.LensEntryActivity",
                label = "Lens",
            ),
            AppProfileKey(wallet, 0) to LaunchableAppInfo(
                packageName = wallet,
                activityName = "com.google.android.apps.walletnfcrel.WalletEntry",
                label = "Wallet",
            ),
            AppProfileKey(gsa, 0) to LaunchableAppInfo(
                packageName = gsa,
                activityName = HostedAppIdentityResolver.GSA_PRIMARY_SEARCH_ACTIVITY,
                label = "Google",
            ),
            slackWork to LaunchableAppInfo(
                packageName = "com.slack",
                activityName = "com.slack.Main",
                label = "Slack Work",
                userId = 10,
                isWorkProfile = true,
            ),
        )
        val catSnapshot = CatalogSnapshot.fromKeyedApps(catalogMap, isAuthoritative = true)

        val usageEvents = listOf(
            UsageResumeEvent(gemini, "com.google.android.apps.bard.shellapp.BardEntryPointActivity", 10_000L),
            UsageResumeEvent(
                gsa,
                "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinMainActivity",
                10_045L,
            ),
            UsageResumeEvent(gms, "com.google.android.gms.wallet.PaymentSheetActivity", 10_060L),
            UsageResumeEvent(gsa, "com.google.android.apps.googleassistant.AssistantEntry", 10_070L),
        )

        val mergeOutcome = MruEngine.mergePersistedAndUsageEvents(
            inMemoryMru = emptyList(),
            diskMru = listOf(MruEntry("com.slack", "com.slack.Main", 5_000L, userId = 10)),
            usageEvents = usageEvents,
            pendingPreHydrationEntries = emptyList(),
            catalogSnapshot = catSnapshot,
            ownPackageName = "com.switchr.app",
            knownNonAppPackages = emptySet(),
            nowMs = 20_000L,
        )
        assertEquals(
            listOf(AppProfileKey(gemini, 0), slackWork),
            mergeOutcome.mergedEntries.map { it.profileKey },
        )
        assertEquals(
            "com.google.android.apps.bard.shellapp.BardEntryPointActivity",
            mergeOutcome.mergedEntries.first().activityName,
        )
        assertEquals(10_045L, mergeOutcome.mergedEntries.first().lastActiveEpochMs)
        assertFalse(mergeOutcome.mergedEntries.any { it.packageName == gsa || it.packageName == gms || it.packageName == assistant })

        // Explicit SearchActivity IS accepted as GSA, while merchant .gms.wallet.* & uninstalled assistant are ignored
        val searchMerge = MruEngine.mergePersistedAndUsageEvents(
            inMemoryMru = emptyList(),
            diskMru = emptyList(),
            usageEvents = listOf(
                UsageResumeEvent(gsa, HostedAppIdentityResolver.GSA_PRIMARY_SEARCH_ACTIVITY, 11_000L),
            ),
            pendingPreHydrationEntries = emptyList(),
            catalogSnapshot = catSnapshot,
            ownPackageName = "com.switchr.app",
            knownNonAppPackages = emptySet(),
            nowMs = 20_000L,
        )
        assertEquals(listOf(AppProfileKey(gsa, 0)), searchMerge.mergedEntries.map { it.profileKey })

        // Cold hydrate() via MruEngine sets foreground to Gemini (not GSA) and preserves u10
        val store = FakePersistenceStore(
            MruPersistedState(mruEntries = listOf(MruEntry("com.slack", "com.slack.Main", 5_000L, userId = 10))),
        )
        val usageGateway = FakeUsageStatsGateway(
            permissionState = UsageStatsPermissionState.GRANTED,
            events = usageEvents,
        )
        val engine = MruEngine(
            catalog = FakeCatalog(catSnapshot),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf("com.google.android.apps.nexuslauncher")),
            usageStatsGateway = usageGateway,
            persistence = store,
            clock = MruClock { 20_000L },
            engineScope = backgroundScope,
        )
        val snap = engine.hydrate()
        assertEquals(gemini, snap.currentExternalForegroundPackage)
        assertEquals(0, snap.currentExternalForegroundUserId)
        assertEquals(listOf(AppProfileKey(gemini, 0), slackWork), snap.mruHistory.map { it.profileKey })
        assertEquals(slackWork, snap.quickSwitchTarget?.primaryProfileKey)
        engine.close()
    }

    @Test
    fun unknownExternalForegroundPreservesWebApkFiltersChromeHostsAndEnforcesCausalWindow() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val slackPkg = "com.slack"
        val spotifyPkg = "com.spotify.music"
        val chromePkg = WebApkIdentityResolver.CHROME_PACKAGE
        val whatsappPkg = "com.whatsapp"
        val pwaA = "org.chromium.webapk.a1b2c3"
        val pwaB = "org.chromium.webapk.d4e5f6"
        val slackWork = AppProfileKey(slackPkg, 10)

        val catalogMap = linkedMapOf(
            AppProfileKey(slackPkg, 0) to LaunchableAppInfo(slackPkg, "com.slack.Main", "Slack"),
            slackWork to LaunchableAppInfo(slackPkg, "com.slack.Main", "Slack Work", userId = 10, isWorkProfile = true),
            AppProfileKey(spotifyPkg, 0) to LaunchableAppInfo(spotifyPkg, "com.spotify.Main", "Spotify"),
            AppProfileKey(whatsappPkg, 0) to LaunchableAppInfo(whatsappPkg, "com.whatsapp.Main", "WhatsApp"),
            AppProfileKey(chromePkg, 0) to LaunchableAppInfo(chromePkg, "org.chromium.chrome.browser.ChromeTabbedActivity", "Chrome"),
            AppProfileKey(pwaA, 0) to LaunchableAppInfo(pwaA, "org.chromium.webapk.shell_apk.h2o.H2OOpaqueMainActivity", "PWA A"),
            AppProfileKey(pwaB, 0) to LaunchableAppInfo(pwaB, "org.chromium.webapk.shell_apk.h2o.H2OOpaqueMainActivity", "PWA B"),
        )
        val catSnapshot = CatalogSnapshot.fromKeyedApps(catalogMap, isAuthoritative = true)

        // 1. Combiner contract: snapshotForeground=Slack demoted -> effectiveForeground=null restores Slack at index 0
        val slackItem = SwitcherItemModel(slackPkg, label = "Slack", isPinned = false)
        val spotifyItem = SwitcherItemModel(spotifyPkg, label = "Spotify", isPinned = false)
        val pwaAItem = SwitcherItemModel(pwaA, label = "PWA A", isPinned = false)
        val reconciledSlack = MruListCombiner.reconcileItemsForLiveForeground(
            snapshotItems = listOf(spotifyItem, slackItem),
            snapshotForegroundPackage = slackPkg,
            mostRecentChronologicalPackage = slackPkg,
            effectiveForegroundPackage = null,
            ownPackageName = ownPkg,
            homePackages = setOf(homePkg),
            chronologicalMruOrder = listOf(AppProfileKey(slackPkg, 0), AppProfileKey(spotifyPkg, 0)),
        )
        assertEquals(listOf(slackPkg, spotifyPkg), reconciledSlack.map { it.packageName })

        val reconciledPwa = MruListCombiner.reconcileItemsForLiveForeground(
            snapshotItems = listOf(spotifyItem, pwaAItem),
            snapshotForegroundPackage = pwaA,
            mostRecentChronologicalPackage = pwaA,
            effectiveForegroundPackage = pwaA,
            ownPackageName = ownPkg,
            homePackages = setOf(homePkg),
            chronologicalMruOrder = listOf(AppProfileKey(pwaA, 0), AppProfileKey(spotifyPkg, 0)),
        )
        assertEquals(listOf(spotifyPkg, pwaA), reconciledPwa.map { it.packageName })

        // 2. Engine dual counterexamples: non-WebAPK clears to null without touching disk/mruEntries/splitApps;
        //    WebAPK foreground is preserved demoted at end with Spotify first.
        var nowMs = 20_500L
        var diskWrites = 0
        val initialDisk = MruPersistedState(
            mruEntries = listOf(
                MruEntry(slackPkg, "com.slack.Main", 2_000L, userId = 0),
                MruEntry(spotifyPkg, "com.spotify.Main", 1_000L, userId = 0),
            ),
        )
        val store = object : MruPersistenceStore {
            var data = initialDisk
            override suspend fun readState(): MruPersistedState = data
            override suspend fun writeState(state: MruPersistedState) {
                diskWrites++
                data = state
            }
            override suspend fun writeMruEntries(entries: List<MruEntry>) {
                diskWrites++
                data = data.copy(mruEntries = entries)
            }
        }
        val usageGateway = FakeUsageStatsGateway(
            permissionState = UsageStatsPermissionState.GRANTED,
            events = emptyList(),
        )
        val engine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catSnapshot),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = usageGateway,
            persistence = store,
            clock = MruClock { nowMs },
            engineScope = backgroundScope,
        )
        engine.hydrate()
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, spotifyPkg)
        nowMs = 21_000L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 2, slackPkg)
        assertEquals(slackPkg, engine.state.value.currentExternalForegroundPackage)
        engine.updateVisibleSplitApps(setOf(AppProfileKey(slackPkg, 0), AppProfileKey(spotifyPkg, 0)))
        val writesBeforeUnknown = diskWrites
        val mruBeforeUnknown = engine.state.value.mruHistory

        engine.recordUnknownExternalForeground()
        assertNull(engine.state.value.currentExternalForegroundPackage)
        assertEquals(slackPkg, engine.state.value.quickSwitchTarget?.packageName)
        assertEquals(listOf(slackPkg, spotifyPkg), engine.state.value.leftSwitcherItems.map { it.packageName })
        assertEquals(mruBeforeUnknown, engine.state.value.mruHistory)
        assertEquals(writesBeforeUnknown, diskWrites)
        assertEquals(
            setOf(AppProfileKey(slackPkg, 0), AppProfileKey(spotifyPkg, 0)),
            engine.state.value.visibleSplitForegroundApps,
        )

        // Chrome WebAPK host event passed to processWindowStateSignal must be ignored
        nowMs = 21_100L
        engine.recordWindowStateChanged(
            WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            620,
            chromePkg,
            eventClassName = "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
        )
        assertNull(engine.state.value.currentExternalForegroundPackage)

        // WebAPK foreground is preserved across recordUnknownExternalForeground()
        nowMs = 21_200L
        engine.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 3, pwaA)
        assertEquals(pwaA, engine.state.value.currentExternalForegroundPackage)
        assertEquals(slackPkg, engine.state.value.quickSwitchTarget?.packageName)
        engine.recordUnknownExternalForeground()
        assertEquals(pwaA, engine.state.value.currentExternalForegroundPackage)
        assertEquals(slackPkg, engine.state.value.quickSwitchTarget?.packageName)

        // 3. Causal continuity 5_000 ms in resolveRecentWebApkFromUsageStats
        nowMs = 10_000L
        usageGateway.events = listOf(
            UsageResumeEvent(pwaB, "H2OOpaqueMainActivity", 2_000L),
            UsageResumeEvent(chromePkg, "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity", 2_050L),
            UsageResumeEvent(whatsappPkg, "com.whatsapp.Main", 5_000L),
            UsageResumeEvent(chromePkg, "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity", 9_500L),
        )
        assertNull(engine.resolveRecentWebApkFromUsageStats(15_000L))

        nowMs = 20_500L
        usageGateway.events = listOf(
            UsageResumeEvent(pwaA, "H2OOpaqueMainActivity", 0L),
            UsageResumeEvent(chromePkg, "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity", 50L),
            UsageResumeEvent(chromePkg, "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity", 20_000L),
        )
        assertNull(engine.resolveRecentWebApkFromUsageStats(30_000L))

        nowMs = 10_000L
        usageGateway.events = listOf(
            UsageResumeEvent(whatsappPkg, "com.whatsapp.Main", 5_000L),
            UsageResumeEvent(pwaA, "H2OOpaqueMainActivity", 9_500L),
            UsageResumeEvent(chromePkg, "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity", 9_560L),
        )
        assertEquals(AppProfileKey(pwaA, 0), engine.resolveRecentWebApkFromUsageStats(15_000L))
        engine.close()

        // 4. Pre-hydration pendingPreHydrationExternalUnknown isolates Slack without mimicking HOME or clobbering pwaA
        val preSlackEngine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catSnapshot),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(),
            clock = MruClock { 30_000L },
            engineScope = backgroundScope,
        )
        preSlackEngine.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, slackPkg)
        preSlackEngine.enqueueUnknownExternalForeground()
        preSlackEngine.awaitEventQueueIdle()
        val preSlackSnap = preSlackEngine.hydrate()
        assertEquals(slackPkg, preSlackSnap.mruHistory.firstOrNull()?.packageName)
        assertNull(preSlackSnap.currentExternalForegroundPackage)
        preSlackEngine.close()

        val prePwaEngine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catSnapshot),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(),
            clock = MruClock { 30_000L },
            engineScope = backgroundScope,
        )
        prePwaEngine.enqueueWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, pwaA)
        prePwaEngine.enqueueUnknownExternalForeground()
        prePwaEngine.awaitEventQueueIdle()
        val prePwaSnap = prePwaEngine.hydrate()
        assertEquals(pwaA, prePwaSnap.currentExternalForegroundPackage)
        prePwaEngine.close()

        // 5. UsageStats host filtering preserves ChromeTabbedActivity/Main/null/CustomTabActivity and u10 entries
        val hostClasses = listOf(
            "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            "WebappActivity0",
            "org.chromium.chrome.browser.webapps.WebApkActivity",
            "org.chromium.chrome.browser.webapps.H2OOpaqueMainActivity",
            "org.chromium.chrome.browser.webapps.H2OMainActivity",
        )
        val filteredEvents = hostClasses.mapIndexed { idx, cls ->
            UsageResumeEvent(chromePkg, cls, 12_000L + idx * 10L)
        }
        val filteredMerge = MruEngine.mergePersistedAndUsageEvents(
            inMemoryMru = emptyList(),
            diskMru = listOf(MruEntry(slackPkg, "com.slack.Main", 5_000L, userId = 10)),
            usageEvents = filteredEvents,
            pendingPreHydrationEntries = emptyList(),
            catalogSnapshot = catSnapshot,
            ownPackageName = ownPkg,
            knownNonAppPackages = emptySet(),
            nowMs = 20_000L,
        )
        assertEquals(listOf(slackWork), filteredMerge.mergedEntries.map { it.profileKey })

        val realChromeActivities = listOf(
            "org.chromium.chrome.browser.ChromeTabbedActivity",
            "com.google.android.apps.chrome.Main",
            null,
            "org.chromium.chrome.browser.customtabs.CustomTabActivity",
        )
        for (cls in realChromeActivities) {
            val realMerge = MruEngine.mergePersistedAndUsageEvents(
                inMemoryMru = emptyList(),
                diskMru = listOf(MruEntry(slackPkg, "com.slack.Main", 5_000L, userId = 10)),
                usageEvents = listOf(UsageResumeEvent(chromePkg, cls, 13_000L)),
                pendingPreHydrationEntries = emptyList(),
                catalogSnapshot = catSnapshot,
                ownPackageName = ownPkg,
                knownNonAppPackages = emptySet(),
                nowMs = 20_000L,
            )
            assertEquals(
                listOf(AppProfileKey(chromePkg, 0), slackWork),
                realMerge.mergedEntries.map { it.profileKey },
            )
        }

        // Cold hydrate() also ignores filtered host events so Chrome never overwrites foreground
        val hydrateHostEngine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catSnapshot),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(
                permissionState = UsageStatsPermissionState.GRANTED,
                events = filteredEvents,
            ),
            persistence = FakePersistenceStore(
                MruPersistedState(mruEntries = listOf(MruEntry(slackPkg, "com.slack.Main", 5_000L, userId = 10))),
            ),
            clock = MruClock { 20_000L },
            engineScope = backgroundScope,
        )
        val hostHydrated = hydrateHostEngine.hydrate()
        assertNull(hostHydrated.currentExternalForegroundPackage)
        assertEquals(listOf(slackWork), hostHydrated.mruHistory.map { it.profileKey })
        hydrateHostEngine.close()
    }

    private class FakeLifecycleUsageStatsGateway(
        var permissionState: UsageStatsPermissionState = UsageStatsPermissionState.GRANTED,
        var onQuery: (beginEpochMs: Long, endEpochMs: Long) -> List<UsageLifecycleEvent> = { _, _ -> emptyList() },
    ) : UsageStatsGateway {
        val queriedRanges = ArrayList<Pair<Long, Long>>()

        override fun checkPermission(): UsageStatsPermissionState = permissionState

        override fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent> = emptyList()

        override fun queryLifecycleEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageLifecycleEvent> {
            queriedRanges += beginEpochMs to endEpochMs
            return onQuery(beginEpochMs, endEpochMs)
        }
    }

    @Test
    fun windowStateEventSignalValidatesProvisionalChainIdAndCopies() {
        val base = WindowStateEventSignal(
            eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
            eventWindowId = 758,
            eventPackageName = "com.pedidosya",
            capturedAtEpochMs = 60_000L,
            eventUserId = 0,
            provisionalChainId = 42L,
        )
        assertEquals(42L, base.provisionalChainId)
        assertEquals(base, base.copy())
        assertEquals(base.hashCode(), base.copy().hashCode())
        assertTrue(base.toString().contains("provisionalChainId=42"))
        assertEquals(0L, base.copy(provisionalChainId = 0L).provisionalChainId)
        assertThrowsIllegalArgument("negative provisionalChainId") {
            WindowStateEventSignal(
                eventType = WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                eventWindowId = 758,
                eventPackageName = "com.pedidosya",
                capturedAtEpochMs = 60_000L,
                provisionalChainId = -1L,
            )
        }
    }

    @Test
    fun dualProfileUsageStatsAttributionAndFailClosedGuards() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val dualPkg = "com.pedidosya"
        val slackPkg = "com.slack"
        val workOnlyPkg = "com.work.only"
        val triPkg = "com.tri.profile"
        val webApkPkg = "org.chromium.webapk.a1234567890"
        val chromePkg = WebApkIdentityResolver.CHROME_PACKAGE

        val catalog = CatalogSnapshot.fromKeyedApps(
            mapOf(
                AppProfileKey(dualPkg, 0) to LaunchableAppInfo(dualPkg, "$dualPkg.MainActivity", "PedidosYa", 0, false),
                AppProfileKey(dualPkg, 10) to LaunchableAppInfo(dualPkg, "$dualPkg.MainActivity", "PedidosYa Work", 10, true),
                AppProfileKey(slackPkg, 0) to LaunchableAppInfo(slackPkg, "$slackPkg.Main", "Slack", 0, false),
                AppProfileKey(workOnlyPkg, 10) to LaunchableAppInfo(workOnlyPkg, "$workOnlyPkg.Main", "WorkA", 10, true),
                AppProfileKey(triPkg, 0) to LaunchableAppInfo(triPkg, "$triPkg.Main", "Tri0", 0, false),
                AppProfileKey(triPkg, 10) to LaunchableAppInfo(triPkg, "$triPkg.Main", "Tri10", 10, true),
                AppProfileKey(triPkg, 11) to LaunchableAppInfo(triPkg, "$triPkg.Main", "Tri11", 11, true),
                AppProfileKey(webApkPkg, 0) to LaunchableAppInfo(webApkPkg, "H2OOpaqueMainActivity", "PWA", 0, false),
                AppProfileKey(chromePkg, 0) to LaunchableAppInfo(chromePkg, "org.chromium.chrome.browser.ChromeTabbedActivity", "Chrome", 0, false),
                AppProfileKey(chromePkg, 10) to LaunchableAppInfo(chromePkg, "org.chromium.chrome.browser.ChromeTabbedActivity", "Chrome W", 10, true),
                AppProfileKey(HostedAppIdentityResolver.GEMINI_STUB_PACKAGE, 0) to
                    LaunchableAppInfo(HostedAppIdentityResolver.GEMINI_STUB_PACKAGE, "GeminiAct", "Gemini", 0, false),
                AppProfileKey(HostedAppIdentityResolver.GEMINI_STUB_PACKAGE, 10) to
                    LaunchableAppInfo(HostedAppIdentityResolver.GEMINI_STUB_PACKAGE, "GeminiAct", "Gemini W", 10, true),
                AppProfileKey(HostedAppIdentityResolver.WALLET_STUB_PACKAGE, 0) to
                    LaunchableAppInfo(HostedAppIdentityResolver.WALLET_STUB_PACKAGE, "WalletAct", "Wallet", 0, false),
                AppProfileKey(HostedAppIdentityResolver.WALLET_STUB_PACKAGE, 10) to
                    LaunchableAppInfo(HostedAppIdentityResolver.WALLET_STUB_PACKAGE, "WalletAct", "Wallet W", 10, true),
            ),
        )

        var nowMs = 10_000L
        val gateway = FakeLifecycleUsageStatsGateway()
        val engine = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = gateway,
            persistence = FakePersistenceStore(),
            clock = MruClock { nowMs },
            engineScope = backgroundScope,
        )
        engine.hydrate()

        // 1. u0 warm resume -> 0
        nowMs = 10_150L
        gateway.queriedRanges.clear()
        gateway.onQuery = { _, _ ->
            listOf(
                UsageLifecycleEvent(slackPkg, "$slackPkg.Main", UsageLifecycleEventKind.ACTIVITY_PAUSED, 9_900L),
                UsageLifecycleEvent(dualPkg, "$dualPkg.MainActivity", UsageLifecycleEventKind.ACTIVITY_RESUMED, 10_020L),
            )
        }
        assertEquals(
            0,
            engine.resolveDualProfileUserIdFromUsageStats(
                packageName = dualPkg,
                secondaryUserId = 10,
                transitionStartedEpochMs = 10_000L,
                prevForegroundApp = AppProfileKey(slackPkg, 0),
            ),
        )
        assertEquals(1, gateway.queriedRanges.size)

        // 2. LoginActivity STOPPED after MainActivity RESUMED in u0 keeps u0
        gateway.onQuery = { _, _ ->
            listOf(
                UsageLifecycleEvent(dualPkg, "$dualPkg.MainActivity", UsageLifecycleEventKind.ACTIVITY_RESUMED, 10_020L),
                UsageLifecycleEvent(dualPkg, "$dualPkg.LoginActivity", UsageLifecycleEventKind.ACTIVITY_STOPPED, 10_060L),
            )
        }
        assertEquals(
            0,
            engine.resolveDualProfileUserIdFromUsageStats(
                packageName = dualPkg,
                secondaryUserId = 10,
                transitionStartedEpochMs = 10_000L,
                prevForegroundApp = AppProfileKey(slackPkg, 0),
            ),
        )

        // 3. Work A (u10) -> Dual B (u10) after 3h without u0 events triggers 15 min -> 24 h fallback
        val threeHoursAgo = 10_000L
        nowMs = threeHoursAgo + 3L * 60L * 60L * 1_000L
        val transitionStart = nowMs - 150L
        gateway.queriedRanges.clear()
        gateway.onQuery = { beginMs, _ ->
            if (transitionStart - beginMs <= MruEngine.DUAL_PROFILE_FAST_LOOKBACK_MS) {
                emptyList()
            } else {
                listOf(UsageLifecycleEvent(slackPkg, "$slackPkg.Main", UsageLifecycleEventKind.ACTIVITY_PAUSED, threeHoursAgo))
            }
        }
        assertEquals(
            10,
            engine.resolveDualProfileUserIdFromUsageStats(
                packageName = dualPkg,
                secondaryUserId = 10,
                transitionStartedEpochMs = transitionStart,
                prevForegroundApp = AppProfileKey(workOnlyPkg, 10),
            ),
        )
        assertEquals(2, gateway.queriedRanges.size)

        // 4. pkg@u0 -> pkg@u10 (Split-Screen personalAlreadyMappedOnOtherWindow = true AND sequential PAUSED)
        gateway.onQuery = { _, _ ->
            listOf(UsageLifecycleEvent(dualPkg, "$dualPkg.MainActivity", UsageLifecycleEventKind.ACTIVITY_RESUMED, transitionStart - 30_000L))
        }
        assertEquals(
            10,
            engine.resolveDualProfileUserIdFromUsageStats(
                packageName = dualPkg,
                secondaryUserId = 10,
                transitionStartedEpochMs = transitionStart,
                isSplitScreenActive = true,
                personalAlreadyMappedOnOtherWindow = true,
                prevForegroundApp = AppProfileKey(dualPkg, 0),
            ),
        )
        gateway.onQuery = { _, _ ->
            listOf(
                UsageLifecycleEvent(dualPkg, "$dualPkg.MainActivity", UsageLifecycleEventKind.ACTIVITY_RESUMED, transitionStart - 30_000L),
                UsageLifecycleEvent(dualPkg, "$dualPkg.MainActivity", UsageLifecycleEventKind.ACTIVITY_PAUSED, transitionStart - 20L),
            )
        }
        assertEquals(
            10,
            engine.resolveDualProfileUserIdFromUsageStats(
                packageName = dualPkg,
                secondaryUserId = 10,
                transitionStartedEpochMs = transitionStart,
                prevForegroundApp = AppProfileKey(dualPkg, 0),
            ),
        )

        // 5. u0 crashed 30 min ago without PAUSED before Work A (u10) -> Dual B (u10) returns 10
        val thirtyMinAgo = nowMs - 30L * 60L * 1_000L
        gateway.onQuery = { beginMs, _ ->
            if (transitionStart - beginMs <= MruEngine.DUAL_PROFILE_FAST_LOOKBACK_MS) {
                emptyList()
            } else {
                listOf(UsageLifecycleEvent(dualPkg, "$dualPkg.MainActivity", UsageLifecycleEventKind.ACTIVITY_RESUMED, thirtyMinAgo))
            }
        }
        assertEquals(
            10,
            engine.resolveDualProfileUserIdFromUsageStats(
                packageName = dualPkg,
                secondaryUserId = 10,
                transitionStartedEpochMs = transitionStart,
                prevForegroundApp = AppProfileKey(workOnlyPkg, 10),
            ),
        )

        // 6. Fail-closed: DENIED, UNAVAILABLE, 0 events, future/backward skew, >60s jump, >1 secondary profile, WebAPK
        gateway.permissionState = UsageStatsPermissionState.DENIED
        assertNull(engine.resolveDualProfileUserIdFromUsageStats(dualPkg, 10, transitionStart))
        gateway.permissionState = UsageStatsPermissionState.UNAVAILABLE
        assertNull(engine.resolveDualProfileUserIdFromUsageStats(dualPkg, 10, transitionStart))
        gateway.permissionState = UsageStatsPermissionState.GRANTED
        gateway.onQuery = { _, _ -> emptyList() }
        assertNull(engine.resolveDualProfileUserIdFromUsageStats(dualPkg, 10, transitionStart))
        gateway.onQuery = { _, _ ->
            listOf(UsageLifecycleEvent(slackPkg, "$slackPkg.Main", UsageLifecycleEventKind.ACTIVITY_RESUMED, nowMs + 6_000L))
        }
        assertNull(engine.resolveDualProfileUserIdFromUsageStats(dualPkg, 10, transitionStart))
        gateway.onQuery = { _, _ ->
            listOf(UsageLifecycleEvent(slackPkg, "$slackPkg.Main", UsageLifecycleEventKind.ACTIVITY_RESUMED, transitionStart - 500L))
        }
        assertNull(engine.resolveDualProfileUserIdFromUsageStats(dualPkg, 10, nowMs + 6_000L))
        assertNull(engine.resolveDualProfileUserIdFromUsageStats(dualPkg, 10, nowMs - 61_000L))
        assertNull(engine.resolveDualProfileUserIdFromUsageStats(triPkg, 10, transitionStart))
        assertNull(engine.resolveDualProfileUserIdFromUsageStats(webApkPkg, 10, transitionStart))

        // 7. Hosted apps (Gemini in GSA, Wallet in GMS), unclassified GSA fail-closed, Chrome WebAPK host excluded
        gateway.onQuery = { _, _ ->
            listOf(
                UsageLifecycleEvent(
                    HostedAppIdentityResolver.GSA_PACKAGE,
                    "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity",
                    UsageLifecycleEventKind.ACTIVITY_RESUMED,
                    transitionStart + 20L,
                ),
            )
        }
        assertEquals(
            0,
            engine.resolveDualProfileUserIdFromUsageStats(
                HostedAppIdentityResolver.GEMINI_STUB_PACKAGE,
                10,
                transitionStart,
                prevForegroundApp = AppProfileKey(slackPkg, 0),
            ),
        )
        gateway.onQuery = { _, _ ->
            listOf(
                UsageLifecycleEvent(
                    HostedAppIdentityResolver.GSA_PACKAGE,
                    "com.google.android.apps.search.someinternal.InternalActivity",
                    UsageLifecycleEventKind.ACTIVITY_RESUMED,
                    transitionStart + 10L,
                ),
            )
        }
        assertEquals(
            0,
            engine.resolveDualProfileUserIdFromUsageStats(
                HostedAppIdentityResolver.GEMINI_STUB_PACKAGE,
                10,
                transitionStart,
                prevForegroundApp = AppProfileKey(workOnlyPkg, 10),
            ),
        )
        gateway.onQuery = { _, _ ->
            listOf(
                UsageLifecycleEvent(
                    HostedAppIdentityResolver.GMS_PACKAGE,
                    "com.google.android.gms.pay.main.PayActivity",
                    UsageLifecycleEventKind.ACTIVITY_RESUMED,
                    transitionStart + 20L,
                ),
            )
        }
        assertEquals(
            0,
            engine.resolveDualProfileUserIdFromUsageStats(
                HostedAppIdentityResolver.WALLET_STUB_PACKAGE,
                10,
                transitionStart,
                prevForegroundApp = AppProfileKey(slackPkg, 0),
            ),
        )
        gateway.onQuery = { _, _ ->
            listOf(
                UsageLifecycleEvent(
                    HostedAppIdentityResolver.GMS_PACKAGE,
                    "com.google.android.gms.pay.main.PayActivity",
                    UsageLifecycleEventKind.ACTIVITY_RESUMED,
                    transitionStart - 10_000L,
                ),
                UsageLifecycleEvent(
                    HostedAppIdentityResolver.GMS_PACKAGE,
                    "com.google.android.gms.pay.main.PayActivity",
                    UsageLifecycleEventKind.ACTIVITY_PAUSED,
                    transitionStart - 50L,
                ),
            )
        }
        assertEquals(
            10,
            engine.resolveDualProfileUserIdFromUsageStats(
                HostedAppIdentityResolver.WALLET_STUB_PACKAGE,
                10,
                transitionStart,
                prevForegroundApp = AppProfileKey(workOnlyPkg, 10),
            ),
        )
        // Chrome WebAPK host event counts as healthy without polluting Chrome u0
        gateway.onQuery = { _, _ ->
            listOf(
                UsageLifecycleEvent(
                    chromePkg,
                    "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
                    UsageLifecycleEventKind.ACTIVITY_RESUMED,
                    transitionStart + 20L,
                ),
            )
        }
        assertEquals(
            10,
            engine.resolveDualProfileUserIdFromUsageStats(
                chromePkg,
                10,
                transitionStart,
                prevForegroundApp = AppProfileKey(workOnlyPkg, 10),
            ),
        )
        engine.close()
    }

    @Test
    fun provisionalChainBackupsResistChain0RaceLateEventAndSiblingChains() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val pkg = "com.pedidosya"
        val slackPkg = "com.slack"
        val catalog = CatalogSnapshot.fromKeyedApps(
            mapOf(
                AppProfileKey(pkg, 0) to LaunchableAppInfo(pkg, "$pkg.Main0", "PedidosYa", 0, false),
                AppProfileKey(pkg, 10) to LaunchableAppInfo(pkg, "$pkg.Main10", "PedidosYa W", 10, true),
                AppProfileKey(slackPkg, 0) to LaunchableAppInfo(slackPkg, "$slackPkg.Main", "Slack", 0, false),
            ),
        )

        // (R2-1a) Split-Screen chain=0 of same package must NOT erase chain N's backup
        val storeA = FakePersistenceStore(
            MruPersistedState(mruEntries = listOf(MruEntry(pkg, "$pkg.Main0", 50_000L, 0))),
        )
        var nowA = 60_000L
        val engA = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = storeA,
            clock = MruClock { nowA },
            engineScope = backgroundScope,
        )
        engA.hydrate()
        engA.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 790, pkg, eventUserId = 0, provisionalChainId = 1L)
        assertEquals(0, storeA.writeMruCount)
        nowA = 60_500L
        engA.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, eventUserId = 0, provisionalChainId = 0L)
        engA.correctProvisionalProfileAttribution(pkg, fromUserId = 0, toUserId = 10, chainId = 1L, capturedAtEpochMs = 60_800L, updateCurrentForeground = false)
        assertEquals(
            setOf(AppProfileKey(pkg, 10), AppProfileKey(pkg, 0)),
            engA.state.value.mruHistory.map { it.profileKey }.toSet(),
        )
        assertEquals(60_500L, engA.state.value.mruHistory.first { it.userId == 0 }.lastActiveEpochMs)
        engA.close()

        // (R2-1b / R3) Late Event(pkg, u0, chain=N, ts=62_000) after correction rewrites to u10 and chain=0
        val storeB = FakePersistenceStore()
        val engB = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = storeB,
            clock = MruClock { 60_000L },
            engineScope = backgroundScope,
        )
        engB.hydrate()
        engB.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 60_000L, eventUserId = 0, provisionalChainId = 7L)
        engB.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 7L, capturedAtEpochMs = 60_500L, updateCurrentForeground = true)
        engB.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, eventClassName = "NewAct", capturedAtEpochMs = 62_000L, eventUserId = 0, provisionalChainId = 7L)
        assertEquals(listOf(AppProfileKey(pkg, 10)), engB.state.value.mruHistory.map { it.profileKey })
        assertEquals(62_000L, engB.state.value.mruHistory.first().lastActiveEpochMs)
        assertEquals(10, engB.state.value.currentExternalForegroundUserId)
        engB.close()

        // (R2-2 / R3) Sibling chains N(60_000) -> M(61_000): (i) M resolves u10 before N, (ii) N before M, (iii) confirm guard, + Split-Screen confirm u0
        for (order in listOf("M_first_prior", "N_first_prior", "M_first_no_prior", "confirm_mismatch_guard")) {
            val initial = if (order == "M_first_no_prior") {
                emptyList()
            } else {
                listOf(MruEntry(pkg, "$pkg.Main0", 50_000L, 0))
            }
            val eng = MruEngine(
                ownPackageName = ownPkg,
                catalog = FakeCatalog(catalog),
                imeResolver = FakeImeResolver(),
                homeResolver = FakeHomeResolver(setOf(homePkg)),
                usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
                persistence = FakePersistenceStore(MruPersistedState(mruEntries = initial)),
                clock = MruClock { 60_000L },
                engineScope = backgroundScope,
            )
            eng.hydrate()
            eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 60_000L, eventUserId = 0, provisionalChainId = 10L)
            eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 790, pkg, capturedAtEpochMs = 61_000L, eventUserId = 0, provisionalChainId = 11L)
            when (order) {
                "M_first_prior", "M_first_no_prior" -> {
                    eng.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 11L, capturedAtEpochMs = 61_200L, updateCurrentForeground = true)
                    eng.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 10L, capturedAtEpochMs = 61_500L, updateCurrentForeground = false)
                }
                "N_first_prior" -> {
                    eng.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 10L, capturedAtEpochMs = 61_200L, updateCurrentForeground = false)
                    eng.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 11L, capturedAtEpochMs = 61_500L, updateCurrentForeground = true)
                }
                "confirm_mismatch_guard" -> {
                    eng.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 11L, capturedAtEpochMs = 61_200L, updateCurrentForeground = true)
                    eng.confirmProvisionalProfileAttribution(chainId = 10L, resolvedUserId = 10, capturedAtEpochMs = 61_500L)
                }
            }
            val u0Entry = eng.state.value.mruHistory.firstOrNull { it.profileKey == AppProfileKey(pkg, 0) }
            if (order == "M_first_no_prior") {
                assertNull("no ghost u0 for $order", u0Entry)
            } else {
                assertEquals("prior u0 restored for $order", 50_000L, u0Entry?.lastActiveEpochMs)
            }
            assertTrue(eng.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkg, 10) })
            eng.close()
        }

        // Legitimate Split-Screen: N -> u10, then M confirms resolvedUserId = 0 -> M re-inserts (pkg, 0, 61_000)
        val engSplit = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(),
            clock = MruClock { 60_000L },
            engineScope = backgroundScope,
        )
        engSplit.hydrate()
        engSplit.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 60_000L, eventUserId = 0, provisionalChainId = 20L)
        engSplit.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 790, pkg, capturedAtEpochMs = 61_000L, eventUserId = 0, provisionalChainId = 21L)
        engSplit.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 20L, capturedAtEpochMs = 61_200L, updateCurrentForeground = false)
        engSplit.confirmProvisionalProfileAttribution(chainId = 21L, resolvedUserId = 0, capturedAtEpochMs = 61_300L)
        assertEquals(61_000L, engSplit.state.value.mruHistory.first { it.profileKey == AppProfileKey(pkg, 0) }.lastActiveEpochMs)
        assertTrue(engSplit.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkg, 10) })
        engSplit.close()
    }

    @Test
    fun provisionalDeferredPersistenceEarlyExitFullHistoryTruncationAndIoFailure() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val pkg = "com.pedidosya"
        val slackPkg = "com.slack"
        val extraPkgs = (1..31).map { "com.extra.app$it" }
        val catalogMap = LinkedHashMap<AppProfileKey, LaunchableAppInfo>().apply {
            put(AppProfileKey(pkg, 0), LaunchableAppInfo(pkg, "$pkg.Main0", "PedidosYa", 0, false))
            put(AppProfileKey(pkg, 10), LaunchableAppInfo(pkg, "$pkg.Main10", "PedidosYa W", 10, true))
            put(AppProfileKey(slackPkg, 0), LaunchableAppInfo(slackPkg, "$slackPkg.Main", "Slack", 0, false))
            for (p in extraPkgs) {
                put(AppProfileKey(p, 0), LaunchableAppInfo(p, "$p.Main", p, 0, false))
            }
        }
        val catalog = CatalogSnapshot.fromKeyedApps(catalogMap)

        // 1. Deferred persistence & early exit to Slack and Home preserves Slack/Home foreground
        val store = FakePersistenceStore()
        val eng = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = store,
            clock = MruClock { 70_000L },
            engineScope = backgroundScope,
        )
        eng.hydrate()
        val writesBeforeProv = store.writeMruCount
        eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 70_000L, eventUserId = 0, provisionalChainId = 30L)
        assertEquals(writesBeforeProv, store.writeMruCount)
        eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 800, slackPkg, capturedAtEpochMs = 70_060L, eventUserId = 0, provisionalChainId = 0L)
        eng.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 30L, capturedAtEpochMs = 70_150L, updateCurrentForeground = true)
        assertEquals(slackPkg, eng.state.value.currentExternalForegroundPackage)
        assertEquals(AppProfileKey(slackPkg, 0), eng.state.value.mruHistory.first().profileKey)
        assertEquals(AppProfileKey(pkg, 10), eng.state.value.mruHistory[1].profileKey)
        // Same-millisecond tie: background correction of provisional app must NOT jump ahead of newer Slack@0
        eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 70_500L, eventUserId = 0, provisionalChainId = 32L)
        eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 800, slackPkg, capturedAtEpochMs = 70_500L, eventUserId = 0, provisionalChainId = 0L)
        eng.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 32L, capturedAtEpochMs = 70_650L, updateCurrentForeground = false)
        assertEquals(slackPkg, eng.state.value.currentExternalForegroundPackage)
        assertEquals(AppProfileKey(slackPkg, 0), eng.state.value.mruHistory.first().profileKey)
        assertEquals(AppProfileKey(pkg, 10), eng.state.value.mruHistory[1].profileKey)
        eng.recordHomeForeground(homePkg)
        eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 71_000L, eventUserId = 0, provisionalChainId = 31L)
        eng.recordHomeForeground(homePkg)
        eng.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 31L, capturedAtEpochMs = 71_150L, updateCurrentForeground = true)
        assertEquals(homePkg, eng.state.value.currentExternalForegroundPackage)
        eng.close()

        // 2. Full 32-item truncation: priorFromEntry at #2 preserved vs at #32 evicted to #33
        val fullAtRank2 = buildList {
            add(MruEntry(extraPkgs[0], "${extraPkgs[0]}.Main", 32_000L, 0))
            add(MruEntry(pkg, "$pkg.Main0", 31_000L, 0))
            for (i in 1..30) {
                add(MruEntry(extraPkgs[i], "${extraPkgs[i]}.Main", (31 - i) * 1_000L, 0))
            }
        }
        val engRank2 = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(MruPersistedState(mruEntries = fullAtRank2)),
            clock = MruClock { 90_000L },
            engineScope = backgroundScope,
        )
        engRank2.hydrate()
        engRank2.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 90_000L, eventUserId = 0, provisionalChainId = 40L)
        engRank2.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 40L, capturedAtEpochMs = 90_150L)
        assertEquals(32, engRank2.state.value.mruHistory.size)
        assertTrue(engRank2.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkg, 0) })
        assertFalse(engRank2.state.value.mruHistory.any { it.profileKey == AppProfileKey(extraPkgs[30], 0) })
        engRank2.close()

        val fullAtRank32 = buildList {
            for (i in 0..30) {
                add(MruEntry(extraPkgs[i], "${extraPkgs[i]}.Main", (32 - i) * 1_000L, 0))
            }
            add(MruEntry(pkg, "$pkg.Main0", 1_000L, 0))
        }
        val engRank32 = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(MruPersistedState(mruEntries = fullAtRank32)),
            clock = MruClock { 90_000L },
            engineScope = backgroundScope,
        )
        engRank32.hydrate()
        engRank32.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 90_000L, eventUserId = 0, provisionalChainId = 41L)
        engRank32.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 41L, capturedAtEpochMs = 90_150L)
        assertEquals(32, engRank32.state.value.mruHistory.size)
        assertFalse(engRank32.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkg, 0) })
        assertTrue(engRank32.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkg, 10) })
        engRank32.close()

        // 3. IOException marks isPersistenceDegraded = true without crashing
        val ioStore = FakePersistenceStore()
        val engIo = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = ioStore,
            clock = MruClock { 95_000L },
            engineScope = backgroundScope,
        )
        engIo.hydrate()
        engIo.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 95_000L, eventUserId = 0, provisionalChainId = 42L)
        ioStore.writeMruError = IOException("disk full")
        engIo.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 42L, capturedAtEpochMs = 95_150L)
        assertTrue(engIo.state.value.isPersistenceDegraded)
        engIo.close()

        // 4. recordHomeForeground preserves backup while onAppForceClosed / onPackagesUnavailable remove backups
        val engCleanup = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(),
            clock = MruClock { 96_000L },
            engineScope = backgroundScope,
        )
        engCleanup.hydrate()
        engCleanup.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 96_000L, eventUserId = 0, provisionalChainId = 50L)
        engCleanup.recordHomeForeground(homePkg)
        engCleanup.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 50L, capturedAtEpochMs = 96_150L, updateCurrentForeground = true)
        assertEquals(homePkg, engCleanup.state.value.currentExternalForegroundPackage)
        assertEquals(listOf(AppProfileKey(pkg, 10)), engCleanup.state.value.mruHistory.map { it.profileKey })

        engCleanup.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 97_000L, eventUserId = 0, provisionalChainId = 51L)
        engCleanup.onAppForceClosed(pkg, 0)
        assertFalse(engCleanup.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkg, 0) })
        engCleanup.onPackagesUnavailable(listOf(pkg), replacing = false, userId = 10)
        assertTrue(engCleanup.state.value.mruHistory.isEmpty())
        engCleanup.close()
    }

    @Test
    fun recentlyResolvedChainsIsolateByPackageAndEvictLruAtCap() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val pkgA = "com.pedidosya"
        val pkgB = "com.mercadopago"
        val catalog = CatalogSnapshot.fromKeyedApps(
            mapOf(
                AppProfileKey(pkgA, 0) to LaunchableAppInfo(pkgA, "$pkgA.Main0", "PedidosYa", 0, false),
                AppProfileKey(pkgA, 10) to LaunchableAppInfo(pkgA, "$pkgA.Main10", "PedidosYa W", 10, true),
                AppProfileKey(pkgB, 0) to LaunchableAppInfo(pkgB, "$pkgB.Main0", "MP", 0, false),
                AppProfileKey(pkgB, 10) to LaunchableAppInfo(pkgB, "$pkgB.Main10", "MP W", 10, true),
            ),
        )
        val eng = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(),
            clock = MruClock { 100_000L },
            engineScope = backgroundScope,
        )
        eng.hydrate()

        // Package isolation: resolving chain 101 for pkgA -> u10 must NOT rewrite a pkgB event carrying chain 101
        eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, pkgA, capturedAtEpochMs = 100_000L, eventUserId = 0, provisionalChainId = 101L)
        eng.correctProvisionalProfileAttribution(pkgA, 0, 10, chainId = 101L, capturedAtEpochMs = 100_100L)
        eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 2, pkgB, capturedAtEpochMs = 100_200L, eventUserId = 0, provisionalChainId = 101L)
        assertTrue(eng.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkgB, 0) })
        assertFalse(eng.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkgB, 10) })

        // LRU cap 16: resolve chains 102..117 (101 + 16 more = 17 total), so 101 is evicted while 102 stays
        for (cid in 102L..117L) {
            val ts = 101_000L + cid
            eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, pkgA, capturedAtEpochMs = ts, eventUserId = 0, provisionalChainId = cid)
            eng.correctProvisionalProfileAttribution(pkgA, 0, 10, chainId = cid, capturedAtEpochMs = ts + 10L)
        }
        // Late event on retained chain 102 rewrites to u10 (must NOT create pkgA@u0)
        eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, pkgA, capturedAtEpochMs = 120_000L, eventUserId = 0, provisionalChainId = 102L)
        assertFalse(eng.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkgA, 0) })
        assertEquals(120_000L, eng.state.value.mruHistory.first { it.profileKey == AppProfileKey(pkgA, 10) }.lastActiveEpochMs)
        // Late event on evicted chain 101 is NOT rewritten (enters as pkgA@u0)
        eng.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 1, pkgA, capturedAtEpochMs = 121_000L, eventUserId = 0, provisionalChainId = 101L)
        assertEquals(121_000L, eng.state.value.mruHistory.first { it.profileKey == AppProfileKey(pkgA, 0) }.lastActiveEpochMs)
        eng.close()
    }

    @Test
    fun provisionalBackupsPruneOrphansByClockRestampOnBackwardJumpAndEvictLruAtCap() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val pkg = "com.pedidosya"
        val otherPkg = "com.slack"
        val capPkgs = (1..9).map { "com.dual.app$it" }
        val catalogMap = LinkedHashMap<AppProfileKey, LaunchableAppInfo>().apply {
            put(AppProfileKey(pkg, 0), LaunchableAppInfo(pkg, "$pkg.Main0", "PedidosYa", 0, false))
            put(AppProfileKey(pkg, 10), LaunchableAppInfo(pkg, "$pkg.Main10", "PedidosYa W", 10, true))
            put(AppProfileKey(otherPkg, 0), LaunchableAppInfo(otherPkg, "$otherPkg.Main", "Slack", 0, false))
            for (p in capPkgs) {
                put(AppProfileKey(p, 0), LaunchableAppInfo(p, "$p.Main0", p, 0, false))
                put(AppProfileKey(p, 10), LaunchableAppInfo(p, "$p.Main10", "$p W", 10, true))
            }
        }
        val catalog = CatalogSnapshot.fromKeyedApps(catalogMap)

        // (i) Orphan backup expired (> 60_000 ms) must be pruned so real pkg@u0 is NOT wiped by a later chain
        var nowOrphan = 100_000L
        val engOrphan = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(),
            clock = MruClock { nowOrphan },
            engineScope = backgroundScope,
        )
        engOrphan.hydrate()
        engOrphan.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = nowOrphan, eventUserId = 0, provisionalChainId = 200L)
        nowOrphan = 161_000L
        engOrphan.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = nowOrphan, eventUserId = 0, provisionalChainId = 0L)
        engOrphan.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 790, pkg, capturedAtEpochMs = nowOrphan + 500L, eventUserId = 0, provisionalChainId = 201L)
        engOrphan.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 201L, capturedAtEpochMs = nowOrphan + 600L, updateCurrentForeground = true)
        assertEquals(161_000L, engOrphan.state.value.mruHistory.first { it.profileKey == AppProfileKey(pkg, 0) }.lastActiveEpochMs)
        engOrphan.close()

        // (ii) Skew: MRU entries persisted at now + 10 min (660_000L), sibling chains N & M 1s apart + backward clock jump
        var nowSkew = 60_000L
        val engSkew = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(
                MruPersistedState(
                    mruEntries = listOf(
                        MruEntry(otherPkg, "$otherPkg.Main", 660_000L, 0),
                        MruEntry(pkg, "$pkg.Main0", 50_000L, 0),
                    ),
                ),
            ),
            clock = MruClock { nowSkew },
            engineScope = backgroundScope,
        )
        engSkew.hydrate()
        engSkew.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = nowSkew, eventUserId = 0, provisionalChainId = 300L)
        // Forward 1s: N createdAtClockMs is 60_000 (NOT 660_000), age = 1_000 <= 60_000 so N survives
        nowSkew = 61_000L
        engSkew.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 790, pkg, capturedAtEpochMs = nowSkew, eventUserId = 0, provisionalChainId = 301L)
        // Backward jump to 59_000: N & M are re-stamped in place, NOT pruned
        nowSkew = 59_000L
        engSkew.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 791, pkg, capturedAtEpochMs = nowSkew, eventUserId = 0, provisionalChainId = 302L)
        engSkew.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 301L, capturedAtEpochMs = 61_200L, updateCurrentForeground = true)
        engSkew.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 302L, capturedAtEpochMs = 61_300L, updateCurrentForeground = false)
        engSkew.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 300L, capturedAtEpochMs = 61_400L, updateCurrentForeground = false)
        assertEquals(50_000L, engSkew.state.value.mruHistory.first { it.profileKey == AppProfileKey(pkg, 0) }.lastActiveEpochMs)
        assertTrue(engSkew.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkg, 10) })
        engSkew.close()

        // (iii) LRU eviction at MAX_ACTIVE_PROVISIONAL_CHAINS (8): 9th chain evicts 1st chain's backup
        val initialCapEntries = capPkgs.mapIndexed { idx, p ->
            MruEntry(p, "$p.Main0", 1_000L + idx, 0)
        }
        val engCap = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = FakePersistenceStore(MruPersistedState(mruEntries = initialCapEntries)),
            clock = MruClock { 20_000L },
            engineScope = backgroundScope,
        )
        engCap.hydrate()
        capPkgs.forEachIndexed { idx, p ->
            engCap.recordWindowStateChanged(
                WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT,
                900 + idx,
                p,
                capturedAtEpochMs = 10_000L + idx * 1_000L,
                eventUserId = 0,
                provisionalChainId = 400L + idx,
            )
        }
        // Chain 400 (capPkgs[0]) was evicted when chain 408 arrived -> keeps provisional ts 10_000L instead of restoring 1_000L
        engCap.correctProvisionalProfileAttribution(capPkgs[0], 0, 10, chainId = 400L, capturedAtEpochMs = 20_100L, updateCurrentForeground = false)
        assertEquals(10_000L, engCap.state.value.mruHistory.first { it.profileKey == AppProfileKey(capPkgs[0], 0) }.lastActiveEpochMs)
        // Chain 401 (capPkgs[1]) was retained -> restores pre-provisional ts 1_001L
        engCap.correctProvisionalProfileAttribution(capPkgs[1], 0, 10, chainId = 401L, capturedAtEpochMs = 20_200L, updateCurrentForeground = false)
        assertEquals(1_001L, engCap.state.value.mruHistory.first { it.profileKey == AppProfileKey(capPkgs[1], 0) }.lastActiveEpochMs)
        engCap.close()
    }

    @Test
    fun cancellationRollbackMruDirtyFlushAndNoWriteConfirmCommitAtomically() = runTest {
        val ownPkg = "com.switchr.app"
        val homePkg = "com.google.android.apps.nexuslauncher"
        val pkg = "com.pedidosya"
        val slackPkg = "com.slack"
        val catalog = CatalogSnapshot.fromKeyedApps(
            mapOf(
                AppProfileKey(pkg, 0) to LaunchableAppInfo(pkg, "$pkg.Main0", "PedidosYa", 0, false),
                AppProfileKey(pkg, 10) to LaunchableAppInfo(pkg, "$pkg.Main10", "PedidosYa W", 10, true),
                AppProfileKey(slackPkg, 0) to LaunchableAppInfo(slackPkg, "$slackPkg.Main", "Slack", 0, false),
            ),
        )

        // (i) CancellationException in correctProvisionalProfileAttribution and confirmProvisionalProfileAttribution rolls back everything
        val cancelStore = FakePersistenceStore(
            MruPersistedState(mruEntries = listOf(MruEntry(pkg, "$pkg.Main0", 50_000L, 0))),
        )
        val engCancel = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = cancelStore,
            clock = MruClock { 60_000L },
            engineScope = backgroundScope,
        )
        engCancel.hydrate()
        engCancel.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 60_000L, eventUserId = 0, provisionalChainId = 500L)
        engCancel.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 790, pkg, capturedAtEpochMs = 61_000L, eventUserId = 0, provisionalChainId = 501L)
        cancelStore.writeMruError = CancellationException("cancelled correct")
        var caughtCorrectCancel = false
        try {
            engCancel.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 501L, capturedAtEpochMs = 61_200L, updateCurrentForeground = true)
        } catch (_: CancellationException) {
            caughtCorrectCancel = true
        }
        assertTrue(caughtCorrectCancel)
        assertEquals(0, engCancel.state.value.currentExternalForegroundUserId)
        assertFalse(engCancel.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkg, 10) })

        // Confirm cancellation must also preserve backup 500 & mruDirty
        cancelStore.writeMruError = CancellationException("cancelled confirm")
        var caughtConfirmCancel = false
        try {
            engCancel.confirmProvisionalProfileAttribution(chainId = 500L, resolvedUserId = 0, capturedAtEpochMs = 61_300L)
        } catch (_: CancellationException) {
            caughtConfirmCancel = true
        }
        assertTrue(caughtConfirmCancel)

        // Cancelled correction must NOT have written chain 501 to recentlyResolvedChainUserIds
        engCancel.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 790, pkg, capturedAtEpochMs = 61_350L, eventUserId = 0, provisionalChainId = 501L)
        assertFalse(engCancel.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkg, 10) })

        // Retry after clearing CancellationException succeeds cleanly and restores prior 50_000L
        cancelStore.writeMruError = null
        engCancel.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 501L, capturedAtEpochMs = 61_400L, updateCurrentForeground = true)
        engCancel.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 500L, capturedAtEpochMs = 61_500L, updateCurrentForeground = false)
        assertEquals(50_000L, engCancel.state.value.mruHistory.first { it.profileKey == AppProfileKey(pkg, 0) }.lastActiveEpochMs)
        assertTrue(engCancel.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkg, 10) })
        assertEquals(10, engCancel.state.value.currentExternalForegroundUserId)
        engCancel.close()

        // (ii) mruDirty flushes on same-ms chain=0 event (entriesChanged == false), onAppForceClosed, onPackagesUnavailable & commitConfigMutationLocked
        val dirtyStore = FakePersistenceStore(
            MruPersistedState(
                mruEntries = listOf(
                    MruEntry(slackPkg, "$slackPkg.Main", 50_000L, 0),
                    MruEntry(pkg, "$pkg.Main0", 40_000L, 0),
                ),
            ),
        )
        val engDirty = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = dirtyStore,
            clock = MruClock { 60_000L },
            engineScope = backgroundScope,
        )
        engDirty.hydrate()
        assertEquals(0, dirtyStore.writeMruCount)
        engDirty.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 60_000L, eventUserId = 0, provisionalChainId = 600L)
        assertEquals(0, dirtyStore.writeMruCount)
        // Same millisecond, chain=0 -> entriesChanged == false, yet mruDirty forces write
        engDirty.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 60_000L, eventUserId = 0, provisionalChainId = 0L)
        assertEquals(1, dirtyStore.writeMruCount)
        assertEquals(60_000L, dirtyStore.state.mruEntries.first { it.profileKey == AppProfileKey(pkg, 0) }.lastActiveEpochMs)

        // Flush mruDirty via onAppForceClosed (non-matching pkg)
        engDirty.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 61_000L, eventUserId = 0, provisionalChainId = 601L)
        assertEquals(1, dirtyStore.writeMruCount)
        engDirty.onAppForceClosed("com.untracked.pkg", 0)
        assertEquals(2, dirtyStore.writeMruCount)

        // Flush mruDirty via onPackagesUnavailable (non-matching pkg)
        val stateWritesBeforeUnavail = dirtyStore.writeStateCount
        engDirty.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 62_000L, eventUserId = 0, provisionalChainId = 602L)
        engDirty.onPackagesUnavailable(listOf("com.untracked.pkg"), replacing = false, userId = 0)
        assertEquals(stateWritesBeforeUnavail + 1, dirtyStore.writeStateCount)

        // Flush mruDirty via commitConfigMutationLocked (no-op binding change)
        val stateWritesBeforeCfg = dirtyStore.writeStateCount
        engDirty.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 63_000L, eventUserId = 0, provisionalChainId = 603L)
        engDirty.setPinnedSetBinding(dirtyStore.state.pinnedSetBinding)
        assertEquals(stateWritesBeforeCfg + 1, dirtyStore.writeStateCount)
        engDirty.close()

        // (iii) No-write confirm commits resolution and removes N so later chain M preserves (pkg, 0, 60_000)
        val confirmStore = FakePersistenceStore(
            MruPersistedState(mruEntries = listOf(MruEntry(pkg, "$pkg.Main0", 50_000L, 0))),
        )
        val engConfirm = MruEngine(
            ownPackageName = ownPkg,
            catalog = FakeCatalog(catalog),
            imeResolver = FakeImeResolver(),
            homeResolver = FakeHomeResolver(setOf(homePkg)),
            usageStatsGateway = FakeUsageStatsGateway(UsageStatsPermissionState.DENIED),
            persistence = confirmStore,
            clock = MruClock { 60_000L },
            engineScope = backgroundScope,
        )
        engConfirm.hydrate()
        engConfirm.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 758, pkg, capturedAtEpochMs = 60_000L, eventUserId = 0, provisionalChainId = 700L)
        engConfirm.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 800, slackPkg, capturedAtEpochMs = 60_500L, eventUserId = 0, provisionalChainId = 0L)
        val writesBeforeNoOpConfirm = confirmStore.writeMruCount
        engConfirm.confirmProvisionalProfileAttribution(chainId = 700L, resolvedUserId = 0, capturedAtEpochMs = 60_600L)
        assertEquals(writesBeforeNoOpConfirm, confirmStore.writeMruCount)
        // Next chain M sees no sibling N and captures 60_000L as the real pre-M u0 entry
        engConfirm.recordWindowStateChanged(WindowSnapshotAnalyzer.TYPE_WINDOW_STATE_CHANGED_EVENT, 790, pkg, capturedAtEpochMs = 61_000L, eventUserId = 0, provisionalChainId = 701L)
        engConfirm.correctProvisionalProfileAttribution(pkg, 0, 10, chainId = 701L, capturedAtEpochMs = 61_200L, updateCurrentForeground = true)
        assertEquals(60_000L, engConfirm.state.value.mruHistory.first { it.profileKey == AppProfileKey(pkg, 0) }.lastActiveEpochMs)
        assertTrue(engConfirm.state.value.mruHistory.any { it.profileKey == AppProfileKey(pkg, 10) })
        engConfirm.close()
    }
}
